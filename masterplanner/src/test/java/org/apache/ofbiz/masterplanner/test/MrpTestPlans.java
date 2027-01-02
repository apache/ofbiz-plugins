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
package org.apache.ofbiz.masterplanner.test;

import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;

/** What the integration suites read of a facility's plans, once for all of them. */
final class MrpTestPlans {

    private MrpTestPlans() {
    }

    /**
     * The rule of the facility's latest Constrained run. A facility keeps a plan per rule (Scenario Planning), so a case
     * that plans it under a second rule reads the plan that run made; the first rule's stays beside it.
     *
     * @return the rule, or {@code null} when the facility has no Constrained run or its latest ran without a rule
     */
    static String latestConstrainedRule(Delegator delegator, String facilityId) throws GenericEntityException {
        GenericValue run = EntityQuery.use(delegator).from("MrpRun").where("facilityId", facilityId,
                "mrpModeEnumId", "MRP_CONSTRAINED").orderBy("-startDatetime").queryFirst();
        return run == null ? null : run.getString("mrpRuleId");
    }
}
