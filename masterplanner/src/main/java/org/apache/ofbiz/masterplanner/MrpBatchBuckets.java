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

import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

import org.apache.ofbiz.base.util.UtilDateTime;

/**
 * Which aggregation bucket a due date falls in: a demand's due date (OFBIZ-13788), or a proposed requirement's
 * required-by date (OFBIZ-13832). A bucket decides only which demands share a batch, or which requirements merge; it
 * dates nothing.
 *
 * <p>Day buckets count working days from the first working day on or after the run date, N to a bucket. A stretch of
 * consecutive non-working days - a weekend, a holiday - is a bucket of its own between them, so a weekend's quantity
 * never joins the working day before it and holds back that day's orders. Week buckets count calendar weeks from the
 * week the run date falls in, N to a bucket, a week starting on the first day of the given locale's week; a
 * non-working day belongs to its week. A demand due before the run is in the first bucket, the soonest the plan can
 * serve it.</p>
 *
 * <p>Whether a day works is handed in, so the rule can be read and tested without a database.</p>
 */
public final class MrpBatchBuckets {

    private final boolean byWeek;
    private final int periods;
    private final Timestamp runMoment;
    /** The first day of a calendar week, as the given locale has it. */
    private final DayOfWeek firstDayOfWeek;
    /** Whether a day works; null when every day does. */
    private final Predicate<Timestamp> worksOn;
    /** The first day of the week the run date falls in, where week buckets are counted from. */
    private final LocalDate firstWeek;
    /** Midnight of each working day from the first on or after the run date, in order, read as far as asked. */
    private final List<Timestamp> workingDays = new ArrayList<>();
    /** The last day read into {@link #workingDays}; null before the first. */
    private Timestamp lastRead;

    /**
     * The buckets of one run. The calendar's days are read when a date first asks for them, so a date of any distance
     * from the run, a requirement arriving after the horizon included, gets its own working day's bucket.
     *
     * @param byWeek true for calendar-week buckets, false for working-day buckets
     * @param periods how many working days, or weeks, one bucket covers; 1 or more
     * @param runMoment the run's start: what is due before it falls in the first bucket
     * @param worksOn whether the calendar gives a day, named by its midnight, any working time - its week as the
     *        capacity ledger reads it, a holiday ({@code TechDataCalendarExcDay}) included; null when there is no
     *        calendar, or none with a working week, so every day works; not read for week buckets
     * @param weekLocale the locale whose first day of the week starts a calendar week
     */
    public MrpBatchBuckets(boolean byWeek, int periods, Timestamp runMoment, Predicate<Timestamp> worksOn,
            Locale weekLocale) {
        this.byWeek = byWeek;
        this.periods = periods;
        this.runMoment = runMoment;
        this.worksOn = worksOn;
        this.firstDayOfWeek = WeekFields.of(weekLocale).getFirstDayOfWeek();
        this.firstWeek = weekStart(runMoment);
    }

    /**
     * The bucket a due date falls in: a working-day or week bucket numbered from 0, or, for working-day buckets, a
     * stretch of non-working days numbered below 0, one number per stretch, so it never shares a working day's bucket.
     *
     * @param due a demand's own due moment, as stored
     */
    public int bucketOf(Timestamp due) {
        if (due.before(runMoment)) {
            return 0;
        }
        if (byWeek) {
            return (int) (ChronoUnit.WEEKS.between(firstWeek, weekStart(due)) / periods);
        }
        Timestamp day = UtilDateTime.getDayStart(due);
        readThrough(day);
        // Not found, the search answers -(insertion point) - 1: the same number for every non-working day between
        // the same two working days, and for no other day.
        int index = Collections.binarySearch(workingDays, day);
        return index >= 0 ? index / periods : index;
    }

    /**
     * The first day of the week a moment falls in, in the default time zone. Counted back to the locale's first day of
     * the week rather than through {@link UtilDateTime#getWeekStart}: java.util.Calendar resolves a week of the year
     * against the calendar year, so where the locale counts the first days of January in the last week of the year
     * before (en_GB counts Friday 1 January 2027 in week 53 of 2026) it answers a week a year later, and a week across
     * the new year would split into two buckets about 53 weeks apart.
     */
    private LocalDate weekStart(Timestamp moment) {
        return moment.toLocalDateTime().toLocalDate().with(TemporalAdjusters.previousOrSame(firstDayOfWeek));
    }

    /** Reads the calendar's working days up to a day, from the run's day or the day after the last one read. */
    private void readThrough(Timestamp lastDay) {
        Timestamp day = lastRead == null ? UtilDateTime.getDayStart(runMoment) : UtilDateTime.getNextDayStart(lastRead);
        for (; !day.after(lastDay); day = UtilDateTime.getNextDayStart(day)) {
            if (worksOn == null || worksOn.test(day)) {
                workingDays.add(day);
            }
            lastRead = day;
        }
    }
}
