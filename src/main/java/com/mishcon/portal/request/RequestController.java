package com.mishcon.portal.request;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/requests")
public class RequestController {
    private final RequestService service;

    public RequestController(RequestService service) {
        this.service = service;
    }

    // ---- inputs ----------------------------------------------------------------

    public record CreateRequest(
            @NotBlank String catalogueId,
            @NotBlank String capability,
            @NotBlank String option,
            @NotBlank String justification,
            @NotBlank String backupOwner,
            boolean permanent,
            @Min(0) @Max(24) int months,
            @Min(0) @Max(30) int days,
            /** Only for OPA configuration changes. Example: catalogs/iam_catalogue/visible_to */
            String opaPath,
            Object opaValue,
            @Size(max = 128) String directoryGroupName,
            @Size(max = 1000) String directoryGroupDescription,
            @Size(max = 256) String directoryTargetUser,
            @Size(max = 50) List<@NotBlank @Size(max = 128) String> directoryRequiredKts,
            LocalDate lastWorkingDay,
            /** Only for "Onboard a joiner" and "Offboard a leaver". */
            @Valid PersonInput person,
            @Size(max = 32) Map<String, String> details,
            @Size(max = 80) String targetUser) {
        public CreateRequest(String catalogueId, String capability, String option, String justification,
                             String backupOwner, boolean permanent, int months, int days, String opaPath,
                             Object opaValue, String directoryGroupName, String directoryGroupDescription,
                             String directoryTargetUser, List<String> directoryRequiredKts,
                             LocalDate lastWorkingDay, PersonInput person) {
            this(catalogueId, capability, option, justification, backupOwner, permanent, months, days, opaPath,
                    opaValue, directoryGroupName, directoryGroupDescription, directoryTargetUser,
                    directoryRequiredKts, lastWorkingDay, person, Map.of(), null);
        }
    }

    /**
     * A joiner: name, title, team and start date (the portal id is generated).
     * A leaver: id and last working day.
     */
    public record PersonInput(
            @Size(max = 80) String id,
            @Size(max = 80) String name,
            @Size(max = 80) String title,
            @Size(max = 80) String team,
            LocalDate date) {}

    public record DecisionRequest(@NotNull ApprovalStep.Decision decision, String comment) {}

    public record DelegateRequest(@NotBlank String to) {}

    // ---- views -----------------------------------------------------------------

    public record StepView(String level, List<String> assignees, String delegatedFrom, String decision,
                           String decidedBy, Instant decidedAt, String comment, String note, boolean current) {}

    /** action is JOIN or LEAVE. */
    public record PersonView(String action, String id, String name, String title, String team, LocalDate date,
                             List<String> managers) {
        static PersonView of(AccessRequest r) {
            return r.isLifecycle() ? new PersonView(r.personAction, r.personId, r.personName, r.personTitle, r.personTeam,
                    r.effectiveDate, RequestService.csv(r.personManagers)) : null;
        }
    }

    public record RequestView(String id, String catalogueId, String catalogueName, String capability, String risk,
                              String option, String requester,
                              String backupOwner, String justification, boolean permanent, int months, int days,
                              String status, Instant createdAt, Instant decidedAt, Instant expiresAt, String opaPath,
                              String cmdbCiId, String cmdbUrl, String freshserviceServiceItemId, String freshserviceUrl,
                              String directoryGroupName, String directoryGroupDescription, String directoryTargetUser,
                              List<String> directoryRequiredKts, LocalDate lastWorkingDay, List<StepView> steps,
                              PersonView person, String targetUser, Map<String, String> details) {
        static RequestView of(AccessRequest r) {
            ApprovalStep cur = r.current();
            List<StepView> steps = r.steps.stream().map(s -> new StepView(s.level, RequestService.csv(s.assignees),
                    s.delegatedFrom, s.decision == null ? null : s.decision.name(), s.decidedBy, s.decidedAt, s.comment,
                    s.note, s == cur && r.status == AccessRequest.Status.PENDING_APPROVAL)).toList();
            return new RequestView(r.id(), r.catalogueId, r.catalogueName, r.capability, r.risk, r.optionName,
                    r.requester, r.backupOwner,
                    r.justification, r.permanent, r.months, r.days, r.status.name(), r.createdAt, r.decidedAt,
                    r.expiresAt, r.opaPath, r.cmdbCiId, r.cmdbUrl, r.freshserviceServiceItemId, r.freshserviceUrl,
                    r.directoryGroupName, r.directoryGroupDescription, r.directoryTargetUser,
                    r.directoryRequiredKts == null || r.directoryRequiredKts.isBlank()
                            ? List.of() : List.of(r.directoryRequiredKts.split("\\R")),
                    r.lastWorkingDay, steps, PersonView.of(r), r.targetUser, Map.copyOf(r.details));
        }
    }

    // ---- endpoints -------------------------------------------------------------

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RequestView create(@Valid @RequestBody CreateRequest in, @RequestHeader("X-User") String user) {
        return RequestView.of(service.create(in, user));
    }

    /**
     * scope = mine (raised by me or I am the backup owner) | approvals (waiting for me) | decided (by me)
     * | involved (every request I can see) | all (super admins only)
     */
    @GetMapping
    public List<RequestView> list(@RequestParam(defaultValue = "mine") String scope, @RequestHeader("X-User") String user) {
        return service.list(scope, user).stream().map(RequestView::of).toList();
    }

    /** The repositories a "Grant repository access" request can name, and how many at once. */
    @GetMapping("/repositories")
    public RepositoryOptions repositories() {
        return new RepositoryOptions(service.productRepositories(), RequestService.MAX_REPOSITORIES);
    }

    public record RepositoryOptions(List<String> repositories, int max) {}

    @GetMapping("/{id}")
    public RequestView get(@PathVariable String id, @RequestHeader("X-User") String user) {
        return RequestView.of(service.get(id, user));
    }

    @GetMapping("/{id}/activity")
    public List<Map<String, Object>> activity(@PathVariable String id, @RequestHeader("X-User") String user) {
        return service.activity(id, user);
    }

    @PostMapping("/{id}/decision")
    public RequestView decide(@PathVariable String id, @Valid @RequestBody DecisionRequest in, @RequestHeader("X-User") String user) {
        return RequestView.of(service.decide(id, user, in.decision(), in.comment()));
    }

    @PostMapping("/{id}/delegate")
    public RequestView delegate(@PathVariable String id, @Valid @RequestBody DelegateRequest in, @RequestHeader("X-User") String user) {
        return RequestView.of(service.delegate(id, user, in.to()));
    }

    /** Internal: ask OPA again who should approve every waiting step. The BFF calls it after an availability change. */
    @PostMapping("/internal/reroute")
    public Map<String, Integer> reroute() {
        return Map.of("rerouted", service.rerouteNow());
    }

    @PostMapping("/{id}/cancel")
    public RequestView cancel(@PathVariable String id, @RequestHeader("X-User") String user) {
        return RequestView.of(service.cancel(id, user));
    }
}
