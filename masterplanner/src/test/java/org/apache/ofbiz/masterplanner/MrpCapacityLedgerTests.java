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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

import org.apache.ofbiz.masterplanner.MrpCapacityLedger.Allocation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpCapacityLedger}. Pure JUnit — no OFBiz container required.
 * These lock down the primitive capacity arithmetic the finite scheduler depends on:
 * day-offset mapping, gross/consumed/usable, debit/release as a unit, and overbook detection.
 */
public final class MrpCapacityLedgerTests {

    private static final long MS_DAY = 24L * 60L * 60L * 1000L;
    private static final long EIGHT_H = MrpCapacityLedger.MILLIS_PER_WORK_DAY; // 28_800_000
    // A fixed, timezone-agnostic run start (already floored to a day boundary): 2026-01-01T00:00:00Z.
    private static final long RUN_START = 1767225600000L;
    private static final int HORIZON = 10;

    private MrpCapacityLedger ledger;

    /**
     * Day buckets must count real local days, not fixed 24-hour blocks. A local day is 23 hours long when the
     * clocks go forward, so dividing elapsed milliseconds by 24 hours puts every day after the change into the
     * previous bucket — and because shift openings are measured from a bucket's start, every clock time reported
     * beyond it would be an hour out too. Run in a zone that actually observes the change, since the server's own
     * zone may not.
     */
    @Test
    public void dayOffsetsCountRealLocalDaysAcrossADaylightSavingChange() {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
            Calendar start = Calendar.getInstance();
            start.clear();
            start.set(2026, Calendar.MARCH, 6, 0, 0, 0); // clocks go forward on Sunday 8 March
            MrpCapacityLedger acrossDst = new MrpCapacityLedger(start.getTimeInMillis(), HORIZON);

            Calendar cursor = Calendar.getInstance();
            cursor.setTimeInMillis(start.getTimeInMillis());
            for (int day = 0; day < HORIZON; day++) {
                assertEquals(day, acrossDst.dayOffset(cursor.getTimeInMillis()),
                        "local midnight of day " + day + " (" + cursor.getTime() + ") must map to bucket "
                        + day);
                // Midday of the same local day belongs to the same bucket, transition or not.
                assertEquals(day,
                        acrossDst.dayOffset(cursor.getTimeInMillis() + 12L * 60L * 60L * 1000L),
                        "midday of day " + day + " must map to bucket " + day);
                cursor.add(Calendar.DAY_OF_MONTH, 1);
            }
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @BeforeEach
    public void setUp() {
        ledger = new MrpCapacityLedger(RUN_START, HORIZON);
        // CNC-01 open 8h/day on offsets 0..4, closed 5..6 (weekend), open 7..9.
        long[] gross = new long[HORIZON];
        for (int d = 0; d < HORIZON; d++) {
            gross[d] = (d == 5 || d == 6) ? 0L : EIGHT_H;
        }
        ledger.registerAsset("CNC-01", gross, null);
    }

    // ---- construction ----

    @Test
    public void zeroHorizonRejected() {
        assertThrows(IllegalArgumentException.class, () -> new MrpCapacityLedger(RUN_START, 0));
    }

    @Test
    public void negativeHorizonRejected() {
        assertThrows(IllegalArgumentException.class, () -> new MrpCapacityLedger(RUN_START, -3));
    }

    // ---- day-offset math ----

    @Test
    public void dayOffsetAtRunStartIsZero() {
        assertEquals(0, ledger.dayOffset(RUN_START));
    }

    @Test
    public void dayOffsetIgnoresIntradayTime() {
        assertEquals(0, ledger.dayOffset(RUN_START + 13L * 60 * 60 * 1000));
        assertEquals(1, ledger.dayOffset(RUN_START + MS_DAY + 60000L));
    }

    @Test
    public void dayOffsetBeforeRunStartIsMinusOne() {
        // Day buckets are floored in the server's own time zone, matching the shop calendars, so an instant only
        // moments before the run can still belong to the run's first LOCAL day (RUN_START is a UTC midnight, which
        // is mid-morning or mid-evening elsewhere). A whole day earlier is unambiguously before the run.
        assertEquals(-1, ledger.dayOffset(RUN_START - MS_DAY));
    }

    @Test
    public void dayOffsetBeyondHorizonIsMinusOne() {
        assertEquals(-1, ledger.dayOffset(RUN_START + HORIZON * MS_DAY));
        assertEquals(HORIZON - 1, ledger.dayOffset(RUN_START + (HORIZON - 1) * MS_DAY));
    }

    // ---- gross / consumed / usable ----

    @Test
    public void freshAssetUsableEqualsGross() {
        assertEquals(EIGHT_H, ledger.usable("CNC-01", 0));
        assertEquals(0L, ledger.usable("CNC-01", 5));
    }

    @Test
    public void untrackedAssetHasNoCapacity() {
        assertFalse(ledger.isTracked("NO-SUCH"));
        assertEquals(0L, ledger.gross("NO-SUCH", 0));
        assertEquals(0L, ledger.usable("NO-SUCH", 0));
        assertNull(ledger.debit("NO-SUCH", 0, EIGHT_H));
    }

    @Test
    public void registerAssetTruncatesLongerThanHorizonAndPadsShorter() {
        long[] shortGross = {EIGHT_H, EIGHT_H};
        ledger.registerAsset("MILL-02", shortGross, null);
        assertEquals(EIGHT_H, ledger.gross("MILL-02", 1));
        assertEquals(0L, ledger.gross("MILL-02", 2));
    }

    // ---- debit / release ----

    @Test
    public void debitReducesUsableAndIsRecorded() {
        Allocation a = ledger.debit("CNC-01", 0, 6L * 60 * 60 * 1000);
        assertEquals(6L * 60 * 60 * 1000, a.getEndOffsetMillis() - a.getStartOffsetMillis());
        assertEquals("CNC-01", a.getAssetKey());
        assertEquals(0, a.getDayOffset());
        assertEquals(2L * 60 * 60 * 1000, ledger.usable("CNC-01", 0));
    }

    @Test
    public void releaseRestoresCapacity() {
        Allocation a = ledger.debit("CNC-01", 0, EIGHT_H);
        assertEquals(0L, ledger.usable("CNC-01", 0));
        ledger.release(a);
        assertEquals(EIGHT_H, ledger.usable("CNC-01", 0));
    }

    @Test
    public void releaseAllRestoresWholeOrder() {
        List<Allocation> order = new ArrayList<>();
        order.add(ledger.debit("CNC-01", 0, EIGHT_H));
        order.add(ledger.debit("CNC-01", 1, 4L * 60 * 60 * 1000));
        assertEquals(0L, ledger.usable("CNC-01", 0));
        ledger.releaseAll(order);
        assertEquals(EIGHT_H, ledger.usable("CNC-01", 0));
        assertEquals(EIGHT_H, ledger.usable("CNC-01", 1));
    }

    @Test
    public void debitIgnoresNonPositiveAndOutOfRange() {
        assertNull(ledger.debit("CNC-01", 0, 0L));
        assertNull(ledger.debit("CNC-01", 0, -5L));
        assertNull(ledger.debit("CNC-01", -1, EIGHT_H));
        assertNull(ledger.debit("CNC-01", HORIZON, EIGHT_H));
        assertEquals(EIGHT_H, ledger.usable("CNC-01", 0));
    }

    @Test
    public void releaseNullIsNoOp() {
        ledger.release(null);
        ledger.releaseAll(null);
        assertEquals(EIGHT_H, ledger.usable("CNC-01", 0));
    }

    @Test
    public void usableNeverNegativeAfterOverbook() {
        ledger.debit("CNC-01", 0, EIGHT_H + 3L * 60 * 60 * 1000);
        assertEquals(0L, ledger.usable("CNC-01", 0));
    }

    // ---- overbooking ----

    /** Whether any day of these keys has more booked than it offers. */
    private static boolean overbooked(MrpCapacityLedger led, String... assetKeys) {
        for (String key : assetKeys) {
            for (int d = 0; d < led.getHorizonDays(); d++) {
                if (led.consumed(key, d) > led.gross(key, d)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Test
    public void noOverbookingWhenWithinCapacity() {
        ledger.debit("CNC-01", 0, EIGHT_H);
        ledger.debit("CNC-01", 1, 5L * 60 * 60 * 1000);
        assertFalse(overbooked(ledger, "CNC-01"));
    }

    @Test
    public void anOverbookKeepsItsAmount() {
        ledger.debit("CNC-01", 0, EIGHT_H);
        ledger.debit("CNC-01", 0, 2L * 60 * 60 * 1000);
        assertEquals(EIGHT_H, ledger.gross("CNC-01", 0));
        assertEquals(EIGHT_H + 2L * 60 * 60 * 1000, ledger.consumed("CNC-01", 0));
    }

    @Test
    public void releaseClearsAnOverbook() {
        ledger.debit("CNC-01", 0, EIGHT_H);
        Allocation over = ledger.debit("CNC-01", 0, 2L * 60 * 60 * 1000);
        assertTrue(overbooked(ledger, "CNC-01"));
        ledger.release(over);
        assertFalse(overbooked(ledger, "CNC-01"));
    }

    // ---- windowUsableMillis (order-based sizing) ----

    @Test
    public void windowUsableSumsRemainingCapacityAcrossDays() {
        // Days 0..4 open (8h each) = 40h; days 5,6 weekend (0). Consume 6h on day 0.
        ledger.debit("CNC-01", 0, 6L * 60 * 60 * 1000);
        long expected = (2L + 8 + 8 + 8 + 8) * 60 * 60 * 1000; // day0 leftover 2h + days1..4
        assertEquals(expected, ledger.windowUsableMillis("CNC-01", 0, 6)); // weekend contributes 0
    }

    @Test
    public void windowUsableClampsToHorizonAndHandlesInvertedWindow() {
        assertEquals(0L, ledger.windowUsableMillis("CNC-01", 5, 3)); // inverted -> 0
        // Beyond-horizon end clamps; days 7..9 are open (3 x 8h).
        assertEquals(3L * EIGHT_H, ledger.windowUsableMillis("CNC-01", 7, 99));
    }

    @Test
    public void windowUsableUntrackedAssetIsZero() {
        assertEquals(0L, ledger.windowUsableMillis("NO-SUCH", 0, 9));
    }

    /**
     * A routing task naming ONE machine of a pool runs at one machine's rate, and the hours it takes are gone
     * from the pool — but the pool itself still runs its own work at the pooled rate.
     *
     * <p>The alias governs CAPACITY, not the clock. Resolving it for parallelism too made a job on a named
     * machine elapse at the pool's divided rate, so a named job ran at twice speed on a pool of two while
     * occupying only one machine.</p>
     */
    @Test
    public void workOnANamedMemberElapsesAtOneMachinesRateButStillConsumesThePool() {
        MrpCapacityLedger pooled = new MrpCapacityLedger(RUN_START, HORIZON);
        long[] memberDay = new long[HORIZON];
        long[] poolDay = new long[HORIZON];
        java.util.Arrays.fill(memberDay, EIGHT_H);
        java.util.Arrays.fill(poolDay, 2L * EIGHT_H); // two machines, so twice the work in one shift
        pooled.registerAsset("LATHE_POOL", poolDay, null);
        pooled.registerAsset("LATHE_1", memberDay, null);
        pooled.setParallelism("LATHE_POOL", 2);
        pooled.aliasAsset("LATHE_1", "LATHE_POOL");

        assertEquals(2, pooled.parallelism("LATHE_POOL", 0), "the pool runs two machines at once");
        assertEquals(1, pooled.parallelism("LATHE_1", 0),
                "one named machine is one machine, however big its pool is");

        // Booking the named machine takes those hours off the pool, so nothing else can claim them.
        pooled.debit("LATHE_1", 0, EIGHT_H);
        assertEquals(EIGHT_H, pooled.usable("LATHE_POOL", 0),
                "the pool has one machine's day left after the other is claimed");
        assertEquals(0L, pooled.usable("LATHE_1", 0),
                "and the named machine has nothing left of its own day");
    }

    /**
     * A pool reports the machines it contains, and a lone machine reports itself.
     *
     * <p>Work assigned to a machine group runs on ONE of its machines, so placement needs the membership, not
     * merely the summed hours. A plain machine answering with itself is what lets placement take a single code
     * path: a routing naming one machine of a group is simply a candidate list of one.</p>
     */
    @Test
    public void aPoolReportsItsMembersAndAPlainAssetReportsItself() {
        MrpCapacityLedger led = new MrpCapacityLedger(RUN_START, 5);
        long[] gross = new long[5];
        java.util.Arrays.fill(gross, EIGHT_H);
        led.registerAsset("PRESS-01", gross, null);
        led.registerAsset("PRESS-02", gross, null);
        led.registerAsset("PRESS-POOL", gross, null);
        led.registerMembers("PRESS-POOL", List.of("PRESS-01", "PRESS-02"));

        assertEquals(List.of("PRESS-01", "PRESS-02"), led.membersOf("PRESS-POOL"));
        assertEquals(List.of("PRESS-01"), led.membersOf("PRESS-01"),
                "a machine that is nobody's pool stands for itself");
        assertEquals(List.of("NO-SUCH"), led.membersOf("NO-SUCH"),
                "an asset the ledger never saw still answers, so a stray machine cannot NPE");
    }

    /** A two-machine group on {@code led}: P1 and P2 of eight hours each, POOL holding their sum. */
    private static MrpCapacityLedger groupOfTwo(int horizon) {
        MrpCapacityLedger led = new MrpCapacityLedger(RUN_START, horizon);
        long[] member = new long[horizon];
        long[] pool = new long[horizon];
        java.util.Arrays.fill(member, EIGHT_H);
        java.util.Arrays.fill(pool, 2L * EIGHT_H);
        led.registerAsset("P1", member.clone(), null);
        led.registerAsset("P2", member.clone(), null);
        led.registerAsset("POOL", pool, null);
        led.setParallelism("POOL", 2);
        led.aliasAsset("P1", "POOL");
        led.aliasAsset("P2", "POOL");
        led.registerMembers("POOL", List.of("P1", "P2"));
        return led;
    }

    /**
     * Booking one machine of a group must not make its neighbour look busy.
     *
     * <p>The group's bucket stays the aggregate that requirement sizing reads, so a member's booking is still
     * charged to it. What must NOT happen is the group's ranges acting as obstacles on a sibling: that is what
     * made two orders queue on a group with a machine standing idle.</p>
     */
    @Test
    public void aBookingOnOneMemberLeavesItsSiblingFree() {
        MrpCapacityLedger led = groupOfTwo(3);

        led.debitRange("P1", 0, 0L, EIGHT_H);

        assertEquals(0L, led.usable("P1", 0), "P1 is now full");
        assertEquals(EIGHT_H, led.usable("P2", 0), "P2 has not been touched");
        assertEquals(EIGHT_H, led.freeRunEndingAt("P2", 0, EIGHT_H),
                "P2's whole day is still one unbroken free run");
        // The aggregate still tracks the group's total load, which is what sizing reads.
        assertEquals(EIGHT_H, led.consumed("POOL", 0));
        assertEquals(EIGHT_H, led.usable("POOL", 0), "the group has one machine's day left");
    }

    /**
     * The group's aggregate equals the sum of its members', after booking and after release.
     *
     * <p>Sizing reads the aggregate while placement reads the members, so a drift between them would silently
     * promise capacity that no machine has — or hide capacity that is free.</p>
     */
    @Test
    public void theGroupAggregateEqualsTheSumOfItsMembers() {
        MrpCapacityLedger led = groupOfTwo(2);
        long threeMinutes = 3L * 60L * 1000L;
        long fiveMinutes = 5L * 60L * 1000L;

        Allocation onP1 = led.debitRange("P1", 0, 0L, threeMinutes);
        led.debitRange("P2", 0, 0L, fiveMinutes);
        assertEquals(threeMinutes + fiveMinutes, led.consumed("POOL", 0));
        assertEquals(led.consumed("P1", 0) + led.consumed("P2", 0), led.consumed("POOL", 0));

        led.release(onP1);
        assertEquals(fiveMinutes, led.consumed("POOL", 0));
        assertEquals(led.consumed("P1", 0) + led.consumed("P2", 0), led.consumed("POOL", 0));
        assertFalse(overbooked(led, "P1", "P2", "POOL"), "no bucket may be overbooked");
    }

    @Test
    public void weekendDebitOverbooksBecauseGrossIsZero() {
        Allocation a = ledger.debit("CNC-01", 5, 60000L);
        if (a == null) {
            fail("debit on a tracked asset/valid day should record an allocation even when gross is 0");
        }
        assertEquals(0L, ledger.gross("CNC-01", 5));
        assertEquals(60000L, ledger.consumed("CNC-01", 5));
    }
}
