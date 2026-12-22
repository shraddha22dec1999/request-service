package com.mishcon.portal.request;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import com.mishcon.portal.common.events.ProvisioningCompleted;
import com.mishcon.portal.common.events.ProvisioningRequested;
import com.mishcon.portal.common.events.Topics;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Objects;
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
    private static final List<AccessRequest.Status> DUPLICATE_REQUEST_STATUSES = List.of(
            AccessRequest.Status.PENDING_APPROVAL, AccessRequest.Status.PROVISIONING, AccessRequest.Status.ACTIVE,
            AccessRequest.Status.PENDING_KT);

    private final RequestRepository repo;
    private final OpaClient opa;
    private final EventPublisher events;
    private final Clients clients;
    private final ObjectMapper json;
    private final Set<String> superAdmins;
    private final ZoneId zone;

    public RequestService(RequestRepository repo, OpaClient opa, EventPublisher events, Clients clients,
                          ObjectMapper json, @Value("${portal.super-admins:}") String superAdmins,
                          @Value("${portal.time-zone:Europe/London}") String timeZone) {
        this.repo = repo;
        this.opa = opa;
        this.events = events;
        this.clients = clients;
        this.json = json;
        this.zone = ZoneId.of(timeZone);
        this.superAdmins = new LinkedHashSet<>(Arrays.stream(superAdmins.split(",")).map(String::trim)
                .filter(s -> !s.isEmpty()).toList());
    }

    // ---- create ----------------------------------------------------------------

    @Transactional
    public AccessRequest create(RequestController.CreateRequest in, String user) {
        validateBackupOwner(user, in.backupOwner());
        LeaverState leaving = leaverState(user);
        if (leaving.left()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "LEFT_ORGANISATION",
                    "Your access ended on your last working day (" + leaving.journey().id() + ")");
        }
        opa.require(Map.of("action", "request", "user", user, "backup_owner", in.backupOwner(),
                "catalog", in.catalogueId(), "capability", in.capability()));

        Clients.CatalogueDetail cat = loadCatalogue(in.catalogueId());
        Clients.CapabilityView cap = cat.capabilities().stream().filter(c -> c.name().equals(in.capability()))
                .findFirst().orElseThrow(() -> ApiException.badRequest("BAD_CAPABILITY", "Unknown capability " + in.capability()));
        if (!cap.options().contains(in.option())) {
            throw ApiException.badRequest("BAD_OPTION", "Unknown option " + in.option());
        }
        boolean lifecycle = isLifecycle(in.capability());
        if (!lifecycle && !in.permanent() && in.months() == 0 && in.days() == 0) {
            throw ApiException.badRequest("BAD_DURATION", "Choose at least 1 day or 1 month, or permanent access");
        }
        validateDirectoryRequest(in, LocalDate.now(zone));

        AccessRequest r = new AccessRequest(in.catalogueId(), in.capability(), in.option(), user, in.backupOwner(),
                in.justification(), in.permanent(), in.months(), in.days(), in.directoryGroupName(),
                in.directoryGroupDescription(), in.directoryTargetUser(), in.directoryRequiredKts());
        r.catalogueName = cat.catalogue().name();
        r.risk = cap.risk();
        r.lastWorkingDay = in.lastWorkingDay();
        if (leaving.journey() != null) {
            // Approvers see that the person is leaving; the leaver's access removal takes this too.
            r.requesterLeavingOn = leaving.journey().lastWorkingDay;
        }
        if (in.joiner() != null && in.capability().equalsIgnoreCase(JOINER_JOURNEY)) {
            r.startDate = in.joiner().startDate();
            r.jobTitle = in.joiner().jobTitle().trim();
            r.workLocation = in.joiner().workLocation().trim();
            r.equipment = in.joiner().equipment().trim();
        }
        if (lifecycle && in.capability().equalsIgnoreCase("Leaver journey")) {
            r.expiresAt = leaverAccessEndsAt(in.lastWorkingDay(), zone);
        }
        if (cat.integrationLinks() != null) {
            r.cmdbCiId = cat.integrationLinks().cmdbCiId();
            r.cmdbUrl = cat.integrationLinks().cmdbUrl();
            r.freshserviceServiceItemId = cat.integrationLinks().freshserviceServiceItemId();
            r.freshserviceUrl = cat.integrationLinks().freshserviceUrl();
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
        rejectDuplicateRequest(r);

        List<String> l1 = approversFor(user, "L1", cat.catalogue().l1());
        List<String> l2 = approversFor(user, "L2", cat.catalogue().l2());
        if (new LinkedHashSet<>(l1).equals(new LinkedHashSet<>(l2))) {
            r.steps.add(new ApprovalStep(r, 0, "L1+L2", String.join(",", l1)));
        } else {
            r.steps.add(new ApprovalStep(r, 0, "L1", String.join(",", l1)));
            r.steps.add(new ApprovalStep(r, 1, "L2", String.join(",", l2)));
        }
        r = repo.saveAndFlush(r);

        events.audit(user, "request.created", r.id(), "Requested " + r.capability + ": " + r.optionName
                + ", backup owner " + r.backupOwner + "; status " + r.status);
        notifyCurrent(r, "Approval needed");
        return r;
    }

    private List<String> approversFor(String requester, String level, String catalogueFallback) {
        List<String> a = opa.decide(Map.of("action", "approvers", "requester", requester, "step", level, "user", requester)).approvers();
        return a.isEmpty() ? List.of(catalogueFallback) : a;
    }

    static void validateBackupOwner(String user, String backupOwner) {
        if (user.equalsIgnoreCase(backupOwner)) {
            throw ApiException.badRequest("INVALID_BACKUP_OWNER", "Backup owner must be someone other than the requester");
        }
    }

    private void rejectDuplicateRequest(AccessRequest candidate) {
        Instant now = Instant.now();
        boolean duplicate = repo.findByRequesterAndCatalogueIdAndCapabilityAndOptionNameAndStatusIn(
                        candidate.requester, candidate.catalogueId, candidate.capability, candidate.optionName,
                        DUPLICATE_REQUEST_STATUSES)
                .stream()
                .anyMatch(existing -> isOpen(existing, now) && sameRequestTarget(existing, candidate));
        if (duplicate) {
            throw ApiException.conflict("DUPLICATE_REQUEST",
                    "An open or active request for the same access already exists.");
        }
    }

    private static boolean isOpen(AccessRequest request, Instant now) {
        return switch (request.status) {
            case PENDING_APPROVAL, PROVISIONING, PENDING_KT -> true;
            case ACTIVE -> request.expiresAt == null || request.expiresAt.isAfter(now);
            default -> false;
        };
    }

    private static boolean sameRequestTarget(AccessRequest existing, AccessRequest candidate) {
        return Objects.equals(existing.opaPath, candidate.opaPath)
                && Objects.equals(existing.opaValueJson, candidate.opaValueJson)
                && targetKey(existing.directoryGroupName).equals(targetKey(candidate.directoryGroupName))
                && targetKey(existing.directoryTargetUser).equals(targetKey(candidate.directoryTargetUser));
    }

    private static String targetKey(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * A leaver works their whole last day: access ends at midnight after it, in the firm's time
     * zone. Provisioning's hourly expiry job removes it on the first run after that.
     */
    static Instant leaverAccessEndsAt(LocalDate lastWorkingDay, ZoneId zone) {
        return lastWorkingDay.plusDays(1).atStartOfDay(zone).toInstant();
    }

    static void validateDirectoryRequest(RequestController.CreateRequest in) {
        validateDirectoryRequest(in, LocalDate.now(ZoneOffset.UTC));
    }

    static void validateDirectoryRequest(RequestController.CreateRequest in, LocalDate today) {
        boolean joiner = in.capability().equalsIgnoreCase("Joiner journey");
        boolean leaver = in.capability().equalsIgnoreCase("Leaver journey");
        boolean lifecycle = joiner || leaver;
        boolean createGroup = in.capability().equalsIgnoreCase("Create an AD group")
                && !in.option().equalsIgnoreCase("Change group owner");
        boolean changeOwner = in.capability().equalsIgnoreCase("Create an AD group")
                && in.option().equalsIgnoreCase("Change group owner");
        boolean membership = in.capability().equalsIgnoreCase("Add member to AD group");
        boolean removeMember = membership && in.option().equalsIgnoreCase("Remove a member");
        boolean limitedMember = membership && in.option().equalsIgnoreCase("Add a member for a limited time");
        if (!joiner && in.joiner() != null) {
            throw ApiException.badRequest("BAD_JOINER_REQUEST", "Joiner details are only valid for a joiner journey");
        }
        if (lifecycle) {
            if (joiner && (!in.permanent() || in.lastWorkingDay() != null)) {
                throw ApiException.badRequest("BAD_JOINER_REQUEST",
                        "A joiner journey is a permanent request for the signed-in employee");
            }
            if (joiner) {
                validateJoinerDetails(in.joiner(), today);
            }
            if (leaver && (in.permanent() || in.lastWorkingDay() == null
                    || in.months() != 0 || in.days() != 0)) {
                throw ApiException.badRequest("BAD_LEAVER_REQUEST",
                        "A leaver journey requires a last working day and no duration");
            }
            if (leaver && in.lastWorkingDay().isBefore(today)) {
                throw ApiException.badRequest("BAD_LAST_WORKING_DAY",
                        "Last working day cannot be in the past");
            }
            if (in.directoryGroupName() != null && !in.directoryGroupName().isBlank()
                    || in.directoryGroupDescription() != null && !in.directoryGroupDescription().isBlank()
                    || in.directoryRequiredKts() != null && !in.directoryRequiredKts().isEmpty()) {
                throw ApiException.badRequest("BAD_DIRECTORY_REQUEST",
                        "Group details are not valid for a people lifecycle journey");
            }
            return;
        }
        if (createGroup) {
            if (in.directoryGroupName() == null || in.directoryGroupName().isBlank()
                    || in.directoryGroupDescription() == null || in.directoryGroupDescription().isBlank()) {
                throw ApiException.badRequest("DIRECTORY_DETAILS_REQUIRED", "Group name and description are required");
            }
            if (!in.permanent() || in.months() != 0 || in.days() != 0) {
                throw ApiException.badRequest("BAD_DURATION", "Directory groups do not expire");
            }
            if (in.directoryTargetUser() != null && !in.directoryTargetUser().isBlank()) {
                throw ApiException.badRequest("BAD_DIRECTORY_REQUEST", "A target user is not valid for group creation");
            }
            return;
        }
        if (membership || changeOwner) {
            if (in.directoryGroupName() == null || in.directoryGroupName().isBlank()
                    || in.directoryTargetUser() == null || in.directoryTargetUser().isBlank()) {
                throw ApiException.badRequest("DIRECTORY_DETAILS_REQUIRED", "Group name and target username are required");
            }
            if ((changeOwner || removeMember) && (!in.permanent() || in.months() != 0 || in.days() != 0)) {
                throw ApiException.badRequest("BAD_DURATION", "This directory action does not have an expiry");
            }
            if (limitedMember && in.permanent()) {
                throw ApiException.badRequest("BAD_DURATION", "Limited-time membership must have an expiry");
            }
            if (in.directoryGroupDescription() != null && !in.directoryGroupDescription().isBlank()
                    || in.directoryRequiredKts() != null && !in.directoryRequiredKts().isEmpty()) {
                throw ApiException.badRequest("BAD_DIRECTORY_REQUEST", "Group creation details are not valid for this action");
            }
            return;
        }
        if (hasDirectoryDetails(in)) {
            throw ApiException.badRequest("BAD_DIRECTORY_REQUEST", "Directory details are only valid for directory requests");
        }
    }

    static final List<String> LAPTOPS = List.of("Windows laptop", "MacBook");

    static void validateJoinerDetails(RequestController.JoinerDetails details, LocalDate today) {
        if (details == null || details.startDate() == null || blank(details.jobTitle())
                || blank(details.workLocation()) || blank(details.equipment())) {
            throw ApiException.badRequest("JOINER_DETAILS_REQUIRED",
                    "Start date, job title, work location and laptop are required");
        }
        if (details.startDate().isBefore(today.minusDays(30)) || details.startDate().isAfter(today.plusDays(180))) {
            throw ApiException.badRequest("BAD_START_DATE",
                    "Start date must be within the last 30 days or the next 180 days");
        }
        if (!LAPTOPS.contains(details.equipment().trim())) {
            throw ApiException.badRequest("BAD_EQUIPMENT", "Laptop must be one of " + String.join(", ", LAPTOPS));
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean hasDirectoryDetails(RequestController.CreateRequest in) {
        return in.directoryGroupName() != null && !in.directoryGroupName().isBlank()
                || in.directoryGroupDescription() != null && !in.directoryGroupDescription().isBlank()
                || in.directoryTargetUser() != null && !in.directoryTargetUser().isBlank()
                || in.directoryRequiredKts() != null && !in.directoryRequiredKts().isEmpty();
    }

    static final String JOINER_JOURNEY = "Joiner journey";
    static final String LEAVER_JOURNEY = "Leaver journey";

    private static boolean isLifecycle(String capability) {
        return capability.equalsIgnoreCase(JOINER_JOURNEY) || capability.equalsIgnoreCase(LEAVER_JOURNEY);
    }

    /**
     * Where a person's resignation stands. {@code journey} is their latest leaver journey that is
     * waiting, approved or done; {@code left} is true once their access has been removed or their
     * last working day has passed.
     */
    record LeaverState(AccessRequest journey, boolean left) {}

    LeaverState leaverState(String user) {
        Instant now = Instant.now();
        for (AccessRequest r : repo.findByRequesterAndCapabilityOrderBySeqDesc(user, LEAVER_JOURNEY)) {
            switch (r.status) {
                case REVOKED -> { return new LeaverState(r, true); }
                case ACTIVE -> { return new LeaverState(r, r.expiresAt != null && !r.expiresAt.isAfter(now)); }
                case PENDING_APPROVAL, PROVISIONING -> { return new LeaverState(r, false); }
                default -> { }
            }
        }
        return new LeaverState(null, false);
    }

    // ---- joiner journey: raise the joiner's access ----------------------------------

    /**
     * The joiner journey's last approval is in: raise one request per access item of the joiner's
     * plan (OPA portal/lifecycle/joiner_plan). The manager's approval of the journey covers them,
     * so they go straight to provisioning. Items the catalogue does not offer, or access the joiner
     * already holds, are skipped and audited. KTs are scheduled by provisioning.
     */
    private void raiseJoinerAccess(AccessRequest journey, String approver) {
        Object access = opa.query("portal/lifecycle/joiner_plan", Map.of("user", journey.requester)).get("access");
        Map<String, Clients.CatalogueDetail> catalogues = new HashMap<>();
        int raised = 0;
        for (Object entry : access instanceof List<?> list ? list : List.of()) {
            if (!(entry instanceof Map<?, ?> item)) continue;
            String catalogueId = text(item.get("catalogue"));
            String capability = text(item.get("capability"));
            String option = "equipment".equals(text(item.get("choice"))) && journey.equipment != null
                    ? journey.equipment : text(item.get("option"));
            String group = text(item.get("group"));
            String label = capability + ": " + option + (group == null ? "" : " (" + group + ")");
            Clients.CatalogueDetail cat;
            try {
                cat = catalogues.computeIfAbsent(catalogueId, this::loadCatalogue);
            } catch (ApiException e) {
                events.audit("system", "journey.item_skipped", journey.id(), label + ": " + e.getMessage());
                continue;
            }
            Optional<Clients.CapabilityView> cap = cat.capabilities().stream()
                    .filter(c -> c.name().equals(capability) && c.options().contains(option)).findFirst();
            if (cap.isEmpty()) {
                events.audit("system", "journey.item_skipped", journey.id(),
                        label + ": not offered by " + cat.catalogue().name());
                continue;
            }
            AccessRequest child = new AccessRequest(catalogueId, capability, option, journey.requester,
                    journey.backupOwner, "Joiner access from " + journey.id(), true, 0, 0, group, null,
                    group == null ? null : journey.requester, List.of());
            child.catalogueName = cat.catalogue().name();
            child.risk = cap.get().risk();
            child.parentRequestId = journey.id();
            if (holdsAlready(child)) {
                events.audit("system", "journey.item_already_held", journey.id(), label + ": already held");
                continue;
            }
            ApprovalStep step = new ApprovalStep(child, 0, "Joiner journey", approver);
            step.decision = ApprovalStep.Decision.APPROVED;
            step.decidedBy = approver;
            step.decidedAt = Instant.now();
            step.comment = "Approved with joiner journey " + journey.id();
            child.steps.add(step);
            child.decidedAt = Instant.now();
            child = repo.saveAndFlush(child);
            events.audit("system", "request.created", child.id(),
                    "Raised by joiner journey " + journey.id() + ": " + label);
            provision(child);
            raised++;
        }
        events.audit("system", "journey.access_raised", journey.id(), raised + " access requests raised for "
                + journey.requester);
        events.notify(journey.requester, "Your onboarding has started", journey.id() + ": " + raised
                + " access requests raised and your knowledge transfers scheduled. Track them on the request.");
    }

    private boolean holdsAlready(AccessRequest candidate) {
        Instant now = Instant.now();
        return repo.findByRequesterAndCatalogueIdAndCapabilityAndOptionNameAndStatusIn(candidate.requester,
                        candidate.catalogueId, candidate.capability, candidate.optionName, DUPLICATE_REQUEST_STATUSES)
                .stream().anyMatch(existing -> isOpen(existing, now) && sameRequestTarget(existing, candidate));
    }

    private static String text(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    // ---- leaver journey: close what is still waiting --------------------------------

    /**
     * The leaver's access has been removed. Their requests still waiting for approval are
     * cancelled, so nothing is granted after they have gone.
     */
    private void closeWaitingRequestsOf(AccessRequest journey) {
        List<AccessRequest> waiting = new ArrayList<>(repo.findByRequesterAndStatusOrderBySeqAsc(journey.requester,
                AccessRequest.Status.PENDING_APPROVAL));
        waiting.addAll(repo.findByRequesterAndStatusOrderBySeqAsc(journey.requester, AccessRequest.Status.PENDING_KT));
        for (AccessRequest r : waiting) {
            AccessRequest.Status was = r.status;
            ApprovalStep step = r.current();
            r.status = AccessRequest.Status.CANCELLED;
            r.decidedAt = Instant.now();
            r.closedByRequestId = journey.id();
            if (step != null) {
                csv(step.assignees).forEach(a -> events.resolveApproval(a, r.id()));
            }
            events.audit("system", "request.cancelled", r.id(), "Cancelled: " + journey.requester
                    + " left (" + journey.id() + ")");
            events.audit("system", "request.status_changed", r.id(),
                    "Request status changed from " + was + " to CANCELLED.");
            repo.save(r);
        }
    }

    // ---- journeys: what they did, and where everyone stands ----------------------

    record Journey(List<AccessRequest> raised, List<AccessRequest> closed) {}

    @Transactional(readOnly = true)
    public Journey journey(String id, String user) {
        AccessRequest r = get(id, user);
        if (!isLifecycle(r.capability)) {
            throw ApiException.badRequest("NOT_A_JOURNEY", r.id() + " is not a joiner or leaver journey");
        }
        return new Journey(repo.findByParentRequestIdOrderBySeqAsc(r.id()),
                repo.findByClosedByRequestIdOrderBySeqAsc(r.id()));
    }

    /** One line per joiner or leaver journey, newest first. */
    public record LifecycleState(String person, String journey, String requestId, String status,
                                 LocalDate date, Instant accessEndsAt) {}

    @Transactional(readOnly = true)
    public List<LifecycleState> lifecycleStates() {
        return repo.findByCapabilityInOrderBySeqDesc(List.of(JOINER_JOURNEY, LEAVER_JOURNEY)).stream()
                .map(r -> new LifecycleState(r.requester, r.capability.equals(JOINER_JOURNEY) ? "JOINER" : "LEAVER",
                        r.id(), r.status.name(), r.capability.equals(JOINER_JOURNEY) ? r.startDate : r.lastWorkingDay,
                        r.capability.equals(LEAVER_JOURNEY) ? r.expiresAt : null))
                .toList();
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
        events.resolveApproval(user, r.id());

        if (decision == ApprovalStep.Decision.REJECTED) {
            AccessRequest.Status before = r.status;
            r.status = AccessRequest.Status.REJECTED;
            r.decidedAt = Instant.now();
            events.audit(user, "request.status_changed", r.id(),
                    "Request status changed from " + before + " to " + r.status + ".");
            events.notify(r.requester, "Request rejected", r.id() + " was rejected by " + user + ". " + (comment == null ? "" : comment));
        } else if (r.current() == null) {
            r.decidedAt = Instant.now();
            provision(r);
            if (r.capability.equalsIgnoreCase(JOINER_JOURNEY)) {
                raiseJoinerAccess(r, user);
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
        events.resolveApproval(user, r.id());
        events.notifyApproval(to, "Approval delegated to you", user + " delegated " + r.id() + " to you.", r.id());
        return repo.save(r);
    }

    @Transactional
    public AccessRequest cancel(String id, String user) {
        AccessRequest r = pending(id);
        if (!r.requester.equals(user)) {
            throw ApiException.forbidden("Only the requester can cancel a request");
        }
        AccessRequest.Status before = r.status;
        r.status = AccessRequest.Status.CANCELLED;
        r.decidedAt = Instant.now();
        events.audit(user, "request.cancelled", r.id(), "Cancelled by the requester");
        events.audit(user, "request.status_changed", r.id(),
                "Request status changed from " + before + " to " + r.status + ".");
        return repo.save(r);
    }

    /** Marks the request PROVISIONING and asks provisioning-service, after the commit, to grant it. */
    private void provision(AccessRequest r) {
        AccessRequest.Status before = r.status;
        r.status = AccessRequest.Status.PROVISIONING;
        events.audit("system", "request.status_changed", r.id(),
                "Request status changed from " + before + " to " + r.status + ".");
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
        return new ProvisioningRequested(EventPublisher.newId(), Instant.now(), r.id(), r.catalogueId, r.capability,
                r.optionName, r.requester, r.permanent, r.months, r.days, r.cmdbCiId,
                r.freshserviceServiceItemId, r.opaPath, opaValue,
                r.directoryGroupName, r.directoryGroupDescription, r.directoryTargetUser,
                r.directoryRequiredKts == null || r.directoryRequiredKts.isBlank()
                        ? List.of() : List.of(r.directoryRequiredKts.split("\\R")),
                r.expiresAt, r.backupOwner,
                r.capability.equalsIgnoreCase(JOINER_JOURNEY) ? r.startDate
                        : r.capability.equalsIgnoreCase(LEAVER_JOURNEY) ? r.lastWorkingDay : null);
    }

    /**
     * Applies a provisioning outcome. SUCCEEDED makes the request ACTIVE (also after a successful
     * retry of a failed job, or once a PENDING_KT membership's KTs are complete); PENDING_KT holds a
     * membership until its required KTs are done; FAILED marks a waiting request FAILED; REVOKED (expiry, a leaver's
     * access removal, or an ad-hoc revoke) moves an ACTIVE request to REVOKED. Stale or repeated
     * events are ignored.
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
        boolean changed = false;
        switch (e.status()) {
            case SUCCEEDED -> {
                if (before == AccessRequest.Status.PROVISIONING || before == AccessRequest.Status.FAILED
                        || before == AccessRequest.Status.PENDING_KT) {
                    r.status = AccessRequest.Status.ACTIVE;
                    changed = true;
                }
                if (!java.util.Objects.equals(r.expiresAt, e.expiresAt())) {
                    r.expiresAt = e.expiresAt();
                    changed = true;
                }
            }
            case FAILED -> {
                if (before == AccessRequest.Status.PROVISIONING || before == AccessRequest.Status.PENDING_KT) {
                    r.status = AccessRequest.Status.FAILED;
                    changed = true;
                }
            }
            case PENDING_KT -> {
                if (before == AccessRequest.Status.PROVISIONING || before == AccessRequest.Status.FAILED) {
                    r.status = AccessRequest.Status.PENDING_KT;
                    changed = true;
                }
            }
            case REVOKED -> {
                if (before == AccessRequest.Status.ACTIVE) {
                    r.status = AccessRequest.Status.REVOKED;
                    r.closedByRequestId = e.causeRequestId();
                    changed = true;
                    if (r.capability.equalsIgnoreCase(LEAVER_JOURNEY)) {
                        closeWaitingRequestsOf(r);
                    }
                }
            }
        }
        if (changed) {
            repo.save(r);
            if (before != r.status) {
                events.audit("system", "request.status_changed", r.id(),
                        "Request status changed from " + before + " to " + r.status + ".");
            }
            log.info("{} is now {} with expiry {} (provisioning job {} {})",
                    r.id(), r.status, r.expiresAt, e.jobId(), e.status());
        }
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
        opa.require(viewInput(r, user));
        return r;
    }

    private boolean canView(AccessRequest r, String user) {
        return involves(r, user) || opa.decide(viewInput(r, user)).allow();
    }

    private static Map<String, Object> viewInput(AccessRequest r, String user) {
        List<String> approvers = new ArrayList<>();
        r.steps.forEach(s -> {
            approvers.addAll(csv(s.assignees));
            if (s.decidedBy != null) approvers.add(s.decidedBy);
        });
        return Map.of("action", "view", "user", user,
                "request", Map.of("requester", r.requester, "backup_owner", r.backupOwner, "approvers", approvers,
                        "catalogue", r.catalogueId, "capability", r.capability));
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
            case "lifecycle" -> repo.findByCapabilityInOrderBySeqDesc(List.of(JOINER_JOURNEY, LEAVER_JOURNEY)).stream()
                    .filter(r -> canView(r, user)).toList();
            default -> throw ApiException.badRequest("BAD_SCOPE",
                    "scope must be mine, approvals, decided, involved, lifecycle or all");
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
                s.note = "Moved from " + before + " to " + s.assignees + " (approver availability changed)";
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
            csv(s.assignees).forEach(a -> events.notifyApproval(a, subject,
                    r.id() + ": " + r.capability + " (" + r.optionName + ") for " + r.requester, r.id()));
        }
    }

    static List<String> csv(String s) {
        return s == null || s.isBlank() ? List.of() : Arrays.stream(s.split(",")).map(String::trim).toList();
    }
}
