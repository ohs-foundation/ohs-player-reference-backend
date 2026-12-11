package dev.ohs.player.plugins;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.api.RequestTypeEnum;
import com.google.fhir.gateway.interfaces.AccessChecker;
import com.google.fhir.gateway.interfaces.AccessDecision;
import com.google.fhir.gateway.interfaces.RequestDetailsReader;
import com.google.fhir.gateway.interfaces.RequestMutation;
import dev.ohs.player.fhir.GatewayFhirSearch;
import dev.ohs.player.plugins.OrgScopeRules.ScopeParam;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.hl7.fhir.instance.model.api.IIdType;
import org.hl7.fhir.r4.model.Group;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.RelatedPerson;
import org.hl7.fhir.r4.model.Resource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Read-only access for a Patient user to their household, on top of the role checks of {@link
 * OhsPlayerAccessChecker}. {@link OrgScopedAccessChecker.Factory} returns it for tokens whose
 * {@code fhirUser} claim names a {@code Patient}.
 *
 * <p>The household is found from the caller's Patient: the RelatedPersons in {@code
 * Patient.link.other}, the Groups whose {@code managingEntity} is one of them or that have one of
 * their {@code patient}s as a member, and the Patients that are members of those Groups. So both
 * parents read their child's household, whichever one the registration named its manager; sharing
 * it stays with the manager, as no write passes here. The caller may read:
 *
 * <ul>
 *   <li>those Groups, and the Patients that are members, plus their own Patient;
 *   <li>types with a Patient-only {@code patient} search parameter (see {@link OrgScopeRules}),
 *       where the resource's Patient is a member;
 *   <li>the shared reference types in {@link OrgScopeRules#UNSCOPED_TYPES}.
 * </ul>
 *
 * <p>Searches are narrowed by injecting the matching parameter. Everything else is denied: every
 * write, Bundle, {@code $operation} and history request.
 */
public class HouseholdAccessChecker implements AccessChecker {

  private static final Logger logger = LoggerFactory.getLogger(HouseholdAccessChecker.class);

  private static final String PATIENT = "Patient";
  private static final String GROUP = "Group";
  private static final String RELATED_PERSON = "RelatedPerson";

  private final AccessChecker roleChecker;
  private final String patientId;
  private final GatewayFhirSearch search;
  private final OrgScopeRules rules;

  HouseholdAccessChecker(
      AccessChecker roleChecker,
      String patientId,
      GatewayFhirSearch search,
      FhirContext fhirContext) {
    this.roleChecker = roleChecker;
    this.patientId = patientId;
    this.search = search;
    this.rules = new OrgScopeRules(fhirContext);
  }

  /** The ids the caller may read, resolved once per request. */
  private static final class Household {
    final Set<String> relatedPersons = new TreeSet<>();
    final Set<String> groups = new TreeSet<>();
    final Set<String> members = new TreeSet<>();
    final Set<String> readablePatients = new TreeSet<>();
  }

  @Override
  public AccessDecision checkAccess(RequestDetailsReader request) {
    String description = request.getRequestType() + " " + request.getRequestPath();
    if (!roleChecker.checkAccess(request).canAccess()) {
      return deny(description, "role missing");
    }
    String type = request.getResourceName();
    if (request.getRequestType() != RequestTypeEnum.GET
        || type == null
        || request.getOperation() != null) {
      return deny(description, "only reads and searches of a resource type are allowed");
    }
    String unscopable = OrgScopeRules.unscopableParameter(request.getParameters());
    if (unscopable != null) {
      return deny(description, "unscopable search parameter " + unscopable);
    }
    String id = request.getId() == null ? null : request.getId().getIdPart();
    try {
      return check(type, id, description);
    } catch (GatewayFhirSearch.UpstreamException e) {
      logger.warn("Household check failed upstream for {}", description, e);
      return deny(description, "upstream failure");
    }
  }

  private AccessDecision check(String type, @Nullable String id, String description) {
    if (OrgScopeRules.UNSCOPED_TYPES.contains(type)) {
      return HouseholdDecision.grant();
    }
    Household household = resolveHousehold();
    if (GROUP.equals(type)) {
      if (household.groups.isEmpty()) {
        return deny(description, "no household");
      }
      return id == null
          ? narrow(description, "_id", String.join(",", household.groups))
          : decide(description, household.groups.contains(id));
    }
    if (PATIENT.equals(type)) {
      return id == null
          ? narrow(description, "_id", String.join(",", household.readablePatients))
          : decide(description, household.readablePatients.contains(id));
    }
    ScopeParam scopeParam = rules.scopeParamFor(type);
    if (scopeParam.kind() != ScopeParam.Kind.PARAM
        || !OrgScopeRules.PATIENT_ORGANIZATION.equals(scopeParam.param())) {
      return deny(description, "type is not readable by a household member");
    }
    if (household.members.isEmpty()) {
      return deny(description, "no household");
    }
    String patients = references(PATIENT, household.members);
    return id == null
        ? narrow(description, "patient", patients)
        : decide(description, hasMatch(type, id, patients));
  }

  private Household resolveHousehold() {
    Household household = new Household();
    household.readablePatients.add(patientId);
    for (Resource patient : search.searchAll("Patient?_id=" + encode(patientId))) {
      for (Patient.PatientLinkComponent link : ((Patient) patient).getLink()) {
        idOf(link.getOther(), RELATED_PERSON, household.relatedPersons);
      }
    }
    if (household.relatedPersons.isEmpty()) {
      return household;
    }
    String parents = references(RELATED_PERSON, household.relatedPersons);
    Set<String> children = new TreeSet<>();
    for (Resource related :
        search.searchAll(
            "RelatedPerson?_id=" + encode(String.join(",", household.relatedPersons)))) {
      idOf(((RelatedPerson) related).getPatient(), PATIENT, children);
    }
    List<Resource> groups =
        new ArrayList<>(search.searchAll("Group?managing-entity=" + encode(parents)));
    if (!children.isEmpty()) {
      groups.addAll(search.searchAll("Group?member=" + encode(references(PATIENT, children))));
    }
    for (Resource group : groups) {
      household.groups.add(group.getIdElement().getIdPart());
      for (Group.GroupMemberComponent member : ((Group) group).getMember()) {
        idOf(member.getEntity(), PATIENT, household.members);
      }
    }
    household.readablePatients.addAll(household.members);
    return household;
  }

  private static void idOf(Reference reference, String type, Set<String> ids) {
    IIdType element = reference.getReferenceElement();
    if (type.equals(element.getResourceType()) && !element.isAbsolute() && element.hasIdPart()) {
      ids.add(element.getIdPart());
    }
  }

  private boolean hasMatch(String type, String id, String patients) {
    String url = type + "?_id=" + encode(id) + "&patient=" + encode(patients) + "&_count=1";
    return !search.search(url).getEntry().isEmpty();
  }

  private static String references(String type, Set<String> ids) {
    return ids.stream().map(id -> type + "/" + id).collect(Collectors.joining(","));
  }

  /**
   * The caller's own {@code param} filter is replaced by the household scope, not intersected. The
   * result can be wider than the caller asked for within the household, never outside it.
   */
  private AccessDecision narrow(String description, String param, String value) {
    if (value.isEmpty()) {
      return deny(description, "no household");
    }
    List<String> discard = new ArrayList<>(OrgScopeRules.DISCARD_PARAMS);
    discard.add(param);
    return HouseholdDecision.grant(
        RequestMutation.builder()
            .additionalQueryParams(Map.of(param, List.of(value)))
            .discardQueryParams(discard)
            .build());
  }

  private static AccessDecision decide(String description, boolean inHousehold) {
    return inHousehold ? HouseholdDecision.grant() : deny(description, "outside the household");
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static AccessDecision deny(String description, String reason) {
    logger.info("Household access denied ({}): {}", reason, description);
    return HouseholdDecision.deny();
  }

  /** A grant or deny that audits like {@link IamAccessDecision}, plus the filter for a search. */
  private static final class HouseholdDecision extends IamAccessDecision {

    private final @Nullable RequestMutation mutation;

    private HouseholdDecision(boolean granted, @Nullable RequestMutation mutation) {
      super(granted);
      this.mutation = mutation;
    }

    static HouseholdDecision grant() {
      return new HouseholdDecision(true, null);
    }

    static HouseholdDecision grant(RequestMutation mutation) {
      return new HouseholdDecision(true, mutation);
    }

    static HouseholdDecision deny() {
      return new HouseholdDecision(false, null);
    }

    @Override
    public @Nullable RequestMutation getRequestMutation(RequestDetailsReader requestDetailsReader) {
      return mutation;
    }
  }
}
