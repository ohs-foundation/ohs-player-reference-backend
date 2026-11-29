package dev.ohs.player.plugins;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.rest.api.RequestTypeEnum;
import com.google.fhir.gateway.HttpFhirClient;
import com.google.fhir.gateway.PatientFinderImp;
import com.google.fhir.gateway.interfaces.AccessChecker;
import com.google.fhir.gateway.interfaces.AccessDecision;
import com.google.fhir.gateway.interfaces.PatientFinder;
import com.google.fhir.gateway.interfaces.RequestDetailsReader;
import com.google.fhir.gateway.interfaces.RequestMutation;
import dev.ohs.player.fhir.GatewayFhirSearch;
import dev.ohs.player.fhir.OrgScopeService;
import dev.ohs.player.iam.IamProviderService;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Group;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Immunization;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.RelatedPerson;
import org.hl7.fhir.r4.model.Resource;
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
class HouseholdAccessCheckerTest {

  private static final FhirContext FHIR_CONTEXT = FhirContext.forR4Cached();
  private static final PatientFinder PATIENT_FINDER = PatientFinderImp.getInstance(FHIR_CONTEXT);

  @Mock private AccessChecker roleChecker;
  @Mock private GatewayFhirSearch search;
  @Mock private RequestDetailsReader request;
  @Mock private IamProviderService iamProviderService;
  @Mock private HttpFhirClient httpFhirClient;
  @Mock private OrgScopeService scopeService;

  private final List<Resource> store = new ArrayList<>();

  @BeforeEach
  void givenTwoHouseholds() {
    when(roleChecker.checkAccess(any())).thenReturn(new IamAccessDecision(true));
    when(search.searchAll(anyString())).thenAnswer(call -> query(call.getArgument(0)));
    when(search.search(anyString()))
        .thenAnswer(
            call -> {
              Bundle bundle = new Bundle();
              query(call.getArgument(0)).forEach(match -> bundle.addEntry().setResource(match));
              return bundle;
            });

    Patient father = new Patient();
    father.setId("father");
    father.addLink().setOther(new Reference("RelatedPerson/rp-father"));
    store.add(father);
    Patient mother = new Patient();
    mother.setId("mother");
    mother.addLink().setOther(new Reference("RelatedPerson/rp-mother"));
    store.add(mother);
    RelatedPerson motherOfBaby = new RelatedPerson(new Reference("Patient/baby"));
    motherOfBaby.setId("rp-mother");
    store.add(motherOfBaby);
    store.add(group("home", "RelatedPerson/rp-father", "father", "mother", "baby"));
    store.add(group("decoy", "RelatedPerson/rp-other", "other-parent", "other-baby"));
    store.add(immunization("imm-baby", "baby"));
    store.add(immunization("imm-other-baby", "other-baby"));
  }

  @Test
  void familyUserMayReadTheGroupTheyManageButNotAnother() {
    givenRequest(RequestTypeEnum.GET, "Group", "home");
    assertGranted(checker().checkAccess(request));

    givenRequest(RequestTypeEnum.GET, "Group", "decoy");
    assertDenied(checker().checkAccess(request));

    givenRequest(RequestTypeEnum.GET, "Group", null);
    RequestMutation mutation = mutationOf(checker().checkAccess(request));
    assertEquals(Map.of("_id", List.of("home")), mutation.getAdditionalQueryParams());
    assertTrue(mutation.getDiscardQueryParams().contains("_id"));
  }

  @Test
  void theParentWhoDoesNotManageTheHouseholdReadsItThroughTheirChild() {
    givenRequest(RequestTypeEnum.GET, "Group", "home");
    assertGranted(checker("mother").checkAccess(request));
    givenRequest(RequestTypeEnum.GET, "Group", "decoy");
    assertDenied(checker("mother").checkAccess(request));

    givenRequest(RequestTypeEnum.GET, "Group", null);
    assertEquals(
        Map.of("_id", List.of("home")),
        mutationOf(checker("mother").checkAccess(request)).getAdditionalQueryParams());

    givenRequest(RequestTypeEnum.GET, "Immunization", "imm-baby");
    assertGranted(checker("mother").checkAccess(request));
    givenRequest(RequestTypeEnum.GET, "Immunization", "imm-other-baby");
    assertDenied(checker("mother").checkAccess(request));
  }

  @Test
  void familyUserSearchesAreNarrowedToTheirHousehold() {
    givenRequest(RequestTypeEnum.GET, "Patient", null);
    RequestMutation patients = mutationOf(checker().checkAccess(request));
    assertEquals(Map.of("_id", List.of("baby,father,mother")), patients.getAdditionalQueryParams());
    assertTrue(patients.getDiscardQueryParams().contains("_id"));

    givenRequest(RequestTypeEnum.GET, "Immunization", null);
    RequestMutation immunizations = mutationOf(checker().checkAccess(request));
    assertEquals(
        Map.of("patient", List.of("Patient/baby,Patient/father,Patient/mother")),
        immunizations.getAdditionalQueryParams());
    assertTrue(immunizations.getDiscardQueryParams().contains("patient"));
  }

  @Test
  void familyUserMayNotReadADecoyHouseholdsMember() {
    givenRequest(RequestTypeEnum.GET, "Patient", "baby");
    assertGranted(checker().checkAccess(request));
    givenRequest(RequestTypeEnum.GET, "Patient", "other-baby");
    assertDenied(checker().checkAccess(request));

    givenRequest(RequestTypeEnum.GET, "Immunization", "imm-baby");
    assertGranted(checker().checkAccess(request));
    givenRequest(RequestTypeEnum.GET, "Immunization", "imm-other-baby");
    assertDenied(checker().checkAccess(request));
  }

  @Test
  void familyUserMayNotWrite() {
    for (RequestTypeEnum method :
        List.of(
            RequestTypeEnum.POST,
            RequestTypeEnum.PUT,
            RequestTypeEnum.PATCH,
            RequestTypeEnum.DELETE)) {
      givenRequest(method, "Patient", "baby");
      assertDenied(checker().checkAccess(request));
    }
    givenRequest(RequestTypeEnum.POST, null, null);
    assertDenied(checker().checkAccess(request));
  }

  @Test
  void staffTokensStillGetTheOrgChecker() {
    assertInstanceOf(
        OrgScopedAccessChecker.class, factoryChecker(Map.of("fhirUser", "Practitioner/p1")));
    assertInstanceOf(OrgScopedAccessChecker.class, factoryChecker(Map.of()));
    assertInstanceOf(
        HouseholdAccessChecker.class, factoryChecker(Map.of("fhirUser", "Patient/father")));
  }

  @Test
  void searchesWithIncludeFamilyParametersAreDenied() {
    for (String[] search :
        new String[][] {
          {"Medication", "_revinclude"},
          {"Practitioner", "_revinclude"},
          {"Patient", "_include:iterate"},
          {"Immunization", "_revinclude:iterate"},
          {"Patient", "_has:Immunization:patient:status"},
          {"Group", "_include:recurse"},
          {"Patient", "_contained"},
          {"Practitioner", "_Include"}
        }) {
      givenRequest(RequestTypeEnum.GET, search[0], null);
      when(request.getParameters()).thenReturn(Map.of(search[1], new String[] {"*"}));
      assertDenied(checker().checkAccess(request));
    }
    givenRequest(RequestTypeEnum.GET, "Patient", null);
    when(request.getParameters()).thenReturn(Map.of("name", new String[] {"x"}));
    assertGranted(checker().checkAccess(request));
  }

  @Test
  void malformedPatientClaimGetsNothing() {
    when(iamProviderService.extractRolesFromToken(any())).thenReturn(Set.of("GET_PATIENT"));
    for (String fhirUser : List.of("Patient/", "Patient/a,b", "Patient/a b")) {
      givenRequest(RequestTypeEnum.GET, "Patient", null);
      assertDenied(factoryChecker(Map.of("fhirUser", fhirUser)).checkAccess(request));
    }
  }

  @Test
  void emptyHouseholdSeesOnlyOwnPatient() {
    store.removeIf(resource -> resource instanceof Group);
    givenRequest(RequestTypeEnum.GET, "Patient", "father");
    assertGranted(checker().checkAccess(request));
    givenRequest(RequestTypeEnum.GET, "Patient", "baby");
    assertDenied(checker().checkAccess(request));
    givenRequest(RequestTypeEnum.GET, "Group", null);
    assertDenied(checker().checkAccess(request));
    givenRequest(RequestTypeEnum.GET, "Immunization", null);
    assertDenied(checker().checkAccess(request));
  }

  private HouseholdAccessChecker checker() {
    return checker("father");
  }

  private HouseholdAccessChecker checker(String patientId) {
    return new HouseholdAccessChecker(roleChecker, patientId, search, FHIR_CONTEXT);
  }

  private AccessChecker factoryChecker(Map<String, Object> extraClaims) {
    Map<String, Object> claims = new HashMap<>(extraClaims);
    claims.put("sub", "user-1");
    claims.put("iss", "https://issuer.example.com");
    return new OrgScopedAccessChecker.Factory(iamProviderService, scopeService)
        .create(TestJwts.decoded(claims), httpFhirClient, FHIR_CONTEXT, PATIENT_FINDER);
  }

  private List<Resource> query(String url) {
    int queryStart = url.indexOf('?');
    String type = url.substring(0, queryStart);
    List<Resource> matches = new ArrayList<>();
    for (Resource resource : store) {
      boolean matching = resource.fhirType().equals(type);
      for (String pair : url.substring(queryStart + 1).split("&")) {
        String[] keyValue = pair.split("=", 2);
        Set<String> values =
            Set.of(URLDecoder.decode(keyValue[1], StandardCharsets.UTF_8).split(","));
        switch (keyValue[0]) {
          case "_id":
            matching &= values.contains(resource.getIdElement().getIdPart());
            break;
          case "managing-entity":
            matching &=
                resource instanceof Group
                    && values.contains(((Group) resource).getManagingEntity().getReference());
            break;
          case "member":
            matching &=
                resource instanceof Group
                    && ((Group) resource)
                        .getMember().stream()
                            .anyMatch(member -> values.contains(member.getEntity().getReference()));
            break;
          case "patient":
            matching &=
                resource instanceof Immunization
                    && values.contains(((Immunization) resource).getPatient().getReference());
            break;
          default:
            break;
        }
      }
      if (matching) {
        matches.add(resource);
      }
    }
    return matches;
  }

  private static Group group(String id, String managingEntity, String... members) {
    Group group = new Group();
    group.setId(id);
    group.setManagingEntity(new Reference(managingEntity));
    for (String member : members) {
      group.addMember().setEntity(new Reference("Patient/" + member));
    }
    return group;
  }

  private static Immunization immunization(String id, String patient) {
    Immunization immunization = new Immunization();
    immunization.setId(id);
    immunization.setPatient(new Reference("Patient/" + patient));
    return immunization;
  }

  private void givenRequest(RequestTypeEnum method, @Nullable String type, @Nullable String id) {
    when(request.getRequestType()).thenReturn(method);
    when(request.getResourceName()).thenReturn(type);
    when(request.getId()).thenReturn(id == null ? null : new IdType(type, id));
    when(request.getRequestPath())
        .thenReturn(type == null ? "" : type + (id == null ? "" : "/" + id));
  }

  private static RequestMutation mutationOf(AccessDecision decision) {
    assertTrue(decision.canAccess());
    RequestMutation mutation = decision.getRequestMutation(null);
    assertNotNull(mutation);
    return mutation;
  }

  private static void assertGranted(AccessDecision decision) {
    assertTrue(decision.canAccess());
  }

  private static void assertDenied(AccessDecision decision) {
    assertFalse(decision.canAccess());
  }
}
