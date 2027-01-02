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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * The planned yields recorded as {@code PROD_YIELD} rows ({@link MrpYieldRows}): checked when a row is saved, and
 * copied onto a Production Run when it is created, so that a run plans with the yields in force when it was made. See
 * {@link MrpYield} for how the yields are planned with.
 */
public final class MrpYieldServices {

    private static final String MODULE = MrpYieldServices.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";

    private MrpYieldServices() {
    }

    /**
     * Refuses a PROD_YIELD row without a yield, or with a yield of 0 or less or more than 1, before it is saved. A
     * value above 1 is most often a percentage typed as such, e.g., 98 for 98%.
     *
     * @param dctx the dispatch context
     * @param context estimatedQuantity, the yield, as typed by the service definition, and locale
     * @return success, or an error naming the allowed range
     */
    public static Map<String, Object> checkWorkEffortYield(DispatchContext dctx, Map<String, ? extends Object> context) {
        Double value = (Double) context.get("estimatedQuantity");
        Locale locale = (Locale) context.get("locale");
        if (value == null) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingRoutingYieldMissing",
                    locale));
        }
        if (MrpYield.isValid(BigDecimal.valueOf(value))) {
            return ServiceUtil.returnSuccess();
        }
        return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingRoutingYieldOutOfRange",
                UtilMisc.toMap("yield", BigDecimal.valueOf(value).toPlainString()), locale));
    }

    /**
     * Copies the PROD_YIELD rows in effect for a new Production Run's product, on the run's start date, onto the
     * run: the routing's onto the header and each operation's onto the run task made from it (WORK_EFF_TEMPLATE), as
     * rows for the run's product dated from now. A variant without rows of its own gets its virtual product's. A
     * header or task already holding a row for the product is left alone, so a later change to the routing never
     * changes a run already created.
     *
     * @param dctx the dispatch context
     * @param context productionRunId, the routingId passed to createProductionRun if any, and userLogin
     * @return success, or an error when the run cannot be read or written
     */
    public static Map<String, Object> copyProductionRunYields(DispatchContext dctx, Map<String, ? extends Object> context) {
        Delegator delegator = dctx.getDelegator();
        String productionRunId = (String) context.get("productionRunId");
        try {
            GenericValue header = EntityQuery.use(delegator).from("WorkEffort").where("workEffortId", productionRunId)
                    .queryOne();
            GenericValue deliverable = header == null ? null : deliverableOf(delegator, header);
            if (deliverable == null) {
                return ServiceUtil.returnSuccess();
            }
            String productId = deliverable.getString("productId");
            List<String> taskIds = new ArrayList<>();
            List<String> operationIds = new ArrayList<>();
            for (GenericValue task : EntityQuery.use(delegator).from("WorkEffort")
                    .where("workEffortParentId", productionRunId, "workEffortTypeId", "PROD_ORDER_TASK")
                    .orderBy("priority").queryList()) {
                GenericValue template = EntityQuery.use(delegator).from("WorkEffortAssoc")
                        .where("workEffortIdTo", task.getString("workEffortId"), "workEffortAssocTypeId", "WORK_EFF_TEMPLATE")
                        .queryFirst();
                if (template != null) {
                    taskIds.add(task.getString("workEffortId"));
                    operationIds.add(template.getString("workEffortIdFrom"));
                }
            }
            GenericValue routing = routingOf(dctx, context, header, productId, new HashSet<>(operationIds));
            MrpYieldRows.Applied applied = MrpYieldRows.read(delegator, productId,
                    routing == null ? null : routing.getString("workEffortId"), operationIds, true, true)
                    .on(startOf(header));
            Timestamp now = UtilDateTime.nowTimestamp();
            copy(delegator, productionRunId, productId, applied.overall(), now);
            // A product with no rows has no operation yields at all, so only the tasks that have one are copied.
            List<BigDecimal> operations = applied.operations();
            for (int i = 0; i < taskIds.size() && i < operations.size(); i++) {
                copy(delegator, taskIds.get(i), productId, operations.get(i), now);
            }
        } catch (GenericEntityException | GenericServiceException e) {
            Debug.logError(e, "Could not copy the planned yields onto Production Run " + productionRunId, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
        return ServiceUtil.returnSuccess();
    }

    /** Writes one copied yield, unless there is none or the work effort already holds a row for the product. */
    private static void copy(Delegator delegator, String workEffortId, String productId, BigDecimal value,
            Timestamp now) throws GenericEntityException {
        if (value == null || EntityQuery.use(delegator).from("WorkEffortGoodStandard")
                .where("workEffortId", workEffortId, "productId", productId,
                        "workEffortGoodStdTypeId", MrpYieldRows.PROD_YIELD)
                .queryCount() > 0) {
            return;
        }
        delegator.create("WorkEffortGoodStandard", UtilMisc.toMap("workEffortId", workEffortId,
                "productId", productId, "workEffortGoodStdTypeId", MrpYieldRows.PROD_YIELD, "fromDate", now,
                "estimatedQuantity", value.doubleValue()));
    }

    private static GenericValue deliverableOf(Delegator delegator, GenericValue header) throws GenericEntityException {
        return EntityQuery.use(delegator).from("WorkEffortGoodStandard")
                .where("workEffortId", header.getString("workEffortId"), "workEffortGoodStdTypeId", "PRUN_PROD_DELIV")
                .queryFirst();
    }

    private static Timestamp startOf(GenericValue header) {
        return UtilValidate.isNotEmpty(header.getTimestamp("estimatedStartDate"))
                ? header.getTimestamp("estimatedStartDate") : UtilDateTime.nowTimestamp();
    }

    /**
     * The routing a run was made from. The run header has no link to it, so it is the one routing holding every
     * operation the run's tasks were made from; failing that, the routing createProductionRun was given, else the
     * routing OFBiz chooses for the product on the run's start date.
     */
    private static GenericValue routingOf(DispatchContext dctx, Map<String, ? extends Object> context, GenericValue header,
            String productId, Set<String> operationIds) throws GenericEntityException, GenericServiceException {
        Delegator delegator = dctx.getDelegator();
        Timestamp asOf = startOf(header);
        Set<String> common = null;
        for (String operationId : operationIds) {
            Set<String> routings = new HashSet<>();
            for (GenericValue assoc : EntityQuery.use(delegator).from("WorkEffortAssoc")
                    .where("workEffortIdTo", operationId, "workEffortAssocTypeId", "ROUTING_COMPONENT")
                    .filterByDate(asOf).queryList()) {
                routings.add(assoc.getString("workEffortIdFrom"));
            }
            if (common == null) {
                common = routings;
            } else {
                common.retainAll(routings);
            }
        }
        if (common != null && common.size() == 1) {
            return EntityQuery.use(delegator).from("WorkEffort").where("workEffortId", common.iterator().next()).queryOne();
        }
        String routingId = (String) context.get("routingId");
        if (UtilValidate.isNotEmpty(routingId)) {
            return EntityQuery.use(delegator).from("WorkEffort").where("workEffortId", routingId).queryOne();
        }
        Map<String, Object> result = dctx.getDispatcher().runSync("getProductRouting", UtilMisc.toMap(
                "productId", productId, "applicableDate", asOf,
                "userLogin", context.get("userLogin")));
        return ServiceUtil.isError(result) ? null : (GenericValue) result.get("routing");
    }
}
