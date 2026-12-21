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

import java.sql.Timestamp;
import java.util.List;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;

/**
 * The run header both MRP engines write: what a run was asked to do, which rule it used, and - for a member of a
 * facility-group run - which cycle it belonged to.
 *
 * <p>One writer for both engines, so the two cannot drift in what a plan of record says about itself.</p>
 */
public final class MrpRunHeader {

    private MrpRunHeader() {
    }

    /**
     * Record what this run was asked to do and which rule it used, replacing this facility's previous header for
     * the same mode.
     *
     * <p>Once planning parameters live in data, "which parameters and which rule produced the plan I am looking
     * at" is otherwise unanswerable - the default rule need not be the one the plan was made under, and a planner
     * may have chosen another. The header is wiped and rewritten with its plan, exactly as the events are, and
     * nothing references it, so there is nothing to dangle.</p>
     *
     * <p>{@code startDatetime} is the engine's own reference moment rather than an insert timestamp: that value
     * anchors the planning fence and every clamped start date, and a stamp taken here would drift by seconds and
     * misreport the anchor every date in the plan was measured against.</p>
     *
     * <p>A member of a facility-group run names its group and the run's batch, and leaves the previous header in
     * place: the member's plan is a draft until the whole group run is planned ({@link MrpDraftPlan}), and until
     * then the previous header is still the plan of record. The group run replaces it when it publishes.</p>
     *
     * @param planningHorizonDays the horizon the engine planned to, or null for an engine that reads none
     * @param facilityGroupId the group of the run this facility is a member of, or null for a run of one facility
     * @param mrpBatchId the batch of that group run, or null for a run of one facility
     */
    public static void write(Delegator delegator, String mrpId, String mrpModeEnumId, String facilityId,
            MrpRuleInForce.SettledRule rule, String mrpName, Integer planningHorizonDays, Integer defaultYearsOffset,
            Timestamp startDatetime, String facilityGroupId, String mrpBatchId) throws GenericEntityException {
        if (UtilValidate.isEmpty(mrpBatchId)) {
            delegator.removeByAnd("MrpRun", UtilMisc.toMap("facilityId", facilityId, "mrpModeEnumId", mrpModeEnumId));
        }
        GenericValue header = delegator.makeValue("MrpRun", UtilMisc.toMap(
                "mrpId", mrpId,
                "mrpName", mrpName,
                "mrpModeEnumId", mrpModeEnumId,
                "startDatetime", startDatetime,
                "facilityId", facilityId,
                "facilityGroupId", facilityGroupId,
                "mrpBatchId", mrpBatchId,
                "mrpRuleId", rule.getMrpRuleId(),
                "isRuleOverridden", rule.overriddenIndicator()));
        if (planningHorizonDays != null) {
            header.set("planningHorizonDays", planningHorizonDays.longValue());
        }
        if (defaultYearsOffset != null) {
            header.set("defaultYrsOffset", defaultYearsOffset.longValue());
        }
        header.create();
    }

    /**
     * Stamp the run's finish on its header, so a header with no end date marks a run that did not finish.
     *
     * <p>Not called for a member of a facility-group run: its plan is finished only when every member is planned,
     * and the group run stamps every member's header then ({@link #closeBatch}). A member header left without an
     * end date is what marks the plan of a group run that never finished.</p>
     */
    public static void close(Delegator delegator, String mrpId) throws GenericEntityException {
        delegator.storeByCondition("MrpRun", UtilMisc.toMap("endDatetime", UtilDateTime.nowTimestamp()),
                EntityCondition.makeCondition("mrpId", mrpId));
    }

    /**
     * The headers a facility-group run's members wrote, one per member.
     */
    public static List<GenericValue> ofBatch(Delegator delegator, String mrpBatchId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpRun").where("mrpBatchId", mrpBatchId).queryList();
    }

    /**
     * Whether a member of a facility-group run wrote its header under that run's batch.
     *
     * @return false when it did not, which would leave its plan outside the run that publishes it
     */
    public static boolean inBatch(Delegator delegator, String mrpId, String mrpBatchId) throws GenericEntityException {
        GenericValue header = EntityQuery.use(delegator).from("MrpRun").where("mrpId", mrpId).queryOne();
        return header != null && mrpBatchId.equals(header.getString("mrpBatchId"));
    }

    /**
     * Make each member's header of a facility-group run the plan of record: every other header of its facility in
     * the same mode is removed, as a run of one facility removes it when it writes its own, and every member's
     * header is stamped finished.
     */
    public static void closeBatch(Delegator delegator, String mrpBatchId) throws GenericEntityException {
        for (GenericValue header : ofBatch(delegator, mrpBatchId)) {
            delegator.removeByCondition("MrpRun", EntityCondition.makeCondition(
                    EntityCondition.makeCondition("facilityId", header.getString("facilityId")),
                    EntityCondition.makeCondition("mrpModeEnumId", header.getString("mrpModeEnumId")),
                    EntityCondition.makeCondition("mrpId", EntityOperator.NOT_EQUAL, header.getString("mrpId"))));
        }
        delegator.storeByCondition("MrpRun", UtilMisc.toMap("endDatetime", UtilDateTime.nowTimestamp()),
                EntityCondition.makeCondition("mrpBatchId", mrpBatchId));
    }
}
