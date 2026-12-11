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
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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
     * Record what this run was asked to do and which rule it used.
     *
     * <p>Once planning parameters live in data, "which parameters and which rule produced the plan I am looking
     * at" is otherwise unanswerable - the default rule need not be the one the plan was made under, and a planner
     * may have chosen another. The previous header of the plan this run replaces is not removed here but with that
     * plan's requirements, and only once none of them is left ({@link #withoutRequirements}): one the planner
     * approved or rejected keeps its run's header, so it can be traced back to it (Scenario Planning).</p>
     *
     * <p>{@code startDatetime} is the engine's own reference moment rather than an insert timestamp: that value
     * anchors the planning fence and every clamped start date, and a stamp taken here would drift by seconds and
     * misreport the anchor every date in the plan was measured against.</p>
     *
     * <p>A member of a facility-group run names its group and the run's batch: the member's plan is a draft until the
     * whole group run is planned ({@link MrpDraftPlan}), and until then the previous header is still the plan of
     * record. The group run replaces it when it publishes.</p>
     *
     * @param planningHorizonDays the horizon the engine planned to, or null for an engine that reads none
     * @param facilityGroupId the group of the run this facility is a member of, or null for a run of one facility
     * @param mrpBatchId the batch of that group run, or null for a run of one facility
     * @param simulation whether the run is a simulation (Scenario Planning), which the header says for good, even once
     *        its requirements are approved
     */
    public static void write(Delegator delegator, String mrpId, String mrpModeEnumId, String facilityId,
            MrpRuleInForce.SettledRule rule, String mrpName, Integer planningHorizonDays, Integer defaultYearsOffset,
            Timestamp startDatetime, String facilityGroupId, String mrpBatchId, boolean simulation)
            throws GenericEntityException {
        GenericValue header = delegator.makeValue("MrpRun", UtilMisc.toMap(
                "mrpId", mrpId,
                "mrpName", mrpName,
                "mrpModeEnumId", mrpModeEnumId,
                "startDatetime", startDatetime,
                "facilityId", facilityId,
                "facilityGroupId", facilityGroupId,
                "mrpBatchId", mrpBatchId,
                "mrpRuleId", rule.getMrpRuleId(),
                "isRuleOverridden", rule.overriddenIndicator(),
                "isSimulation", simulation ? "Y" : "N"));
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
     * Stamp every member's header of a facility-group run finished, which makes it the plan of record of its key. The
     * headers of the plans it replaced went with those plans when the run published ({@link #replacedRuns}).
     */
    public static void closeBatch(Delegator delegator, String mrpBatchId) throws GenericEntityException {
        delegator.storeByCondition("MrpRun", UtilMisc.toMap("endDatetime", UtilDateTime.nowTimestamp()),
                EntityCondition.makeCondition("mrpBatchId", mrpBatchId));
    }

    /**
     * The runs that proposed these requirements, as their pegs name them: a requirement carries no mrpId of its own,
     * while every peg row records the run that wrote it.
     *
     * @param requirementIds the requirements, read before they are removed
     * @return the distinct {@code mrpId}s of their pegs
     */
    public static Set<String> runsOf(Delegator delegator, List<String> requirementIds) throws GenericEntityException {
        Set<String> mrpIds = new HashSet<>();
        for (List<String> batch : MrpIdBatches.of(requirementIds)) {
            mrpIds.addAll(EntityQuery.use(delegator).from("RequirementPegging").select("mrpId").distinct()
                    .where(EntityCondition.makeCondition("requirementId", EntityOperator.IN, batch),
                            EntityCondition.makeCondition("mrpId", EntityOperator.NOT_EQUAL, null))
                    .getFieldList("mrpId"));
        }
        return mrpIds;
    }

    /**
     * The earlier runs of a key a run replaces (Scenario Planning): the key's runs of the same kind, real or
     * simulated, and the runs the requirements it just removed came from ({@code touchedMrpIds}). Their events go
     * with them; their headers go too unless a requirement of theirs is left ({@link #withoutRequirements}).
     *
     * @param simulation whether the run replacing them is a simulation
     * @param touchedMrpIds the runs of the requirements just removed ({@link #runsOf})
     * @param keptMrpIds runs that stay whatever they hold - a facility-group run's own members - or null
     * @return the {@code mrpId}s replaced
     */
    public static Set<String> replacedRuns(Delegator delegator, MrpPlanKey key, boolean simulation,
            Collection<String> touchedMrpIds, Collection<String> keptMrpIds) throws GenericEntityException {
        EntityCondition candidates = key.headersOfKind(simulation);
        if (UtilValidate.isNotEmpty(touchedMrpIds)) {
            candidates = EntityCondition.makeCondition(candidates, EntityOperator.OR, EntityCondition.makeCondition(
                    key.headers(), EntityOperator.AND,
                    EntityCondition.makeCondition("mrpId", EntityOperator.IN, touchedMrpIds)));
        }
        Set<String> replaced = new HashSet<>(EntityQuery.use(delegator).from("MrpRun").where(candidates)
                .getFieldList("mrpId"));
        if (keptMrpIds != null) {
            replaced.removeAll(keptMrpIds);
        }
        return replaced;
    }

    /**
     * Of these runs, those no peg names any more, i.e. none of whose requirements is left, whose headers can go. A
     * run one of whose requirements the planner approved or rejected keeps its header, so that requirement can always
     * be traced back to the run, its rule and whether it was a simulation; the pegs carry the rest. A run that
     * proposed nothing goes with the next run of its kind.
     *
     * @param mrpIds the runs replaced ({@link #replacedRuns})
     * @return the {@code mrpId}s whose headers go
     */
    public static Set<String> withoutRequirements(Delegator delegator, Collection<String> mrpIds)
            throws GenericEntityException {
        Set<String> empty = new HashSet<>(mrpIds);
        if (!empty.isEmpty()) {
            empty.removeAll(EntityQuery.use(delegator).from("RequirementPegging").select("mrpId").distinct()
                    .where(EntityCondition.makeCondition("mrpId", EntityOperator.IN, empty)).getFieldList("mrpId"));
        }
        return empty;
    }

    /**
     * Narrow the events a removal may reach to those of no run that stays: not a header among {@code ofHeaders}, nor
     * one of {@code keptMrpIds}. So the events of another rule's run, or of the other kind's, stay with it, while those
     * of a replaced run - even one whose header a decided requirement keeps - and those of a run that never had a
     * header go.
     *
     * @param ofScope the events the caller may remove, e.g. a facility's events of a mode
     * @param ofHeaders the headers whose events stay, e.g. the facility's of that mode, less the replaced runs
     * @param keptMrpIds runs whose events stay whatever they are, or null
     * @return the condition on {@code MrpEvent}
     */
    public static EntityCondition eventsWithoutRun(Delegator delegator, EntityCondition ofScope,
            EntityCondition ofHeaders, Collection<String> keptMrpIds) throws GenericEntityException {
        Set<String> live = new HashSet<>(EntityQuery.use(delegator).from("MrpRun").where(ofHeaders)
                .getFieldList("mrpId"));
        if (keptMrpIds != null) {
            live.addAll(keptMrpIds);
        }
        return live.isEmpty() ? ofScope : EntityCondition.makeCondition(ofScope, EntityOperator.AND,
                EntityCondition.makeCondition("mrpId", EntityOperator.NOT_IN, live));
    }

    /** Remove these runs' headers; their events are the caller's to remove first. */
    public static void remove(Delegator delegator, Collection<String> mrpIds) throws GenericEntityException {
        if (UtilValidate.isNotEmpty(mrpIds)) {
            delegator.removeByCondition("MrpRun", EntityCondition.makeCondition("mrpId", EntityOperator.IN, mrpIds));
        }
    }
}
