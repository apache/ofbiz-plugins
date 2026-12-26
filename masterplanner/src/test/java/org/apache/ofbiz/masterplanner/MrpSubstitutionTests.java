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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpSubstitution}: what the substitutes of a short component give it, combined or whole only,
 * and what each substitute can spare once its own needs and its floor are held back (OFBIZ-13794). Pure JUnit.
 */
public class MrpSubstitutionTests {

    private static final String WHEEL_A = "WHEEL-A";
    private static final String WHEEL_B = "WHEEL-B";
    private static final String WHEEL_C = "WHEEL-C";

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    private static void assertQuantity(String expected, BigDecimal actual) {
        assertEquals(0, bd(expected).compareTo(actual), expected + " expected, was " + actual);
    }

    private static MrpSubstitution substitution(boolean wholeOnly, MrpSubstitution.Substitute... substitutes) {
        return new MrpSubstitution(Map.of(WHEEL_A, List.of(substitutes)), Map.of(WHEEL_B, bd("20")), wholeOnly);
    }

    private static MrpSubstitution.Substitute sub(String productId, String perUnit) {
        return new MrpSubstitution.Substitute(productId, bd(perUnit));
    }

    /** CASE-1: a shortfall of 40 is covered by 40 of a one-for-one substitute that can spare 50. */
    @Test
    public void aShortComponentIsCoveredFromItsSubstitute() {
        List<MrpSubstitution.Draw> draws = substitution(false, sub(WHEEL_B, "1")).cover(WHEEL_A, bd("40"),
                BigDecimal.ZERO, product -> bd("50"));
        assertEquals(1, draws.size());
        assertEquals(WHEEL_B, draws.get(0).substituteProductId());
        assertQuantity("40", draws.get(0).covered());
        assertQuantity("40", draws.get(0).drawn());
    }

    /** CASE-2: two substitute units per component unit, so 60 cover 30. */
    @Test
    public void theQuantityOfTheRowConvertsTheShortfall() {
        List<MrpSubstitution.Draw> draws = substitution(false, sub(WHEEL_B, "2")).cover(WHEEL_A, bd("30"),
                BigDecimal.ZERO, product -> bd("100"));
        assertQuantity("30", draws.get(0).covered());
        assertQuantity("60", draws.get(0).drawn());
    }

    /** A partial spare is not rounded: 25 at 2 per unit cover 12.5. */
    @Test
    public void aPartialSpareIsNotRounded() {
        List<MrpSubstitution.Draw> draws = substitution(false, sub(WHEEL_B, "2")).cover(WHEEL_A, bd("30"),
                BigDecimal.ZERO, product -> bd("25"));
        assertQuantity("12.5", draws.get(0).covered());
        assertQuantity("25", draws.get(0).drawn());
    }

    /** CASE-6: substitutes combine in their order until the shortfall is covered. */
    @Test
    public void substitutesCombineInTheirOrder() {
        List<MrpSubstitution.Draw> draws = substitution(false, sub(WHEEL_B, "1"), sub(WHEEL_C, "1")).cover(WHEEL_A,
                bd("40"), BigDecimal.ZERO, product -> WHEEL_B.equals(product) ? bd("25") : bd("50"));
        assertEquals(2, draws.size());
        assertQuantity("25", draws.get(0).covered());
        assertEquals(WHEEL_C, draws.get(1).substituteProductId());
        assertQuantity("15", draws.get(1).covered());
    }

    /** Own stock covering the level leaves nothing to substitute. */
    @Test
    public void aLevelItsOwnStockCoversIsNotSubstituted() {
        assertTrue(substitution(false, sub(WHEEL_B, "1")).cover(WHEEL_A, bd("40"), bd("40"), product -> bd("50"))
                .isEmpty());
        assertTrue(substitution(true, sub(WHEEL_B, "1")).cover(WHEEL_A, bd("40"), bd("45"), product -> bd("500"))
                .isEmpty());
    }

    /** CASE-7 with N: need 100, own 60, B spares 70 and C 120: 40 from B. */
    @Test
    public void combinedCoversOnlyTheShortfall() {
        List<MrpSubstitution.Draw> draws = substitution(false, sub(WHEEL_B, "1"), sub(WHEEL_C, "1")).cover(WHEEL_A,
                bd("100"), bd("60"), product -> WHEEL_B.equals(product) ? bd("70") : bd("120"));
        assertEquals(1, draws.size());
        assertEquals(WHEEL_B, draws.get(0).substituteProductId());
        assertQuantity("40", draws.get(0).covered());
    }

    /** CASE-7 with Y: the whole 100 from the first substitute that can spare all of it alone, C. */
    @Test
    public void wholeOnlyTakesTheWholeLevelFromOneSubstitute() {
        List<MrpSubstitution.Draw> draws = substitution(true, sub(WHEEL_B, "1"), sub(WHEEL_C, "1")).cover(WHEEL_A,
                bd("100"), bd("60"), product -> WHEEL_B.equals(product) ? bd("70") : bd("120"));
        assertEquals(1, draws.size());
        assertEquals(WHEEL_C, draws.get(0).substituteProductId());
        assertQuantity("100", draws.get(0).covered());
        assertQuantity("100", draws.get(0).drawn());
    }

    /** CASE-7 with Y and no substitute able to spare the whole level: nothing is substituted. */
    @Test
    public void wholeOnlySubstitutesNothingWhenNoSubstituteCanCoverTheLevelAlone() {
        assertTrue(substitution(true, sub(WHEEL_B, "1"), sub(WHEEL_C, "1")).cover(WHEEL_A, bd("100"), bd("60"),
                product -> bd("99")).isEmpty());
    }

    /** A component with no substitute gets nothing. */
    @Test
    public void aComponentWithoutSubstitutesGetsNothing() {
        assertTrue(substitution(false, sub(WHEEL_B, "1")).cover("WHEEL-Z", bd("10"), BigDecimal.ZERO,
                product -> bd("50")).isEmpty());
    }

    /** The spare holds back the reserved own need and the floor, and is never negative. */
    @Test
    public void theSpareHoldsBackTheOwnNeedAndTheFloor() {
        MrpSubstitution substitution = substitution(false, sub(WHEEL_B, "1"));
        substitution.reserve(Map.of(WHEEL_B, bd("15")));
        assertQuantity("15", substitution.spare(WHEEL_B, bd("50")));
        substitution.release(Map.of(WHEEL_B, bd("15")));
        assertQuantity("30", substitution.spare(WHEEL_B, bd("50")));
        substitution.release(Map.of(WHEEL_B, bd("5")));
        assertQuantity("30", substitution.spare(WHEEL_B, bd("50")));
        assertQuantity("0", substitution.spare(WHEEL_B, bd("10")));
    }

    /** Only substitutes are reserved: a need for any other product is none of substitution's business. */
    @Test
    public void onlySubstitutesAreReserved() {
        MrpSubstitution substitution = substitution(false, sub(WHEEL_B, "1"));
        substitution.reserve(Map.of(WHEEL_A, bd("40")));
        assertQuantity("40", substitution.spare(WHEEL_A, bd("40")));
        assertEquals(Set.of(WHEEL_B), substitution.substituteProducts());
    }

    /** CASE-3's arithmetic: a demand's gross need per product, kept to the substitutes. */
    @Test
    public void needsOfMultipliesThePerUnitNeedKeepingTheSubstitutesOnly() {
        Map<String, BigDecimal> needs = MrpSubstitution.needsOf(Map.of("BOARD", BigDecimal.ONE, WHEEL_B, bd("4")),
                bd("10"), Set.of(WHEEL_B));
        assertEquals(Set.of(WHEEL_B), needs.keySet());
        assertQuantity("40", needs.get(WHEEL_B));
    }
}
