package com.mishcon.portal.request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import com.mishcon.portal.common.events.ProvisioningCompleted;
import com.mishcon.portal.common.events.ProvisioningRequested;
import com.mishcon.portal.common.events.Topics;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class JourneyTest {
    private static final LocalDate TODAY = LocalDate.parse("2026-12-21");

    @Mock RequestRepository repo;
    @Mock OpaClient opa;
    @Mock EventPublisher events;
    @Mock Clients clients;

    private RequestService service;

    @BeforeEach
    void setUp() {
        service = new RequestService(repo, opa, events, clients, new ObjectMapper(), "", "Europe/London");
    }

    // ---- joiner form ------------------------------------------------------------------

    @Test
    void joinerDetailsAreRequired() {
        ApiException error = assertThrows(ApiException.class, () ->
                RequestService.validateJoinerDetails(new RequestController.JoinerDetails(TODAY, "", "London", "MacBook"), TODAY));
        assertEquals("JOINER_DETAILS_REQUIRED", error.code());
    }

    @Test
    void startDateMustBeNearToday() {
        ApiException error = assertThrows(ApiException.class, () -> RequestService.validateJoinerDetails(
                new RequestController.JoinerDetails(TODAY.plusDays(181), "Engineer", "London", "MacBook"), TODAY));
        assertEquals("BAD_START_DATE", error.code());
    }

    @Test
    void laptopMustBeOneWeOffer() {
        ApiException error = assertThrows(ApiException.class, () -> RequestService.validateJoinerDetails(
                new RequestController.JoinerDetails(TODAY, "Engineer", "London", "Typewriter"), TODAY));
        assertEquals("BAD_EQUIPMENT", error.code());
    }

    // ---- joiner approval raises the plan's access ----------------------------------------

    @Test
    void approvingAJoinerRaisesTheirAccessFromThePlan() {
        AccessRequest journey = pending("ishaan", RequestService.JOINER_JOURNEY, "Start my joiner onboarding");
        journey.equipment = "MacBook";
        journey.startDate = TODAY;
        when(repo.findById(journey.seq)).thenReturn(Optional.of(journey));
        when(opa.require(anyMap())).thenReturn(new OpaClient.Decision(true, List.of(), List.of()));
        when(opa.query(eq("portal/lifecycle/joiner_plan"), anyMap())).thenReturn(Map.of("access", List.of(
                Map.of("catalogue", "workplace_catalogue", "capability", "Laptop", "option", "Windows laptop",
                        "choice", "equipment"),
                Map.of("catalogue", "iam_catalogue", "capability", "Add member to AD group", "option", "Add a member",
                        "group", "Product-Engineers"),
                Map.of("catalogue", "iam_catalogue", "capability", "Not offered", "option", "Anything"))));
        when(clients.catalogue("workplace_catalogue")).thenReturn(catalogue("workplace_catalogue", "Workplace",
                new Clients.CapabilityView("Laptop", "Low", List.of("Windows laptop", "MacBook"))));
        when(clients.catalogue("iam_catalogue")).thenReturn(catalogue("iam_catalogue", "Identity",
                new Clients.CapabilityView("Add member to AD group", "Low", List.of("Add a member"))));
        List<AccessRequest> saved = new ArrayList<>();
        AtomicLong seq = new AtomicLong(50);
        when(repo.saveAndFlush(any(AccessRequest.class))).thenAnswer(inv -> {
            AccessRequest r = inv.getArgument(0);
            r.seq = seq.incrementAndGet();
            saved.add(r);
            return r;
        });

        service.decide(journey.id(), "manpreet", ApprovalStep.Decision.APPROVED, null);

        assertEquals(2, saved.size());
        AccessRequest laptop = saved.get(0);
        assertEquals("MacBook", laptop.optionName);
        assertEquals(journey.id(), laptop.parentRequestId);
        assertEquals(AccessRequest.Status.PROVISIONING, laptop.status);
        assertEquals(ApprovalStep.Decision.APPROVED, laptop.steps.get(0).decision);
        AccessRequest group = saved.get(1);
        assertEquals("Product-Engineers", group.directoryGroupName);
        assertEquals("ishaan", group.directoryTargetUser);
        verify(events).audit(eq("system"), eq("journey.item_skipped"), eq(journey.id()), anyString());

        ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
        verify(events, org.mockito.Mockito.times(3)).publish(eq(Topics.PROVISIONING_REQUESTED), anyString(), published.capture());
        ProvisioningRequested own = (ProvisioningRequested) published.getAllValues().get(0);
        assertEquals(TODAY, own.journeyDate());
        assertEquals("manpreet", own.backupOwner());
    }

    @Test
    void approvingAnOrdinaryRequestRaisesNothingElse() {
        AccessRequest r = pending("aman", "Grant repository access", "Read access");
        when(repo.findById(r.seq)).thenReturn(Optional.of(r));
        when(opa.require(anyMap())).thenReturn(new OpaClient.Decision(true, List.of(), List.of()));

        service.decide(r.id(), "manpreet", ApprovalStep.Decision.APPROVED, null);

        verify(opa, never()).query(anyString(), anyMap());
        verify(repo, never()).saveAndFlush(any());
    }

    // ---- leavers --------------------------------------------------------------------------

    @Test
    void someoneWhoHasLeftCannotRaiseRequests() {
        AccessRequest leaver = leaver("shreya", AccessRequest.Status.REVOKED);
        when(repo.findByRequesterAndCapabilityOrderBySeqDesc("shreya", RequestService.LEAVER_JOURNEY))
                .thenReturn(List.of(leaver));

        ApiException error = assertThrows(ApiException.class, () -> service.create(new RequestController.CreateRequest(
                "app_engg_catalogue", "Grant repository access", "Read access", "Need it", "aman", true, 0, 0,
                null, null, null, null, null, List.of(), null, null), "shreya"));

        assertEquals("LEFT_ORGANISATION", error.code());
        verify(opa, never()).require(anyMap());
    }

    @Test
    void someoneWhoseLastDayHasPassedHasLeft() {
        AccessRequest leaver = leaver("shreya", AccessRequest.Status.ACTIVE);
        leaver.expiresAt = Instant.now().minusSeconds(60);
        when(repo.findByRequesterAndCapabilityOrderBySeqDesc("shreya", RequestService.LEAVER_JOURNEY))
                .thenReturn(List.of(leaver));

        assertTrue(service.leaverState("shreya").left());
    }

    @Test
    void aRequestFromSomeoneLeavingIsFlaggedForApprovers() {
        AccessRequest leaver = leaver("shreya", AccessRequest.Status.ACTIVE);
        leaver.expiresAt = Instant.now().plusSeconds(86_400);
        when(repo.findByRequesterAndCapabilityOrderBySeqDesc("shreya", RequestService.LEAVER_JOURNEY))
                .thenReturn(List.of(leaver));
        when(opa.require(anyMap())).thenReturn(new OpaClient.Decision(true, List.of(), List.of()));
        when(opa.decide(anyMap())).thenReturn(new OpaClient.Decision(true, List.of(), List.of("manpreet")));
        when(clients.catalogue("app_engg_catalogue")).thenReturn(catalogue("app_engg_catalogue", "Product",
                new Clients.CapabilityView("Grant repository access", "Medium", List.of("Read access"))));
        when(repo.findByRequesterAndCatalogueIdAndCapabilityAndOptionNameAndStatusIn(
                anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn(List.of());
        when(repo.saveAndFlush(any(AccessRequest.class))).thenAnswer(inv -> {
            AccessRequest r = inv.getArgument(0);
            r.seq = 60L;
            return r;
        });

        AccessRequest created = service.create(new RequestController.CreateRequest(
                "app_engg_catalogue", "Grant repository access", "Read access", "Handover", "aman", false, 0, 7,
                null, null, null, null, null, List.of(), null, null), "shreya");

        assertEquals(leaver.lastWorkingDay, created.requesterLeavingOn);
    }

    @Test
    void removingALeaversAccessCancelsWhatIsStillWaiting() {
        AccessRequest leaver = leaver("shreya", AccessRequest.Status.ACTIVE);
        AccessRequest waiting = pending("shreya", "Request a cloud role", "Reader");
        when(repo.findById(leaver.seq)).thenReturn(Optional.of(leaver));
        when(repo.findByRequesterAndStatusOrderBySeqAsc("shreya", AccessRequest.Status.PENDING_APPROVAL))
                .thenReturn(List.of(waiting));

        service.onProvisioningCompleted(new ProvisioningCompleted("evt", Instant.now(), leaver.id(), 1L,
                ProvisioningCompleted.Status.REVOKED, "Removed all access", null, null));

        assertEquals(AccessRequest.Status.REVOKED, leaver.status);
        assertNull(leaver.closedByRequestId);
        assertEquals(AccessRequest.Status.CANCELLED, waiting.status);
        assertEquals(leaver.id(), waiting.closedByRequestId);
        verify(events).resolveApproval("manpreet", waiting.id());
    }

    @Test
    void removingALeaversAccessAlsoCancelsMembershipsWaitingForKts() {
        AccessRequest leaver = leaver("shreya", AccessRequest.Status.ACTIVE);
        AccessRequest waiting = pending("shreya", "Add member to AD group", "Add a member");
        waiting.status = AccessRequest.Status.PENDING_KT;
        when(repo.findById(leaver.seq)).thenReturn(Optional.of(leaver));
        when(repo.findByRequesterAndStatusOrderBySeqAsc("shreya", AccessRequest.Status.PENDING_APPROVAL))
                .thenReturn(List.of());
        when(repo.findByRequesterAndStatusOrderBySeqAsc("shreya", AccessRequest.Status.PENDING_KT))
                .thenReturn(List.of(waiting));

        service.onProvisioningCompleted(new ProvisioningCompleted("evt", Instant.now(), leaver.id(), 1L,
                ProvisioningCompleted.Status.REVOKED, "Removed all access", null, null));

        assertEquals(AccessRequest.Status.CANCELLED, waiting.status);
        assertEquals(leaver.id(), waiting.closedByRequestId);
    }

    @Test
    void aRevocationCausedByALeaverIsLinkedToIt() {
        AccessRequest grant = pending("shreya", "Grant repository access", "Read access");
        grant.status = AccessRequest.Status.ACTIVE;
        when(repo.findById(grant.seq)).thenReturn(Optional.of(grant));

        service.onProvisioningCompleted(new ProvisioningCompleted("evt", Instant.now(), grant.id(), 1L,
                ProvisioningCompleted.Status.REVOKED, "Revoked", null, "REQ-1008"));

        assertEquals(AccessRequest.Status.REVOKED, grant.status);
        assertEquals("REQ-1008", grant.closedByRequestId);
    }

    // ---- helpers ----------------------------------------------------------------------------

    private static long nextSeq = 10;

    private static AccessRequest pending(String requester, String capability, String option) {
        AccessRequest r = new AccessRequest("people_lifecycle_catalogue", capability, option, requester, "manpreet",
                "Because", true, 0, 0, null, null, null, List.of());
        r.seq = nextSeq++;
        r.steps.add(new ApprovalStep(r, 0, "L1+L2", "manpreet"));
        return r;
    }

    private static AccessRequest leaver(String requester, AccessRequest.Status status) {
        AccessRequest r = pending(requester, RequestService.LEAVER_JOURNEY, "Submit my resignation");
        r.status = status;
        r.lastWorkingDay = TODAY.plusDays(7);
        return r;
    }

    private static Clients.CatalogueDetail catalogue(String id, String name, Clients.CapabilityView capability) {
        return new Clients.CatalogueDetail(new Clients.CatalogueView(id, name, "manpreet", "amit"),
                List.of(capability), null);
    }
}
