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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.ofbiz.masterplanner.MrpCapacityScheduler.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpCapacityScheduler}. Pure JUnit — hand-built ledger, no container.
 * Covers backward/forward placement, spill across days, weekend skipping, the termination guards,
 * and the all-or-nothing guarantee that an infeasible attempt leaves the ledger untouched.
 */
public final class MrpCapacitySchedulerTests {

    private static final long EIGHT_H = MrpCapacityLedger.MILLIS_PER_WORK_DAY;
    private static final long RUN_START = 1767225600000L; // 2026-01-01T00:00:00Z, day-floored
    private static final int HORIZON = 10;

    private MrpCapacityLedger ledger;
    private MrpCapacityScheduler scheduler;

    @BeforeEach
    public void setUp() {
        ledger = new MrpCapacityLedger(RUN_START, HORIZON);
        // CNC-01: 8h/day open on 0..4 and 7..9; closed (0h) on 5,6 (weekend).
        long[] gross = new long[HORIZON];
        for (int d = 0; d < HORIZON; d++) {
            gross[d] = (d == 5 || d == 6) ? 0L : EIGHT_H;
        }
        ledger.registerAsset("CNC-01", gross, null);
        scheduler = new MrpCapacityScheduler(ledger);
    }

    private long totalConsumed() {
        long t = 0;
        for (int d = 0; d < HORIZON; d++) {
            t += ledger.consumed("CNC-01", d);
        }
        return t;
    }

    // ---- backward, finishing at a due moment inside the day ----

    private static final long MIN = 60L * 1000L;

    /** The allocation this order booked on one day, or null if it booked nothing there. */
    private static long[] bookedOn(Result r, int day) {
        for (MrpCapacityLedger.Allocation a : r.getAllocations()) {
            if (a.getDayOffset() == day) {
                return new long[] {a.getStartOffsetMillis(), a.getEndOffsetMillis()};
            }
        }
        return null;
    }

    /**
     * An order due partway through a day finishes THERE, not at the shift opening.
     *
     * <p>Packing forward from the opening finishes early, which builds stock before the demand needs it and
     * leaves the hours right before the promise standing idle.</p>
     */
    @Test
    public void backwardFinishesAtTheDueMomentInsideTheDay() {
        Result r = scheduler.scheduleBackward("CNC-01", 4, 450 * MIN, 315 * MIN);
        assertTrue(r.isScheduled());
        assertEquals(4, r.getStartDayOffset());
        assertEquals(4, r.getEndDayOffset());
        assertArrayEquals(new long[] {135 * MIN, 450 * MIN}, bookedOn(r, 4),
                "315 min ending at the 450-min mark must occupy 135..450");
    }

    /**
     * Two orders due the same day, the second reaching back into the day before — the case QA raised.
     *
     * <p>60 units (315 min) due at 16:00 take 10:45-16:00. 50 units (265 min) due at 16:30 cannot use the
     * 30-minute scrap left after them, because an order is never split, so it finishes where the first one
     * starts and reaches back into the previous day for the balance. Crucially it takes the END of that day,
     * not its opening: the work is one unbroken block across the overnight break.</p>
     */
    @Test
    public void secondOrderDueSameDayReachesBackToTheEndOfThePreviousDay() {
        Result first = scheduler.scheduleBackward("CNC-01", 4, 450 * MIN, 315 * MIN);
        assertTrue(first.isScheduled());

        Result second = scheduler.scheduleBackward("CNC-01", 4, 480 * MIN, 265 * MIN);
        assertTrue(second.isScheduled());
        assertEquals(3, second.getStartDayOffset(), "it must reach back one day for the balance");
        assertEquals(4, second.getEndDayOffset());
        assertArrayEquals(new long[] {0L, 135 * MIN}, bookedOn(second, 4),
                "on the due day it fills the gap ahead of the first order: 0..135");
        assertArrayEquals(new long[] {350 * MIN, 480 * MIN}, bookedOn(second, 3),
                "on the previous day it takes the LAST 130 min, not the first");
        // 315 + 135 = 450 of the day's 480. The 30 minutes after the first order stay idle: no whole order
        // fits there, and the plan accepts idle time rather than breaking one to use it up.
        assertEquals(450 * MIN, ledger.consumed("CNC-01", 4),
                "the due day carries both orders' work and keeps the unusable 30-minute scrap free");
    }

    /**
     * An order that cannot finish as late as it would like is not broken in two to make it fit: the free time
     * at the top of the day is too short, and the booking below it cannot be stepped over, so the whole order
     * moves to where an unbroken run exists. R11.
     */
    @Test
    public void anOrderIsNotSplitAroundWorkAlreadyBooked() {
        ledger.debitRange("CNC-01", 4, 0L, 6L * 60 * MIN); // first 6h of day 4 taken
        Result r = scheduler.scheduleBackward("CNC-01", 4, Long.MAX_VALUE, 4L * 60 * MIN);
        assertTrue(r.isScheduled());
        assertEquals(3, r.getStartDayOffset(),
                "2h free at the top of day 4 cannot take a 4h order, so all of it moves to day 3");
        assertEquals(3, r.getEndDayOffset());
        assertArrayEquals(new long[] {4L * 60 * MIN, EIGHT_H},
                bookedOn(r, 3),
                "and it finishes at that day's close");
        assertEquals(6L * 60 * MIN, ledger.consumed("CNC-01", 4), "nothing extra may be booked on day 4");
    }

    // ---- backward ----

    @Test
    public void backwardFitsWithinOneDay() {
        Result r = scheduler.scheduleBackward("CNC-01", 4, Long.MAX_VALUE, 6L * 60 * 60 * 1000); // 6h ending day 4
        assertTrue(r.isScheduled());
        assertEquals(4, r.getStartDayOffset());
        assertEquals(4, r.getEndDayOffset());
        assertEquals(6L * 60 * 60 * 1000, ledger.consumed("CNC-01", 4));
    }

    @Test
    public void backwardSpillsToEarlierDay() {
        // 12h ending day 4 -> 8h on day 4 + 4h on day 3.
        Result r = scheduler.scheduleBackward("CNC-01", 4, Long.MAX_VALUE, 12L * 60 * 60 * 1000);
        assertTrue(r.isScheduled());
        assertEquals(3, r.getStartDayOffset());
        assertEquals(4, r.getEndDayOffset());
        assertEquals(EIGHT_H, ledger.consumed("CNC-01", 4));
        assertEquals(4L * 60 * 60 * 1000, ledger.consumed("CNC-01", 3));
    }

    @Test
    public void backwardSkipsWeekendDays() {
        // 12h ending day 7 (Mon of week 2). Day 7 = 8h, then 6,5 are weekend (0h), day 4 gets the last 4h.
        Result r = scheduler.scheduleBackward("CNC-01", 7, Long.MAX_VALUE, 12L * 60 * 60 * 1000);
        assertTrue(r.isScheduled());
        assertEquals(4, r.getStartDayOffset());
        assertEquals(7, r.getEndDayOffset());
        assertEquals(EIGHT_H, ledger.consumed("CNC-01", 7));
        assertEquals(0L, ledger.consumed("CNC-01", 6));
        assertEquals(0L, ledger.consumed("CNC-01", 5));
        assertEquals(4L * 60 * 60 * 1000, ledger.consumed("CNC-01", 4));
    }

    /**
     * A partly-booked day gives up only what is left of it, and the order takes exactly that — no overbooking.
     *
     * <p>This test previously expected a 4h order to take 2h on day 4 and 2h on day 3. That was wrong, and it
     * was the same defect QA later reported from the other end: those two pieces are not adjacent — day 3's
     * hours 2..8 sit between them — so the "order" had a six-hour hole in the middle of it on one machine,
     * which R11 forbids. An order too big for the free run now moves whole, which
     * {@link #anOrderIsNotSplitAroundWorkAlreadyBooked} covers. What remains worth asserting here is the
     * no-overbooking guarantee, so the order used is one that genuinely fits.</p>
     */
    @Test
    public void backwardConsumesOnlyRemainingCapacity() {
        ledger.debit("CNC-01", 4, 6L * 60 * 60 * 1000);
        Result r = scheduler.scheduleBackward("CNC-01", 4, Long.MAX_VALUE, 2L * 60 * 60 * 1000);
        assertTrue(r.isScheduled());
        assertEquals(EIGHT_H,
                ledger.consumed("CNC-01", 4),
                "the 2h order fits the 2h that were left, filling the day");
        assertEquals(0L, ledger.consumed("CNC-01", 3), "and nothing spills onto the day before");
    }

    @Test
    public void backwardInfeasiblePastLeavesLedgerUntouched() {
        // Only days 0..4 available before day 4 (5*8h = 40h); ask for 50h ending day 4 -> impossible.
        long before = totalConsumed();
        Result r = scheduler.scheduleBackward("CNC-01", 4, Long.MAX_VALUE, 50L * 60 * 60 * 1000);
        assertFalse(r.isScheduled());
        assertEquals(before, totalConsumed(), "ledger must be fully restored on infeasible");
        assertEquals(EIGHT_H, ledger.usable("CNC-01", 4)); // day 4 restored to full
    }

    @Test
    public void backwardZeroAmountIsInstantSuccess() {
        Result r = scheduler.scheduleBackward("CNC-01", 3, Long.MAX_VALUE, 0L);
        assertTrue(r.isScheduled());
        assertEquals(3, r.getStartDayOffset());
        assertEquals(3, r.getEndDayOffset());
        assertEquals(0L, totalConsumed());
    }

    // ---- forward ----

    @Test
    public void forwardFitsAndSpills() {
        // 12h from day 0 -> 8h day 0 + 4h day 1.
        Result r = scheduler.scheduleForward("CNC-01", 0, 12L * 60 * 60 * 1000);
        assertTrue(r.isScheduled());
        assertEquals(0, r.getStartDayOffset());
        assertEquals(1, r.getEndDayOffset());
        assertEquals(EIGHT_H, ledger.consumed("CNC-01", 0));
        assertEquals(4L * 60 * 60 * 1000, ledger.consumed("CNC-01", 1));
    }

    @Test
    public void forwardSkipsWeekendWhenSpilling() {
        // 12h from day 4 -> 8h day 4, days 5,6 closed, 4h day 7.
        Result r = scheduler.scheduleForward("CNC-01", 4, 12L * 60 * 60 * 1000);
        assertTrue(r.isScheduled());
        assertEquals(4, r.getStartDayOffset());
        assertEquals(7, r.getEndDayOffset());
        assertEquals(0L, ledger.consumed("CNC-01", 5));
        assertEquals(4L * 60 * 60 * 1000, ledger.consumed("CNC-01", 7));
    }

    @Test
    public void forwardNegativeStartClampsToRunStart() {
        Result r = scheduler.scheduleForward("CNC-01", -3, 4L * 60 * 60 * 1000);
        assertTrue(r.isScheduled());
        assertEquals(0, r.getStartDayOffset());
    }

    @Test
    public void forwardInfeasibleHorizonLeavesLedgerUntouched() {
        // Total open capacity across horizon = 8 working days * 8h = 64h; ask for 100h -> impossible.
        long before = totalConsumed();
        Result r = scheduler.scheduleForward("CNC-01", 0, 100L * 60 * 60 * 1000);
        assertFalse(r.isScheduled());
        assertEquals(before, totalConsumed(), "ledger must be fully restored on infeasible");
    }

    // ---- maxUnitsSchedulable (order-based sizing) ----

    @Test
    public void maxUnitsFromCapacity() {
        long setup = 900000L;        // 15 min
        long perUnit = 300000L;      // 5 min/unit
        // One 8h day = 28,800,000 ms -> (28,800,000 - 900,000)/300,000 = 93 units.
        assertEquals(93L, MrpCapacityScheduler.maxUnitsSchedulable(EIGHT_H, setup, perUnit));
    }

    @Test
    public void maxUnitsZeroWhenSetupDoesNotFit() {
        assertEquals(0L, MrpCapacityScheduler.maxUnitsSchedulable(500000L, 900000L, 300000L));
    }

    @Test
    public void maxUnitsUnboundedWhenNoPerUnitTime() {
        // Setup fits, no per-unit run time -> quantity not limited by this task's time.
        assertEquals(Long.MAX_VALUE, MrpCapacityScheduler.maxUnitsSchedulable(EIGHT_H, 900000L, 0L));
    }

    // ---- untracked asset ----

    @Test
    public void untrackedAssetBackwardIsInfeasible() {
        Result r = scheduler.scheduleBackward("NO-SUCH", 4, Long.MAX_VALUE, EIGHT_H);
        assertFalse(r.isScheduled());
    }

    // ---- a machine group: one order per machine, orders side by side ----

    /** An 8h/day machine, closed at the weekend (days 5 and 6). */
    private long[] eightHourWeek() {
        long[] g = new long[HORIZON];
        for (int d = 0; d < HORIZON; d++) {
            g[d] = (d == 5 || d == 6) ? 0L : EIGHT_H;
        }
        return g;
    }

    /** Register a two-machine group on {@code led}: P1 and P2, pool POOL holding their summed hours. */
    private void registerGroup(MrpCapacityLedger led, String... membersInRegistrationOrder) {
        long[] member = eightHourWeek();
        long[] pool = eightHourWeek();
        for (int d = 0; d < HORIZON; d++) {
            pool[d] = member[d] * 2L;
        }
        led.registerAsset("P1", member.clone(), null);
        led.registerAsset("P2", member.clone(), null);
        led.registerAsset("POOL", pool, null);
        led.setParallelism("POOL", 2);
        led.aliasAsset("P1", "POOL");
        led.aliasAsset("P2", "POOL");
        led.registerMembers("POOL", java.util.Arrays.asList(membersInRegistrationOrder));
    }

    /** The range this order booked on a day, whichever machine it landed on. */
    private static long[] bookedRange(Result r, int day) {
        for (MrpCapacityLedger.Allocation a : r.getAllocations()) {
            if (a.getDayOffset() == day) {
                return new long[] {a.getStartOffsetMillis(), a.getEndOffsetMillis()};
            }
        }
        return null;
    }

    /**
     * Two orders on a two-machine group must NOT queue: there is a whole machine free for the second.
     *
     * <p>The case this change exists for. Before per-member timelines the second order was pushed behind the
     * first even though a machine stood idle, because both were charged into one shared bucket.</p>
     */
    @Test
    public void twoOrdersOnAGroupRunOnDifferentMembers() {
        registerGroup(ledger, "P1", "P2");
        java.util.List<String> members = ledger.membersOf("POOL");

        Result a = scheduler.scheduleBackwardOn(members, 4, EIGHT_H, EIGHT_H);
        Result b = scheduler.scheduleBackwardOn(members, 4, EIGHT_H, EIGHT_H);

        assertTrue(a.isScheduled());
        assertTrue(b.isScheduled(), "the second order must fit too - a whole machine is free");
        assertFalse(machineOf(a).equals(machineOf(b)),
                "the two orders must be on DIFFERENT machines");
        // Both occupy the same hours of the same day: that is the parallelism this buys.
        assertArrayEquals(new long[] {0L, EIGHT_H}, bookedRange(a, 4));
        assertArrayEquals(new long[] {0L, EIGHT_H}, bookedRange(b, 4));
    }

    /** A later order goes to whichever machine has more room left, not merely the first that fits. */
    @Test
    public void selectionPrefersTheEmptierMachine() {
        registerGroup(ledger, "P1", "P2");
        java.util.List<String> members = ledger.membersOf("POOL");

        scheduler.scheduleBackwardOn(members, 4, EIGHT_H, 300 * MIN); // empty group: tie, so lowest id
        Result second = scheduler.scheduleBackwardOn(members, 4, EIGHT_H, 60 * MIN);

        assertEquals("P2", machineOf(second),
                "P1 now holds 300 min, so the second order belongs on P2");
    }

    /** The same inputs must choose the same machine, however the members were registered. */
    @Test
    public void selectionIsDeterministic() {
        for (int attempt = 0; attempt < 2; attempt++) {
            MrpCapacityLedger led = new MrpCapacityLedger(RUN_START, HORIZON);
            // Registered out of order deliberately: the tiebreak must not depend on insertion order.
            registerGroup(led, "P2", "P1");
            MrpCapacityScheduler sch = new MrpCapacityScheduler(led);

            Result r = sch.scheduleBackwardOn(led.membersOf("POOL"), 4, EIGHT_H, 300 * MIN);
            assertEquals("P1", machineOf(r),
                    "an empty group must always pick the lowest id");
        }
    }

    /** A routing naming one machine is unaffected by what the group's other machines hold. */
    @Test
    public void aNamedMachineIgnoresLoadOnItsSiblings() {
        registerGroup(ledger, "P1", "P2");

        scheduler.scheduleBackwardOn(ledger.membersOf("POOL"), 4, EIGHT_H, EIGHT_H); // fills P1
        Result named = scheduler.scheduleBackwardOn(ledger.membersOf("P2"), 4, EIGHT_H, EIGHT_H);

        assertTrue(named.isScheduled(), "P2 is its own machine and is empty");
        assertEquals("P2", machineOf(named));
    }

    // ---- a day window: only part of each day may be used ----

    private static final long HOUR = 60L * MIN;

    /** A window with the same opening and close, as work offsets, on every day. */
    private static MrpCapacityScheduler.DayWindow window(long opens, long closes) {
        return new MrpCapacityScheduler.DayWindow() {
            @Override
            public long opens(int dayOffset) {
                return opens;
            }

            @Override
            public long closes(int dayOffset) {
                return closes;
            }
        };
    }

    /** A machine working ten hours every day, from the shift opening. */
    private MrpCapacityScheduler tenHourMachine() {
        long[] gross = new long[HORIZON];
        java.util.Arrays.fill(gross, 10L * HOUR);
        ledger.registerAsset("M10", gross, null);
        return new MrpCapacityScheduler(ledger);
    }

    /** A window closing two hours before the machine does: backward work finishes by the window's close. */
    @Test
    public void backwardWorkFinishesInsideTheWindow() {
        Result r = tenHourMachine().scheduleBackward("M10", 2, Long.MAX_VALUE, 10L * HOUR, window(0L, 8L * HOUR));
        assertTrue(r.isScheduled());
        assertArrayEquals(new long[] {0L, 8L * HOUR}, bookedOn(r, 2));
        assertArrayEquals(new long[] {6L * HOUR, 8L * HOUR}, bookedOn(r, 1));
    }

    /** A window opening late: backward work does not reach below the window's opening, and spills to the day before. */
    @Test
    public void backwardWorkStaysAboveTheWindowsOpening() {
        Result r = tenHourMachine().scheduleBackward("M10", 2, Long.MAX_VALUE, 8L * HOUR,
                window(2L * HOUR, 8L * HOUR));
        assertTrue(r.isScheduled());
        assertArrayEquals(new long[] {2L * HOUR, 8L * HOUR}, bookedOn(r, 2));
        assertArrayEquals(new long[] {6L * HOUR, 8L * HOUR}, bookedOn(r, 1));
    }

    /** Forward work never runs past the window's close, and carries on the next day. */
    @Test
    public void forwardWorkStaysInsideTheWindow() {
        Result r = tenHourMachine().scheduleForward("M10", 0, 10L * HOUR, window(0L, 8L * HOUR));
        assertTrue(r.isScheduled());
        assertArrayEquals(new long[] {0L, 8L * HOUR}, bookedOn(r, 0));
        assertArrayEquals(new long[] {0L, 2L * HOUR}, bookedOn(r, 1));
        assertEquals(1, r.getEndDayOffset());
    }

    /** A window opening late: forward work starts at the window's opening, not at the shift's. */
    @Test
    public void forwardWorkStartsAtTheWindowsOpening() {
        Result r = tenHourMachine().scheduleForward("M10", 0, HOUR, window(2L * HOUR, 8L * HOUR));
        assertArrayEquals(new long[] {2L * HOUR, 3L * HOUR}, bookedOn(r, 0));
    }

    /** An empty window is a closed day, for both directions. */
    @Test
    public void anEmptyWindowIsAClosedDay() {
        MrpCapacityScheduler s = tenHourMachine();
        MrpCapacityScheduler.DayWindow closedOnDayOne = new MrpCapacityScheduler.DayWindow() {
            @Override
            public long opens(int dayOffset) {
                return dayOffset == 1 ? 5L * HOUR : 0L;
            }

            @Override
            public long closes(int dayOffset) {
                return dayOffset == 1 ? 5L * HOUR : 8L * HOUR;
            }
        };
        Result forward = s.scheduleForward("M10", 1, HOUR, closedOnDayOne);
        assertEquals(2, forward.getStartDayOffset());
        ledger.releaseAll(forward.getAllocations());
        Result backward = s.scheduleBackward("M10", 2, Long.MAX_VALUE, 10L * HOUR, closedOnDayOne);
        assertArrayEquals(new long[] {0L, 8L * HOUR}, bookedOn(backward, 2));
        assertEquals(null, bookedOn(backward, 1));
        assertArrayEquals(new long[] {6L * HOUR, 8L * HOUR}, bookedOn(backward, 0));
    }

    /** The whole day as the window places exactly as without one. */
    @Test
    public void theWholeDayWindowChangesNothing() {
        MrpCapacityScheduler s = tenHourMachine();
        Result without = s.scheduleBackward("M10", 3, 7L * HOUR, 12L * HOUR);
        long[] day3 = bookedOn(without, 3);
        long[] day2 = bookedOn(without, 2);
        ledger.releaseAll(without.getAllocations());
        Result with = s.scheduleBackward("M10", 3, 7L * HOUR, 12L * HOUR, MrpCapacityScheduler.DayWindow.WHOLE_DAY);
        assertArrayEquals(day3, bookedOn(with, 3));
        assertArrayEquals(day2, bookedOn(with, 2));
    }

    /** Which machine a placement landed on: the key its allocations carry. */
    private static String machineOf(Result r) {
        return r.getAllocations().isEmpty() ? null : r.getAllocations().get(0).getAssetKey();
    }

    /**
     * Work placed forward books the machine's free hours, not the hours an order placed to finish at its due moment
     * already holds later in the day.
     */
    @Test
    public void forwardBooksTheHoursAJustInTimeOrderLeavesFree() {
        long hour = 60L * MIN;
        Result dueAtTheClose = scheduler.scheduleBackward("CNC-01", 0, EIGHT_H, 2L * hour);
        Result first = scheduler.scheduleForward("CNC-01", 0, 3L * hour);
        Result second = scheduler.scheduleForward("CNC-01", 0, 3L * hour);

        assertArrayEquals(new long[] {6L * hour, EIGHT_H}, bookedOn(dueAtTheClose, 0));
        assertArrayEquals(new long[] {0L, 3L * hour}, bookedOn(first, 0));
        assertArrayEquals(new long[] {3L * hour, 6L * hour}, bookedOn(second, 0),
                "the second late order takes the hours before the on-time one, not the hours it holds");
        assertEquals(EIGHT_H, ledger.consumed("CNC-01", 0));
    }

    /**
     * Work placed forward is never split around work already booked: a free stretch too short for it is left, and it
     * runs unbroken from after that work, on across the night into the next working day.
     */
    @Test
    public void forwardIsNeverSplitAroundWorkAlreadyBooked() {
        long hour = 60L * MIN;
        ledger.debitRange("CNC-01", 0, 3L * hour, 5L * hour);
        Result late = scheduler.scheduleForward("CNC-01", 0, 4L * hour);

        assertTrue(late.isScheduled());
        assertArrayEquals(new long[] {5L * hour, EIGHT_H}, bookedOn(late, 0),
                "the three free hours before the booked work are too short, so it starts after it");
        assertArrayEquals(new long[] {0L, hour}, bookedOn(late, 1), "and carries on at the next day's opening");
        assertEquals(2, late.getAllocations().size());
    }

    /** A machine of a group books its own day, whatever its group's other machines have booked. */
    @Test
    public void aMachineOfAGroupBooksItsOwnHours() {
        long[] memberDay = new long[HORIZON];
        long[] groupDay = new long[HORIZON];
        java.util.Arrays.fill(memberDay, EIGHT_H);
        java.util.Arrays.fill(groupDay, 2L * EIGHT_H);
        ledger.registerAsset("LATHES", groupDay, null);
        ledger.registerAsset("LATHE_A", memberDay, null);
        ledger.registerAsset("LATHE_B", memberDay, null);
        ledger.aliasAsset("LATHE_A", "LATHES");
        ledger.aliasAsset("LATHE_B", "LATHES");

        scheduler.scheduleForward("LATHE_B", 0, 4L * 60L * MIN);
        Result onA = scheduler.scheduleForward("LATHE_A", 0, EIGHT_H);

        assertArrayEquals(new long[] {0L, EIGHT_H}, bookedOn(onA, 0),
                "the idle machine works its own shift, not hours after its neighbour's work");
    }
}
