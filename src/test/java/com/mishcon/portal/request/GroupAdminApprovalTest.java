package com.mishcon.portal.request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

/** Who is asked to approve Product group access. */
class GroupAdminApprovalTest {
    private final RequestRepository repo = mock(RequestRepository.class);
    private final OpaClient opa = mock(OpaClient.class);
    private final EventPublisher events = mock(EventPublisher.class);
    private final Clients clients = mock(Clients.class);
    private static final List<String> REPOSITORIES = IntStream.rangeClosed(1, 11).mapToObj(i -> "repo-" + i).toList();
    private RequestService service;

    @BeforeEach
    void setUp() {
        service = new RequestService(repo, opa, events, clients, new ObjectMapper(), "super_admin_1",
                new Lifecycle(opa, repo, "Europe/London"), REPOSITORIES);
        lenient().when(clients.catalogue("app_engg_catalogue")).thenReturn(new Clients.CatalogueDetail(
                new Clients.CatalogueView("app_engg_catalogue", "Product", "manpreet", "amit"),
                List.of(new Clients.CapabilityView("Request Confluence space access", "Medium",
                        List.of("Read access", "Write access")),
                        new Clients.CapabilityView("Grant repository access", "Medium", List.of("Write access"))), null));
        lenient().when(clients.portalKtConfirmed(anyString())).thenReturn(true);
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
    void accessCannotBeRequestedBeforeTheKtIsConfirmed() {
        lenient().when(clients.portalKtConfirmed("shraddha")).thenReturn(false);

        assertEquals("KT_NOT_CONFIRMED", assertThrows(ApiException.class,
                () -> service.create(writeAccess("shraddha", 0, 10), "shraddha")).code());
        verify(repo, never()).saveAndFlush(any());
    }

    @Test
    void accessIsRefusedWhenTheKtCannotBeChecked() {
        lenient().when(clients.portalKtConfirmed("shraddha")).thenThrow(new ResourceAccessException("down"));

        assertEquals("KT_CHECK_UNAVAILABLE", assertThrows(ApiException.class,
                () -> service.create(writeAccess("shraddha", 0, 10), "shraddha")).code());
    }

    @Test
    void joinerAndLeaverRequestsDoNotWaitForTheKt() {
        for (String capability : List.of("Onboard a joiner", "Offboard a leaver", "Joiner journey", "Leaver journey")) {
            // Stops at the unknown card, which is after the KT check.
            assertEquals("BAD_CAPABILITY", assertThrows(ApiException.class, () -> service.create(
                    new RequestController.CreateRequest("app_engg_catalogue", capability, "x", "x", "aman", true, 0, 0,
                            null, null, null, null, null, null, null, null), "manpreet")).code());
        }
        verify(clients, never()).portalKtConfirmed(anyString());
    }

    @Test
    void zeroMonthsAndZeroDaysIsRejected() {
        ApiException error = assertThrows(ApiException.class,
                () -> service.create(writeAccess("shraddha", 0, 0), "shraddha"));

        assertEquals("BAD_DURATION", error.code());
    }

    @Test
    void tenRepositoriesAreOneRequestWithOneApproval() {
        AccessRequest r = service.create(repositories(String.join(",", REPOSITORIES.subList(0, 10))), "shraddha");

        assertEquals(1, r.steps.size());
        assertEquals("manpreet", r.steps.get(0).assignees);
        assertEquals(String.join(", ", REPOSITORIES.subList(0, 10)), r.details.get("repository"));
        verify(clients, times(10)).ensureProductGroup(anyString());
    }

    @Test
    void elevenNoneOrUnknownRepositoriesAreRejected() {
        assertEquals("TOO_MANY_REPOSITORIES", rejection(String.join(",", REPOSITORIES)));
        assertEquals("REQUEST_DETAILS_REQUIRED", rejection(" , "));
        assertEquals("UNKNOWN_REPOSITORY", rejection("repo-1,secret-repo"));
    }

    @Test
    void aRepositoryAlreadyRequestedForThePersonIsRejectedByName() {
        AccessRequest open = service.create(repositories("repo-1,repo-2"), "shraddha");
        lenient().when(repo.findByCatalogueIdAndCapabilityAndOptionNameAndStatusIn(anyString(), anyString(),
                anyString(), any())).thenReturn(List.of(open));

        ApiException error = assertThrows(ApiException.class,
                () -> service.create(repositories("repo-2,repo-3"), "deepesh"));

        assertEquals("Write access to repo-2 is already covered by REQ-1001.", error.getMessage());
        service.create(repositories("repo-3"), "deepesh");
    }

    private String rejection(String names) {
        return assertThrows(ApiException.class, () -> service.create(repositories(names), "shraddha")).code();
    }

    private static RequestController.CreateRequest repositories(String names) {
        return new RequestController.CreateRequest("app_engg_catalogue", "Grant repository access", "Write access",
                "Push code", "aman", true, 0, 0, null, null, null, null, null, null, null, null,
                Map.of("repository", names), "shraddha");
    }

    private static RequestController.CreateRequest writeAccess(String target, int months, int days) {
        return new RequestController.CreateRequest("app_engg_catalogue", "Request Confluence space access",
                "Write access", "Edit pages", "aman", false, months, days, null, null, null, null, null, null,
                null, null, Map.of("spaceName", "Product Docs"), target);
    }
}
