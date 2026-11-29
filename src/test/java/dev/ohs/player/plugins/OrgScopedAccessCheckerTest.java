package dev.ohs.player.plugins;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.api.RequestTypeEnum;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.fhir.gateway.HttpFhirClient;
import com.google.fhir.gateway.PatientFinderImp;
import com.google.fhir.gateway.interfaces.AccessChecker;
import com.google.fhir.gateway.interfaces.AccessDecision;
import com.google.fhir.gateway.interfaces.PatientFinder;
import com.google.fhir.gateway.interfaces.RequestDetailsReader;
import com.google.fhir.gateway.interfaces.RequestMutation;
import dev.ohs.player.fhir.GatewayFhirSearch;
import dev.ohs.player.fhir.OrgScope;
import dev.ohs.player.fhir.OrgScopeService;
import dev.ohs.player.fhir.OrganizationScopeExpander;
import dev.ohs.player.iam.IamProviderService;
import dev.ohs.player.plugins.OrgScopedAccessChecker.DenyReason;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hl7.fhir.r4.model.Binary;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Encounter;
import org.hl7.fhir.r4.model.Group;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Parameters;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Resource;
import org.hl7.fhir.r4.model.Subscription;
import org.hl7.fhir.r4.model.Task;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OrgScopedAccessCheckerTest {

  private static final FhirContext FHIR_CONTEXT = FhirContext.forR4Cached();
  private static final PatientFinder PATIENT_FINDER = PatientFinderImp.getInstance(FHIR_CONTEXT);
  private static final OrgScope SCOPE_A = OrgScope.of(Set.of("org-a"));
  private static final String PATIENT_URN = "urn:uuid:11111111-1111-1111-1111-111111111111";

  @Mock private AccessChecker roleChecker;
  @Mock private OrgScopeService scopeService;
  @Mock private GatewayFhirSearch search;
  @Mock private RequestDetailsReader request;
  @Mock private IamProviderService iamProviderService;
  @Mock private HttpFhirClient httpFhirClient;

  @BeforeEach
  void grantRolesByDefault() {
    when(roleChecker.checkAccess(any())).thenReturn(new IamAccessDecision(true));
  }

  // ---- RBAC and scope preconditions ----

  @Test
  void checkAccess_RoleMissing_DeniesWithRoleMissing() {
    givenRequest(RequestTypeEnum.GET, "Patient", null, null);
    when(roleChecker.checkAccess(request)).thenReturn(new IamAccessDecision(false));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.ROLE_MISSING);
  }

  @Test
  void checkAccess_NoOrganization_DeniesWithNoOrganization() {
    givenRequest(RequestTypeEnum.GET, "Patient", null, null);

    assertDenied(checker(OrgScope.denyAll()).checkAccess(request), DenyReason.NO_ORGANIZATION);
  }

  @Test
  void checkAccess_ExemptRole_GrantsWithoutMutation() {
    when(iamProviderService.extractRolesFromToken(any()))
        .thenReturn(Set.of("GET_PATIENT", "org_scope_exempt"));
    givenRequest(RequestTypeEnum.GET, "Patient", null, null);

    AccessDecision decision = factoryChecker(scopeService).checkAccess(request);

    assertTrue(decision.canAccess());
    assertNull(decision.getRequestMutation(request));
    verify(scopeService, never()).resolveScope(any(), any());
  }

  @Test
  void create_UpstreamFailure_ReturnsDenyingCheckerWithoutThrowing() throws IOException {
    when(iamProviderService.extractRolesFromToken(any())).thenReturn(Set.of("GET_PATIENT"));
    when(iamProviderService.extractUserIdFromToken(any())).thenReturn("user-1");
    when(httpFhirClient.getResource(anyString())).thenThrow(new IOException("store down"));
    OrgScopeService realService =
        new OrgScopeService(Caffeine.newBuilder().build(), OrganizationScopeExpander.DIRECT_ONLY);
    givenRequest(RequestTypeEnum.GET, "Patient", null, null);

    AccessChecker checker = factoryChecker(realService);

    assertDenied(checker.checkAccess(request), DenyReason.NO_ORGANIZATION);
  }

  // ---- Searches ----

  @Test
  void checkAccess_PatientSearch_InjectsSingleCommaJoinedOrganizationValue() {
    givenRequest(RequestTypeEnum.GET, "Patient", null, null);

    AccessDecision decision = checker(OrgScope.of(Set.of("org-b", "org-a"))).checkAccess(request);

    RequestMutation mutation = mutationOf(decision);
    assertEquals(
        Map.of("organization", List.of("Organization/org-a,Organization/org-b")),
        mutation.getAdditionalQueryParams());
    assertTrue(mutation.getDiscardQueryParams().contains("organization"));
  }

  @Test
  void checkAccess_SearchWithUnscopableParameter_DeniesWithUnscopableParameter() {
    for (String[] search :
        new String[][] {
          {"Medication", "_revinclude"},
          {"Practitioner", "_revinclude"},
          {"Patient", "_include:iterate"},
          {"Encounter", "_revinclude:iterate"},
          {"Patient", "_has:Encounter:patient:status"},
          {"Patient", "_filter"},
          {"Patient", "_containedType"},
          {"Practitioner", "_REVINCLUDE"}
        }) {
      givenRequest(RequestTypeEnum.GET, search[0], null, null);
      when(request.getParameters()).thenReturn(Map.of(search[1], new String[] {"*"}));

      assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UNSCOPABLE_PARAMETER);
    }
  }

  @Test
  void checkAccess_OrganizationSearch_InjectsBareIds() {
    givenRequest(RequestTypeEnum.GET, "Organization", null, null);

    RequestMutation mutation = mutationOf(checker(SCOPE_A).checkAccess(request));

    assertEquals(Map.of("_id", List.of("org-a")), mutation.getAdditionalQueryParams());
  }

  @Test
  void checkAccess_EncounterSearch_InjectsPatientOrganizationAndDiscardsIncludes() {
    givenRequest(RequestTypeEnum.GET, "Encounter", null, null);

    RequestMutation mutation = mutationOf(checker(SCOPE_A).checkAccess(request));

    assertEquals(
        Map.of("patient.organization", List.of("Organization/org-a")),
        mutation.getAdditionalQueryParams());
    assertTrue(mutation.getDiscardQueryParams().containsAll(OrgScopeRules.DISCARD_PARAMS));
    assertTrue(mutation.getDiscardQueryParams().contains("patient.organization"));
  }

  @Test
  void checkAccess_UnscopedTypeSearch_GrantsWithoutMutation() {
    givenRequest(RequestTypeEnum.GET, "Practitioner", null, null);

    AccessDecision decision = checker(SCOPE_A).checkAccess(request);

    assertTrue(decision.canAccess());
    assertNull(decision.getRequestMutation(request));
  }

  @Test
  void checkAccess_Rule4TypeSearch_DeniesWithTypeNotScopable() {
    givenRequest(RequestTypeEnum.GET, "Schedule", null, null);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.TYPE_NOT_SCOPABLE);
  }

  @Test
  void groupIsScopedByItsPatientMembersOrganization() {
    givenRequest(RequestTypeEnum.GET, "Group", null, null);

    RequestMutation mutation = mutationOf(checker(SCOPE_A).checkAccess(request));

    assertEquals(
        Map.of("member:Patient.organization", List.of("Organization/org-a")),
        mutation.getAdditionalQueryParams());

    givenRequest(RequestTypeEnum.GET, "Group", "household-a", null);
    givenInScope("Group", "household-a", "member:Patient.organization", true);
    assertGranted(checker(SCOPE_A).checkAccess(request));

    givenRequest(RequestTypeEnum.GET, "Group", "decoy", null);
    givenInScope("Group", "decoy", "member:Patient.organization", false);
    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  // ---- Reads and deletes by id ----

  @Test
  void checkAccess_ReadOutOfScope_DeniesWithOutOfScope() {
    givenRequest(RequestTypeEnum.GET, "Encounter", "enc-b", null);
    givenInScope("Encounter", "enc-b", "patient.organization", false);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_ReadInScope_Grants() {
    givenRequest(RequestTypeEnum.GET, "Encounter", "enc-a", null);
    givenInScope("Encounter", "enc-a", "patient.organization", true);

    assertGranted(checker(SCOPE_A).checkAccess(request));
  }

  @Test
  void checkAccess_InstanceHistoryInScope_Grants() {
    givenRequest(RequestTypeEnum.GET, "Patient", "p-a", "_history");
    givenInScope("Patient", "p-a", "organization", true);

    assertGranted(checker(SCOPE_A).checkAccess(request));
  }

  @Test
  void checkAccess_DeleteOutOfScope_Denies() {
    givenRequest(RequestTypeEnum.DELETE, "Patient", "p-b", null);
    givenInScope("Patient", "p-b", "organization", false);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_OrganizationReadInScope_GrantsWithoutProbe() {
    givenRequest(RequestTypeEnum.GET, "Organization", "org-a", null);

    assertGranted(checker(SCOPE_A).checkAccess(request));
    verify(scopeService, never()).existsInScope(any(), any(), any(), any(), any());
  }

  @Test
  void checkAccess_ProbeFailsUpstream_DeniesWithUpstreamFailure() {
    givenRequest(RequestTypeEnum.GET, "Encounter", "enc-a", null);
    when(scopeService.existsInScope(any(), any(), any(), any(), any()))
        .thenThrow(new GatewayFhirSearch.UpstreamException("down"));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UPSTREAM_FAILURE);
  }

  // ---- Creates and updates ----

  @Test
  void checkAccess_CreatePatientInScope_Grants() {
    givenRequest(RequestTypeEnum.POST, "Patient", null, null);
    givenBody(patientManagedBy("org-a"));

    assertGranted(checker(SCOPE_A).checkAccess(request));
  }

  @Test
  void checkAccess_CreatePatientWithoutManagingOrganization_Denies() {
    givenRequest(RequestTypeEnum.POST, "Patient", null, null);
    givenBody(new Patient());

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_CreateEncounterForOutOfScopePatient_Denies() {
    givenRequest(RequestTypeEnum.POST, "Encounter", null, null);
    givenBody(encounterFor("Patient/p-b"));
    givenInScope("Patient", "p-b", "organization", false);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_CreateEncounterWithoutPatient_DeniesWithNoPatientReference() {
    givenRequest(RequestTypeEnum.POST, "Encounter", null, null);
    givenBody(new Encounter().setStatus(Encounter.EncounterStatus.PLANNED));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.NO_PATIENT_REFERENCE);
  }

  @Test
  void checkAccess_CreateObservationWithPractitionerPerformer_ChecksOnlyThePatient() {
    Observation observation = new Observation();
    observation.setSubject(new Reference("Patient/p-a"));
    observation.addPerformer(new Reference("Practitioner/pr-1"));
    givenRequest(RequestTypeEnum.POST, "Observation", null, null);
    givenBody(observation);
    givenInScope("Patient", "p-a", "organization", true);

    assertGranted(checker(SCOPE_A).checkAccess(request));
    verify(scopeService, never()).existsInScope(eq("Patient"), eq("pr-1"), any(), any(), any());
  }

  @Test
  void checkAccess_CreateOrganization_DeniesWithTypeNotScopable() {
    givenRequest(RequestTypeEnum.POST, "Organization", null, null);
    givenBody(new org.hl7.fhir.r4.model.Organization());

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.TYPE_NOT_SCOPABLE);
  }

  @Test
  void checkAccess_UpdateNewResourceWithInScopeBody_Grants() {
    givenRequest(RequestTypeEnum.PUT, "Encounter", "enc-new", null);
    givenBody(encounterFor("Patient/p-a"));
    givenInScope("Patient", "p-a", "organization", true);
    givenInScope("Encounter", "enc-new", "patient.organization", false);
    when(scopeService.exists("Encounter", "enc-new", search)).thenReturn(false);

    assertGranted(checker(SCOPE_A).checkAccess(request));
  }

  @Test
  void checkAccess_UpdateOfExistingOutOfScopeResource_Denies() {
    givenRequest(RequestTypeEnum.PUT, "Encounter", "enc-b", null);
    givenBody(encounterFor("Patient/p-a"));
    givenInScope("Patient", "p-a", "organization", true);
    givenInScope("Encounter", "enc-b", "patient.organization", false);
    when(scopeService.exists("Encounter", "enc-b", search)).thenReturn(true);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_UpdateMovingResourceToOtherOrgPatient_Denies() {
    givenRequest(RequestTypeEnum.PUT, "Encounter", "enc-a", null);
    givenBody(encounterFor("Patient/p-b"));
    givenInScope("Patient", "p-b", "organization", false);
    givenInScope("Encounter", "enc-a", "patient.organization", true);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_BodyTypeDiffersFromPath_DeniesWithUnsupported() {
    givenRequest(RequestTypeEnum.POST, "Encounter", null, null);
    givenBody(patientManagedBy("org-a"));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UNSUPPORTED);
  }

  // ---- Patches ----

  @Test
  void checkAccess_PatchEncounterInScope_Grants() {
    givenRequest(RequestTypeEnum.PATCH, "Encounter", "enc-a", null);
    givenJsonPatch("[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"finished\"}]");
    givenExisting("Encounter", "enc-a", "patient.organization", encounterFor("Patient/p-a"));
    givenInScope("Patient", "p-a", "organization", true);

    assertGranted(checker(SCOPE_A).checkAccess(request));
  }

  @Test
  void checkAccess_PatchMovingEncounterToOutOfScopePatient_Denies() {
    givenRequest(RequestTypeEnum.PATCH, "Encounter", "enc-a", null);
    givenJsonPatch(
        "[{\"op\":\"replace\",\"path\":\"/subject/reference\",\"value\":\"Patient/p-b\"}]");
    givenExisting("Encounter", "enc-a", "patient.organization", encounterFor("Patient/p-a"));
    givenInScope("Patient", "p-a", "organization", true);
    givenInScope("Patient", "p-b", "organization", false);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_PatchRemovingPatientReference_DeniesWithNoPatientReference() {
    givenRequest(RequestTypeEnum.PATCH, "Encounter", "enc-a", null);
    givenJsonPatch("[{\"op\":\"remove\",\"path\":\"/subject\"}]");
    givenExisting("Encounter", "enc-a", "patient.organization", encounterFor("Patient/p-a"));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.NO_PATIENT_REFERENCE);
  }

  @Test
  void checkAccess_PatchPatientDemographics_Grants() {
    givenRequest(RequestTypeEnum.PATCH, "Patient", "p-a", null);
    givenJsonPatch("[{\"op\":\"add\",\"path\":\"/gender\",\"value\":\"female\"}]");
    givenExisting("Patient", "p-a", "organization", patientManagedBy("org-a"));

    assertGranted(checker(SCOPE_A).checkAccess(request));
  }

  @Test
  void checkAccess_PatchMovingPatientToOtherOrganization_Denies() {
    givenRequest(RequestTypeEnum.PATCH, "Patient", "p-a", null);
    givenJsonPatch(
        "[{\"op\":\"replace\",\"path\":\"/managingOrganization/reference\","
            + "\"value\":\"Organization/org-b\"}]");
    givenExisting("Patient", "p-a", "organization", patientManagedBy("org-a"));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_PatchOfResourceOutsideScope_DeniesWithOutOfScope() {
    givenRequest(RequestTypeEnum.PATCH, "Patient", "p-b", null);
    givenJsonPatch("[{\"op\":\"add\",\"path\":\"/gender\",\"value\":\"female\"}]");

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_PatchThatCannotBeApplied_DeniesWithInvalidPatch() {
    givenRequest(RequestTypeEnum.PATCH, "Patient", "p-a", null);
    givenJsonPatch("[{\"op\":\"remove\",\"path\":\"/birthDate\"}]");
    givenExisting("Patient", "p-a", "organization", patientManagedBy("org-a"));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.INVALID_PATCH);
  }

  @Test
  void checkAccess_PatchUnscopedType_GrantsWithoutFetch() {
    givenRequest(RequestTypeEnum.PATCH, "Practitioner", "pr-1", null);
    givenJsonPatch("[{\"op\":\"add\",\"path\":\"/active\",\"value\":true}]");

    assertGranted(checker(SCOPE_A).checkAccess(request));
    verify(scopeService, never()).findInScope(any(), any(), any(), any(), any());
  }

  @Test
  void checkAccess_PatchRule4Type_DeniesWithTypeNotScopable() {
    givenRequest(RequestTypeEnum.PATCH, "Schedule", "s-1", null);
    givenJsonPatch("[{\"op\":\"add\",\"path\":\"/active\",\"value\":true}]");

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.TYPE_NOT_SCOPABLE);
  }

  @Test
  void groupWriteWithAllPatientMembersInScopeIsGranted() {
    givenRequest(RequestTypeEnum.PUT, "Group", "household-a", null);
    givenBody(groupOf("Patient/p-a", "Patient/p-a2", "RelatedPerson/rp-x"));
    givenInScope("Patient", "p-a", "organization", true);
    givenInScope("Patient", "p-a2", "organization", true);
    givenInScope("Group", "household-a", "member:Patient.organization", true);

    assertGranted(checker(SCOPE_A).checkAccess(request));

    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setFullUrl(PATIENT_URN)
        .setResource(patientManagedBy("org-a"))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Patient");
    bundle
        .addEntry()
        .setResource(groupOf(PATIENT_URN, "Patient/p-a"))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Group");
    givenBundle(bundle);

    assertGranted(checker(SCOPE_A).checkAccess(request));
  }

  @Test
  void groupWriteWithAnOutOfScopePatientMemberIsDenied() {
    givenRequest(RequestTypeEnum.POST, "Group", null, null);
    givenBody(groupOf("Patient/p-a", "Patient/p-b"));
    givenInScope("Patient", "p-a", "organization", true);
    givenInScope("Patient", "p-b", "organization", false);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void staffCannotRewriteOrDeleteAMixedOrganisationGroup() {
    givenInScope("Patient", "p-a", "organization", true);
    givenInScope("Patient", "p-b", "organization", false);
    givenInScope("Group", "mixed", "member:Patient.organization", true);
    givenExisting(
        "Group", "mixed", "member:Patient.organization", groupOf("Patient/p-a", "Patient/p-b"));

    givenRequest(RequestTypeEnum.PUT, "Group", "mixed", null);
    givenBody(groupOf("Patient/p-a"));
    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);

    givenRequest(RequestTypeEnum.PATCH, "Group", "mixed", null);
    givenJsonPatch("[{\"op\":\"add\",\"path\":\"/name\",\"value\":\"x\"}]");
    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);

    givenRequest(RequestTypeEnum.DELETE, "Group", "mixed", null);
    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void staffCanDeleteAGroupWhoseMembersAreAllInScope() {
    givenInScope("Patient", "p-a", "organization", true);
    givenInScope("Group", "own", "member:Patient.organization", true);
    givenExisting("Group", "own", "member:Patient.organization", groupOf("Patient/p-a"));

    givenRequest(RequestTypeEnum.DELETE, "Group", "own", null);

    assertGranted(checker(SCOPE_A).checkAccess(request));
  }

  @Test
  void taskWriteIsScopedByThePatientItIsFor() {
    givenInScope("Patient", "p-a", "organization", true);
    givenInScope("Patient", "p-b", "organization", false);

    givenRequest(RequestTypeEnum.PUT, "Task", "reminder-a", null);
    givenBody(taskFor("Patient/p-a"));
    assertGranted(checker(SCOPE_A).checkAccess(request));

    givenRequest(RequestTypeEnum.POST, "Task", null, null);
    givenBody(taskFor("Patient/p-b"));
    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);

    givenRequest(RequestTypeEnum.POST, "Task", null, null);
    givenBody(taskFor("Group/household-a"));
    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.NO_PATIENT_REFERENCE);

    givenRequest(RequestTypeEnum.POST, "Task", null, null);
    givenBody(taskFor("http://elsewhere.example/fhir/Patient/p-a"));
    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void staffCannotRewriteAnotherOrganisationsTask() {
    givenInScope("Patient", "p-a", "organization", true);
    givenInScope("Task", "foreign", "patient.organization", false);
    when(scopeService.exists("Task", "foreign", search)).thenReturn(true);

    givenRequest(RequestTypeEnum.PUT, "Task", "foreign", null);
    givenBody(taskFor("Patient/p-a"));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void taskForAPatientInTheSameTransactionNeedsThatPatient() {
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setFullUrl(PATIENT_URN)
        .setResource(patientManagedBy("org-a"))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Patient");
    bundle
        .addEntry()
        .setResource(taskFor(PATIENT_URN))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Task");
    givenBundle(bundle);
    assertGranted(checker(SCOPE_A).checkAccess(request));

    Bundle orphan = transaction();
    orphan
        .addEntry()
        .setResource(taskFor(PATIENT_URN))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Task");
    givenBundle(orphan);
    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void groupWriteWithNoPatientMemberIsDenied() {
    givenRequest(RequestTypeEnum.POST, "Group", null, null);
    givenBody(groupOf("RelatedPerson/rp-x"));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.NO_PATIENT_REFERENCE);
  }

  @Test
  void checkAccess_FhirPathPatch_DeniesWithUnsupported() {
    givenRequest(RequestTypeEnum.PATCH, "Patient", "p-a", null);
    when(request.getHeader("Content-Type")).thenReturn("application/fhir+json");

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UNSUPPORTED);
  }

  @Test
  void checkAccess_ConditionalPatch_DeniesWithUnsupported() {
    givenRequest(RequestTypeEnum.PATCH, "Patient", null, null);
    givenJsonPatch("[{\"op\":\"add\",\"path\":\"/gender\",\"value\":\"female\"}]");

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UNSUPPORTED);
  }

  @Test
  void checkAccess_PatchFetchFailsUpstream_DeniesWithUpstreamFailure() {
    givenRequest(RequestTypeEnum.PATCH, "Patient", "p-a", null);
    givenJsonPatch("[{\"op\":\"add\",\"path\":\"/gender\",\"value\":\"female\"}]");
    when(scopeService.findInScope(any(), any(), any(), any(), any()))
        .thenThrow(new GatewayFhirSearch.UpstreamException("down"));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UPSTREAM_FAILURE);
  }

  // ---- Unsupported interactions ----

  @Test
  void checkAccess_Operation_DeniesWithUnsupported() {
    givenRequest(RequestTypeEnum.GET, "Patient", "p-a", "$everything");

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UNSUPPORTED);
  }

  @Test
  void checkAccess_SystemLevelRequest_DeniesWithUnsupported() {
    givenRequest(RequestTypeEnum.GET, null, null, null);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UNSUPPORTED);
  }

  // ---- Bundles ----

  @Test
  void checkAccess_BundlePatientPlusEncounterForSamePatient_Grants() {
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setFullUrl(PATIENT_URN)
        .setResource(patientManagedBy("org-a"))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Patient");
    bundle
        .addEntry()
        .setResource(encounterFor(PATIENT_URN))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Encounter");
    givenBundle(bundle);

    assertGranted(checker(SCOPE_A).checkAccess(request));
    verify(scopeService, never()).existsInScope(any(), any(), any(), any(), any());
  }

  @Test
  void checkAccess_BundleEncounterForUnknownUrnPatient_Denies() {
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setResource(encounterFor(PATIENT_URN))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Encounter");
    givenBundle(bundle);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_BundleWithSearchEntry_Denies() {
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .getRequest()
        .setMethod(Bundle.HTTPVerb.GET)
        .setUrl("Encounter?status=planned");
    givenBundle(bundle);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UNSUPPORTED);
  }

  @Test
  void checkAccess_BundleOneEntryOutOfScope_DeniesWholeBundle() {
    Bundle bundle = transaction();
    bundle.addEntry().getRequest().setMethod(Bundle.HTTPVerb.DELETE).setUrl("Observation/obs-a");
    bundle.addEntry().getRequest().setMethod(Bundle.HTTPVerb.GET).setUrl("Encounter/enc-b");
    givenBundle(bundle);
    givenInScope("Observation", "obs-a", "patient.organization", true);
    givenInScope("Encounter", "enc-b", "patient.organization", false);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_BundleAllEntriesInScope_Grants() {
    Bundle bundle = transaction();
    bundle.addEntry().getRequest().setMethod(Bundle.HTTPVerb.GET).setUrl("/Encounter/enc-a");
    bundle.addEntry().getRequest().setMethod(Bundle.HTTPVerb.GET).setUrl("Patient/p-a/_history/2");
    givenBundle(bundle);
    givenInScope("Encounter", "enc-a", "patient.organization", true);
    givenInScope("Patient", "p-a", "organization", true);

    assertGranted(checker(SCOPE_A).checkAccess(request));
  }

  @Test
  void checkAccess_BundleConditionalDelete_Denies() {
    Bundle bundle = transaction();
    bundle.addEntry().getRequest().setMethod(Bundle.HTTPVerb.DELETE).setUrl("Patient?identifier=x");
    givenBundle(bundle);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UNSUPPORTED);
  }

  @Test
  void checkAccess_BundleJsonPatchEntryInScope_Grants() {
    Bundle bundle = transaction();
    addPatchEntry(
        bundle,
        "Encounter/enc-a",
        jsonPatchBinary("[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"finished\"}]"));
    givenBundle(bundle);
    givenExisting("Encounter", "enc-a", "patient.organization", encounterFor("Patient/p-a"));
    givenInScope("Patient", "p-a", "organization", true);

    assertGranted(checker(SCOPE_A).checkAccess(request));
  }

  @Test
  void checkAccess_BundleJsonPatchEntryMovingToOutOfScopePatient_Denies() {
    Bundle bundle = transaction();
    addPatchEntry(
        bundle,
        "Encounter/enc-a",
        jsonPatchBinary(
            "[{\"op\":\"replace\",\"path\":\"/subject/reference\",\"value\":\"Patient/p-b\"}]"));
    givenBundle(bundle);
    givenExisting("Encounter", "enc-a", "patient.organization", encounterFor("Patient/p-a"));
    givenInScope("Patient", "p-b", "organization", false);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.OUT_OF_SCOPE);
  }

  @Test
  void checkAccess_BundleFhirPathPatchEntry_DeniesWithUnsupported() {
    Bundle bundle = transaction();
    addPatchEntry(bundle, "Patient/p-a", new Parameters());
    givenBundle(bundle);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UNSUPPORTED);
  }

  @Test
  void checkAccess_BundlePatchOfResourceAlsoWrittenByAnotherEntry_DeniesWithUnsupported() {
    Encounter replacement = encounterFor("Patient/p-a");
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setResource(replacement)
        .getRequest()
        .setMethod(Bundle.HTTPVerb.PUT)
        .setUrl("Encounter/enc-a");
    addPatchEntry(
        bundle,
        "Encounter/enc-a",
        jsonPatchBinary("[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"finished\"}]"));
    givenBundle(bundle);
    givenExisting("Encounter", "enc-a", "patient.organization", encounterFor("Patient/p-a"));
    givenInScope("Encounter", "enc-a", "patient.organization", true);
    givenInScope("Patient", "p-a", "organization", true);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.UNSUPPORTED);
  }

  // ---- Audit ----

  @Test
  void getUserWho_ReturnsNonNullReference() {
    when(request.getHeader("Authorization"))
        .thenReturn(
            "Bearer "
                + TestJwts.encoded(
                    Map.of(
                        "sub", "user-1",
                        "iss", "https://issuer.example.com",
                        "preferred_username", "alice")));
    givenRequest(RequestTypeEnum.GET, "Practitioner", null, null);

    assertNotNull(checker(SCOPE_A).checkAccess(request).getUserWho(request));
  }

  // ---- Subscriptions ----

  @Test
  void nonAdminCannotCreateASubscription() {
    givenRequest(RequestTypeEnum.POST, "Subscription", null, null);
    givenBody(subscriptionTo("https://hooks.example/hook"));

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.TYPE_NOT_SCOPABLE);
  }

  @Test
  void adminSubscriptionToAnUnlistedHostIsRefused() {
    givenRequest(RequestTypeEnum.POST, "Subscription", null, null);
    givenBody(subscriptionTo("http://evil.example/hook"));

    assertDenied(checker(OrgScope.exempt()).checkAccess(request), DenyReason.SUBSCRIPTION_POLICY);
  }

  @Test
  void adminSubscriptionWithAPayloadIsRefused() {
    Subscription subscription = subscriptionTo("https://hooks.example/hook");
    subscription.getChannel().setPayload("application/fhir+json");
    givenRequest(RequestTypeEnum.POST, "Subscription", null, null);
    givenBody(subscription);

    assertDenied(checker(OrgScope.exempt()).checkAccess(request), DenyReason.SUBSCRIPTION_POLICY);
  }

  @Test
  void adminIdOnlySubscriptionToAnAllowedHostIsGranted() {
    givenRequest(RequestTypeEnum.POST, "Subscription", null, null);
    givenBody(subscriptionTo("https://hooks.example/hook"));

    assertGranted(checker(OrgScope.exempt()).checkAccess(request));
  }

  @Test
  void adminSubscriptionInABundleIsChecked() {
    Subscription subscription = subscriptionTo("https://hooks.example/hook");
    subscription.getChannel().setPayload("application/fhir+json");
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setResource(subscription)
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Subscription");
    givenBundle(bundle);

    assertDenied(checker(OrgScope.exempt()).checkAccess(request), DenyReason.SUBSCRIPTION_POLICY);
  }

  @Test
  void adminBundleEntryWithMismatchedUrlTypeIsDenied() {
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setResource(subscriptionTo("http://evil.example/"))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Observation");
    givenBundle(bundle);

    assertDenied(checker(OrgScope.exempt()).checkAccess(request), DenyReason.SUBSCRIPTION_POLICY);
  }

  @Test
  void adminBundleEntryWithAnOddUrlIsDenied() {
    for (String url : new String[] {"http://evil.example/Subscription", "Subscription%2F1", "/x"}) {
      Bundle bundle = transaction();
      bundle
          .addEntry()
          .setResource(subscriptionTo("https://hooks.example/hook"))
          .getRequest()
          .setMethod(Bundle.HTTPVerb.PUT)
          .setUrl(url);
      givenBundle(bundle);

      assertDenied(checker(OrgScope.exempt()).checkAccess(request), DenyReason.SUBSCRIPTION_POLICY);
    }
  }

  @Test
  void adminConditionalUpdateOfAPatientInABundleIsAllowed() {
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setResource(new Patient())
        .getRequest()
        .setMethod(Bundle.HTTPVerb.PUT)
        .setUrl("Patient?identifier=x");
    givenBundle(bundle);

    assertGranted(checker(OrgScope.exempt()).checkAccess(request));
  }

  @Test
  void adminSystemOperationIsNotParsedAsABundle() {
    givenRequest(RequestTypeEnum.POST, null, null, "$export");

    assertGranted(checker(OrgScope.exempt()).checkAccess(request));
  }

  @Test
  void adminConditionalEntryWithAMismatchedTypeIsDenied() {
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setResource(subscriptionTo("http://evil.example/"))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.PUT)
        .setUrl("Patient?identifier=x");
    givenBundle(bundle);

    assertDenied(checker(OrgScope.exempt()).checkAccess(request), DenyReason.SUBSCRIPTION_POLICY);
  }

  @Test
  void adminConditionalSubscriptionEntryIsDenied() {
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setResource(subscriptionTo("https://hooks.example/hook"))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.PUT)
        .setUrl("Subscription?criteria=x");
    givenBundle(bundle);

    assertDenied(checker(OrgScope.exempt()).checkAccess(request), DenyReason.SUBSCRIPTION_POLICY);
  }

  @Test
  void adminSubscriptionPutAndPatchAreChecked() {
    givenRequest(RequestTypeEnum.PUT, "Subscription", "s1", null);
    givenBody(subscriptionTo("http://evil.example/hook"));
    assertDenied(checker(OrgScope.exempt()).checkAccess(request), DenyReason.SUBSCRIPTION_POLICY);

    givenBody(subscriptionTo("https://hooks.example/hook"));
    assertGranted(checker(OrgScope.exempt()).checkAccess(request));

    givenRequest(RequestTypeEnum.PATCH, "Subscription", "s1", null);
    givenExistingSubscription("s1");
    givenJsonPatch(
        "[{\"op\":\"replace\",\"path\":\"/channel/endpoint\",\"value\":\"http://evil.example/\"}]");
    assertDenied(checker(OrgScope.exempt()).checkAccess(request), DenyReason.SUBSCRIPTION_POLICY);

    givenJsonPatch("[{\"op\":\"add\",\"path\":\"/reason\",\"value\":\"x\"}]");
    assertGranted(checker(OrgScope.exempt()).checkAccess(request));
  }

  @Test
  void nonAdminSubscriptionInABundleIsDenied() {
    Bundle bundle = transaction();
    bundle
        .addEntry()
        .setResource(subscriptionTo("https://hooks.example/hook"))
        .getRequest()
        .setMethod(Bundle.HTTPVerb.POST)
        .setUrl("Subscription");
    givenBundle(bundle);

    assertDenied(checker(SCOPE_A).checkAccess(request), DenyReason.TYPE_NOT_SCOPABLE);
  }

  @Test
  void patchWithAnotherWriteToTheSameSubscriptionIsDenied() {
    givenExistingSubscription("s1");
    Bundle bundle = transaction();
    addPatchEntry(
        bundle,
        "Subscription/s1",
        jsonPatchBinary("[{\"op\":\"add\",\"path\":\"/reason\",\"value\":\"x\"}]"));
    Subscription replacement = subscriptionTo("https://hooks.example/hook");
    bundle
        .addEntry()
        .setResource(replacement)
        .getRequest()
        .setMethod(Bundle.HTTPVerb.PUT)
        .setUrl("Subscription/s1");
    givenBundle(bundle);

    assertDenied(checker(OrgScope.exempt()).checkAccess(request), DenyReason.SUBSCRIPTION_POLICY);
  }

  // ---- Helpers ----

  private OrgScopedAccessChecker checker(OrgScope scope) {
    return new OrgScopedAccessChecker(
        roleChecker,
        scope,
        new OrgScopeRules(FHIR_CONTEXT),
        scopeService,
        search,
        PATIENT_FINDER,
        FHIR_CONTEXT,
        new SubscriptionPolicy(Set.of("hooks.example:443")));
  }

  // Uses the real RBAC checker, so roles come from iamProviderService.
  private AccessChecker factoryChecker(OrgScopeService service) {
    return new OrgScopedAccessChecker.Factory(iamProviderService, service)
        .create(
            TestJwts.decoded(Map.of("sub", "user-1", "iss", "https://issuer.example.com")),
            httpFhirClient,
            FHIR_CONTEXT,
            PATIENT_FINDER);
  }

  private void givenRequest(
      RequestTypeEnum method,
      @Nullable String type,
      @Nullable String id,
      @Nullable String operation) {
    when(request.getRequestType()).thenReturn(method);
    when(request.getResourceName()).thenReturn(type);
    when(request.getId()).thenReturn(id == null ? null : new IdType(type, id));
    when(request.getOperation()).thenReturn(operation);
    when(request.getRequestPath())
        .thenReturn(type == null ? "" : type + (id == null ? "" : "/" + id));
  }

  private void givenBody(Resource resource) {
    when(request.getCharset()).thenReturn(StandardCharsets.UTF_8);
    when(request.loadRequestContents())
        .thenReturn(
            FHIR_CONTEXT
                .newJsonParser()
                .encodeResourceToString(resource)
                .getBytes(StandardCharsets.UTF_8));
  }

  private void givenBundle(Bundle bundle) {
    givenRequest(RequestTypeEnum.POST, null, null, null);
    givenBody(bundle);
  }

  private void givenInScope(String type, String id, String param, boolean inScope) {
    when(scopeService.existsInScope(eq(type), eq(id), eq(param), any(), eq(search)))
        .thenReturn(inScope);
  }

  private void givenJsonPatch(String patch) {
    when(request.getHeader("Content-Type")).thenReturn("application/json-patch+json");
    when(request.getCharset()).thenReturn(StandardCharsets.UTF_8);
    when(request.loadRequestContents()).thenReturn(patch.getBytes(StandardCharsets.UTF_8));
  }

  private void givenExisting(String type, String id, String param, Resource resource) {
    resource.setId(type + "/" + id);
    when(scopeService.findInScope(eq(type), eq(id), eq(param), any(), eq(search)))
        .thenReturn(resource);
  }

  private static void addPatchEntry(Bundle bundle, String url, Resource body) {
    bundle.addEntry().setResource(body).getRequest().setMethod(Bundle.HTTPVerb.PATCH).setUrl(url);
  }

  private static Binary jsonPatchBinary(String patch) {
    return new Binary()
        .setContentType("application/json-patch+json")
        .setData(patch.getBytes(StandardCharsets.UTF_8));
  }

  private static Bundle transaction() {
    return new Bundle().setType(Bundle.BundleType.TRANSACTION);
  }

  private void givenExistingSubscription(String id) {
    Subscription existing = subscriptionTo("https://hooks.example/hook");
    existing.setId("Subscription/" + id);
    Bundle result = new Bundle().setType(Bundle.BundleType.SEARCHSET);
    result.addEntry().setResource(existing);
    when(search.search(anyString())).thenReturn(result);
  }

  private static Subscription subscriptionTo(String endpoint) {
    Subscription subscription = new Subscription();
    subscription.setCriteria("AuditEvent?");
    subscription
        .getChannel()
        .setType(Subscription.SubscriptionChannelType.RESTHOOK)
        .setEndpoint(endpoint);
    return subscription;
  }

  private static Patient patientManagedBy(String organizationId) {
    Patient patient = new Patient();
    patient.setManagingOrganization(new Reference("Organization/" + organizationId));
    return patient;
  }

  private static Group groupOf(String... members) {
    Group group = new Group();
    for (String member : members) {
      group.addMember().setEntity(new Reference(member));
    }
    return group;
  }

  private static Task taskFor(String reference) {
    Task task = new Task();
    task.setFor(new Reference(reference));
    return task;
  }

  private static Encounter encounterFor(String patientReference) {
    Encounter encounter = new Encounter().setStatus(Encounter.EncounterStatus.PLANNED);
    encounter.setSubject(new Reference(patientReference));
    return encounter;
  }

  private static RequestMutation mutationOf(AccessDecision decision) {
    assertTrue(decision.canAccess());
    RequestMutation mutation = decision.getRequestMutation(null);
    assertNotNull(mutation);
    return mutation;
  }

  private static void assertGranted(AccessDecision decision) {
    assertTrue(
        decision.canAccess(), () -> "denied: " + ((OrgScopedDecision) decision).getDenyReason());
  }

  private static void assertDenied(AccessDecision decision, DenyReason reason) {
    assertFalse(decision.canAccess());
    assertEquals(reason, ((OrgScopedDecision) decision).getDenyReason());
  }
}
