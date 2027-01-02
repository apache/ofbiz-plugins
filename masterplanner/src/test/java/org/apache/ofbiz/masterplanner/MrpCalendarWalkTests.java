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

import java.sql.Timestamp;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpCalendarWalk}, the forward walk through a calendar's working time. No OFBiz container
 * required.
 */
public final class MrpCalendarWalkTests {

    private static final long HOUR = 60L * 60L * 1000L;
    private static final long EIGHT_HOURS = 8L * HOUR;
    private static final long EIGHT_THIRTY = 8L * HOUR + 30L * 60L * 1000L;

    /** A week working Monday to Friday, eight hours from 08:30, closed at the weekend. */
    private static long[][] weekdays() {
        long[][] week = new long[2][8];
        for (int day = Calendar.MONDAY; day <= Calendar.FRIDAY; day++) {
            week[MrpCapacityBuilder.WEEK_CAPACITY][day] = EIGHT_HOURS;
            week[MrpCapacityBuilder.WEEK_SHIFT_START][day] = EIGHT_THIRTY;
        }
        return week;
    }

    /** The moment at a time of day on a date of December 2026. */
    private static long at(int dayOfMonth, long timeOfDay) {
        Calendar day = Calendar.getInstance();
        day.clear();
        day.set(2026, Calendar.DECEMBER, dayOfMonth);
        return day.getTimeInMillis() + timeOfDay;
    }

    private static long walk(Map<Long, long[]> exceptions, long from, long amount) {
        return MrpCalendarWalk.forward(MrpCalendarWalk.dayOf(weekdays(), exceptions), from, amount);
    }

    @Test
    public void timeInsideAShiftRunsOnToTheNextWorkingDay() {
        // Friday 18 December, 14:30: two hours left that day, the other two on Monday 21 December from 08:30.
        assertEquals(at(21, EIGHT_THIRTY + 2L * HOUR), walk(Map.of(), at(18, 14L * HOUR + 30L * 60L * 1000L), 4L * HOUR));
    }

    @Test
    public void timeBeforeTheShiftWaitsForItsOpening() {
        assertEquals(at(21, EIGHT_THIRTY + HOUR), walk(Map.of(), at(21, 6L * HOUR), HOUR));
    }

    @Test
    public void timeAfterTheCloseStartsOnTheNextWorkingDay() {
        assertEquals(at(21, EIGHT_THIRTY + HOUR), walk(Map.of(), at(18, 20L * HOUR), HOUR));
    }

    @Test
    public void saturdayOvertimeDatedAtATimeOpensThen() {
        // Saturday 26 December, which the week leaves closed, has ten hours of overtime from 07:00.
        Map<Long, long[]> overtime = new HashMap<>();
        overtime.put(at(26, 0L), new long[] {10L * HOUR, 7L * HOUR});
        assertEquals(at(26, 7L * HOUR + 3L * HOUR), walk(overtime, at(25, 20L * HOUR), 3L * HOUR));
    }

    @Test
    public void saturdayOvertimeDatedByDateAloneOpensLikeTheNextWorkingDay() {
        Map<Long, long[]> overtime = new HashMap<>();
        overtime.put(at(26, 0L), new long[] {10L * HOUR, 0L});
        assertEquals(at(26, EIGHT_THIRTY + 3L * HOUR), walk(overtime, at(25, 20L * HOUR), 3L * HOUR));
    }

    @Test
    public void anExceptionDayWithNoHoursIsClosed() {
        // Thursday 24 December is a holiday, so the hour goes to Friday 25 December.
        Map<Long, long[]> holiday = new HashMap<>();
        holiday.put(at(24, 0L), new long[] {0L, 0L});
        assertEquals(at(25, EIGHT_THIRTY + HOUR), walk(holiday, at(23, 20L * HOUR), HOUR));
    }

    @Test
    public void aCalendarThatNeverWorksCountsPlainTime() {
        long from = at(21, 0L);
        assertEquals(from + HOUR, MrpCalendarWalk.forward(day -> new long[] {0L, 0L}, from, HOUR));
    }

    @Test
    public void noTimeLeavesTheMoment() {
        long from = new Timestamp(at(26, 3L * HOUR)).getTime();
        assertEquals(from, walk(Map.of(), from, 0L));
    }
}
