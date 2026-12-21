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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * Pure bottleneck-sizing arithmetic for the order-based constrained engine.
 *
 * <p>The engine's "gather" traversal walks the exploded BOM/routing tree of one demand and, for each
 * constraining node (a raw material with limited supply, or a manufactured node with limited machine
 * capacity), expresses that node's limit as a <b>maximum number of finished-good units it can support</b>
 * (its availability divided by its per-finished-good-unit ratio). {@link #size} then takes the minimum of
 * those ceilings against the requested quantity — the smallest is the binding bottleneck, and its value is
 * the feasible quantity.</p>
 *
 * <p>This class is the pure math (no ledgers, no entity engine) so the sizing rule is unit-testable in
 * isolation; the ceilings are computed by the caller from the material/capacity ledgers.</p>
 */
public final class MrpBottleneckSizer {

    /** Scale used when dividing availability by a per-unit ratio; DOWN so we never over-grant. */
    public static final int QTY_SCALE = 6;

    private MrpBottleneckSizer() {
    }

    /**
     * Finished-good units a material node supports: {@code floor(available / ratioPerFg)}.
     * @return the ceiling, or {@code null} when there is no constraint (missing/zero ratio); zero when
     *         nothing is available.
     */
    public static BigDecimal materialCeiling(BigDecimal available, BigDecimal ratioPerFg) {
        return ceiling(available, ratioPerFg);
    }

    /**
     * Finished-good units a manufactured node's capacity supports: {@code floor(nodeMaxUnits / ratioPerFg)},
     * where {@code nodeMaxUnits} comes from {@link MrpCapacityScheduler#maxUnitsSchedulable}.
     * @return the ceiling, or {@code null} when there is no constraint; zero when the node can make nothing.
     */
    public static BigDecimal capacityCeiling(BigDecimal nodeMaxUnits, BigDecimal ratioPerFg) {
        return ceiling(nodeMaxUnits, ratioPerFg);
    }

    private static BigDecimal ceiling(BigDecimal availableUnits, BigDecimal ratioPerFg) {
        if (ratioPerFg == null || ratioPerFg.compareTo(BigDecimal.ZERO) <= 0) {
            return null; // node imposes no constraint on the finished good
        }
        if (availableUnits == null || availableUnits.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        // Floored to WHOLE finished-good units: a partly-built assembly is not a unit of supply, so a node that
        // supports 16.33 units really supports 16. Only the finished-good count is whole - component quantities
        // stay fractional where the BOM ratio is (e.g. 0.83 of an adhesive per unit).
        return wholeUnits(availableUnits, ratioPerFg);
    }

    /**
     * The whole units a quantity supports at the given quantity per unit, rounded down once taken to the quantity
     * scale every quantity is kept at. A ratio per finished-good unit under a planned yield is a quotient cut to a few
     * decimals, 1 / 0.95 kept as 1.0526315789, so a quantity that fits it exactly may come out a hair under a whole
     * unit; rounded down as it stands, it would be a unit short.
     *
     * @param quantity the units available
     * @param perUnit the units one unit consumes; positive
     * @return the whole units supported, at the quantity scale
     */
    public static BigDecimal wholeUnits(BigDecimal quantity, BigDecimal perUnit) {
        return quantity.divide(perUnit, QTY_SCALE, RoundingMode.HALF_UP).setScale(0, RoundingMode.DOWN)
                .setScale(QTY_SCALE);
    }

    /**
     * Size a demand to its binding bottleneck: the feasible quantity is the requested quantity capped by the
     * smallest node ceiling. Nodes with a {@code null} ceiling impose no constraint.
     */
    public static SizingResult size(BigDecimal requestedQuantity, List<ConstraintNode> nodes) {
        BigDecimal feasible = requestedQuantity;
        String binding = null;
        for (ConstraintNode node : nodes) {
            BigDecimal ceiling = node.getMaxFinishedGoodUnits();
            if (ceiling != null && ceiling.compareTo(feasible) < 0) {
                feasible = ceiling.max(BigDecimal.ZERO);
                binding = node.getLabel();
            }
        }
        boolean limited = feasible.compareTo(requestedQuantity) < 0;
        return new SizingResult(feasible, binding, limited);
    }

    /** One constraining node: a label (product/asset id for reporting) and the max FG units it supports. */
    public static final class ConstraintNode {
        private final String label;
        private final BigDecimal maxFinishedGoodUnits;

        public ConstraintNode(String label, BigDecimal maxFinishedGoodUnits) {
            this.label = label;
            this.maxFinishedGoodUnits = maxFinishedGoodUnits;
        }

        public String getLabel() {
            return label;
        }

        /** Max finished-good units this node supports; {@code null} = no constraint. */
        public BigDecimal getMaxFinishedGoodUnits() {
            return maxFinishedGoodUnits;
        }
    }

    /** Sizing outcome: the feasible quantity, the binding node (null if unconstrained), and whether capped. */
    public static final class SizingResult {
        private final BigDecimal feasibleQuantity;
        private final String bindingNodeLabel;
        private final boolean limited;

        SizingResult(BigDecimal feasibleQuantity, String bindingNodeLabel, boolean limited) {
            this.feasibleQuantity = feasibleQuantity;
            this.bindingNodeLabel = bindingNodeLabel;
            this.limited = limited;
        }

        public BigDecimal getFeasibleQuantity() {
            return feasibleQuantity;
        }

        /** The bottleneck node's label, or {@code null} if the full quantity was feasible. */
        public String getBindingNodeLabel() {
            return bindingNodeLabel;
        }

        /** True if the feasible quantity is less than requested (a bottleneck applied). */
        public boolean isLimited() {
            return limited;
        }
    }
}
