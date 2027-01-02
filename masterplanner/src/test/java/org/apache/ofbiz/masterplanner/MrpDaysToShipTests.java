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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.sql.Timestamp;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpDaysToShip}: which calendar a facility's days to ship are counted in, and how they are
 * counted, in both MRP modes.
 *
 * <p>Decision 2026-10-14 (A): without a SHIPPING calendar at the facility, days to ship are counted as stock OFBiz's
 * MRP counts them, eight working hours a day through the calendar of the routing task the time is added to for a
 * made product, and through the SUPPLIER calendar for a bought one. A bought product falls back to the DEFAULT
 * calendar when there is no SUPPLIER calendar, and to calendar days when there is neither. Before this, the
 * Constrained mode counted calendar days and the classic mode walked the DEFAULT calendar.</p>
 *
 * <p>A calendar here is a {@link Week} of working days and the walk moves whole working days, keeping the time of
 * day, as OFBiz's own walk does through an eight-hour shift.</p>
 */
public final class MrpDaysToShipTests {

    /** Monday to Friday. */
    private static final Week WEEKDAYS = new Week("WEEKDAYS", Calendar.MONDAY, Calendar.TUESDAY,
            Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY);
    /** The calendar of a routing task's machine, Monday to Saturday. */
    private static final Week TASK = new Week("TASK", Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
            Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY);
    /** A facility's SHIPPING calendar, every day but Sunday. */
    private static final Week SHIPPING = new Week("SHIPPING", Calendar.MONDAY, Calendar.TUESDAY,
            Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY);

    private final Map<String, Week> calendars = new HashMap<>();
    private TimeZone originalZone;

    @BeforeEach
    public void setUp() {
        originalZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        calendars.put(MrpDaysToShip.SUPPLIER, new Week(MrpDaysToShip.SUPPLIER, Calendar.MONDAY, Calendar.TUESDAY,
                Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY));
        calendars.put(MrpDaysToShip.DEFAULT, new Week(MrpDaysToShip.DEFAULT, Calendar.MONDAY, Calendar.TUESDAY,
                Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY));
    }

    @AfterEach
    public void tearDown() {
        TimeZone.setDefault(originalZone);
    }

    /** A made product ships from its routing task's calendar: one day before a Monday is the Saturday it works. */
    @Test
    public void aMadeProductWithoutAShippingCalendarCountsItsRoutingTasksWorkingDays() {
        Week calendar = MrpDaysToShip.calendar(null, true, () -> TASK, calendars::get);
        assertSame(TASK, calendar);
        assertEquals(at(2026, Calendar.OCTOBER, 17, 10), back(calendar, at(2026, Calendar.OCTOBER, 19, 10), 1));
    }

    /** Over a weekend the routing task's weekday calendar skips both days, where calendar days would not. */
    @Test
    public void aMadeProductsDaysToShipSkipTheWeekendItsTaskDoesNotWork() {
        Week calendar = MrpDaysToShip.calendar(null, true, () -> WEEKDAYS, calendars::get);
        // Two days to ship before Tuesday 10:00: Monday, then Friday. Calendar days would give Sunday.
        assertEquals(at(2026, Calendar.OCTOBER, 16, 10), back(calendar, at(2026, Calendar.OCTOBER, 20, 10), 2));
    }

    /** A made product with no routing task to add the time to is counted in the DEFAULT calendar. */
    @Test
    public void aMadeProductWithoutARoutingTaskUsesTheDefaultCalendar() {
        assertSame(calendars.get(MrpDaysToShip.DEFAULT), MrpDaysToShip.calendar(null, true, () -> null,
                calendars::get));
    }

    /** A bought product ships from the SUPPLIER calendar: two days before a Monday is the Thursday. */
    @Test
    public void aBoughtProductWithoutAShippingCalendarCountsSupplierWorkingDays() {
        Week calendar = MrpDaysToShip.calendar(null, false, failIfRead(), calendars::get);
        assertSame(calendars.get(MrpDaysToShip.SUPPLIER), calendar);
        assertEquals(at(2026, Calendar.OCTOBER, 15, 10), back(calendar, at(2026, Calendar.OCTOBER, 19, 10), 2));
    }

    /** Stock OFBiz fails without a SUPPLIER calendar; here the DEFAULT calendar is the last resort, as for a task. */
    @Test
    public void aBoughtProductWithoutASupplierCalendarUsesTheDefaultCalendar() {
        calendars.remove(MrpDaysToShip.SUPPLIER);
        Week calendar = MrpDaysToShip.calendar(null, false, failIfRead(), calendars::get);
        assertSame(calendars.get(MrpDaysToShip.DEFAULT), calendar);
        assertEquals(at(2026, Calendar.OCTOBER, 16, 10), back(calendar, at(2026, Calendar.OCTOBER, 19, 10), 1));
    }

    /** With no calendar at all the days are counted as calendar days, and the run goes on. */
    @Test
    public void withNoCalendarAtAllDaysToShipAreCalendarDays() {
        calendars.clear();
        assertNull(MrpDaysToShip.calendar(null, false, failIfRead(), calendars::get));
        assertNull(MrpDaysToShip.calendar(null, true, () -> null, calendars::get));
        assertEquals(at(2026, Calendar.OCTOBER, 18, 10), back(null, at(2026, Calendar.OCTOBER, 19, 10), 1));
        assertEquals(at(2026, Calendar.OCTOBER, 20, 10), MrpDaysToShip.forward(null,
                at(2026, Calendar.OCTOBER, 19, 10), 1, MrpDaysToShipTests::walk, "a test"));
    }

    /** A facility's SHIPPING calendar is walked as before, for a made and a bought product alike. */
    @Test
    public void aShippingCalendarIsWalkedForEveryProduct() {
        assertSame(SHIPPING, MrpDaysToShip.calendar(SHIPPING, true, failIfRead(), calendars::get));
        assertSame(SHIPPING, MrpDaysToShip.calendar(SHIPPING, false, failIfRead(), calendars::get));
        // One SHIPPING day before Monday is the Saturday it works.
        assertEquals(at(2026, Calendar.OCTOBER, 17, 10), back(SHIPPING, at(2026, Calendar.OCTOBER, 19, 10), 1));
    }

    /** No days to ship leaves the date alone, whatever the calendar. */
    @Test
    public void noDaysToShipLeaveTheDate() {
        Timestamp monday = at(2026, Calendar.OCTOBER, 19, 10);
        assertEquals(monday, back(WEEKDAYS, monday, 0));
        assertEquals(monday, back(null, monday, 0));
    }

    /** Walking forward counts the same working days: one day after a Friday is the Monday. */
    @Test
    public void walkingForwardCountsTheSameWorkingDays() {
        assertEquals(at(2026, Calendar.OCTOBER, 19, 10), MrpDaysToShip.forward(WEEKDAYS,
                at(2026, Calendar.OCTOBER, 16, 10), 1, MrpDaysToShipTests::walk, "a test"));
    }

    /** A day is eight working hours, as stock OFBiz's MRP counts it. */
    @Test
    public void aDayIsEightWorkingHours() {
        assertEquals(8L * 60L * 60L * 1000L, MrpDaysToShip.MILLIS_PER_WORK_DAY);
    }

    private static Timestamp back(Week calendar, Timestamp from, int days) {
        // OFBiz walks a positive span backward, as TechDataServices.addBackward does.
        return MrpDaysToShip.back(calendar, from, days, (week, start, millis) -> walk(week, start, -millis), "a test");
    }

    /** A routing task's calendar that must not be read, because the rule does not need it. */
    private static Supplier<Week> failIfRead() {
        return () -> {
            throw new AssertionError("the routing task's calendar is read only for a made product without SHIPPING");
        };
    }

    /** Whole working days through the week, a day per eight hours, keeping the time of day; negative is back. */
    private static Timestamp walk(Week week, Timestamp from, long millis) {
        long days = Math.abs(millis) / MrpDaysToShip.MILLIS_PER_WORK_DAY;
        assertEquals(0L, Math.abs(millis) % MrpDaysToShip.MILLIS_PER_WORK_DAY, "the walk is given whole working days");
        int step = millis < 0 ? -1 : 1;
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(from.getTime());
        while (days > 0) {
            cursor.add(Calendar.DAY_OF_MONTH, step);
            if (week.works(cursor.get(Calendar.DAY_OF_WEEK))) {
                days--;
            }
        }
        return new Timestamp(cursor.getTimeInMillis());
    }

    private static Timestamp at(int year, int month, int day, int hour) {
        Calendar cal = Calendar.getInstance();
        cal.clear();
        cal.set(year, month, day, hour, 0, 0);
        return new Timestamp(cal.getTimeInMillis());
    }

    /** A working week: the days of the week it works. */
    private static final class Week {
        private final String name;
        private final int[] workingDays;

        private Week(String name, int... workingDays) {
            this.name = name;
            this.workingDays = workingDays;
        }

        private boolean works(int dayOfWeek) {
            for (int day : workingDays) {
                if (day == dayOfWeek) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public String toString() {
            return name;
        }
    }
}
