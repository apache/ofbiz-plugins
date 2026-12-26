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

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.apache.ofbiz.base.util.UtilValidate;

/**
 * Where a fixed asset stands, read from {@code FixedAsset.locatedAtFacilityId} - the one place the engine asks.
 *
 * <p>A located asset is one physical unit at that facility. An unlocated asset is a class of machine, of which each
 * facility has its own instance: routings are not facility-scoped, so an asset a routing names for several
 * facilities can only be a class. Locating an asset is the affirmative statement - "this unit, here".</p>
 *
 * <p>Nothing here changes a booking. A member naming a unit another facility owns is reported and still planned on
 * the unit's real calendar: refusing the asset would hand the member the default calendar instead, and an invented
 * machine is worse than a double-booked real one. Sharing a unit between facilities needs a declared entitlement
 * and a shared ledger, which this model deliberately does not pretend to have.</p>
 */
public final class MrpAssetLocation {

    private MrpAssetLocation() {
    }

    /**
     * A pool's location: its own when set, else its members' when every located member agrees, else none.
     *
     * <p>Members disagreeing with each other, or with a located pool, are a data error: the pool cannot be one unit
     * in two places.</p>
     *
     * @param ownLocation     the pool's own {@code locatedAtFacilityId}, or null
     * @param memberLocations each member's own {@code locatedAtFacilityId}, null for an unlocated member
     */
    public static PoolLocation poolLocation(String ownLocation, List<String> memberLocations) {
        Set<String> located = new LinkedHashSet<>(memberLocations);
        located.remove(null);
        if (ownLocation != null) {
            located.remove(ownLocation);
            return new PoolLocation(ownLocation, UtilValidate.isNotEmpty(located));
        }
        return located.size() == 1 ? new PoolLocation(located.iterator().next(), false)
                : new PoolLocation(null, located.size() > 1);
    }

    /** Whether the facility being planned is naming a unit that stands at another facility. */
    public static boolean bookedElsewhere(String location, String planningFacilityId) {
        return location != null && planningFacilityId != null && !location.equals(planningFacilityId);
    }

    /** A pool's resolved location, and whether its members disagreed. */
    public static final class PoolLocation {
        private final String facilityId;
        private final boolean conflicting;

        private PoolLocation(String facilityId, boolean conflicting) {
            this.facilityId = facilityId;
            this.conflicting = conflicting;
        }

        /** The facility the pool stands at, or null when it is a class of machine. */
        public String getFacilityId() {
            return facilityId;
        }

        /** Whether located members disagreed with each other or with the pool. */
        public boolean isConflicting() {
            return conflicting;
        }
    }
}
