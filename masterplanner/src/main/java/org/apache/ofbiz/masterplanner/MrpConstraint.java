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

/**
 * Something that held a demand back at one level of its plan: the {@code MRP_CONSTRAINT} reason and the product,
 * work center or calendar it names, as recorded on a {@code RequirementPeggingConstraint} row.
 *
 * <p>The Unconstrained run never cuts a quantity, so the only reasons it records are {@link #PROD_LEAD_TIME} and
 * {@link #LEAD_TIME}: a requirement whose lead time starts it before the run, so it can only arrive after the demand it
 * serves.</p>
 *
 * @param reasonEnumId the {@code MRP_CONSTRAINT} enumeration
 * @param productId the product the constraint is about
 * @param fixedAssetId the work center, for a constraint about one
 * @param calendarId the calendar the lead time is walked through, when known
 */
public record MrpConstraint(String reasonEnumId, String productId, String fixedAssetId, String calendarId) {

    /**
     * A bought component can be obtained within the horizon, but the supplier's lead time brings it in after it is
     * needed. Names the component and the SUPPLIER calendar the lead time is walked through.
     */
    public static final String LEAD_TIME = "MRP_CNST_LEAD_TIME";
    /**
     * A made level could not be made before its need even on free work centers: the need leaves less working time
     * than its routing takes, and none of its work centers was booked or closed in that time. Names the level and the
     * calendar of the work center that had too little time. A bought component is late by {@link #LEAD_TIME}.
     */
    public static final String PROD_LEAD_TIME = "MRP_CNST_MFG_LT";

    static MrpConstraint leadTime(String productId, String calendarId) {
        return new MrpConstraint(LEAD_TIME, productId, null, calendarId);
    }

    static MrpConstraint productionLeadTime(String productId, String calendarId) {
        return new MrpConstraint(PROD_LEAD_TIME, productId, null, calendarId);
    }
}
