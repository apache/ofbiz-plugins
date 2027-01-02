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

/**
 * How much a Constrained run proposes when a level has to be made or bought: the net requirement raised to the
 * lot the facility and the supplier ask for.
 *
 * <p>Only what is configured applies, and nothing stands in for a value that is not: {@code
 * ProductFacility.reorderQuantity} is the minimum lot at the facility, as the classic engine applies it, and for a
 * purchase {@code SupplierProduct.minimumOrderQuantity} is the supplier's minimum and {@code
 * SupplierProduct.orderQtyIncrements} the multiple the supplier sells in. A value that is empty or not positive
 * sets no lot. What a lot adds over the net requirement is surplus, which the run hands to the material ledger
 * for later demands and never pegs to the demand that raised it.</p>
 */
public final class MrpLotSize {

    private MrpLotSize() {
    }

    /**
     * The quantity of a level made here: the net requirement, raised to the facility's minimum lot.
     *
     * @param net what the level still needs once stock and supply on order are counted
     * @param reorderQuantity {@code ProductFacility.reorderQuantity}, or null
     * @return the quantity to make; zero when nothing is needed, since a lot is never started for nothing
     */
    public static BigDecimal made(BigDecimal net, BigDecimal reorderQuantity) {
        if (net == null || net.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return isSet(reorderQuantity) && reorderQuantity.compareTo(net) > 0 ? reorderQuantity : net;
    }

    /**
     * The quantity of a purchase: the shortfall raised to the larger of the facility's minimum lot and the
     * supplier's minimum, then rounded up to the supplier's multiple. Rounding comes last because the supplier
     * sells only in its multiple, so a minimum that is not one cannot be ordered as it stands.
     *
     * @param shortfall what the level still needs once stock and supply on order are counted
     * @param reorderQuantity {@code ProductFacility.reorderQuantity}, or null
     * @param minimumOrderQuantity the supplier's minimum order quantity, or null
     * @param orderQtyIncrements the supplier's {@code orderQtyIncrements}, or null
     * @return the quantity to buy; zero when nothing is needed
     */
    public static BigDecimal bought(BigDecimal shortfall, BigDecimal reorderQuantity, BigDecimal minimumOrderQuantity,
            BigDecimal orderQtyIncrements) {
        if (shortfall == null || shortfall.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal quantity = made(shortfall, reorderQuantity);
        if (isSet(minimumOrderQuantity) && minimumOrderQuantity.compareTo(quantity) > 0) {
            quantity = minimumOrderQuantity;
        }
        if (isSet(orderQtyIncrements)) {
            BigDecimal multiples = quantity.divide(orderQtyIncrements, 0, RoundingMode.CEILING);
            quantity = multiples.multiply(orderQtyIncrements);
        }
        return quantity;
    }

    private static boolean isSet(BigDecimal value) {
        return value != null && value.signum() > 0;
    }
}
