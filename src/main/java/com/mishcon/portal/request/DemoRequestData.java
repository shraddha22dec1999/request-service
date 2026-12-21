package com.mishcon.portal.request;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "portal.demo-data", name = "enabled", havingValue = "true")
class DemoRequestData implements CommandLineRunner {
    private final RequestRepository repo;

    DemoRequestData(RequestRepository repo) {
        this.repo = repo;
    }

    @Override
    public void run(String... args) {
        if (repo.count() > 0) {
            return;
        }

        Instant now = Instant.now();
        repo.saveAll(List.of(
                request("app_engg_catalogue", "Product", "Grant repository access", "Medium", "Write access",
                        "shraddha", "aman", "Repository access for the product release.", now.minus(7, ChronoUnit.DAYS),
                        now.minus(6, ChronoUnit.DAYS), AccessRequest.Status.REJECTED),
                request("app_engg_catalogue", "Product", "Run GitHub workflow", "Low", "Run a build workflow",
                        "shraddha", "shreya", "Build the release candidate for the product team.",
                        now.minus(5, ChronoUnit.DAYS), now.minus(4, ChronoUnit.DAYS), AccessRequest.Status.ACTIVE),
                request("cloud_catalogue", "Cloud & Infrastructure", "Provision an environment", "High",
                        "Create a dev environment", "aman", "shraddha", "Development environment for the new service.",
                        now.minus(3, ChronoUnit.DAYS), now.minus(2, ChronoUnit.DAYS), AccessRequest.Status.ACTIVE)));
    }

    private static AccessRequest request(String catalogueId, String catalogueName, String capability, String risk,
                                         String option, String requester, String backupOwner, String justification,
                                         Instant createdAt, Instant decidedAt, AccessRequest.Status status) {
        AccessRequest request = new AccessRequest(catalogueId, capability, option, requester, backupOwner,
                justification, false, 6, 0, null, null, null, List.of());
        request.catalogueName = catalogueName;
        request.risk = risk;
        request.createdAt = createdAt;
        request.decidedAt = decidedAt;
        request.status = status;
        request.expiresAt = status == AccessRequest.Status.ACTIVE
                ? decidedAt.atZone(ZoneOffset.UTC).plusMonths(6).toInstant() : null;

        ApprovalStep l1 = new ApprovalStep(request, 0, "L1", "manpreet");
        l1.decision = ApprovalStep.Decision.APPROVED;
        l1.decidedBy = "manpreet";
        l1.decidedAt = createdAt.plus(1, ChronoUnit.HOURS);
        request.steps.add(l1);

        ApprovalStep l2 = new ApprovalStep(request, 1, "L2", "amit");
        l2.decidedAt = decidedAt;
        l2.decidedBy = "amit";
        l2.decision = status == AccessRequest.Status.REJECTED
                ? ApprovalStep.Decision.REJECTED : ApprovalStep.Decision.APPROVED;
        l2.comment = status == AccessRequest.Status.REJECTED ? "Access is not required for this release." : null;
        request.steps.add(l2);
        return request;
    }
}
