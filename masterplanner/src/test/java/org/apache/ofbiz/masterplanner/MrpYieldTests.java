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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

public class MrpYieldTests {

    private static BigDecimal bd(String value) {
        return value == null ? null : new BigDecimal(value);
    }

    private static void close(String expected, BigDecimal actual) {
        assertEquals(new BigDecimal(expected).doubleValue(), actual.doubleValue(), 0.01);
    }

    @Test
    public void valuesOutsideTheRangeCountAsNotSet() {
        assertTrue(MrpYield.isValid(null));
        assertTrue(MrpYield.isValid(bd("1")));
        assertFalse(MrpYield.isValid(bd("0")));
        assertFalse(MrpYield.isValid(bd("-5")));
        assertFalse(MrpYield.isValid(bd("1.01")));
        assertFalse(MrpYield.isValid(bd("98")));
        assertNull(MrpYield.usable(bd("0")));
        close("0.93", MrpYield.usable(bd("0.93")));
    }

    @Test
    public void operationYieldsMultiplyAndWinOverTheRouting() {
        close("0.931", MrpYield.combined(null, Arrays.asList(bd("0.95"), bd("0.98"))));
        close("0.95", MrpYield.combined(bd("0.93"), Arrays.asList(bd("0.95"), null)));
    }

    @Test
    public void theRoutingYieldIsOverallWhenNoOperationHasOne() {
        close("0.93", MrpYield.combined(bd("0.93"), Arrays.asList(null, null)));
        assertEquals(Arrays.asList(BigDecimal.ONE, BigDecimal.ONE),
                MrpYield.arrivals(bd("0.93"), Arrays.asList(null, null)));
    }


    @Test
    public void nothingSetIsOneHundredPercent() {
        assertEquals(0, BigDecimal.ONE.compareTo(MrpYield.combined(null, Collections.emptyList())));
        assertEquals(0, bd("100.5").compareTo(MrpYield.startQuantity(bd("100.5"), BigDecimal.ONE)));
    }

    @Test
    public void theStartIsRoundedUpToAWholeUnit() {
        assertEquals(0, bd("108").compareTo(MrpYield.startQuantity(bd("100"),
                MrpYield.combined(null, Arrays.asList(bd("0.95"), bd("0.98"))))));
        assertEquals(0, bd("106").compareTo(MrpYield.startQuantity(bd("100"), bd("0.95"))));
    }

    @Test
    public void unitsReachingEachOperationShrinkByTheYieldsBeforeIt() {
        List<BigDecimal> arrivals = MrpYield.arrivals(null, Arrays.asList(bd("0.95"), bd("0.98")));
        close("1", arrivals.get(0));
        close("0.95", arrivals.get(1));
    }

    @Test
    public void anOpenRunWalksItsOperations() {
        MrpYield.OpenRun run = MrpYield.openRun(bd("108"), BigDecimal.ZERO, null, Arrays.asList(
                new MrpYield.Progress(bd("100"), bd("5"), bd("0.95")),
                new MrpYield.Progress(BigDecimal.ZERO, BigDecimal.ZERO, bd("0.98"))));
        close("3", run.stillToPass().get(0));
        close("102.85", run.stillToPass().get(1));
        close("100.79", run.expectedOutput());
    }

    @Test
    public void anOverallYieldDoesNotCountDeclaredRejectsTwice() {
        MrpYield.OpenRun run = MrpYield.openRun(bd("108"), BigDecimal.ZERO, bd("0.93"), Arrays.asList(
                new MrpYield.Progress(bd("100"), bd("5"), null)));
        close("100.44", run.expectedOutput());
        close("3", run.stillToPass().get(0));
        MrpYield.OpenRun heavy = MrpYield.openRun(bd("108"), BigDecimal.ZERO, bd("0.93"), Arrays.asList(
                new MrpYield.Progress(bd("90"), bd("15"), null)));
        close("93", heavy.expectedOutput());
    }

    @Test
    public void anOpenRunWithNoYieldGivesTheWorkInProcessNumbers() {
        MrpYield.OpenRun run = MrpYield.openRun(bd("300"), BigDecimal.ZERO, null, Arrays.asList(
                new MrpYield.Progress(bd("200"), bd("50"), null),
                new MrpYield.Progress(BigDecimal.ZERO, BigDecimal.ZERO, null)));
        close("250", run.expectedOutput());
        close("50", run.stillToPass().get(0));
        close("250", run.stillToPass().get(1));
    }

    @Test
    public void goodUnitsAreRoundedDownForAProductCountedInEach() {
        close("100", MrpYield.goodUnits(bd("108"), bd("0.931"), true));
        close("100.548", MrpYield.goodUnits(bd("108"), bd("0.931"), false));
        close("108", MrpYield.goodUnits(bd("108"), null, true));
        close("100", MrpYield.wholeUnits(bd("100.79")));
    }

    @Test
    public void partsCountedInWholeUnitsAreRoundedUpForEachOrder() {
        close("227", MrpYield.partsNeeded(bd("226.8"), true));
        close("226.8", MrpYield.partsNeeded(bd("226.8"), false));
        close("210", MrpYield.partsNeeded(bd("210.0000003"), true));
        close("100", MrpYield.wholeUnits(bd("99.9999998")));
    }

    @Test
    public void theUnitsReachingAnOperationAreRoundedUpToWholeUnits() {
        close("103", MrpYield.unitsReaching(bd("108"), bd("0.95"), true));
        close("102.6", MrpYield.unitsReaching(bd("108"), bd("0.95"), false));
        close("108", MrpYield.unitsReaching(bd("108"), BigDecimal.ONE, true));
        close("108", MrpYield.unitsReaching(bd("108"), null, true));
    }
}
