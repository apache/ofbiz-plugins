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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Calendar;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for the pure calendar-expansion helpers in {@link MrpCapacityBuilder}
 * ({@code expandWeek}, {@code exceptionShiftStart}). No OFBiz container required.
 */
public class MrpCapacityBuilderTests {

    private static final long EIGHT_H = MrpCapacityLedger.MILLIS_PER_WORK_DAY;

    /** Build a day-of-week capacity array (index by Calendar constant): Mon-Fri = 8h, weekend = 0. */
    private static long[] weekdays8h() {
        long[] cap = new long[8];
        cap[Calendar.MONDAY] = EIGHT_H;
        cap[Calendar.TUESDAY] = EIGHT_H;
        cap[Calendar.WEDNESDAY] = EIGHT_H;
        cap[Calendar.THURSDAY] = EIGHT_H;
        cap[Calendar.FRIDAY] = EIGHT_H;
        // SATURDAY, SUNDAY remain 0
        return cap;
    }

    /**
     * Day 0 carries only the shift time still ahead of the run, and its opening moves to the run itself.
     *
     * <p>Day 0 used to be credited its whole day-of-week capacity whatever the hour the plan was produced, so a
     * run at 16:46 believed a machine working 08:30-16:30 still had eight hours that day and rendered work into a
     * shift that had already closed. The opening has to move as well as the size shrinking: the calendar
     * arithmetic derives the shift CLOSE as opening plus gross, so trimming alone would put the close at 10:00
     * for a 15:00 run and roll every later moment to the next day.</p>
     */
    @Test
    public void firstDayKeepsOnlyTheShiftTimeStillAheadOfTheRun() {
        long shiftOpens = 8L * 60L * 60L * 1000L + 30L * 60L * 1000L; // 08:30
        long threeHours = 3L * 60L * 60L * 1000L;

        // Run at 15:00, shift 08:30-16:30: an hour and a half left, opening moved to 15:00.
        long[] gross = {EIGHT_H, EIGHT_H};
        long[] shiftStarts = {shiftOpens, shiftOpens};
        MrpCapacityBuilder.trimElapsedPartOfFirstDay(atHour(15), gross, shiftStarts, 1);
        assertEquals(90L * 60L * 1000L, gross[0], "only the rest of the shift is still available");
        assertEquals(15L * 60L * 60L * 1000L, shiftStarts[0], "and the day opens when the run starts");
        assertEquals(EIGHT_H, gross[1], "later days are untouched");

        // Run after the shift has closed: nothing left today.
        long[] closed = {EIGHT_H, EIGHT_H};
        long[] closedStarts = {shiftOpens, shiftOpens};
        MrpCapacityBuilder.trimElapsedPartOfFirstDay(atHour(17), closed, closedStarts, 1);
        assertEquals(0L, closed[0], "a run after the shift closes leaves no capacity that day");

        // Run before the shift opens: the whole day is still ahead of it.
        long[] early = {EIGHT_H, EIGHT_H};
        long[] earlyStarts = {shiftOpens, shiftOpens};
        MrpCapacityBuilder.trimElapsedPartOfFirstDay(atHour(6), early, earlyStarts, 1);
        assertEquals(EIGHT_H, early[0], "a run before the shift opens keeps the full day");
        assertEquals(shiftOpens, earlyStarts[0], "and the opening is unchanged");
        assertTrue(threeHours < EIGHT_H, "three hours is less than a shift, so the fixture is sane");

        // A pool of two offers 16h of WORK across one 8h shift, so its close is opening + gross/machines. Reading
        // gross as clock made the close look like 00:30 the next morning: the trim barely bit, and the day went on
        // offering hours that were already gone.
        long[] pooled = {2L * EIGHT_H, 2L * EIGHT_H};
        long[] pooledStarts = {shiftOpens, shiftOpens};
        MrpCapacityBuilder.trimElapsedPartOfFirstDay(atHour(15), pooled, pooledStarts, 2);
        assertEquals(2L * 90L * 60L * 1000L, pooled[0],
                "a pool keeps twice the clock time left, because two machines consume it");
        assertEquals(15L * 60L * 60L * 1000L, pooledStarts[0],
                "and its day opens when the run starts, like any other asset");
    }

    /**
     * An open run books only the work it has left: its per-unit time over the remaining quantity, plus setup only
     * where the operation has not already been set up.
     *
     * <p>Setup is dropped only on RECORDED evidence — a populated {@code actualSetupMillis} — never on status.
     * Moving a run to {@code PRUN_RUNNING} without issuing or producing anything silently released the setup and
     * pulled every later date fifteen minutes earlier, while on the floor the setup was still entirely ahead of
     * the job. A status is an intention; recorded setup time is a fact.</p>
     */
    @Test
    public void setupIsChargedUntilTheFloorRecordsThatItWasDone() {
        long perUnit = 60L * 1000L; // a minute each
        long setup = 30L * 60L * 1000L; // half an hour to set up
        BigDecimal remaining = new BigDecimal("10");

        assertEquals(setup + 10L * perUnit, MrpCapacityBuilder.remainingTaskMillis(BigDecimal.valueOf(setup), null,
                        BigDecimal.valueOf(perUnit), remaining),
                "with no recorded setup the machine still has to be set up");

        assertEquals(setup + 10L * perUnit, MrpCapacityBuilder.remainingTaskMillis(BigDecimal.valueOf(setup),
                        BigDecimal.ZERO, BigDecimal.valueOf(perUnit), remaining),
                "a recorded setup of zero is not evidence either");

        assertEquals(10L * perUnit,
                MrpCapacityBuilder.remainingTaskMillis(BigDecimal.valueOf(setup), BigDecimal.valueOf(setup),
                        BigDecimal.valueOf(perUnit), remaining),
                "once setup is recorded, only the units left are charged");

        assertEquals(0L,
                MrpCapacityBuilder.remainingTaskMillis(null, null, null, remaining),
                "a step with neither setup nor run time consumes nothing");
    }

    /** A timestamp at the given hour of a fixed date, in the running JVM's zone (which the trim also uses). */
    private static Timestamp atHour(int hourOfDay) {
        Calendar cal = Calendar.getInstance();
        cal.clear();
        cal.set(2026, Calendar.JUNE, 1, hourOfDay, 0, 0);
        return new Timestamp(cal.getTimeInMillis());
    }

    /** Mon-Fri openings at 08:30, weekend none, indexed by Calendar constant. */
    private static long[] weekdayOpenings() {
        long[] start = new long[8];
        for (int day = Calendar.MONDAY; day <= Calendar.FRIDAY; day++) {
            start[day] = (8L * 60L + 30L) * 60L * 1000L;
        }
        return start;
    }

    @Test
    public void exceptionDayOpensAtTheTimeItIsDatedAt() {
        long oneAfternoon = 13L * 60L * 60L * 1000L;
        assertEquals(oneAfternoon, MrpCapacityBuilder.exceptionShiftStart(weekdayOpenings(), weekdays8h(),
                Calendar.SATURDAY, oneAfternoon));
        assertEquals(oneAfternoon, MrpCapacityBuilder.exceptionShiftStart(weekdayOpenings(), weekdays8h(),
                Calendar.TUESDAY, oneAfternoon));
    }

    @Test
    public void exceptionDayDatedWithoutTimeOpensWithTheWeek() {
        assertEquals(weekdayOpenings()[Calendar.TUESDAY], MrpCapacityBuilder.exceptionShiftStart(weekdayOpenings(),
                weekdays8h(), Calendar.TUESDAY, 0L));
    }

    @Test
    public void closedDayOvertimeWithoutTimeOpensLikeTheNextWorkingDay() {
        // A Saturday the week leaves closed opens when Monday does, not at midnight.
        assertEquals(weekdayOpenings()[Calendar.MONDAY], MrpCapacityBuilder.exceptionShiftStart(weekdayOpenings(),
                weekdays8h(), Calendar.SATURDAY, 0L));
        assertEquals(0L, MrpCapacityBuilder.exceptionShiftStart(new long[8], new long[8], Calendar.SATURDAY, 0L));
    }

    @Test
    public void expandFromMondayGivesWeekendZeros() {
        // 14 days starting Monday -> offsets 5,6 (Sat,Sun) and 12,13 (Sat,Sun) are zero.
        long[] gross = MrpCapacityBuilder.expandWeek(Calendar.MONDAY, 14, weekdays8h());
        long[] expected = {
            EIGHT_H, EIGHT_H, EIGHT_H, EIGHT_H, EIGHT_H, 0L, 0L,
            EIGHT_H, EIGHT_H, EIGHT_H, EIGHT_H, EIGHT_H, 0L, 0L,
        };
        assertArrayEquals(expected, gross);
    }

    @Test
    public void expandFromSaturdayStartsWithTwoZeroDays() {
        long[] gross = MrpCapacityBuilder.expandWeek(Calendar.SATURDAY, 7, weekdays8h());
        long[] expected = {0L, 0L, EIGHT_H, EIGHT_H, EIGHT_H, EIGHT_H, EIGHT_H}; // Sat, Sun, Mon..Fri
        assertArrayEquals(expected, gross);
    }

    @Test
    public void expandRespectsHorizonLength() {
        long[] gross = MrpCapacityBuilder.expandWeek(Calendar.MONDAY, 3, weekdays8h());
        assertEquals(3, gross.length);
        assertArrayEquals(new long[] {EIGHT_H, EIGHT_H, EIGHT_H}, gross);
    }

}
