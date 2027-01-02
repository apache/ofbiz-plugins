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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilValidate;

/**
 * In-memory, run-scoped capacity ledger for finite-capacity MRP.
 *
 * <p>Design intent:</p>
 * <ul>
 *   <li>Keyed <b>per fixed asset</b> (never per calendar) x <b>day offset from run start</b>.</li>
 *   <li>Pure primitive storage ({@code long[]} of consumed millis) — no entity engine, no boxing,
 *       no {@code Timestamp} churn — so it is safe on the per-order/per-day hot path and unit-testable
 *       without the OFBiz container.</li>
 *   <li>Machine-group pooling: the group's gross capacity is the sum of its member calendars, each member
 *       is aliased to the group ({@link #aliasAsset}), and a booking naming a member is charged to both.</li>
 * </ul>
 *
 * <p>This class holds no locks and is single-threaded — one instance lives as a local variable of a
 * single Constrained run, which is serialized per facility.</p>
 */
public final class MrpCapacityLedger {

    /** Working milliseconds in one 8-hour capacity day, matching MRP's existing day-based time model. */
    public static final long MILLIS_PER_WORK_DAY = 8L * 60L * 60L * 1000L;
    private static final long MILLIS_PER_CALENDAR_DAY = 24L * 60L * 60L * 1000L;

    private final long runStartDayMillis;
    private final int horizonDays;

    /** assetKey -> gross capacity millis per day offset (immutable once registered). */
    private final Map<String, long[]> grossByAsset = new HashMap<>();
    /** assetKey -> consumed millis per day offset (mutable). */
    private final Map<String, long[]> consumedByAsset = new HashMap<>();
    /** Millis past midnight each day's working window opens, so elapsed work can be reported as a clock time. */
    private final Map<String, long[]> shiftStartByAsset = new HashMap<>();
    /** Pool key -> how many machines it runs at once; absent means one. */
    private final Map<String, Integer> parallelismByAsset = new HashMap<>();
    /** Per-day machine counts for a pool whose members do not share a calendar. */
    private final Map<String, int[]> parallelismByDay = new HashMap<>();
    /** Member machine key -> the pool key holding its capacity; see {@link #aliasAsset}. */
    private final Map<String, String> aliases = new HashMap<>();
    /**
     * Pool key -> the machines it contains, sorted.
     *
     * <p>Kept apart from {@link #aliases} because the two answer different questions. The alias says whose
     * aggregate a booking is charged to; this says which machines work naming the pool may actually run on.
     * Sorted on entry so member selection breaks ties reproducibly — a plan that differs between runs on
     * identical data is worse than one that is merely imperfect.</p>
     */
    private final Map<String, List<String>> membersByPool = new HashMap<>();
    /**
     * assetKey -> day offset -> the ranges booked on that day, in work-offset space and kept sorted and
     * non-overlapping.
     *
     * <p>A running total of consumed millis says how much of a day is gone but not <b>where</b>, and "where"
     * is what a due date needs: an order that must finish at 16:00 has to land on the hours before 16:00, not
     * merely on some 315 minutes of that day. With only a total, every booking packs upward from the shift
     * opening, so an order finishes as early as the machine allows rather than as late as its promise permits,
     * and the order behind it cannot see which hours are actually free.</p>
     *
     * <p>Offsets are <b>work</b> millis, matching {@link Allocation#getStartOffsetMillis}. Parallelism is
     * constant within a day, so dividing an offset by it converts to the clock — the same conversion every
     * rendered date already uses — which keeps this usable for a machine group as well as a single machine.</p>
     */
    private final Map<String, Map<Integer, List<long[]>>> bookedByAsset = new HashMap<>();

    /**
     * @param runStartEpochMillis epoch millis of the run's start-of-day (day offset 0)
     * @param horizonDays number of day buckets in the planning horizon (must be &gt; 0)
     */
    public MrpCapacityLedger(long runStartEpochMillis, int horizonDays) {
        if (horizonDays <= 0) {
            throw new IllegalArgumentException("horizonDays must be > 0, got " + horizonDays);
        }
        // Normalize to start-of-day so day-offset arithmetic is stable regardless of the run's clock time.
        this.runStartDayMillis = floorToDay(runStartEpochMillis);
        this.horizonDays = horizonDays;
    }

    /** @return number of day buckets in this ledger's horizon. */
    public int getHorizonDays() {
        return horizonDays;
    }

    /**
     * Convert an absolute instant to a day offset from run start, counting real local days.
     *
     * <p>A local day is 23 or 25 hours long across a daylight-saving change, so dividing the elapsed
     * milliseconds by a fixed 24 hours mis-indexes every bucket past such a change. The flat division is kept as
     * a first guess — it is never more than a day out — and the true day boundary decides.</p>
     *
     * @return day offset, or -1 if before run start or beyond the horizon.
     */
    public int dayOffset(long epochMillis) {
        long floored = floorToDay(epochMillis);
        if (floored < runStartDayMillis) {
            return -1;
        }
        int estimate = (int) ((floored - runStartDayMillis) / MILLIS_PER_CALENDAR_DAY);
        int offset = estimate;
        for (int candidate = Math.max(0, estimate - 1); candidate <= estimate + 1; candidate++) {
            if (dayStartMillis(candidate) == floored) {
                offset = candidate;
                break;
            }
        }
        return (offset >= horizonDays) ? -1 : offset;
    }

    /** Local midnight of a day offset, walked through the calendar so a daylight-saving change cannot shift it. */
    private long dayStartMillis(int dayOffset) {
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(runStartDayMillis);
        cursor.add(Calendar.DAY_OF_MONTH, dayOffset);
        return floorToDay(cursor.getTimeInMillis());
    }

    /**
     * Start of the day containing this instant, in the server's own time zone — the zone the shop calendars are
     * written in, so a day bucket lines up with a local working day rather than straddling two of them. Flooring
     * on UTC instead would shift every local shift start (say 08:30) added to that boundary by the zone's offset.
     */
    static long floorToDay(long epochMillis) {
        return UtilDateTime.getDayStart(new Timestamp(epochMillis)).getTime();
    }

    /**
     * Register (or replace) an asset's gross daily capacity across the horizon, and when each day's working window
     * opens, so a schedule can report the wall-clock moment work finishes. Values are copied. A day with 0 gross
     * (weekend, holiday, exception day) is simply unavailable.
     *
     * @param assetKey fixed asset id (or group id)
     * @param grossMillisByDay gross capacity millis indexed by day offset; length may differ from the
     *        horizon (extra entries ignored, missing entries treated as 0)
     * @param shiftStartMillisByDay millis-past-midnight the shift opens, indexed by day offset; null for none
     */
    public void registerAsset(String assetKey, long[] grossMillisByDay, long[] shiftStartMillisByDay) {
        grossByAsset.put(assetKey, Arrays.copyOf(grossMillisByDay, horizonDays));
        consumedByAsset.computeIfAbsent(assetKey, k -> new long[horizonDays]);
        if (shiftStartMillisByDay != null) {
            shiftStartByAsset.put(assetKey, Arrays.copyOf(shiftStartMillisByDay, horizonDays));
        }
    }

    /**
     * Point one asset key at another so both draw on a single capacity timeline.
     *
     * <p>Used for machine pools: a routing task naming the pool and one naming a member machine must contend for
     * the same hours, because a pool that is busy leaves none of its members free. As two separate buckets the same
     * machine-hour could be booked twice, each within its own gross, and nothing would detect the conflict.</p>
     *
     * @param alias the key callers may use (a member machine)
     * @param canonical the key that actually holds the capacity (its pool)
     */
    public void aliasAsset(String alias, String canonical) {
        if (alias == null || canonical == null || alias.equals(canonical)) {
            return;
        }
        aliases.put(alias, canonical);
    }

    /** Record the machines a pool contains; see {@link #membersOf}. */
    public void registerMembers(String poolKey, List<String> memberKeys) {
        if (poolKey == null || UtilValidate.isEmpty(memberKeys)) {
            return;
        }
        List<String> sorted = new ArrayList<>(memberKeys);
        // Sorted here rather than at every selection, so the tiebreak is a property of the ledger and cannot
        // be forgotten by a caller.
        Collections.sort(sorted);
        membersByPool.put(poolKey, Collections.unmodifiableList(sorted));
    }

    /**
     * The machines work naming this key may run on: a pool's members, otherwise the key itself.
     *
     * <p>Returning a single-element list for a lone machine is what lets placement take one code path. A
     * routing naming one machine of a pool is then a candidate list of one, which is how named-member
     * exclusivity holds without a special case.</p>
     */
    public List<String> membersOf(String assetKey) {
        return membersByPool.getOrDefault(assetKey, Collections.singletonList(assetKey));
    }

    /** The key that actually holds an asset's capacity: its pool when it belongs to one, otherwise itself. */
    private String resolve(String assetKey) {
        return aliases.getOrDefault(assetKey, assetKey);
    }

    /** One key's value for a day from a per-day store, or 0 when the key is absent or the day out of range. */
    private long valueOn(Map<String, long[]> byAsset, String assetKey, int dayOffset) {
        long[] values = byAsset.get(assetKey);
        return (values == null || dayOffset < 0 || dayOffset >= horizonDays) ? 0L : values[dayOffset];
    }

    /** @return millis past midnight when the asset's working window opens on that day (0 if unknown). */
    public long shiftStart(String assetKey, int dayOffset) {
        return valueOn(shiftStartByAsset, assetKey, dayOffset);
    }

    /** @return true if the asset participates in capacity accounting (has been registered). */
    public boolean isTracked(String assetKey) {
        return grossByAsset.containsKey(assetKey);
    }

    /** @return gross capacity millis for the asset/day, or 0 if untracked/out of range. */
    public long gross(String assetKey, int dayOffset) {
        return valueOn(grossByAsset, assetKey, dayOffset);
    }

    /**
     * @return already-consumed millis for this key's own day (0 if untracked/out of range)
     *
     * <p>This key's own, not its pool's, consistent with {@link #gross}, {@link #usable} and
     * {@link #shiftStart}, none of which follow the alias. A group's aggregate is read by naming the group.</p>
     */
    public long consumed(String assetKey, int dayOffset) {
        return valueOn(consumedByAsset, assetKey, dayOffset);
    }

    /**
     * Remaining usable capacity for the asset/day.
     * @return {@code max(0, gross - consumed)}; 0 for an untracked asset or an out-of-range day.
     */
    public long usable(String assetKey, int dayOffset) {
        // A machine is held to its OWN day, and to nothing else. Its pool's remainder is not a second ceiling:
        // a pool's gross is the sum of its members' calendars, so members each kept inside their own day can
        // never between them exceed it. Consulting the pool here would make a whole group behave as one machine.
        //
        // The same expression is correct for a pool key itself, whose gross is that sum and whose consumed is
        // the aggregate - which is what requirement sizing reads through windowUsableMillis.
        return Math.max(0L, gross(assetKey, dayOffset) - consumed(assetKey, dayOffset));
    }

    /**
     * How many machines this key can run at once: a pool's member count, otherwise one.
     *
     * <p>Capacity and elapsed time are different things once work runs in parallel. A pool of two machines offers
     * 16 hours of work across an 8-hour shift, so its gross is 16 h but its window is still 8 h of clock time.
     * Callers turning work measured on the pool key into a clock time must divide by this, or the pool's day
     * appears to run into the night.</p>
     *
     * <p>Planned work placed on a pool runs on ONE of its machines ({@link MrpCapacityScheduler#scheduleBackwardOn}),
     * so its allocations carry that member's key and elapse at one machine's rate. The pool's count governs only
     * dates read off the pool key itself, such as an open production run booked against the group.</p>
     */
    public int parallelism(String assetKey, int dayOffset) {
        // Looked up on the key ITSELF, never through the pool alias: a member runs at one machine's rate. The
        // alias governs CAPACITY - a member's hours come out of the pool, so nothing else can claim them - but
        // not the clock.
        int[] perDay = parallelismByDay.get(assetKey);
        if (perDay != null && dayOffset >= 0 && dayOffset < perDay.length && perDay[dayOffset] > 0) {
            return perDay[dayOffset];
        }
        Integer n = parallelismByAsset.get(assetKey);
        return (n == null || n < 1) ? 1 : n;
    }

    /** Record how many machines a pool runs in parallel on every day; see {@link #parallelism}. */
    public void setParallelism(String assetKey, int machines) {
        if (assetKey != null && machines > 1) {
            parallelismByAsset.put(assetKey, machines);
        }
    }

    /**
     * Record how many of a pool's machines actually work on EACH day.
     *
     * <p>A pool's members need not share a calendar. Taking the member count as the divisor on every day makes a
     * pool of two look half as long as it is whenever only one of them works: gross is that one machine's shift,
     * but dividing by two puts the close at midday.</p>
     */
    public void setParallelism(String assetKey, int[] machinesPerDay) {
        if (assetKey != null && machinesPerDay != null) {
            parallelismByDay.put(assetKey, machinesPerDay.clone());
        }
    }

    /**
     * Total remaining usable capacity for an asset across an inclusive day-offset window — the capacity a
     * node could still draw on to be finished within that window. Used by the order-based engine's
     * bottleneck sizing to turn remaining machine time into a producible-unit ceiling. The window is clamped
     * to [0, horizon); an inverted window (from &gt; to) yields 0.
     */
    public long windowUsableMillis(String assetKey, int fromDayOffset, int toDayOffset) {
        int from = Math.max(0, fromDayOffset);
        int to = Math.min(horizonDays - 1, toDayOffset);
        long total = 0L;
        for (int d = from; d <= to; d++) {
            total += usable(assetKey, d);
        }
        return total;
    }

    /**
     * Consume capacity on the asset/day as one booking, and record the allocation so it can be released as a unit.
     * The booking takes the earliest free stretch of the named machine's own day that holds it whole. Overbooking
     * (consuming beyond usable) is permitted: with no stretch long enough, the booking follows the machine's last
     * one and leaves {@code consumed &gt; gross}; callers detect and report such conflicts.
     *
     * @return the recorded {@link Allocation}, or {@code null} if the asset is untracked or the day is
     *         out of range (nothing consumed)
     */
    public Allocation debit(String assetKey, int dayOffset, long millis) {
        String pool = resolve(assetKey);
        long[] c = consumedByAsset.get(pool);
        if (c == null || dayOffset < 0 || dayOffset >= horizonDays || millis <= 0) {
            return null;
        }
        if (isPool(assetKey)) {
            // A group's own bookings are kept in its pooled work time, which its machines' hours do not follow.
            return debitRange(assetKey, dayOffset, c[dayOffset], c[dayOffset] + millis);
        }
        // A machine's own hours, never the total of its group: the group's other machines booking their hours
        // leaves this one's day as free as it was.
        long from = 0L;
        for (long[] r : obstacles(assetKey, dayOffset)) {
            if (r[0] - from >= millis) {
                break;
            }
            from = Math.max(from, r[1]);
        }
        return debitRange(assetKey, dayOffset, from, from + millis);
    }

    /**
     * The free stretches of the named machine's own day between two moments of its working window, in the order of
     * the day: the hours no booking on this machine holds, whatever its group's other machines have booked.
     *
     * @param fromOffset work-offset the stretches may start at (inclusive)
     * @param toOffset work-offset they must end by (exclusive), held to the day's gross capacity
     * @return each stretch as its start and end offsets; empty for an untracked asset or an out-of-range day
     */
    public List<long[]> freeRanges(String assetKey, int dayOffset, long fromOffset, long toOffset) {
        List<long[]> free = new ArrayList<>();
        if (!isTracked(assetKey) || dayOffset < 0 || dayOffset >= horizonDays) {
            return free;
        }
        long close = Math.min(toOffset, gross(assetKey, dayOffset));
        long cursor = Math.max(0L, fromOffset);
        for (long[] r : obstacles(assetKey, dayOffset)) {
            if (cursor >= close) {
                break;
            }
            long end = Math.min(r[0], close);
            if (end > cursor) {
                free.add(new long[] {cursor, end});
            }
            cursor = Math.max(cursor, r[1]);
        }
        if (cursor < close) {
            free.add(new long[] {cursor, close});
        }
        return free;
    }

    /** Whether a key is a group of machines, whose capacity is the sum of its members' days. */
    private boolean isPool(String assetKey) {
        return membersByPool.containsKey(assetKey) || aliases.containsValue(assetKey);
    }

    /**
     * Consume an explicit range of a day's working window, rather than whatever comes next after the work
     * already booked. This is what lets an order be placed to finish at its due moment: the caller has worked
     * out which hours it needs, and books exactly those.
     *
     * @param fromOffset work-offset the booking starts at (inclusive), clamped at 0
     * @param toOffset work-offset it ends at (exclusive)
     * @return the recorded {@link Allocation}, or {@code null} if the asset is untracked, the day is out of
     *         range, or the range is empty
     */
    public Allocation debitRange(String assetKey, int dayOffset, long fromOffset, long toOffset) {
        String pool = resolve(assetKey);
        long[] c = consumedByAsset.get(pool);
        if (c == null || dayOffset < 0 || dayOffset >= horizonDays) {
            return null;
        }
        long from = Math.max(0L, fromOffset);
        long millis = toOffset - from;
        if (millis <= 0) {
            return null;
        }
        c[dayOffset] += millis;
        // A booking naming one machine of a pool is charged twice over: to the pool, so nothing else can claim
        // those hours, and to the machine itself, so it cannot be booked again while it is busy. The range is
        // recorded on both for the same reason.
        record(pool, dayOffset, from, from + millis);
        long[] own = pool.equals(assetKey) ? null : consumedByAsset.get(assetKey);
        if (own != null) {
            own[dayOffset] += millis;
            record(assetKey, dayOffset, from, from + millis);
        }
        // Carries the NAMED key, not the pool's: the clock is read off the machine the work actually runs on.
        return new Allocation(assetKey, dayOffset, millis, from);
    }

    /** Remember a booked range against one key, keeping the day's list sorted by start offset. */
    private void record(String key, int dayOffset, long from, long to) {
        List<long[]> ranges = bookedByAsset.computeIfAbsent(key, k -> new HashMap<>())
                .computeIfAbsent(dayOffset, d -> new ArrayList<>());
        int at = 0;
        while (at < ranges.size() && ranges.get(at)[0] < from) {
            at++;
        }
        ranges.add(at, new long[] {from, to});
    }

    /** Forget a booked range against one key. Only an exact match is removed, so a release cannot invent free time. */
    private void forget(String key, int dayOffset, long from, long to) {
        List<long[]> ranges = bookedOn(key, dayOffset);
        for (int i = 0; i < ranges.size(); i++) {
            if (ranges.get(i)[0] == from && ranges.get(i)[1] == to) {
                ranges.remove(i);
                return;
            }
        }
    }

    /** The ranges booked on a day against this key alone, sorted by start offset; never null. */
    private List<long[]> bookedOn(String key, int dayOffset) {
        Map<Integer, List<long[]>> byDay = bookedByAsset.get(key);
        List<long[]> ranges = (byDay == null) ? null : byDay.get(dayOffset);
        return (ranges == null) ? List.of() : ranges;
    }

    /**
     * How much unbroken free time sits immediately before {@code endOffset} on this asset and day.
     *
     * <p>Unbroken is the point: a job is never split, so what it needs is a single run of free time, not a
     * total. Only this machine's own bookings are obstacles — see {@link #obstacles}.</p>
     *
     * @return the length of the free run ending at {@code endOffset}, zero if that moment is itself booked
     */
    public long freeRunEndingAt(String assetKey, int dayOffset, long endOffset) {
        long limit = Math.min(endOffset, gross(assetKey, dayOffset));
        if (limit <= 0) {
            return 0L;
        }
        long from = 0L;
        for (long[] r : obstacles(assetKey, dayOffset)) {
            // A booking that reaches the moment we want to finish at leaves no run before it at all.
            if (r[0] < limit && r[1] >= limit) {
                return 0L;
            }
            // Otherwise the nearest booking below sets where the free run can begin.
            if (r[1] <= limit && r[1] > from) {
                from = r[1];
            }
        }
        return Math.max(0L, limit - from);
    }

    /**
     * Whether a range of one day's working window lies inside the window and is booked by nothing on this key.
     *
     * <p>A resource held alongside a machine (a simultaneous resource) must be free for exactly the hours the
     * machine works, not merely have that much time left somewhere in the day.</p>
     *
     * @param fromOffset work-offset the range starts at (inclusive)
     * @param toOffset work-offset it ends at (exclusive)
     * @return false for an untracked key, an empty range or one running past the day's gross capacity
     */
    public boolean isFreeRange(String assetKey, int dayOffset, long fromOffset, long toOffset) {
        if (fromOffset < 0L || toOffset <= fromOffset || toOffset > gross(assetKey, dayOffset)) {
            return false;
        }
        for (long[] r : obstacles(assetKey, dayOffset)) {
            if (r[0] < toOffset && r[1] > fromOffset) {
                return false;
            }
        }
        return true;
    }

    /**
     * The latest moment strictly below {@code endOffset} at which a run of free time ends — that is, the top
     * of the next free region down. Used to try successively earlier finishes when the latest one cannot take
     * a whole job.
     *
     * @return that offset, or -1 when no free time remains below
     */
    public long previousFreeEndBelow(String assetKey, int dayOffset, long endOffset) {
        long limit = Math.min(endOffset, gross(assetKey, dayOffset));
        long best = -1L;
        for (long[] r : obstacles(assetKey, dayOffset)) {
            // The start of a booked range is the end of the free run below it.
            if (r[0] < limit && r[0] > best) {
                best = r[0];
            }
        }
        return best > 0L ? best : -1L;
    }

    /**
     * Everything that blocks this machine on this day: its own bookings, and nothing else.
     *
     * <p>A member's booking is charged to its pool's aggregate as well as to itself, but the pool's ranges are
     * <b>not</b> obstacles here. Treating them as obstacles is what made two orders queue on a group that had
     * a machine standing idle — work on one machine appeared, through the pool, to occupy its neighbour.</p>
     *
     * <p>A machine cannot be overbooked by this. A pool's gross is the sum of its members' calendars, and
     * {@link #usable} holds each member inside its own day, so the members' bookings can never exceed the
     * pool's total.</p>
     */
    private List<long[]> obstacles(String assetKey, int dayOffset) {
        return bookedOn(assetKey, dayOffset);
    }

    private static void giveBack(long[] consumed, int dayOffset, long millis) {
        if (consumed != null && dayOffset >= 0 && dayOffset < consumed.length) {
            consumed[dayOffset] = Math.max(0L, consumed[dayOffset] - millis);
        }
    }

    /** Reverse a single allocation (used by the delay switch and the cascade re-schedule). */
    public void release(Allocation alloc) {
        if (alloc == null) {
            return;
        }
        String pool = resolve(alloc.assetKey);
        long from = alloc.startOffsetMillis;
        long to = from + alloc.millis;
        giveBack(consumedByAsset.get(pool), alloc.dayOffset, alloc.millis);
        forget(pool, alloc.dayOffset, from, to);
        if (!pool.equals(alloc.assetKey)) {
            giveBack(consumedByAsset.get(alloc.assetKey), alloc.dayOffset, alloc.millis);
            forget(alloc.assetKey, alloc.dayOffset, from, to);
        }
    }

    /** Reverse a batch of allocations (an order's whole debit set). */
    public void releaseAll(List<Allocation> allocs) {
        if (allocs == null) {
            return;
        }
        for (Allocation a : allocs) {
            release(a);
        }
    }

    /** A single unit of consumed capacity, releasable as part of an order's debit set. */
    public static final class Allocation {
        private final String assetKey;
        private final int dayOffset;
        private final long millis;
        /** Working time already booked on that day before this allocation — where within the shift it begins. */
        private final long startOffsetMillis;

        Allocation(String assetKey, int dayOffset, long millis, long startOffsetMillis) {
            this.assetKey = assetKey;
            this.dayOffset = dayOffset;
            this.millis = millis;
            this.startOffsetMillis = startOffsetMillis;
        }

        /** Working time already booked that day before this allocation starts. */
        public long getStartOffsetMillis() {
            return startOffsetMillis;
        }

        /** Working time this allocation books. */
        public long getMillis() {
            return millis;
        }

        /** Working time booked that day by the end of this allocation. */
        public long getEndOffsetMillis() {
            return startOffsetMillis + millis;
        }

        public String getAssetKey() {
            return assetKey;
        }

        public int getDayOffset() {
            return dayOffset;
        }
    }
}
