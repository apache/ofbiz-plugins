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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * One use of a component by its parent: a Bill of Materials row naming the routing operation that consumes it.
 *
 * <p>A parent's BoM may list the same component at several operations, e.g., four screws when the trucks are mounted
 * and four more when the wheels are fitted. Each such row is a use: its parts are needed when its own operation starts,
 * for the units of the parent expected to reach that operation, rounded at that operation. The uses of one parent are
 * kept in routing order, which is the order their operations start in, so stock goes to the earliest first.</p>
 *
 * <p>Free of the entity engine: the planner supplies the share of a parent's starts reaching each operation.</p>
 *
 * @param operationId the parent's routing operation consuming the component, null for the parent's start
 * @param perParentStart the BoM's quantity per parent unit, scrap included
 */
public record MrpPartUse(String operationId, BigDecimal perParentStart) {

    private static final int SCALE = 10;

    /**
     * Adds a use to a parent's uses. A use at an operation already listed adds its quantity to it, as two rows at one
     * operation are consumed together. A use at the parent's start comes first and one at an operation the routing does
     * not list comes last, as the planner dates them.
     *
     * @param uses the uses so far
     * @param added the use to add
     * @param routingOrder the parent's routing operations, in order
     * @return the uses in routing order, unmodifiable
     */
    public static List<MrpPartUse> with(List<MrpPartUse> uses, MrpPartUse added, List<String> routingOrder) {
        List<MrpPartUse> result = new ArrayList<>();
        boolean merged = false;
        for (MrpPartUse use : uses) {
            if (Objects.equals(use.operationId(), added.operationId())) {
                result.add(new MrpPartUse(use.operationId(), use.perParentStart().add(added.perParentStart())));
                merged = true;
            } else {
                result.add(use);
            }
        }
        if (!merged) {
            result.add(added);
        }
        result.sort(Comparator.comparingInt(use -> position(use.operationId(), routingOrder)));
        return Collections.unmodifiableList(result);
    }

    private static int position(String operationId, List<String> routingOrder) {
        if (operationId == null) {
            return -1;
        }
        int index = routingOrder.indexOf(operationId);
        return index >= 0 ? index : routingOrder.size();
    }

    /**
     * The parts a parent's starts draw over all its uses, each use for the units reaching its own operation.
     *
     * @param uses the parent's uses
     * @param starts the parent units started
     * @param shareReaching the share of the starts reaching an operation, 1 for none
     * @param parentInWholeUnits whether the parent is counted in whole units, so the units reaching an operation are
     *        rounded up there
     * @return the parts, before the component's own rounding
     */
    public static BigDecimal partsFor(List<MrpPartUse> uses, BigDecimal starts, Function<String, BigDecimal> shareReaching,
            boolean parentInWholeUnits) {
        BigDecimal parts = BigDecimal.ZERO;
        for (MrpPartUse use : uses) {
            parts = parts.add(MrpYield.unitsReaching(starts, shareReaching.apply(use.operationId()), parentInWholeUnits)
                    .multiply(use.perParentStart()));
        }
        return parts;
    }

    /**
     * The parts one parent unit started draws, before any rounding: each use's quantity times the share reaching its
     * operation.
     *
     * @param uses the parent's uses
     * @param shareReaching the share of the starts reaching an operation, 1 for none
     * @return the parts per unit started
     */
    public static BigDecimal perStart(List<MrpPartUse> uses, Function<String, BigDecimal> shareReaching) {
        BigDecimal rate = BigDecimal.ZERO;
        for (MrpPartUse use : uses) {
            rate = rate.add(use.perParentStart().multiply(shareReaching.apply(use.operationId())));
        }
        return rate;
    }

    /**
     * The most whole parent units the available parts can start, every use served.
     *
     * @param uses the parent's uses
     * @param available the parts there are
     * @param shareReaching the share of the starts reaching an operation, 1 for none
     * @param parentInWholeUnits whether the parent is counted in whole units
     * @return the starts, or null when the uses need no parts at all and so place no limit
     */
    public static BigDecimal startsCovered(List<MrpPartUse> uses, BigDecimal available,
            Function<String, BigDecimal> shareReaching, boolean parentInWholeUnits) {
        BigDecimal rate = perStart(uses, shareReaching);
        if (rate.signum() <= 0) {
            return null;
        }
        // The estimate before rounding is close; the rounding at each operation moves it by a unit or two at most.
        BigDecimal starts = available.max(BigDecimal.ZERO).divide(rate, 0, RoundingMode.DOWN);
        while (starts.signum() > 0 && partsFor(uses, starts, shareReaching, parentInWholeUnits).compareTo(available) > 0) {
            starts = starts.subtract(BigDecimal.ONE);
        }
        while (partsFor(uses, starts.add(BigDecimal.ONE), shareReaching, parentInWholeUnits).compareTo(available) <= 0) {
            starts = starts.add(BigDecimal.ONE);
        }
        return starts;
    }

    /**
     * Each use's share of the gross need, in routing order: its quantity times the share of starts reaching its
     * operation, over the parts one start draws. The last use takes what rounding leaves, so the shares add up to the
     * gross need; when the uses draw nothing per start, the first takes it all.
     *
     * @param uses the parent's uses, in routing order
     * @param shareReaching the share of the starts reaching an operation, 1 for none
     * @param gross the parts the parent's starts need over all its uses
     * @return the shares, one per use, unmodifiable
     */
    public static List<BigDecimal> claims(List<MrpPartUse> uses, Function<String, BigDecimal> shareReaching,
            BigDecimal gross) {
        BigDecimal rate = perStart(uses, shareReaching);
        List<BigDecimal> claims = new ArrayList<>();
        BigDecimal claimed = BigDecimal.ZERO;
        for (int i = 0; i < uses.size(); i++) {
            BigDecimal claim;
            if (i == uses.size() - 1) {
                claim = gross.subtract(claimed);
            } else if (rate.signum() <= 0) {
                claim = i == 0 ? gross : BigDecimal.ZERO;
            } else {
                MrpPartUse use = uses.get(i);
                claim = gross.multiply(use.perParentStart().multiply(shareReaching.apply(use.operationId())))
                        .divide(rate, SCALE, RoundingMode.HALF_UP);
            }
            claims.add(claim);
            claimed = claimed.add(claim);
        }
        return Collections.unmodifiableList(claims);
    }

    /**
     * The first use the covered parts leave short, the uses taking them in routing order, each for its share of the
     * gross need.
     *
     * @param uses the parent's uses, in routing order
     * @param shareReaching the share of the starts reaching an operation, 1 for none
     * @param gross the parts the parent's starts need over all its uses
     * @param covered the parts already there for them: stock and firm supply
     * @return the use, or null when the covered parts serve every use
     */
    public static MrpPartUse firstShort(List<MrpPartUse> uses, Function<String, BigDecimal> shareReaching,
            BigDecimal gross, BigDecimal covered) {
        if (uses.isEmpty() || covered.compareTo(gross) >= 0) {
            return null;
        }
        List<BigDecimal> claims = claims(uses, shareReaching, gross);
        BigDecimal claimed = BigDecimal.ZERO;
        for (int i = 0; i < uses.size(); i++) {
            claimed = claimed.add(claims.get(i));
            if (claimed.compareTo(covered) > 0) {
                return uses.get(i);
            }
        }
        return uses.get(uses.size() - 1);
    }
}
