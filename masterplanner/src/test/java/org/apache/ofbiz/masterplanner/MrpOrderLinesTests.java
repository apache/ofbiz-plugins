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

import org.junit.jupiter.api.Test;

/**
 * Unit tests for how both MRP engines read order lines: which lines count, where a sales order line is planned, and
 * how much of it is still open. A reservation plays no part in any of them.
 */
public class MrpOrderLinesTests {

    /** An approved line counts on an order in any status but a finished one, a held order included. */
    @Test
    public void anApprovedLineCountsOnAnyOrderNotFinished() {
        for (String status : new String[] {"ORDER_CREATED", "ORDER_PROCESSING", "ORDER_APPROVED", "ORDER_SENT",
                "ORDER_HOLD"}) {
            assertTrue(MrpOrderLines.countsForPlanning(status, "ITEM_APPROVED"), status);
        }
    }

    /** A line of a completed, cancelled or rejected order does not count, even when the line is still approved. */
    @Test
    public void noLineCountsOnAFinishedOrder() {
        for (String status : new String[] {"ORDER_COMPLETED", "ORDER_CANCELLED", "ORDER_REJECTED"}) {
            assertFalse(MrpOrderLines.countsForPlanning(status, "ITEM_APPROVED"), status);
        }
    }

    /** Only an approved line counts. */
    @Test
    public void aLineNotApprovedDoesNotCount() {
        for (String status : new String[] {"ITEM_CREATED", "ITEM_COMPLETED", "ITEM_CANCELLED", "ITEM_REJECTED"}) {
            assertFalse(MrpOrderLines.countsForPlanning("ORDER_APPROVED", status), status);
        }
    }

    /** The ship group's facility comes first, then the origin facility, then the store's inventory facility. */
    @Test
    public void aLineIsPlannedAtTheFirstFacilityItsOrderNames() {
        assertEquals("SHIP", MrpOrderLines.planningFacility("SHIP", "ORIGIN", "STORE"));
        assertEquals("ORIGIN", MrpOrderLines.planningFacility(null, "ORIGIN", "STORE"));
        assertEquals("ORIGIN", MrpOrderLines.planningFacility("", "ORIGIN", "STORE"));
        assertEquals("STORE", MrpOrderLines.planningFacility(null, null, "STORE"));
    }

    /** An order naming no facility is planned nowhere: the engine does not guess one. */
    @Test
    public void anOrderNamingNoFacilityIsPlannedNowhere() {
        assertNull(MrpOrderLines.planningFacility(null, "", null));
    }

    /** What is cancelled or already shipped is no longer open. */
    @Test
    public void theOpenQuantityLeavesOutWhatIsCancelledOrShipped() {
        assertEquals(0, new BigDecimal("60").compareTo(
                MrpOrderLines.openQuantity(new BigDecimal("100"), new BigDecimal("10"), new BigDecimal("30"))));
        assertEquals(0, new BigDecimal("100").compareTo(MrpOrderLines.openQuantity(new BigDecimal("100"), null, null)));
        assertEquals(0, BigDecimal.ZERO.compareTo(
                MrpOrderLines.openQuantity(new BigDecimal("100"), null, new BigDecimal("100"))));
    }
}
