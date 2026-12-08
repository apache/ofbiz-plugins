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
 * <p>The Unconstrained run never cuts a quantity, so the only reason it records is {@link #LEAD_TIME}: a requirement
 * whose lead time starts it before the run, so it can only arrive after the demand it serves.</p>
 *
 * @param reasonEnumId the {@code MRP_CONSTRAINT} enumeration
 * @param productId the product the constraint is about
 * @param fixedAssetId the work center, for a constraint about one
 * @param calendarId the calendar the lead time is walked through, when known
 */
public record MrpConstraint(String reasonEnumId, String productId, String fixedAssetId, String calendarId) {

    /** The lead time brings the product in after it is needed. Names the product and its calendar. */
    public static final String LEAD_TIME = "MRP_CNST_LEAD_TIME";

    static MrpConstraint leadTime(String productId, String calendarId) {
        return new MrpConstraint(LEAD_TIME, productId, null, calendarId);
    }
}
