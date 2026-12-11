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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for which facility a Constrained run plans a sales order ship group at: the one it ships from, or, when
 * it names none, the one it is reserved at - so no order line is planned at two facilities.
 */
public class MrpSalesDemandFacilityTests {

    /** A ship group naming a facility is planned there. */
    @Test
    public void aShipGroupIsPlannedAtTheFacilityItShipsFrom() {
        assertTrue(MrpConstrainedService.shipsFrom("MFG_STORE1", "MFG_STORE1"));
    }

    /**
     * Reserved at another facility, a ship group naming a facility is not planned there as well: it would be planned
     * twice, each facility raising supply for the same line.
     */
    @Test
    public void aShipGroupReservedElsewhereIsNotPlannedThereToo() {
        assertFalse(MrpConstrainedService.shipsFrom("WebStoreWarehouse", "MFG_STORE1"));
    }

    /** A ship group naming no facility is planned where it is reserved, the only facility it can be found at. */
    @Test
    public void aShipGroupNamingNoFacilityIsPlannedWhereItIsReserved() {
        assertTrue(MrpConstrainedService.shipsFrom("WebStoreWarehouse", null));
        assertTrue(MrpConstrainedService.shipsFrom("WebStoreWarehouse", ""));
    }
}
