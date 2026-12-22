package com.mishcon.portal.request;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import com.mishcon.portal.common.events.ProvisioningCompleted;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class LeaverAndRevocationTest {
    private static final ZoneId LONDON = ZoneId.of("Europe/London");

    @Mock RequestRepository repo;
    @Mock OpaClient opa;
    @Mock EventPublisher events;
    @Mock Clients clients;

    private RequestService service;

    @BeforeEach
    void setUp() {
        service = new RequestService(repo, opa, events, clients, new ObjectMapper(), "", "Europe/London");
    }

    // ---- last working day ---------------------------------------------------------

    @Test
    void leaverKeepsAccessUntilMidnightAfterTheLastWorkingDayInWinter() {
        assertEquals(Instant.parse("2026-12-25T00:00:00Z"),
                RequestService.leaverAccessEndsAt(LocalDate.parse("2026-12-24"), LONDON));
    }

    @Test
    void leaverKeepsAccessUntilMidnightAfterTheLastWorkingDayInSummerTime() {
        // Midnight in London during BST is 23:00 UTC the same day.
        assertEquals(Instant.parse("2026-07-10T23:00:00Z"),
                RequestService.leaverAccessEndsAt(LocalDate.parse("2026-07-10"), LONDON));
    }

    @Test
    void lastWorkingDayIsComparedWithTodayInTheFirmsTimeZone() {
        LocalDate today = LocalDate.parse("2026-12-21");
        assertDoesNotThrow(() -> RequestService.validateDirectoryRequest(leaver(today), today));
        ApiException error = assertThrows(ApiException.class,
                () -> RequestService.validateDirectoryRequest(leaver(today.minusDays(1)), today));
        assertEquals("BAD_LAST_WORKING_DAY", error.code());
    }

    // ---- REVOKED ------------------------------------------------------------------

    @Test
    void aRevocationMovesAnActiveRequestToRevoked() {
        AccessRequest active = stored(AccessRequest.Status.ACTIVE);

        service.onProvisioningCompleted(completed(active, ProvisioningCompleted.Status.REVOKED));

        assertEquals(AccessRequest.Status.REVOKED, active.status);
        verify(repo).save(active);
        verify(events).audit(eq("system"), eq("request.status_changed"), eq(active.id()), any());
    }

    @Test
    void aRevocationDoesNotTouchARequestThatIsNotActive() {
        AccessRequest rejected = stored(AccessRequest.Status.REJECTED);

        service.onProvisioningCompleted(completed(rejected, ProvisioningCompleted.Status.REVOKED));

        assertEquals(AccessRequest.Status.REJECTED, rejected.status);
        verify(repo, never()).save(any());
    }

    @Test
    void aRepublishedGrantDoesNotReviveARevokedRequest() {
        AccessRequest revoked = stored(AccessRequest.Status.REVOKED);

        service.onProvisioningCompleted(completed(revoked, ProvisioningCompleted.Status.SUCCEEDED));

        assertEquals(AccessRequest.Status.REVOKED, revoked.status);
    }

    // ---- PENDING_KT ------------------------------------------------------------------

    @Test
    void aMembershipWaitingForKtsIsPendingNotFailed() {
        AccessRequest provisioning = stored(AccessRequest.Status.PROVISIONING);

        service.onProvisioningCompleted(completed(provisioning, ProvisioningCompleted.Status.PENDING_KT));

        assertEquals(AccessRequest.Status.PENDING_KT, provisioning.status);
        verify(repo).save(provisioning);
    }

    @Test
    void aPendingKtMembershipBecomesActiveOnceGranted() {
        AccessRequest pending = stored(AccessRequest.Status.PENDING_KT);

        service.onProvisioningCompleted(completed(pending, ProvisioningCompleted.Status.SUCCEEDED));

        assertEquals(AccessRequest.Status.ACTIVE, pending.status);
    }

    @Test
    void theStatusConstraintAllowsEveryStatus() {
        String sql = StatusConstraintMigration.sql();
        for (AccessRequest.Status status : AccessRequest.Status.values()) {
            assertTrue(sql.contains("'" + status.name() + "'"), status.name());
        }
    }

    private AccessRequest stored(AccessRequest.Status status) {
        AccessRequest request = new AccessRequest("app_engg_catalogue", "Grant repository access", "Read access",
                "aman", "shreya", "Project", true, 0, 0, null, null, null, List.of());
        request.seq = 7L;
        request.status = status;
        when(repo.findById(7L)).thenReturn(Optional.of(request));
        return request;
    }

    private static ProvisioningCompleted completed(AccessRequest request, ProvisioningCompleted.Status status) {
        return new ProvisioningCompleted("evt", Instant.now(), request.id(), 1L, status, "done", null, null);
    }

    private static RequestController.CreateRequest leaver(LocalDate lastWorkingDay) {
        return new RequestController.CreateRequest("people_lifecycle_catalogue", "Leaver journey",
                "Submit my resignation", "Moving on", "shreya", false, 0, 0, null, null, null, null,
                null, List.of(), lastWorkingDay, null);
    }
}
