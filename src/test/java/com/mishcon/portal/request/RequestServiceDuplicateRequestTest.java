package com.mishcon.portal.request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import com.mishcon.portal.common.ProductAccessGroups;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class RequestServiceDuplicateRequestTest {
    private static final String REQUESTER = "shraddha";
    private static final String CATALOGUE = "app_engg_catalogue";
    private static final String CAPABILITY = "Grant repository access";
    private static final String OPTION = "Write access";
    private static final Map<String, String> DETAILS = Map.of("repository", "product-services");

    @Mock RequestRepository repo;
    @Mock OpaClient opa;
    @Mock EventPublisher events;
    @Mock Clients clients;

    private RequestService service;

    @BeforeEach
    void setUp() {
        service = new RequestService(repo, opa, events, clients, new ObjectMapper(), "",
                new Lifecycle(opa, repo, "Europe/London"), List.of("product-services"));
        when(opa.require(any())).thenReturn(new OpaClient.Decision(true, List.of(), List.of()));
        when(clients.portalKtConfirmed(REQUESTER)).thenReturn(true);
        when(clients.catalogue(CATALOGUE)).thenReturn(new Clients.CatalogueDetail(
                new Clients.CatalogueView(CATALOGUE, "Product", "manpreet", "amit"),
                List.of(new Clients.CapabilityView(CAPABILITY, "Medium", List.of(OPTION))), null));
        lenient().when(opa.getData("people/" + REQUESTER)).thenReturn(Map.of("name", "Shraddha"));
    }

    @Test
    void blocksAnUnexpiredActiveDuplicate() {
        AccessRequest existing = existing(AccessRequest.Status.ACTIVE, Instant.now().plusSeconds(3600));
        stubExisting(existing);

        ApiException error = assertThrows(ApiException.class, () -> service.create(input(), REQUESTER));

        assertEquals("DUPLICATE_REQUEST", error.code());
        verify(repo, never()).saveAndFlush(any(AccessRequest.class));
    }

    @Test
    void blocksARequestThatIsStillAwaitingApproval() {
        stubExisting(existing(AccessRequest.Status.PENDING_APPROVAL, null));

        ApiException error = assertThrows(ApiException.class, () -> service.create(input(), REQUESTER));

        assertEquals("DUPLICATE_REQUEST", error.code());
        verify(repo, never()).saveAndFlush(any(AccessRequest.class));
    }

    @Test
    void permitsARequestAfterThePreviousAccessExpires() {
        stubExisting(existing(AccessRequest.Status.ACTIVE, Instant.now().minusSeconds(1)));
        when(clients.ensureProductGroup(any())).thenReturn(new Clients.GroupOwnerView("manpreet"));
        when(repo.saveAndFlush(any(AccessRequest.class))).thenAnswer(invocation -> {
            AccessRequest created = invocation.getArgument(0);
            created.seq = 100L;
            return created;
        });

        AccessRequest created = service.create(input(), REQUESTER);

        assertEquals("REQ-1100", created.id());
        verify(repo).saveAndFlush(any(AccessRequest.class));
    }

    private void stubExisting(AccessRequest existing) {
        when(repo.findByRequesterAndCatalogueIdAndCapabilityAndOptionNameAndStatusIn(
                eq(REQUESTER), eq(CATALOGUE), eq(CAPABILITY), eq(OPTION), anyList())).thenReturn(List.of(existing));
    }

    private static AccessRequest existing(AccessRequest.Status status, Instant expiresAt) {
        AccessRequest request = new AccessRequest(CATALOGUE, CAPABILITY, OPTION, REQUESTER, "aman",
                "Project", false, 1, 0, ProductAccessGroups.forRequest(CAPABILITY, OPTION, DETAILS), null,
                REQUESTER, List.of(), REQUESTER, DETAILS);
        request.status = status;
        request.expiresAt = expiresAt;
        return request;
    }

    private static RequestController.CreateRequest input() {
        return new RequestController.CreateRequest(CATALOGUE, CAPABILITY, OPTION, "Project", "aman",
                false, 1, 0, null, null, null, null, null, List.of(), null, null,
                DETAILS, REQUESTER);
    }
}
