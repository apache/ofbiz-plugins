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

import java.math.BigDecimal;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;

/**
 * Builds and seeds an {@link MrpCapacityLedger} from entity data for a finite-capacity MRP run.
 *
 * <p>Responsibilities:</p>
 * <ul>
 *   <li><b>Calendar expansion</b>: turn a {@code TechDataCalendar}'s weekly capacity pattern
 *       (plus {@code TechDataCalendarExcDay} overrides) into a per-day gross-capacity array over the
 *       planning horizon. Each expansion is cached per {@code calendarId} for the run.</li>
 *   <li><b>Asset resolution</b>: resolve a {@code FixedAsset} to its gross capacity — the asset's own
 *       calendar, else (for a machine pool) the sum of its members' calendars, else the {@code DEFAULT}
 *       calendar, matching {@link org.apache.ofbiz.manufacturing.techdata.TechDataServices#getTechDataCalendar}
 *       (see {@link #ensureAsset}).</li>
 *   <li><b>Committed load</b>: read the work already committed to open/running production runs, and lay it
 *       into the ledger on request ({@link #debitForwardFill}), so new planning sees only remaining capacity.</li>
 * </ul>
 *
 * <p>The finite scheduling walk that <em>consumes</em> this ledger lives in {@link MrpCapacityContext} and the
 * planner; this class only populates it. Entity reads use the cache for immutable config; the pure array math
 * is factored into static, unit-testable helpers.</p>
 */
public final class MrpCapacityBuilder {

    private static final String MODULE = MrpCapacityBuilder.class.getName();
    static final String DEFAULT_CALENDAR_ID = "DEFAULT";
    /** Day names as the {@code TechDataCalendarWeek} fields spell them, indexed by {@code Calendar.DAY_OF_WEEK}. */
    private static final String[] WEEK_DAY_NAMES =
            {null, "sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"};
    /** Index of the capacity row in a {@link #weekPattern}. */
    static final int WEEK_CAPACITY = 0;
    /** Index of the shift-opening row in a {@link #weekPattern}. */
    static final int WEEK_SHIFT_START = 1;
    private static final List<String> INACTIVE_PRUN_STATUSES =
            List.of("PRUN_CLOSED", "PRUN_COMPLETED", "PRUN_CANCELLED");
    /** Run tasks whose work is behind them, so no capacity is left to book for them: the same statuses as a run. */
    private static final List<String> FINISHED_TASK_STATUSES = INACTIVE_PRUN_STATUSES;

    private final Delegator delegator;
    private final MrpCapacityLedger ledger;
    private final Timestamp runStart;
    private final int horizonDays;
    private final int startDayOfWeek;

    /** calendarId -> expanded gross millis per day offset (immutable per run). */
    private final Map<String, long[]> calendarGrossCache = new HashMap<>();
    /** Per-day millis-past-midnight the shift opens, expanded alongside the gross capacity. */
    private final Map<String, long[]> calendarShiftStartCache = new HashMap<>();
    /** fixed assets already resolved/registered (or resolved to untracked). */
    private final Set<String> resolvedAssets = new HashSet<>();
    /**
     * assetKey -> the calendars whose capacity composes it: its own, or every member's for a machine pool.
     *
     * <p>Kept so a date <b>outside</b> the planning horizon can still be answered from the real calendar. The
     * expanded per-day arrays only cover the horizon, and an ideal need date deliberately runs back before the
     * run start, where those arrays say nothing. Inferring the working week from the horizon instead would go
     * wrong exactly when the window is short — and would silently drop holidays and shutdowns, which are the
     * calendar rather than load and so belong in an ideal date just as much as a finite one.</p>
     */
    private final Map<String, List<String>> composingCalendars = new HashMap<>();
    /** calendarId -> its weekly pattern (see {@link #weekPattern}), or null when it defines none. */
    private final Map<String, long[][]> calendarWeekCache = new HashMap<>();
    /**
     * "calendarId|dayStartMillis" -> {exception-day capacity, millis past midnight it is dated at}, or null when that
     * date has no exception.
     */
    private final Map<String, long[]> exceptionDayCache = new HashMap<>();
    /** The facility whose plan this ledger belongs to; null when capacity is built without one. */
    private final String planningFacilityId;
    /** What resolving assets found worth telling the planner, in the order it was found. */
    private final List<Finding> findings = new ArrayList<>();

    /**
     * @param planningFacilityId the facility being planned, so that a machine standing at another facility can be
     *     named when this plan reaches for it
     */
    public MrpCapacityBuilder(Delegator delegator, MrpCapacityLedger ledger, Timestamp runStart, int horizonDays,
            String planningFacilityId) {
        this.delegator = delegator;
        this.ledger = ledger;
        this.runStart = runStart;
        this.horizonDays = horizonDays;
        this.planningFacilityId = planningFacilityId;
        Calendar c = Calendar.getInstance();
        c.setTime(runStart);
        this.startDayOfWeek = c.get(Calendar.DAY_OF_WEEK);
    }

    /** Where the machines this plan used stand, when that is worth a planner's attention. Never changes a booking. */
    public List<Finding> getFindings() {
        return findings;
    }

    // ------------------------------------------------------------------
    // Pure, unit-testable helpers
    // ------------------------------------------------------------------

    /**
     * Cut day 0 down to the shift time still ahead of the run, and move its opening to the run itself.
     *
     * <p>Without this, day 0 offers its whole day-of-week capacity whatever the hour the run starts, and work is
     * rendered into a shift that has already closed.</p>
     *
     * <p>The opening moves as well as the size shrinking. Shrinking alone would corrupt the derived shift END,
     * which the calendar arithmetic takes as opening plus gross: a run at 15:00 against a trimmed 1h30m would put
     * the close at 10:00 and roll every later moment to the following day. Moving the opening to the run start
     * keeps the close where it belongs and has the useful side effect that day 0 can no longer render work in
     * the past.</p>
     *
     * @param runStart the moment the plan is being produced
     * @param gross gross millis per day offset, day 0 modified in place
     * @param shiftStarts millis into each day at which the shift opens, day 0 modified in place
     * @param machines how many run at once (pool size); gross is work time, the clock window is gross/machines
     */
    static void trimElapsedPartOfFirstDay(Timestamp runStart, long[] gross, long[] shiftStarts, int machines) {
        if (gross.length == 0 || gross[0] <= 0L) {
            return;
        }
        long elapsed = runStart.getTime() - UtilDateTime.getDayStart(runStart).getTime();
        if (elapsed <= shiftStarts[0]) {
            return; // the run begins before the shift opens, so the whole day is still ahead of it
        }
        // Gross is WORK time; the clock window it occupies is that divided by how many machines run at once, which
        // is what the shift close is measured against.
        int running = Math.max(1, machines);
        long clockLeft = shiftStarts[0] + gross[0] / running - elapsed;
        gross[0] = Math.max(0L, clockLeft * running);
        shiftStarts[0] = elapsed;
    }

    /**
     * Expand a weekly capacity pattern into a per-day gross array over the horizon.
     *
     * @param startDayOfWeek {@link Calendar#DAY_OF_WEEK} of day offset 0 (SUNDAY=1 .. SATURDAY=7)
     * @param horizonDays number of day buckets
     * @param capacityByDow gross millis indexed by {@link Calendar#DAY_OF_WEEK} (length 8; index 0 unused)
     * @return gross millis per day offset
     */
    static long[] expandWeek(int startDayOfWeek, int horizonDays, long[] capacityByDow) {
        long[] gross = new long[horizonDays];
        int dow = startDayOfWeek;
        for (int d = 0; d < horizonDays; d++) {
            gross[d] = capacityByDow[dow];
            dow = (dow == Calendar.SATURDAY) ? Calendar.SUNDAY : dow + 1;
        }
        return gross;
    }

    // ------------------------------------------------------------------
    // Calendar expansion (entity-backed, cached)
    // ------------------------------------------------------------------

    /**
     * Expand a calendar into a per-day gross array, applying exception-day overrides. Cached per run.
     * @return gross millis per day offset, or {@code null} if the calendar / its week is missing.
     */
    long[] expandCalendar(String calendarId) {
        if (calendarId == null) {
            return null;
        }
        long[] cached = calendarGrossCache.get(calendarId);
        if (cached != null) {
            return cached;
        }
        long[][] week = weekPattern(calendarId);
        if (week == null) {
            return null;
        }
        // When each day's shift opens, so a finished quantity can be reported as a clock time rather than
        // only the day it lands on.
        long[] shiftStarts = expandWeek(startDayOfWeek, horizonDays, week[WEEK_SHIFT_START]);
        long[] gross = expandWeek(startDayOfWeek, horizonDays, week[WEEK_CAPACITY]);
        try {
            applyExceptionDays(calendarId, week, gross, shiftStarts);
        } catch (GenericEntityException e) {
            Debug.logError(e, "Finite MRP: error expanding calendar [" + calendarId + "]: " + e.getMessage(), MODULE);
            return null;
        }
        calendarShiftStartCache.put(calendarId, shiftStarts);
        calendarGrossCache.put(calendarId, gross);
        return gross;
    }

    /**
     * Overlay the calendar's exception days falling within the horizon: each replaces its day's capacity, and its
     * day's shift opens as {@link #exceptionShiftStart} says. Read from the run day's midnight, since an exception
     * day is dated at its start and one on the run's own day would otherwise be missed.
     *
     * <p>Exception weeks ({@code TechDataCalendarExcWeek}) are not read, as {@code TechDataServices} does not read
     * them either, so both engines see the same calendar.</p>
     */
    private void applyExceptionDays(String calendarId, long[][] week, long[] gross, long[] shiftStarts)
            throws GenericEntityException {
        List<GenericValue> excDays = EntityQuery.use(delegator).from("TechDataCalendarExcDay")
                .where(EntityCondition.makeCondition("calendarId", EntityOperator.EQUALS, calendarId),
                        EntityCondition.makeCondition("exceptionDateStartTime", EntityOperator.GREATER_THAN_EQUAL_TO,
                                UtilDateTime.getDayStart(runStart)),
                        EntityCondition.makeCondition("exceptionDateStartTime", EntityOperator.LESS_THAN,
                                UtilDateTime.getDayStart(runStart, horizonDays)))
                .cache(true).queryList();
        for (GenericValue excDay : excDays) {
            Timestamp d = excDay.getTimestamp("exceptionDateStartTime");
            int offset = ledger.dayOffset(d.getTime());
            if (offset >= 0) {
                BigDecimal cap = excDay.getBigDecimal("exceptionCapacity");
                gross[offset] = cap != null ? cap.longValue() : 0L;
                Calendar day = Calendar.getInstance();
                day.setTimeInMillis(d.getTime());
                shiftStarts[offset] = exceptionShiftStart(week[WEEK_SHIFT_START], week[WEEK_CAPACITY],
                        day.get(Calendar.DAY_OF_WEEK), timeOfDay(d));
            }
        }
    }

    /**
     * When an exception day's shift opens, in millis past midnight. The time the exception day is dated at, when it
     * names one, as overtime does when entered as 26 December 08:30. Otherwise the week's own opening that day,
     * or on a day the week leaves closed (a Saturday's overtime entered by date alone) the opening of the
     * next day the week works, so the extra hours start when the machine usually does rather than at midnight.
     *
     * @param shiftStartByDow the week's shift openings, indexed by {@code Calendar.DAY_OF_WEEK}
     * @param capacityByDow the week's capacities, indexed alike
     * @param dayOfWeek the exception day's {@code Calendar.DAY_OF_WEEK}
     * @param exceptionTimeOfDay the millis past midnight the exception day is dated at; zero when it names no time
     * @return millis past midnight the shift opens that day
     */
    static long exceptionShiftStart(long[] shiftStartByDow, long[] capacityByDow, int dayOfWeek,
            long exceptionTimeOfDay) {
        if (exceptionTimeOfDay > 0L) {
            return exceptionTimeOfDay;
        }
        int dow = dayOfWeek;
        for (int d = 0; d < 7; d++) {
            if (capacityByDow[dow] > 0L) {
                return shiftStartByDow[dow];
            }
            dow = (dow == Calendar.SATURDAY) ? Calendar.SUNDAY : dow + 1;
        }
        return shiftStartByDow[dayOfWeek];
    }

    /** The millis past its own midnight a moment falls at. */
    static long timeOfDay(Timestamp moment) {
        return moment.getTime() - UtilDateTime.getDayStart(moment).getTime();
    }

    private static long millis(Double d) {
        return d == null ? 0L : d.longValue();
    }

    /**
     * This asset's whole working picture for one arbitrary date, including dates outside the planning horizon —
     * the past, where an ideal need date lives, or beyond the fence: {shift opening, gross capacity, machines}.
     *
     * <p>Read from the calendar itself rather than from a pattern inferred over the horizon, for two reasons.
     * A short window may contain no working day at all, leaving nothing to infer from. And a pattern drops
     * <b>exception days</b> — holidays, shutdowns — which are the calendar, not load: an ideal date differs from
     * a finite one in ignoring other orders' bookings, never in pretending the plant could have worked on a
     * holiday, in the past and the future alike. A machine pool sums its members, matching how its horizon
     * capacity is composed.</p>
     *
     * <p>Deliberately the same shape as the working week learned over the horizon, so every date calculation can
     * take the real calendar where one exists and that reading where it does not, without each caller knowing
     * which it got.</p>
     *
     * @return {shift opening millis past midnight, gross work millis, machines running at once}, or null when
     *         this asset's calendars were never resolved
     */
    long[] calendarDayOn(String fixedAssetId, long dayMillis) {
        List<String> calendars = composingCalendars.get(fixedAssetId);
        if (UtilValidate.isEmpty(calendars)) {
            return null;
        }
        long dayStart = UtilDateTime.getDayStart(new Timestamp(dayMillis)).getTime();
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(dayStart);
        int dayOfWeek = cursor.get(Calendar.DAY_OF_WEEK);

        long gross = 0L;
        long shiftStart = 0L;
        int machines = 0;
        for (String calendarId : calendars) {
            long capacity = calendarCapacityOn(calendarId, dayStart, dayOfWeek);
            gross += capacity;
            if (capacity > 0L) {
                machines++;
                // A pool's members may open at different times; the first working member's window describes when
                // the pool is running, matching how its horizon shift start is chosen.
                if (shiftStart == 0L) {
                    shiftStart = shiftStartOn(calendarId, dayStart, dayOfWeek);
                }
            }
        }
        return new long[] {shiftStart, gross, Math.max(1, machines)};
    }

    /**
     * One calendar's working picture for a day, read from that calendar alone: {shift opening millis past midnight,
     * work millis, 1}, or null when the calendar or its week is missing.
     *
     * <p>For time that books no machine: a routing step naming no machine still takes its time, walked through the
     * default calendar as the classic engine walks it, while no capacity is reserved for it.</p>
     */
    long[] calendarShiftOn(String calendarId, long dayMillis) {
        long[][] week = weekPattern(calendarId);
        if (week == null) {
            return null;
        }
        long dayStart = UtilDateTime.getDayStart(new Timestamp(dayMillis)).getTime();
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(dayStart);
        int dayOfWeek = cursor.get(Calendar.DAY_OF_WEEK);
        return new long[] {shiftStartOn(calendarId, dayStart, dayOfWeek),
            calendarCapacityOn(calendarId, dayStart, dayOfWeek), 1L};
    }

    /**
     * One calendar's shift opening on one day: as {@link #exceptionShiftStart} says on an exception day, else the
     * week's.
     */
    private long shiftStartOn(String calendarId, long dayStart, int dayOfWeek) {
        long[][] week = weekPattern(calendarId);
        if (week == null) {
            return 0L;
        }
        long[] exception = exceptionDayOn(calendarId, dayStart);
        return (exception == null) ? week[WEEK_SHIFT_START][dayOfWeek]
                : exceptionShiftStart(week[WEEK_SHIFT_START], week[WEEK_CAPACITY], dayOfWeek, exception[1]);
    }

    /** One calendar's capacity on one day: its exception day if it has one, else its weekly pattern. */
    private long calendarCapacityOn(String calendarId, long dayStart, int dayOfWeek) {
        Long exception = exceptionCapacityOn(calendarId, dayStart);
        if (exception != null) {
            return exception;
        }
        long[][] week = weekPattern(calendarId);
        return (week == null) ? 0L : week[WEEK_CAPACITY][dayOfWeek];
    }

    /**
     * A calendar's exception-day capacity for one date, or null when that date has none.
     *
     * <p>A missing capacity on an exception row means the day is closed, matching how exception days are
     * overlaid inside the horizon — so a holiday recorded with no hours reads as zero rather than as absent.</p>
     */
    private Long exceptionCapacityOn(String calendarId, long dayStart) {
        long[] exception = exceptionDayOn(calendarId, dayStart);
        return (exception == null) ? null : exception[0];
    }

    /**
     * A calendar's exception day on one date, read once per run: {capacity millis, millis past midnight it is dated
     * at}, or null when that date has none.
     */
    private long[] exceptionDayOn(String calendarId, long dayStart) {
        String key = calendarId + "|" + dayStart;
        if (exceptionDayCache.containsKey(key)) {
            return exceptionDayCache.get(key);
        }
        long[] exception = null;
        try {
            GenericValue excDay = EntityQuery.use(delegator).from("TechDataCalendarExcDay")
                    .where(EntityCondition.makeCondition("calendarId", EntityOperator.EQUALS, calendarId),
                            EntityCondition.makeCondition("exceptionDateStartTime",
                                    EntityOperator.GREATER_THAN_EQUAL_TO, new Timestamp(dayStart)),
                            EntityCondition.makeCondition("exceptionDateStartTime", EntityOperator.LESS_THAN,
                                    UtilDateTime.getNextDayStart(new Timestamp(dayStart))))
                    .cache(true).queryFirst();
            if (excDay != null) {
                BigDecimal cap = excDay.getBigDecimal("exceptionCapacity");
                exception = new long[] {cap != null ? cap.longValue() : 0L,
                    timeOfDay(excDay.getTimestamp("exceptionDateStartTime"))};
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Finite MRP: could not read exception days for calendar [" + calendarId + "]: "
                    + e.getMessage(), MODULE);
        }
        exceptionDayCache.put(key, exception);
        return exception;
    }

    /**
     * A calendar week as rows {@link #WEEK_CAPACITY} (gross millis) and {@link #WEEK_SHIFT_START} (shift opening millis
     * past midnight), each indexed by {@code Calendar.DAY_OF_WEEK}.
     *
     * @param week the {@code TechDataCalendarWeek}
     * @return the week's pattern
     */
    static long[][] weekOf(GenericValue week) {
        long[][] pattern = new long[2][8];
        for (int day = Calendar.SUNDAY; day <= Calendar.SATURDAY; day++) {
            pattern[WEEK_CAPACITY][day] = millis(week.getDouble(WEEK_DAY_NAMES[day] + "Capacity"));
            pattern[WEEK_SHIFT_START][day] = millisOfDay(week.get(WEEK_DAY_NAMES[day] + "StartTime"));
        }
        return pattern;
    }

    /**
     * A calendar's weekly pattern, read once per run: rows {@link #WEEK_CAPACITY} (gross millis) and
     * {@link #WEEK_SHIFT_START} (shift opening millis past midnight), each indexed by {@code Calendar.DAY_OF_WEEK}.
     *
     * @return the pattern, or null when the calendar or its week is missing or cannot be read
     */
    private long[][] weekPattern(String calendarId) {
        if (calendarWeekCache.containsKey(calendarId)) {
            return calendarWeekCache.get(calendarId);
        }
        long[][] pattern = null;
        try {
            GenericValue calendar = EntityQuery.use(delegator).from("TechDataCalendar")
                    .where("calendarId", calendarId).cache(true).queryOne();
            GenericValue week = (calendar == null) ? null : calendar.getRelatedOne("TechDataCalendarWeek", true);
            if (week != null) {
                pattern = weekOf(week);
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "Finite MRP: could not read the weekly pattern of calendar [" + calendarId + "]: "
                    + e.getMessage(), MODULE);
        }
        calendarWeekCache.put(calendarId, pattern);
        return pattern;
    }

    /** Shift starts for a calendar once expanded, or null when the calendar defines none. */
    long[] shiftStartsFor(String calendarId) {
        return calendarId == null ? null : calendarShiftStartCache.get(calendarId);
    }

    /**
     * The calendar an asset's working time comes from: its own, else its first member's for a machine pool, else
     * the default calendar. Null for an asset not resolved yet.
     */
    String calendarOf(String fixedAssetId) {
        List<String> calendars = composingCalendars.get(fixedAssetId);
        return UtilValidate.isEmpty(calendars) ? null : calendars.get(0);
    }

    /**
     * A calendar week's start-of-shift value as millis past midnight. The field is a {@code time}, but tolerate a
     * plain "HH:mm:ss" string too, and treat anything unreadable as midnight rather than failing the run.
     */
    private static long millisOfDay(Object startTime) {
        if (startTime == null) {
            return 0L;
        }
        try {
            if (startTime instanceof Time) {
                return ((Time) startTime).toLocalTime().toSecondOfDay() * 1000L;
            }
            String text = startTime.toString().trim();
            return text.isEmpty() ? 0L : LocalTime.parse(text).toSecondOfDay() * 1000L;
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    // ------------------------------------------------------------------
    // Asset resolution + registration
    // ------------------------------------------------------------------

    /**
     * Resolve a fixed asset to its gross capacity and register it in the ledger, once per run.
     * A machine group (asset with no own calendar but child assets) pools the sum of its members'
     * calendars. Falls back to the DEFAULT calendar. Assets that resolve no calendar stay untracked
     * (no capacity accounting), matching the "no machine => no ledger" rule.
     *
     * <p>A pool's capacity is the SUM of its members' calendars, and each member is registered as a machine in
     * its own right as well as being aliased onto the pool. Work naming the pool is placed on ONE member; work
     * naming a member uses only that member. The pool's summed bucket stays as the aggregate that requirement
     * sizing reads, so a member's booking is charged to it and cannot be sold twice.</p>
     */
    public void ensureAsset(String fixedAssetId) {
        if (fixedAssetId == null || resolvedAssets.contains(fixedAssetId)) {
            return;
        }
        resolvedAssets.add(fixedAssetId);
        try {
            GenericValue asset = EntityQuery.use(delegator).from("FixedAsset")
                    .where("fixedAssetId", fixedAssetId).cache(true).queryOne();
            if (asset != null) {
                noteLocation(asset);
            }
            // A member machine holds no capacity of its own: it draws on its pool's single timeline, so work
            // naming the machine and work naming the pool contend for the same hours instead of each booking a
            // private bucket and overselling the machine between them.
            String poolId = poolOf(asset);
            long[] gross = null;
            int machines = 1;
            int[] machinesPerDay = null;
            // The calendar whose shift start times describe this asset's working window. For a pooled machine
            // group the members may differ; the first member's window is used, which is enough to report when
            // work finishes on a day (the pooled capacity itself is already summed).
            String shiftCalendarId = null;
            List<String> composing = new ArrayList<>();
            // Collected in the pool branch below and registered after the pool itself, so the group exists
            // before it is told what it contains.
            List<String> memberIds = new ArrayList<>();
            if (asset != null && asset.getString("calendarId") != null) {
                shiftCalendarId = asset.getString("calendarId");
                gross = expandCalendar(shiftCalendarId);
                composing.add(shiftCalendarId);
            } else if (asset != null) {
                // Machine pool: an asset with no calendar of its own but member machines beneath it. Its capacity
                // is the SUM of what its members offer, because a job assigned to the pool may use all of them at
                // once. How many that is matters separately: the pooled total elapses over a single shift, not
                // over as many shifts as there are machines, so the member count is recorded as parallelism and
                // the shift window stays one machine's working day.
                machines = 0;
                for (GenericValue child : asset.getRelated("ChildFixedAsset", null, null, true)) {
                    long[] childGross = expandCalendar(child.getString("calendarId"));
                    if (childGross != null) {
                        gross = (gross == null) ? childGross.clone() : addElementwise(gross, childGross);
                        machines++;
                        memberIds.add(child.getString("fixedAssetId"));
                        // Counted per DAY as well as in total: members need not share a calendar, and dividing a
                        // day's gross by the full member count when only some of them work that day halves the
                        // pool's window and puts its close at midday.
                        if (machinesPerDay == null) {
                            machinesPerDay = new int[childGross.length];
                        }
                        for (int day = 0; day < childGross.length && day < machinesPerDay.length; day++) {
                            if (childGross[day] > 0L) {
                                machinesPerDay[day]++;
                            }
                        }
                        if (shiftCalendarId == null) {
                            shiftCalendarId = child.getString("calendarId");
                        }
                        composing.add(child.getString("calendarId"));
                    }
                }
            }
            if (gross == null) {
                shiftCalendarId = DEFAULT_CALENDAR_ID;
                gross = expandCalendar(shiftCalendarId);
                composing.clear();
                composing.add(shiftCalendarId);
            }
            if (!composing.isEmpty()) {
                composingCalendars.put(fixedAssetId, composing);
            }
            if (gross != null) {
                // Trimmed on copies: a calendar's expansion is cached and shared by every machine on it, so trimming
                // it in place moved day 0's opening to the run moment for the next machine on that calendar, which
                // then looked untouched by the elapsed hours and kept its whole first day.
                gross = gross.clone();
                long[] shiftStarts = shiftStartsFor(shiftCalendarId).clone();
                // Day 0's own machine count, not the pool's total: on a day when only some members work, the
                // rest must not shrink the window the trim measures against.
                int machinesToday = (machinesPerDay != null && machinesPerDay.length > 0)
                        ? machinesPerDay[0] : machines;
                trimElapsedPartOfFirstDay(runStart, gross, shiftStarts, machinesToday);
                ledger.registerAsset(fixedAssetId, gross, shiftStarts);
                ledger.setParallelism(fixedAssetId, machines);
                ledger.setParallelism(fixedAssetId, machinesPerDay);
                if (UtilValidate.isNotEmpty(memberIds)) {
                    // Each member becomes a machine in its own right, whether or not a routing ever names it.
                    // Work assigned to the group runs on ONE of these machines, so each needs a bucket to book it.
                    // Registered before the members are resolved, so the group already knows its membership
                    // when each member aliases itself back onto it.
                    ledger.registerMembers(fixedAssetId, memberIds);
                    for (String memberId : memberIds) {
                        ensureAsset(memberId);
                    }
                }
                if (poolId != null) {
                    // The machine keeps its own daily ceiling but draws on its pool's shared time, so work naming
                    // the machine and work naming the pool cannot each book the same hours.
                    ledger.aliasAsset(fixedAssetId, poolId);
                }
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "Finite MRP: error resolving fixed asset [" + fixedAssetId + "]: " + e.getMessage(), MODULE);
        }
    }

    /**
     * Report where this machine stands, if that is worth a planner's attention; the booking itself is unaffected.
     *
     * <p>A member of a pool with no location of its own inherits the pool's, and says nothing: the pool is resolved
     * too, and reports once for all its members.</p>
     */
    private void noteLocation(GenericValue asset) throws GenericEntityException {
        String fixedAssetId = asset.getString("fixedAssetId");
        String location = asset.getString("locatedAtFacilityId");
        if (asset.getString("calendarId") == null) {
            List<String> memberLocations = new ArrayList<>();
            for (GenericValue member : asset.getRelated("ChildFixedAsset", null, null, true)) {
                memberLocations.add(member.getString("locatedAtFacilityId"));
            }
            MrpAssetLocation.PoolLocation pool = MrpAssetLocation.poolLocation(location, memberLocations);
            if (pool.isConflicting()) {
                Set<String> locations = new LinkedHashSet<>(memberLocations);
                locations.add(location);
                locations.remove(null);
                findings.add(new Finding("ManufacturingMrpPoolLocationConflict", UtilMisc.toMap(
                        "fixedAssetId", fixedAssetId, "locations", String.join(", ", locations))));
            }
            location = pool.getFacilityId();
        }
        if (MrpAssetLocation.bookedElsewhere(location, planningFacilityId)) {
            Debug.logWarning("Finite MRP: " + planningFacilityId + " plans work on [" + fixedAssetId + "], which stands at "
                    + location + "; it is planned on its own calendar and may be over-committed", MODULE);
            findings.add(new Finding("ManufacturingMrpAssetLocatedElsewhere", UtilMisc.toMap(
                    "fixedAssetId", fixedAssetId, "locatedAtFacilityId", location, "facilityId", planningFacilityId)));
        }
    }

    /**
     * The pool a machine draws its time from, or null when it has none.
     *
     * <p>A machine belongs to a pool when its parent fixed asset carries no calendar of its own — the same shape
     * {@code TechDataServices.getTechDataCalendar} treats as a machine group. The pool is registered first, so its
     * capacity exists before any member points at it.</p>
     */
    private String poolOf(GenericValue asset) throws GenericEntityException {
        if (asset == null || asset.getString("calendarId") == null) {
            return null; // no asset, or itself a pool: it holds its own capacity
        }
        GenericValue parent = asset.getRelatedOne("ParentFixedAsset", true);
        if (parent == null || parent.getString("calendarId") != null) {
            return null; // standalone machine, or a child of a machine that is itself schedulable
        }
        String poolId = parent.getString("fixedAssetId");
        ensureAsset(poolId);
        if (!ledger.isTracked(poolId)) {
            return null; // the pool resolved no calendar, so this machine stands on its own
        }
        if (Debug.verboseOn()) {
            Debug.logVerbose("Finite MRP: fixed asset [" + asset.getString("fixedAssetId") + "] shares the capacity of"
                    + " pool [" + poolId + "], so work naming either contends for the same hours", MODULE);
        }
        return poolId;
    }

    /** Add two per-day gross arrays — a pool offers the sum of what its member machines offer. */
    private static long[] addElementwise(long[] a, long[] b) {
        long[] out = new long[Math.max(a.length, b.length)];
        for (int i = 0; i < out.length; i++) {
            out[i] = (i < a.length ? a[i] : 0L) + (i < b.length ? b[i] : 0L);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Committed load
    // ------------------------------------------------------------------

    /**
     * Read the work already committed to open/running production runs at the facility, so that once the caller
     * places it finite planning sees only remaining capacity. Uses the same status filter as material netting
     * (excludes CLOSED/COMPLETED/CANCELLED, so RUNNING is included). Each unfinished task is booked for the units
     * still to pass it, read from the good and rejected units declared on the run's operations
     * ({@link MrpRunProgress}); the run's own remaining quantity, which dates its supply, is its expected output.
     * Unstarted work anchored in the past re-anchors to now.
     *
     * @return one entry per open run, with its tasks resolved but <b>nothing debited yet</b> — placement is the
     *         caller's, since a run cannot be laid down until the runs feeding it have been
     */
    public List<CommittedRun> readOpenRuns(String facilityId) {
        List<CommittedRun> committed = new ArrayList<>();
        try {
            List<GenericValue> headers = EntityQuery.use(delegator).from("WorkEffort")
                    .where(EntityCondition.makeCondition("workEffortTypeId", EntityOperator.EQUALS, "PROD_ORDER_HEADER"),
                            EntityCondition.makeCondition("facilityId", EntityOperator.EQUALS, facilityId),
                            EntityCondition.makeCondition("currentStatusId", EntityOperator.NOT_IN, INACTIVE_PRUN_STATUSES))
                    // Runs due at the same moment are placed in this order, so the same on every database.
                    .orderBy("estimatedStartDate", "workEffortId")
                    .queryList();
            for (GenericValue header : headers) {
                List<GenericValue> tasks = EntityQuery.use(delegator).from("WorkEffort")
                        .where("workEffortParentId", header.getString("workEffortId"),
                                "workEffortTypeId", "PROD_ORDER_TASK")
                        .orderBy("priority").queryList();
                BigDecimal toProduce = header.getBigDecimal("quantityToProduce");
                BigDecimal received = header.getBigDecimal("quantityProduced");
                BigDecimal remaining = MrpRunProgress.expectedOutput(toProduce, received,
                        MrpRunProgress.rejectedUnits(tasks));
                if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                CommittedRun run = new CommittedRun(header.getString("workEffortId"),
                        producedProductId(header), remaining);
                run.estimatedStartDate = earliestStart(header, tasks);
                run.setEstimatedCompletionDate(header.getTimestamp("estimatedCompletionDate"));
                // A run genuinely turning began when it began. Kept apart from the planning date above, which
                // stays clamped to the fence start because nothing can be scheduled into the past.
                if ("PRUN_RUNNING".equals(header.getString("currentStatusId"))) {
                    run.actualStartDate = header.getTimestamp("actualStartDate");
                }
                // Tasks stay in routing order: a run's steps happen one after another, so the placement walk
                // must chain them rather than start each from its own anchor.
                //
                // OFBiz records the good and rejected units an operator declares on each operation, so each one is
                // booked only for the units still to pass it (MrpRunProgress.unitsStillToPass). The good units one
                // operation passed on wait in front of the next, which may start on them before the one ahead of it
                // finishes, as stock OFBiz lets it (MrpRunProgress.startLeadMillis).
                // The good units the operation before passed on, and its time per unit: what waits in front of the next
                // operation, and how fast the rest arrive. Before the first operation every unit is there.
                BigDecimal passedOn = header.getBigDecimal("quantityToProduce");
                long perUnitBefore = 0L;
                BigDecimal rejectedBefore = BigDecimal.ZERO;
                for (GenericValue task : tasks) {
                    BigDecimal stillToPass = MrpRunProgress.unitsStillToPass(toProduce, received, rejectedBefore,
                            task.getBigDecimal("quantityProduced"), task.getBigDecimal("quantityRejected"));
                    BigDecimal waiting = MrpRunProgress.unitsWaiting(passedOn, header.getBigDecimal("quantityProduced"),
                            task.getBigDecimal("quantityProduced"), task.getBigDecimal("quantityRejected"));
                    long perUnitOfTheOneBefore = perUnitBefore;
                    long perUnit = MrpRunProgress.zero(task.getBigDecimal("estimatedMilliSeconds")).longValue();
                    perUnitBefore = perUnit;
                    // A finished operation passed on every unit still expected; a running one what it declared good.
                    passedOn = FINISHED_TASK_STATUSES.contains(task.getString("currentStatusId"))
                            ? header.getBigDecimal("quantityToProduce")
                            : MrpRunProgress.zero(task.getBigDecimal("quantityProduced"))
                                    .max(MrpRunProgress.zero(header.getBigDecimal("quantityProduced")));
                    // Counted before any skip: a finished operation's rejects still never reach the later ones.
                    rejectedBefore = rejectedBefore.add(MrpRunProgress.zero(task.getBigDecimal("quantityRejected")));
                    // An operation already finished consumed its machine time before this run was planned, so
                    // booking it again takes hours the shop floor has back. It matters only for a run genuinely
                    // turning: nothing else has completed operations.
                    if (FINISHED_TASK_STATUSES.contains(task.getString("currentStatusId"))) {
                        continue;
                    }
                    String fixedAssetId = task.getString("fixedAssetId");
                    if (fixedAssetId == null) {
                        continue;
                    }
                    ensureAsset(fixedAssetId);
                    if (!ledger.isTracked(fixedAssetId)) {
                        continue;
                    }
                    if (stillToPass.signum() <= 0) {
                        continue; // nothing left to pass it, so not even its setup is still ahead
                    }
                    long workMillis = remainingTaskMillis(task.getBigDecimal("estimatedSetupMillis"),
                            task.getBigDecimal("actualSetupMillis"),
                            task.getBigDecimal("estimatedMilliSeconds"), stillToPass);
                    if (workMillis <= 0) {
                        continue;
                    }
                    int anchorOffset = resolveAnchorOffset(task);
                    if (anchorOffset < 0) {
                        continue; // anchored beyond the horizon; not trackable
                    }
                    run.tasks.add(new CommittedTask(fixedAssetId, workMillis, anchorOffset,
                            companionsOf(task, fixedAssetId), MrpRunProgress.startLeadMillis(workMillis, perUnit,
                                    stillToPass, waiting, perUnitOfTheOneBefore)));
                }
                readComponentNeeds(run);
                committed.add(run);
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "Finite MRP: error seeding committed load for facility [" + facilityId + "]: "
                    + e.getMessage(), MODULE);
        }
        return committed;
    }

    /**
     * Machine time an open run's task still needs: its per-unit time over the units still to pass it, plus its
     * setup only if the operation has not already been set up.
     *
     * <p>{@code ProductionRun.getEstimatedTaskTime} always adds the setup, which is right for an operation not yet
     * set up and wrong for one that has been: the machine was set up when the operation began, possibly days ago,
     * and charging it again books time the floor will not spend. The per-unit term is over the units still to pass
     * this operation, so an operation three-quarters done books a quarter of its work.</p>
     *
     * <p>Setup is dropped only on RECORDED evidence - a populated {@code actualSetupMillis} - never on status: a
     * run can be moved to {@code PRUN_RUNNING} before anything is set up, with the setup still entirely ahead of
     * the job. OFBiz writes {@code actualSetupMillis} when a task completes, or when an operator records it, so
     * its absence means nobody has said the machine is set up. Same principle as {@link #readComponentNeeds}:
     * trust what was recorded, infer nothing.</p>
     *
     * <p>Computed from the task's own fields rather than through that helper, as {@code buildTaskLoads} in the
     * planner already does. The trade-off is that the helper's optional custom estimate service is bypassed;
     * a deployment relying on one would need this to call through it and subtract the setup instead.</p>
     */
    static long remainingTaskMillis(BigDecimal setupMillis, BigDecimal actualSetupMillis,
            BigDecimal perUnitMillis, BigDecimal unitsToPass) {
        boolean alreadySetUp = actualSetupMillis != null && actualSetupMillis.compareTo(BigDecimal.ZERO) > 0;
        BigDecimal total = (alreadySetUp || setupMillis == null) ? BigDecimal.ZERO : setupMillis;
        if (perUnitMillis != null && unitsToPass != null) {
            total = total.add(perUnitMillis.multiply(unitsToPass));
        }
        return Math.max(0L, total.longValue());
    }

    /**
     * What a run still has to draw from stock: each component's estimated need less what has already been
     * issued to the task consuming it. Fully-issued components are omitted — that stock has already left
     * inventory and must not be claimed a second time.
     *
     * <p><b>Deliberately ignores task status</b>, unlike the capacity side, which skips operations already
     * completed. The two are not inconsistent: a finished operation's machine time was certainly spent, but its
     * material may never have been recorded as issued. Issuance is the only evidence that stock actually left
     * inventory, so it is the only thing netted here — nothing is inferred from how much the run has produced,
     * since such a guess can under-demand and stall the run.</p>
     *
     * <p>The consequence is conservative and worth knowing: with issuance unrecorded, the plan raises demand for
     * components that are already on the shop floor. Recording the issue is what makes the figure exact; the
     * engine will not pretend to know.</p>
     */
    private void readComponentNeeds(CommittedRun run) throws GenericEntityException {
        // Not date-filtered: WorkEffortAndGoods aliases only productId, type, status and estimatedQuantity from
        // WorkEffortGoodStandard, so its effective dates are not reachable through the view. WEGS_CREATED is what
        // the classic engine leans on for the same purpose - a component no longer wanted has its status changed.
        for (GenericValue need : EntityQuery.use(delegator).from("WorkEffortAndGoods")
                .where("workEffortParentId", run.getWorkEffortId(),
                        "workEffortGoodStdTypeId", "PRUNT_PROD_NEEDED", "statusId", "WEGS_CREATED")
                .queryList()) {
            String productId = need.getString("productId");
            BigDecimal estimated = need.getBigDecimal("estimatedQuantity");
            if (UtilValidate.isEmpty(productId) || UtilValidate.isEmpty(estimated)
                    || estimated.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal issued = BigDecimal.ZERO;
            for (GenericValue assign : EntityQuery.use(delegator).from("WorkEffortAndInventoryAssign")
                    .where("workEffortId", need.getString("workEffortId"), "productId", productId).queryList()) {
                issued = issued.add(Objects.requireNonNullElse(assign.getBigDecimal("quantity"), BigDecimal.ZERO));
            }
            BigDecimal outstanding = estimated.subtract(issued);
            if (outstanding.compareTo(BigDecimal.ZERO) > 0) {
                run.componentNeeds.merge(productId, outstanding, BigDecimal::add);
            }
        }
    }

    /**
     * The product an open run delivers, read from its {@code PRUN_PROD_DELIV} good standard — the same row the
     * classic engine takes its {@code MANUF_ORDER_RECP} supply from, and read the same way it reads it.
     *
     * <p>Deliberately NOT date-filtered. A run scheduled to start in the future carries an output row effective
     * from that future date, so filtering as of now would hide its output while its components are still read
     * (that query cannot be date-filtered), and the plan would pull parts for a run that delivers nothing.
     * {@code WEGS_CREATED} is what marks the row live, exactly as in the classic engine.</p>
     */
    private String producedProductId(GenericValue header) throws GenericEntityException {
        GenericValue delivered = EntityQuery.use(delegator).from("WorkEffortGoodStandard")
                .where("workEffortId", header.getString("workEffortId"),
                        "workEffortGoodStdTypeId", "PRUN_PROD_DELIV", "statusId", "WEGS_CREATED")
                .queryFirst();
        return delivered != null ? delivered.getString("productId") : null;
    }

    /**
     * When the run is due to begin: the earliest start its tasks carry, falling back to the header's own
     * estimate. This is the moment its components must be on hand, which is what makes them demand.
     *
     * <p>Never earlier than the run start. A start date that has already passed says the run is overdue, not
     * that its parts were needed in the past — planning can only pick it up from the beginning of the fence and
     * move forward, which is where the placement anchors it too.</p>
     */
    private Timestamp earliestStart(GenericValue header, List<GenericValue> tasks) {
        Timestamp earliest = null;
        for (GenericValue task : tasks) {
            Timestamp start = startOf(task);
            if (start != null && (earliest == null || start.before(earliest))) {
                earliest = start;
            }
        }
        if (earliest == null) {
            earliest = startOf(header);
        }
        return (earliest == null || earliest.before(runStart)) ? runStart : earliest;
    }

    /** When a run or task actually started, else when it is estimated to; null when it carries neither. */
    private static Timestamp startOf(GenericValue workEffort) {
        Timestamp actual = workEffort.getTimestamp("actualStartDate");
        return actual != null ? actual : workEffort.getTimestamp("estimatedStartDate");
    }

    /**
     * Day offset a committed task's remaining work should start occupying capacity from.
     * Started tasks and past-anchored unstarted tasks occupy the machine from now (offset 0);
     * future-anchored tasks from their estimated start; beyond the horizon returns -1 (skip).
     */
    private int resolveAnchorOffset(GenericValue task) {
        Timestamp anchor = startOf(task);
        if (anchor == null || anchor.before(runStart)) {
            return 0;
        }
        return ledger.dayOffset(anchor.getTime());
    }

    /**
     * Fill working-day buckets forward from startOffset, consuming up to each day's remaining capacity.
     *
     * <p>On the first day only the free time from {@code fromOffset} on is taken: a step of an open run cannot begin
     * before the step ahead of it finished. A machine group keeps counting its day as a whole, since its bookings
     * record how much of a day is used but not when.</p>
     *
     * @param fromOffset the work offset on the first day the work may not start before; 0 for the whole day
     * @return the debits made, in the order they were placed, so the caller can read back where this work
     *         actually landed — committed runs stack behind one another in the ledger, and their real finish
     *         moment is the end of the last bucket they occupy, not their stored estimate
     */
    List<MrpCapacityLedger.Allocation> debitForwardFill(String assetKey, int startOffset, long fromOffset,
            long workMillis) {
        List<MrpCapacityLedger.Allocation> placed = new ArrayList<>();
        long remaining = workMillis;
        int d = startOffset;
        if (fromOffset > 0L && d >= 0 && d < horizonDays && ledger.membersOf(assetKey).contains(assetKey)) {
            for (long[] free : ledger.freeRanges(assetKey, d, fromOffset, Long.MAX_VALUE)) {
                long take = Math.min(free[1] - free[0], remaining);
                if (take <= 0L) {
                    break;
                }
                placed.add(ledger.debitRange(assetKey, d, free[0], free[0] + take));
                remaining -= take;
            }
            d++;
        }
        while (remaining > 0 && d < horizonDays) {
            long usable = ledger.usable(assetKey, d);
            if (usable > 0) {
                long take = Math.min(usable, remaining);
                placed.add(ledger.debit(assetKey, d, take));
                remaining -= take;
            }
            d++;
        }
        return placed;
    }

    /**
     * One open production run, as it was actually placed in the capacity ledger.
     *
     * <p>Its output is firm supply, but only from the moment the run really finishes — which is where its work
     * came to rest after stacking behind everything already committed ahead of it, not the estimate stored on
     * the header. Its components are firm demand, needed when the consuming task is due to start.</p>
     */
    public static final class CommittedRun {
        private final String workEffortId;
        private final String productId;
        private final BigDecimal remainingQuantity;
        private final List<CommittedTask> tasks = new ArrayList<>();
        private final Map<String, BigDecimal> componentNeeds = new LinkedHashMap<>();
        private final List<MrpCapacityLedger.Allocation> allocations = new ArrayList<>();
        private Timestamp estimatedStartDate;
        /** Set only for a run already turning on the floor; reporting only, never planned against. */
        private Timestamp actualStartDate;
        /**
         * The finish recorded on the run's own header. Used only when the run books no machine time — every
         * capacity-bearing step already finished — so there is no booking to read a completion off, yet the run
         * still owes output that must be credited as supply.
         */
        private Timestamp estimatedCompletionDate;

        /** This run's capacity-bearing steps, in routing order. */
        public List<CommittedTask> getTasks() {
            return tasks;
        }

        /**
         * What this run still has to draw from stock, per component: its estimated need less what has already
         * been issued to it. The run cannot start before these can be on hand, and they are demand in their own
         * right — a run on the floor has first call on its parts.
         */
        public Map<String, BigDecimal> getComponentNeeds() {
            return componentNeeds;
        }

        /** The finish stored on the run's header, or null when it carries none. */
        public Timestamp getEstimatedCompletionDate() {
            return estimatedCompletionDate;
        }

        void setEstimatedCompletionDate(Timestamp estimated) {
            this.estimatedCompletionDate = estimated;
        }

        /** The machine whose calendar governs the run's dates: its first capacity-bearing step. */
        public String primaryFixedAssetId() {
            return tasks.isEmpty() ? null : tasks.get(0).getFixedAssetId();
        }

        /** Record where this run's work was finally laid down. */
        void placed(List<MrpCapacityLedger.Allocation> placed) {
            allocations.addAll(placed);
        }

        CommittedRun(String workEffortId, String productId, BigDecimal remainingQuantity) {
            this.workEffortId = workEffortId;
            this.productId = productId;
            this.remainingQuantity = remainingQuantity;
        }

        public String getWorkEffortId() {
            return workEffortId;
        }

        /** The product this run delivers, or null when it declares no output. */
        public String getProductId() {
            return productId;
        }

        /** Still to be produced: the quantity ordered less what has already been reported complete. */
        public BigDecimal getRemainingQuantity() {
            return remainingQuantity;
        }

        /** Every capacity bucket this run's remaining work occupies; empty when none of it is trackable. */
        public List<MrpCapacityLedger.Allocation> getAllocations() {
            return allocations;
        }

        /** When the run is due to begin — the date its components have to be on hand. */
        public Timestamp getEstimatedStartDate() {
            return estimatedStartDate;
        }

        /**
         * When a run genuinely turning on the floor actually began, or null for one not yet started.
         *
         * <p>Reporting only. {@link #getEstimatedStartDate()} stays clamped to the fence start and remains what
         * the plan is built on, because nothing can be scheduled into the past — but a run in progress did start
         * when it started, and saying so reads as "began Monday, resumes Friday" instead of implying it has not
         * begun at all.</p>
         */
        public Timestamp getActualStartDate() {
            return actualStartDate;
        }
    }

    /**
     * The resources an open run's task holds besides its machine: its WorkEffortFixedAssetAssign rows in force other
     * than the machine and the machine's members, as the shop floor or the plan assigned them; with no such row, the
     * simultaneous resources of its machine on the routing task it was made from (WORK_EFF_TEMPLATE).
     */
    private List<String> companionsOf(GenericValue runTask, String machineId) throws GenericEntityException {
        List<String> machines = ledger.membersOf(machineId);
        List<String> companions = new ArrayList<>();
        List<GenericValue> assigned = EntityQuery.use(delegator).from("WorkEffortFixedAssetAssign")
                .where("workEffortId", runTask.getString("workEffortId")).filterByDate().queryList();
        for (GenericValue assignment : assigned) {
            String id = assignment.getString("fixedAssetId");
            if (!id.equals(machineId) && !machines.contains(id) && !companions.contains(id)) {
                companions.add(id);
            }
        }
        if (UtilValidate.isNotEmpty(assigned)) {
            return companions;
        }
        GenericValue template = EntityQuery.use(delegator).from("WorkEffortAssoc")
                .where("workEffortIdTo", runTask.getString("workEffortId"), "workEffortAssocTypeId",
                        "WORK_EFF_TEMPLATE").filterByDate().queryFirst();
        if (template == null) {
            return companions;
        }
        for (GenericValue row : EntityQuery.use(delegator).from("WorkEffortFixedAssetAssoc")
                .where("workEffortId", template.getString("workEffortIdFrom"), "fixedAssetId", machineId,
                        "fixedAssetAssocTypeId", MrpTaskResources.SIMULTANEOUS).filterByDate().queryList()) {
            companions.add(row.getString("fixedAssetIdTo"));
        }
        return companions;
    }

    /** One capacity-bearing step of an open run: which machine, how much work is left, and its own anchor. */
    public static final class CommittedTask {
        private final String fixedAssetId;
        private final long workMillis;
        private final int anchorOffset;
        private final List<String> companions;
        private final long startLeadMillis;

        private CommittedTask(String fixedAssetId, long workMillis, int anchorOffset, List<String> companions,
                long startLeadMillis) {
            this.fixedAssetId = fixedAssetId;
            this.workMillis = workMillis;
            this.anchorOffset = anchorOffset;
            this.companions = companions;
            this.startLeadMillis = startLeadMillis;
        }

        /**
         * How long before the step ahead of it finishes this step may start, on the units already waiting in front of
         * it: 0 when nothing waits, {@link Long#MAX_VALUE} when every unit it needs is already there.
         */
        public long getStartLeadMillis() {
            return startLeadMillis;
        }

        /** The resources this step holds together with its machine for the whole of its work. */
        public List<String> getCompanions() {
            return companions;
        }

        public String getFixedAssetId() {
            return fixedAssetId;
        }

        /** Machine time this step still needs for the run's remaining quantity. */
        public long getWorkMillis() {
            return workMillis;
        }

        /** The day this step is anchored to: its own start if in the future, otherwise the run's start day. */
        public int getAnchorOffset() {
            return anchorOffset;
        }
    }

    /** Something resolving a machine found for the planner: a label, and the values it names. */
    public static final class Finding {
        private final String labelKey;
        private final Map<String, Object> arguments;

        private Finding(String labelKey, Map<String, Object> arguments) {
            this.labelKey = labelKey;
            this.arguments = arguments;
        }

        /** The {@code ManufacturingUiLabels} key that phrases this finding. */
        public String getLabelKey() {
            return labelKey;
        }

        /** The values the label names. */
        public Map<String, Object> getArguments() {
            return arguments;
        }
    }
}
