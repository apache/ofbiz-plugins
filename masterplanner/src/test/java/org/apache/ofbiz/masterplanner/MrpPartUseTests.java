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

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

/** The arithmetic of a component its parent's Bill of Materials lists at several operations. */
public class MrpPartUseTests {

    private static final List<String> ROUTING = List.of("PRESS", "FINISH");
    /** A yield of 0.95 at the press: every start reaches the press, 95% of them reach finishing. */
    private static final Function<String, BigDecimal> SHARES =
            op -> Map.of("PRESS", BigDecimal.ONE, "FINISH", new BigDecimal("0.95")).getOrDefault(op, BigDecimal.ONE);
    private static final Function<String, BigDecimal> NO_YIELD = op -> BigDecimal.ONE;

    private static List<MrpPartUse> twoAtEachOperation() {
        // Read in the order the BoM gives them: finishing first.
        List<MrpPartUse> uses = MrpPartUse.with(List.of(), new MrpPartUse("FINISH", new BigDecimal("2")), ROUTING);
        return MrpPartUse.with(uses, new MrpPartUse("PRESS", new BigDecimal("2")), ROUTING);
    }

    private static void assertDecimal(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }

    @Test
    public void usesAreKeptInRoutingOrderWhateverOrderTheBomGivesThem() {
        List<MrpPartUse> uses = twoAtEachOperation();
        assertEquals("PRESS", uses.get(0).operationId());
        assertEquals("FINISH", uses.get(1).operationId());
    }

    @Test
    public void aUseAtTheParentsStartComesFirstAndAnUnknownOperationLast() {
        List<MrpPartUse> uses = MrpPartUse.with(twoAtEachOperation(), new MrpPartUse("ELSEWHERE", BigDecimal.ONE),
                ROUTING);
        uses = MrpPartUse.with(uses, new MrpPartUse(null, BigDecimal.ONE), ROUTING);
        assertNull(uses.get(0).operationId());
        assertEquals("ELSEWHERE", uses.get(3).operationId());
    }

    @Test
    public void aSecondRowAtTheSameOperationAddsItsQuantity() {
        List<MrpPartUse> uses = MrpPartUse.with(twoAtEachOperation(), new MrpPartUse("PRESS", BigDecimal.ONE), ROUTING);
        assertEquals(2, uses.size());
        assertDecimal("3", uses.get(0).perParentStart());
    }

    @Test
    public void eachUseIsRoundedForTheUnitsReachingItsOwnOperation() {
        // 106 started: 2 x 106 at the press, 2 x 101 (100.7 rounded up) at finishing.
        assertDecimal("414", MrpPartUse.partsFor(twoAtEachOperation(), new BigDecimal("106"), SHARES, true));
    }

    @Test
    public void aParentNotCountedInWholeUnitsKeepsTheFraction() {
        assertDecimal("413.4", MrpPartUse.partsFor(twoAtEachOperation(), new BigDecimal("106"), SHARES, false));
    }

    @Test
    public void thePartsPerStartAreTheSumOfEachUsesShare() {
        assertDecimal("3.9", MrpPartUse.perStart(twoAtEachOperation(), SHARES));
    }

    @Test
    public void theStartsCoveredAreTheMostWholeStartsThePartsServe() {
        assertDecimal("106", MrpPartUse.startsCovered(twoAtEachOperation(), new BigDecimal("414"), SHARES, true));
        assertDecimal("105", MrpPartUse.startsCovered(twoAtEachOperation(), new BigDecimal("413"), SHARES, true));
        assertDecimal("0", MrpPartUse.startsCovered(twoAtEachOperation(), new BigDecimal("3"), SHARES, true));
    }

    @Test
    public void eachUseClaimsItsShareOfTheNeedAndTheSharesAddUp() {
        List<BigDecimal> claims = MrpPartUse.claims(twoAtEachOperation(), SHARES, new BigDecimal("414"));
        // 2 x 1 and 2 x 0.95 a start: 2 / 3.9 and 1.9 / 3.9 of the 414.
        assertEquals(0, new BigDecimal("212.3076923077").compareTo(claims.get(0)), "the press: " + claims.get(0));
        assertDecimal("414", claims.get(0).add(claims.get(1)));
    }

    @Test
    public void stockGoesToTheEarliestUseFirst() {
        List<MrpPartUse> uses = twoAtEachOperation();
        BigDecimal gross = new BigDecimal("400");
        assertEquals("PRESS", MrpPartUse.firstShort(uses, NO_YIELD, gross, BigDecimal.ZERO).operationId());
        assertEquals("PRESS", MrpPartUse.firstShort(uses, NO_YIELD, gross, new BigDecimal("199")).operationId());
        assertEquals("FINISH", MrpPartUse.firstShort(uses, NO_YIELD, gross, new BigDecimal("200")).operationId());
        assertNull(MrpPartUse.firstShort(uses, NO_YIELD, gross, gross));
    }
}
