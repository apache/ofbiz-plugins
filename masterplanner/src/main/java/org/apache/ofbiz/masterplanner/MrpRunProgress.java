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
import java.util.List;

import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;

/**
 * How MRP reads an open Production Run's progress.
 *
 * <p>OFBiz records progress on each operation of a run, not only on its header: while an operation is running, the
 * operator declares good and rejected units on it ({@code updateProductionRunTask} fills the task's
 * {@code quantityProduced} and {@code quantityRejected}). Good units reach the header's {@code quantityProduced} only
 * when the run's output is received into stock; rejected units never reach it. Reading the header alone books an
 * operation half way through for all its units, and expects output from units already rejected.</p>
 *
 * <p>Good units declared but not yet received are not on hand: no stock moved with the declaration, so they stay in
 * the run's expected output, dated with the run. Rejected units leave it at once, because a run is normally closed
 * short rather than having its quantity lowered.</p>
 */
public final class MrpRunProgress {

    private MrpRunProgress() {
    }

    /**
     * What an open run is still expected to deliver: its quantity to produce, less what has been received into stock,
     * less what any of its operations rejected. Never below zero; a run expecting nothing has no work left either,
     * since each of its units was received, so passed every operation, or rejected, so left the line.
     *
     * @param quantityToProduce the run's quantity to produce
     * @param received the units received into stock from the run
     * @param rejected the units rejected at any of its operations
     * @return the units still expected out of the run
     */
    public static BigDecimal expectedOutput(BigDecimal quantityToProduce, BigDecimal received, BigDecimal rejected) {
        return atLeastZero(zero(quantityToProduce).subtract(zero(received)).subtract(zero(rejected)));
    }

    /**
     * The units that still have to pass one operation of an open run: the run's quantity to produce, less the units
     * rejected at earlier operations, which never reach this one, less the units already done here.
     *
     * <p>Units done here are the larger of what this operation declared, good and rejected, and what the run has
     * received: a received unit has certainly passed every operation, so an operation nobody declared is not booked
     * for units already in stock, and a run with nothing declared is booked for every unit not yet received.</p>
     *
     * @param quantityToProduce the run's quantity to produce
     * @param received the units received into stock from the run
     * @param rejectedBefore the units rejected at the operations before this one
     * @param producedHere the good units declared on this operation
     * @param rejectedHere the units rejected at this operation
     * @return the units still to pass this operation, never below zero
     */
    public static BigDecimal unitsStillToPass(BigDecimal quantityToProduce, BigDecimal received,
            BigDecimal rejectedBefore, BigDecimal producedHere, BigDecimal rejectedHere) {
        BigDecimal doneHere = zero(producedHere).add(zero(rejectedHere)).max(zero(received));
        return atLeastZero(zero(quantityToProduce).subtract(zero(rejectedBefore)).subtract(doneHere));
    }

    /**
     * The units rejected at any of the given operations of one run, finished or not.
     *
     * @param tasks the run's PROD_ORDER_TASK work efforts
     * @return the units rejected
     */
    public static BigDecimal rejectedUnits(List<GenericValue> tasks) {
        BigDecimal total = BigDecimal.ZERO;
        for (GenericValue task : tasks) {
            total = total.add(zero(task.getBigDecimal("quantityRejected")));
        }
        return total;
    }

    /**
     * The units rejected at any operation of the run, read from its {@code PROD_ORDER_TASK} children.
     *
     * @param delegator the delegator
     * @param productionRunId the run header's workEffortId
     * @return the units rejected
     * @throws GenericEntityException when the run's tasks cannot be read
     */
    public static BigDecimal rejectedUnits(Delegator delegator, String productionRunId) throws GenericEntityException {
        return rejectedUnits(EntityQuery.use(delegator).from("WorkEffort")
                .where("workEffortParentId", productionRunId, "workEffortTypeId", "PROD_ORDER_TASK").queryList());
    }

    /**
     * Reads a quantity that may not be recorded as zero, as OFBiz leaves the quantities of a run empty until set.
     *
     * @param value the recorded quantity
     * @return the value, or zero when null
     */
    static BigDecimal zero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * The units waiting in front of one operation of an open run: the good units the operation before it passed on,
     * less what this operation has already done, good and rejected, or what the run has received when that is more.
     *
     * @param passedOnBefore the good units the operation before passed on; the run's quantity for the first operation
     * @param received the units received into stock from the run
     * @param producedHere the good units declared on this operation
     * @param rejectedHere the units rejected at this operation
     * @return the units waiting, never below zero
     */
    public static BigDecimal unitsWaiting(BigDecimal passedOnBefore, BigDecimal received, BigDecimal producedHere,
            BigDecimal rejectedHere) {
        BigDecimal doneHere = zero(producedHere).add(zero(rejectedHere)).max(zero(received));
        return atLeastZero(zero(passedOnBefore).subtract(doneHere));
    }

    /**
     * How long before the operation ahead of it finishes an operation of an open run may start on the units waiting in
     * front of it, running unbroken without running out part-way.
     *
     * <p>The units still to come arrive at the rate of the operation ahead, the last as it finishes. Started this far
     * ahead, the operation reaches its last unit only once that unit is there, and the first unit still to come only
     * once that one is there too; between the two the arrivals keep pace, since both change at a steady rate.</p>
     *
     * @param workMillis the operation's booked time: its setup, when still ahead, and its time for the units to pass it
     * @param perUnitMillis the operation's time per unit
     * @param unitsToPass the units still to pass the operation
     * @param unitsWaiting the units already waiting in front of it
     * @param perUnitMillisBefore the time per unit of the operation ahead; 0 when unknown
     * @return the lead in work millis: 0 when nothing waits, so the operation starts as the one ahead finishes, and
     *         {@link Long#MAX_VALUE} when every unit it still needs is already waiting
     */
    public static long startLeadMillis(long workMillis, long perUnitMillis, BigDecimal unitsToPass,
            BigDecimal unitsWaiting, long perUnitMillisBefore) {
        BigDecimal toPass = zero(unitsToPass);
        BigDecimal waiting = zero(unitsWaiting).min(toPass);
        if (waiting.signum() <= 0 || perUnitMillis <= 0L) {
            return 0L;
        }
        BigDecimal toCome = toPass.subtract(waiting);
        if (toCome.signum() <= 0) {
            return Long.MAX_VALUE;
        }
        BigDecimal perUnit = BigDecimal.valueOf(perUnitMillis);
        long setup = Math.max(0L, workMillis - perUnit.multiply(toPass).longValue());
        long untilTheLastUnit = Math.max(0L, workMillis - perUnitMillis);
        if (perUnitMillisBefore <= 0L) {
            return untilTheLastUnit;
        }
        long untilTheFirstToCome = setup + perUnit.multiply(waiting).longValue()
                + BigDecimal.valueOf(perUnitMillisBefore).multiply(toCome.subtract(BigDecimal.ONE).max(BigDecimal.ZERO))
                        .longValue();
        return Math.min(untilTheLastUnit, untilTheFirstToCome);
    }

    private static BigDecimal atLeastZero(BigDecimal value) {
        return value.signum() < 0 ? BigDecimal.ZERO : value;
    }
}
