/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 *******************************************************************************/
package org.apache.ofbiz.masterplanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.stream.Collectors;

import org.apache.ofbiz.masterplanner.MrpCapacityContext.TaskLoad;
import org.apache.ofbiz.masterplanner.MrpConstraint.WorkCenter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the constraint reasons a Constrained run records ({@link MrpConstraint}) and for the work-center
 * states they are read from ({@link MrpCapacityContext#workCentersBefore}, {@link MrpCapacityContext#worksBetween}):
 * every work center that held a level back is recorded, calendar and capacity apart.
 */
public final class MrpConstraintTests {

    private static final long EIGHT_HOURS = 8L * 60L * 60L * 1000L;
    private static final long SHIFT_OPENS = 8L * 60L * 60L * 1000L + 30L * 60L * 1000L;
    private static final int HORIZON = 7;
    private TimeZone originalZone;

    @BeforeEach
    public void setUp() {
        originalZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
    }

    @AfterEach
    public void tearDown() {
        TimeZone.setDefault(originalZone);
    }

    /** Monday 2026-11-02, midnight: the run starts here. */
    private static Timestamp monday() {
        Calendar cal = Calendar.getInstance();
        cal.clear();
        cal.set(2026, Calendar.NOVEMBER, 2, 0, 0, 0);
        return new Timestamp(cal.getTimeInMillis());
    }

    private static Timestamp daysAfter(Timestamp from, int days) {
        return new Timestamp(from.getTime() + days * 24L * 60L * 60L * 1000L);
    }

    /** A machine working 08:30-16:30 on every day of the horizon from {@code firstWorkingDay}, none before it. */
    private static void register(MrpCapacityLedger ledger, String asset, int firstWorkingDay) {
        long[] gross = new long[HORIZON];
        long[] shiftStarts = new long[HORIZON];
        for (int day = firstWorkingDay; day < HORIZON; day++) {
            gross[day] = EIGHT_HOURS;
            shiftStarts[day] = SHIFT_OPENS;
        }
        ledger.registerAsset(asset, gross, shiftStarts);
    }

    @Test
    public void everyWorkCenterThatHeldALevelBackIsRecorded() {
        List<WorkCenter> workCenters = List.of(new WorkCenter("DRILL", "DEFAULT", true, true, true),
                new WorkCenter("PAINT", "DEFAULT", true, false, false),
                new WorkCenter("PRESS", "DEFAULT", true, true, true));
        List<MrpConstraint> constraints = MrpConstraint.ofWorkCenters("SUB", workCenters);

        assertEquals(List.of(MrpConstraint.capacity("SUB", "DRILL", "DEFAULT"),
                        MrpConstraint.capacity("SUB", "PRESS", "DEFAULT")), constraints,
                "both full work centers are recorded, the one with room to spare is not");
    }

    @Test
    public void aWorkCenterWithNoWorkingTimeIsACalendarConstraintBesideAFullOne() {
        List<WorkCenter> workCenters = List.of(new WorkCenter("DRILL", "DEFAULT", true, true, true),
                new WorkCenter("OVEN", "SHUTDOWN", false, true, false));
        List<MrpConstraint> constraints = MrpConstraint.ofWorkCenters("SUB", workCenters);

        assertEquals(2, constraints.size());
        assertEquals(MrpConstraint.CAPACITY, constraints.get(0).reasonEnumId());
        assertEquals(MrpConstraint.CALENDAR, constraints.get(1).reasonEnumId());
        assertEquals("OVEN", constraints.get(1).fixedAssetId());
        assertEquals("SHUTDOWN", constraints.get(1).calendarId(), "the calendar with no working time is named");
    }

    @Test
    public void aCauseMetTwiceIsRecordedOnce() {
        List<MrpConstraint> constraints = new ArrayList<>();
        MrpConstraint.addOnce(constraints, MrpConstraint.material("RAW"));
        MrpConstraint.addOnce(constraints, MrpConstraint.material("RAW"));
        MrpConstraint.addOnce(constraints, null);
        assertEquals(List.of(MrpConstraint.material("RAW")), constraints);
    }

    @Test
    public void eachReasonNamesWhatItsMeaningSays() {
        MrpConstraint leadTime = MrpConstraint.leadTime("RAW", "SUPPLIER");
        assertEquals(MrpConstraint.LEAD_TIME, leadTime.reasonEnumId());
        assertEquals("SUPPLIER", leadTime.calendarId());
        assertEquals(null, leadTime.fixedAssetId());
        MrpConstraint shipping = MrpConstraint.shipping("FG", "SHIPPING");
        assertEquals(MrpConstraint.SHIPPING, shipping.reasonEnumId());
        assertEquals("SHIPPING", shipping.calendarId());
        MrpConstraint material = MrpConstraint.material("RAW");
        assertEquals("RAW", material.productId());
        assertEquals(null, material.calendarId());
        assertEquals(MrpConstraint.CALENDAR, MrpConstraint.workCenter("SUB", "OVEN", "SHUTDOWN", false).reasonEnumId());
        assertEquals(MrpConstraint.CAPACITY, MrpConstraint.workCenter("SUB", "OVEN", "DEFAULT", true).reasonEnumId());
        MrpConstraint productionLeadTime = MrpConstraint.productionLeadTime("SUB", "DEFAULT");
        assertEquals(MrpConstraint.PROD_LEAD_TIME, productionLeadTime.reasonEnumId());
        assertEquals("SUB", productionLeadTime.productId());
        assertEquals("DEFAULT", productionLeadTime.calendarId());
        assertEquals(null, productionLeadTime.fixedAssetId());
    }

    /**
     * Two work centers of one routing, each booked full by earlier work up to the need date: both are found full,
     * and both become capacity constraints of the level.
     */
    @Test
    public void twoFullWorkCentersOfOneRoutingAreBothFound() {
        Timestamp runStart = monday();
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), HORIZON);
        register(ledger, "DRILL", 0);
        register(ledger, "PRESS", 0);
        register(ledger, "PAINT", 0);
        for (int day = 0; day < 3; day++) {
            ledger.debit("DRILL", day, EIGHT_HOURS);
            ledger.debit("PRESS", day, EIGHT_HOURS);
        }
        MrpCapacityContext context = new MrpCapacityContext(ledger, null, runStart, HORIZON);
        List<TaskLoad> routing = List.of(new TaskLoad("T1", "DRILL", 2L * 60L * 60L * 1000L),
                new TaskLoad("T2", "PAINT", 2L * 60L * 60L * 1000L), new TaskLoad("T3", "PRESS", 60L * 60L * 1000L));
        List<WorkCenter> workCenters = context.workCentersBefore(routing, daysAfter(runStart, 3));

        assertEquals(3, workCenters.size());
        assertTrue(workCenters.get(0).full());
        assertFalse(workCenters.get(1).full(), "the paint shop had the time");
        assertTrue(workCenters.get(2).full());
        assertEquals(List.of("DRILL", "PRESS"), MrpConstraint.ofWorkCenters("SUB", workCenters).stream()
                .map(MrpConstraint::fixedAssetId).collect(Collectors.toList()));
    }

    /**
     * One work center booked full and one that does not work at all before the need: the level records capacity
     * and calendar together.
     */
    @Test
    public void capacityAndCalendarAreRecordedTogetherOnOneLevel() {
        Timestamp runStart = monday();
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), HORIZON);
        register(ledger, "DRILL", 0);
        register(ledger, "OVEN", 4);
        for (int day = 0; day < 3; day++) {
            ledger.debit("DRILL", day, EIGHT_HOURS);
        }
        MrpCapacityContext context = new MrpCapacityContext(ledger, null, runStart, HORIZON);
        Timestamp need = daysAfter(runStart, 3);
        assertFalse(context.worksBetween("OVEN", runStart, need), "the oven opens only after the need");
        assertTrue(context.worksBetween("DRILL", runStart, need));

        List<MrpConstraint> constraints = MrpConstraint.ofWorkCenters("SUB", context.workCentersBefore(
                List.of(new TaskLoad("T1", "DRILL", 60L * 60L * 1000L), new TaskLoad("T2", "OVEN", 60L * 60L * 1000L)),
                need));
        assertEquals(List.of(MrpConstraint.CAPACITY, MrpConstraint.CALENDAR), constraints.stream()
                .map(MrpConstraint::reasonEnumId).collect(Collectors.toList()));
    }

    @Test
    public void aSpanThatHasEndedHasNoWorkingTime() {
        Timestamp runStart = monday();
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), HORIZON);
        register(ledger, "DRILL", 0);
        MrpCapacityContext context = new MrpCapacityContext(ledger, null, runStart, HORIZON);
        assertFalse(context.worksBetween("DRILL", runStart, daysAfter(runStart, -1)),
                "an overdue need leaves no working time before it");
        assertFalse(context.worksBetween(null, runStart, daysAfter(runStart, 2)));
    }

    private static final long TWO_HOURS = 2L * 60L * 60L * 1000L;

    /**
     * Minimum Stock is due at the run's start, so its need leaves no time at all. On a work center nothing is booked
     * on, no closed day and no load held the level back: it is late for want of time to make it, a production lead
     * time constraint, never a calendar one.
     */
    @Test
    public void aLevelDueAtTheRunsStartOnAFreeWorkCenterIsLateForWantOfTime() {
        Timestamp runStart = monday();
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), HORIZON);
        register(ledger, "DRILL", 0);
        MrpCapacityContext context = new MrpCapacityContext(ledger, null, runStart, HORIZON);
        List<WorkCenter> workCenters = context.workCentersBefore(List.of(new TaskLoad("T1", "DRILL", TWO_HOURS)),
                runStart);

        assertTrue(workCenters.get(0).works(), "a need with no time before it is no closed day");
        assertTrue(workCenters.get(0).full());
        assertFalse(workCenters.get(0).booked(), "nothing is booked on the drill");
        assertEquals(List.of(MrpConstraint.productionLeadTime("SUB", null)),
                MrpConstraint.ofWorkCenters("SUB", workCenters));
    }

    /**
     * The same need on a work center booked for its first two days: the level would have been late anyway, but other
     * work made it later still, so the work center's load is what held it back.
     */
    @Test
    public void aLevelDueAtTheRunsStartBehindBookedWorkIsHeldByCapacity() {
        Timestamp runStart = monday();
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), HORIZON);
        register(ledger, "DRILL", 0);
        ledger.debit("DRILL", 0, EIGHT_HOURS);
        ledger.debit("DRILL", 1, EIGHT_HOURS);
        MrpCapacityContext context = new MrpCapacityContext(ledger, null, runStart, HORIZON);

        assertEquals(List.of(MrpConstraint.capacity("SUB", "DRILL", null)), MrpConstraint.ofWorkCenters("SUB",
                context.workCentersBefore(List.of(new TaskLoad("T1", "DRILL", TWO_HOURS)), runStart)));
    }

    /**
     * A need four working hours away, for eight hours of work on a free work center: the time free before the need
     * is too little, but nothing took it. Production lead time, not capacity.
     */
    @Test
    public void aNeedTooCloseForTheWorkOnAFreeWorkCenterIsProductionLeadTime() {
        Timestamp runStart = monday();
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), HORIZON);
        register(ledger, "DRILL", 0);
        MrpCapacityContext context = new MrpCapacityContext(ledger, null, runStart, HORIZON);
        Timestamp need = new Timestamp(runStart.getTime() + SHIFT_OPENS + 4L * 60L * 60L * 1000L);

        assertEquals(List.of(MrpConstraint.productionLeadTime("SUB", null)), MrpConstraint.ofWorkCenters("SUB",
                context.workCentersBefore(List.of(new TaskLoad("T1", "DRILL", EIGHT_HOURS)), need)));
    }

    /** Production lead time is recorded only where no work center was booked or closed, and once per level. */
    @Test
    public void productionLeadTimeIsRecordedOnlyWhereNothingElseHeldTheLevelBack() {
        WorkCenter shortOfTime = new WorkCenter("DRILL", "DEFAULT", true, true, false);
        assertEquals(List.of(MrpConstraint.calendar("SUB", "OVEN", "SHUTDOWN")), MrpConstraint.ofWorkCenters("SUB",
                List.of(shortOfTime, new WorkCenter("OVEN", "SHUTDOWN", false, true, false))));
        assertEquals(List.of(MrpConstraint.productionLeadTime("SUB", "DEFAULT")), MrpConstraint.ofWorkCenters("SUB",
                List.of(shortOfTime, new WorkCenter("PAINT", "PAINTSHOP", true, true, false))));
    }

    /**
     * A short level's work centers to the horizon's end: one that other work took units from is held by capacity; one
     * that, free, still could not make the need in what is left of the horizon, or that can start only after it, is
     * short for want of time.
     */
    @Test
    public void aShortLevelIsHeldByCapacityOnlyWhereOtherWorkTookUnitsItNeeded() {
        Timestamp runStart = monday();
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), HORIZON);
        register(ledger, "DRILL", 0);
        MrpCapacityContext context = new MrpCapacityContext(ledger, null, runStart, HORIZON);
        BigDecimal need = BigDecimal.TEN;

        assertEquals(List.of(MrpConstraint.capacity("SUB", "DRILL", null)), MrpConstraint.ofWorkCenters("SUB",
                context.workCentersToHorizon(Map.of("DRILL", 5L), Map.of("DRILL", 20L), need, runStart)));
        assertEquals(List.of(MrpConstraint.productionLeadTime("SUB", null)), MrpConstraint.ofWorkCenters("SUB",
                        context.workCentersToHorizon(Map.of("DRILL", 5L), Map.of("DRILL", 5L), need, runStart)),
                "too slow for the horizon, but nothing booked");
        assertEquals(List.of(MrpConstraint.productionLeadTime("SUB", null)), MrpConstraint.ofWorkCenters("SUB",
                        context.workCentersToHorizon(Map.of("DRILL", 0L), Map.of("DRILL", 0L), need,
                                daysAfter(runStart, HORIZON + 1))),
                "its parts ready only after the horizon, so no time at all, and no closed day");
    }

    private static MrpConstraint.Candidate candidate(String asset, int depth, int position, boolean cut, String amount) {
        return new MrpConstraint.Candidate(MrpConstraint.capacity("P" + depth, asset, "DEFAULT"), "P" + depth, depth,
                position, cut, new BigDecimal(amount));
    }

    @Test
    public void aConstraintThatCutTheQuantityBeatsOneThatOnlyDelayed() {
        MrpConstraint.Candidate cut = candidate("CUT", 2, 0, true, "1");
        MrpConstraint.Candidate late = candidate("LATE", 0, 0, false, "864000000");
        assertSame(cut, MrpConstraint.mainOf(List.of(late, cut)));
    }

    @Test
    public void betweenTwoCutsTheOneThatCutMoreUnitsWins() {
        MrpConstraint.Candidate small = candidate("SMALL", 0, 0, true, "2");
        MrpConstraint.Candidate large = candidate("LARGE", 1, 1, true, "5");
        assertSame(large, MrpConstraint.mainOf(List.of(small, large)));
    }

    @Test
    public void betweenTwoDelaysTheLongerWins() {
        MrpConstraint.Candidate day = candidate("DAY", 0, 0, false, "86400000");
        MrpConstraint.Candidate week = candidate("WEEK", 2, 3, false, "604800000");
        assertSame(week, MrpConstraint.mainOf(List.of(day, week)));
    }

    @Test
    public void aTieGoesToTheLevelNearerTheDemandThenToTheOneFoundFirst() {
        MrpConstraint.Candidate deep = candidate("DEEP", 2, 0, true, "3");
        MrpConstraint.Candidate secondAtTop = candidate("SECOND", 0, 1, true, "3");
        MrpConstraint.Candidate firstAtTop = candidate("FIRST", 0, 0, true, "3");
        assertSame(firstAtTop, MrpConstraint.mainOf(List.of(deep, secondAtTop, firstAtTop)));
        assertSame(secondAtTop, MrpConstraint.mainOf(List.of(deep, secondAtTop)));
        assertNull(MrpConstraint.mainOf(List.of()));
    }

    @Test
    public void aLateDemandsOwnPegNamesTheMainCauseMetAtAComponent() {
        MrpConstraint material = MrpConstraint.material("DRSASOCWC2");
        List<MrpConstraint> own = new ArrayList<>();
        MrpConstraint.addMainCause(own, material, true, null);
        assertEquals(List.of(material), own);
    }

    @Test
    public void aShortDemandsOwnPegNamesTheMainCauseMetAtAComponent() {
        MrpConstraint material = MrpConstraint.material("DRSASOCWC2");
        List<MrpConstraint> own = new ArrayList<>(List.of(MrpConstraint.shipping("FG", "SHIPPING")));
        MrpConstraint.addMainCause(own, material, false, new BigDecimal("100"));
        assertEquals(List.of(MrpConstraint.shipping("FG", "SHIPPING"), material), own);
    }

    @Test
    public void aDemandsOwnPegOnTimeAndWholeNamesNoCause() {
        List<MrpConstraint> own = new ArrayList<>();
        MrpConstraint.addMainCause(own, MrpConstraint.material("DRSASOCWC2"), false, BigDecimal.ZERO);
        MrpConstraint.addMainCause(own, MrpConstraint.material("DRSASOCWC2"), false, null);
        assertTrue(own.isEmpty());
    }

    @Test
    public void aMainCauseAlreadyOnTheDemandsOwnPegIsNotRecordedTwice() {
        MrpConstraint lam = MrpConstraint.capacity("FG", "LAM", "DEFAULT");
        List<MrpConstraint> own = new ArrayList<>(List.of(lam));
        MrpConstraint.addMainCause(own, lam, true, BigDecimal.ONE);
        MrpConstraint.addMainCause(own, null, true, BigDecimal.ONE);
        assertEquals(List.of(lam), own);
    }
}
