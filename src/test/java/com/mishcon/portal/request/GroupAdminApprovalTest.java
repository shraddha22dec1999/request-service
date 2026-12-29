package com.mishcon.portal.request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Who is asked to approve Product group access. */
class GroupAdminApprovalTest {
    private final RequestRepository repo = mock(RequestRepository.class);
    private final OpaClient opa = mock(OpaClient.class);
    private final EventPublisher events = mock(EventPublisher.class);
    private final Clients clients = mock(Clients.class);
    private RequestService service;

    @BeforeEach
    void setUp() {
        service = new RequestService(repo, opa, events, clients, new ObjectMapper(), "super_admin_1",
                new Lifecycle(opa, repo, "Europe/London"));
        lenient().when(clients.catalogue("app_engg_catalogue")).thenReturn(new Clients.CatalogueDetail(
                new Clients.CatalogueView("app_engg_catalogue", "Product", "manpreet", "amit"),
                List.of(new Clients.CapabilityView("Request Confluence space access", "Medium",
                        List.of("Read access", "Write access"))), null));
        lenient().when(clients.ensureProductGroup(anyString())).thenReturn(new Clients.GroupOwnerView("manpreet"));
        lenient().when(opa.getData(anyString())).thenAnswer(i ->
                i.<String>getArgument(0).startsWith("people/") ? Map.of("name", "Someone") : List.of());
        lenient().when(opa.decide(any())).thenReturn(new OpaClient.Decision(true, List.of(), List.of("amit")));
        lenient().when(repo.saveAndFlush(any())).thenAnswer(i -> {
            AccessRequest r = i.getArgument(0);
            r.seq = 1L;
            return r;
        });
    }

    @Test
    void theGroupAdminIsAskedAndNotified() {
        AccessRequest r = service.create(writeAccess("shraddha", 0, 10), "shraddha");

        assertEquals(1, r.steps.size());
        assertEquals("Group admin", r.steps.get(0).level);
        assertEquals("manpreet", r.steps.get(0).assignees);
        verify(events).notifyApproval(eq("manpreet"), eq("Approval needed"), anyString(), eq("REQ-1001"));
    }

    @Test
    void theAdminsManagerDecidesWhenTheAdminAsksOrTheAccessIsForThem() {
        assertEquals("amit", service.create(writeAccess("manpreet", 0, 10), "manpreet").steps.get(0).assignees);
        assertEquals("amit", service.create(writeAccess("manpreet", 0, 10), "shraddha").steps.get(0).assignees);
    }

    @Test
    void theAdminsManagerDecidesWhenTheAdminIsAway() {
        lenient().when(opa.getData("platform/inactive")).thenReturn(List.of("manpreet"));

        assertEquals("amit", service.create(writeAccess("shraddha", 0, 10), "shraddha").steps.get(0).assignees);
    }

    @Test
    void aWaitingRequestMovesOnWhenTheAdminLeaves() {
        AccessRequest r = service.create(writeAccess("shraddha", 0, 10), "shraddha");
        lenient().when(repo.findByStatusOrderBySeqDesc(AccessRequest.Status.PENDING_APPROVAL)).thenReturn(List.of(r));
        lenient().when(opa.getData("platform/leavers")).thenReturn(List.of("manpreet"));

        assertEquals(1, service.rerouteNow());
        assertEquals("amit", r.steps.get(0).assignees);
    }

    @Test
    void zeroMonthsAndZeroDaysIsRejected() {
        ApiException error = assertThrows(ApiException.class,
                () -> service.create(writeAccess("shraddha", 0, 0), "shraddha"));

        assertEquals("BAD_DURATION", error.code());
    }

    private static RequestController.CreateRequest writeAccess(String target, int months, int days) {
        return new RequestController.CreateRequest("app_engg_catalogue", "Request Confluence space access",
                "Write access", "Edit pages", "aman", false, months, days, null, null, null, null, null, null,
                null, null, Map.of("spaceName", "Product Docs"), target);
    }
}
