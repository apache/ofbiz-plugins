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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.apache.ofbiz.masterplanner.MrpBottleneckSizer.ConstraintNode;
import org.apache.ofbiz.masterplanner.MrpBottleneckSizer.SizingResult;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpBottleneckSizer}. Pure JUnit — the bottleneck-sizing arithmetic in isolation:
 * per-node ceilings and the min-across-nodes rule that picks the binding constraint.
 */
public class MrpBottleneckSizerTests {

    private static boolean eq(BigDecimal a, String b) {
        return a.compareTo(new BigDecimal(b)) == 0;
    }

    // ---- ceilings ----

    @Test
    public void materialCeilingDividesAvailabilityByRatio() {
        assertTrue(eq(MrpBottleneckSizer.materialCeiling(new BigDecimal("100"), new BigDecimal("2")), "50"));
        // Non-exact: floored to whole finished-good units (100/3 supports 33 complete units, not 33.33),
        // so the plan never proposes making part of an assembly and never over-grants.
        assertTrue(eq(MrpBottleneckSizer.materialCeiling(new BigDecimal("100"), new BigDecimal("3")), "33"));
    }

    @Test
    public void ceilingNullWhenNoRatioAndZeroWhenNothingAvailable() {
        assertNull(MrpBottleneckSizer.materialCeiling(new BigDecimal("100"), BigDecimal.ZERO),
                "zero/absent ratio => no constraint");
        assertNull(MrpBottleneckSizer.materialCeiling(new BigDecimal("100"), null));
        assertTrue(eq(MrpBottleneckSizer.materialCeiling(BigDecimal.ZERO, new BigDecimal("2")), "0"),
                "nothing available => zero ceiling");
    }

    @Test
    public void capacityCeilingDividesNodeUnitsByRatio() {
        assertTrue(eq(MrpBottleneckSizer.capacityCeiling(new BigDecimal("93"), BigDecimal.ONE), "93"));
        // 93 node-units at 2 per finished good supports 46 complete units, not 46.5.
        assertTrue(eq(MrpBottleneckSizer.capacityCeiling(new BigDecimal("93"), new BigDecimal("2")), "46"));
    }

    // ---- size (min across nodes) ----

    @Test
    public void noConstraintsGivesFullQuantity() {
        SizingResult r = MrpBottleneckSizer.size(new BigDecimal("100"), new ArrayList<>());
        assertTrue(eq(r.getFeasibleQuantity(), "100"));
        assertFalse(r.isLimited());
        assertNull(r.getBindingNodeLabel());
    }

    @Test
    public void ceilingsAboveRequestedDoNotLimit() {
        List<ConstraintNode> nodes = Arrays.asList(
                new ConstraintNode("RAW-A", new BigDecimal("500")),
                new ConstraintNode("CNC-01", new BigDecimal("300")),
                new ConstraintNode("NO-CONSTRAINT", null));
        SizingResult r = MrpBottleneckSizer.size(new BigDecimal("100"), nodes);
        assertTrue(eq(r.getFeasibleQuantity(), "100"));
        assertFalse(r.isLimited());
    }

    @Test
    public void smallestCeilingIsTheBottleneck() {
        List<ConstraintNode> nodes = Arrays.asList(
                new ConstraintNode("RAW-A", new BigDecimal("80")),   // material limit
                new ConstraintNode("LAM", new BigDecimal("60")),     // capacity limit (binding)
                new ConstraintNode("AMC", new BigDecimal("120")));
        SizingResult r = MrpBottleneckSizer.size(new BigDecimal("100"), nodes);
        assertTrue(eq(r.getFeasibleQuantity(), "60"), "capped to the smallest ceiling");
        assertTrue(r.isLimited());
        assertEquals("LAM", r.getBindingNodeLabel());
    }

    @Test
    public void zeroCeilingForcesFullyUnmet() {
        List<ConstraintNode> nodes = Arrays.asList(
                new ConstraintNode("RAW-A", new BigDecimal("80")),
                new ConstraintNode("RAW-OUT", BigDecimal.ZERO));   // fully out
        SizingResult r = MrpBottleneckSizer.size(new BigDecimal("100"), nodes);
        assertTrue(eq(r.getFeasibleQuantity(), "0"));
        assertTrue(r.isLimited());
        assertEquals("RAW-OUT", r.getBindingNodeLabel());
    }

    /**
     * {@code size} does not re-round a ceiling it is handed: whole-unit flooring happens once, where the
     * ceiling is computed from availability and ratio. This guards the min-across-nodes arithmetic itself.
     */
    @Test
    public void sizeDoesNotReRoundASuppliedCeiling() {
        List<ConstraintNode> nodes = Arrays.asList(new ConstraintNode("RAW-A", new BigDecimal("33.333333")));
        SizingResult r = MrpBottleneckSizer.size(new BigDecimal("100"), nodes);
        assertTrue(eq(r.getFeasibleQuantity(), "33.333333"));
        assertTrue(r.isLimited());
        assertEquals("RAW-A", r.getBindingNodeLabel());
    }
}
