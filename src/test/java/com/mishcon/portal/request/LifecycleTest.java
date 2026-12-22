package com.mishcon.portal.request;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.mishcon.portal.common.ApiException;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LifecycleTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 14);

    @Test
    void capabilitiesMapToActions() {
        assertEquals("JOIN", Lifecycle.actionFor("Onboard a joiner"));
        assertEquals("LEAVE", Lifecycle.actionFor("Offboard a leaver"));
        assertNull(Lifecycle.actionFor("AD group membership"));
    }

    @Test
    void idsAreSlugsAndUnique() {
        assertEquals("priya_nair", Lifecycle.idFor("Priya Nair", Set.of()));
        assertEquals("priya_nair_2", Lifecycle.idFor("  Priya  Nair ", Set.of("priya_nair")));
        assertEquals("priya_nair_3", Lifecycle.idFor("Priya Nair", List.of("priya_nair", "priya_nair_2")));
        assertEquals("zoe_o_brien", Lifecycle.idFor("Zoë O'Brien", Set.of()));
        assertEquals("joiner", Lifecycle.idFor("!!!", Set.of()));
    }

    @Test
    void datesFromYesterdayToAYearAhead() {
        assertDoesNotThrow(() -> Lifecycle.checkDate(TODAY, TODAY));
        assertDoesNotThrow(() -> Lifecycle.checkDate(TODAY.minusDays(1), TODAY));
        assertDoesNotThrow(() -> Lifecycle.checkDate(TODAY.plusYears(1), TODAY));
        assertThrows(ApiException.class, () -> Lifecycle.checkDate(TODAY.minusDays(2), TODAY));
        assertThrows(ApiException.class, () -> Lifecycle.checkDate(TODAY.plusYears(1).plusDays(1), TODAY));
        assertThrows(ApiException.class, () -> Lifecycle.checkDate(null, TODAY));
    }

    @Test
    void describeShowsThePersonAndDate() {
        AccessRequest r = new AccessRequest("c", Lifecycle.LEAVER, "Offboard an employee", "u", "b", "j", true, 0, 0,
                null, null, null, null);
        assertEquals("Offboard an employee", RequestService.describe(r));
        r.personAction = "LEAVE";
        r.personName = "Aman";
        r.effectiveDate = TODAY;
        assertEquals("Aman, last day 2026-12-14", RequestService.describe(r));
    }
}
