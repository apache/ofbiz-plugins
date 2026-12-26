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
import java.util.TimeZone;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for how {@link MrpShippingLegs} walks a transfer's two legs at its source.
 *
 * <p>Decision 2026-10-14: where the source has no SHIPPING calendar the days to ship are counted in the product's
 * days-to-ship calendar ({@link MrpDaysToShip}) and the transit in calendar days, days to ship first; where it has
 * one, both legs are one walk through it, as before. The calendar here is Monday to Friday, and a walk moves whole
 * working days, keeping the time of day, as OFBiz's walk does through an eight-hour shift.</p>
 */
public final class MrpShippingLegsTests {

    /** Monday to Friday: the product's days-to-ship calendar, or a SHIPPING calendar. */
    private static final String WEEKDAYS = "WEEKDAYS";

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

    /**
     * Without SHIPPING, a Friday shipment with one day to ship and five days of transit leaves the door on Monday (the
     * day to ship skips the weekend) and arrives on Saturday (the transit does not).
     */
    @Test
    public void forwardWithoutShippingStretchesTheDaysToShipButNotTheTransit() {
        assertEquals(at(Calendar.OCTOBER, 24), MrpShippingLegs.forward(null, () -> WEEKDAYS, at(Calendar.OCTOBER, 16), 1,
                5, MrpShippingLegsTests::forward, "a test"));
    }

    /**
     * Without SHIPPING, an arrival on Monday with three days of transit left on Friday (the transit crosses the weekend
     * in calendar days) and must be ready to ship on Thursday, a working day earlier.
     */
    @Test
    public void backWithoutShippingCountsTheTransitInCalendarDays() {
        assertEquals(at(Calendar.OCTOBER, 22), MrpShippingLegs.back(null, () -> WEEKDAYS, at(Calendar.OCTOBER, 26), 1, 3,
                MrpShippingLegsTests::back, "a test"));
    }

    /** Without SHIPPING, a day to ship before a Monday departure is the Friday before, not the Sunday. */
    @Test
    public void backWithoutShippingStretchesTheDaysToShip() {
        assertEquals(at(Calendar.OCTOBER, 16), MrpShippingLegs.back(null, () -> WEEKDAYS, at(Calendar.OCTOBER, 21), 1, 2,
                MrpShippingLegsTests::back, "a test"));
    }

    /** With SHIPPING, both legs are one walk through it, transit included, and the product's calendar is not read. */
    @Test
    public void withShippingBothLegsWalkItsWorkingDays() {
        assertEquals(at(Calendar.OCTOBER, 26), MrpShippingLegs.forward(WEEKDAYS, failIfRead(),
                at(Calendar.OCTOBER, 16), 1, 5, MrpShippingLegsTests::forward, "a test"));
        assertEquals(at(Calendar.OCTOBER, 20), MrpShippingLegs.back(WEEKDAYS, failIfRead(), at(Calendar.OCTOBER, 26),
                1, 3, MrpShippingLegsTests::back, "a test"));
    }

    /** Without SHIPPING and with no calendar at all, both legs are calendar days. */
    @Test
    public void withNoCalendarAtAllBothLegsAreCalendarDays() {
        assertEquals(at(Calendar.OCTOBER, 22), MrpShippingLegs.forward(null, () -> null, at(Calendar.OCTOBER, 16), 1, 5,
                MrpShippingLegsTests::forward, "a test"));
    }

    /** No days to ship leaves only the transit, in calendar days; no legs leave the date. */
    @Test
    public void transitAloneIsCalendarDays() {
        assertEquals(at(Calendar.OCTOBER, 18), MrpShippingLegs.forward(null, failIfRead(), at(Calendar.OCTOBER, 16), 0,
                2, MrpShippingLegsTests::forward, "a test"));
        assertEquals(at(Calendar.OCTOBER, 16), MrpShippingLegs.back(null, failIfRead(), at(Calendar.OCTOBER, 16), 0, 0,
                MrpShippingLegsTests::back, "a test"));
    }

    private static Supplier<String> failIfRead() {
        return () -> {
            throw new AssertionError("the product's calendar is read only for days to ship at a source without SHIPPING");
        };
    }

    private static Timestamp forward(String calendar, Timestamp from, long millis) {
        return walk(from, millis, 1);
    }

    private static Timestamp back(String calendar, Timestamp from, long millis) {
        return walk(from, millis, -1);
    }

    /** Whole working days Monday to Friday, a day per eight hours, keeping the time of day. */
    private static Timestamp walk(Timestamp from, long millis, int step) {
        assertEquals(0L, millis % MrpDaysToShip.MILLIS_PER_WORK_DAY, "the walk is given whole working days");
        long days = millis / MrpDaysToShip.MILLIS_PER_WORK_DAY;
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(from.getTime());
        while (days > 0) {
            cursor.add(Calendar.DAY_OF_MONTH, step);
            int dayOfWeek = cursor.get(Calendar.DAY_OF_WEEK);
            if (dayOfWeek != Calendar.SATURDAY && dayOfWeek != Calendar.SUNDAY) {
                days--;
            }
        }
        return new Timestamp(cursor.getTimeInMillis());
    }

    /** 10:00 on a day of October 2026; the 16th is a Friday. */
    private static Timestamp at(int month, int day) {
        Calendar cal = Calendar.getInstance();
        cal.clear();
        cal.set(2026, month, day, 10, 0, 0);
        return new Timestamp(cal.getTimeInMillis());
    }
}
