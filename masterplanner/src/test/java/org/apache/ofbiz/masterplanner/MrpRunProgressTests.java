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

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

/** The two rules by which MRP reads an open run's progress from its operations, on a run of 300. */
public class MrpRunProgressTests {

    private static final BigDecimal RUN = new BigDecimal("300");

    private static BigDecimal n(long value) {
        return BigDecimal.valueOf(value);
    }

    private static void assertUnits(String what, long expected, BigDecimal actual) {
        assertEquals(0, n(expected).compareTo(actual), what + ": " + actual);
    }

    @Test
    public void anOperationWithNothingDeclaredPassesTheWholeRun() {
        assertUnits("nothing declared", 300, MrpRunProgress.unitsStillToPass(RUN, null, null, null, null));
    }

    @Test
    public void goodUnitsDeclaredOnAnOperationLeaveIt() {
        assertUnits("200 good", 100, MrpRunProgress.unitsStillToPass(RUN, n(0), n(0), n(200), n(0)));
    }

    @Test
    public void rejectedUnitsDeclaredOnAnOperationLeaveItToo() {
        assertUnits("200 good, 50 rejected", 50, MrpRunProgress.unitsStillToPass(RUN, n(0), n(0), n(200), n(50)));
    }

    @Test
    public void unitsRejectedEarlierNeverReachALaterOperation() {
        assertUnits("20 rejected earlier", 280, MrpRunProgress.unitsStillToPass(RUN, n(0), n(20), n(0), n(0)));
    }

    @Test
    public void aReceivedUnitHasPassedEveryOperation() {
        assertUnits("120 received, 50 declared", 180, MrpRunProgress.unitsStillToPass(RUN, n(120), n(0), n(50), n(0)));
    }

    @Test
    public void anOperationDeclaredBeyondTheRunHasNothingLeft() {
        assertUnits("over-declared", 0, MrpRunProgress.unitsStillToPass(RUN, n(0), n(0), n(280), n(40)));
    }

    @Test
    public void aRunWithNothingReceivedOrRejectedExpectsItsWholeQuantity() {
        assertUnits("nothing received or rejected", 300, MrpRunProgress.expectedOutput(RUN, null, null));
    }

    @Test
    public void rejectedUnitsLeaveTheExpectedOutput() {
        assertUnits("50 rejected", 250, MrpRunProgress.expectedOutput(RUN, n(0), n(50)));
    }

    @Test
    public void receivedAndRejectedUnitsBothLeaveTheExpectedOutput() {
        assertUnits("120 received, 30 rejected", 150, MrpRunProgress.expectedOutput(RUN, n(120), n(30)));
    }

    @Test
    public void aRunEveryUnitOfWhichIsReceivedOrRejectedExpectsNothing() {
        assertUnits("250 received, 50 rejected", 0, MrpRunProgress.expectedOutput(RUN, n(250), n(50)));
    }

    @Test
    public void aRunReceivedAndRejectedBeyondItsQuantityExpectsNothing() {
        assertUnits("over-received", 0, MrpRunProgress.expectedOutput(RUN, n(280), n(40)));
    }

    @Test
    public void unitsPassedOnAndNotYetDoneHereWaitInFrontOfAnOperation() {
        assertUnits("60 passed on, 10 done here", 50, MrpRunProgress.unitsWaiting(n(60), n(0), n(8), n(2)));
        assertUnits("70 received, so done here", 0, MrpRunProgress.unitsWaiting(n(60), n(70), null, null));
    }

    /**
     * 60 of 100 units wait in front of an operation of 3 minutes a unit, and the other 40 come from the operation ahead
     * at 6 minutes a unit: it starts 297 minutes before that operation finishes, so it reaches its last unit 3 minutes
     * before the end of its own run, just as that unit arrives.
     */
    @Test
    public void anOperationStartsOnTheUnitsWaitingWithoutRunningOut() {
        long minute = 60L * 1000L;
        assertEquals(297L * minute,
                MrpRunProgress.startLeadMillis(300L * minute, 3L * minute, n(100), n(60), 6L * minute),
                "the last unit decides");
        assertEquals(327L * minute,
                MrpRunProgress.startLeadMillis(600L * minute, 6L * minute, n(100), n(10), 3L * minute),
                "with few waiting and the operation ahead faster, the first unit still to come decides");
        assertEquals(0L, MrpRunProgress.startLeadMillis(300L * minute, 3L * minute, n(100), n(0), 6L * minute),
                "nothing waiting: it starts as the operation ahead finishes");
        assertEquals(Long.MAX_VALUE,
                MrpRunProgress.startLeadMillis(300L * minute, 3L * minute, n(100), n(100), 6L * minute),
                "every unit waiting: nothing ahead holds it back");
    }
}
