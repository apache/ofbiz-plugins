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

import java.util.Arrays;
import java.util.Collections;

import org.junit.jupiter.api.Test;

/** Where a machine stands: a unit at one facility when located, a class every facility has when not. */
public class MrpAssetLocationTests {

    @Test
    public void aLocatedPoolStandsWhereItSaysAndADisagreeingMemberIsAConflict() {
        MrpAssetLocation.PoolLocation agreeing = MrpAssetLocation.poolLocation("PLANT_A", Arrays.asList(null, "PLANT_A"));
        assertEquals("PLANT_A", agreeing.getFacilityId());
        assertFalse(agreeing.isConflicting());
        assertTrue(MrpAssetLocation.poolLocation("PLANT_A", Arrays.asList("PLANT_B")).isConflicting());
    }

    @Test
    public void anUnlocatedPoolTakesItsMembersLocationOnlyWhenTheyAgree() {
        assertEquals("PLANT_A",
                MrpAssetLocation.poolLocation(null, Arrays.asList("PLANT_A", null, "PLANT_A")).getFacilityId());
        MrpAssetLocation.PoolLocation split = MrpAssetLocation.poolLocation(null, Arrays.asList("PLANT_A", "PLANT_B"));
        assertNull(split.getFacilityId(), "members that disagree leave the pool unlocated");
        assertTrue(split.isConflicting(), "and are reported");
        MrpAssetLocation.PoolLocation none = MrpAssetLocation.poolLocation(null, Collections.emptyList());
        assertNull(none.getFacilityId());
        assertFalse(none.isConflicting());
    }

    @Test
    public void onlyALocatedAssetNamedFromAnotherFacilityIsBookedElsewhere() {
        assertTrue(MrpAssetLocation.bookedElsewhere("PLANT_A", "STORE_1"));
        assertFalse(MrpAssetLocation.bookedElsewhere("PLANT_A", "PLANT_A"), "its own facility");
        assertFalse(MrpAssetLocation.bookedElsewhere(null, "STORE_1"), "a class of machine is every facility's own");
        assertFalse(MrpAssetLocation.bookedElsewhere("PLANT_A", null), "no facility being planned, nothing to compare");
    }
}
