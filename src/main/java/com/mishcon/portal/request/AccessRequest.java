package com.mishcon.portal.request;

import jakarta.persistence.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Entity
@Table(name = "access_requests")
public class AccessRequest {
    /**
     * SCHEDULED: approved, waiting for its effective date (joiners and leavers).
     * COMPLETED: a joiner or leaver change, or a one-off Cloud change, that has been carried out.
     * REVOKED: access that was granted and has been taken away (it expired, or the person left).
     */
    public enum Status { PENDING_APPROVAL, SCHEDULED, PROVISIONING, ACTIVE, COMPLETED, REVOKED, REJECTED, CANCELLED, FAILED }

    /** The database number. The visible id is REQ-(1000 + seq). */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long seq;
    String catalogueId;
    /** Copied from the catalogue when the request is raised, so approvers who cannot see it still get a name. */
    String catalogueName;
    String capability;
    /** Low, Medium or High. Copied from the capability card. */
    String risk;
    String optionName;
    String requester;
    String targetUser;
    String backupOwner;
    @Column(length = 2000)
    String justification;
    boolean permanent;
    int months;
    int days;
    Instant expiresAt;
    String cmdbCiId;
    @Column(length = 500)
    String cmdbUrl;
    String freshserviceServiceItemId;
    @Column(length = 500)
    String freshserviceUrl;
    @Enumerated(EnumType.STRING)
    Status status = Status.PENDING_APPROVAL;
    Instant createdAt = Instant.now();
    Instant decidedAt;
    /** Set when this request is an OPA configuration change. */
    String opaPath;
    @Column(length = 4000)
    String opaValueJson;
    String directoryGroupName;
    @Column(length = 1000)
    String directoryGroupDescription;
    String directoryTargetUser;
    @Column(length = 4000)
    String directoryRequiredKts;
    LocalDate lastWorkingDay;
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "request_details", joinColumns = @JoinColumn(name = "request_seq"))
    @MapKeyColumn(name = "detail_key", length = 64)
    @Column(name = "detail_value", length = 2000)
    Map<String, String> details = new LinkedHashMap<>();

    // ---- joiner and leaver requests only -------------------------------------------
    /** JOIN or LEAVE. Null for ordinary access requests. */
    String personAction;
    /** The joiner's new portal id, or the leaver's id. */
    String personId;
    String personName;
    String personTitle;
    /** The joiner's team id, or the leaver's teams (comma separated). */
    String personTeam;
    /** Start date for a joiner, last working day for a leaver. The change runs on this date. */
    LocalDate effectiveDate;
    /** The leaver's L1 managers when the request was raised (comma separated). They are told when it is done. */
    String personManagers;

    @OneToMany(mappedBy = "request", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
    @OrderBy("position ASC")
    List<ApprovalStep> steps = new ArrayList<>();

    protected AccessRequest() {}

    AccessRequest(String catalogueId, String capability, String optionName, String requester, String backupOwner,
                  String justification, boolean permanent, int months, int days, String directoryGroupName,
                  String directoryGroupDescription, String directoryTargetUser, List<String> directoryRequiredKts) {
        this(catalogueId, capability, optionName, requester, backupOwner, justification, permanent, months, days,
                directoryGroupName, directoryGroupDescription, directoryTargetUser, directoryRequiredKts, null, Map.of());
    }

    AccessRequest(String catalogueId, String capability, String optionName, String requester, String backupOwner,
                  String justification, boolean permanent, int months, int days, String directoryGroupName,
                  String directoryGroupDescription, String directoryTargetUser, List<String> directoryRequiredKts,
                  String targetUser, Map<String, String> details) {
        this.catalogueId = catalogueId;
        this.capability = capability;
        this.optionName = optionName;
        this.requester = requester;
        this.targetUser = targetUser;
        this.backupOwner = backupOwner;
        this.justification = justification;
        this.permanent = permanent;
        this.months = months;
        this.days = days;
        this.directoryGroupName = directoryGroupName;
        this.directoryGroupDescription = directoryGroupDescription;
        this.directoryTargetUser = directoryTargetUser;
        this.directoryRequiredKts = directoryRequiredKts == null ? "" : String.join("\n", directoryRequiredKts);
        this.details.putAll(details);
    }

    String id() {
        return "REQ-" + (1000 + seq);
    }

    static long seqOf(String id) {
        try {
            return Long.parseLong(id.replaceFirst("^REQ-", "")) - 1000;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    boolean isLifecycle() {
        return personAction != null;
    }

    /** First step without a decision, or null when all are decided. */
    ApprovalStep current() {
        return steps.stream().filter(s -> s.decision == null).findFirst().orElse(null);
    }
}
