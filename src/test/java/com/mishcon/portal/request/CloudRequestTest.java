package com.mishcon.portal.request;

import static com.mishcon.portal.common.CloudCatalogue.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import com.mishcon.portal.common.events.ProvisioningCompleted;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

/** Raising and deciding Cloud &amp; Infrastructure requests. */
class CloudRequestTest {
    private static final Map<String, String> ENVIRONMENT = Map.of("environmentName", "orders-dev",
            "application", "Orders", "region", "UK South", "size", "Small");
    private final RequestRepository repo = mock(RequestRepository.class);
    private final OpaClient opa = mock(OpaClient.class);
    private final Clients clients = mock(Clients.class);
    private RequestService service;

    @BeforeEach
    void setUp() {
        service = new RequestService(repo, opa, mock(EventPublisher.class), clients, new ObjectMapper(), "super_admin_1",
                new Lifecycle(opa, repo, "Europe/London"), List.of());
        lenient().when(clients.catalogue(ID)).thenReturn(new Clients.CatalogueDetail(
                new Clients.CatalogueView(ID, "Cloud & Infrastructure", "manpreet", "amit"), List.of(
                new Clients.CapabilityView(PROVISION, "High", List.of(CREATE_DEV, CREATE_PROD, RESIZE, DECOMMISSION)),
                new Clients.CapabilityView(MANAGE_ACCESS, "High", List.of(GRANT_ACCESS, REVOKE_ACCESS, CHANGE_ROLE)),
                new Clients.CapabilityView(REQUEST_ROLE, "High", List.of("Reader", OWNER))), null));
        lenient().when(opa.getData(anyString())).thenAnswer(i ->
                i.<String>getArgument(0).startsWith("people/") ? Map.of("name", "Someone") : List.of());
        lenient().when(opa.decide(any())).thenAnswer(i -> new OpaClient.Decision(true, List.of(),
                List.of("L1".equals(i.<Map<String, Object>>getArgument(0).get("step")) ? "manpreet" : "amit")));
        lenient().when(repo.saveAndFlush(any())).thenAnswer(i -> {
            AccessRequest r = i.getArgument(0);
            r.seq = 1L;
            return r;
        });
    }

    @Test
    void bothManagersApproveAndTheDetailsAreKept() {
        AccessRequest r = create(PROVISION, CREATE_DEV, null, false, 1, ENVIRONMENT);

        assertEquals(List.of("manpreet", "amit"), r.steps.stream().map(s -> s.assignees).toList());
        assertEquals(ENVIRONMENT, r.details);
        assertNull(r.targetUser);
    }

    @Test
    void onlyAccessCanBeForSomeoneElse() {
        assertEquals("aman", create(REQUEST_ROLE, "Reader", "aman", false, 1, Map.of("account", "Test")).targetUser);
        assertEquals("BAD_TARGET_USER", refused(PROVISION, CREATE_DEV, "aman", false, 1, ENVIRONMENT));
    }

    @Test
    void anApproverDoesNotDecideTheirOwnAccess() {
        AccessRequest r = create(REQUEST_ROLE, OWNER, "manpreet", false, 1, Map.of("account", "Production"));
        assertEquals(List.of("super_admin_1", "amit"), r.steps.stream().map(s -> s.assignees).toList());

        lenient().when(repo.findById(1L)).thenReturn(Optional.of(r));
        assertEquals("OPA_DENIED", assertThrows(ApiException.class,
                () -> service.decide("REQ-1001", "manpreet", ApprovalStep.Decision.APPROVED, "")).code());
        assertEquals("BAD_DELEGATE", assertThrows(ApiException.class,
                () -> service.delegate("REQ-1001", "super_admin_1", "manpreet")).code());
        lenient().when(repo.findByStatusOrderBySeqDesc(AccessRequest.Status.PENDING_APPROVAL)).thenReturn(List.of(r));
        assertEquals(0, service.rerouteNow());
    }

    @Test
    void durationsFollowTheCard() {
        assertEquals("BAD_DURATION", refused(REQUEST_ROLE, "Reader", null, true, 0, Map.of("account", "Test")));
        assertEquals("BAD_DURATION", refused(REQUEST_ROLE, "Reader", null, false, 0, Map.of("account", "Test")));
        assertEquals("BAD_DURATION", refused(PROVISION, CREATE_PROD, null, false, 1, ENVIRONMENT));
        assertEquals("BAD_DURATION", refused(MANAGE_ACCESS, REVOKE_ACCESS, null, false, 1, Map.of("account", "Test")));
    }

    @Test
    void twoOpenRequestsCannotClaimTheSameName() {
        AccessRequest open = create(PROVISION, CREATE_DEV, null, false, 1, ENVIRONMENT);
        lenient().when(repo.findByCatalogueIdAndStatusIn(any(), any())).thenReturn(List.of(open));

        assertEquals("DUPLICATE_REQUEST", refused(PROVISION, CREATE_PROD, null, true, 0, ENVIRONMENT));
    }

    @Test
    void requestsThatCannotBeCarriedOutAreRefused() {
        doThrow(ApiException.conflict("NAME_TAKEN", "taken")).when(clients).checkCloud(any(), any(), any(), any());
        assertEquals("NAME_TAKEN", refused(PROVISION, CREATE_DEV, null, false, 1, ENVIRONMENT));

        doThrow(new ResourceAccessException("down")).when(clients).checkCloud(any(), any(), any(), any());
        assertEquals("CLOUD_CHECK_UNAVAILABLE", refused(PROVISION, CREATE_DEV, null, false, 1, ENVIRONMENT));
    }

    @Test
    void oneOffChangesCompleteAndTheRestStayActive() {
        assertEquals(AccessRequest.Status.COMPLETED, afterProvisioning(
                create(PROVISION, DECOMMISSION, null, true, 0, Map.of("environmentName", "orders-dev"))));
        assertEquals(AccessRequest.Status.ACTIVE, afterProvisioning(create(PROVISION, CREATE_DEV, null, false, 1, ENVIRONMENT)));
    }

    private AccessRequest.Status afterProvisioning(AccessRequest r) {
        r.status = AccessRequest.Status.PROVISIONING;
        lenient().when(repo.findById(1L)).thenReturn(Optional.of(r));
        service.onProvisioningCompleted(new ProvisioningCompleted("e", Instant.now(), "REQ-1001", 1,
                ProvisioningCompleted.Status.SUCCEEDED, "", null));
        return r.status;
    }

    private String refused(String capability, String option, String target, boolean permanent, int months,
                           Map<String, String> details) {
        return assertThrows(ApiException.class,
                () -> create(capability, option, target, permanent, months, details)).code();
    }

    private AccessRequest create(String capability, String option, String target, boolean permanent, int months,
                                 Map<String, String> details) {
        return service.create(new RequestController.CreateRequest(ID, capability, option, "Needed", "deepesh", permanent,
                months, 0, null, null, null, null, null, null, null, null, details, target), "shreya");
    }
}
