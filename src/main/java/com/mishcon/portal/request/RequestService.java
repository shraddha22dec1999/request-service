package com.mishcon.portal.request;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.CloudCatalogue;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import com.mishcon.portal.common.ProductAccessGroups;
import com.mishcon.portal.common.events.PersonChange;
import com.mishcon.portal.common.events.ProvisioningCompleted;
import com.mishcon.portal.common.events.ProvisioningRequested;
import com.mishcon.portal.common.events.Topics;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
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
            AccessRequest.Status.PENDING_APPROVAL, AccessRequest.Status.PROVISIONING, AccessRequest.Status.ACTIVE);

    static final String GROUP_ADMIN = "Group admin";

    private final RequestRepository repo;
    private final OpaClient opa;
    private final EventPublisher events;
    private final Clients clients;
    private final ObjectMapper json;
    private final Set<String> superAdmins;
    private final Lifecycle lifecycle;
    private final List<String> productRepositories;
    static final int MAX_REPOSITORIES = 10;

    public RequestService(RequestRepository repo, OpaClient opa, EventPublisher events, Clients clients,
                          ObjectMapper json, @Value("${portal.super-admins:}") String superAdmins, Lifecycle lifecycle,
                          @Value("${portal.product-repositories:}") List<String> productRepositories) {
        this.productRepositories = productRepositories.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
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
        validateBackupOwner(user, in.backupOwner());
        opa.require(Map.of("action", "request", "user", user, "backup_owner", in.backupOwner(),
                "catalog", in.catalogueId()));

        Clients.CatalogueDetail cat = loadCatalogue(in.catalogueId());
        Clients.CapabilityView cap = cat.capabilities().stream().filter(c -> c.name().equals(in.capability()))
                .findFirst().orElseThrow(() -> ApiException.badRequest("BAD_CAPABILITY", "Unknown capability " + in.capability()));
        if (!cap.options().contains(in.option())) {
            throw ApiException.badRequest("BAD_OPTION", "Unknown option " + in.option());
        }
        boolean productCatalogue = in.catalogueId().equals("app_engg_catalogue");
        boolean cloudCatalogue = in.catalogueId().equals(CloudCatalogue.ID);
        String targetUser = targetUser(in, user,
                productCatalogue || cloudCatalogue && CloudCatalogue.isAccess(in.capability()));
        Map<String, String> details = cloudCatalogue
                ? CloudCatalogue.details(in.capability(), in.option(), in.details()) : productDetails(in, productCatalogue);
        if (productCatalogue && in.capability().equals("Grant repository access")) {
            details = Map.of("repository", String.join(", ", checkedRepositories(details.get("repository"))));
        }
        List<String> productGroups = productCatalogue
                ? ProductAccessGroups.groupsForRequest(in.capability(), in.option(), details) : List.of();
        boolean groupAccess = !productGroups.isEmpty();
        String action = Lifecycle.actionFor(in.capability());
        if (action == null && in.person() != null) {
            throw ApiException.badRequest("BAD_PERSON", "Person details are only for joiner and leaver requests");
        }
        boolean journey = isJourney(in.capability());
        boolean timedAccess = !productCatalogue || groupAccess
                || (in.capability().equalsIgnoreCase("Request an API key") && !in.option().equals("Revoke a key"));
        if (productCatalogue && !timedAccess && (!in.permanent() || in.months() != 0 || in.days() != 0)) {
            throw ApiException.badRequest("BAD_DURATION", "This Product request does not have an access duration");
        }
        if (cloudCatalogue) {
            requireCloudDuration(in);
        }
        if (action == null && !journey && !in.permanent() && in.months() == 0 && in.days() == 0) {
            throw ApiException.badRequest("BAD_DURATION", "Choose at least 1 day or 1 month, or permanent access");
        }
        validateDirectoryRequest(in);

        AccessRequest r = new AccessRequest(in.catalogueId(), in.capability(), in.option(), user, in.backupOwner(),
                in.justification(), in.permanent(), in.months(), in.days(),
                // A request for several repositories has several groups; they follow from its details.
                !groupAccess ? in.directoryGroupName() : productGroups.size() == 1 ? productGroups.get(0) : null,
                in.directoryGroupDescription(),
                !groupAccess ? in.directoryTargetUser() : targetUser,
                in.directoryRequiredKts(), targetUser, details);
        r.catalogueName = cat.catalogue().name();
        r.risk = cap.risk();
        if (action != null) {
            lifecycle.apply(r, action, in.person(), user);
        }
        r.lastWorkingDay = in.lastWorkingDay();
        if (journey && in.capability().equalsIgnoreCase("Leaver journey")) {
            r.expiresAt = in.lastWorkingDay().atStartOfDay(ZoneOffset.UTC).toInstant();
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
        if (CloudCatalogue.handles(in.catalogueId(), in.capability())) {
            requireCloudRequestPossible(r);
        }

        if (groupAccess) {
            rejectGroupsAlreadyCovered(r, productGroups);
            // The groups share one role group, so they all have the same admin.
            String owner = null;
            for (String group : productGroups) {
                owner = clients.ensureProductGroup(group).owner();
            }
            if (owner == null || owner.isBlank()) {
                throw new ApiException(HttpStatus.BAD_GATEWAY, "GROUP_ADMIN_UNAVAILABLE",
                        "The Product access group has no configured admin");
            }
            List<String> approvers = groupApprovers(owner, user, targetUser);
            ApprovalStep step = new ApprovalStep(r, 0, GROUP_ADMIN, String.join(",", approvers));
            if (!approvers.contains(owner)) {
                step.note = "Sent to " + step.assignees + " because group admin " + owner
                        + " cannot approve their own access or is away";
            }
            r.steps.add(step);
        } else {
            List<String> l1 = decidersFor(user, targetUser, approversFor(user, "L1", cat.catalogue().l1()));
            List<String> l2 = decidersFor(user, targetUser, approversFor(user, "L2", cat.catalogue().l2()));
            if (new LinkedHashSet<>(l1).equals(new LinkedHashSet<>(l2))) {
                r.steps.add(new ApprovalStep(r, 0, "L1+L2", String.join(",", l1)));
            } else {
                r.steps.add(new ApprovalStep(r, 0, "L1", String.join(",", l1)));
                r.steps.add(new ApprovalStep(r, 1, "L2", String.join(",", l2)));
            }
        }
        r = repo.saveAndFlush(r);

        events.audit(user, "request.created", r.id(), "Requested " + r.capability + ": " + describe(r)
                + ", backup owner " + r.backupOwner + "; status " + r.status);
        notifyCurrent(r, "Approval needed");
        return r;
    }

    private static void requireCloudDuration(RequestController.CreateRequest in) {
        boolean ends = !in.permanent();
        switch (CloudCatalogue.timing(in.capability(), in.option())) {
            case NONE -> {
                if (ends || in.months() != 0 || in.days() != 0) {
                    throw ApiException.badRequest("BAD_DURATION", "This Cloud request does not have a duration");
                }
            }
            case REQUIRED -> {
                if (!ends) throw ApiException.badRequest("BAD_DURATION", "Cloud roles are always for a limited time");
            }
            case OPTIONAL -> { }
        }
    }

    /** Refuses a request that cannot be carried out, or that another open request already asks for. */
    private void requireCloudRequestPossible(AccessRequest r) {
        String person = r.targetUser == null ? r.requester : r.targetUser;
        String claim = CloudCatalogue.claim(r.catalogueId, r.capability, r.optionName, r.details, person);
        if (claim != null) {
            for (AccessRequest open : repo.findByCatalogueIdAndStatusIn(r.catalogueId,
                    List.of(AccessRequest.Status.PENDING_APPROVAL, AccessRequest.Status.PROVISIONING))) {
                if (claim.equals(CloudCatalogue.claim(open.catalogueId, open.capability, open.optionName, open.details,
                        open.targetUser == null ? open.requester : open.targetUser))) {
                    throw ApiException.conflict("DUPLICATE_REQUEST", open.id() + " already asks for this and is not finished yet.");
                }
            }
        }
        try {
            clients.checkCloud(r.capability, r.optionName, person, r.details);
        } catch (RestClientException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "CLOUD_CHECK_UNAVAILABLE",
                    "Could not check this against the cloud inventory. Try again in a moment.");
        }
    }

    /** Nobody approves their own access: when it is for one of the approvers, the others or a super admin decide. */
    private List<String> decidersFor(String requester, String target, List<String> approvers) {
        if (target == null || !approvers.contains(target)) return approvers;
        List<String> others = approvers.stream().filter(a -> !a.equals(target)).toList();
        if (others.isEmpty()) {
            others = superAdmins.stream().filter(a -> !a.equals(target) && !a.equals(requester)).toList();
        }
        if (others.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_APPROVER", "Nobody else is available to approve this access");
        }
        return others;
    }

    private String targetUser(RequestController.CreateRequest in, String user, boolean onBehalf) {
        if (!onBehalf) {
            if (in.targetUser() != null && !in.targetUser().isBlank()) {
                throw ApiException.badRequest("BAD_TARGET_USER", "This request cannot be raised for someone else");
            }
            return null;
        }
        String target = in.targetUser() == null || in.targetUser().isBlank() ? user : in.targetUser().trim();
        if (!target.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")) {
            throw ApiException.badRequest("BAD_TARGET_USER", "Choose an active employee");
        }
        Object person = opa.getData("people/" + target);
        Set<String> leavers = stringSet(opa.getData("platform/leavers"));
        if (!(person instanceof Map<?, ?>) || leavers.contains(target)) {
            throw ApiException.badRequest("BAD_TARGET_USER", "Choose an active employee");
        }
        return target;
    }

    static Map<String, String> productDetails(RequestController.CreateRequest in, boolean productCatalogue) {
        Map<String, String> supplied = in.details() == null ? Map.of() : in.details();
        if (!productCatalogue) {
            if (!supplied.isEmpty()) {
                throw ApiException.badRequest("BAD_REQUEST_DETAILS", "Card details are not supported for this catalogue");
            }
            return Map.of();
        }
        Set<String> required = switch (in.capability()) {
            case "Grant repository access" -> Set.of("repository");
            case "Run GitHub workflow" -> in.option().equals("Run a release workflow")
                    ? Set.of("repository", "workflowName", "branch", "environment", "releaseVersion")
                    : Set.of("repository", "workflowName", "branch", "environment");
            case "Create a Jira project" -> Set.of("projectName", "projectKey", "projectDescription");
            case "Request an API key" -> in.option().equals("Create a key")
                    ? Set.of("apiName", "environment", "scope")
                    : Set.of("apiName", "environment", "scope", "keyReference");
            case "Request Confluence space access" -> Set.of("spaceName");
            case "Create a Confluence space" -> Set.of("spaceName", "spaceDescription");
            case "Request Jira project access" -> Set.of("projectName");
            // Cards a catalogue owner adds later: at least what it is for, by name and description.
            default -> Set.of("resourceName", "resourceDescription");
        };
        Map<String, String> details = new HashMap<>();
        for (Map.Entry<String, String> entry : supplied.entrySet()) {
            if (!required.contains(entry.getKey()) || entry.getValue() == null || entry.getValue().isBlank()) {
                throw ApiException.badRequest("BAD_REQUEST_DETAILS", "Invalid Product request details");
            }
            String value = entry.getValue().trim();
            if (value.length() > 2000) {
                throw ApiException.badRequest("BAD_REQUEST_DETAILS", "Product request details are too long");
            }
            if (entry.getKey().equals("projectKey") && !value.matches("[A-Z][A-Z0-9]{1,9}")) {
                throw ApiException.badRequest("BAD_PROJECT_KEY",
                        "Project key must be 2-10 capital letters or digits, starting with a letter");
            }
            details.put(entry.getKey(), value);
        }
        if (!details.keySet().containsAll(required)) {
            throw ApiException.badRequest("REQUEST_DETAILS_REQUIRED",
                    "Required details: " + String.join(", ", required.stream().sorted().toList()));
        }
        return Map.copyOf(details);
    }

    private static Set<String> stringSet(Object value) {
        if (!(value instanceof List<?> values)) return Set.of();
        return values.stream().filter(String.class::isInstance).map(String.class::cast)
                .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * Who decides a group access request: the group's admin. When the admin is the requester, the
     * person it is for, away or has left, it goes to the admin's own manager, then to super admins.
     */
    private List<String> groupApprovers(String owner, String requester, String target) {
        Set<String> unavailable = new LinkedHashSet<>(stringSet(opa.getData("platform/leavers")));
        unavailable.addAll(stringSet(opa.getData("platform/inactive")));
        unavailable.add(requester);
        if (target != null) unavailable.add(target);
        if (!unavailable.contains(owner)) return List.of(owner);
        List<String> managers = approversFor(owner, "L1", "").stream()
                .filter(a -> !a.isBlank() && !unavailable.contains(a)).toList();
        if (!managers.isEmpty()) return managers;
        List<String> admins = superAdmins.stream().filter(a -> !unavailable.contains(a)).toList();
        if (admins.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_GROUP_APPROVER",
                    "Nobody is available to approve access to this group");
        }
        return admins;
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

    /** The same person cannot be given a group twice, whoever asks and whatever else is in the request. */
    private void rejectGroupsAlreadyCovered(AccessRequest candidate, List<String> groups) {
        Instant now = Instant.now();
        for (AccessRequest existing : repo.findByCatalogueIdAndCapabilityAndOptionNameAndStatusIn(
                candidate.catalogueId, candidate.capability, candidate.optionName, DUPLICATE_REQUEST_STATUSES)) {
            if (!isOpen(existing, now) || !targetKey(existing.targetUser).equals(targetKey(candidate.targetUser))) continue;
            List<String> held = ProductAccessGroups.groupsForRequest(existing.capability, existing.optionName, existing.details);
            if (held.stream().anyMatch(groups::contains)) {
                Set<String> shared = new LinkedHashSet<>(ProductAccessGroups.repositories(candidate.details.get("repository")));
                shared.retainAll(ProductAccessGroups.repositories(existing.details.get("repository")));
                throw ApiException.conflict("DUPLICATE_REQUEST", (shared.isEmpty() ? "This access"
                        : candidate.optionName + " to " + String.join(", ", shared))
                        + " is already covered by " + existing.id() + ".");
            }
        }
    }

    /** The repositories people can ask for, for the request form. */
    List<String> productRepositories() {
        return productRepositories;
    }

    private List<String> checkedRepositories(String detail) {
        List<String> chosen = ProductAccessGroups.repositories(detail);
        if (chosen.isEmpty()) {
            throw ApiException.badRequest("REQUEST_DETAILS_REQUIRED", "Choose at least one repository");
        }
        if (chosen.size() > MAX_REPOSITORIES) {
            throw ApiException.badRequest("TOO_MANY_REPOSITORIES",
                    "Choose at most " + MAX_REPOSITORIES + " repositories in one request");
        }
        List<String> unknown = chosen.stream().filter(name -> !productRepositories.contains(name)).toList();
        if (!unknown.isEmpty()) {
            throw ApiException.badRequest("UNKNOWN_REPOSITORY", "Unknown repository: " + String.join(", ", unknown));
        }
        return chosen;
    }

    private static boolean isOpen(AccessRequest request, Instant now) {
        return switch (request.status) {
            case PENDING_APPROVAL, PROVISIONING -> true;
            case ACTIVE -> request.expiresAt == null || request.expiresAt.isAfter(now);
            default -> false;
        };
    }

    private static boolean sameRequestTarget(AccessRequest existing, AccessRequest candidate) {
        return Objects.equals(existing.opaPath, candidate.opaPath)
                && Objects.equals(existing.opaValueJson, candidate.opaValueJson)
                && targetKey(existing.directoryGroupName).equals(targetKey(candidate.directoryGroupName))
                && targetKey(existing.directoryTargetUser).equals(targetKey(candidate.directoryTargetUser))
                && targetKey(existing.targetUser).equals(targetKey(candidate.targetUser))
                && Objects.equals(existing.details, candidate.details);
    }

    private static String targetKey(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    static void validateDirectoryRequest(RequestController.CreateRequest in) {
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
        if (lifecycle) {
            if (joiner && (!in.permanent() || in.lastWorkingDay() != null)) {
                throw ApiException.badRequest("BAD_JOINER_REQUEST",
                        "A joiner journey is a permanent request for the signed-in employee");
            }
            if (leaver && (in.permanent() || in.lastWorkingDay() == null
                    || in.months() != 0 || in.days() != 0)) {
                throw ApiException.badRequest("BAD_LEAVER_REQUEST",
                        "A leaver journey requires a last working day and no duration");
            }
            if (leaver && in.lastWorkingDay().isBefore(LocalDate.now(ZoneOffset.UTC))) {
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

    private static boolean hasDirectoryDetails(RequestController.CreateRequest in) {
        return in.directoryGroupName() != null && !in.directoryGroupName().isBlank()
                || in.directoryGroupDescription() != null && !in.directoryGroupDescription().isBlank()
                || in.directoryTargetUser() != null && !in.directoryTargetUser().isBlank()
                || in.directoryRequiredKts() != null && !in.directoryRequiredKts().isEmpty();
    }

    private static boolean isJourney(String capability) {
        return capability.equalsIgnoreCase("Joiner journey") || capability.equalsIgnoreCase("Leaver journey");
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
        if (step.level.equals(GROUP_ADMIN)) {
            if (r.requester.equals(user) || user.equals(r.targetUser)
                    || !csv(step.assignees).contains(user)) {
                throw ApiException.forbidden("Only this access group's admin can decide the request");
            }
        } else {
            if (user.equals(r.targetUser)) {
                throw ApiException.forbidden("Nobody can decide a request for their own access");
            }
            Map<String, Object> input = new HashMap<>();
            input.put("action", decision == ApprovalStep.Decision.APPROVED ? "approve" : "reject");
            input.put("user", user);
            input.put("requester", r.requester);
            input.put("step", step.level.startsWith("L1") ? "L1" : "L2");
            input.put("delegates", step.delegatedFrom == null ? List.of() : csv(step.assignees));
            opa.require(input);
        }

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
            notifyRequesterAndTarget(r, "Request rejected",
                    r.id() + " was rejected by " + user + ". " + (comment == null ? "" : comment));
        } else if (r.current() == null) {
            r.decidedAt = Instant.now();
            if (r.effectiveDate != null && r.effectiveDate.isAfter(lifecycle.today())) {
                r.status = AccessRequest.Status.SCHEDULED;
                events.audit("system", "request.scheduled", r.id(), "Approved. Runs on " + r.effectiveDate);
                notifyRequesterAndTarget(r, "Request scheduled",
                        r.id() + " (" + describe(r) + ") is approved and runs on " + r.effectiveDate + ".");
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
        if (step.level.equals(GROUP_ADMIN)) {
            throw ApiException.badRequest("GROUP_ADMIN_CANNOT_DELEGATE",
                    "Group-admin requests must be decided by the configured group admin");
        }
        Map<String, Object> input = new HashMap<>();
        input.put("action", "delegate");
        input.put("user", user);
        input.put("requester", r.requester);
        input.put("step", step.level.startsWith("L1") ? "L1" : "L2");
        input.put("delegate_to", to);
        opa.require(input);
        if (to.equals(r.targetUser)) {
            throw ApiException.badRequest("BAD_DELEGATE", "This request is for " + to + ", so they cannot decide it");
        }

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
        AccessRequest r = find(id);
        if (r.status != AccessRequest.Status.SCHEDULED) {
            r = pending(id);
        }
        if (!r.requester.equals(user) && !user.equals(r.targetUser)) {
            throw ApiException.forbidden("Only the requester or target employee can cancel a request");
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
        PersonChange person = r.isLifecycle() ? new PersonChange(PersonChange.Action.valueOf(r.personAction), r.personId,
                r.personName, r.personTitle, r.personTeam, r.effectiveDate) : null;
        return new ProvisioningRequested(EventPublisher.newId(), Instant.now(), r.id(), r.catalogueId, r.capability,
                r.optionName, r.requester, r.permanent, r.months, r.days, r.cmdbCiId,
                r.freshserviceServiceItemId, r.opaPath, opaValue,
                r.directoryGroupName, r.directoryGroupDescription, r.directoryTargetUser,
                r.directoryRequiredKts == null || r.directoryRequiredKts.isBlank()
                        ? List.of() : List.of(r.directoryRequiredKts.split("\\R")),
                r.expiresAt, person, r.targetUser, r.details);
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
     * Applies a provisioning outcome. SUCCEEDED makes the request ACTIVE, or COMPLETED for a joiner,
     * a leaver or a one-off Cloud change (also after a successful retry of a failed job); FAILED marks a waiting request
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
        boolean changed = false;
        switch (e.status()) {
            case SUCCEEDED -> {
                if (before == AccessRequest.Status.PROVISIONING || before == AccessRequest.Status.FAILED) {
                    boolean done = r.isLifecycle() || !r.details.isEmpty()
                            && CloudCatalogue.isOneOff(r.catalogueId, r.capability, r.optionName);
                    r.status = done ? AccessRequest.Status.COMPLETED : AccessRequest.Status.ACTIVE;
                    if (r.isLifecycle()) {
                        completeLifecycle(r);
                    }
                    changed = true;
                }
                if (!java.util.Objects.equals(r.expiresAt, e.expiresAt())) {
                    r.expiresAt = e.expiresAt();
                    changed = true;
                }
            }
            case FAILED -> {
                if (before == AccessRequest.Status.PROVISIONING) {
                    r.status = AccessRequest.Status.FAILED;
                    changed = true;
                }
            }
            case REVOKED -> {
                // Only ordinary access becomes REVOKED. A joiner whose baseline is revoked stays COMPLETED.
                if (before == AccessRequest.Status.ACTIVE) {
                    r.status = AccessRequest.Status.REVOKED;
                    changed = true;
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
        if (r.targetUser != null) approvers.add(r.targetUser);
        opa.require(Map.of("action", "view", "user", user,
                "request", Map.of("requester", r.requester, "backup_owner", r.backupOwner, "approvers", approvers,
                        "catalogue", r.catalogueId, "capability", r.capability)));
        return r;
    }

    @Transactional(readOnly = true)
    public List<AccessRequest> list(String scope, String user) {
        return switch (scope) {
            case "mine" -> repo.findAllByOrderBySeqDesc().stream()
                    .filter(r -> r.requester.equals(user) || user.equals(r.targetUser) || user.equals(r.backupOwner)).toList();
            case "involved" -> isAdmin(user) ? repo.findAllByOrderBySeqDesc()
                    : repo.findAllByOrderBySeqDesc().stream().filter(r -> involves(r, user)).toList();
            case "all" -> {
                if (!isAdmin(user)) {
                    throw ApiException.forbidden("Only super admins can see every request");
                }
                yield repo.findAllByOrderBySeqDesc();
            }
            case "approvals" -> repo.findByStatusOrderBySeqDesc(AccessRequest.Status.PENDING_APPROVAL).stream()
                    .filter(r -> !r.requester.equals(user) && !user.equals(r.targetUser))
                    .filter(r -> csv(r.current().assignees).contains(user)
                            // Group access is decided by the group's admin only, not by any super admin.
                            || superAdmins.contains(user) && !r.current().level.equals(GROUP_ADMIN)).toList();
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
        return r.requester.equals(user) || user.equals(r.targetUser) || user.equals(r.backupOwner) || r.steps.stream().anyMatch(s ->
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
            if (s.level.equals(GROUP_ADMIN)) {
                moved += rerouteGroupStep(r, s);
                continue;
            }
            List<String> now = opa.decide(Map.of("action", "approvers", "user", r.requester, "requester", r.requester,
                    "step", s.level.startsWith("L1") ? "L1" : "L2")).approvers();
            try {
                now = decidersFor(r.requester, r.targetUser, now);
            } catch (ApiException e) {
                log.warn("{} stays with {}: {}", r.id(), s.assignees, e.getMessage());
                continue;
            }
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

    /** Moves a group step on when everyone it waits for is away or has left. */
    private int rerouteGroupStep(AccessRequest r, ApprovalStep s) {
        Set<String> gone = new LinkedHashSet<>(stringSet(opa.getData("platform/leavers")));
        gone.addAll(stringSet(opa.getData("platform/inactive")));
        if (!gone.containsAll(csv(s.assignees))) return 0;
        String before = s.assignees;
        try {
            s.assignees = String.join(",", groupApprovers(csv(before).get(0), r.requester, r.targetUser));
        } catch (ApiException e) {
            log.warn("{} stays with {}: {}", r.id(), before, e.getMessage());
            return 0;
        }
        s.note = "Moved from " + before + " to " + s.assignees + " (group admin away or has left)";
        events.audit("system", "request.escalated", r.id(), s.level + " moved from " + before + " to " + s.assignees);
        notifyCurrent(r, "Approval needed (escalated)");
        return 1;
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
                    r.id() + ": " + r.capability + " (" + describe(r) + ") for "
                            + (r.targetUser == null ? r.requester : r.targetUser), r.id()));
        }
    }

    private void notifyRequesterAndTarget(AccessRequest r, String subject, String body) {
        Set<String> recipients = new LinkedHashSet<>();
        recipients.add(r.requester);
        if (r.targetUser != null) recipients.add(r.targetUser);
        recipients.forEach(recipient -> events.notify(recipient, subject, body));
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
