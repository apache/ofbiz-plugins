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

import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpTimeFence}: where a fence ends, and what it does to a proposed purchase. Pure JUnit, on a
 * hand-made walk of weekdays from 08:30 to 16:30 standing in for a working calendar, and on plain days.
 */
public class MrpTimeFenceTests {

    /** Monday 2 March 2026, 08:00: the run of the ticket's cases. */
    private static final Timestamp MONDAY = at(2, 8, 0);
    private static final String SUPPLIER = "SUPPLIER";
    private static final long WORKDAY_MILLIS = 8L * 60L * 60L * 1000L;

    /** A moment in March 2026. */
    private static Timestamp at(int day, int hour, int minute) {
        return Timestamp.valueOf(LocalDateTime.of(2026, 3, day, hour, minute));
    }

    /**
     * A forward walk through a working week of Monday to Friday, 08:30 to 16:30, as TechDataServices.addForward walks a
     * calendar: from the next working moment, eight working hours to a day, ending at the close of the last shift.
     */
    private static final MrpDaysToShip.Walk<String> WEEKDAYS = (calendar, from, millis) -> {
        LocalDateTime cursor = from.toLocalDateTime();
        long left = millis;
        while (true) {
            LocalDateTime open = cursor.toLocalDate().atTime(8, 30);
            LocalDateTime close = cursor.toLocalDate().atTime(16, 30);
            boolean works = cursor.getDayOfWeek() != DayOfWeek.SATURDAY && cursor.getDayOfWeek() != DayOfWeek.SUNDAY;
            if (works && cursor.isBefore(close)) {
                LocalDateTime start = cursor.isBefore(open) ? open : cursor;
                long room = Duration.between(start, close).toMillis();
                if (left <= room) {
                    return Timestamp.valueOf(start.plusNanos(left * 1_000_000L));
                }
                left -= room;
            }
            cursor = cursor.toLocalDate().plusDays(1).atStartOfDay();
        }
    };

    /** The latest order date for an arrival: a lead time of two working days, walked back as plain days here. */
    private static final UnaryOperator<Timestamp> TWO_DAYS_BEFORE = arrival ->
            Timestamp.valueOf(arrival.toLocalDateTime().minusDays(2));

    private static MrpTimeFence.Fence fence(long days) {
        return MrpTimeFence.of(days, SUPPLIER, SUPPLIER, MONDAY, WEEKDAYS);
    }

    @Test
    public void aFenceLeftEmptyOrAtZeroIsNoFence() {
        assertFalse(MrpTimeFence.isSet(null));
        assertFalse(MrpTimeFence.isSet(0L));
        assertFalse(MrpTimeFence.isSet(-2L));
        assertTrue(MrpTimeFence.isSet(1L));
        assertNull(MrpTimeFence.of(null, SUPPLIER, SUPPLIER, MONDAY, WEEKDAYS));
        assertNull(MrpTimeFence.of(0L, SUPPLIER, SUPPLIER, MONDAY, WEEKDAYS));
    }

    /** CASE-2: three working days from Monday 08:00 end as Wednesday's shift closes, so a run starts on Thursday. */
    @Test
    public void aFenceEndsItsWorkingDaysAfterTheRun() {
        MrpTimeFence.Fence fence = fence(3);
        assertEquals(at(4, 16, 30), fence.end());
        assertEquals(SUPPLIER, fence.calendarId());
    }

    /** CASE-9: from Thursday 08:00 the weekend does not count, so three days end as Monday's shift closes. */
    @Test
    public void aFenceCountsWorkingDaysOnly() {
        MrpTimeFence.Fence fence = MrpTimeFence.of(3L, SUPPLIER, SUPPLIER, at(5, 8, 0), WEEKDAYS);
        assertEquals(at(9, 16, 30), fence.end());
    }

    /** With no calendar, the days are plain days from the run's start, and the fence names no calendar. */
    @Test
    public void withoutACalendarAFenceCountsPlainDays() {
        MrpTimeFence.Fence fence = MrpTimeFence.<String>of(2L, null, "SHIPPING", MONDAY, WEEKDAYS);
        assertEquals(at(4, 8, 0), fence.end());
        assertNull(fence.calendarId());
    }

    @Test
    public void aFenceHoldsBackOnlyWhatFallsInsideIt() {
        MrpTimeFence.Fence fence = fence(3);
        assertTrue(fence.holdsBack(at(3, 10, 0)));
        assertFalse(fence.holdsBack(fence.end()), "its end itself is outside it");
        assertFalse(fence.holdsBack(at(5, 8, 30)));
        assertFalse(fence.holdsBack(null));
        assertEquals(fence.end(), fence.floor(at(2, 9, 0)));
        assertEquals(at(10, 9, 0), fence.floor(at(10, 9, 0)));
    }

    /**
     * CASE-5: a purchase on time for Wednesday by its two-day lead time arrives at the end of the supplier's five-day
     * fence instead, Late, ordered two days before that, and the fence is what held it back.
     */
    @Test
    public void aPurchaseArrivingInsideTheFenceArrivesAtItsEnd() {
        MrpTimeFence.Fence fence = fence(5);
        Timestamp wednesday = at(4, 0, 0);
        MrpTimeFence.Purchase purchase = MrpTimeFence.purchase(at(2, 0, 0), wednesday, false, MONDAY, fence,
                TWO_DAYS_BEFORE);
        assertEquals(at(6, 16, 30), purchase.arrivalDate());
        assertEquals(at(4, 16, 30), purchase.startDate());
        assertTrue(purchase.late());
        assertSame(fence, purchase.heldBy());
        assertFalse(purchase.lateWithoutFence(), "the lead time alone kept it on time");
    }

    /** An order the fence moves is never placed before the run, however short the time left. */
    @Test
    public void aFencedOrderIsNeverPlacedBeforeTheRun() {
        MrpTimeFence.Fence fence = fence(1);
        MrpTimeFence.Purchase purchase = MrpTimeFence.purchase(MONDAY, at(2, 12, 0), false, MONDAY, fence,
                TWO_DAYS_BEFORE);
        assertEquals(MONDAY, purchase.startDate());
        assertEquals(fence.end(), purchase.arrivalDate());
    }

    /**
     * A purchase already late by its lead time, but still arriving inside the fence, is moved to the fence too, and
     * says it was late without the fence as well.
     */
    @Test
    public void aPurchaseLateByItsLeadTimeInsideTheFenceIsMovedToo() {
        MrpTimeFence.Fence fence = fence(5);
        MrpTimeFence.Purchase purchase = MrpTimeFence.purchase(MONDAY, at(3, 16, 30), true, MONDAY, fence,
                TWO_DAYS_BEFORE);
        assertEquals(fence.end(), purchase.arrivalDate());
        assertTrue(purchase.late());
        assertSame(fence, purchase.heldBy());
        assertTrue(purchase.lateWithoutFence());
    }

    /** CASE-6: a lead time ending after the fence wins: the purchase is left as it is, and the fence held nothing. */
    @Test
    public void aLeadTimeLongerThanTheFenceWins() {
        MrpTimeFence.Fence fence = fence(5);
        Timestamp arrival = at(12, 16, 30);
        MrpTimeFence.Purchase purchase = MrpTimeFence.purchase(MONDAY, arrival, true, MONDAY, fence,
                TWO_DAYS_BEFORE);
        assertEquals(arrival, purchase.arrivalDate());
        assertEquals(MONDAY, purchase.startDate());
        assertTrue(purchase.late());
        assertNull(purchase.heldBy());
        assertTrue(purchase.lateWithoutFence());
    }

    /** CASE-3: a purchase needed after the fence ends is not touched. */
    @Test
    public void aPurchaseNeededBeyondTheFenceIsNotTouched() {
        Timestamp nextWednesday = at(11, 0, 0);
        MrpTimeFence.Purchase purchase = MrpTimeFence.purchase(at(9, 0, 0), nextWednesday, false, MONDAY, fence(5),
                TWO_DAYS_BEFORE);
        assertEquals(nextWednesday, purchase.arrivalDate());
        assertEquals(at(9, 0, 0), purchase.startDate());
        assertFalse(purchase.late());
        assertNull(purchase.heldBy());
    }

    /** CASE-1 and CASE-10: no fence, or one not honoured, leaves every date as it is. */
    @Test
    public void withoutAFenceAPurchaseIsLeftAsItIs() {
        MrpTimeFence.Purchase purchase = MrpTimeFence.purchase(at(2, 0, 0), at(4, 0, 0), false, MONDAY, null,
                TWO_DAYS_BEFORE);
        assertEquals(at(4, 0, 0), purchase.arrivalDate());
        assertEquals(at(2, 0, 0), purchase.startDate());
        assertFalse(purchase.late());
        assertNull(purchase.heldBy());
    }
}
