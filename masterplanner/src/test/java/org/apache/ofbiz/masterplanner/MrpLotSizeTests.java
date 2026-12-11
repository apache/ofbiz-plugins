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

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpLotSize}: the facility's minimum lot ({@code ProductFacility.reorderQuantity}) and, for a
 * purchase, the supplier's minimum and its rounding multiple ({@code SupplierProduct.orderQtyIncrements}), with what
 * they add over the need going to stock rather than to the demand.
 */
public class MrpLotSizeTests {

    private static BigDecimal qty(String value) {
        return new BigDecimal(value);
    }

    @Test
    public void aNeedBelowTheMinimumLotIsMadeInTheMinimumLot() {
        assertEquals(qty("50"), MrpLotSize.made(qty("12"), qty("50")));
    }

    @Test
    public void aNeedAboveTheMinimumLotIsMadeAsItIs() {
        assertEquals(qty("70"), MrpLotSize.made(qty("70"), qty("50")));
    }

    @Test
    public void noMinimumLotOnFileLeavesTheNeedAsItIs() {
        assertEquals(qty("12"), MrpLotSize.made(qty("12"), null));
        assertEquals(qty("12"), MrpLotSize.made(qty("12"), qty("0")), "a minimum lot that is not positive sets no lot");
    }

    @Test
    public void nothingNeededStartsNoLot() {
        assertEquals(BigDecimal.ZERO, MrpLotSize.made(BigDecimal.ZERO, qty("50")));
        assertEquals(BigDecimal.ZERO, MrpLotSize.bought(BigDecimal.ZERO, qty("50"), qty("10"), qty("6")));
    }

    @Test
    public void aPurchaseIsRoundedUpToTheSuppliersMultiple() {
        assertEquals(qty("18"), MrpLotSize.bought(qty("13"), null, null, qty("6")));
        assertEquals(qty("12"), MrpLotSize.bought(qty("12"), null, null, qty("6")),
                "a need that is already a multiple is bought as it is");
    }

    @Test
    public void theMinimumLotIsRaisedToTheSuppliersMultipleToo() {
        assertEquals(qty("54"),
                MrpLotSize.bought(qty("13"), qty("50"), null, qty("6")),
                "the lot of 50 cannot be bought in sixes, so 54 is");
    }

    @Test
    public void theLargerOfTheMinimumLotAndTheSupplierMinimumApplies() {
        assertEquals(qty("100"), MrpLotSize.bought(qty("13"), qty("50"), qty("100"), null));
        assertEquals(qty("50"), MrpLotSize.bought(qty("13"), qty("50"), qty("20"), null));
    }

    /** What the lot adds over the shortfall is surplus: the planner credits it to the ledger for later demands. */
    @Test
    public void whatTheLotAddsIsSurplusForLaterDemands() {
        BigDecimal shortfall = qty("13");
        BigDecimal bought = MrpLotSize.bought(shortfall, null, qty("20"), qty("6"));
        assertEquals(qty("24"), bought);
        MrpMaterialLedger ledger = new MrpMaterialLedger();
        ledger.register("RAW", BigDecimal.ZERO);
        ledger.credit("RAW", bought.subtract(shortfall));
        assertEquals(0, qty("11").compareTo(ledger.available("RAW")),
                "a later demand nets the 11 the first one did not need");
    }
}
