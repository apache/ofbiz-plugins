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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpBatchBuckets}: day buckets on a working calendar, week buckets on the locale's week, the
 * past-due rule, a weekend's or a holiday's own bucket, and the calendar day buckets are counted on (OFBIZ-13788).
 * Pure JUnit: the calendar is a weekday
 * calendar, as the cases' SHIPPING calendar.
 */
public class MrpBatchBucketsTests {

    private static final String MONDAY_RUN = "2026-03-02 08:00:00";

    private static Timestamp at(String moment) {
        return Timestamp.valueOf(moment);
    }

    /** Weekdays work, except the holidays given. */
    private static Predicate<Timestamp> weekdays(LocalDate... holidays) {
        Set<LocalDate> closed = Set.of(holidays);
        return midnight -> {
            LocalDate day = midnight.toLocalDateTime().toLocalDate();
            return day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY
                    && !closed.contains(day);
        };
    }

    private static MrpBatchBuckets days(int periods, String run, Predicate<Timestamp> worksOn) {
        return new MrpBatchBuckets(false, periods, at(run), worksOn, Locale.UK);
    }

    private static MrpBatchBuckets weeks(int periods, String run, Locale locale) {
        return new MrpBatchBuckets(true, periods, at(run), null, locale);
    }

    private static void same(MrpBatchBuckets buckets, String a, String b) {
        assertEquals(buckets.bucketOf(at(a)), buckets.bucketOf(at(b)), a + " and " + b);
    }

    private static void apart(MrpBatchBuckets buckets, String a, String b) {
        assertNotEquals(buckets.bucketOf(at(a)), buckets.bucketOf(at(b)), a + " and " + b);
    }

    /** CASE-2: a day bucket is one working day, from midnight to midnight. */
    @Test
    public void aDayBucketIsOneWorkingDay() {
        MrpBatchBuckets buckets = days(1, MONDAY_RUN, weekdays());
        same(buckets, "2026-03-04 00:00:00", "2026-03-04 15:00:00");
        apart(buckets, "2026-03-04 00:00:00", "2026-03-05 00:00:00");
        apart(buckets, "2026-03-03 00:00:00", "2026-03-04 00:00:00");
    }

    /** CASE-4: on a Saturday run the buckets count from Monday, so Tuesday and Wednesday fall apart. */
    @Test
    public void dayBucketsCountFromTheFirstWorkingDayOnOrAfterTheRun() {
        MrpBatchBuckets buckets = days(2, "2026-02-28 08:00:00", weekdays());
        same(buckets, "2026-03-02 00:00:00", "2026-03-03 00:00:00");
        apart(buckets, "2026-03-03 00:00:00", "2026-03-04 00:00:00");
        same(buckets, "2026-03-04 00:00:00", "2026-03-05 00:00:00");
    }

    /** CASE-5: a week bucket takes in Wednesday and Friday, and not the Monday after. */
    @Test
    public void aWeekBucketTakesInTheWholeWeek() {
        MrpBatchBuckets buckets = weeks(1, MONDAY_RUN, Locale.UK);
        same(buckets, "2026-03-04 00:00:00", "2026-03-06 00:00:00");
        apart(buckets, "2026-03-06 00:00:00", "2026-03-09 00:00:00");
    }

    /**
     * CASE-6: on a Wednesday run, two-week buckets take in the run's week and the next, whichever day the locale starts
     * the week on; the days of the run's week before the run are past due and in the same first bucket.
     */
    @Test
    public void weekBucketsCountFromTheWeekTheRunFallsIn() {
        for (Locale locale : new Locale[] {Locale.UK, Locale.US}) {
            MrpBatchBuckets buckets = weeks(2, "2026-03-04 08:00:00", locale);
            same(buckets, "2026-03-06 00:00:00", "2026-03-10 00:00:00");
            apart(buckets, "2026-03-10 00:00:00", "2026-03-16 00:00:00");
            same(buckets, "2026-03-02 00:00:00", "2026-03-06 00:00:00");
        }
    }

    /** CASE-7: a demand due before the run is in the first bucket, with the run's own day and the next. */
    @Test
    public void aPastDueDemandIsInTheFirstBucket() {
        MrpBatchBuckets buckets = days(2, MONDAY_RUN, weekdays());
        same(buckets, "2026-02-26 00:00:00", "2026-03-03 00:00:00");
        apart(buckets, "2026-02-26 00:00:00", "2026-03-04 00:00:00");
        same(weeks(1, MONDAY_RUN, Locale.UK), "2026-02-26 00:00:00", "2026-03-04 00:00:00");
    }

    /** CASE-8: Saturday and Sunday share a bucket of their own, even inside a two-day bucket's span. */
    @Test
    public void aWeekendIsABucketOfItsOwnInDayBuckets() {
        MrpBatchBuckets single = days(1, MONDAY_RUN, weekdays());
        same(single, "2026-03-07 00:00:00", "2026-03-08 00:00:00");
        apart(single, "2026-03-06 00:00:00", "2026-03-07 00:00:00");
        apart(single, "2026-03-08 00:00:00", "2026-03-09 00:00:00");
        MrpBatchBuckets twoDays = days(2, MONDAY_RUN, weekdays());
        same(twoDays, "2026-03-06 00:00:00", "2026-03-09 00:00:00");
        apart(twoDays, "2026-03-06 00:00:00", "2026-03-07 00:00:00");
        apart(twoDays, "2026-03-07 00:00:00", "2026-03-09 00:00:00");
    }

    /** CASE-9: in week buckets the weekend belongs to its week, whichever day the locale starts it on. */
    @Test
    public void aWeekendBelongsToItsWeekInWeekBuckets() {
        same(weeks(1, MONDAY_RUN, Locale.UK), "2026-03-06 00:00:00", "2026-03-07 00:00:00");
        same(weeks(1, MONDAY_RUN, Locale.US), "2026-03-06 00:00:00", "2026-03-07 00:00:00");
    }

    /** A holiday on a weekday is a non-working day: a bucket of its own, skipped when counting. */
    @Test
    public void aHolidayIsABucketOfItsOwn() {
        MrpBatchBuckets single = days(1, MONDAY_RUN, weekdays(LocalDate.of(2026, 3, 4)));
        apart(single, "2026-03-03 00:00:00", "2026-03-04 00:00:00");
        apart(single, "2026-03-04 00:00:00", "2026-03-05 00:00:00");
        MrpBatchBuckets twoDays = days(2, MONDAY_RUN, weekdays(LocalDate.of(2026, 3, 4)));
        same(twoDays, "2026-03-02 00:00:00", "2026-03-03 00:00:00");
        same(twoDays, "2026-03-05 00:00:00", "2026-03-06 00:00:00");
        apart(twoDays, "2026-03-03 00:00:00", "2026-03-04 00:00:00");
    }

    /** A week with no working day is one stretch with its weekends in day buckets, and still its own week bucket. */
    @Test
    public void aWeekWithNoWorkingDay() {
        LocalDate[] closed = new LocalDate[5];
        for (int i = 0; i < 5; i++) {
            closed[i] = LocalDate.of(2026, 3, 9 + i);
        }
        MrpBatchBuckets buckets = days(1, MONDAY_RUN, weekdays(closed));
        same(buckets, "2026-03-07 00:00:00", "2026-03-11 00:00:00");
        same(buckets, "2026-03-11 00:00:00", "2026-03-15 00:00:00");
        apart(buckets, "2026-03-06 00:00:00", "2026-03-07 00:00:00");
        apart(buckets, "2026-03-15 00:00:00", "2026-03-16 00:00:00");
        MrpBatchBuckets byWeek = weeks(1, MONDAY_RUN, Locale.UK);
        apart(byWeek, "2026-03-06 00:00:00", "2026-03-11 00:00:00");
        apart(byWeek, "2026-03-11 00:00:00", "2026-03-16 00:00:00");
    }

    /** The week starts on the given locale's first day: Sunday 8 March ends en_GB's week and starts en_US's. */
    @Test
    public void theWeekStartsOnTheGivenLocalesFirstDay() {
        same(weeks(1, MONDAY_RUN, Locale.UK), "2026-03-04 00:00:00", "2026-03-08 00:00:00");
        apart(weeks(1, MONDAY_RUN, Locale.US), "2026-03-04 00:00:00", "2026-03-08 00:00:00");
    }

    /**
     * A week that straddles the new year is one week: Monday 28 December 2026 and Friday 1 January 2027 share a bucket,
     * and the Monday after starts the next, whichever day the locale starts the week on. Under en_GB the week-of-year
     * calendar counts 1 January 2027 in week 53 of 2026, which must not move it a year ahead.
     */
    @Test
    public void aWeekAcrossTheNewYearIsOneWeek() {
        for (Locale locale : new Locale[] {Locale.UK, Locale.US}) {
            MrpBatchBuckets buckets = weeks(1, "2026-12-28 08:00:00", locale);
            same(buckets, "2026-12-28 09:00:00", "2027-01-01 00:00:00");
            assertEquals(1, buckets.bucketOf(at("2027-01-04 00:00:00")), locale + ": the week after");
            MrpBatchBuckets fromNewYear = weeks(1, "2027-01-01 08:00:00", locale);
            assertEquals(0, fromNewYear.bucketOf(at("2027-01-01 09:00:00")), locale + ": the run's own week");
            assertEquals(1, fromNewYear.bucketOf(at("2027-01-04 00:00:00")), locale + ": the week after the run's");
        }
    }

    /**
     * OFBIZ-13832: a date beyond every date asked about so far, such as a requirement arriving after the horizon, still
     * gets its own working day's bucket, and a weekend there its own.
     */
    @Test
    public void aLaterDateIsReadWhenAsked() {
        MrpBatchBuckets buckets = days(1, MONDAY_RUN, weekdays());
        apart(buckets, "2026-09-03 00:00:00", "2026-09-04 00:00:00");
        same(buckets, "2026-09-05 00:00:00", "2026-09-06 00:00:00");
        apart(buckets, "2026-09-04 00:00:00", "2026-09-05 00:00:00");
        apart(buckets, "2026-09-06 00:00:00", "2026-09-07 00:00:00");
        // Counted from the run's day as 0, Thursday 3 September is working day 133, so it pairs with the Wednesday.
        same(days(2, MONDAY_RUN, weekdays()), "2026-09-02 00:00:00", "2026-09-03 00:00:00");
        apart(days(2, MONDAY_RUN, weekdays()), "2026-09-03 00:00:00", "2026-09-04 00:00:00");
    }

    /** With no calendar every day works from midnight, so Saturday and Sunday are working days of their own. */
    @Test
    public void withoutACalendarEveryDayIsAWorkingDay() {
        MrpBatchBuckets single = days(1, MONDAY_RUN, null);
        apart(single, "2026-03-06 00:00:00", "2026-03-07 00:00:00");
        apart(single, "2026-03-07 00:00:00", "2026-03-08 00:00:00");
        same(days(2, MONDAY_RUN, null), "2026-03-06 00:00:00", "2026-03-07 00:00:00");
    }

    /** A calendar without a working week counts the same as no calendar: the next one gets tried, then plain days. */
    @Test
    public void aCalendarWithoutAWorkingWeekCountsAsNoCalendar() {
        Predicate<String> defaultOnly = "DEFAULT"::equals;
        assertEquals("SHIPPING", MrpConstrainedService.bucketCalendar("MFG_PLANT", calendarId -> true, "SHIPPING", "DEFAULT"));
        assertEquals("DEFAULT", MrpConstrainedService.bucketCalendar("MFG_PLANT", defaultOnly, "NO_WEEK", "DEFAULT"));
        assertEquals("DEFAULT", MrpConstrainedService.bucketCalendar("MFG_PLANT", defaultOnly, null, "DEFAULT"));
        assertNull(MrpConstrainedService.bucketCalendar("MFG_PLANT", calendarId -> false, "NO_WEEK", "DEFAULT"));
    }
}
