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
import java.sql.Timestamp;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongFunction;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;

/**
 * Moves forward through the working time of a calendar, as stock {@code TechDataServices.addForward} does, for the
 * machine, supplier and shipping calendars the Constrained run walks.
 *
 * <p>Stock {@code addForward} takes an exception day's hours, but its start time only from the week. On an exception
 * day that falls on a weekday the week leaves closed, such as Saturday overtime on a machine working Monday to
 * Friday, it has no start time and fails with a {@code NullPointerException}, which ends the run. Here such a day
 * opens as {@link MrpCapacityBuilder#exceptionShiftStart} says, the same opening the Constrained run's capacity
 * uses, so the dates read from a calendar and the machine time booked on it agree.</p>
 *
 * <p>An exception day with no capacity is a closed day, as the Constrained run's capacity reads it. A calendar with
 * no working time in the next ten years cannot be walked, where stock would loop for ever: its time is then counted
 * as plain time, as when there is no calendar at all.</p>
 */
final class MrpCalendarWalk {

    private static final String MODULE = MrpCalendarWalk.class.getName();
    /** How far ahead a working day is looked for before the calendar is given up as never working. */
    static final int MAX_DAYS = 3660;

    private MrpCalendarWalk() {
    }

    /**
     * The moment {@code amount} of the calendar's working time after {@code dateFrom}. Starting outside working
     * time, the time starts at the next opening.
     *
     * @param techDataCalendar the {@code TechDataCalendar} walked
     * @param dateFrom the moment to start from
     * @param amount the working time to move forward, in milliseconds
     * @return the moment reached
     */
    static Timestamp addForward(GenericValue techDataCalendar, Timestamp dateFrom, long amount) {
        long[][] week;
        Map<Long, long[]> exceptions;
        try {
            GenericValue calendarWeek = techDataCalendar.getRelatedOne("TechDataCalendarWeek", true);
            week = (calendarWeek == null) ? new long[2][8] : MrpCapacityBuilder.weekOf(calendarWeek);
            exceptions = exceptionDays(techDataCalendar.getRelated("TechDataCalendarExcDay", null, null, true));
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not read calendar " + techDataCalendar.getString("calendarId")
                    + "; its time is counted as plain time", MODULE);
            return new Timestamp(dateFrom.getTime() + amount);
        }
        return new Timestamp(forward(dayOf(week, exceptions), dateFrom.getTime(), amount));
    }

    /**
     * A calendar's exception days by the start of their day: {capacity millis, millis past midnight it is dated at}.
     *
     * @param excDays the calendar's {@code TechDataCalendarExcDay} rows
     * @return the exception days, keyed by the start of their day
     */
    static Map<Long, long[]> exceptionDays(List<GenericValue> excDays) {
        Map<Long, long[]> days = new HashMap<>();
        for (GenericValue excDay : excDays) {
            Timestamp dated = excDay.getTimestamp("exceptionDateStartTime");
            if (dated != null) {
                BigDecimal capacity = excDay.getBigDecimal("exceptionCapacity");
                long capacityMillis = capacity == null ? 0L : capacity.longValue();
                days.put(UtilDateTime.getDayStart(dated).getTime(), new long[] {capacityMillis, MrpCapacityBuilder.timeOfDay(dated)});
            }
        }
        return days;
    }

    /**
     * One day of a calendar: {shift opening millis past midnight, work millis}, from its exception day when it has
     * one, else from its week.
     *
     * @param week the week, as {@link MrpCapacityBuilder#weekOf} reads it
     * @param exceptions the exception days, as {@link #exceptionDays} reads them
     * @return the day, given the start of the day
     */
    static LongFunction<long[]> dayOf(long[][] week, Map<Long, long[]> exceptions) {
        long[] openings = week[MrpCapacityBuilder.WEEK_SHIFT_START];
        long[] capacities = week[MrpCapacityBuilder.WEEK_CAPACITY];
        return dayStart -> {
            Calendar day = Calendar.getInstance();
            day.setTimeInMillis(dayStart);
            int dayOfWeek = day.get(Calendar.DAY_OF_WEEK);
            long[] exception = exceptions.get(dayStart);
            if (exception == null) {
                return new long[] {openings[dayOfWeek], capacities[dayOfWeek]};
            }
            long opening = MrpCapacityBuilder.exceptionShiftStart(openings, capacities, dayOfWeek, exception[1]);
            return new long[] {opening, exception[0]};
        };
    }

    /**
     * The moment {@code amount} of working time after {@code from}, the days read through {@code dayOf}. A day's
     * working time runs from its opening for its capacity; time before the opening waits for it, and time after the
     * close goes to the next working day.
     *
     * @param dayOf the day, as {@link #dayOf} gives it, for the start of the day
     * @param from the moment to start from, in epoch millis
     * @param amount the working time to move forward, in milliseconds
     * @return the moment reached, in epoch millis
     */
    static long forward(LongFunction<long[]> dayOf, long from, long amount) {
        if (amount <= 0L) {
            return from;
        }
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(UtilDateTime.getDayStart(new Timestamp(from)).getTime());
        long left = amount;
        for (int d = 0; d < MAX_DAYS; d++) {
            long dayStart = cursor.getTimeInMillis();
            long[] day = dayOf.apply(dayStart);
            if (day[1] > 0L) {
                long open = dayStart + day[0];
                long begin = Math.max(open, from);
                long available = Math.max(0L, open + day[1] - begin);
                if (left <= available) {
                    return begin + left;
                }
                left -= available;
            }
            cursor.add(Calendar.DAY_OF_MONTH, 1);
        }
        return from + amount;
    }
}
