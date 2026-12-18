package com.mishcon.portal.request;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import com.mishcon.portal.common.events.PersonChange;
import com.mishcon.portal.common.events.ProvisioningCompleted;
import com.mishcon.portal.common.events.ProvisioningRequested;
import com.mishcon.portal.common.events.Topics;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Optional;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

/**
 * The request life cycle: create, approve or reject, delegate, cancel, then hand over to
 * provisioning through Kafka. The request waits in PROVISIONING until provisioning-service
 * reports the outcome on portal.provisioning.completed.
 */
@Service
public class RequestService {
    private static final Logger log = LoggerFactory.getLogger(RequestService.class);
    /** How long a request may wait in PROVISIONING before the hand-over event is sent again. */
    static final Duration PROVISIONING_RESEND_AFTER = Duration.ofMinutes(2);

    private final RequestRepository repo;
    private final OpaClient opa;
    private final EventPublisher events;
    private final Clients clients;
    private final ObjectMapper json;
    private final Set<String> superAdmins;
    private final Lifecycle lifecycle;

    public RequestService(RequestRepository repo, OpaClient opa, EventPublisher events, Clients clients,
                          ObjectMapper json, @Value("${portal.super-admins:}") String superAdmins, Lifecycle lifecycle) {
        this.repo = repo;
        this.lifecycle = lifecycle;
        this.opa = opa;
        this.events = events;
        this.clients = clients;
        this.json = json;
        this.superAdmins = new LinkedHashSet<>(Arrays.stream(superAdmins.split(",")).map(String::trim)
                .filter(s -> !s.isEmpty()).toList());
    }

    // ---- create ----------------------------------------------------------------

    @Transactional
    public AccessRequest create(RequestController.CreateRequest in, String user) {
        opa.require(Map.of("action", "request", "user", user, "backup_owner", in.backupOwner()));

        Clients.CatalogueDetail cat = loadCatalogue(in.catalogueId());
        Clients.CapabilityView cap = cat.capabilities().stream().filter(c -> c.name().equals(in.capability()))
                .findFirst().orElseThrow(() -> ApiException.badRequest("BAD_CAPABILITY", "Unknown capability " + in.capability()));
        if (!cap.options().contains(in.option())) {
            throw ApiException.badRequest("BAD_OPTION", "Unknown option " + in.option());
        }
        String action = Lifecycle.actionFor(in.capability());
        if (action == null && in.person() != null) {
            throw ApiException.badRequest("BAD_PERSON", "Person details are only for joiner and leaver requests");
        }
        if (action == null && !in.permanent() && in.months() == 0 && in.days() == 0) {
            throw ApiException.badRequest("BAD_DURATION", "Choose at least 1 day or 1 month, or permanent access");
        }

        AccessRequest r = new AccessRequest(in.catalogueId(), in.capability(), in.option(), user, in.backupOwner(),
                in.justification(), in.permanent(), in.months(), in.days());
        r.catalogueName = cat.catalogue().name();
        r.risk = cap.risk();
        if (action != null) {
            lifecycle.apply(r, action, in.person(), user);
        }
        if (in.opaPath() != null && !in.opaPath().isBlank()) {
            if (in.opaValue() == null) {
                throw ApiException.badRequest("BAD_OPA_VALUE", "opaValue is required with opaPath");
            }
            r.opaPath = in.opaPath();
            try {
                r.opaValueJson = json.writeValueAsString(in.opaValue());
            } catch (JsonProcessingException e) {
                throw ApiException.badRequest("BAD_OPA_VALUE", "opaValue is not valid JSON");
            }
        }

        List<String> l1 = approversFor(user, "L1", cat.catalogue().l1());
        List<String> l2 = approversFor(user, "L2", cat.catalogue().l2());
        if (new LinkedHashSet<>(l1).equals(new LinkedHashSet<>(l2))) {
            r.steps.add(new ApprovalStep(r, 0, "L1+L2", String.join(",", l1)));
        } else {
            r.steps.add(new ApprovalStep(r, 0, "L1", String.join(",", l1)));
            r.steps.add(new ApprovalStep(r, 1, "L2", String.join(",", l2)));
        }
        r = repo.saveAndFlush(r);

        events.audit(user, "request.created", r.id(), "Requested " + r.capability + ": " + describe(r)
                + ", backup owner " + r.backupOwner);
        notifyCurrent(r, "Approval needed");
        return r;
    }

    private List<String> approversFor(String requester, String level, String catalogueFallback) {
        List<String> a = opa.decide(Map.of("action", "approvers", "requester", requester, "step", level, "user", requester)).approvers();
        return a.isEmpty() ? List.of(catalogueFallback) : a;
    }

    private Clients.CatalogueDetail loadCatalogue(String id) {
        try {
            return clients.catalogue(id);
        } catch (HttpClientErrorException.NotFound e) {
            throw ApiException.notFound("Catalogue " + id);
        } catch (RestClientException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "CATALOG_UNAVAILABLE", "Catalogue service is not reachable");
        }
    }

    // ---- decide, delegate, cancel -----------------------------------------------

    @Transactional
    public AccessRequest decide(String id, String user, ApprovalStep.Decision decision, String comment) {
        AccessRequest r = pending(id);
        ApprovalStep step = r.current();
        if (decision == ApprovalStep.Decision.REJECTED && (comment == null || comment.isBlank())) {
            throw ApiException.badRequest("COMMENT_REQUIRED", "A comment is required when rejecting");
        }
        Map<String, Object> input = new HashMap<>();
        input.put("action", decision == ApprovalStep.Decision.APPROVED ? "approve" : "reject");
        input.put("user", user);
        input.put("requester", r.requester);
        input.put("step", step.level.startsWith("L1") ? "L1" : "L2");
        input.put("delegates", step.delegatedFrom == null ? List.of() : csv(step.assignees));
        opa.require(input);

        step.decision = decision;
        step.decidedBy = user;
        step.decidedAt = Instant.now();
        step.comment = comment;
        events.audit(user, "request." + decision.name().toLowerCase(), r.id(),
                step.level + " " + decision.name().toLowerCase() + (comment == null || comment.isBlank() ? "" : ": " + comment));

        if (decision == ApprovalStep.Decision.REJECTED) {
            r.status = AccessRequest.Status.REJECTED;
            r.decidedAt = Instant.now();
            events.notify(r.requester, "Request rejected", r.id() + " was rejected by " + user + ". " + (comment == null ? "" : comment));
        } else if (r.current() == null) {
            r.decidedAt = Instant.now();
            if (r.effectiveDate != null && r.effectiveDate.isAfter(lifecycle.today())) {
                r.status = AccessRequest.Status.SCHEDULED;
                events.audit("system", "request.scheduled", r.id(), "Approved. Runs on " + r.effectiveDate);
                events.notify(r.requester, "Request scheduled", r.id() + " (" + describe(r) + ") is approved and runs on "
                        + r.effectiveDate + ".");
            } else {
                provision(r);
            }
        } else {
            notifyCurrent(r, "Approval needed");
        }
        return repo.save(r);
    }

    @Transactional
    public AccessRequest delegate(String id, String user, String to) {
        AccessRequest r = pending(id);
        ApprovalStep step = r.current();
        Map<String, Object> input = new HashMap<>();
        input.put("action", "delegate");
        input.put("user", user);
        input.put("requester", r.requester);
        input.put("step", step.level.startsWith("L1") ? "L1" : "L2");
        input.put("delegate_to", to);
        opa.require(input);

        step.note = "Delegated by " + user + (step.assignees.equals(user) ? "" : " (was " + step.assignees + ")");
        step.delegatedFrom = user;
        step.assignees = to;
        events.audit(user, "request.delegated", r.id(), step.level + " delegated to " + to);
        events.notify(to, "Approval delegated to you", user + " delegated " + r.id() + " to you.");
        return repo.save(r);
    }

    @Transactional
    public AccessRequest cancel(String id, String user) {
        AccessRequest r = find(id);
        if (r.status != AccessRequest.Status.SCHEDULED) {
            r = pending(id);
        }
        if (!r.requester.equals(user)) {
            throw ApiException.forbidden("Only the requester can cancel a request");
        }
        r.status = AccessRequest.Status.CANCELLED;
        r.decidedAt = Instant.now();
        events.audit(user, "request.cancelled", r.id(), "Cancelled by the requester");
        return repo.save(r);
    }

    /** Marks the request PROVISIONING and asks provisioning-service, after the commit, to grant it. */
    private void provision(AccessRequest r) {
        r.status = AccessRequest.Status.PROVISIONING;
        events.publish(Topics.PROVISIONING_REQUESTED, r.id(), provisioningRequested(r));
    }

    private ProvisioningRequested provisioningRequested(AccessRequest r) {
        Object opaValue = null;
        if (r.opaPath != null) {
            try {
                opaValue = json.readValue(r.opaValueJson, Object.class);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
        PersonChange person = r.isLifecycle() ? new PersonChange(PersonChange.Action.valueOf(r.personAction), r.personId,
                r.personName, r.personTitle, r.personTeam, r.effectiveDate) : null;
        return new ProvisioningRequested(EventPublisher.newId(), Instant.now(), r.id(), r.catalogueId, r.capability,
                r.optionName, r.requester, r.permanent, r.months, r.days, r.opaPath, opaValue, person);
    }

    /**
     * Every minute: start the joiner and leaver requests whose date has come. Approved requests
     * with a future date wait in SCHEDULED until then.
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    @Transactional
    public void startDue() {
        LocalDate today = lifecycle.today();
        for (AccessRequest r : repo.findByStatusOrderBySeqDesc(AccessRequest.Status.SCHEDULED)) {
            if (r.effectiveDate == null || !r.effectiveDate.isAfter(today)) {
                events.audit("system", "request.started", r.id(), "Effective date " + r.effectiveDate + " reached");
                provision(r);
                repo.save(r);
            }
        }
    }

    /**
     * Applies a provisioning outcome. SUCCEEDED makes the request ACTIVE, or COMPLETED for a joiner
     * or leaver (also after a successful retry of a failed job); FAILED marks a waiting request
     * FAILED; REVOKED marks active access REVOKED. Stale or repeated events are ignored.
     */
    @Transactional
    public void onProvisioningCompleted(ProvisioningCompleted e) {
        Optional<AccessRequest> found = repo.findById(AccessRequest.seqOf(e.requestId()));
        if (found.isEmpty()) {
            log.warn("Provisioning result for unknown request {}", e.requestId());
            return;
        }
        AccessRequest r = found.get();
        AccessRequest.Status before = r.status;
        switch (e.status()) {
            case SUCCEEDED -> {
                if (before == AccessRequest.Status.PROVISIONING || before == AccessRequest.Status.FAILED) {
                    r.status = r.isLifecycle() ? AccessRequest.Status.COMPLETED : AccessRequest.Status.ACTIVE;
                    if (r.isLifecycle()) {
                        completeLifecycle(r);
                    }
                }
            }
            case FAILED -> {
                if (before == AccessRequest.Status.PROVISIONING) {
                    r.status = AccessRequest.Status.FAILED;
                }
            }
            case REVOKED -> {
                // Only ordinary access becomes REVOKED. A joiner whose baseline is revoked stays COMPLETED.
                if (before == AccessRequest.Status.ACTIVE) {
                    r.status = AccessRequest.Status.REVOKED;
                }
            }
        }
        if (r.status != before) {
            repo.save(r);
            log.info("{} is now {} (provisioning job {} {})", r.id(), r.status, e.jobId(), e.status());
        }
    }

    /** A joiner has been set up, or a leaver has been offboarded. Tidy up and tell the people concerned. */
    private void completeLifecycle(AccessRequest r) {
        String who = r.personName + " (" + r.personId + ")";
        if ("JOIN".equals(r.personAction)) {
            events.audit("system", "person.joined", r.id(), who + " joined " + r.personTeam + " as " + r.personTitle);
            events.notify(r.requester, "Joiner onboarded", who + " is set up: accounts and mailbox, baseline groups and MFA."
                    + " They can now sign in to the portal.");
            events.notify(r.personId, "Welcome", "Welcome to the team, " + r.personName + ". Your accounts, mailbox,"
                    + " baseline groups and MFA are ready.");
            return;
        }
        // Their open requests are cancelled.
        int cancelled = 0;
        for (AccessRequest o : repo.findAllByOrderBySeqDesc()) {
            if (o.requester.equals(r.personId) && (o.status == AccessRequest.Status.PENDING_APPROVAL
                    || o.status == AccessRequest.Status.SCHEDULED)) {
                o.status = AccessRequest.Status.CANCELLED;
                o.decidedAt = Instant.now();
                events.audit("system", "request.cancelled", o.id(), "Cancelled: " + r.personId + " has left (" + r.id() + ")");
                repo.save(o);
                cancelled++;
            }
        }
        // Approvals delegated to them go back to the normal approvers.
        for (AccessRequest o : repo.findByStatusOrderBySeqDesc(AccessRequest.Status.PENDING_APPROVAL)) {
            ApprovalStep s = o.current();
            if (s != null && s.delegatedFrom != null && csv(s.assignees).contains(r.personId)) {
                s.delegatedFrom = null;
                s.note = "Delegation to " + r.personId + " ended: they have left";
                repo.save(o);
            }
        }
        // Approvals waiting for them move to the next approver (OPA no longer lists leavers).
        int moved = rerouteNow();
        events.audit("system", "person.left", r.id(), who + " left on " + r.effectiveDate + ". Access revoked, "
                + cancelled + " open request(s) cancelled, " + moved + " approval(s) moved");
        String body = who + " has been offboarded (last working day " + r.effectiveDate + "). All access is revoked, "
                + cancelled + " open request(s) cancelled and their approvals moved on. They can no longer sign in.";
        Set<String> tell = new LinkedHashSet<>(csv(r.personManagers));
        tell.add(r.requester);
        tell.remove(r.personId);
        tell.forEach(m -> events.notify(m, "Leaver offboarded", body));
    }

    /**
     * Every 2 minutes: send the hand-over again for requests still waiting in PROVISIONING (the
     * first event may have been lost while the broker was down). Provisioning is idempotent per
     * request, so a repeat only re-publishes the outcome.
     */
    @Scheduled(fixedDelay = 120_000, initialDelay = 120_000)
    @Transactional(readOnly = true)
    public void resendStuckProvisioning() {
        Instant cutoff = Instant.now().minus(PROVISIONING_RESEND_AFTER);
        for (AccessRequest r : repo.findByStatusOrderBySeqDesc(AccessRequest.Status.PROVISIONING)) {
            if (r.decidedAt != null && r.decidedAt.isBefore(cutoff)) {
                log.info("{} still provisioning since {}; sending the hand-over again", r.id(), r.decidedAt);
                events.publish(Topics.PROVISIONING_REQUESTED, r.id(), provisioningRequested(r));
            }
        }
    }

    // ---- reads -------------------------------------------------------------------

    @Transactional(readOnly = true)
    public AccessRequest get(String id, String user) {
        AccessRequest r = find(id);
        List<String> approvers = new ArrayList<>();
        r.steps.forEach(s -> {
            approvers.addAll(csv(s.assignees));
            if (s.decidedBy != null) approvers.add(s.decidedBy);
        });
        opa.require(Map.of("action", "view", "user", user,
                "request", Map.of("requester", r.requester, "backup_owner", r.backupOwner, "approvers", approvers)));
        return r;
    }

    @Transactional(readOnly = true)
    public List<AccessRequest> list(String scope, String user) {
        return switch (scope) {
            case "mine" -> repo.findAllByOrderBySeqDesc().stream()
                    .filter(r -> r.requester.equals(user) || user.equals(r.backupOwner)).toList();
            case "involved" -> isAdmin(user) ? repo.findAllByOrderBySeqDesc()
                    : repo.findAllByOrderBySeqDesc().stream().filter(r -> involves(r, user)).toList();
            case "all" -> {
                if (!isAdmin(user)) {
                    throw ApiException.forbidden("Only super admins can see every request");
                }
                yield repo.findAllByOrderBySeqDesc();
            }
            case "approvals" -> repo.findByStatusOrderBySeqDesc(AccessRequest.Status.PENDING_APPROVAL).stream()
                    .filter(r -> !r.requester.equals(user))
                    .filter(r -> superAdmins.contains(user) || csv(r.current().assignees).contains(user)).toList();
            case "decided" -> repo.findAllByOrderBySeqDesc().stream()
                    .filter(r -> r.steps.stream().anyMatch(s -> user.equals(s.decidedBy))).toList();
            default -> throw ApiException.badRequest("BAD_SCOPE", "scope must be mine, approvals, decided, involved or all");
        };
    }

    private boolean isAdmin(String user) {
        return opa.decide(Map.of("action", "admin", "user", user)).allow();
    }

    /** Same people as OPA's "view" rule: requester, backup owner and anyone on the approval chain. */
    private static boolean involves(AccessRequest r, String user) {
        return r.requester.equals(user) || user.equals(r.backupOwner) || r.steps.stream().anyMatch(s ->
                csv(s.assignees).contains(user) || user.equals(s.decidedBy) || user.equals(s.delegatedFrom));
    }

    public List<Map<String, Object>> activity(String id, String user) {
        get(id, user);
        return clients.activity(find(id).id());
    }

    // ---- escalation ---------------------------------------------------------------

    /**
     * Every 5 minutes: ask OPA again who should approve each waiting step. If an approver was
     * marked inactive in the meantime, the step moves up (L1 to L2, then to super admins).
     * Delegated steps are left alone.
     */
    @Scheduled(fixedDelay = 300_000, initialDelay = 60_000)
    @Transactional
    public void reroute() {
        rerouteNow();
    }

    /** Returns how many steps moved. */
    @Transactional
    public int rerouteNow() {
        int moved = 0;
        for (AccessRequest r : repo.findByStatusOrderBySeqDesc(AccessRequest.Status.PENDING_APPROVAL)) {
            ApprovalStep s = r.current();
            if (s == null || s.delegatedFrom != null) continue;
            List<String> now = opa.decide(Map.of("action", "approvers", "user", r.requester, "requester", r.requester,
                    "step", s.level.startsWith("L1") ? "L1" : "L2")).approvers();
            if (!now.isEmpty() && !new LinkedHashSet<>(now).equals(new LinkedHashSet<>(csv(s.assignees)))) {
                String before = s.assignees;
                s.assignees = String.join(",", now);
                s.note = "Moved from " + before + " to " + s.assignees + " (approver away or has left)";
                moved++;
                events.audit("system", "request.escalated", r.id(), s.level + " moved from " + before + " to " + s.assignees);
                notifyCurrent(r, "Approval needed (escalated)");
            }
        }
        return moved;
    }

    // ---- helpers -------------------------------------------------------------------

    private AccessRequest find(String id) {
        return repo.findById(AccessRequest.seqOf(id)).orElseThrow(() -> ApiException.notFound("Request " + id));
    }

    private AccessRequest pending(String id) {
        AccessRequest r = find(id);
        if (r.status != AccessRequest.Status.PENDING_APPROVAL || r.current() == null) {
            throw ApiException.conflict("NOT_PENDING", r.id() + " is " + r.status.name().toLowerCase().replace('_', ' '));
        }
        return r;
    }

    private void notifyCurrent(AccessRequest r, String subject) {
        ApprovalStep s = r.current();
        if (s != null) {
            csv(s.assignees).forEach(a -> events.notify(a, subject, r.id() + ": " + r.capability + " (" + describe(r) + ") for " + r.requester));
        }
    }

    /** The option, or for joiners and leavers the person and date. */
    static String describe(AccessRequest r) {
        if (!r.isLifecycle()) return r.optionName;
        return r.personName + ", " + ("JOIN".equals(r.personAction) ? "starts " : "last day ") + r.effectiveDate;
    }

    static List<String> csv(String s) {
        return s == null || s.isBlank() ? List.of() : Arrays.stream(s.split(",")).map(String::trim).toList();
    }
}
