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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * The resources a Constrained run planned each routing task of a production requirement on
 * ({@code RequirementFixedAsset}): written with the requirement, read back when it is approved.
 */
public final class MrpRequirementResources {

    static final String ENTITY = "RequirementFixedAsset";
    private static final String MODULE = MrpRequirementResources.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";

    private MrpRequirementResources() {
    }

    /**
     * After a Production Run is made from a requirement: every resource each run task was planned on is assigned
     * to it (WorkEffortFixedAssetAssign, Assigned, for the planned window), and a task planned on an alternate is
     * moved to it, with the alternate's times and the planned dates. Nothing for a requirement with no rows.
     *
     * @param dctx the dispatch context
     * @param context requirementId and the productionRunId the stock service made
     * @return success, or an error when the rows cannot be written
     */
    public static Map<String, Object> assignPlannedFixedAssets(DispatchContext dctx, Map<String, ? extends Object> context) {
        Delegator delegator = dctx.getDelegator();
        String requirementId = (String) context.get("requirementId");
        String productionRunId = (String) context.get("productionRunId");
        Map<String, List<MrpTaskResources.Booking>> recorded = recorded(delegator, requirementId);
        if (recorded.isEmpty() || UtilValidate.isEmpty(productionRunId)) {
            return ServiceUtil.returnSuccess();
        }
        try {
            for (GenericValue runTask : EntityQuery.use(delegator).from("WorkEffort")
                    .where("workEffortParentId", productionRunId, "workEffortTypeId", "PROD_ORDER_TASK").queryList()) {
                GenericValue template = EntityQuery.use(delegator).from("WorkEffortAssoc")
                        .where("workEffortIdTo", runTask.getString("workEffortId"),
                                "workEffortAssocTypeId", "WORK_EFF_TEMPLATE").queryFirst();
                List<MrpTaskResources.Booking> rows = template == null ? null
                        : recorded.get(template.getString("workEffortIdFrom"));
                if (rows == null) {
                    continue;
                }
                for (MrpTaskResources.Booking b : rows) {
                    if (b.start() == null) {
                        continue;
                    }
                    delegator.createOrStore(delegator.makeValue("WorkEffortFixedAssetAssign", UtilMisc.toMap(
                            "workEffortId", runTask.getString("workEffortId"), "fixedAssetId", b.fixedAssetId(),
                            "fromDate", b.start(), "thruDate", b.end(), "statusId", "FA_ASGN_ASSIGNED")));
                }
                // A task shared between its primary and an alternate stays on the primary, at the primary's times,
                // with the alternate assigned beside it; only a task wholly on an alternate is moved to it.
                boolean onPrimary = rows.stream().anyMatch(row -> row.assocTypeId() == null);
                for (MrpTaskResources.Booking b : rows) {
                    if (!onPrimary && MrpTaskResources.ALTERNATE.equals(b.assocTypeId())) {
                        switchToAlternate(delegator, runTask, template.getString("workEffortIdFrom"), b);
                        break;
                    }
                }
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "Cannot assign the planned resources of requirement [" + requirementId
                    + "] to Production Run [" + productionRunId + "]: " + e.getMessage(), MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
        return ServiceUtil.returnSuccess();
    }

    /**
     * Add an alternate or a simultaneous resource to a routing task. Refused when the task is not a routing task,
     * when the row would hang off a resource the task does not use (neither its primary nor a resource another of
     * its rows reaches), when the resource added is the primary or a member of its group, when a resource would be
     * its own alternate or companion, when the row would lead back to where it starts, or when a time is negative.
     *
     * @param dctx the dispatch context
     * @param context the row's fields
     * @return success, or an error naming what is wrong
     */
    public static Map<String, Object> createWorkEffortFixedAssetAssoc(DispatchContext dctx,
            Map<String, ? extends Object> context) {
        Delegator delegator = dctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String workEffortId = (String) context.get("workEffortId");
        String from = (String) context.get("fixedAssetId");
        String to = (String) context.get("fixedAssetIdTo");
        try {
            GenericValue task = EntityQuery.use(delegator).from("WorkEffort").where("workEffortId", workEffortId)
                    .queryOne();
            if (task == null || !"ROU_TASK".equals(task.getString("workEffortTypeId"))) {
                return refused("ManufacturingMrpResourceNotRoutingTask", context, locale);
            }
            if (from.equals(to)) {
                return refused("ManufacturingMrpResourceSameAsFrom", context, locale);
            }
            String primary = task.getString("fixedAssetId");
            if (primary == null) {
                return refused("ManufacturingMrpResourceNoPrimary", context, locale);
            }
            List<String> primaryAndMembers = new ArrayList<>();
            primaryAndMembers.add(primary);
            for (GenericValue member : EntityQuery.use(delegator).from("FixedAsset")
                    .where("parentFixedAssetId", primary).queryList()) {
                primaryAndMembers.add(member.getString("fixedAssetId"));
            }
            if (primaryAndMembers.contains(to)) {
                return refused("ManufacturingMrpResourceIsPrimary", context, locale);
            }
            List<GenericValue> rows = EntityQuery.use(delegator).from("WorkEffortFixedAssetAssoc")
                    .where("workEffortId", workEffortId).filterByDate().queryList();
            if (!from.equals(primary) && rows.stream().noneMatch(r -> from.equals(r.getString("fixedAssetIdTo")))) {
                return refused("ManufacturingMrpResourceNotOfTask", context, locale);
            }
            if (reaches(rows, to, from)) {
                return refused("ManufacturingMrpResourceLoop", context, locale);
            }
            for (String field : UtilMisc.toList("estimatedSetupMillis", "estimatedMilliSeconds")) {
                Double value = (Double) context.get(field);
                if (value != null && value < 0d) {
                    return refused("ManufacturingMrpResourceNegativeTime", context, locale);
                }
            }
            GenericValue row = delegator.makeValue("WorkEffortFixedAssetAssoc");
            row.setPKFields(context);
            row.setNonPKFields(context);
            if (row.get("fromDate") == null) {
                row.set("fromDate", UtilDateTime.nowTimestamp());
            }
            row.create();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Cannot add resource [" + to + "] to routing task [" + workEffortId + "]: "
                    + e.getMessage(), MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
        return ServiceUtil.returnSuccess();
    }

    /** Whether {@code start} already leads to {@code target} through the task's rows. */
    private static boolean reaches(List<GenericValue> rows, String start, String target) {
        List<String> seen = new ArrayList<>();
        List<String> queue = new ArrayList<>(List.of(start));
        while (!queue.isEmpty()) {
            String at = queue.remove(0);
            if (at.equals(target)) {
                return true;
            }
            seen.add(at);
            for (GenericValue r : rows) {
                String next = r.getString("fixedAssetIdTo");
                if (at.equals(r.getString("fixedAssetId")) && !seen.contains(next)) {
                    queue.add(next);
                }
            }
        }
        return false;
    }

    private static Map<String, Object> refused(String label, Map<String, ? extends Object> context, Locale locale) {
        return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, label, UtilMisc.toMap(
                "workEffortId", context.get("workEffortId"), "fixedAssetId", context.get("fixedAssetId"),
                "fixedAssetIdTo", context.get("fixedAssetIdTo")), locale));
    }

    /** A run task moved to the alternate it was planned on: its machine, the alternate's times, the planned window. */
    private static void switchToAlternate(Delegator delegator, GenericValue runTask, String routingTaskId,
            MrpTaskResources.Booking alternate) throws GenericEntityException {
        GenericValue row = EntityQuery.use(delegator).from("WorkEffortFixedAssetAssoc")
                .where("workEffortId", routingTaskId, "fixedAssetIdTo", alternate.fixedAssetId(),
                        "fixedAssetAssocTypeId", MrpTaskResources.ALTERNATE).filterByDate().queryFirst();
        runTask.set("fixedAssetId", alternate.fixedAssetId());
        if (row != null && row.get("estimatedSetupMillis") != null) {
            runTask.set("estimatedSetupMillis", row.get("estimatedSetupMillis"));
        }
        if (row != null && row.get("estimatedMilliSeconds") != null) {
            runTask.set("estimatedMilliSeconds", row.get("estimatedMilliSeconds"));
        }
        if (alternate.start() != null) {
            runTask.set("estimatedStartDate", alternate.start());
            runTask.set("estimatedCompletionDate", alternate.end());
        }
        runTask.store();
    }

    /**
     * The rows to write for a requirement: one per routing task and resource it was booked on.
     *
     * @param bookings what each routing task was booked on, by its workEffortId
     * @return no rows when the requirement booked no machine time
     */
    public static List<GenericValue> rows(Delegator delegator, String requirementId,
            Map<String, List<MrpTaskResources.Booking>> bookings) {
        List<GenericValue> rows = new ArrayList<>();
        if (UtilValidate.isEmpty(bookings)) {
            return rows;
        }
        for (Map.Entry<String, List<MrpTaskResources.Booking>> task : bookings.entrySet()) {
            for (MrpTaskResources.Booking b : task.getValue()) {
                rows.add(delegator.makeValue(ENTITY, UtilMisc.toMap("requirementId", requirementId,
                        "workEffortId", task.getKey(), "fixedAssetId", b.fixedAssetId(),
                        "fixedAssetAssocTypeId", b.assocTypeId(), "estimatedStartDate", b.start(),
                        "estimatedCompletionDate", b.end(), "estimatedMilliSeconds", (double) b.millis())));
            }
        }
        return rows;
    }

    /**
     * What a requirement's routing tasks were planned on, by workEffortId: the machines first, then the resources
     * held beside them.
     *
     * @return empty when the requirement has no rows, such as one approved before the run recorded them
     */
    public static Map<String, List<MrpTaskResources.Booking>> recorded(Delegator delegator, String requirementId) {
        Map<String, List<MrpTaskResources.Booking>> byTask = new LinkedHashMap<>();
        if (requirementId == null) {
            return byTask;
        }
        try {
            List<GenericValue> rows = EntityQuery.use(delegator).from(ENTITY).where("requirementId", requirementId)
                    .orderBy("workEffortId", "fixedAssetId").queryList();
            for (boolean machines : new boolean[] {true, false}) {
                for (GenericValue v : rows) {
                    boolean simultaneous = MrpTaskResources.SIMULTANEOUS.equals(v.getString("fixedAssetAssocTypeId"));
                    if (simultaneous == machines) {
                        continue;
                    }
                    Double millis = v.getDouble("estimatedMilliSeconds");
                    byTask.computeIfAbsent(v.getString("workEffortId"), k -> new ArrayList<>()).add(
                            new MrpTaskResources.Booking(v.getString("fixedAssetId"),
                                    v.getString("fixedAssetAssocTypeId"), v.getTimestamp("estimatedStartDate"),
                                    v.getTimestamp("estimatedCompletionDate"), millis == null ? 0L : Math.round(millis)));
                }
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "Constrained MRP: cannot read the resources of requirement [" + requirementId + "]: "
                    + e.getMessage(), MODULE);
        }
        return byTask;
    }
}
