package dev.ohs.player.endpoints;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.server.exceptions.BaseServerResponseException;
import dev.ohs.player.auth.AuthorizationHandler;
import dev.ohs.player.auth.RoleLevel;
import dev.ohs.player.fhir.PractitionerService;
import dev.ohs.player.iam.IamGroupRepresentation;
import dev.ohs.player.iam.IamProviderException;
import dev.ohs.player.iam.IamProviderService;
import dev.ohs.player.iam.IamUser;
import dev.ohs.player.iam.PasswordUpdate;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Practitioner;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@RequiredArgsConstructor
public class UserManagementServlet extends HttpServlet {

  private static final Logger logger = LoggerFactory.getLogger(UserManagementServlet.class);
  private static final int SC_UNPROCESSABLE_ENTITY = 422;

  private final IamProviderService iamProviderService;
  private final PractitionerService practitionerService;
  private final FhirContext fhirContext;

  @Override
  protected void doPost(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if (!AuthorizationHandler.require(request, response, "users", RoleLevel.EDIT)) return;
    IamUser user = parseRequestBody(request, response);
    if (user == null) return;
    if (!validateRequiredFields(user, response)) return;

    String iamUserId;
    try {
      iamUserId = iamProviderService.createUser(user);
    } catch (Exception e) {
      logger.error("Failed to create user in IAM provider", e);
      ServletResponseUtil.writeJsonError(
          response,
          ServletResponseUtil.iamErrorStatus(e),
          "Failed to create user in IAM provider: " + e.getMessage());
      return;
    }

    Practitioner practitioner;
    try {
      practitioner = practitionerService.createPractitioner(iamUserId, user);
    } catch (Exception e) {
      logger.error("Failed to create Practitioner; rolling back IAM user: {}", iamUserId, e);
      rollbackIamUser(iamUserId);
      ServletResponseUtil.writeJsonError(
          response,
          HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          "Failed to create Practitioner resource; IAM user creation was rolled back");
      return;
    }

    if (user.getGroupIds() != null) {
      List<String> failedGroupIds;
      try {
        failedGroupIds =
            applyGroupChanges(
                iamUserId, user.getGroupIds(), iamProviderService::addUserToGroup, "add");
      } catch (Exception e) {
        logger.error("Group assignment failed; rolling back user: {}", iamUserId, e);
        rollbackNewUser(iamUserId, practitioner);
        writeGroupChangeError(response, e);
        return;
      }
      if (!failedGroupIds.isEmpty()) {
        writeGroupFailure(
            response,
            createdUserLabel(practitioner)
                + ", but group assignment failed for groups: "
                + failedGroupIds,
            practitioner.getIdElement().getIdPart(),
            failedGroupIds);
        return;
      }
    }

    String fhirJson = fhirContext.newJsonParser().encodeResourceToString(practitioner);
    ServletResponseUtil.writeResponse(
        response,
        HttpServletResponse.SC_CREATED,
        ServletResponseUtil.CONTENT_TYPE_FHIR_JSON,
        fhirJson);
  }

  @Override
  protected void doGet(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if (!AuthorizationHandler.require(request, response, "users", RoleLevel.VIEW)) return;
    String pathInfo = request.getPathInfo();

    if (pathInfo == null || pathInfo.equals("/")) {
      handleSearch(request.getParameterMap(), response);
    } else if (isGroupsPath(pathInfo)) {
      handleGetUserGroups(extractIdFromGroupsPath(pathInfo), request, response);
    } else {
      String practitionerId = extractIdFromPath(pathInfo);
      if (practitionerId == null) {
        ServletResponseUtil.writeJsonError(
            response, HttpServletResponse.SC_BAD_REQUEST, "Invalid resource path");
        return;
      }
      handleGetById(practitionerId, response);
    }
  }

  @Override
  protected void doPut(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if (!AuthorizationHandler.require(request, response, "users", RoleLevel.EDIT)) return;
    String pathInfo = request.getPathInfo();

    if (isPasswordResetPath(pathInfo)) {
      handlePasswordReset(extractIdFromPasswordPath(pathInfo), request, response);
      return;
    }

    String practitionerId = extractIdFromPath(pathInfo);
    if (practitionerId == null) {
      ServletResponseUtil.writeJsonError(
          response,
          HttpServletResponse.SC_BAD_REQUEST,
          "Practitioner ID is required in path: /api/users/{practitioner-id}");
      return;
    }

    IamUser user = parseRequestBody(request, response);
    if (user == null) return;
    if (!validateRequiredFields(user, response)) return;

    String iamUserId = resolveIamUserId(practitionerId, "update", response);
    if (iamUserId == null) return;

    // Read current groups before any write, so a failed read leaves the user
    // unchanged.
    @Nullable Set<String> currentGroupIds = null;
    if (user.getGroupIds() != null) {
      try {
        currentGroupIds = getUserGroupIds(iamUserId);
      } catch (Exception e) {
        writeIamUserError(
            response,
            e,
            practitionerId,
            iamUserId,
            "Failed to read current groups from IAM provider; nothing was changed");
        return;
      }
    }

    try {
      iamProviderService.updateUser(iamUserId, user);
    } catch (Exception e) {
      writeIamUserError(
          response, e, practitionerId, iamUserId, "Failed to update user in IAM provider");
      return;
    }

    Practitioner updated;
    try {
      updated = practitionerService.updatePractitioner(practitionerId, iamUserId, user);
    } catch (Exception e) {
      logger.error("Failed to update Practitioner: id={}", practitionerId, e);
      ServletResponseUtil.writeJsonError(
          response,
          HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          "IAM provider updated but failed to update Practitioner resource");
      return;
    }

    // currentGroupIds is set only when the request has groupIds.
    if (currentGroupIds != null) {
      List<String> failedGroupIds;
      try {
        failedGroupIds = syncUserGroups(iamUserId, currentGroupIds, user.getGroupIds());
      } catch (Exception e) {
        logger.error("Group sync failed for user: {}", iamUserId, e);
        writeGroupChangeError(response, e);
        return;
      }
      if (!failedGroupIds.isEmpty()) {
        writeGroupFailure(
            response,
            "Profile updated, but group sync failed for groups: " + failedGroupIds,
            practitionerId,
            failedGroupIds);
        return;
      }
    }

    String fhirJson = fhirContext.newJsonParser().encodeResourceToString(updated);
    ServletResponseUtil.writeResponse(
        response, HttpServletResponse.SC_OK, ServletResponseUtil.CONTENT_TYPE_FHIR_JSON, fhirJson);
  }

  @Override
  protected void doDelete(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if (!AuthorizationHandler.require(request, response, "users", RoleLevel.MANAGE)) return;
    String practitionerId = extractIdFromPath(request.getPathInfo());
    if (practitionerId == null) {
      ServletResponseUtil.writeJsonError(
          response,
          HttpServletResponse.SC_BAD_REQUEST,
          "Practitioner ID is required in path: /api/users/{practitioner-id}");
      return;
    }

    Practitioner existing;
    try {
      existing = practitionerService.getPractitioner(practitionerId);
    } catch (BaseServerResponseException e) {
      logger.warn("Practitioner not found for delete: id={}", practitionerId);
      ServletResponseUtil.writeJsonError(
          response, e.getStatusCode(), "Practitioner not found: " + practitionerId);
      return;
    } catch (Exception e) {
      logger.error("Failed to retrieve Practitioner for delete: id={}", practitionerId, e);
      ServletResponseUtil.writeJsonError(
          response,
          HttpServletResponse.SC_BAD_GATEWAY,
          "Failed to retrieve Practitioner from FHIR server");
      return;
    }

    String iamUserId = practitionerService.extractIamUserId(existing);
    if (iamUserId != null) {
      try {
        iamProviderService.deleteUser(iamUserId);
      } catch (Exception e) {
        logger.warn(
            "Failed to delete IAM user: {}; continuing with Practitioner deletion", iamUserId, e);
      }
    } else {
      logger.warn(
          "Practitioner has no IAM provider identifier, skipping IAM deletion: practitionerId={}",
          practitionerId);
    }

    try {
      practitionerService.deletePractitioner(practitionerId);
    } catch (Exception e) {
      logger.error("Failed to delete Practitioner: id={}", practitionerId, e);
      ServletResponseUtil.writeJsonError(
          response,
          HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          "Failed to delete Practitioner resource");
      return;
    }

    response.setStatus(HttpServletResponse.SC_NO_CONTENT);
  }

  private void handleSearch(Map<String, String[]> params, HttpServletResponse response)
      throws IOException {
    try {
      Bundle bundle = practitionerService.searchPractitioners(params);
      String fhirJson = fhirContext.newJsonParser().encodeResourceToString(bundle);
      ServletResponseUtil.writeResponse(
          response,
          HttpServletResponse.SC_OK,
          ServletResponseUtil.CONTENT_TYPE_FHIR_JSON,
          fhirJson);
    } catch (Exception e) {
      logger.error("Failed to search Practitioners", e);
      ServletResponseUtil.writeJsonError(
          response,
          HttpServletResponse.SC_BAD_GATEWAY,
          "Failed to retrieve Practitioners from FHIR server");
    }
  }

  private void handleGetById(String practitionerId, HttpServletResponse response)
      throws IOException {
    try {
      Practitioner practitioner = practitionerService.getPractitioner(practitionerId);
      String fhirJson = fhirContext.newJsonParser().encodeResourceToString(practitioner);
      ServletResponseUtil.writeResponse(
          response,
          HttpServletResponse.SC_OK,
          ServletResponseUtil.CONTENT_TYPE_FHIR_JSON,
          fhirJson);
    } catch (BaseServerResponseException e) {
      logger.warn("Practitioner not found: id={}", practitionerId);
      ServletResponseUtil.writeJsonError(
          response, e.getStatusCode(), "Practitioner not found: " + practitionerId);
    } catch (Exception e) {
      logger.error("Failed to retrieve Practitioner: id={}", practitionerId, e);
      ServletResponseUtil.writeJsonError(
          response,
          HttpServletResponse.SC_BAD_GATEWAY,
          "Failed to retrieve Practitioner from FHIR server");
    }
  }

  private void handleGetUserGroups(
      String practitionerId, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    String iamUserId = resolveIamUserId(practitionerId, "group lookup", response);
    if (iamUserId == null) return;

    List<IamGroupRepresentation> groups;
    try {
      groups = iamProviderService.getUserGroupsWithRoles(iamUserId);
    } catch (Exception e) {
      writeIamUserError(
          response, e, practitionerId, iamUserId, "Failed to get user groups from IAM provider");
      return;
    }

    // Group role mappings are group data. GET /api/groups/{id} needs groups.view to
    // show them, so hide them here too when the caller lacks it.
    if (!AuthorizationHandler.hasRole(
        AuthorizationHandler.getUser(request), "groups", RoleLevel.VIEW)) {
      for (IamGroupRepresentation group : groups) {
        group.setRealmRoles(null);
        group.setClientRoles(null);
      }
    }

    ServletResponseUtil.writeJsonResponse(response, HttpServletResponse.SC_OK, groups);
  }

  /**
   * Loads the Practitioner and returns its IAM user id. Writes the error response and returns
   * {@code null} when the Practitioner cannot be read or has no IAM identifier.
   */
  private @Nullable String resolveIamUserId(
      String practitionerId, String action, HttpServletResponse response) throws IOException {
    Practitioner existing;
    try {
      existing = practitionerService.getPractitioner(practitionerId);
    } catch (BaseServerResponseException e) {
      logger.warn("Practitioner not found for {}: id={}", action, practitionerId);
      ServletResponseUtil.writeJsonError(
          response, e.getStatusCode(), "Practitioner not found: " + practitionerId);
      return null;
    } catch (Exception e) {
      logger.error("Failed to retrieve Practitioner for {}: id={}", action, practitionerId, e);
      ServletResponseUtil.writeJsonError(
          response,
          HttpServletResponse.SC_BAD_GATEWAY,
          "Failed to retrieve Practitioner from FHIR server");
      return null;
    }

    String iamUserId = practitionerService.extractIamUserId(existing);
    if (iamUserId == null) {
      ServletResponseUtil.writeJsonError(
          response, SC_UNPROCESSABLE_ENTITY, "Practitioner has no IAM provider identifier");
      return null;
    }
    return iamUserId;
  }

  /**
   * Writes the error response for a failed IAM call on a Practitioner's IAM user.
   *
   * <p>Sets the status to 422 if the IAM provider returns 404, to the IAM provider's status for
   * other IAM errors, and to 502 for any other exception.
   */
  private void writeIamUserError(
      HttpServletResponse response,
      Exception e,
      String practitionerId,
      String iamUserId,
      String message)
      throws IOException {
    int status = ServletResponseUtil.iamErrorStatus(e);
    if (status == HttpServletResponse.SC_NOT_FOUND) {
      logger.warn(
          "IAM user not found for Practitioner: practitionerId={}, iamUserId={}",
          practitionerId,
          iamUserId);
      ServletResponseUtil.writeJsonError(
          response, SC_UNPROCESSABLE_ENTITY, "IAM user not found for Practitioner");
      return;
    }
    logger.error("{}: iamUserId={}", message, iamUserId, e);
    ServletResponseUtil.writeJsonError(response, status, message + ": " + e.getMessage());
  }

  /**
   * Writes a 502 for group changes that failed after the user was saved. The body carries {@code
   * practitionerId} and {@code failedGroupIds} so a client can retry with PUT.
   */
  private static void writeGroupFailure(
      HttpServletResponse response,
      String message,
      @Nullable String practitionerId,
      List<String> failedGroupIds)
      throws IOException {
    Map<String, Object> details = new LinkedHashMap<>();
    if (practitionerId != null && !practitionerId.isBlank()) {
      details.put("practitionerId", practitionerId);
    }
    details.put("failedGroupIds", failedGroupIds);
    ServletResponseUtil.writeJsonError(
        response, HttpServletResponse.SC_BAD_GATEWAY, message, details);
  }

  private @Nullable IamUser parseRequestBody(
      HttpServletRequest request, HttpServletResponse response) throws IOException {
    try {
      return ServletResponseUtil.getObjectMapper().readValue(request.getReader(), IamUser.class);
    } catch (Exception e) {
      logger.debug("Failed to parse request body", e);
      ServletResponseUtil.writeJsonError(
          response, HttpServletResponse.SC_BAD_REQUEST, "Invalid or malformed request body");
      return null;
    }
  }

  private boolean validateRequiredFields(IamUser user, HttpServletResponse response)
      throws IOException {
    if (user.getUsername() == null || user.getUsername().isBlank()) {
      ServletResponseUtil.writeJsonError(
          response, HttpServletResponse.SC_BAD_REQUEST, "username is required");
      return false;
    }
    if (user.getEmail() == null || user.getEmail().isBlank()) {
      ServletResponseUtil.writeJsonError(
          response, HttpServletResponse.SC_BAD_REQUEST, "email is required");
      return false;
    }
    // A null or blank group ID never reaches Keycloak as a 4xx, so it would be reported as a
    // retryable 502. Reject it here, before anything is written.
    List<String> groupIds = user.getGroupIds();
    if (groupIds != null && groupIds.stream().anyMatch(id -> id == null || id.isBlank())) {
      ServletResponseUtil.writeJsonError(
          response,
          HttpServletResponse.SC_BAD_REQUEST,
          "groupIds must not contain null or blank IDs");
      return false;
    }
    return true;
  }

  private @Nullable String extractIdFromPath(String pathInfo) {
    if (pathInfo == null || pathInfo.equals("/")) return null;
    String id = pathInfo.startsWith("/") ? pathInfo.substring(1) : pathInfo;
    if (id.isBlank() || id.contains("/")) return null;
    return id;
  }

  private boolean isPasswordResetPath(String pathInfo) {
    if (pathInfo == null) return false;
    String[] parts = pathInfo.split("/", -1);
    return parts.length == 3 && !parts[1].isBlank() && "password".equals(parts[2]);
  }

  private String extractIdFromPasswordPath(String pathInfo) {
    return pathInfo.split("/", -1)[1];
  }

  private boolean isGroupsPath(String pathInfo) {
    if (pathInfo == null) return false;
    String[] parts = pathInfo.split("/", -1);
    return parts.length == 3 && !parts[1].isBlank() && "groups".equals(parts[2]);
  }

  private String extractIdFromGroupsPath(String pathInfo) {
    return pathInfo.split("/", -1)[1];
  }

  private void handlePasswordReset(
      String practitionerId, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    PasswordUpdate passwordUpdate;
    try {
      passwordUpdate =
          ServletResponseUtil.getObjectMapper()
              .readValue(request.getReader(), PasswordUpdate.class);
    } catch (Exception e) {
      logger.debug("Failed to parse password reset request body", e);
      ServletResponseUtil.writeJsonError(
          response, HttpServletResponse.SC_BAD_REQUEST, "Invalid or malformed request body");
      return;
    }

    if (passwordUpdate.getPassword() == null || passwordUpdate.getPassword().isBlank()) {
      ServletResponseUtil.writeJsonError(
          response, HttpServletResponse.SC_BAD_REQUEST, "password is required");
      return;
    }

    String iamUserId = resolveIamUserId(practitionerId, "password reset", response);
    if (iamUserId == null) return;

    try {
      iamProviderService.resetPassword(
          iamUserId, passwordUpdate.getPassword(), passwordUpdate.isTemporary());
    } catch (Exception e) {
      writeIamUserError(
          response, e, practitionerId, iamUserId, "Failed to reset password in IAM provider");
      return;
    }

    response.setStatus(HttpServletResponse.SC_NO_CONTENT);
  }

  private Set<String> getUserGroupIds(String iamUserId) {
    return iamProviderService.getUserGroups(iamUserId).stream()
        .map(IamGroupRepresentation::getId)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  /**
   * Adds and removes memberships so the user ends up in exactly {@code desiredGroupIds}. Returns
   * the ids of groups whose change failed with a 5xx or non-IAM error. A 4xx {@link
   * IamProviderException} (for example an unknown group id) is rethrown and stops the sync.
   */
  private List<String> syncUserGroups(
      String iamUserId, Set<String> currentGroupIds, List<String> desiredGroupIds) {
    Set<String> desired = new LinkedHashSet<>(desiredGroupIds);
    List<String> toAdd =
        desired.stream().filter(id -> !currentGroupIds.contains(id)).collect(Collectors.toList());
    List<String> toRemove =
        currentGroupIds.stream().filter(id -> !desired.contains(id)).collect(Collectors.toList());

    List<String> failed = new ArrayList<>();
    failed.addAll(applyGroupChanges(iamUserId, toAdd, iamProviderService::addUserToGroup, "add"));
    failed.addAll(
        applyGroupChanges(iamUserId, toRemove, iamProviderService::removeUserFromGroup, "remove"));
    return failed;
  }

  /**
   * Applies {@code change} to each group and returns the ids that failed with a 5xx or non-IAM
   * error. Tries every group before returning. Rethrows a 4xx {@link IamProviderException} with the
   * group id as its message.
   */
  private List<String> applyGroupChanges(
      String iamUserId,
      Collection<String> groupIds,
      BiConsumer<String, String> change,
      String action) {
    List<String> failed = new ArrayList<>();
    for (String groupId : groupIds) {
      try {
        change.accept(iamUserId, groupId);
      } catch (IamProviderException e) {
        if (e.getStatusCode() >= 400 && e.getStatusCode() < 500) {
          throw new IamProviderException(e.getStatusCode(), groupId, e);
        }
        logger.error("Failed to {} user {} for group {}", action, iamUserId, groupId, e);
        failed.add(groupId);
      } catch (Exception e) {
        logger.error("Failed to {} user {} for group {}", action, iamUserId, groupId, e);
        failed.add(groupId);
      }
    }
    return failed;
  }

  /** "User created (Practitioner {id})", so a client can follow up with PUT after a 502. */
  private static String createdUserLabel(Practitioner practitioner) {
    String practitionerId = practitioner.getIdElement().getIdPart();
    return practitionerId == null || practitionerId.isBlank()
        ? "User created"
        : "User created (Practitioner " + practitionerId + ")";
  }

  /**
   * Reports a group change rejected by the IAM provider. Only a 404 means the group does not exist;
   * any other status (e.g. 403, 409) is passed through so the real cause is not hidden.
   */
  private void writeGroupChangeError(HttpServletResponse response, Exception e) throws IOException {
    int status = ServletResponseUtil.iamErrorStatus(e);
    if (status == HttpServletResponse.SC_NOT_FOUND) {
      ServletResponseUtil.writeJsonError(
          response, HttpServletResponse.SC_BAD_REQUEST, "Group not found: " + e.getMessage());
      return;
    }
    ServletResponseUtil.writeJsonError(
        response, status, "Failed to update group membership in IAM provider");
  }

  private void rollbackIamUser(String iamUserId) {
    try {
      iamProviderService.deleteUser(iamUserId);
      logger.info("Successfully rolled back IAM user: {}", iamUserId);
    } catch (Exception e) {
      logger.error("Failed to rollback IAM user: {}; manual cleanup required", iamUserId, e);
    }
  }

  private void rollbackNewUser(String iamUserId, Practitioner practitioner) {
    String practitionerId = practitioner.getIdElement().getIdPart();
    if (practitionerId != null && !practitionerId.isBlank()) {
      try {
        practitionerService.deletePractitioner(practitionerId);
        logger.info("Successfully rolled back Practitioner: {}", practitionerId);
      } catch (Exception e) {
        logger.error(
            "Failed to rollback Practitioner: {}; manual cleanup required", practitionerId, e);
      }
    }
    rollbackIamUser(iamUserId);
  }
}
