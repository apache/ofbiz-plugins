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
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Component substitution for one Constrained run of one facility (OFBIZ-13794): which substitutes each component has,
 * what each substitute can spare, and what the substitutes give a level its own stock leaves short.
 *
 * <p>A substitute gives only its spare: what it has by the need, less every need of its own in this run, held back
 * before the first demand is planned because a later demand's need for it is exploded only when that demand is
 * planned, and less its minimum stock while the rule keeps it. A substitution therefore never leaves the substitute
 * short and never raises anything for it. Pure and in memory: the planner asks, and draws on its own ledger.</p>
 */
public final class MrpSubstitution {

    /** One substitute of a component, and how many of it replace one unit of the component. */
    public record Substitute(String productId, BigDecimal perUnit) { }

    /**
     * What one substitute gives a level.
     *
     * @param covered the component quantity it covers
     * @param drawn the substitute quantity it gives: covered times perUnit
     */
    public record Draw(String substituteProductId, BigDecimal perUnit, BigDecimal covered, BigDecimal drawn) { }

    /** A substitution made in the run, for its events and its message. */
    public record Use(String componentProductId, String parentProductId, Timestamp date, Draw draw) { }

    private static final int SCALE = MrpBottleneckSizer.QTY_SCALE;

    private final Map<String, List<Substitute>> substitutesByComponent;
    private final Map<String, BigDecimal> floorByProduct;
    private final boolean wholeOnly;
    private final Set<String> substituteProducts;
    private final Map<String, BigDecimal> reserved = new HashMap<>();

    /**
     * Holds one facility's substitutes for one run.
     *
     * @param substitutesByComponent each component's substitutes, in the order they are tried
     * @param floorByProduct the minimum stock each substitute keeps; empty when the rule does not keep it
     * @param wholeOnly whether a short level is supplied wholly by one substitute or not at all
     */
    public MrpSubstitution(Map<String, List<Substitute>> substitutesByComponent, Map<String, BigDecimal> floorByProduct,
            boolean wholeOnly) {
        this.substitutesByComponent = substitutesByComponent;
        this.floorByProduct = floorByProduct;
        this.wholeOnly = wholeOnly;
        this.substituteProducts = substitutesByComponent.values().stream().flatMap(List::stream)
                .map(Substitute::productId).collect(Collectors.toUnmodifiableSet());
    }

    /** The component's substitutes in the order they are tried; empty when it has none. */
    public List<Substitute> substitutesOf(String componentProductId) {
        return substitutesByComponent.getOrDefault(componentProductId, List.of());
    }

    /** Whether a short level is supplied wholly by one substitute or not at all. */
    public boolean wholeOnly() {
        return wholeOnly;
    }

    /** Every product that substitutes for some component: the only ones whose own needs are held back. */
    public Set<String> substituteProducts() {
        return substituteProducts;
    }

    /** Holds back a demand's needs for substitutes until that demand is planned. */
    public void reserve(Map<String, BigDecimal> needs) {
        needs.forEach((productId, quantity) -> {
            if (substituteProducts.contains(productId) && quantity.signum() > 0) {
                reserved.merge(productId, quantity, BigDecimal::add);
            }
        });
    }

    /**
     * Gives back a planned demand's needs: they are on the ledger now, as stock it took or supply it raised.
     *
     * @param needs what was held back for the demand; null when nothing was
     */
    public void release(Map<String, BigDecimal> needs) {
        if (needs == null) {
            return;
        }
        needs.forEach((productId, quantity) -> reserved.computeIfPresent(productId, (key, held) ->
                held.subtract(quantity).max(BigDecimal.ZERO)));
    }

    /**
     * What a substitute can give: what it has by the need, less its own needs still held back and its floor.
     *
     * @param availableByNeed on hand plus the firm receipts landing by the need, after every draw so far
     */
    public BigDecimal spare(String substituteProductId, BigDecimal availableByNeed) {
        return availableByNeed.subtract(reserved.getOrDefault(substituteProductId, BigDecimal.ZERO))
                .subtract(floorByProduct.getOrDefault(substituteProductId, BigDecimal.ZERO)).max(BigDecimal.ZERO);
    }

    /**
     * What the substitutes give a level its own stock leaves short. Combined, each substitute in order gives what it
     * can spare until the shortfall is covered. Whole only, the whole need of the level comes from the first
     * substitute whose spare covers all of it, so the component and a substitute are never mixed, or nothing does.
     *
     * @param need the level's whole need, in component units
     * @param ownCover what the component's own stock and firm supply cover of it
     * @param spareOf each substitute's spare, asked at most once per substitute
     * @return the draws, in order; empty when nothing is substituted
     */
    public List<Draw> cover(String componentProductId, BigDecimal need, BigDecimal ownCover,
            Function<String, BigDecimal> spareOf) {
        BigDecimal shortfall = need.subtract(ownCover);
        if (shortfall.signum() <= 0) {
            return List.of();
        }
        if (wholeOnly) {
            return substitutesOf(componentProductId).stream()
                    .map(s -> new Draw(s.productId(), s.perUnit(), need,
                            need.multiply(s.perUnit()).setScale(SCALE, RoundingMode.HALF_UP)))
                    .filter(draw -> spareOf.apply(draw.substituteProductId()).compareTo(draw.drawn()) >= 0)
                    .limit(1).toList();
        }
        List<Draw> draws = new ArrayList<>();
        for (Substitute substitute : substitutesOf(componentProductId)) {
            if (shortfall.signum() <= 0) {
                break;
            }
            BigDecimal covered = spareOf.apply(substitute.productId())
                    .divide(substitute.perUnit(), SCALE, RoundingMode.DOWN).min(shortfall);
            if (covered.signum() > 0) {
                draws.add(new Draw(substitute.productId(), substitute.perUnit(), covered,
                        covered.multiply(substitute.perUnit()).setScale(SCALE, RoundingMode.HALF_UP)));
                shortfall = shortfall.subtract(covered);
            }
        }
        return draws;
    }

    /**
     * A demand's gross need of each product, kept to the given products: its quantity times the product's need per
     * unit of the demand, without netting any level against its stock, which can only hold back too much.
     */
    public static Map<String, BigDecimal> needsOf(Map<String, BigDecimal> perUnit, BigDecimal quantity,
            Set<String> products) {
        return perUnit.entrySet().stream().filter(entry -> products.contains(entry.getKey()))
                .collect(Collectors.toMap(Map.Entry::getKey,
                        entry -> entry.getValue().multiply(quantity).setScale(SCALE, RoundingMode.HALF_UP)));
    }
}
