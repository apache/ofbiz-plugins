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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for which facility both MRP engines plan a sales order ship group at: the first its order names, so no
 * order line is planned at two facilities, and none is planned where it merely happens to be reserved.
 */
public class MrpSalesDemandFacilityTests {

    /** A ship group naming a facility is planned there. */
    @Test
    public void aShipGroupIsPlannedAtTheFacilityItShipsFrom() {
        assertEquals("MFG_STORE1", MrpOrderLines.planningFacility("MFG_STORE1", "MFG_PLANT", "WebStoreWarehouse"));
    }

    /** A ship group naming a facility is planned there alone, whatever else the order names. */
    @Test
    public void aShipGroupNamingAFacilityIsNotPlannedElsewhereToo() {
        assertNotEquals("WebStoreWarehouse",
                MrpOrderLines.planningFacility("MFG_STORE1", null, "WebStoreWarehouse"));
    }

    /** A ship group naming no facility is planned at the order's origin facility. */
    @Test
    public void aShipGroupNamingNoFacilityIsPlannedAtTheOriginFacility() {
        assertEquals("MFG_PLANT", MrpOrderLines.planningFacility(null, "MFG_PLANT", "WebStoreWarehouse"));
        assertEquals("MFG_PLANT", MrpOrderLines.planningFacility("", "MFG_PLANT", "WebStoreWarehouse"));
    }
}
