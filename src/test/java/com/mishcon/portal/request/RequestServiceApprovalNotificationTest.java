package com.mishcon.portal.request;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class RequestServiceApprovalNotificationTest {
    @Mock RequestRepository repo;
    @Mock OpaClient opa;
    @Mock EventPublisher events;
    @Mock Clients clients;

    private RequestService service;
    private AccessRequest request;

    @BeforeEach
    void setUp() {
        service = new RequestService(repo, opa, events, clients, new ObjectMapper(), "",
                new Lifecycle(opa, repo, "Europe/London"), List.of());
        request = pendingRequest();
        when(repo.findById(1L)).thenReturn(Optional.of(request));
    }

    @Test
    void successfulApprovalResolvesOnlyTheActorTaskAndNotifiesNextApprover() {
        when(opa.require(any())).thenReturn(new OpaClient.Decision(true, List.of(), List.of()));
        when(repo.save(any(AccessRequest.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.decide("REQ-1001", "manpreet", ApprovalStep.Decision.APPROVED, null);

        verify(events).resolveApproval("manpreet", "REQ-1001");
        verify(events).notifyApproval(eq("amit"), eq("Approval needed"), anyString(), eq("REQ-1001"));
    }

    @Test
    void deniedDecisionDoesNotResolveTheApproversNotification() {
        when(opa.require(any())).thenThrow(ApiException.forbidden("Decision denied"));

        assertThrows(ApiException.class,
                () -> service.decide("REQ-1001", "manpreet", ApprovalStep.Decision.APPROVED, null));

        verify(events, never()).resolveApproval(anyString(), anyString());
    }

    @Test
    void superAdminCannotApproveGroupAccessOnBehalfOfItsOwner() {
        request.targetUser = "priya";
        request.steps.clear();
        request.steps.add(new ApprovalStep(request, 0, "Group admin", "manpreet"));
        RequestService serviceWithSuperAdmin = new RequestService(repo, opa, events, clients, new ObjectMapper(),
                "super_admin_1", new Lifecycle(opa, repo, "Europe/London"), List.of());

        assertThrows(ApiException.class, () -> serviceWithSuperAdmin.decide(
                "REQ-1001", "super_admin_1", ApprovalStep.Decision.APPROVED, null));

        verify(events, never()).resolveApproval(anyString(), anyString());
    }

    private static AccessRequest pendingRequest() {
        AccessRequest request = new AccessRequest("catalogue", "capability", "option", "shraddha", "aman",
                "Project", false, 1, 0, null, null, null, List.of());
        request.seq = 1L;
        request.steps.add(new ApprovalStep(request, 0, "L1", "manpreet"));
        request.steps.add(new ApprovalStep(request, 1, "L2", "amit"));
        return request;
    }
}
