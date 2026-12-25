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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit tests for {@link MrpCapacityContext}'s working-calendar arithmetic — the rules every date the constrained
 * engine reports is derived from: which day a moment falls in, when an asset can next be working, and where a
 * span of machine time finishes.
 *
 * <p>These were previously reachable only through {@code createAndSeed}, which needs a database, so the class
 * holding the engine's date invariants had no unit coverage at all. Two defects reached production through that
 * gap: day buckets computed as fixed 24-hour blocks (wrong past a daylight-saving change), and a beyond-fence
 * day roll that skipped the moment's own day. Both are locked down here.</p>
 *
 * <p>A fixed time zone is imposed for the duration of each test: the arithmetic is deliberately local-time
 * based, so leaving it to the machine's own zone would make these assertions depend on where they run.</p>
 */
public final class MrpCapacityContextTests {

    private static final String ASSET = "TEST_MACHINE";
    /** A two-machine group and its members; ids chosen so PRESS_ONE sorts first. */
    private static final String GROUP = "TEST_GROUP";
    private static final String PRESS_ONE = "TEST_PRESS_1";
    private static final String PRESS_TWO = "TEST_PRESS_2";
    private static final long EIGHT_HOURS = 8L * 60L * 60L * 1000L;
    private static final long HALF_HOUR = 30L * 60L * 1000L;
    private static final long MINUTE = 60L * 1000L;
    /** Shift opens 08:30, matching the demo calendars. */
    private static final long SHIFT_OPENS = 8L * 60L * 60L * 1000L + HALF_HOUR;
    private static final int HORIZON = 14;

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

    /** With capacity off, two identical orders on one machine get the same dates: nothing queues. */
    @Test
    public void withCapacityOffIdenticalOrdersShareTheirDates() {
        Timestamp monday = midnight(2026, Calendar.JANUARY, 5);
        MrpCapacityContext ctx = contextFrom(monday, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
                Calendar.THURSDAY, Calendar.FRIDAY);
        ctx.switchCapacityOff();
        Timestamp due = new Timestamp(midnight(2026, Calendar.JANUARY, 9).getTime() + SHIFT_OPENS + EIGHT_HOURS);
        List<MrpCapacityContext.TaskLoad> tasks = List.of(new MrpCapacityContext.TaskLoad("T1", ASSET,
                6L * 60L * MINUTE));

        MrpCapacityContext.OrderSchedule first = ctx.scheduleOrder(tasks, due);
        MrpCapacityContext.OrderSchedule second = ctx.scheduleOrder(tasks, due);

        assertEquals(first.getRequirementStartDate(), second.getRequirementStartDate());
        assertFalse(second.isLate());
        assertEquals(new Timestamp(due.getTime() - 6L * 60L * MINUTE), second.getRequirementStartDate(),
                "six hours before the Friday close");
        assertTrue(first.getAllocations().isEmpty(), "nothing is booked");
    }

    /** With capacity off, a task spans the calendar's working hours and skips a day the machine does not work. */
    @Test
    public void withCapacityOffATaskWalksTheCalendar() {
        Timestamp monday = midnight(2026, Calendar.JANUARY, 5);
        // Works Monday, Wednesday and Thursday: Tuesday is a day off, as an exception day would make it.
        MrpCapacityContext ctx = contextFrom(monday, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.THURSDAY);
        ctx.switchCapacityOff();
        Timestamp due = new Timestamp(midnight(2026, Calendar.JANUARY, 7).getTime() + SHIFT_OPENS + 4L * 60L * MINUTE);
        // Twelve hours: four on Wednesday morning, none on Tuesday, eight on Monday.
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(List.of(
                new MrpCapacityContext.TaskLoad("T1", ASSET, 12L * 60L * MINUTE)), due);

        assertEquals(new Timestamp(monday.getTime() + SHIFT_OPENS), s.getRequirementStartDate());
        assertFalse(s.isLate());
    }

    /** With capacity off, a Saturday given hours, as overtime gives it, is worked. */
    @Test
    public void withCapacityOffOvertimeIsWorked() {
        Timestamp friday = midnight(2026, Calendar.JANUARY, 9);
        MrpCapacityContext ctx = contextFrom(friday, Calendar.FRIDAY, Calendar.SATURDAY, Calendar.MONDAY);
        ctx.switchCapacityOff();
        Timestamp due = new Timestamp(midnight(2026, Calendar.JANUARY, 12).getTime() + SHIFT_OPENS);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(List.of(
                new MrpCapacityContext.TaskLoad("T1", ASSET, 4L * 60L * MINUTE)), due);

        assertEquals(new Timestamp(midnight(2026, Calendar.JANUARY, 10).getTime() + SHIFT_OPENS + 4L * 60L * MINUTE),
                s.getRequirementStartDate(), "the last four hours of Saturday's shift");
    }

    /** With capacity off, the requirement records each task's primary machine and when it runs there. */
    @Test
    public void withCapacityOffEachTaskIsRecordedOnItsPrimary() {
        Timestamp monday = midnight(2026, Calendar.JANUARY, 5);
        MrpCapacityContext ctx = contextFrom(monday, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY);
        ctx.switchCapacityOff();
        Timestamp due = new Timestamp(midnight(2026, Calendar.JANUARY, 7).getTime() + SHIFT_OPENS + EIGHT_HOURS);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(List.of(
                new MrpCapacityContext.TaskLoad("T1", ASSET, 2L * 60L * MINUTE)), due);

        List<MrpTaskResources.Booking> rows = s.getResourceBookings().get("T1");
        assertEquals(1, rows.size());
        assertEquals(ASSET, rows.get(0).fixedAssetId());
        assertNull(rows.get(0).assocTypeId(), "the primary");
        assertEquals(new Timestamp(due.getTime() - 2L * 60L * MINUTE), rows.get(0).start());
        assertEquals(due, rows.get(0).end());
    }

    /** With capacity off, an order too long to finish by its date is dated forward from the run's start, and is late. */
    @Test
    public void withCapacityOffAnOrderTooLongForItsDateIsLate() {
        Timestamp monday = midnight(2026, Calendar.JANUARY, 5);
        MrpCapacityContext ctx = contextFrom(monday, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY);
        ctx.switchCapacityOff();
        Timestamp due = new Timestamp(monday.getTime() + SHIFT_OPENS + 4L * 60L * MINUTE);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(List.of(
                new MrpCapacityContext.TaskLoad("T1", ASSET, 8L * 60L * MINUTE)), due);

        assertTrue(s.isLate());
        assertEquals(new Timestamp(monday.getTime() + SHIFT_OPENS), s.getRequirementStartDate());
    }

    /** Local midnight of a date, in the zone imposed above. */
    private static Timestamp midnight(int year, int month, int day) {
        Calendar cal = Calendar.getInstance();
        cal.clear();
        cal.set(year, month, day, 0, 0, 0);
        return new Timestamp(cal.getTimeInMillis());
    }

    /**
     * A context over an asset that works every weekday, 08:30 to 16:30, for the whole horizon.
     * @param runStart day offset 0
     * @param workingDaysOfWeek {@link Calendar#DAY_OF_WEEK} values the asset works
     */
    private MrpCapacityContext contextFrom(Timestamp runStart, int... workingDaysOfWeek) {
        return contextOverHorizon(runStart, HORIZON, workingDaysOfWeek);
    }

    /** As {@link #contextFrom}, over an explicit horizon — a short fence is what makes capacity run out. */
    private MrpCapacityContext contextOverHorizon(Timestamp runStart, int horizon, int... workingDaysOfWeek) {
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), horizon);
        long[] gross = new long[horizon];
        long[] shiftStarts = new long[horizon];
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(runStart.getTime());
        for (int day = 0; day < horizon; day++) {
            int dow = cursor.get(Calendar.DAY_OF_WEEK);
            for (int working : workingDaysOfWeek) {
                if (dow == working) {
                    gross[day] = EIGHT_HOURS;
                    shiftStarts[day] = SHIFT_OPENS;
                    break;
                }
            }
            cursor.add(Calendar.DAY_OF_MONTH, 1);
        }
        ledger.registerAsset(ASSET, gross, shiftStarts);
        return new MrpCapacityContext(ledger, null, runStart, horizon);
    }

    /**
     * A context over a two-machine group: {@link #PRESS_ONE} and {@link #PRESS_TWO} each working the given
     * days 08:30-16:30, with {@link #GROUP} holding their summed hours as the sizing aggregate.
     */
    private MrpCapacityContext contextWithGroup(Timestamp runStart, int horizon, int... workingDaysOfWeek) {
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), horizon);
        long[] gross = new long[horizon];
        long[] shiftStarts = new long[horizon];
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(runStart.getTime());
        for (int day = 0; day < horizon; day++) {
            int dow = cursor.get(Calendar.DAY_OF_WEEK);
            for (int working : workingDaysOfWeek) {
                if (dow == working) {
                    gross[day] = EIGHT_HOURS;
                    shiftStarts[day] = SHIFT_OPENS;
                    break;
                }
            }
            cursor.add(Calendar.DAY_OF_MONTH, 1);
        }
        long[] groupGross = new long[horizon];
        for (int day = 0; day < horizon; day++) {
            groupGross[day] = gross[day] * 2L;
        }
        ledger.registerAsset(PRESS_ONE, gross.clone(), shiftStarts.clone());
        ledger.registerAsset(PRESS_TWO, gross.clone(), shiftStarts.clone());
        ledger.registerAsset(GROUP, groupGross, shiftStarts.clone());
        ledger.setParallelism(GROUP, 2);
        ledger.aliasAsset(PRESS_ONE, GROUP);
        ledger.aliasAsset(PRESS_TWO, GROUP);
        ledger.registerMembers(GROUP, java.util.List.of(PRESS_ONE, PRESS_TWO));
        return new MrpCapacityContext(ledger, null, runStart, horizon);
    }

    /** 16:30 on the given day offset from a Monday run start — the close of an 08:30-16:30 shift. */
    private static Timestamp shiftClose(Timestamp runStart, int dayOffset) {
        return new Timestamp(runStart.getTime() + dayOffset * 24L * 60L * 60L * 1000L
                + SHIFT_OPENS + EIGHT_HOURS);
    }

    /**
     * Two orders due the same day on a two-machine group run at the same time, on different machines.
     *
     * <p>The case this whole change exists for. Before per-member timelines the second order was pushed behind
     * the first even though a machine stood idle.</p>
     */
    @Test
    public void twoOrdersDueTheSameDayRunConcurrentlyOnAGroup() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        MrpCapacityContext context = contextWithGroup(runStart, HORIZON,
                Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY);
        Timestamp due = shiftClose(runStart, 2); // Wednesday close

        // 93 decks = 15 min setup + 5 min/unit = one whole shift on one press.
        MrpCapacityContext.OrderSchedule first = context.scheduleOrder(java.util.List.of(
                new MrpCapacityContext.TaskLoad("WE-1", GROUP, 15 * MINUTE, 5 * MINUTE,
                        new BigDecimal("93"), 480 * MINUTE)), due);
        MrpCapacityContext.OrderSchedule second = context.scheduleOrder(java.util.List.of(
                new MrpCapacityContext.TaskLoad("WE-2", GROUP, 15 * MINUTE, 5 * MINUTE,
                        new BigDecimal("93"), 480 * MINUTE)), due);

        assertFalse(first.isLate(), "both orders fit - the group has two machines");
        assertFalse(second.isLate());
        assertEquals(first.getRequirementStartDate(), second.getRequirementStartDate(),
                "both must start at the same moment, on different machines");
        assertEquals(due, first.getCompletionDate(), "and both finish at the moment they are due");
        assertEquals(due, second.getCompletionDate());
    }

    /**
     * A lone order on a two-machine group takes ONE machine's time, not half of it.
     *
     * <p>The deliberate cost of one-order-one-machine: a single order no longer runs at the group's summed
     * rate. Pinned so it cannot be "fixed" back to the old divided rate.</p>
     */
    @Test
    public void aLoneOrderOnAGroupRunsAtOneMachinesRate() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1);
        MrpCapacityContext context = contextWithGroup(runStart, HORIZON,
                Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY);
        Timestamp due = shiftClose(runStart, 2);

        MrpCapacityContext.OrderSchedule only = context.scheduleOrder(java.util.List.of(
                new MrpCapacityContext.TaskLoad("WE-1", GROUP, 15 * MINUTE, 5 * MINUTE,
                        new BigDecimal("93"), 480 * MINUTE)), due);

        assertEquals(480 * MINUTE,
                only.getCompletionDate().getTime() - only.getRequirementStartDate().getTime(),
                "480 minutes of work must occupy 480 minutes of clock, not 240");
    }

    /**
     * A completion on a named member of a group stays inside that machine's own shift.
     *
     * <p>F4's shape: a member's work was debited into the group's bucket, whose offsets span every member's
     * summed hours, while its rate was one machine's — so a completion was reported at 23:39 on a machine that
     * shuts at 16:30.</p>
     */
    @Test
    public void aCompletionOnAGroupMemberStaysInsideItsShift() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1);
        MrpCapacityContext context = contextWithGroup(runStart, HORIZON,
                Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY);
        Timestamp due = shiftClose(runStart, 2);

        MrpCapacityContext.OrderSchedule named = context.scheduleOrder(java.util.List.of(
                new MrpCapacityContext.TaskLoad("WE-1", PRESS_TWO, 15 * MINUTE, 5 * MINUTE,
                        new BigDecimal("93"), 480 * MINUTE)), due);

        Calendar finished = Calendar.getInstance();
        finished.setTimeInMillis(named.getCompletionDate().getTime());
        long intoDay = named.getCompletionDate().getTime()
                - midnight(2026, Calendar.JUNE, 3).getTime();
        assertTrue(intoDay <= SHIFT_OPENS + EIGHT_HOURS,
                "a completion must not fall after the shift closes at 16:30");
        assertTrue(intoDay >= SHIFT_OPENS, "nor before it opens at 08:30");
    }

    /** Total machine time an order booked, across every machine it landed on. */
    private static long bookedMillis(MrpCapacityContext.OrderSchedule schedule) {
        long total = 0L;
        for (MrpCapacityLedger.Allocation a : schedule.getAllocations()) {
            total += (a.getEndOffsetMillis() - a.getStartOffsetMillis());
        }
        return total;
    }

    /** The distinct machines an order booked time on. */
    private static java.util.Set<String> assetsBooked(MrpCapacityContext.OrderSchedule schedule) {
        java.util.Set<String> assets = new java.util.HashSet<>();
        for (MrpCapacityLedger.Allocation a : schedule.getAllocations()) {
            assets.add(a.getAssetKey());
        }
        return assets;
    }

    /**
     * An order needing more hours than any one machine has is divided between them, each piece paying its own
     * setup.
     *
     * <p>140 decks is 15 + 700 = 715 minutes, more than one press's 480, and the due date leaves only one day
     * to work in. Divided it becomes 93 units on one press (480 min) and 47 on the other (250 min): 730
     * minutes of plant time against 715 whole, which is the second setup, bought for a delivery that would
     * otherwise not have happened at all.</p>
     */
    @Test
    public void anOrderTooBigForOneMachineIsDividedAndPaysSetupTwice() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        MrpCapacityContext context = contextWithGroup(runStart, HORIZON,
                Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY);
        Timestamp due = shiftClose(runStart, 0); // today's close: only day 0 is available

        MrpCapacityContext.OrderSchedule divided = context.scheduleOrder(java.util.List.of(
                new MrpCapacityContext.TaskLoad("WE-1", GROUP, 15 * MINUTE, 5 * MINUTE,
                        new BigDecimal("140"), 715 * MINUTE)), due);

        assertEquals(2, assetsBooked(divided).size(), "both presses must carry a piece");
        assertEquals(730 * MINUTE, bookedMillis(divided), "two pieces means two setups: 480 + 250");
        assertFalse(divided.isLate(), "divided between two presses, the order still meets its date");
    }

    /** Never more pieces than machines, and never two pieces of one order on the same machine. */
    @Test
    public void divisionNeverExceedsTheMachineCount() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1);
        MrpCapacityContext context = contextWithGroup(runStart, HORIZON,
                Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY);

        MrpCapacityContext.OrderSchedule divided = context.scheduleOrder(java.util.List.of(
                new MrpCapacityContext.TaskLoad("WE-1", GROUP, 15 * MINUTE, 5 * MINUTE,
                        new BigDecimal("140"), 715 * MINUTE)), shiftClose(runStart, 0));

        assertEquals(2, divided.getAllocations().size(),
                "a group of two yields at most two pieces");
        assertEquals(2, assetsBooked(divided).size());
    }

    /**
     * A step known only by its total is never divided, however badly it fits.
     *
     * <p>We cannot tell how much of the total is setup, so we cannot cost a second piece. It stays one block
     * and takes the delay instead.</p>
     */
    @Test
    public void aTaskWithNoPerUnitRateIsNeverDivided() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1);
        MrpCapacityContext context = contextWithGroup(runStart, HORIZON,
                Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY);

        // 600 min as an opaque total: more than one press's day, but indivisible.
        MrpCapacityContext.OrderSchedule whole = context.scheduleOrder(java.util.List.of(
                new MrpCapacityContext.TaskLoad("WE-1", GROUP, 600 * MINUTE)), shiftClose(runStart, 0));

        assertEquals(1, assetsBooked(whole).size(), "one machine, one block");
        assertEquals(600 * MINUTE, bookedMillis(whole), "and no setup paid twice");
    }

    /**
     * Work beginning exactly as a shift opens must be worked that day. The beyond-fence projection used to
     * advance a day before testing it, throwing away the very day the work had been rolled forward to and adding
     * a whole working day to every completion measured from a beyond-fence start.
     */
    @Test
    public void workBeginningAsAShiftOpensIsWorkedThatDay() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday, well clear of any transition
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);

        Timestamp wednesdayOpen = new Timestamp(midnight(2026, Calendar.JUNE, 3).getTime() + SHIFT_OPENS);
        assertEquals(wednesdayOpen, context.nextWorkingMoment(ASSET, wednesdayOpen),
                "a moment already at the shift opening must be returned unchanged");
        assertEquals(new Timestamp(wednesdayOpen.getTime() + 60L * 60L * 1000L),
                context.workingTimeEnd(ASSET, wednesdayOpen, 60L * 60L * 1000L),
                "an hour of work from the opening finishes the same morning");
    }

    /**
     * A run whose last machine step is already finished still delivers its remaining output.
     *
     * <p>Reported by QA: a 300-unit target against a run with 60 still to make came back as a 240-unit
     * requirement while the LAM step was unfinished, and as a **300**-unit requirement once LAM was marked
     * finished — the run's 60 units vanished from supply entirely. Nothing about the shop floor changed except
     * that a step got closer to done.</p>
     *
     * <p>The cause is that the supply credit was gated on machine time having been booked. A finished step
     * books none, so a run whose ONLY capacity-bearing step is finished books nothing at all, and the credit
     * was skipped even though the run still owes 60 units and has only a machine-less trim left. The gate
     * belongs on whether output is still owed, not on whether hours were reserved.</p>
     */
    @Test
    public void aRunWhoseOnlyMachineStepIsFinishedStillCreditsItsRemainingOutput() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);

        MrpMaterialLedger material = new MrpMaterialLedger();
        material.register("FG-1", java.math.BigDecimal.ZERO);

        // 60 units still to deliver, and no capacity-bearing step left: LAM is finished, only a trim remains.
        MrpCapacityBuilder.CommittedRun run =
                new MrpCapacityBuilder.CommittedRun("WE-1", "FG-1", new java.math.BigDecimal("60"));
        run.setEstimatedCompletionDate(new Timestamp(runStart.getTime() + 2L * 24L * 60L * 60L * 1000L));

        context.placeCommittedRuns(java.util.List.of(run), material);

        assertEquals(0,
                material.allScheduled("FG-1").compareTo(new java.math.BigDecimal("60")),
                "the run still owes 60 units, so 60 must be credited as future supply");
    }

    /**
     * Ideal component need dates must be walked over the machine's real calendar, even in the past.
     *
     * <p>The ideal schedule deliberately runs into the past — that is what makes an overdue purchase show as
     * late rather than quietly re-baselined to today. But once past the run start it assumed a flat eight-hour
     * day for every date, weekends included. For a machine working three days a week that overstates available
     * hours by well over double, so the walk steps back too FEW days and the need date lands later than the
     * truth, understating how late the part already is.</p>
     *
     * <p>Here 24 hours of work is due at the close of the run's own first day. Monday supplies 8, so 16 remain.
     * Reading the real Mon/Wed/Fri calendar the balance comes from Friday and Wednesday before it, so the work
     * starts as Wednesday 05-27's shift opens. Treating every past day as a working day lands on Saturday 05-30 —
     * three days of machine time that machine never had.</p>
     */
    @Test
    public void idealNeedDatesFollowTheMachineCalendarIntoThePast() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);

        long twentyFourHours = 3L * EIGHT_HOURS;
        Timestamp mondayClose = new Timestamp(runStart.getTime() + SHIFT_OPENS + EIGHT_HOURS);
        java.util.Map<String, Timestamp> ideal = context.idealTaskStartDates(
                java.util.List.of(new MrpCapacityContext.TaskLoad("task", ASSET, twentyFourHours)), mondayClose);

        assertEquals(new Timestamp(midnight(2026, Calendar.MAY, 27).getTime() + SHIFT_OPENS), ideal.get("task"),
                "24h of work ending Monday must reach back over Friday and Wednesday, not the weekend");
    }

    /**
     * Two orders due on DIFFERENT dates, with only machine time binding, must not report the same start.
     *
     * <p>Reported by QA. Capacity claimed by the earlier-due demand is gone, so the later one has to sit
     * somewhere else — stacked, not overlaid. Two identical start dates would mean the second order never saw
     * the first one's booking.</p>
     */
    @Test
    public void twoOrdersDueOnDifferentDatesDoNotShareAStartDate() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.TUESDAY,
                Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY);

        // Each order needs most of a day, so the two cannot both sit on one day.
        long sixHours = 6L * 60L * 60L * 1000L;
        Timestamp dueTuesday = new Timestamp(midnight(2026, Calendar.JUNE, 2).getTime() + SHIFT_OPENS + EIGHT_HOURS);
        Timestamp dueThursday = new Timestamp(midnight(2026, Calendar.JUNE, 4).getTime() + SHIFT_OPENS + EIGHT_HOURS);

        MrpCapacityContext.OrderSchedule first = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("first", ASSET, sixHours)), dueTuesday);
        MrpCapacityContext.OrderSchedule second = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("second", ASSET, sixHours)), dueThursday);

        assertNotNull(first.getRequirementStartDate(), "both orders must be scheduled");
        assertNotNull(second.getRequirementStartDate(), "both orders must be scheduled");
        assertFalse(first.getRequirementStartDate().equals(second.getRequirementStartDate()),
                "orders due on different dates must not report the same start: both "
                        + first.getRequirementStartDate());
        assertFalse(second.getRequirementStartDate().before(first.getCompletionDate())
                        && second.getCompletionDate().after(first.getRequirementStartDate()),
                "the later-due order must not overlap the earlier one's booked window: first ends "
                        + first.getCompletionDate() + ", second starts " + second.getRequirementStartDate());
    }

    /**
     * An order left with no capacity at all must not report the shift opening as its start.
     *
     * <p>Reported by QA. Two sales orders for the same product on the same machine, no production runs and no
     * material shortage, so machine time is the only constraint. The earlier-due order is sized down to what
     * the fence can hold and consumes every last minute of it. The later-due order can then be given nothing —
     * quantity zero, wholly unmet, which is correct — but it reported a start of the FIRST day's shift opening,
     * the same moment the earlier order starts. Read off the screen that says both orders begin together on one
     * machine, and that the second could start today when the machine is committed for the whole window.</p>
     *
     * <p>The quantity is right and the date is not. An order that cannot begin until capacity frees up has to
     * be dated from when that happens, which is what stacking means (R15).</p>
     */
    @Test
    public void anOrderWithNoCapacityLeftIsNotDatedFromTheShiftOpening() {
        Timestamp runStart = midnight(2026, Calendar.AUGUST, 31); // a Monday
        // Six days of fence over a Mon/Wed/Fri machine: three working days, 1440 minutes for everything.
        MrpCapacityContext context = contextOverHorizon(runStart, 6,
                Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);

        long minute = 60L * 1000L;
        // The earlier-due order, already sized to exactly what the fence holds, takes all three days.
        MrpCapacityContext.OrderSchedule first = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("first", ASSET, 1440L * minute)),
                new Timestamp(runStart.getTime() + SHIFT_OPENS + EIGHT_HOURS));
        assertNotNull(first.getRequirementStartDate(), "the sized order must be placed");

        // The later-due order: 50 units at 15 + 250 minutes, due on the Friday. Nothing is left for it.
        MrpCapacityContext.OrderSchedule second = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("second", ASSET, 265L * minute)),
                new Timestamp(midnight(2026, Calendar.SEPTEMBER, 4).getTime() + SHIFT_OPENS + EIGHT_HOURS));

        assertTrue(second.isHorizonExceeded(), "with the fence full, the later order cannot be placed inside it");
        assertFalse(second.getRequirementStartDate().equals(first.getRequirementStartDate()),
                "an order with no capacity left must not report the same start as the order that took it:"
                        + " both " + second.getRequirementStartDate());
        assertFalse(second.getRequirementStartDate().before(first.getCompletionDate()),
                "it must not be dated before the capacity it waits on is exhausted: starts "
                        + second.getRequirementStartDate() + ", the fence is full until "
                        + first.getCompletionDate());
    }

    /**
     * An asset with no working time anywhere still returns, rather than walking backwards for ever.
     *
     * <p>The backward walk only reduces the work left on a day that offers capacity, so an asset whose calendar
     * offers none would never satisfy its loop condition. That used to be masked by assuming a plain
     * eight-hour day outside the horizon — which is exactly the fabrication this walk was corrected to stop
     * making, so the bound is now what guarantees termination and is worth pinning.</p>
     *
     * <p>No capacity is invented: the date returned is arbitrary, the run logs the data problem, and the order
     * itself is already reported short for its whole quantity by the finite scheduler.</p>
     */
    @Test
    @Timeout(value = 10000L, unit = TimeUnit.MILLISECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void anAssetWithNoWorkingTimeAtAllDoesNotWalkForEver() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1);
        // No working weekday at all, so every day the walk visits offers nothing.
        MrpCapacityContext context = contextFrom(runStart);

        java.util.Map<String, Timestamp> ideal = context.idealTaskStartDates(
                java.util.List.of(new MrpCapacityContext.TaskLoad("task", ASSET, EIGHT_HOURS)), runStart);

        assertNotNull(ideal.get("task"), "the walk must terminate and still report a date");
    }

    /**
     * An order pegged to a moment mid-shift is rendered from that moment, not from the shift opening — and its
     * completion comes back on the same schedule, so a caller never has to derive one from the other.
     *
     * <p>Capacity is held as a bucket of work milliseconds per day, so the earliest start reaches the scheduler
     * only as a day offset. Within a day the rendered start is the shift opening plus whatever was already
     * booked, which is right when another order holds the machine but collapses to the opening when the
     * constraint is a child's completion — nothing has consumed that morning. The planner used to repair this by
     * recomputing the completion itself, and the two calculations disagreed by tens of milliseconds.</p>
     */
    @Test
    public void anOrderPeggedMidShiftIsRenderedFromThePegAndCarriesItsOwnCompletion() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);

        // Nothing is booked on Monday, so without the peg this order would render from the 08:30 opening.
        Timestamp peggedStart = new Timestamp(runStart.getTime() + SHIFT_OPENS + 2L * 60L * 60L * 1000L); // 10:30
        MrpCapacityContext.OrderSchedule schedule = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("task", ASSET, 60L * 60L * 1000L)),
                new Timestamp(runStart.getTime() + SHIFT_OPENS), peggedStart);

        assertEquals(peggedStart, schedule.getRequirementStartDate(),
                "the order must be rendered from the moment its parts exist, not the shift opening");
        assertEquals(new Timestamp(peggedStart.getTime() + 60L * 60L * 1000L), schedule.getCompletionDate(),
                "an hour of work from 10:30 finishes at 11:30, and the schedule reports it itself");
    }

    /**
     * An order waiting for its parts holds the machine idle in front of it: the hours before the peg come off the
     * day, so the next order cannot be rendered into hours the pegged one already occupies.
     *
     * <p>Without this, the day bucket recorded how much work a day held but not WHEN, so the morning a pegged
     * order could not use stayed on offer and two orders came back booked on one machine at one time. Strict
     * priority by design — demands are planned highest-first, so the hours given up can only have gone to
     * something lower, and gap-filling is deliberately a later phase.</p>
     */
    @Test
    public void anOrderWaitingForPartsHoldsTheMachineIdleInFrontOfIt() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);
        long oneHour = 60L * 60L * 1000L;
        Timestamp mondayOpen = new Timestamp(runStart.getTime() + SHIFT_OPENS);

        // Pegged two hours after the shift opens, needing one hour of work.
        Timestamp pegged = new Timestamp(mondayOpen.getTime() + 2L * oneHour);
        MrpCapacityContext.OrderSchedule waiting = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("waiting", ASSET, oneHour)),
                mondayOpen, pegged);
        assertEquals(pegged, waiting.getRequirementStartDate(), "the pegged order starts when its parts arrive");
        assertEquals(new Timestamp(pegged.getTime() + oneHour),
                waiting.getCompletionDate(),
                "and runs its hour from there");

        // A second order with no constraint of its own may take the idle morning — hole filling, added after
        // this test was first written — but only on the terms that make it safe: it has to be finished before
        // the waiting order begins, and the waiting order must not move by a millisecond.
        MrpCapacityContext.OrderSchedule next = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("next", ASSET, oneHour)), mondayOpen);
        assertFalse(next.getCompletionDate().after(pegged),
                "a filler may not run past the moment the waiting order starts: "
                        + next.getCompletionDate());
        assertEquals(pegged,
                waiting.getRequirementStartDate(),
                "and the waiting order keeps the start its parts dictated");
        assertEquals(new Timestamp(pegged.getTime() + oneHour),
                waiting.getCompletionDate(),
                "and its completion is untouched");
    }

    /**
     * An order held to a planning time fence holds only the part of the fence's own day before it, not the whole days
     * before: no new order may run there either, so a later one finds them free, and is moved to the fence in its own
     * turn rather than queued behind hours held for nobody. Held for an order waiting for its parts, the same days are
     * gone. Idle windows are not offered here, so the hours held cannot be handed out again.
     */
    @Test
    public void anOrderHeldToAFenceLeavesTheDaysBeforeItFree() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        long oneHour = 60L * 60L * 1000L;
        Timestamp wednesdayOpen = new Timestamp(runStart.getTime() + 2L * 24L * oneHour + SHIFT_OPENS);
        for (boolean holdDaysBefore : new boolean[] {false, true}) {
            MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.TUESDAY,
                    Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY);
            context.setIdleWindowFillingAllowed(false);
            MrpCapacityContext.OrderSchedule held = context.scheduleOrder(
                    java.util.List.of(new MrpCapacityContext.TaskLoad("held", ASSET, oneHour)),
                    shiftClose(runStart, 2), wednesdayOpen, holdDaysBefore);
            assertFalse(held.getRequirementStartDate().before(wednesdayOpen), "never before the moment it is held to");
            MrpCapacityContext.OrderSchedule monday = context.scheduleOrder(
                    java.util.List.of(new MrpCapacityContext.TaskLoad("monday", ASSET, EIGHT_HOURS)),
                    shiftClose(runStart, 0));
            assertEquals(holdDaysBefore, monday.isLate(),
                    "Monday is free after an order held to a fence, and taken after one waiting for parts");
        }
    }

    /**
     * A pool on a day when only SOME of its members work still closes when their shift closes.
     *
     * <p>Parallelism was the member count, and the clock window is gross over that count. On a day when every
     * member works those agree. On a day when one of two works, gross is one machine's shift but the count was
     * still two, so the window came out half a shift and the pool was treated as closing at midday — every date
     * derived from that day wrong, and the day-0 trim compounding it by measuring the run against a close that
     * had already passed. The demo pool is AMC (Mon-Fri) plus LAM (Mon/Wed/Fri), so this was every Tuesday and
     * Thursday, and it surfaced only when a run happened late enough in the day to cross the false close.</p>
     */
    @Test
    public void aPoolClosesWithItsWorkingMembersEvenWhenOthersAreIdle() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 4); // a Thursday
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), HORIZON);
        long[] gross = new long[HORIZON];
        long[] shiftStarts = new long[HORIZON];
        // Only one of the pool's two machines works today, so the pool offers one shift of work.
        gross[0] = EIGHT_HOURS;
        shiftStarts[0] = SHIFT_OPENS;
        ledger.registerAsset(ASSET, gross, shiftStarts);
        ledger.setParallelism(ASSET, 2);
        int[] machinesPerDay = new int[HORIZON];
        machinesPerDay[0] = 1; // ...and only that one counts today
        ledger.setParallelism(ASSET, machinesPerDay);
        MrpCapacityContext context = new MrpCapacityContext(ledger, null, runStart, HORIZON);

        Timestamp opens = new Timestamp(runStart.getTime() + SHIFT_OPENS);
        Timestamp closes = new Timestamp(opens.getTime() + EIGHT_HOURS);
        assertEquals(closes, context.workingTimeEnd(ASSET, opens, gross[0]),
                "one machine working a full shift must finish at that shift's close, not halfway through it");
        assertEquals(new Timestamp(opens.getTime() + 5L * 60L * 60L * 1000L),
                context.nextWorkingMoment(ASSET, new Timestamp(opens.getTime() + 5L * 60L * 60L * 1000L)),
                "a moment inside that shift is still workable, not rolled to the next day");
    }

    /**
     * Idle time held in front of an order waiting for its parts is offered to a later order that finishes
     * inside it — and refused to one that would not.
     *
     * <p>Two rules. The window ends where the waiting order begins, so filling it cannot move that order by a
     * millisecond. And the work must fit ENTIRELY: an order that would run past the end is not started at all,
     * because splitting it around the waiting order breaks the run in two and pays its setup twice, which the
     * plan charges only once.</p>
     */
    @Test
    public void anIdleWindowTakesAnOrderThatFinishesInsideItAndRefusesOneThatDoesNot() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);
        long oneHour = 60L * 60L * 1000L;
        Timestamp mondayOpen = new Timestamp(runStart.getTime() + SHIFT_OPENS);

        // A high-priority order waiting for parts until 11:30 leaves three idle hours in front of it.
        Timestamp pegged = new Timestamp(mondayOpen.getTime() + 3L * oneHour);
        MrpCapacityContext.OrderSchedule waiting = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("waiting", ASSET, oneHour)),
                mondayOpen, pegged);
        assertEquals(pegged, waiting.getRequirementStartDate(), "the waiting order starts when its parts arrive");

        // Four hours cannot finish before 11:30, so it is refused and queues after the waiting order instead.
        MrpCapacityContext.OrderSchedule tooBig = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("tooBig", ASSET, 4L * oneHour)), mondayOpen);
        assertFalse(tooBig.getRequirementStartDate().before(pegged),
                "an order that cannot finish inside the window must not be started in it: "
                        + tooBig.getRequirementStartDate());

        // Two hours fits, so it runs in the window - and the waiting order has not moved.
        MrpCapacityContext.OrderSchedule fits = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("fits", ASSET, 2L * oneHour)), mondayOpen);
        assertEquals(mondayOpen,
                fits.getRequirementStartDate(),
                "an order that fits whole starts at the window's opening");
        assertEquals(new Timestamp(mondayOpen.getTime() + 2L * oneHour),
                fits.getCompletionDate(),
                "and finishes inside it");
        assertFalse(fits.getCompletionDate().after(pegged),
                "filling the window must never push the order that was waiting");
        assertEquals(pegged,
                waiting.getRequirementStartDate(),
                "the waiting order still starts exactly where it did");
    }

    /**
     * A late order's steps follow one another: the second starts when the first finishes, not at the opening of the
     * day the first finishes on, even on a machine that is free all day.
     */
    @Test
    public void aLateOrdersNextStepWaitsForTheStepBeforeIt() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
                Calendar.THURSDAY, Calendar.FRIDAY);
        long[] gross = new long[HORIZON];
        long[] shiftStarts = new long[HORIZON];
        for (int day = 0; day < HORIZON; day++) {
            gross[day] = context.getLedger().gross(ASSET, day);
            shiftStarts[day] = SHIFT_OPENS;
        }
        context.getLedger().registerAsset("TEST_SECOND", gross, shiftStarts);
        long oneHour = 60L * MINUTE;
        Timestamp mondayOpen = new Timestamp(runStart.getTime() + SHIFT_OPENS);

        MrpCapacityContext.OrderSchedule late = context.scheduleOrder(java.util.List.of(
                new MrpCapacityContext.TaskLoad("first", ASSET, 6L * oneHour),
                new MrpCapacityContext.TaskLoad("second", "TEST_SECOND", 2L * oneHour)),
                midnight(2026, Calendar.MAY, 29));

        assertTrue(late.isLate());
        assertEquals(mondayOpen, late.getTaskStartDates().get("first"), "the first step starts as the shift opens");
        assertEquals(new Timestamp(mondayOpen.getTime() + 6L * oneHour), late.getTaskStartDates().get("second"),
                "the second starts when the first finishes, though its machine is free from the opening");
        assertEquals(shiftClose(runStart, 0), late.getCompletionDate(),
                "so the order finishes when its last step does, at the close");
    }

    /**
     * Idle time held in front of an order that then cannot be made inside the fence is given back with the window it
     * opened, so a later order is never placed into hours another order has booked since.
     */
    @Test
    public void aWindowGoesWithTheIdleTimeItWasHeldFor() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1); // a Monday
        MrpCapacityContext context = contextOverHorizon(runStart, 5, Calendar.MONDAY, Calendar.TUESDAY,
                Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY);
        long oneHour = 60L * MINUTE;
        Timestamp thursdayOpen = new Timestamp(runStart.getTime() + 3L * 24L * oneHour + SHIFT_OPENS);

        // Waiting for its parts until Thursday and too big to finish before the fence: nothing of it is made, so the
        // machine it held idle from Monday goes back on offer.
        MrpCapacityContext.OrderSchedule waiting = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("waiting", ASSET, 30L * oneHour)),
                new Timestamp(thursdayOpen.getTime() + oneHour), thursdayOpen);
        assertTrue(waiting.isHorizonExceeded());

        // An order due Monday evening takes Monday.
        context.scheduleOrder(java.util.List.of(new MrpCapacityContext.TaskLoad("monday", ASSET, 8L * oneHour)),
                shiftClose(runStart, 0));

        // A late order then queues behind it, not into Monday's old window.
        MrpCapacityContext.OrderSchedule late = context.scheduleOrder(
                java.util.List.of(new MrpCapacityContext.TaskLoad("late", ASSET, 4L * oneHour)),
                midnight(2026, Calendar.MAY, 29));
        assertEquals(new Timestamp(runStart.getTime() + 24L * oneHour + SHIFT_OPENS), late.getRequirementStartDate(),
                "the late order starts on Tuesday, after the order that booked Monday");
    }

    /** A moment past a shift's close rolls to the next day the asset works, skipping the days it does not. */
    @Test
    public void aMomentAfterTheShiftClosesRollsToTheNextWorkingDay() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1);
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);

        Timestamp mondayClose = new Timestamp(midnight(2026, Calendar.JUNE, 1).getTime() + SHIFT_OPENS + EIGHT_HOURS);
        Timestamp wednesdayOpen = new Timestamp(midnight(2026, Calendar.JUNE, 3).getTime() + SHIFT_OPENS);
        assertEquals(wednesdayOpen, context.nextWorkingMoment(ASSET, mondayClose),
                "Tuesday is not worked, so the next moment is Wednesday's opening");
    }

    /** Work spilling past a shift's close resumes at the next working day's opening, never in the evening. */
    @Test
    public void workSpanningMoreThanAShiftResumesWhenThePlantNextOpens() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1);
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);

        Timestamp mondayOpen = new Timestamp(runStart.getTime() + SHIFT_OPENS);
        // Ten hours: eight on Monday, the remaining two from Wednesday's opening.
        Timestamp finish = context.workingTimeEnd(ASSET, mondayOpen, EIGHT_HOURS + 2L * 60L * 60L * 1000L);
        Timestamp expected = new Timestamp(midnight(2026, Calendar.JUNE, 3).getTime() + SHIFT_OPENS
                + 2L * 60L * 60L * 1000L);
        assertEquals(expected, finish, "the overspill must resume at Wednesday's opening, not Monday evening");
    }

    /**
     * Capacity measured from a moment must exclude the part of that day's shift already gone, and a moment past
     * the shift close must offer nothing more from that day.
     */
    @Test
    public void capacityFromAMomentCountsOnlyTheShiftStillAhead() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1);
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);

        long wholeHorizon = context.windowUsableToHorizon(ASSET);
        Timestamp mondayMidShift = new Timestamp(runStart.getTime() + SHIFT_OPENS + 2L * 60L * 60L * 1000L);
        long fromMidShift = context.windowUsableFrom(ASSET, mondayMidShift);
        assertEquals(wholeHorizon - 2L * 60L * 60L * 1000L, fromMidShift,
                "two hours into Monday's shift, six of its eight hours remain");

        Timestamp mondayEvening = new Timestamp(runStart.getTime() + 22L * 60L * 60L * 1000L);
        assertEquals(wholeHorizon - EIGHT_HOURS, context.windowUsableFrom(ASSET, mondayEvening),
                "once Monday's shift has closed it offers nothing more");
    }

    /** A moment beyond the fence has no capacity available to it at all, however much the horizon holds. */
    @Test
    public void aMomentBeyondTheFenceHasNoCapacity() {
        Timestamp runStart = midnight(2026, Calendar.JUNE, 1);
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY);

        assertTrue(context.windowUsableToHorizon(ASSET) > 0,
                "the fixture must have capacity for the comparison to mean anything");
        Timestamp pastTheFence = new Timestamp(context.getHorizonEndDate().getTime() + 1L);
        assertEquals(0L,
                context.windowUsableFrom(ASSET, pastTheFence),
                "nothing can be made from a moment the plan does not reach");
    }

    /**
     * Shift times must stay at 08:30 local across a daylight-saving change. Day buckets were offset by fixed
     * 24-hour blocks, so once the clocks moved every bucket boundary drifted off local midnight and every clock
     * time derived from it came out an hour wrong.
     */
    @Test
    public void shiftTimesHoldTheirClockTimeAcrossADaylightSavingChange() {
        Timestamp runStart = midnight(2026, Calendar.MARCH, 4); // clocks go forward on Sunday 8 March
        MrpCapacityContext context = contextFrom(runStart, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
                Calendar.THURSDAY, Calendar.FRIDAY);

        // The Monday after the change: its shift must still open at 08:30 local.
        Timestamp mondayAfter = midnight(2026, Calendar.MARCH, 9);
        Timestamp opening = context.nextWorkingMoment(ASSET, mondayAfter);
        Calendar openedAt = Calendar.getInstance();
        openedAt.setTimeInMillis(opening.getTime());
        assertEquals(8, openedAt.get(Calendar.HOUR_OF_DAY), "the shift must still open at 08 hours local");
        assertEquals(30, openedAt.get(Calendar.MINUTE), "...and 30 minutes");
        assertEquals(9, openedAt.get(Calendar.DAY_OF_MONTH), "on the day asked for");
    }

    // ---- a task's load, decomposed so a divided piece can be costed ----

    /**
     * A task carries its setup apart from its run time, so a piece of a divided task can be costed.
     *
     * <p>The total is supplied rather than derived: the framework's own estimate defaults a missing per-unit
     * time to 1 ms and may be replaced by a custom service, so recomputing it would move dates.</p>
     */
    @Test
    public void aTaskLoadKnowsItsSetupApartFromItsRunTime() {
        // 15 min setup + 5 min/unit x 93 units = 480 min: the demo deck press, one whole shift.
        MrpCapacityContext.TaskLoad load = new MrpCapacityContext.TaskLoad(
                "WE-1", ASSET, 15 * MINUTE, 5 * MINUTE, new BigDecimal("93"), 480 * MINUTE);

        assertEquals(480 * MINUTE, load.getTotalTimeMillis());
        assertEquals(15 * MINUTE, load.getSetupMillis());
        assertEquals(5 * MINUTE, load.getPerUnitMillis());
        assertTrue(load.isDivisible(), "93 units at a known rate can be divided between machines");
    }

    /** A task known only by its total is one indivisible block. */
    @Test
    public void aTaskWithNoPerUnitRateIsNotDivisible() {
        MrpCapacityContext.TaskLoad load = new MrpCapacityContext.TaskLoad("WE-1", ASSET, 300 * MINUTE);

        assertEquals(300 * MINUTE, load.getTotalTimeMillis());
        assertEquals(300 * MINUTE, load.getSetupMillis(),
                "with no rate on file the whole total is treated as setup");
        assertFalse(load.isDivisible());
    }

    /**
     * A fractional quantity, or a single unit, cannot be divided.
     *
     * <p>Fractions are refused rather than rounded: rounding pieces up builds more than the demand asked for,
     * and rounding down loses units without reporting them short.</p>
     */
    @Test
    public void aFractionalOrSingleUnitTaskIsNotDivisible() {
        assertFalse(new MrpCapacityContext.TaskLoad("WE-1", ASSET, 15 * MINUTE, 5 * MINUTE,
                        new BigDecimal("2.5"), 27 * MINUTE).isDivisible(),
                "half a unit cannot be split into whole pieces");
        assertFalse(new MrpCapacityContext.TaskLoad("WE-1", ASSET, 15 * MINUTE, 5 * MINUTE,
                        BigDecimal.ONE, 20 * MINUTE).isDivisible(),
                "one unit has nothing to divide");
        assertTrue(new MrpCapacityContext.TaskLoad("WE-1", ASSET, 15 * MINUTE, 5 * MINUTE,
                        new BigDecimal("4.00"), 35 * MINUTE).isDivisible(),
                "a whole quantity written with a trailing zero is still whole");
    }

    /** A ledger over {@link #HORIZON} days with every key given working every day from {@link #SHIFT_OPENS}. */
    private static MrpCapacityLedger everyDay(Timestamp runStart, long gross, String... keys) {
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), HORIZON);
        for (String key : keys) {
            long[] grossByDay = new long[HORIZON];
            long[] shift = new long[HORIZON];
            java.util.Arrays.fill(grossByDay, gross);
            java.util.Arrays.fill(shift, SHIFT_OPENS);
            ledger.registerAsset(key, grossByDay, shift);
        }
        return ledger;
    }

    /** Presses P1 (whose day holds {@code primaryGross}) and P2, and die DIE1, all working every day. */
    private static MrpCapacityContext presses(Timestamp runStart, long primaryGross) {
        MrpCapacityLedger ledger = everyDay(runStart, EIGHT_HOURS, "P2", "DIE1");
        long[] small = new long[HORIZON];
        long[] shift = new long[HORIZON];
        java.util.Arrays.fill(small, primaryGross);
        java.util.Arrays.fill(shift, SHIFT_OPENS);
        ledger.registerAsset("P1", small, shift);
        return new MrpCapacityContext(ledger, null, runStart, HORIZON);
    }

    /** Task T1 on P1 with P2 as its alternate, each at the time given; DIE1 needed beside P1 when asked. */
    private static MrpCapacityContext.TaskLoad press(long onP1, long onP2, boolean withDie) {
        java.util.List<MrpTaskResources.Companion> die = withDie
                ? java.util.List.of(new MrpTaskResources.Companion("DIE1", java.util.List.of()))
                : java.util.List.of();
        MrpCapacityContext.TaskLoad primary = new MrpCapacityContext.TaskLoad("T1", "P1", onP1);
        MrpCapacityContext.TaskLoad alternate = new MrpCapacityContext.TaskLoad("T1", "P2", onP2);
        return primary.withAlternatives(java.util.List.of(
                new MrpCapacityContext.TaskLoad.Alternative(
                        new MrpTaskResources.Option("P1", null, 0L, null, null, die), primary),
                new MrpCapacityContext.TaskLoad.Alternative(
                        new MrpTaskResources.Option("P2", MrpTaskResources.ALTERNATE, 1L, null, null,
                                java.util.List.of()), alternate)));
    }

    /** The primary is used wherever it makes the date, building ahead if need be. */
    @Test
    public void primaryKeptWhenItMakesTheDate() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = presses(monday, 2L * HALF_HOUR);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(press(2L * HALF_HOUR,
                2L * HALF_HOUR, false)), midnight(2026, Calendar.DECEMBER, 11));
        assertFalse(s.isLate());
        assertEquals("P1", s.getResourceBookings().get("T1").get(0).fixedAssetId());
        assertEquals(null, s.getResourceBookings().get("T1").get(0).assocTypeId());
    }

    /** The primary cannot make the date: the whole task moves to the alternate, at the alternate's own time. */
    @Test
    public void alternateTakesWhatThePrimaryCannotMakeInTime() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = presses(monday, 2L * HALF_HOUR);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(press(4L * EIGHT_HOURS,
                5L * HALF_HOUR, false)), midnight(2026, Calendar.DECEMBER, 9));
        assertFalse(s.isLate());
        MrpTaskResources.Booking b = s.getResourceBookings().get("T1").get(0);
        assertEquals("P2", b.fixedAssetId());
        assertEquals(MrpTaskResources.ALTERNATE, b.assocTypeId());
        assertEquals(5L * HALF_HOUR, b.millis());
        assertEquals(1, s.getResourceBookings().get("T1").size());
    }

    /** No option makes the date: the one finishing earliest is kept, here the alternate. */
    @Test
    public void noOptionOnTimeTakesTheEarliestFinish() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = presses(monday, 2L * HALF_HOUR);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(press(12L * HALF_HOUR,
                EIGHT_HOURS + 4L * HALF_HOUR, false)), new Timestamp(monday.getTime() + 24L * HALF_HOUR));
        assertTrue(s.isLate());
        assertEquals("P2", s.getResourceBookings().get("T1").get(0).fixedAssetId());
    }

    /** A simultaneous resource is booked for the machine's window and recorded after it. */
    @Test
    public void companionIsBookedAndRecorded() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = presses(monday, EIGHT_HOURS);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(press(2L * HALF_HOUR,
                2L * HALF_HOUR, true)), midnight(2026, Calendar.DECEMBER, 11));
        java.util.List<MrpTaskResources.Booking> bookings = s.getResourceBookings().get("T1");
        assertEquals(2, bookings.size());
        assertEquals("P1", bookings.get(0).fixedAssetId());
        assertEquals("DIE1", bookings.get(1).fixedAssetId());
        assertEquals(MrpTaskResources.SIMULTANEOUS, bookings.get(1).assocTypeId());
        assertEquals(bookings.get(0).start(), bookings.get(1).start());
        assertEquals(bookings.get(0).end(), bookings.get(1).end());
    }

    /** The die busy where the press would finish: the press finishes earlier, when the die is free. */
    @Test
    public void busyCompanionMovesTheWorkEarlier() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = presses(monday, EIGHT_HOURS);
        MrpCapacityContext.OrderSchedule first = ctx.scheduleOrder(java.util.List.of(press(2L * HALF_HOUR,
                2L * HALF_HOUR, true)), midnight(2026, Calendar.DECEMBER, 11));
        MrpCapacityContext.TaskLoad onlyDie = new MrpCapacityContext.TaskLoad("T2", "P2", 2L * HALF_HOUR);
        onlyDie = onlyDie.withAlternatives(java.util.List.of(new MrpCapacityContext.TaskLoad.Alternative(
                new MrpTaskResources.Option("P2", null, 0L, null, null,
                        java.util.List.of(new MrpTaskResources.Companion("DIE1", java.util.List.of()))), onlyDie)));
        MrpCapacityContext.OrderSchedule second = ctx.scheduleOrder(java.util.List.of(onlyDie),
                midnight(2026, Calendar.DECEMBER, 11));
        assertFalse(second.isLate());
        Timestamp firstStart = first.getResourceBookings().get("T1").get(1).start();
        Timestamp secondEnd = second.getResourceBookings().get("T2").get(1).end();
        assertFalse(secondEnd.after(firstStart));
    }

    /** P1 working ten hours every day, P2 and DIE1 eight. */
    private static MrpCapacityContext pressWithOvertime(Timestamp runStart) {
        MrpCapacityLedger ledger = everyDay(runStart, EIGHT_HOURS, "P2", "DIE1");
        long[] ten = new long[HORIZON];
        long[] shift = new long[HORIZON];
        java.util.Arrays.fill(ten, EIGHT_HOURS + 4L * HALF_HOUR);
        java.util.Arrays.fill(shift, SHIFT_OPENS);
        ledger.registerAsset("P1", ten, shift);
        return new MrpCapacityContext(ledger, null, runStart, HORIZON);
    }

    /** Minutes past midnight of a moment. */
    private static int minuteOfDay(Timestamp moment) {
        Calendar cal = Calendar.getInstance();
        cal.setTime(moment);
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
    }

    /** P1 works ten hours, its die eight: ten hours of work are placed inside the die's hours, not refused. */
    @Test
    public void aMachineWithOvertimeItsDieLacksWorksTheDiesHours() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = pressWithOvertime(monday);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(press(EIGHT_HOURS + 4L * HALF_HOUR,
                3L * EIGHT_HOURS, true)), midnight(2026, Calendar.DECEMBER, 11));
        assertFalse(s.isLate());
        java.util.List<MrpTaskResources.Booking> bookings = s.getResourceBookings().get("T1");
        assertEquals("P1", bookings.get(0).fixedAssetId());
        assertEquals("DIE1", bookings.get(1).fixedAssetId());
        assertTrue(minuteOfDay(bookings.get(0).end()) <= 16 * 60 + 30,
                "finishes by the die's close: " + bookings.get(0).end());
    }

    /** The same, late anyway: forward work on P1 stays inside the die's hours each day instead of moving to P2. */
    @Test
    public void aLateOrderOnAMachineWithOvertimeWorksTheDiesHours() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = pressWithOvertime(monday);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(press(EIGHT_HOURS + 4L * HALF_HOUR,
                3L * EIGHT_HOURS, true)), monday);
        java.util.List<MrpTaskResources.Booking> bookings = s.getResourceBookings().get("T1");
        assertEquals("P1", bookings.get(0).fixedAssetId());
        assertEquals(midnight(2026, Calendar.DECEMBER, 8).getTime() + SHIFT_OPENS + 4L * HALF_HOUR,
                bookings.get(0).end().getTime());
    }

    /** A die that never works but has an alternate that does: the press works the alternate's hours with it. */
    @Test
    public void aDieWithAnAlternateOffersTheAlternatesHours() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityLedger ledger = everyDay(monday, EIGHT_HOURS, "P1", "DIE2");
        ledger.registerAsset("DIE1", new long[HORIZON], new long[HORIZON]);
        MrpCapacityContext ctx = new MrpCapacityContext(ledger, null, monday, HORIZON);
        MrpCapacityContext.TaskLoad load = new MrpCapacityContext.TaskLoad("T1", "P1", 2L * HALF_HOUR);
        load = load.withAlternatives(java.util.List.of(new MrpCapacityContext.TaskLoad.Alternative(
                new MrpTaskResources.Option("P1", null, 0L, null, null, java.util.List.of(
                        new MrpTaskResources.Companion("DIE1", java.util.List.of("DIE2")))), load)));
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(load),
                midnight(2026, Calendar.DECEMBER, 11));
        assertFalse(s.isLate());
        assertEquals("DIE2", s.getResourceBookings().get("T1").get(1).fixedAssetId());
    }

    /** Presses P1 and P2 working two hours every day from 08:30, splitting on or off. */
    private static MrpCapacityContext twoHourPresses(Timestamp runStart, boolean split) {
        MrpCapacityContext ctx = new MrpCapacityContext(everyDay(runStart, 4L * HALF_HOUR, "P1", "P2"), null, runStart,
                HORIZON);
        ctx.splitAmongAlternates(split);
        return ctx;
    }

    /** Task T1 for {@code units} units on P1 at a minute a unit, with P2 as its alternate at 80 seconds a unit. */
    private static MrpCapacityContext.TaskLoad divisiblePress(long units, long setup) {
        java.math.BigDecimal qty = java.math.BigDecimal.valueOf(units);
        MrpCapacityContext.TaskLoad primary = new MrpCapacityContext.TaskLoad("T1", "P1", setup, MINUTE, qty,
                setup + units * MINUTE);
        MrpCapacityContext.TaskLoad alternate = new MrpCapacityContext.TaskLoad("T1", "P2", setup, 80L * 1000L, qty,
                setup + units * 80L * 1000L);
        return primary.withAlternatives(java.util.List.of(
                new MrpCapacityContext.TaskLoad.Alternative(
                        new MrpTaskResources.Option("P1", null, 0L, null, null, java.util.List.of()), primary),
                new MrpCapacityContext.TaskLoad.Alternative(
                        new MrpTaskResources.Option("P2", MrpTaskResources.ALTERNATE, 1L, setup, 80L * 1000L,
                                java.util.List.of()), alternate)));
    }

    /** 10:30 on a day: the close of the two-hour presses. */
    private static Timestamp twoHourClose(int year, int month, int day) {
        return new Timestamp(midnight(year, month, day).getTime() + SHIFT_OPENS + 4L * HALF_HOUR);
    }

    /**
     * Splitting on: by Thursday's close P1 can make 480 units and P2 360, so neither makes 600 alone. P1 takes all it
     * can, P2 the other 120, and the order is on time.
     */
    @Test
    public void aSplitOrderSharesThePrimaryAndTheAlternate() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = twoHourPresses(monday, true);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(divisiblePress(600L, 0L)),
                twoHourClose(2026, Calendar.DECEMBER, 10));
        assertFalse(s.isLate());
        java.util.List<MrpTaskResources.Booking> b = s.getResourceBookings().get("T1");
        assertEquals(2, b.size());
        assertEquals("P1", b.get(0).fixedAssetId());
        assertEquals(null, b.get(0).assocTypeId());
        assertEquals(480L * MINUTE, b.get(0).millis());
        assertEquals("P2", b.get(1).fixedAssetId());
        assertEquals(MrpTaskResources.ALTERNATE, b.get(1).assocTypeId());
        assertEquals(120L * 80L * 1000L, b.get(1).millis());
    }

    /** Each piece pays its own setup: P1 makes 470 units after ten minutes of setup, P2 the 130 left after its own. */
    @Test
    public void eachPiecePaysItsSetup() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = twoHourPresses(monday, true);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(divisiblePress(600L, 10L * MINUTE)),
                twoHourClose(2026, Calendar.DECEMBER, 10));
        java.util.List<MrpTaskResources.Booking> b = s.getResourceBookings().get("T1");
        assertEquals(10L * MINUTE + 470L * MINUTE, b.get(0).millis());
        assertEquals(10L * MINUTE + 130L * 80L * 1000L, b.get(1).millis());
    }

    /** Splitting on, the primary makes the date alone: it is not split. */
    @Test
    public void aSplitIsNotMadeWhenThePrimaryMakesTheDate() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = twoHourPresses(monday, true);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(divisiblePress(300L, 0L)),
                twoHourClose(2026, Calendar.DECEMBER, 10));
        assertFalse(s.isLate());
        assertEquals(1, s.getResourceBookings().get("T1").size());
        assertEquals("P1", s.getResourceBookings().get("T1").get(0).fixedAssetId());
    }

    /** Splitting off: the same 600 units stay whole on one press, late. */
    @Test
    public void withoutSplittingTheOrderStaysOnOneOption() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = twoHourPresses(monday, false);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(divisiblePress(600L, 0L)),
                twoHourClose(2026, Calendar.DECEMBER, 10));
        assertTrue(s.isLate());
        assertEquals(1, s.getResourceBookings().get("T1").size());
    }

    /**
     * Late anyway: due at the run's start. P1 alone needs ten hours, five days; shared, P1's 360 units and P2's 240
     * fit by Wednesday's close, so the order is split and both pieces start on Monday.
     */
    @Test
    public void aLateOrderIsSplitWhenThatEndsItEarlier() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = twoHourPresses(monday, true);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(divisiblePress(600L, 0L)), monday);
        java.util.List<MrpTaskResources.Booking> b = s.getResourceBookings().get("T1");
        assertEquals(2, b.size());
        assertEquals(360L * MINUTE, b.get(0).millis());
        assertEquals(240L * 80L * 1000L, b.get(1).millis());
        assertFalse(b.get(0).end().after(twoHourClose(2026, Calendar.DECEMBER, 9)));
        assertFalse(b.get(1).end().after(twoHourClose(2026, Calendar.DECEMBER, 9)));
        assertTrue(b.get(1).start().before(midnight(2026, Calendar.DECEMBER, 8)));
    }

    /**
     * An order late anyway whose parts are ready on Monday at 12:30, on P1 (six hours) or its alternate P2 (four).
     * P2 is chosen and booked from 12:30, when the parts are there, not from the shift's opening at 08:30.
     */
    @Test
    public void anAlternateStartsWhenTheOrdersPartsAreReady() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = new MrpCapacityContext(everyDay(monday, EIGHT_HOURS, "P1", "P2"), null, monday,
                HORIZON);
        MrpCapacityContext.TaskLoad primary = new MrpCapacityContext.TaskLoad("T1", "P1", 12L * HALF_HOUR);
        MrpCapacityContext.TaskLoad alternate = new MrpCapacityContext.TaskLoad("T1", "P2", 8L * HALF_HOUR);
        MrpCapacityContext.TaskLoad load = primary.withAlternatives(java.util.List.of(
                new MrpCapacityContext.TaskLoad.Alternative(
                        new MrpTaskResources.Option("P1", null, 0L, null, null, java.util.List.of()), primary),
                new MrpCapacityContext.TaskLoad.Alternative(
                        new MrpTaskResources.Option("P2", MrpTaskResources.ALTERNATE, 1L, null, null,
                                java.util.List.of()), alternate)));
        Timestamp ready = new Timestamp(monday.getTime() + SHIFT_OPENS + 8L * HALF_HOUR);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(load), monday, ready);
        MrpTaskResources.Booking booked = s.getResourceBookings().get("T1").get(0);
        assertEquals("P2", booked.fixedAssetId());
        assertEquals(ready, booked.start());
        assertEquals(new Timestamp(ready.getTime() + 8L * HALF_HOUR), booked.end());
    }

    /** A step with no choice records its machine too, so every manufactured requirement has its rows. */
    @Test
    public void plainTaskRecordsItsMachine() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = contextFrom(monday, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
                Calendar.THURSDAY, Calendar.FRIDAY);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(
                new MrpCapacityContext.TaskLoad("T1", ASSET, HALF_HOUR)), midnight(2026, Calendar.DECEMBER, 11));
        assertEquals(ASSET, s.getResourceBookings().get("T1").get(0).fixedAssetId());
        assertEquals(null, s.getResourceBookings().get("T1").get(0).assocTypeId());
    }

    /** Releasing an order hands back what it held beside its machines. */
    @Test
    public void releaseHandsBackTheCompanion() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityContext ctx = presses(monday, EIGHT_HOURS);
        MrpCapacityContext.OrderSchedule s = ctx.scheduleOrder(java.util.List.of(press(2L * HALF_HOUR,
                2L * HALF_HOUR, true)), midnight(2026, Calendar.DECEMBER, 11));
        ctx.release(s);
        for (int day = 0; day < HORIZON; day++) {
            assertEquals(0L, ctx.getLedger().consumed("DIE1", day));
        }
    }

    /** A simultaneous resource is held for exactly the machine's clock hours, on its own ledger. */
    @Test
    public void companionIsHeldForTheMachinesHours() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityLedger ledger = everyDay(monday, EIGHT_HOURS, ASSET, "DIE1");
        MrpCapacityContext ctx = new MrpCapacityContext(ledger, null, monday, HORIZON);
        MrpCapacityLedger.Allocation machine = ledger.debitRange(ASSET, 1, HALF_HOUR, 3L * HALF_HOUR);
        java.util.List<MrpCapacityLedger.Allocation> held = ctx.holdAlongside("DIE1", java.util.List.of(machine));
        assertNotNull(held);
        assertEquals(1, held.size());
        assertEquals(HALF_HOUR, held.get(0).getStartOffsetMillis());
        assertEquals(2L * HALF_HOUR, held.get(0).getMillis());
        assertFalse(ledger.isFreeRange("DIE1", 1, HALF_HOUR, 3L * HALF_HOUR));
    }

    /** A resource whose day opens later is held for the same clock hours, at its own offsets. */
    @Test
    public void companionOpeningLaterIsHeldAtItsOwnOffsets() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityLedger ledger = everyDay(monday, EIGHT_HOURS, ASSET);
        long[] gross = new long[HORIZON];
        long[] lateShift = new long[HORIZON];
        java.util.Arrays.fill(gross, EIGHT_HOURS);
        java.util.Arrays.fill(lateShift, SHIFT_OPENS + 2L * HALF_HOUR);
        ledger.registerAsset("DIE1", gross, lateShift);
        MrpCapacityContext ctx = new MrpCapacityContext(ledger, null, monday, HORIZON);
        MrpCapacityLedger.Allocation machine = ledger.debitRange(ASSET, 1, 4L * HALF_HOUR, 6L * HALF_HOUR);
        java.util.List<MrpCapacityLedger.Allocation> held = ctx.holdAlongside("DIE1", java.util.List.of(machine));
        assertNotNull(held);
        assertEquals(2L * HALF_HOUR, held.get(0).getStartOffsetMillis());
    }

    /** A resource busy for part of the hours, or not yet working then, is not held, and nothing stays booked. */
    @Test
    public void busyCompanionIsNotHeld() {
        Timestamp monday = midnight(2026, Calendar.DECEMBER, 7);
        MrpCapacityLedger ledger = everyDay(monday, EIGHT_HOURS, ASSET);
        long[] gross = new long[HORIZON];
        long[] lateShift = new long[HORIZON];
        java.util.Arrays.fill(gross, EIGHT_HOURS);
        java.util.Arrays.fill(lateShift, SHIFT_OPENS + 4L * HALF_HOUR);
        ledger.registerAsset("DIE1", gross, lateShift);
        MrpCapacityContext ctx = new MrpCapacityContext(ledger, null, monday, HORIZON);
        MrpCapacityLedger.Allocation early = ledger.debitRange(ASSET, 1, 0L, 2L * HALF_HOUR);
        assertEquals(null, ctx.holdAlongside("DIE1", java.util.List.of(early)));
        ledger.debitRange("DIE1", 2, 0L, HALF_HOUR);
        MrpCapacityLedger.Allocation first = ledger.debitRange(ASSET, 1, 6L * HALF_HOUR, 8L * HALF_HOUR);
        MrpCapacityLedger.Allocation clash = ledger.debitRange(ASSET, 2, 4L * HALF_HOUR, 6L * HALF_HOUR);
        assertEquals(null, ctx.holdAlongside("DIE1", java.util.List.of(first, clash)));
        assertTrue(ledger.isFreeRange("DIE1", 1, 0L, EIGHT_HOURS));
    }
}
