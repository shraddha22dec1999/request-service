package com.mishcon.portal.request;

import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.OpaClient;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Joiner and leaver requests: which capabilities they are, who may raise them, and checking the
 * person details. The people and teams come from OPA data (data.people, data.teams).
 */
@Component
class Lifecycle {
    static final String JOINER = "Onboard a joiner";
    static final String LEAVER = "Offboard a leaver";
    /** Statuses of a request that has not finished yet. */
    static final Set<AccessRequest.Status> OPEN = Set.of(AccessRequest.Status.PENDING_APPROVAL,
            AccessRequest.Status.SCHEDULED, AccessRequest.Status.PROVISIONING);

    private final OpaClient opa;
    private final RequestRepository repo;
    private final ZoneId zone;

    Lifecycle(OpaClient opa, RequestRepository repo, @Value("${portal.zone:Europe/London}") String zone) {
        this.opa = opa;
        this.repo = repo;
        this.zone = ZoneId.of(zone);
    }

    /** JOIN, LEAVE, or null for an ordinary capability. */
    static String actionFor(String capability) {
        if (JOINER.equals(capability)) return "JOIN";
        if (LEAVER.equals(capability)) return "LEAVE";
        return null;
    }

    LocalDate today() {
        return LocalDate.now(zone);
    }

    /** Checks the person details and copies them onto the request. */
    void apply(AccessRequest r, String action, RequestController.PersonInput in, String user) {
        if (in == null) {
            throw ApiException.badRequest("PERSON_REQUIRED", "Enter the " + (action.equals("JOIN") ? "joiner" : "leaver") + " details");
        }
        Map<String, Object> me = profile(user);
        String role = String.valueOf(me.get("role"));
        if (!Set.of("l1", "l2", "admin").contains(role)) {
            throw ApiException.forbidden("Only managers (L1 or L2) and admins can raise joiner and leaver requests");
        }
        checkDate(in.date(), today());
        r.personAction = action;
        r.effectiveDate = in.date();
        r.permanent = true;
        r.months = 0;
        r.days = 0;
        if (action.equals("JOIN")) {
            applyJoiner(r, in);
        } else {
            applyLeaver(r, in, user);
        }
    }

    private void applyJoiner(AccessRequest r, RequestController.PersonInput in) {
        String name = trim(in.name());
        String title = trim(in.title());
        String team = trim(in.team());
        if (name.isEmpty()) throw ApiException.badRequest("BAD_PERSON", "Enter the joiner's full name");
        if (title.isEmpty()) throw ApiException.badRequest("BAD_PERSON", "Enter the joiner's job title");
        Map<String, Object> teams = map(opa.getData("teams"));
        if (!teams.containsKey(team)) throw ApiException.badRequest("BAD_TEAM", "Unknown team " + team);

        Set<String> taken = new HashSet<>(map(opa.getData("people")).keySet());
        teams.values().forEach(t -> {
            Map<String, Object> m = map(t);
            for (String k : List.of("l1", "l2", "members")) taken.addAll(strings(m.get(k)));
        });
        taken.addAll(strings(map(opa.getData("platform")).get("super_admins")));
        taken.addAll(strings(map(opa.getData("platform")).get("leavers")));
        repo.findAllByOrderBySeqDesc().stream().filter(x -> "JOIN".equals(x.personAction) && OPEN.contains(x.status))
                .forEach(x -> taken.add(x.personId));

        r.personId = idFor(name, taken);
        r.personName = name;
        r.personTitle = title;
        r.personTeam = team;
    }

    private void applyLeaver(AccessRequest r, RequestController.PersonInput in, String user) {
        String id = trim(in.id());
        if (id.isEmpty()) throw ApiException.badRequest("BAD_PERSON", "Choose the employee who is leaving");
        if (id.equals(user)) throw ApiException.badRequest("BAD_PERSON", "You cannot raise your own leaver request");
        Map<String, Object> p = profile(id);
        if (!Boolean.TRUE.equals(p.get("known"))) {
            throw ApiException.badRequest("BAD_PERSON", id + " is not an active employee");
        }
        if ("admin".equals(p.get("role"))) {
            throw ApiException.badRequest("BAD_PERSON", "Platform administrators are offboarded outside the portal");
        }
        repo.findAllByOrderBySeqDesc().stream()
                .filter(x -> "LEAVE".equals(x.personAction) && id.equals(x.personId) && OPEN.contains(x.status))
                .findFirst().ifPresent(x -> {
                    throw ApiException.conflict("ALREADY_LEAVING", id + " already has a leaver request: " + x.id());
                });
        Map<String, Object> person = map(map(opa.getData("people")).get(id));
        r.personId = id;
        r.personName = person.get("name") instanceof String s && !s.isBlank() ? s : id;
        r.personTitle = person.get("title") instanceof String s ? s : null;
        r.personTeam = String.join(",", strings(p.get("team_ids")));
        r.personManagers = String.join(",", strings(p.get("l1")));
    }

    private Map<String, Object> profile(String user) {
        return opa.query("portal/profile/profile", Map.of("user", user));
    }

    // ---- pure helpers (unit tested) -----------------------------------------------------

    /** The date may be today, yesterday (time zones) or up to a year ahead. */
    static void checkDate(LocalDate date, LocalDate today) {
        if (date == null) throw ApiException.badRequest("BAD_DATE", "Choose the date");
        if (date.isBefore(today.minusDays(1))) throw ApiException.badRequest("BAD_DATE", "The date cannot be in the past");
        if (date.isAfter(today.plusYears(1))) throw ApiException.badRequest("BAD_DATE", "The date must be within a year");
    }

    /** "Priya Nair" becomes priya_nair, or priya_nair_2 when that is taken. */
    static String idFor(String name, Collection<String> taken) {
        String base = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase().replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (base.isEmpty()) base = "joiner";
        if (base.length() > 40) base = base.substring(0, 40);
        String id = base;
        for (int n = 2; taken.contains(id); n++) id = base + "_" + n;
        return id;
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static List<String> strings(Object o) {
        return o instanceof Collection<?> c ? c.stream().map(String::valueOf).toList() : List.of();
    }
}
