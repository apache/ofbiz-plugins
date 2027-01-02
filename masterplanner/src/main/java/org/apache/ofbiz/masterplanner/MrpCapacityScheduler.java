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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntToLongFunction;
import java.util.function.ToLongFunction;

import org.apache.ofbiz.masterplanner.MrpCapacityLedger.Allocation;

/**
 * Finite-capacity scheduling walk over an {@link MrpCapacityLedger}, at day granularity.
 *
 * <p>Places a task's work-time (millis) against one fixed asset by consuming remaining daily capacity,
 * mirroring the structure of {@code TechDataServices.addBackward}/{@code addForward} but capacity-aware.
 * Two directions:</p>
 * <ul>
 *   <li>{@link #scheduleBackward} — from a due-date day back toward run start (the default MRP direction);
 *       fails when it runs out of past.</li>
 *   <li>{@link #scheduleForward} — from an anchor day toward the horizon (the delay fallback); fails when it
 *       runs out of horizon.</li>
 * </ul>
 *
 * <p>Both are all-or-nothing: on an infeasible result every debit made during the attempt is released, so
 * the ledger is left exactly as it was found. This is what lets the caller cleanly switch backward→forward
 * (delay) or release a parent's allocation during the cascade. Debits use {@link MrpCapacityLedger#usable}
 * so a successful placement never exceeds a day's capacity; overbooking is the caller's explicit choice,
 * not something this walk does on its own.</p>
 *
 * <p>Pure with respect to the OFBiz container — operates only on the ledger — hence unit-testable without
 * a database.</p>
 */
public final class MrpCapacityScheduler {

    /**
     * How many whole units a routing task can produce given the remaining machine time available to it — the
     * capacity ceiling used by the order-based engine's bottleneck sizing. Task time = {@code setup +
     * perUnit x qty}, so units = floor((usable − setup) / perUnit).
     *
     * @param usableMillis remaining usable capacity in the task's window (e.g. from {@link MrpCapacityLedger#windowUsableMillis})
     * @param setupMillis one-off setup time for the task
     * @param perUnitMillis run time per unit
     * @return max whole units; 0 if setup alone does not fit; {@link Long#MAX_VALUE} if there is no per-unit
     *         time (setup fits and quantity is unbounded by this task's time)
     */
    public static long maxUnitsSchedulable(long usableMillis, long setupMillis, long perUnitMillis) {
        long afterSetup = usableMillis - setupMillis;
        if (afterSetup < 0) {
            return 0L;
        }
        if (perUnitMillis <= 0) {
            return Long.MAX_VALUE;
        }
        return afterSetup / perUnitMillis;
    }

    /**
     * The part of each day a placement may use, as work offsets from the machine's shift opening.
     *
     * <p>A machine that needs another resource at the same time, such as a die, can work only while that resource
     * works too. Its day is narrowed to those hours for the placement, rather than the work being placed over the
     * whole day and then refused because the die is not there for part of it.</p>
     */
    public interface DayWindow {
        /** The whole of every day: placement as without a window. */
        DayWindow WHOLE_DAY = new DayWindow() {
            @Override
            public long opens(int dayOffset) {
                return 0L;
            }

            @Override
            public long closes(int dayOffset) {
                return Long.MAX_VALUE;
            }
        };

        /** The work offset the window opens at on a day. */
        long opens(int dayOffset);

        /** The work offset the window closes at on a day; at or below {@link #opens} means none of the day. */
        long closes(int dayOffset);
    }

    private final MrpCapacityLedger ledger;
    /** The day placement is held back to, or -1 when it is not; see {@link #startNoEarlierThan}. */
    private int floorDay = -1;
    /** Each machine's work offset on {@link #floorDay} that nothing may start before; null when there is no floor. */
    private ToLongFunction<String> floorOffset;

    public MrpCapacityScheduler(MrpCapacityLedger ledger) {
        this.ledger = ledger;
    }

    /**
     * Place {@code amountMillis} of work on {@code assetKey} ending on {@code endDayOffset}, consuming
     * remaining capacity backward toward run start, and finishing by a given moment <b>within</b> the end day
     * rather than merely somewhere on it.
     *
     * <p>This is what makes the plan just-in-time inside a day. An order due at 16:00 is placed on the hours
     * before 16:00 and finishes there, instead of packing forward from the shift opening and finishing early —
     * which built stock sooner than the demand needed it and left the promise-keeping hours idle.</p>
     *
     * <p>The order is never split, so what it needs is one unbroken run of free time, not a total. Finish
     * moments are therefore tried latest-first: the requested moment, then the top of each earlier free region
     * on that day, then the close of the preceding working day. Reaching back into an earlier day is allowed
     * only when the run on the current day extends all the way down to the shift opening — otherwise the work
     * would have to jump over a booking already sitting below it, which is precisely the split the plan
     * forbids.</p>
     *
     * @param endDayOffset the latest day the work may occupy (inclusive); typically the due-date day
     * @param endOffsetWithinDay work-offset by which the order must finish on {@code endDayOffset};
     *        {@code Long.MAX_VALUE} means "anywhere on that day", which is the day's close
     * @param amountMillis work-time to place (≤ 0 is treated as a zero-duration success on the end day)
     * @return a {@link Result}; when it is not scheduled the ledger is unchanged
     */
    public Result scheduleBackward(String assetKey, int endDayOffset, long endOffsetWithinDay, long amountMillis) {
        return scheduleBackward(assetKey, endDayOffset, endOffsetWithinDay, amountMillis, DayWindow.WHOLE_DAY);
    }

    /**
     * As {@link #scheduleBackward(String, int, long, long)}, using only the part of each day the window allows: work
     * finishes by the window's close and reaches no lower than its opening, and a day whose window is empty is a
     * closed day.
     *
     * @param window the part of each day the work may use
     * @return the placement, as {@link #scheduleBackward(String, int, long, long)} gives it
     */
    public Result scheduleBackward(String assetKey, int endDayOffset, long endOffsetWithinDay, long amountMillis,
            DayWindow window) {
        if (amountMillis <= 0) {
            return Result.scheduled(endDayOffset, endDayOffset, new ArrayList<>());
        }
        // Cap the start so a due date beyond the horizon still only consumes real buckets.
        int endDay = Math.min(endDayOffset, ledger.getHorizonDays() - 1);
        // Each candidate is a finish moment; the first that can take the whole order wins, and because they are
        // tried latest-first that is also the latest placement the order can have.
        int day = endDay;
        long finish = Math.min(endOffsetWithinDay, closeOf(assetKey, day, window));
        while (day >= 0) {
            if (finish > window.opens(day)) {
                Result placed = placeEndingAt(assetKey, day, finish, amountMillis, window);
                if (placed != null) {
                    return placed;
                }
            }
            // Nothing whole fits ending here. Try the next free region down on this day; failing that, the
            // preceding day, where the order would have to finish at the close to stay unbroken.
            long earlier = (finish > window.opens(day)) ? ledger.previousFreeEndBelow(assetKey, day, finish) : -1L;
            if (earlier > window.opens(day)) {
                finish = earlier;
            } else {
                day = previousWorkingDay(assetKey, day, window);
                finish = (day >= 0) ? closeOf(assetKey, day, window) : 0L;
            }
        }
        return Result.infeasible();
    }

    /**
     * Try to lay {@code amountMillis} of work down as one unbroken block finishing at {@code finishOffset} on
     * {@code day}, spilling onto earlier days only where it can do so without a gap.
     *
     * @return the placement, or null when the order cannot finish at this moment — in which case nothing is
     *         booked, since a half-placed order would leave capacity charged with no order behind it
     */
    private Result placeEndingAt(String assetKey, int day, long finishOffset, long amountMillis, DayWindow window) {
        List<Allocation> allocations = new ArrayList<>();
        long remaining = amountMillis;
        int d = day;
        long finish = finishOffset;
        int firstDayTouched = day;
        while (remaining > 0 && d >= 0) {
            long opens = window.opens(d);
            long run = Math.min(ledger.freeRunEndingAt(assetKey, d, finish), Math.max(0L, finish - opens));
            if (run > 0) {
                long take = Math.min(run, remaining);
                Allocation a = ledger.debitRange(assetKey, d, finish - take, finish);
                if (a != null) {
                    allocations.add(a);
                    remaining -= take;
                    firstDayTouched = d;
                }
            }
            if (remaining <= 0) {
                break;
            }
            // More work to place: it can only continue on an earlier day if this day's run reached the shift
            // opening, or the window's. A run that stopped short means something is booked below, and stepping
            // over it would break the order in two.
            if (run <= 0 || run < finish - opens) {
                ledger.releaseAll(allocations);
                return null;
            }
            d = previousWorkingDay(assetKey, d, window);
            finish = (d >= 0) ? closeOf(assetKey, d, window) : 0L;
        }
        if (remaining > 0 || startsBeforeFloor(assetKey, firstDayTouched,
                allocations.get(allocations.size() - 1).getStartOffsetMillis())) {
            ledger.releaseAll(allocations);
            return null;
        }
        return Result.scheduled(firstDayTouched, day, allocations);
    }

    /**
     * The nearest working day before {@code day}, or a negative offset when none remains. A closed day is not an
     * obstacle, it is simply no time at all: weekends and holidays are stepped over without breaking the work.
     */
    private int previousWorkingDay(String assetKey, int day, DayWindow window) {
        int d = day - 1;
        while (d >= 0 && closeOf(assetKey, d, window) <= window.opens(d)) {
            d--;
        }
        return d;
    }

    /** Where a day closes for a placement: the machine's own close, or the window's when that is earlier. */
    private long closeOf(String assetKey, int day, DayWindow window) {
        return Math.min(ledger.gross(assetKey, day), window.closes(day));
    }

    /**
     * Place work on whichever of {@code candidates} can take the whole order and has the most room left.
     *
     * <p>Work assigned to a machine group runs on ONE of its machines, so the group is a list of candidates
     * rather than a bucket of summed hours. The emptiest machine is preferred: taking the first that fits
     * packs one machine solid and leaves its neighbour idle, which is the queueing this exists to remove.</p>
     *
     * <p>Ties break on asset id, so the same input produces the same plan on every run. A plan that differs
     * between runs on identical data is worse than one that is merely imperfect, because nothing about it can
     * be reproduced or explained.</p>
     *
     * @param candidates machines the work may run on, from {@link MrpCapacityLedger#membersOf}
     * @return the placement on the chosen machine, or the last infeasible result when none can take it
     */
    public Result scheduleBackwardOn(List<String> candidates, int endDayOffset, long endOffsetWithinDay,
            long amountMillis) {
        return scheduleBackwardOn(candidates, endDayOffset, endOffsetWithinDay, amountMillis, DayWindow.WHOLE_DAY);
    }

    /**
     * As {@link #scheduleBackwardOn(List, int, long, long)}, inside a day window.
     *
     * @param window the part of each day the work may use
     * @return the placement on the chosen machine, or the last infeasible result when none can take it
     */
    public Result scheduleBackwardOn(List<String> candidates, int endDayOffset, long endOffsetWithinDay,
            long amountMillis, DayWindow window) {
        Result lastFailure = Result.infeasible();
        for (String candidate : orderedByRoom(candidates, endDayOffset)) {
            Result r = scheduleBackward(candidate, endDayOffset, endOffsetWithinDay, amountMillis, window);
            if (r.isScheduled()) {
                return r;
            }
            lastFailure = r;
        }
        return lastFailure;
    }

    /** As {@link #scheduleBackwardOn}, for the forward (delay) direction. */
    public Result scheduleForwardOn(List<String> candidates, int startDayOffset, long amountMillis) {
        return scheduleForwardOn(candidates, startDayOffset, amountMillis, DayWindow.WHOLE_DAY);
    }

    /**
     * As {@link #scheduleForwardOn(List, int, long)}, inside a day window.
     *
     * @param window the part of each day the work may use
     * @return the placement on the chosen machine, or the last infeasible result when none can take it
     */
    public Result scheduleForwardOn(List<String> candidates, int startDayOffset, long amountMillis, DayWindow window) {
        Result lastFailure = Result.infeasible();
        for (String candidate : orderedByRoom(candidates, ledger.getHorizonDays() - 1)) {
            Result r = scheduleForward(candidate, startDayOffset, amountMillis, window);
            if (r.isScheduled()) {
                return r;
            }
            lastFailure = r;
        }
        return lastFailure;
    }

    /**
     * Candidates ordered emptiest-first up to {@code throughDay}, ties on asset id.
     *
     * <p>The comparison is total and never consults map iteration order, so the ordering — and therefore the
     * plan — is reproducible. Public because a caller that must commit to one machine before placing anything
     * — holding hours idle in front of an order waiting for its parts — has to choose the same machine this
     * would have chosen.</p>
     */
    public List<String> orderedByRoom(List<String> candidates, int throughDay) {
        int through = Math.min(Math.max(throughDay, 0), ledger.getHorizonDays() - 1);
        List<String> ordered = new ArrayList<>(candidates);
        if (ordered.size() > 1) {
            ordered.sort(Comparator
                    .comparingLong((String key) -> -ledger.windowUsableMillis(key, 0, through))
                    .thenComparing(Comparator.naturalOrder()));
        }
        return ordered;
    }

    /**
     * Place {@code amountMillis} of work on {@code assetKey} starting no earlier than {@code startDayOffset},
     * consuming remaining capacity forward toward the horizon.
     *
     * @param startDayOffset earliest day the work may occupy (negative is clamped to run start)
     * @param amountMillis work-time to place (≤ 0 is treated as a zero-duration success on the start day)
     * @return a {@link Result}; when it is not scheduled the ledger is unchanged
     */
    public Result scheduleForward(String assetKey, int startDayOffset, long amountMillis) {
        return scheduleForward(assetKey, startDayOffset, amountMillis, DayWindow.WHOLE_DAY);
    }

    /**
     * As {@link #scheduleForward(String, int, long)}, using only the part of each day the window allows. The work runs as
     * one unbroken block inside the window, carrying on only from the window's close on one day to its opening on the
     * next working day.
     *
     * @param window the part of each day the work may use
     * @return the placement, as {@link #scheduleForward(String, int, long)} gives it
     */
    public Result scheduleForward(String assetKey, int startDayOffset, long amountMillis, DayWindow window) {
        return placeForward(assetKey, startDayOffset, amountMillis, window::opens, window::closes);
    }

    /**
     * Hold placement back to a moment until {@link #clearStartFloor} is called: nothing is placed to start before the
     * given day, nor on that day before the work offset the function gives for the machine. A step of a routing
     * cannot begin before the step ahead of it finishes, and that finish is a moment within a day, not a whole day.
     *
     * @param dayOffset the day the moment falls on
     * @param workOffsetOn the moment as a work offset into that day, for each machine
     */
    public void startNoEarlierThan(int dayOffset, ToLongFunction<String> workOffsetOn) {
        floorDay = dayOffset;
        floorOffset = workOffsetOn;
    }

    /** Let placement start anywhere again. */
    public void clearStartFloor() {
        floorDay = -1;
        floorOffset = null;
    }

    /** Each day's opening for placement on a machine, held back on the floor's day to the floor's moment. */
    private IntToLongFunction heldBackOpens(String assetKey, IntToLongFunction opens) {
        if (floorOffset == null) {
            return opens;
        }
        int day = floorDay;
        long notBefore = floorOffset.applyAsLong(assetKey);
        return d -> d == day ? Math.max(opens.applyAsLong(d), notBefore) : opens.applyAsLong(d);
    }

    /** Whether work starting at this work offset on this day would begin before the floor. */
    private boolean startsBeforeFloor(String assetKey, int dayOffset, long startOffset) {
        return floorOffset != null
                && (dayOffset < floorDay || (dayOffset == floorDay && startOffset < floorOffset.applyAsLong(assetKey)));
    }

    /**
     * Place work forward as one unbroken block, at the earliest free moment it can run from without a gap: to the
     * close of that day's window and on from the opening of the next working day's, as {@link #scheduleBackward}
     * places it backward. A free stretch too short for the work, with work already booked after it, is left for a
     * job that fits it whole, since a job split around other work is set up twice (R11 of OFBIZ-13462).
     *
     * @param opens the work-offset each day's window opens at
     * @param closes the work-offset each day's window closes at, held to the machine's own close
     * @return a {@link Result}; when it is not scheduled the ledger is unchanged
     */
    private Result placeForward(String assetKey, int startDayOffset, long amountMillis, IntToLongFunction opens,
            IntToLongFunction closes) {
        int start = Math.max(Math.max(0, startDayOffset), floorDay);
        if (amountMillis <= 0) {
            return Result.scheduled(start, start, new ArrayList<>());
        }
        IntToLongFunction from = heldBackOpens(assetKey, opens);
        for (int day = start; day < ledger.getHorizonDays(); day++) {
            for (long[] free : ledger.freeRanges(assetKey, day, from.applyAsLong(day), closes.applyAsLong(day))) {
                Result placed = placeStartingAt(assetKey, day, free, amountMillis, from, closes);
                if (placed != null) {
                    return placed;
                }
            }
        }
        return Result.infeasible();
    }

    /**
     * Try to lay the work down from the start of one free stretch, carrying on to later days only where it can do so
     * without a gap.
     *
     * @return the placement, or null when the work cannot run unbroken from there - in which case nothing is booked
     */
    private Result placeStartingAt(String assetKey, int day, long[] free, long amountMillis, IntToLongFunction opens,
            IntToLongFunction closes) {
        List<Allocation> allocations = new ArrayList<>();
        long remaining = amountMillis;
        int d = day;
        long[] run = free;
        while (true) {
            long take = Math.min(run[1] - run[0], remaining);
            Allocation a = ledger.debitRange(assetKey, d, run[0], run[0] + take);
            if (a != null) {
                allocations.add(a);
                remaining -= take;
            }
            if (remaining <= 0) {
                return Result.scheduled(day, d, allocations);
            }
            // More to place: it can only carry on where this stretch runs to the close of the day's window, and from
            // the opening of the next working day's. Anything booked in between would split the job.
            int next = d + 1;
            while (next < ledger.getHorizonDays() && closeOf(assetKey, next, closes) <= opens.applyAsLong(next)) {
                next++;
            }
            List<long[]> onNext = (next < ledger.getHorizonDays())
                    ? ledger.freeRanges(assetKey, next, opens.applyAsLong(next), closes.applyAsLong(next)) : List.of();
            if (run[1] < closeOf(assetKey, d, closes) || onNext.isEmpty()
                    || onNext.get(0)[0] > Math.max(0L, opens.applyAsLong(next))) {
                ledger.releaseAll(allocations);
                return null;
            }
            d = next;
            run = onNext.get(0);
        }
    }

    /** Where a day's window closes for forward placement: the window's close, or the machine's own when earlier. */
    private long closeOf(String assetKey, int day, IntToLongFunction closes) {
        return Math.min(ledger.gross(assetKey, day), closes.applyAsLong(day));
    }

    /** Result of a scheduling attempt: whether it was placed, the day span touched, and the releasable debit set. */
    public static final class Result {
        private final boolean scheduled;
        private final int startDayOffset;
        private final int endDayOffset;
        private final List<Allocation> allocations;

        private Result(boolean scheduled, int startDayOffset, int endDayOffset, List<Allocation> allocations) {
            this.scheduled = scheduled;
            this.startDayOffset = startDayOffset;
            this.endDayOffset = endDayOffset;
            this.allocations = allocations;
        }

        static Result scheduled(int startDayOffset, int endDayOffset, List<Allocation> allocations) {
            return new Result(true, startDayOffset, endDayOffset, allocations);
        }

        static Result infeasible() {
            return new Result(false, -1, -1, new ArrayList<>());
        }

        public boolean isScheduled() {
            return scheduled;
        }

        /** Earliest day offset the work occupies (its start). -1 when not scheduled. */
        public int getStartDayOffset() {
            return startDayOffset;
        }

        /** Latest day offset the work occupies (its completion). -1 when not scheduled. */
        public int getEndDayOffset() {
            return endDayOffset;
        }

        /** The debits made — releasable as a unit by the caller (delay switch / cascade). Empty when infeasible. */
        public List<Allocation> getAllocations() {
            return allocations;
        }
    }
}
