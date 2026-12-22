package com.mishcon.portal.request;

import jakarta.persistence.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "access_requests")
public class AccessRequest {
    /** PENDING_KT: approved, but held back until the person completes the KTs the group requires. */
    public enum Status { PENDING_APPROVAL, PROVISIONING, ACTIVE, REJECTED, CANCELLED, FAILED, REVOKED, PENDING_KT }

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
    /** Set on a request a joiner journey raised for the joiner: the journey's id. */
    String parentRequestId;
    /** Set when a leaver journey revoked or cancelled this request: the journey's id. */
    String closedByRequestId;
    /** Set when the requester had a resignation approved or waiting: their last working day. */
    LocalDate requesterLeavingOn;
    /** Joiner journey details from the form. */
    LocalDate startDate;
    String jobTitle;
    String workLocation;
    String equipment;

    @OneToMany(mappedBy = "request", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
    @OrderBy("position ASC")
    List<ApprovalStep> steps = new ArrayList<>();

    protected AccessRequest() {}

    AccessRequest(String catalogueId, String capability, String optionName, String requester, String backupOwner,
                  String justification, boolean permanent, int months, int days, String directoryGroupName,
                  String directoryGroupDescription, String directoryTargetUser, List<String> directoryRequiredKts) {
        this.catalogueId = catalogueId;
        this.capability = capability;
        this.optionName = optionName;
        this.requester = requester;
        this.backupOwner = backupOwner;
        this.justification = justification;
        this.permanent = permanent;
        this.months = months;
        this.days = days;
        this.directoryGroupName = directoryGroupName;
        this.directoryGroupDescription = directoryGroupDescription;
        this.directoryTargetUser = directoryTargetUser;
        this.directoryRequiredKts = directoryRequiredKts == null ? "" : String.join("\n", directoryRequiredKts);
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

    /** First step without a decision, or null when all are decided. */
    ApprovalStep current() {
        return steps.stream().filter(s -> s.decision == null).findFirst().orElse(null);
    }
}
