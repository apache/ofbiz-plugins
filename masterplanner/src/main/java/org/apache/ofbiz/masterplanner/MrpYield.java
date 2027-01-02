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
import java.util.List;

/**
 * The planned yield rules: which yield applies to a routing, how many units to start for the good ones needed, how
 * many of them reach each operation, and what an open Production Run is still expected to deliver. A yield is a
 * decimal, 98% as 0.98, read from the PROD_YIELD rows of one product ({@link MrpYieldRows}). A routing's yield is
 * the overall yield of the whole run; once any of its operations has a yield of its own, the operations' yields
 * multiply along the routing and the routing's figure is ignored. Nothing set means 100%. Kept free of the
 * database so both engines share one set of rules.
 */
public final class MrpYield {

    private static final int SCALE = 10;
    /**
     * The decimals a quantity is first rounded to before it is rounded to whole units, so that the last digits left
     * by dividing through a yield or a BoM ratio never make 210 need 211, nor 100 deliver 99.
     */
    private static final int WHOLE_UNIT_TOLERANCE = 4;

    /**
     * What a run declared on one operation so far, with the yield copied onto the run task.
     * @param produced the good units declared, null for none
     * @param rejected the rejected units declared, null for none
     * @param operationYield the operation's yield as a decimal, null when not set
     */
    public record Progress(BigDecimal produced, BigDecimal rejected, BigDecimal operationYield) { }

    /**
     * What an open run is still expected to deliver.
     * @param expectedOutput the good units still to come out of the run, never below zero
     * @param stillToPass per operation in routing order, the units still to pass it
     */
    public record OpenRun(BigDecimal expectedOutput, List<BigDecimal> stillToPass) { }

    private MrpYield() { }

    /**
     * Tells whether a stored yield can be used. A yield above 1 is most often a percentage typed as such, e.g., 98.
     * @param value the stored yield
     * @return true when the value is not set or lies in (0, 1]
     */
    public static boolean isValid(BigDecimal value) {
        return value == null || (value.signum() > 0 && value.compareTo(BigDecimal.ONE) <= 0);
    }

    /**
     * Gives the yield to plan with from a stored value, so that a bad value counts as not set.
     * @param value the stored yield
     * @return the value when it is valid and set, otherwise null
     */
    public static BigDecimal usable(BigDecimal value) {
        return value != null && isValid(value) ? value : null;
    }

    /**
     * Gives the yield that applies to a routing: the product of its operations' yields when any operation has one,
     * otherwise the routing's own overall yield, otherwise 1.
     * @param routingYield the routing's stored yield, null when not set
     * @param operationYields the operations' stored yields in routing order, null entries when not set
     * @return the yield as a decimal, 1 when none applies
     */
    public static BigDecimal combined(BigDecimal routingYield, List<BigDecimal> operationYields) {
        if (!anyOperationYield(operationYields)) {
            return orOne(usable(routingYield));
        }
        BigDecimal product = BigDecimal.ONE;
        for (BigDecimal value : operationYields) {
            product = product.multiply(orOne(usable(value))).setScale(SCALE, RoundingMode.HALF_UP);
        }
        return product;
    }

    /**
     * Gives the share of the units started that reaches each operation. With only an overall routing yield every
     * operation sees every unit started, since the overall figure does not say where units are lost.
     * @param routingYield the routing's stored yield, null when not set
     * @param operationYields the operations' stored yields in routing order, null entries when not set
     * @return one share per operation, in the same order
     */
    public static List<BigDecimal> arrivals(BigDecimal routingYield, List<BigDecimal> operationYields) {
        List<BigDecimal> arrivals = new ArrayList<>(operationYields.size());
        boolean perOperation = anyOperationYield(operationYields);
        BigDecimal reaching = BigDecimal.ONE;
        for (BigDecimal value : operationYields) {
            arrivals.add(reaching);
            if (perOperation) {
                reaching = reaching.multiply(orOne(usable(value))).setScale(SCALE, RoundingMode.HALF_UP);
            }
        }
        return Collections.unmodifiableList(arrivals);
    }

    /**
     * Gives the units to start for the good units needed. Rounded up to a whole unit, since a fraction of a unit
     * cannot be started; left unchanged at a yield of 1 so planning without yield stays exactly as it is.
     * @param good the good units needed
     * @param combined the yield that applies, as from {@link #combined(BigDecimal, List)}
     * @return the units to start
     */
    public static BigDecimal startQuantity(BigDecimal good, BigDecimal combined) {
        if (combined == null || combined.compareTo(BigDecimal.ONE) >= 0 || good.signum() <= 0) {
            return good;
        }
        return good.divide(combined, SCALE, RoundingMode.HALF_UP).setScale(0, RoundingMode.CEILING);
    }

    /**
     * Gives what an open run is still expected to deliver. Planned yield applies only to units not yet through an
     * operation, on top of the quantities declared (see {@link MrpRunProgress}). With operation yields the operations
     * are walked in order; with only the header's overall yield, planned losses already met by declared rejects are
     * not counted twice.
     * @param toProduce the run's quantity to produce
     * @param received the units already received into stock
     * @param headerYield the yield copied onto the run header, null when not set
     * @param ops what each operation declared, in routing order
     * @return the expected output and the units still to pass each operation
     */
    public static OpenRun openRun(BigDecimal toProduce, BigDecimal received, BigDecimal headerYield, List<Progress> ops) {
        BigDecimal toMake = MrpRunProgress.zero(toProduce);
        BigDecimal done = MrpRunProgress.zero(received);
        List<BigDecimal> operationYields = new ArrayList<>(ops.size());
        ops.forEach(op -> operationYields.add(op.operationYield()));
        List<BigDecimal> stillToPass = new ArrayList<>(ops.size());
        if (anyOperationYield(operationYields)) {
            BigDecimal arriving = toMake;
            for (Progress op : ops) {
                BigDecimal produced = MrpRunProgress.zero(op.produced());
                BigDecimal doneHere = produced.add(MrpRunProgress.zero(op.rejected())).max(done);
                BigDecimal still = arriving.subtract(doneHere).max(BigDecimal.ZERO);
                stillToPass.add(still);
                arriving = produced.max(done).add(still.multiply(orOne(usable(op.operationYield()))))
                        .setScale(SCALE, RoundingMode.HALF_UP);
            }
            return new OpenRun(arriving.subtract(done).max(BigDecimal.ZERO), Collections.unmodifiableList(stillToPass));
        }
        BigDecimal rejectedBefore = BigDecimal.ZERO;
        for (Progress op : ops) {
            stillToPass.add(MrpRunProgress.unitsStillToPass(toMake, done, rejectedBefore, op.produced(), op.rejected()));
            rejectedBefore = rejectedBefore.add(MrpRunProgress.zero(op.rejected()));
        }
        // Planned losses already met by declared rejects are not counted twice: the smaller of the two applies.
        BigDecimal planned = toMake.multiply(orOne(usable(headerYield))).subtract(done).max(BigDecimal.ZERO);
        BigDecimal expected = planned.min(MrpRunProgress.expectedOutput(toMake, done, rejectedBefore))
                .setScale(SCALE, RoundingMode.HALF_UP);
        return new OpenRun(expected, Collections.unmodifiableList(stillToPass));
    }

    /**
     * Gives the good units a quantity started delivers at a yield. A product counted in whole units can deliver no
     * fraction of one, so its good units are rounded down; the units started, rounded up, always deliver at least the
     * good units they were started for.
     *
     * @param starts the units started
     * @param yield the yield as a decimal, null or 1 for none
     * @param wholeUnits whether the product is counted in whole units
     * @return the good units, unchanged when no yield applies
     */
    public static BigDecimal goodUnits(BigDecimal starts, BigDecimal yield, boolean wholeUnits) {
        if (yield == null || yield.compareTo(BigDecimal.ONE) >= 0) {
            return starts;
        }
        BigDecimal good = starts.multiply(yield);
        return wholeUnits ? wholeUnits(good) : good.setScale(SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Rounds an expected output down to whole units, as {@link #goodUnits} does.
     *
     * @param expected an expected output
     * @return the whole units in it
     */
    public static BigDecimal wholeUnits(BigDecimal expected) {
        return expected.setScale(WHOLE_UNIT_TOLERANCE, RoundingMode.HALF_UP).setScale(0, RoundingMode.FLOOR);
    }

    /**
     * Gives the units of an order expected to reach one of its operations: the units started times the share that
     * reaches it ({@link #arrivals}), rounded up to whole units for a product counted in whole units, since the parts
     * that operation consumes are issued for every unit that may reach it. A run of 108 with 0.95 at the first
     * operation sends 102.6, so 103, to the second.
     *
     * @param starts the units the order starts
     * @param share the share of them reaching the operation, null or 1 for all
     * @param wholeUnits whether the product is counted in whole units
     * @return the units reaching the operation
     */
    public static BigDecimal unitsReaching(BigDecimal starts, BigDecimal share, boolean wholeUnits) {
        if (share == null || share.compareTo(BigDecimal.ONE) >= 0) {
            return starts;
        }
        return partsNeeded(starts.multiply(share), wholeUnits);
    }

    /**
     * Gives the parts one order needs of a component. A part counted in whole units cannot be issued in a fraction,
     * so its need is rounded up, once for each order: a run of 108 needing 2 sheets each at a 5% scrap factor, 226.8
     * sheets, needs 227. A part measured by weight, volume, length or area keeps the fraction.
     *
     * @param need the parts the order needs, as the BoM computes them
     * @param wholeUnits whether the part is counted in whole units
     * @return the parts to plan for the order
     */
    public static BigDecimal partsNeeded(BigDecimal need, boolean wholeUnits) {
        if (need == null || !wholeUnits) {
            return need;
        }
        return need.setScale(WHOLE_UNIT_TOLERANCE, RoundingMode.HALF_UP).setScale(0, RoundingMode.CEILING);
    }

    private static boolean anyOperationYield(List<BigDecimal> operationYields) {
        return operationYields.stream().anyMatch(v -> usable(v) != null);
    }

    private static BigDecimal orOne(BigDecimal value) {
        return value == null ? BigDecimal.ONE : value;
    }
}
