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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.entity.util.EntityUtil;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.LocalDispatcher;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * What a planner does with a simulation as a whole (Scenario Planning): promote it, i.e. approve or reject every
 * requirement of it still simulated, or delete it. Its single requirements are approved or rejected directly, through
 * stock {@code updateRequirement}, as {@code REQ_SIMULATED} may change to either and to nothing else.
 *
 * <p>A simulation's requirements are found through the {@code mrpId} of their pegs, which every peg row carries for
 * the run that wrote it: a key can hold an older simulation's header too, kept by a requirement approved from it, and
 * the key alone would not tell the two apart.</p>
 */
public final class MrpScenarioServices {

    private static final String MODULE = MrpScenarioServices.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";
    private static final Set<String> PROMOTED_STATUSES = Set.of("REQ_APPROVED", "REQ_REJECTED");

    private MrpScenarioServices() {
    }

    /**
     * Service {@code promoteMrpSimulation}: approve or reject every requirement of the simulation still simulated.
     *
     * <p>Each goes through stock {@code updateRequirement}, as approving it alone would, so its status row and whatever
     * approval sets off - a production run for an approved production run requirement - happen exactly as they do for
     * a requirement approved in Order. The headers keep {@code isSimulation}, so the plan can always be traced back to
     * the simulation it came from, and promoting again finds nothing left to change.</p>
     */
    public static Map<String, Object> promoteMrpSimulation(DispatchContext ctx, Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        LocalDispatcher dispatcher = ctx.getDispatcher();
        Locale locale = (Locale) context.get("locale");
        TimeZone timeZone = (TimeZone) context.get("timeZone");
        String statusId = (String) context.get("statusId");
        try {
            if (!PROMOTED_STATUSES.contains(statusId)) {
                throw new MrpRunFailure("ManufacturingMrpScenarioPromoteStatus", UtilMisc.toMap("statusId", statusId));
            }
            List<GenericValue> headers = simulationHeaders(delegator, (String) context.get("mrpId"),
                    (String) context.get("mrpBatchId"));
            List<String> ids = EntityUtil.getFieldListFromEntityList(simulatedRequirements(delegator, headers),
                    "requirementId", true);
            for (String requirementId : ids) {
                Map<String, Object> changed = dispatcher.runSync("updateRequirement", UtilMisc.toMap("requirementId",
                        requirementId, "statusId", statusId, "userLogin", context.get("userLogin"), "locale", locale,
                        "timeZone", timeZone));
                if (ServiceUtil.isError(changed)) {
                    throw new MrpRunFailure("ManufacturingMrpScenarioRequirementNotChanged", UtilMisc.toMap(
                            "requirementId", requirementId, "statusId", statusId,
                            "errorString", ServiceUtil.getErrorMessage(changed)));
                }
            }
            Map<String, Object> result = ServiceUtil.returnSuccess(UtilProperties.getMessage(RESOURCE,
                    "ManufacturingMrpScenarioPromoted", UtilMisc.toMap("requirementCount", ids.size(),
                            "statusId", statusId), locale));
            result.put("requirementCount", (long) ids.size());
            return result;
        } catch (MrpRunFailure e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, e.getLabel(), e.getParams(), locale));
        } catch (GenericEntityException | GenericServiceException e) {
            Debug.logError(e, "Could not promote the simulation " + context.get("mrpId") + " "
                    + context.get("mrpBatchId"), MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpScenarioNotPromoted",
                    UtilMisc.toMap("runId", runIdOf(context), "errorString", e.getMessage()), locale));
        }
    }

    /**
     * Service {@code deleteMrpSimulation}: remove the simulation's requirements still simulated, with their pegging,
     * status and role rows, and its MRP events. A requirement approved or rejected from it stays, and so does its
     * run's header while any such requirement is left, so it can be traced back to the simulation it came from.
     */
    public static Map<String, Object> deleteMrpSimulation(DispatchContext ctx, Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        try {
            List<GenericValue> headers = simulationHeaders(delegator, (String) context.get("mrpId"),
                    (String) context.get("mrpBatchId"));
            List<GenericValue> requirements = simulatedRequirements(delegator, headers);
            // The pegging first, all of it before any requirement: a row names other requirements of the simulation
            // as its parent or as the requirement it was planned from.
            MrpConstrainedService.removePegging(delegator, requirements);
            List<String> ids = EntityUtil.getFieldListFromEntityList(requirements, "requirementId", true);
            for (List<String> batch : MrpIdBatches.of(ids)) {
                EntityCondition ofBatch = EntityCondition.makeCondition("requirementId", EntityOperator.IN, batch);
                delegator.removeByCondition("RequirementStatus", ofBatch);
                delegator.removeByCondition("RequirementRole", ofBatch);
                delegator.removeByCondition("Requirement", ofBatch);
            }
            List<String> runIds = EntityUtil.getFieldListFromEntityList(headers, "mrpId", true);
            delegator.removeByCondition("MrpEvent", EntityCondition.makeCondition("mrpId", EntityOperator.IN, runIds));
            MrpRunHeader.remove(delegator, MrpRunHeader.withoutRequirements(delegator, runIds));
            Map<String, Object> result = ServiceUtil.returnSuccess(UtilProperties.getMessage(RESOURCE,
                    "ManufacturingMrpScenarioDeleted", UtilMisc.toMap("requirementCount", ids.size()), locale));
            result.put("requirementCount", (long) ids.size());
            return result;
        } catch (MrpRunFailure e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, e.getLabel(), e.getParams(), locale));
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not delete the simulation " + context.get("mrpId") + " "
                    + context.get("mrpBatchId"), MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpScenarioNotDeleted",
                    UtilMisc.toMap("runId", runIdOf(context), "errorString", e.getMessage()), locale));
        }
    }

    /**
     * The headers of the simulation named: one run of one facility, or every member of a Facility Group run, each a
     * finished simulation. A batch wins over a run, as the screen sends a member's run with its batch.
     *
     * @throws MrpRunFailure naming why the run cannot be promoted or deleted
     */
    static List<GenericValue> simulationHeaders(Delegator delegator, String mrpId, String mrpBatchId)
            throws GenericEntityException {
        if (UtilValidate.isEmpty(mrpId) && UtilValidate.isEmpty(mrpBatchId)) {
            throw new MrpRunFailure("ManufacturingMrpScenarioNeedsOneRun", null);
        }
        List<GenericValue> headers = new ArrayList<>();
        if (UtilValidate.isNotEmpty(mrpBatchId)) {
            headers.addAll(MrpRunHeader.ofBatch(delegator, mrpBatchId));
            if (headers.isEmpty()) {
                throw new MrpRunFailure("ManufacturingMrpScenarioNotFound", UtilMisc.toMap("runId", mrpBatchId));
            }
        } else {
            GenericValue header = EntityQuery.use(delegator).from("MrpRun").where("mrpId", mrpId).queryOne();
            if (header == null) {
                throw new MrpRunFailure("ManufacturingMrpScenarioNotFound", UtilMisc.toMap("runId", mrpId));
            }
            if (UtilValidate.isNotEmpty(header.getString("mrpBatchId"))) {
                throw new MrpRunFailure("ManufacturingMrpScenarioIsGroupMember", UtilMisc.toMap("mrpId", mrpId,
                        "mrpBatchId", header.getString("mrpBatchId")));
            }
            headers.add(header);
        }
        for (GenericValue header : headers) {
            Map<String, Object> params = UtilMisc.toMap("mrpId", header.getString("mrpId"), "facilityId",
                    header.getString("facilityId"));
            if (!"Y".equals(header.getString("isSimulation"))) {
                throw new MrpRunFailure("ManufacturingMrpScenarioNotSimulated", params);
            }
            if (header.getTimestamp("endDatetime") == null) {
                throw new MrpRunFailure("ManufacturingMrpScenarioUnfinished", params);
            }
        }
        return headers;
    }

    /** The simulation the planner named, for a message: its batch when it has one, else its run. */
    private static Object runIdOf(Map<String, ? extends Object> context) {
        return UtilValidate.isNotEmpty(context.get("mrpBatchId")) ? context.get("mrpBatchId") : context.get("mrpId");
    }

    /** The requirements of these runs still simulated, as the {@code mrpId} of their pegs names them. */
    private static List<GenericValue> simulatedRequirements(Delegator delegator, List<GenericValue> headers)
            throws GenericEntityException {
        List<String> runIds = EntityUtil.getFieldListFromEntityList(headers, "mrpId", true);
        Set<String> pegged = new HashSet<>(EntityQuery.use(delegator).from("RequirementPegging").select("requirementId")
                .distinct().where(EntityCondition.makeCondition("mrpId", EntityOperator.IN, runIds))
                .getFieldList("requirementId"));
        List<GenericValue> requirements = new ArrayList<>();
        for (List<String> batch : MrpIdBatches.of(new ArrayList<>(pegged))) {
            requirements.addAll(EntityQuery.use(delegator).from("Requirement").where(
                    EntityCondition.makeCondition("requirementId", EntityOperator.IN, batch),
                    EntityCondition.makeCondition("statusId", MrpDraftPlan.STATUS_SIMULATED))
                    .orderBy("requirementId").queryList());
        }
        return requirements;
    }
}
