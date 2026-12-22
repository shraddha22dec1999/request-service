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
            /** Joiner journey only: what the joiner fills in on the form. */
            @Valid JoinerDetails joiner) {}

    public record JoinerDetails(LocalDate startDate, @Size(max = 128) String jobTitle,
                                @Size(max = 128) String workLocation, @Size(max = 64) String equipment) {}

    public record DecisionRequest(@NotNull ApprovalStep.Decision decision, String comment) {}

    public record DelegateRequest(@NotBlank String to) {}

    // ---- views -----------------------------------------------------------------

    public record StepView(String level, List<String> assignees, String delegatedFrom, String decision,
                           String decidedBy, Instant decidedAt, String comment, String note, boolean current) {}

    public record RequestView(String id, String catalogueId, String catalogueName, String capability, String risk,
                              String option, String requester,
                              String backupOwner, String justification, boolean permanent, int months, int days,
                              String status, Instant createdAt, Instant decidedAt, Instant expiresAt, String opaPath,
                              String cmdbCiId, String cmdbUrl, String freshserviceServiceItemId, String freshserviceUrl,
                              String directoryGroupName, String directoryGroupDescription, String directoryTargetUser,
                              List<String> directoryRequiredKts, LocalDate lastWorkingDay, String parentRequestId,
                              String closedByRequestId, LocalDate requesterLeavingOn, JoinerDetails joiner,
                              List<StepView> steps) {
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
                    r.lastWorkingDay, r.parentRequestId, r.closedByRequestId, r.requesterLeavingOn,
                    r.startDate == null ? null : new JoinerDetails(r.startDate, r.jobTitle, r.workLocation, r.equipment),
                    steps);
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
     * | lifecycle (joiner and leaver journeys I can see: my own, my reports', all of them for the People team)
     */
    @GetMapping
    public List<RequestView> list(@RequestParam(defaultValue = "mine") String scope, @RequestHeader("X-User") String user) {
        return service.list(scope, user).stream().map(RequestView::of).toList();
    }

    @GetMapping("/{id}")
    public RequestView get(@PathVariable String id, @RequestHeader("X-User") String user) {
        return RequestView.of(service.get(id, user));
    }

    /**
     * A joiner or leaver journey and what it did: the requests it raised (joiner) and the
     * requests it revoked or cancelled (leaver). Visible to whoever can see the journey.
     */
    @GetMapping("/{id}/journey")
    public Map<String, List<RequestView>> journey(@PathVariable String id, @RequestHeader("X-User") String user) {
        RequestService.Journey j = service.journey(id, user);
        return Map.of("raised", j.raised().stream().map(RequestView::of).toList(),
                "closed", j.closed().stream().map(RequestView::of).toList());
    }

    /** Internal: where each person's joiner and leaver journeys stand. The BFF builds the people list from it. */
    @GetMapping("/internal/lifecycle")
    public List<RequestService.LifecycleState> lifecycle() {
        return service.lifecycleStates();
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
