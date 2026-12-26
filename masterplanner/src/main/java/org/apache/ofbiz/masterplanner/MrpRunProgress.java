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
     * Reads a quantity that may not be recorded as zero, as OFBiz leaves the quantities of a run empty until set.
     *
     * @param value the recorded quantity
     * @return the value, or zero when null
     */
    static BigDecimal zero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static BigDecimal atLeastZero(BigDecimal value) {
        return value.signum() < 0 ? BigDecimal.ZERO : value;
    }
}
