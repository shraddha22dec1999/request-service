package com.mishcon.portal.request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.mishcon.portal.common.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;

class AccessRequestTest {
    @Test
    void backupOwnerMustBeDifferentFromRequester() {
        ApiException error = assertThrows(ApiException.class, () -> RequestService.validateBackupOwner("aman", "Aman"));
        assertEquals("INVALID_BACKUP_OWNER", error.code());
        assertDoesNotThrow(() -> RequestService.validateBackupOwner("aman", "shraddha"));
    }

    @Test
    void idRoundTrips() {
        AccessRequest r = new AccessRequest("c", "cap", "opt", "u", "b", "j", true, 0, 0,
                null, null, null, null);
        r.seq = 45L;
        assertEquals("REQ-1045", r.id());
        assertEquals(45L, AccessRequest.seqOf("REQ-1045"));
        assertEquals(-1L, AccessRequest.seqOf("nonsense"));
    }

    @Test
    void currentIsTheFirstUndecidedStep() {
        AccessRequest r = new AccessRequest("c", "cap", "opt", "u", "b", "j", true, 0, 0,
                null, null, null, null);
        ApprovalStep s1 = new ApprovalStep(r, 0, "L1", "a");
        ApprovalStep s2 = new ApprovalStep(r, 1, "L2", "b");
        r.steps.add(s1);
        r.steps.add(s2);
        assertEquals(s1, r.current());
        s1.decision = ApprovalStep.Decision.APPROVED;
        assertEquals(s2, r.current());
        s2.decision = ApprovalStep.Decision.APPROVED;
        assertNull(r.current());
    }

    @Test
    void csvSplitsAndTrims() {
        assertEquals(2, RequestService.csv("a, b").size());
        assertEquals(0, RequestService.csv("").size());
    }

    @Test
    void groupCreationRequiresDetailsAndMustNotExpire() {
        ApiException error = assertThrows(ApiException.class, () -> RequestService.validateDirectoryRequest(
                directoryRequest("Create an AD group", "Create a security group", false,
                        null, null, null, List.of())));
        assertEquals("DIRECTORY_DETAILS_REQUIRED", error.code());

        error = assertThrows(ApiException.class, () -> RequestService.validateDirectoryRequest(
                directoryRequest("Create an AD group", "Create a security group", false,
                        "engineering-secure", "Secure group", null, List.of("Secure coding"))));
        assertEquals("BAD_DURATION", error.code());
    }

    @Test
    void limitedMembershipMustHaveAnExpiry() {
        ApiException error = assertThrows(ApiException.class, () -> RequestService.validateDirectoryRequest(
                directoryRequest("Add member to AD group", "Add a member for a limited time", true,
                        "engineering-secure", null, "new.joiner", List.of())));
        assertEquals("BAD_DURATION", error.code());
    }

    @Test
    void lifecycleJourneyRequiresATargetEmployeeAndNoExpiry() {
        ApiException error = assertThrows(ApiException.class, () -> RequestService.validateDirectoryRequest(
                lifecycleRequest("Joiner journey", false, null)));
        assertEquals("BAD_JOINER_REQUEST", error.code());

        error = assertThrows(ApiException.class, () -> RequestService.validateDirectoryRequest(
                lifecycleRequest("Leaver journey", true, null)));
        assertEquals("BAD_LEAVER_REQUEST", error.code());

        assertDoesNotThrow(() -> RequestService.validateDirectoryRequest(
                lifecycleRequest("Leaver journey", false,
                        java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(30))));
    }

    private static RequestController.CreateRequest directoryRequest(String capability, String option,
                                                                     boolean permanent, String group,
                                                                     String description, String target,
                                                                     List<String> requiredKts) {
        return new RequestController.CreateRequest("iam_catalogue", capability, option, "Justification",
                "aman", permanent, 0, permanent ? 0 : 30, null, null, group, description, target, requiredKts, null, null);
    }

    private static RequestController.CreateRequest lifecycleRequest(String capability, boolean permanent,
                                                                     java.time.LocalDate lastWorkingDay) {
        return new RequestController.CreateRequest("people_lifecycle_catalogue", capability,
                capability.equals("Joiner journey") ? "Start joiner onboarding" : "Start leaver offboarding",
                "Justification", "aman", permanent, 0, 0, null, null, null, null,
                null, List.of(), lastWorkingDay, null);
    }
}
