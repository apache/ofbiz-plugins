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
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilGenerics;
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
import org.apache.ofbiz.manufacturing.bom.BOMNode;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.LocalDispatcher;
import org.apache.ofbiz.service.ModelService;
import org.apache.ofbiz.service.ServiceUtil;

import com.ibm.icu.util.Calendar;

/**
 * Services for running MRP
 */
public class MrpServices {

    private static final String MODULE = MrpServices.class.getName();
    private static final String RESOURCE = "ManufacturingUiLabels";
    private static final String MRP_RESOURCE = "MasterPlannerUiLabels";
    /** What a run is asked for, field by field: two runs asked for alike would replace the same plan at once. */
    private static final List<String> RUN_ASKED = UtilMisc.toList("facilityId", "facilityGroupId", "mrpMode",
            "applyRules", "mrpRuleId", "groupMrpRuleId", "isSimulation");
    /** The runs at work on this server, by what each was asked for ({@link #runAsked}). */
    private static final Set<String> RUNS_AT_WORK = ConcurrentHashMap.newKeySet();
    /** Package-private so the Constrained engine picks the same preferred supplier rather than re-defining it. */
    static final String MAIN_SUPPLIER_PREF_ORDER_ID = "10_MAIN_SUPPL";
    /**
     * MRP modes, as seeded in the {@code MRP_MODE} enumeration. Named here rather than repeated as string
     * literals so a rename is a single edit and a typo is a compile error instead of a plan that silently matches
     * nothing.
     */
    public static final String MODE_CONSTRAINED = "MRP_CONSTRAINED";
    public static final String MODE_UNCONSTRAINED = "MRP_UNCONSTRAINED";

    /**
     * Supplier lead time in days for a product, preferring the main supplier. Package-private so the
     * Constrained engine applies the same rule to its purchase requirements rather than duplicating it.
     */
    static int getSupplierProductLeadTimeDays(Delegator delegator, String productId, Timestamp effectiveDate)
            throws GenericEntityException {
        EntityQuery supplierProductQuery = EntityQuery.use(delegator)
                .from("SupplierProduct")
                .where("productId", productId)
                .orderBy("availableFromDate", "supplierPrefOrderId", "partyId");
        if (effectiveDate != null) {
            supplierProductQuery.filterByDate(effectiveDate, "availableFromDate", "availableThruDate");
        } else {
            supplierProductQuery.filterByDate();
        }

        GenericValue leadTimeRow = leadTimeSupplierProduct(supplierProductQuery.queryList());
        return leadTimeRow != null ? leadTimeRow.getBigDecimal("standardLeadTimeDays").intValue() : 0;
    }

    /**
     * The SupplierProduct row whose lead time a run uses: the first of the main supplier's rows with a lead time, else
     * the first row with one; null when no row has a lead time. The Constrained run reads the supplier's planning time
     * fence from the same row, so the fence and the lead time are one supplier's terms.
     *
     * @param supplierProducts the product's rows in force, earliest available first
     */
    static GenericValue leadTimeSupplierProduct(List<GenericValue> supplierProducts) {
        GenericValue fallbackSupplierProduct = null;
        for (GenericValue supplierProduct : supplierProducts) {
            if (UtilValidate.isEmpty(supplierProduct.getBigDecimal("standardLeadTimeDays"))) {
                continue;
            }
            if (MAIN_SUPPLIER_PREF_ORDER_ID.equals(supplierProduct.getString("supplierPrefOrderId"))) {
                return supplierProduct;
            }
            if (fallbackSupplierProduct == null) {
                fallbackSupplierProduct = supplierProduct;
            }
        }
        return fallbackSupplierProduct;
    }

    /**
     * Matches the rows belonging to an Unconstrained plan: this engine's own output, plus anything with no mode
     * stamp (what it produced before mode stamping existed). Used wherever an Unconstrained plan is cleared, so a
     * clear can never reach a Constrained plan of record.
     */
    private static EntityCondition unconstrainedModeCondition() {
        return EntityCondition.makeCondition(
                EntityCondition.makeCondition("mrpModeEnumId", MODE_UNCONSTRAINED),
                EntityOperator.OR,
                EntityCondition.makeCondition("mrpModeEnumId", null));
    }

    /**
     * Clear the Unconstrained plans of the given facilities, and of no others: the requirements the classic engine
     * regenerates still waiting for the planner, of the run's own kind, the events of the runs it replaces, and their
     * headers once none of their requirements is left.
     *
     * <p>Used by a facility-group run once every member is planned, to remove its members' previous plans, and by a
     * run of one facility for its own (Scenario Planning): no run removes another facility's plan, as the facilities it
     * does not plan would be left with nothing re-planned in their place. The classic engine writes most events without a
     * facility, so a facility's events are found through the mrpId on its run headers as well as by facility. A run one
     * of whose requirements the planner approved or rejected keeps its header, not its events
     * ({@link MrpRunHeader#replacedRuns}).
     * Only the classic plan is cleared here: requirements with no rule. The events and headers of an Unconstrained plan
     * made with planning rules are left alone already, as its headers are among the facility's Unconstrained headers
     * that stay.
     * Rows from before run headers existed cannot be attributed to anyone and are left alone: no run reads another
     * run's events.</p>
     *
     * @param simulation whether the run is a simulation, which replaces only simulated requirements
     * @param keptMrpIds the group run's own member runs, which stay with their events; its draft requirements stay
     *        too, as no run replaces drafts
     * @return a success result, or an error result carrying the failure
     */
    static Map<String, Object> clearUnconstrainedPlans(Delegator delegator, List<String> facilityIds,
            boolean simulation, Collection<String> keptMrpIds) {
        if (UtilValidate.isEmpty(facilityIds)) {
            return ServiceUtil.returnSuccess();
        }
        EntityCondition ofMembers = EntityCondition.makeCondition("facilityId", EntityOperator.IN, facilityIds);
        try {
            List<GenericValue> requirements = EntityQuery.use(delegator).from("Requirement")
                    .where(ofMembers,
                            EntityCondition.makeCondition("requirementTypeId", EntityOperator.IN,
                                    UtilMisc.toList("PRODUCT_REQUIREMENT", "INTERNAL_REQUIREMENT")),
                            EntityCondition.makeCondition("statusId", EntityOperator.IN,
                                    MrpPlanKey.replacedStatuses(simulation)),
                            unconstrainedModeCondition(),
                            // The classic plan's own: an Unconstrained plan made with planning rules records a rule,
                            // and is cleared only by a run of its own key.
                            EntityCondition.makeCondition("mrpRuleId", null))
                    .queryList();
            List<String> requirementIds = EntityUtil.getFieldListFromEntityList(requirements, "requirementId", true);
            Set<String> touchedRuns = MrpRunHeader.runsOf(delegator, requirementIds);
            if (UtilValidate.isNotEmpty(requirements)) {
                // Children first, or the parent delete fails its foreign keys: the pegs an Unconstrained run now
                // writes, then the status rows their create ECA writes after commit - these requirements were
                // committed by an earlier run, so those are already there to find.
                MrpConstrainedService.removePegging(delegator, requirements);
                EntityCondition ofRequirements = EntityCondition.makeCondition("requirementId", EntityOperator.IN,
                        requirementIds);
                delegator.removeByCondition("RequirementStatus", ofRequirements);
                delegator.removeByCondition("RequirementRole", ofRequirements);
                delegator.removeByCondition("Requirement", ofRequirements);
            }
            Set<String> replacedRuns = new HashSet<>();
            for (String facilityId : facilityIds) {
                replacedRuns.addAll(MrpRunHeader.replacedRuns(delegator,
                        new MrpPlanKey(facilityId, MODE_UNCONSTRAINED, null), simulation, touchedRuns, keptMrpIds));
            }
            EntityCondition owned = replacedRuns.isEmpty() ? ofMembers : EntityCondition.makeCondition(ofMembers,
                    EntityOperator.OR, EntityCondition.makeCondition("mrpId", EntityOperator.IN, replacedRuns));
            EntityCondition membersHeaders = EntityCondition.makeCondition(ofMembers, EntityOperator.AND,
                    EntityCondition.makeCondition("mrpModeEnumId", MODE_UNCONSTRAINED));
            EntityCondition staying = replacedRuns.isEmpty() ? membersHeaders : EntityCondition.makeCondition(
                    membersHeaders, EntityOperator.AND,
                    EntityCondition.makeCondition("mrpId", EntityOperator.NOT_IN, replacedRuns));
            delegator.removeByCondition("MrpEvent", MrpRunHeader.eventsWithoutRun(delegator,
                    EntityCondition.makeCondition(owned, EntityOperator.AND, unconstrainedModeCondition()),
                    staying, keptMrpIds));
            MrpRunHeader.remove(delegator, MrpRunHeader.withoutRequirements(delegator, replacedRuns));
            return ServiceUtil.returnSuccess();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not clear the Unconstrained plans of " + facilityIds, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    public static Map<String, Object> initMrpEvents(DispatchContext ctx, Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        LocalDispatcher dispatcher = ctx.getDispatcher();
        Timestamp now = UtilDateTime.nowTimestamp();
        Locale locale = (Locale) context.get("locale");
        String facilityId = (String) context.get("facilityId");
        Integer defaultYearsOffset = (Integer) context.get("defaultYearsOffset");
        String mrpId = (String) context.get("mrpId");

        Map<String, Object> parameters = null;
        List<GenericValue> resultList = null;
        // Each demand written into a merged event is also kept by name, so the run can peg its requirements to them.
        MrpUnconstrainedPegging.Ledger ledger = new MrpUnconstrainedPegging.Ledger();
        // ----------------------------------------
        // Loads all the approved sales order items and purchase order items
        // ----------------------------------------
        // This is the default required date for orders without dates specified:
        // by convention it is a date far in the future of 100 years.
        Timestamp notAssignedDate = null;
        if (UtilValidate.isEmpty(defaultYearsOffset)) {
            notAssignedDate = now;
        } else {
            Calendar calendar = UtilDateTime.toCalendar(now);
            calendar.add(Calendar.YEAR, defaultYearsOffset);
            notAssignedDate = new Timestamp(calendar.getTimeInMillis());
        }
        // Every open approved line counts, reserved or not, at the facility its order names (MrpOrderLines); a line
        // whose order names none is planned by no run, so each run records it.
        List<MrpOrderLines.SalesLine> salesLines;
        try {
            salesLines = MrpOrderLines.openSalesOrderLines(delegator, facilityId);
            for (MrpOrderLines.SalesLine unplaced : MrpOrderLines.unplacedSalesOrderLines(delegator)) {
                logMrpError(mrpId, unplaced.productId(), now, MrpOrderLines.unplacedMessage(unplaced, locale), delegator);
            }
        } catch (GenericEntityException e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpEventFindError", locale));
        }
        for (MrpOrderLines.SalesLine line : salesLines) {
            String productId = line.productId();
            BigDecimal eventQuantityTmp = line.openQuantity().negate();
            GenericValue shipGroup = line.shipGroup();
            GenericValue item = line.item();
            // This is the order in which order dates are considered:
            //   OrderItemShipGroup.shipByDate
            //   OrderItemShipGroup.shipAfterDate
            //   OrderItem.shipBeforeDate
            //   OrderItem.shipAfterDate
            //   OrderItem.estimatedDeliveryDate
            Timestamp requiredByDate = shipGroup.getTimestamp("shipByDate");
            if (UtilValidate.isEmpty(requiredByDate)) {
                requiredByDate = shipGroup.getTimestamp("shipAfterDate");
                if (UtilValidate.isEmpty(requiredByDate)) {
                    requiredByDate = item.getTimestamp("shipBeforeDate");
                    if (UtilValidate.isEmpty(requiredByDate)) {
                        requiredByDate = item.getTimestamp("shipAfterDate");
                        if (UtilValidate.isEmpty(requiredByDate)) {
                            requiredByDate = item.getTimestamp("estimatedDeliveryDate");
                            if (requiredByDate == null) {
                                requiredByDate = notAssignedDate;
                            }
                        }
                    }
                }
            }
            parameters = UtilMisc.toMap("mrpId", mrpId, "productId", productId, "eventDate", requiredByDate, "mrpEventTypeId", "SALES_ORDER_SHIP");
            try {
                InventoryEventPlannedServices.createOrUpdateMrpEvent(parameters, eventQuantityTmp, facilityId,
                        line.orderId() + "-" + line.orderItemSeqId(), false, delegator);
            } catch (GenericEntityException e) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpEventProblemInitializing", UtilMisc.toMap(
                        "mrpEventTypeId", "SALES_ORDER_SHIP"), locale));
            }
            ledger.addDemand(productId, requiredByDate, "SALES_ORDER_SHIP", eventQuantityTmp.negate(),
                    MrpPegging.salesOrderLine(line.orderId(), line.shipGroupSeqId(), line.orderItemSeqId()));
        }
        // ----------------------------------------
        // Loads all the approved product requirements (po requirements)
        // ----------------------------------------
        try {
            resultList = EntityQuery.use(delegator).from("Requirement")
                    .where("requirementTypeId", "PRODUCT_REQUIREMENT",
                            "statusId", "REQ_APPROVED",
                            "facilityId", facilityId)
                    .queryList();
        } catch (GenericEntityException e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpEventFindError", locale));
        }
        for (GenericValue genericResult : resultList) {
            String productId = genericResult.getString("productId");
            BigDecimal eventQuantityTmp = genericResult.getBigDecimal("quantity");
            if (productId == null || eventQuantityTmp == null) {
                continue;
            }
            Timestamp estimatedShipDate = genericResult.getTimestamp("requiredByDate");
            if (estimatedShipDate == null) {
                estimatedShipDate = now;
            }

            parameters = UtilMisc.toMap("mrpId", mrpId, "productId", productId, "eventDate", estimatedShipDate, "mrpEventTypeId", "PROD_REQ_RECP");
            try {
                String requirementFacilityId = genericResult.getString("facilityId");
                InventoryEventPlannedServices.createOrUpdateMrpEvent(parameters, eventQuantityTmp, requirementFacilityId,
                        genericResult.getString("requirementId"), false, delegator);
            } catch (GenericEntityException e) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpEventProblemInitializing", UtilMisc.toMap(
                        "mrpEventTypeId", "PROD_REQ_RECP"), locale));
            }
        }

        // ----------------------------------------
        // Loads all the approved purchase order items
        // ----------------------------------------
        String orderId = null;
        GenericValue orderDeliverySchedule = null;
        try {
            List<GenericValue> facilityContactMechs = EntityQuery.use(delegator).from("FacilityContactMech")
                    .where("facilityId", facilityId)
                    .filterByDate().queryList();
            List<String> facilityContactMechIds = EntityUtil.getFieldListFromEntityList(facilityContactMechs, "contactMechId", true);

            resultList = EntityQuery.use(delegator)
                    .select("orderId", "orderItemSeqId", "productId", "quantity", "cancelQuantity", "oiEstimatedDeliveryDate")
                    .from("OrderHeaderItemAndShipGroup")
                    .where(EntityCondition.makeCondition("orderTypeId", EntityOperator.EQUALS, "PURCHASE_ORDER"),
                            EntityCondition.makeCondition("oiStatusId", EntityOperator.EQUALS, "ITEM_APPROVED"),
                            EntityCondition.makeCondition("statusId", EntityOperator.NOT_IN,
                                    MrpOrderLines.FINISHED_ORDER_STATUSES),
                            EntityCondition.makeCondition("contactMechId", EntityOperator.IN, facilityContactMechIds))
                    .orderBy("orderDate")
                    .queryList();

        } catch (GenericEntityException e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpEventFindError", locale));
        }
        for (GenericValue genericResult : resultList) {
            try {
                String newOrderId = genericResult.getString("orderId");
                if (!newOrderId.equals(orderId)) {
                    orderDeliverySchedule = null;
                    orderId = newOrderId;
                    orderDeliverySchedule = EntityQuery.use(delegator).from("OrderDeliverySchedule").where("orderId", orderId, "orderItemSeqId",
                            "_NA_").queryOne();
                }
                String productId = genericResult.getString("productId");
                BigDecimal shipGroupQuantity = genericResult.getBigDecimal("quantity");
                BigDecimal cancelledQuantity = genericResult.getBigDecimal("cancelQuantity");
                if (UtilValidate.isEmpty(shipGroupQuantity)) {
                    shipGroupQuantity = BigDecimal.ZERO;
                }
                if (UtilValidate.isNotEmpty(cancelledQuantity)) {
                    shipGroupQuantity = shipGroupQuantity.subtract(cancelledQuantity);
                }

                try {
                    List<GenericValue> shipmentReceipts = EntityQuery.use(delegator).select("quantityAccepted", "quantityRejected").from(
                            "ShipmentReceipt").where("orderId", genericResult.getString("orderId"), "orderItemSeqId", genericResult.getString(
                                    "orderItemSeqId")).queryList();
                    for (GenericValue shipmentReceipt : shipmentReceipts) {
                        shipGroupQuantity = shipGroupQuantity.subtract(shipmentReceipt.getBigDecimal("quantityAccepted"));
                        shipGroupQuantity = shipGroupQuantity.subtract(shipmentReceipt.getBigDecimal("quantityRejected"));
                    }
                } catch (GenericEntityException e) {
                    Debug.logWarning(e, MODULE);
                }
                if (shipGroupQuantity.signum() <= 0) {
                    // Received in full, or more than ordered: nothing is still coming, and a negative receipt would
                    // read as demand for stock nobody ordered.
                    continue;
                }
                GenericValue orderItemDeliverySchedule = null;
                orderItemDeliverySchedule = EntityQuery.use(delegator).from("OrderDeliverySchedule").where("orderId", orderId, "orderItemSeqId",
                        genericResult.getString("orderItemSeqId")).queryOne();
                Timestamp estimatedShipDate = null;
                if (orderItemDeliverySchedule != null && orderItemDeliverySchedule.get("estimatedReadyDate") != null) {
                    estimatedShipDate = orderItemDeliverySchedule.getTimestamp("estimatedReadyDate");
                } else if (orderDeliverySchedule != null && orderDeliverySchedule.get("estimatedReadyDate") != null) {
                    estimatedShipDate = orderDeliverySchedule.getTimestamp("estimatedReadyDate");
                } else {
                    estimatedShipDate = genericResult.getTimestamp("oiEstimatedDeliveryDate");
                }
                if (estimatedShipDate == null) {
                    estimatedShipDate = now;
                }

                parameters = UtilMisc.toMap("mrpId", mrpId, "productId", productId, "eventDate", estimatedShipDate, "mrpEventTypeId",
                        "PUR_ORDER_RECP");
                String purchaseOrderFacilityId = UtilValidate.isNotEmpty(facilityId) ? facilityId : null;
                InventoryEventPlannedServices.createOrUpdateMrpEvent(parameters, shipGroupQuantity, purchaseOrderFacilityId,
                        genericResult.getString("orderId") + "-" + genericResult.getString("orderItemSeqId"), false, delegator);
            } catch (GenericEntityException e) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpEventProblemInitializing", UtilMisc.toMap(
                        "mrpEventTypeId", "PUR_ORDER_RECP"), locale));
            }
        }

        // ----------------------------------------
        // PRODUCTION Run: components
        // ----------------------------------------
        try {
            resultList = EntityQuery.use(delegator).from("WorkEffortAndGoods")
                    .where("workEffortGoodStdTypeId", "PRUNT_PROD_NEEDED",
                            "statusId", "WEGS_CREATED",
                            "facilityId", facilityId)
                    .queryList();
            for (GenericValue genericResult : resultList) {
                if ("PRUN_CLOSED".equals(genericResult.getString("currentStatusId"))
                        || "PRUN_COMPLETED".equals(genericResult.getString("currentStatusId"))
                        || "PRUN_CANCELLED".equals(genericResult.getString("currentStatusId"))) {
                    continue;
                }
                String productId = genericResult.getString("productId");
                // get the inventory already consumed
                BigDecimal consumedInventoryTotal = BigDecimal.ZERO;
                List<GenericValue> consumedInventoryItems = EntityQuery.use(delegator).from("WorkEffortAndInventoryAssign")
                        .where("workEffortId", genericResult.get("workEffortId"), "productId", productId)
                        .queryList();
                for (GenericValue consumedInventoryItem : consumedInventoryItems) {
                    consumedInventoryTotal = consumedInventoryTotal.add(consumedInventoryItem.getBigDecimal("quantity"));
                }
                BigDecimal eventQuantityTmp = consumedInventoryTotal.subtract(genericResult.getBigDecimal("estimatedQuantity"));
                Timestamp estimatedShipDate = genericResult.getTimestamp("estimatedStartDate");
                if (estimatedShipDate == null) {
                    estimatedShipDate = now;
                }

                parameters = UtilMisc.toMap("mrpId", mrpId, "productId", productId, "eventDate", estimatedShipDate, "mrpEventTypeId",
                        "MANUF_ORDER_REQ");
                String eventName = (UtilValidate.isEmpty(genericResult.getString("workEffortParentId")) ? genericResult.getString("workEffortId")
                        : genericResult.getString("workEffortParentId") + "-" + genericResult.getString("workEffortId"));
                String productionFacilityId = genericResult.getString("facilityId");
                InventoryEventPlannedServices.createOrUpdateMrpEvent(parameters, eventQuantityTmp, productionFacilityId, eventName, false,
                        delegator);
                // Pegged to the production run itself, the header the task belongs to, as the Constrained run pegs it.
                ledger.addDemand(productId, estimatedShipDate, "MANUF_ORDER_REQ", eventQuantityTmp.negate(),
                        MrpPegging.productionRun(UtilValidate.isEmpty(genericResult.getString("workEffortParentId"))
                                ? genericResult.getString("workEffortId") : genericResult.getString("workEffortParentId")));
            }
        } catch (GenericEntityException e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpEventProblemInitializing", UtilMisc.toMap(
                    "mrpEventTypeId", "MANUF_ORDER_REQ"), locale) + " " + e.getMessage());
        }

        // ----------------------------------------
        // PRODUCTION Run: product produced
        // ----------------------------------------
        try {
            resultList = EntityQuery.use(delegator).from("WorkEffortAndGoods")
                    .where("workEffortGoodStdTypeId", "PRUN_PROD_DELIV",
                            "statusId", "WEGS_CREATED",
                            "workEffortTypeId", "PROD_ORDER_HEADER",
                            "facilityId", facilityId)
                    .queryList();
            for (GenericValue genericResult : resultList) {
                if ("PRUN_CLOSED".equals(genericResult.getString("currentStatusId"))
                        || "PRUN_COMPLETED".equals(genericResult.getString("currentStatusId"))
                        || "PRUN_CANCELLED".equals(genericResult.getString("currentStatusId"))) {
                    continue;
                }
                // Units rejected at any operation never come out of the run, and units not yet through an operation
                // come out at its planned yield (MrpYieldRows.openRun).
                BigDecimal qtyDiff = MrpYieldRows.openRun(delegator, genericResult, genericResult.getString("productId"))
                        .expectedOutput();
                if (qtyDiff.signum() <= 0) {
                    continue;
                }
                String productId = genericResult.getString("productId");
                BigDecimal eventQuantityTmp = qtyDiff;
                Timestamp estimatedShipDate = genericResult.getTimestamp("estimatedCompletionDate");
                if (estimatedShipDate == null) {
                    estimatedShipDate = now;
                }

                parameters = UtilMisc.toMap("mrpId", mrpId, "productId", productId, "eventDate", estimatedShipDate, "mrpEventTypeId",
                        "MANUF_ORDER_RECP");
                String productionFacilityId = genericResult.getString("facilityId");
                InventoryEventPlannedServices.createOrUpdateMrpEvent(parameters, eventQuantityTmp, productionFacilityId,
                        genericResult.getString("workEffortId"), false, delegator);
            }
        } catch (GenericEntityException e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpEventProblemInitializing", UtilMisc.toMap(
                    "mrpEventTypeId", "MANUF_ORDER_RECP"), locale) + " " + e.getMessage());
        }

        // ----------------------------------------
        // Products without upcoming events but that are already under minimum quantity in warehouse
        // ----------------------------------------
        try {
            resultList = EntityQuery.use(delegator).from("ProductFacility")
                    .where("facilityId", facilityId)
                    .queryList();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Unable to retrieve ProductFacility records.", MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpCannotFindProductFacility", locale));
        }
        for (GenericValue genericResult : resultList) {
            String productId = genericResult.getString("productId");
            BigDecimal minimumStock = genericResult.getBigDecimal("minimumStock");
            if (minimumStock == null) {
                minimumStock = BigDecimal.ZERO;
            }
            try {
                long numOfEvents = EntityQuery.use(delegator).from("MrpEvent")
                        .where("mrpId", mrpId, "productId", productId)
                        .queryCount();
                if (numOfEvents > 0) {
                    continue;
                }
            } catch (GenericEntityException e) {
                Debug.logError(e, "Unable to count MrpEvent records.", MODULE);
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpCannotCountRecords", locale));
            }
            BigDecimal qoh = findProductMrpQoh(mrpId, productId, facilityId, dispatcher, delegator);
            if (qoh.compareTo(minimumStock) >= 0) {
                continue;
            }
            parameters = UtilMisc.toMap("mrpId", mrpId, "productId", productId, "eventDate", now, "mrpEventTypeId", "REQUIRED_MRP");
            try {
                String productFacilityId = genericResult.getString("facilityId");
                InventoryEventPlannedServices.createOrUpdateMrpEvent(parameters, BigDecimal.ZERO, productFacilityId, null, false, delegator);
            } catch (GenericEntityException e) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpEventProblemInitializing", UtilMisc.toMap(
                        "mrpEventTypeId", "REQUIRED_MRP"), locale));
            }
        }

        // ----------------------------------------
        // SALES FORECASTS: only the lines at this facility; a line without a facility is reported, not planned
        // ----------------------------------------
        MrpForecastLines forecastLines;
        try {
            forecastLines = MrpForecastLines.read(delegator, facilityId, now);
        } catch (GenericEntityException e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpCannotFindSalesForecastDetails", locale));
        }
        for (MrpForecastLines.Line line : forecastLines.planned()) {
            GenericValue sfd = line.detail();
            String productId = sfd.getString("productId");
            BigDecimal eventQuantityTmp = sfd.getBigDecimal("quantity");
            if (UtilValidate.isEmpty(productId) || eventQuantityTmp == null) {
                continue;
            }
            eventQuantityTmp = eventQuantityTmp.negate();
            // A forecast without a period is due on the day of the run, as minimum stock is.
            Timestamp dueDate = line.dueDate() != null ? line.dueDate() : now;
            parameters = UtilMisc.toMap("mrpId", mrpId, "productId", productId, "eventDate", dueDate,
                    "mrpEventTypeId", "SALES_FORECAST");
            try {
                InventoryEventPlannedServices.createOrUpdateMrpEvent(parameters, eventQuantityTmp, null, sfd.getString(
                        "salesForecastDetailId"), false, delegator);
            } catch (GenericEntityException e) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpEventProblemInitializing",
                        UtilMisc.toMap("mrpEventTypeId", "SALES_FORECAST"), locale));
            }
            ledger.addDemand(productId, dueDate, "SALES_FORECAST", eventQuantityTmp.negate(),
                    MrpPegging.salesForecastLine(sfd.getString("salesForecastId"), sfd.getString("salesForecastDetailId")));
        }
        Map<String, Object> result = new HashMap<>();
        result.put(ModelService.RESPONSE_MESSAGE, ModelService.RESPOND_SUCCESS);
        result.put("demandLedger", ledger);
        result.put("forecastMessages", forecastLines.messages(locale));
        Debug.logInfo("return from initMrpEvent", MODULE);
        return result;
    }

    /**
     * Find the quantity on hand of products for MRP.
     * <ul>
     * <li>PreConditions : none</li>
     * <li>Result : We get the quantity of product available in the stocks.</li>
     * </ul>
     * @param product the product for which the Quantity Available is required
     * @return the sum of all the totalAvailableToPromise of the inventoryItem related to the product, if the related facility is Mrp available
     * (not yet implemented!!)
     */
    public static BigDecimal findProductMrpQoh(String mrpId, GenericValue product, String facilityId, LocalDispatcher dispatcher,
                                               Delegator delegator) {
        return findProductMrpQoh(mrpId, product.getString("productId"), facilityId, dispatcher, delegator);
    }

    public static BigDecimal findProductMrpQoh(String mrpId, String productId, String facilityId, LocalDispatcher dispatcher, Delegator delegator) {
        Map<String, Object> resultMap = null;
        try {
            if (facilityId == null) {
                resultMap = dispatcher.runSync("getProductInventoryAvailable", UtilMisc.toMap("productId", productId));
            } else {
                resultMap = dispatcher.runSync("getInventoryAvailableByFacility", UtilMisc.toMap("productId", productId, "facilityId", facilityId));
            }
            if (ServiceUtil.isError(resultMap)) {
                String errorMessage = ServiceUtil.getErrorMessage(resultMap);
                Debug.logError(errorMessage, MODULE);
            }
        } catch (GenericServiceException e) {
            Debug.logError(e, "Error calling getProductInventoryAvailableByFacility service", MODULE);
            logMrpError(mrpId, productId, facilityId, "Unable to count inventory", delegator);
            return BigDecimal.ZERO;
        }
        return ((BigDecimal) resultMap.get("quantityOnHandTotal"));
    }

    /**
     * What both engines record when supply is needed for a product the planned facility does not stock: without a
     * {@code ProductFacility} row there, no requirement is raised for it.
     */
    static String notStockedMessage(String facilityId) {
        return "No ProductFacility record for [" + facilityId + "]; no requirement created.";
    }

    public static void logMrpError(String mrpId, String productId, String errorMessage, Delegator delegator) {
        logMrpError(mrpId, productId, null, UtilDateTime.nowTimestamp(), errorMessage, delegator);
    }

    public static void logMrpError(String mrpId, String productId, String facilityId, String errorMessage, Delegator delegator) {
        logMrpError(mrpId, productId, facilityId, UtilDateTime.nowTimestamp(), errorMessage, delegator);
    }

    public static void logMrpError(String mrpId, String productId, Timestamp eventDate, String errorMessage, Delegator delegator) {
        logMrpError(mrpId, productId, null, eventDate, errorMessage, delegator);
    }

    public static void logMrpError(String mrpId, String productId, String facilityId, Timestamp eventDate, String errorMessage,
            Delegator delegator) {
        try {
            if (UtilValidate.isNotEmpty(productId) && UtilValidate.isNotEmpty(errorMessage)) {
                GenericValue inventoryEventError = delegator.makeValue("MrpEvent", UtilMisc.toMap("productId", productId,
                        "mrpId", mrpId,
                        "eventDate", eventDate,
                        "mrpEventTypeId", "ERROR",
                        "facilityId", facilityId,
                        "eventName", errorMessage));
                delegator.createOrStore(inventoryEventError);
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "Error calling logMrpError for productId [" + productId + "] and errorMessage [" + errorMessage + "]", MODULE);
        }
    }

    /**
     * Returns whether a proposed supply order is late for the current MRP run, as stock MRP decides since OFBIZ-13463: an
     * order raised by a {@code REQUIRED_MRP} event (stock under its minimum) is never late, as its start date can fall a
     * few milliseconds before the run's start.
     * @param requirementStartDate the date the proposed order has to start to cover the requirement; must not be null
     * @param runStartedAt the start time of the MRP run
     * @param sourceEventTypeId the {@code MrpEventType} of the event that raised the requirement; may be null
     * @return true if the order would have to start before the run started
     */
    public static boolean isProposedOrderLate(Timestamp requirementStartDate, Timestamp runStartedAt, String sourceEventTypeId) {
        if ("REQUIRED_MRP".equals(sourceEventTypeId)) {
            return false;
        }
        return requirementStartDate.compareTo(runStartedAt) < 0;
    }

    /**
     * Process the bill of material (bom) of the product  to insert components in the MrpEvent table.
     * Before inserting in the entity, test if there is the record already existing to add quantity rather to create a new one.
     * @param mrpId                the mrp id
     * @param product              GenericValue oject of the product
     * @param eventQuantity        the product quantity needed
     * @param startDate            the startDate of the productionRun which will used to produce the product
     * @param routingTaskStartDate Map with all the routingTask as keys and startDate of each of them
     * @param listComponent        a List with all the components
     * @param facilityId           the facility the components are needed at
     */

    public static void processBomComponent(String mrpId, GenericValue product, BigDecimal eventQuantity, Timestamp startDate,
                                           Map<String, Object> routingTaskStartDate, List<BOMNode> listComponent, String facilityId) {
        processBomComponent(mrpId, product, eventQuantity, startDate, routingTaskStartDate, listComponent, facilityId, null, null);
    }

    /**
     * As {@link #processBomComponent(String, GenericValue, BigDecimal, Timestamp, Map, List, String)}, also listing
     * each component demand written, so the run can peg the components' requirements to the demands behind it.
     *
     * @param written where each component demand written is added; null when nobody needs them
     * @param shareReaching the share of the units started reaching each consuming operation, by its id; null for all
     */
    static void processBomComponent(String mrpId, GenericValue product, BigDecimal eventQuantity, Timestamp startDate,
            Map<String, Object> routingTaskStartDate, List<BOMNode> listComponent, String facilityId,
            List<MrpUnconstrainedPegging.ComponentDemand> written, Function<String, BigDecimal> shareReaching) {
        // TODO : change the return type to boolean to be able to test if all is ok or if it have had a exception
        Delegator delegator = product.getDelegator();

        if (UtilValidate.isNotEmpty(listComponent)) {
            for (BOMNode node : listComponent) {
                GenericValue productComponent = node.getProductAssoc();
                // read the startDate for the component
                String routingTask = node.getProductAssoc().getString("routingWorkEffortId");
                Timestamp eventDate = (routingTask == null || !routingTaskStartDate.containsKey(routingTask)) ? startDate
                        : (Timestamp) routingTaskStartDate.get(routingTask);
                // if the components is valid at the event Date create the Mrp requirement in the M entity
                if (EntityUtil.isValueActive(productComponent, eventDate)) {
                    Map<String, Object> parameters = UtilMisc.<String, Object>toMap("productId", node.getProduct().getString("productId"));
                    parameters.put("mrpId", mrpId);
                    parameters.put("eventDate", eventDate);
                    parameters.put("mrpEventTypeId", "MRP_REQUIREMENT");
                    try {
                        // A part is needed for the units expected to reach the operation consuming it, and the order's
                        // need of a part counted in whole units is rounded up: no fraction is issued.
                        BigDecimal perStarted = node.getQuantity();
                        BigDecimal share = shareReaching == null || routingTask == null ? BigDecimal.ONE
                                : shareReaching.apply(routingTask);
                        if (share.compareTo(BigDecimal.ONE) < 0 && eventQuantity.signum() > 0) {
                            BigDecimal reaching = MrpYield.unitsReaching(eventQuantity, share,
                                    MrpYieldRows.countedInWholeUnits(product));
                            perStarted = perStarted.multiply(reaching).divide(eventQuantity, 10, RoundingMode.HALF_UP);
                        }
                        BigDecimal componentEventQuantity = MrpYield.partsNeeded(perStarted,
                                MrpYieldRows.countedInWholeUnits(node.getProduct()));
                        InventoryEventPlannedServices.createOrUpdateMrpEvent(parameters, componentEventQuantity.negate(), facilityId, product.get(
                                "productId") + ": " + eventDate, false, delegator);
                        if (written != null) {
                            written.add(new MrpUnconstrainedPegging.ComponentDemand(node.getProduct().getString("productId"),
                                    eventDate, componentEventQuantity));
                        }
                    } catch (GenericEntityException e) {
                        Debug.logError("Error : findOne(\"MrpEvent\", parameters) =" + parameters + "--" + e.getMessage(), MODULE);
                        logMrpError(mrpId, node.getProduct().getString("productId"), facilityId,
                                "Unable to create event (processBomComponent)", delegator);
                    }
                }
            }
        }
    }

    /**
     * The mode a run of this facility plans in: the one asked for, else the facility's own default mode.
     *
     * <p>Null means neither was set, which plans Unconstrained exactly as before the mode existed. Shared with
     * the Run MRP screen so the screen offers rules for precisely the mode the run will use.</p>
     */
    public static String resolveMode(Delegator delegator, String facilityId, String requestedMode) {
        if (UtilValidate.isNotEmpty(requestedMode)) {
            return requestedMode;
        }
        try {
            GenericValue facility = EntityQuery.use(delegator).from("Facility").where("facilityId", facilityId)
                    .queryOne();
            if (facility != null) {
                return facility.getString("defaultMrpModeEnumId");
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Could not read defaultMrpModeEnumId for facility [" + facilityId + "]: "
                    + e.getMessage(), MODULE);
        }
        return null;
    }

    /** As {@link #readsYearsOffset(String, boolean)}, for a run without Apply planning rules. */
    public static boolean readsYearsOffset(String mrpMode) {
        return readsYearsOffset(mrpMode, false);
    }

    /**
     * Whether the engine planning in this mode reads the Default Years Offset.
     *
     * <p>Only the classic engine does: it dates a sales-order line carrying none of its ship dates that many years
     * ahead. The constrained engine, which also plans an Unconstrained run with planning rules, leaves such a line
     * undated for the planning rule to place, so the offset would change nothing there, and the Run MRP screen does
     * not offer it.</p>
     */
    public static boolean readsYearsOffset(String mrpMode, boolean applyRules) {
        return !MODE_CONSTRAINED.equals(mrpMode) && !applyRules;
    }

    /**
     * Hand a facility-group run to the cycle service, refusing the two inputs that cannot mean anything there.
     *
     * <p>A rule for the whole group run is groupMrpRuleId, and one for a member is in memberRuleIds; mrpRuleId names
     * a rule for one facility, so given for a group it would be read as one or the other by guesswork. And a run
     * already marked as a cycle member must name a facility: delegating it again would start a cycle inside a
     * cycle.</p>
     */
    private static Map<String, Object> runFacilityGroup(LocalDispatcher dispatcher, Map<String, ? extends Object> context,
            String facilityGroupId, Locale locale) {
        if (UtilValidate.isNotEmpty(context.get("mrpBatchId"))) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpCycleMemberMustBeAFacility",
                    UtilMisc.toMap("mrpBatchId", context.get("mrpBatchId"), "facilityGroupId", facilityGroupId), locale));
        }
        if (UtilValidate.isNotEmpty(context.get("mrpRuleId"))) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpGroupRunTakesMemberRules",
                    UtilMisc.toMap("facilityGroupId", facilityGroupId), locale));
        }
        Map<String, Object> cycleIn = UtilMisc.toMap("facilityGroupId", facilityGroupId,
                "userLogin", context.get("userLogin"), "locale", locale);
        copyNonEmpty(context, cycleIn, "mrpMode", "applyRules", "groupMrpRuleId", "memberRuleIds",
                "planningHorizonDays", "mrpName", "defaultYearsOffset", "isSimulation");
        try {
            // Every output of the cycle service is an output of executeMrp too.
            return dispatcher.runSync("executeMrpForFacilityGroup", cycleIn);
        } catch (GenericServiceException e) {
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /** Copy the named parameters into a nested service's input, leaving out any that were not given. */
    static void copyNonEmpty(Map<String, ? extends Object> from, Map<String, Object> to, String... names) {
        for (String name : names) {
            if (UtilValidate.isNotEmpty(from.get(name))) {
                to.put(name, from.get(name));
            }
        }
    }

    /**
     * Launch the MRP.
     * <ul>
     * <li>PreConditions : none</li>
     * <li>Result : The date when we must order or begin to build the products and subproducts we need are calculated</li>
     * <li>INPUT : parameters to get from the context: <ul><li>String mrpName</li></ul></li>
     * <li>OUTPUT : Result to put in the map : <ul><li>none</li></ul></li>
     * </ul>
     * @param ctx     The DispatchContext that this service is operating in.
     * @param context Map containing the input parameters, productId routingId, quantity, startDate.
     * @return Map with the result of the service, the output parameters.
     */
    public static Map<String, Object> executeMrp(DispatchContext ctx, Map<String, ? extends Object> context) {
        // A member of a group run plans under the group run's own key.
        if (UtilValidate.isNotEmpty(context.get("mrpBatchId"))) {
            return planRun(ctx, context);
        }
        String asked = runAsked(context);
        if (!RUNS_AT_WORK.add(asked)) {
            return ServiceUtil.returnError(sameRunAtWork(context, (Locale) context.get("locale")));
        }
        try {
            return planRun(ctx, context);
        } finally {
            RUNS_AT_WORK.remove(asked);
        }
    }

    /** The run {@link #executeMrp} has let through, being the only one asked for this way at work. */
    private static Map<String, Object> planRun(DispatchContext ctx, Map<String, ? extends Object> context) {
        Debug.logInfo("executeMrp called", MODULE);
        Delegator delegator = ctx.getDelegator();
        LocalDispatcher dispatcher = ctx.getDispatcher();
        GenericValue userLogin = (GenericValue) context.get("userLogin");
        Timestamp now = UtilDateTime.nowTimestamp();
        Locale locale = (Locale) context.get("locale");
        String mrpName = (String) context.get("mrpName");
        Integer defaultYearsOffset = (Integer) context.get("defaultYearsOffset");
        String facilityGroupId = (String) context.get("facilityGroupId");
        String facilityId = (String) context.get("facilityId");
        if (UtilValidate.isEmpty(facilityId) && UtilValidate.isEmpty(facilityGroupId)) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpFacilityNotAvailable", locale));
        }
        // A run names a facility or a facility group, never both. Scheduled jobs never see the screen that keeps the
        // two apart, so the pair is refused here.
        if (UtilValidate.isNotEmpty(facilityId) && UtilValidate.isNotEmpty(facilityGroupId)) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpFacilityAndGroupExclusive",
                    UtilMisc.toMap("facilityId", facilityId, "facilityGroupId", facilityGroupId), locale));
        }
        if (UtilValidate.isNotEmpty(facilityGroupId)) {
            // A facility group means every member.
            return runFacilityGroup(dispatcher, context, facilityGroupId, locale);
        }
        if (UtilValidate.isNotEmpty(context.get("memberRuleIds"))) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpMemberRulesNeedAGroup",
                    UtilMisc.toMap("facilityId", facilityId), locale));
        }
        // A rule for a whole group run reaches a facility only as a member of that run.
        String runFacilityGroupId = (String) context.get("runFacilityGroupId");
        String groupPickRuleId = (String) context.get("groupMrpRuleId");
        if (UtilValidate.isNotEmpty(groupPickRuleId) && UtilValidate.isEmpty(runFacilityGroupId)) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpGroupRuleNeedsAGroup",
                    UtilMisc.toMap("facilityId", facilityId), locale));
        }
        // A member of a group run writes a draft that only the run's batch can publish; a group without a batch, or a
        // batch without a group, would leave drafts nothing ever publishes.
        String mrpBatchId = (String) context.get("mrpBatchId");
        // A simulation (Scenario Planning): its requirements are simulated and replace only an earlier simulation.
        boolean simulation = "Y".equals(context.get("isSimulation"));
        if (UtilValidate.isEmpty(runFacilityGroupId) != UtilValidate.isEmpty(mrpBatchId)) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE,
                    "ManufacturingMrpCycleMemberNeedsGroupAndBatch", UtilMisc.toMap("facilityId", facilityId,
                            "facilityGroupId", runFacilityGroupId, "mrpBatchId", mrpBatchId), locale));
        }

        String mrpMode = resolveMode(delegator, facilityId, (String) context.get("mrpMode"));
        // Apply planning rules: an Unconstrained run planned through the rules, by the Constrained engine with capacity
        // off. Refused with the Constrained mode before anything is settled or written: a Constrained run reads the
        // rules already, and the box would say it does not.
        boolean applyRules = "Y".equals(context.get("applyRules"));
        if (applyRules && MODE_CONSTRAINED.equals(mrpMode)) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE,
                    "ManufacturingMrpApplyRulesOnlyUnconstrained", UtilMisc.toMap("mrpModeEnumId", mrpMode), locale));
        }
        // The rule is settled here, before an engine is chosen, so a pick the run cannot use is refused before any
        // plan is touched. The constrained engine settles the same request again, and gets the same answer.
        String requestedRuleId = (String) context.get("mrpRuleId");
        MrpRuleInForce.SettledRule rule;
        try {
            rule = MrpRuleInForce.settle(delegator, mrpMode, applyRules, facilityId, runFacilityGroupId,
                    requestedRuleId, groupPickRuleId);
        } catch (GenericEntityException e) {
            Debug.logError(e, "executeMrp: could not read the planning rules for " + facilityId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpRuleNotReadable",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }
        if (rule == null) {
            if (!MrpRuleInForce.modeTakesRules(mrpMode, applyRules)) {
                return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpRuleModeTakesNoRules",
                        UtilMisc.toMap("mrpModeEnumId", mrpMode), locale));
            }
            String unknownRuleId;
            try {
                unknownRuleId = MrpRuleInForce.unknownRule(delegator, requestedRuleId, groupPickRuleId);
            } catch (GenericEntityException e) {
                unknownRuleId = requestedRuleId;
            }
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpRuleNotFound",
                    UtilMisc.toMap("mrpRuleId", unknownRuleId), locale));
        }
        // A Constrained run is handled by the order-based constrained engine, which resolves material and capacity
        // together across all BOM and routing levels in one priority-ordered pass; and so is an Unconstrained run
        // with planning rules, with capacity off.
        if (MODE_CONSTRAINED.equals(mrpMode) || applyRules) {
            Debug.logVerbose("executeMrp: delegating to the order-based constrained engine (executeConstrainedMrp)", MODULE);
            try {
                Map<String, Object> constrainedIn = UtilMisc.<String, Object>toMap("facilityId", facilityId,
                        "userLogin", userLogin, "locale", locale);
                // Everything this run was given travels with it: a parameter left out of this map is dropped
                // without error.
                copyNonEmpty(context, constrainedIn, "planningHorizonDays", "mrpName", "defaultYearsOffset",
                        "transferNetwork", "runMemberRuleIds", "runFacilityGroupId", "mrpBatchId", "isSimulation");
                // The pick as given rather than the rule settled from it, so the engine can report where its rule
                // came from.
                copyNonEmpty(context, constrainedIn, "mrpRuleId", "groupMrpRuleId");
                if (applyRules) {
                    constrainedIn.put("capacityOff", "Y");
                }
                Map<String, Object> constrainedResult = dispatcher.runSync("executeConstrainedMrp", constrainedIn);
                if (ServiceUtil.isError(constrainedResult)) {
                    return constrainedResult;
                }
                Map<String, Object> delegated = ServiceUtil.returnSuccess();
                Object msgs = constrainedResult.get("msgResult");
                delegated.put("msgResult", msgs != null ? msgs : new LinkedList<>());
                delegated.put("mrpId", constrainedResult.get("mrpId"));
                delegated.put("timingMillis", constrainedResult.get("timingMillis"));
                delegated.put("approvedTransferGaps", constrainedResult.get("approvedTransferGaps"));
                return delegated;
            } catch (GenericServiceException e) {
                return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpConstrainedFailed",
                        UtilMisc.toMap("errorString", e.getMessage()), locale));
            }
        }
        int bomLevelWithNoEvent = 0;
        MrpUnconstrainedYield plannedYields = new MrpUnconstrainedYield(delegator, dispatcher, userLogin, locale);
        BigDecimal stockTmp = BigDecimal.ZERO;
        String oldProductId = null;
        String productId = null;
        GenericValue product = null;
        GenericValue productFacility = null;
        BigDecimal eventQuantity = BigDecimal.ZERO;
        Timestamp eventDate = null;
        BigDecimal reorderQuantity = BigDecimal.ZERO;
        BigDecimal minimumStock = BigDecimal.ZERO;
        List<BOMNode> components = null;
        boolean isBuilt = false;
        GenericValue routing = null;

        String mrpId = delegator.getNextSeqId("MrpEvent");
        boolean cycleMember = UtilValidate.isNotEmpty(mrpBatchId);
        // What an unfinished group run left for this facility goes first; a member of a group run leaves that to
        // the group run, which removes it for every member before the first is planned.
        if (!cycleMember) {
            try {
                MrpDraftPlan.removeUnfinishedPlans(delegator, UtilMisc.toList(facilityId), null);
            } catch (GenericEntityException e) {
                Debug.logError(e, "executeMrp: could not remove an unfinished group run's plan for " + facilityId, MODULE);
                return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE,
                        "ManufacturingMrpUnfinishedPlanNotRemoved",
                        UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
            }
            // This facility's previous Unconstrained plan, found through its run headers as a group run finds a
            // member's: most classic events carry no facility, and another facility's plan is no business of this run.
            Map<String, Object> cleared = clearUnconstrainedPlans(delegator, UtilMisc.toList(facilityId),
                    simulation, null);
            if (ServiceUtil.isError(cleared)) {
                return cleared;
            }
        }
        try {
            // The classic engine reads no rule and no horizon, so the header records neither; what it records is
            // that this facility's Unconstrained plan of record was made now, with these parameters.
            MrpRunHeader.write(delegator, mrpId, MODE_UNCONSTRAINED, facilityId, rule, mrpName, null,
                    defaultYearsOffset, now, runFacilityGroupId, mrpBatchId, simulation);
        } catch (GenericEntityException e) {
            Debug.logError(e, "executeMrp: could not record the run header for " + facilityId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpRunHeaderNotRecorded",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }

        Map<String, Object> result = null;
        Map<String, Object> parameters = null;
        List<GenericValue> listInventoryEventForMRP = null;
        ListIterator<GenericValue> iteratorListInventoryEventForMRP = null;

        // Initialization of the MrpEvent table, This table will contain the products we want to buy or build.
        parameters = UtilMisc.<String, Object>toMap("mrpId", mrpId, "defaultYearsOffset", defaultYearsOffset,
                "userLogin", userLogin);
        parameters.put("facilityId", facilityId);
        parameters.put("manufacturingFacilityId", facilityId);
        try {
            result = dispatcher.runSync("initUnconstrainedMrpEvents", parameters);
            if (ServiceUtil.isError(result)) {
                return ServiceUtil.returnError(ServiceUtil.getErrorMessage(result));
            }
        } catch (GenericServiceException e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpErrorRunningInitMrpEvents", UtilMisc.toMap(
                    "errorString", e.getMessage()), locale));
        }
        // The pegging follows the netting below demand by demand. It only records which demands each proposed order
        // serves: no quantity or date of the plan depends on it.
        MrpUnconstrainedPegging.Ledger ledger = result.get("demandLedger") instanceof MrpUnconstrainedPegging.Ledger
                ? (MrpUnconstrainedPegging.Ledger) result.get("demandLedger") : new MrpUnconstrainedPegging.Ledger();
        // The forecast lines without a facility, which no run plans: said in this run's messages, as the Constrained run does.
        List<Object> forecastMessages = new LinkedList<>();
        if (result.get("forecastMessages") instanceof List) {
            forecastMessages.addAll(UtilGenerics.cast(result.get("forecastMessages")));
        }
        MrpUnconstrainedPegging.Netting netting = null;
        Set<String> primaryTaken = new HashSet<>();
        // The calendar a bought requirement's lead time is walked through, named on the pegs it makes late.
        String leadTimeCalendarId = MrpDaysToShip.techDataCalendar(delegator, MrpDaysToShip.SUPPLIER) == null ? null
                : MrpDaysToShip.SUPPLIER;
        long bomLevel = 0;
        do {
            // Find all products in MrpEventView, ordered by bom and eventDate
            EntityCondition filterByConditions = null;
            if (bomLevel == 0) {
                filterByConditions = EntityCondition.makeCondition(EntityCondition.makeCondition("billOfMaterialLevel", EntityOperator.EQUALS, null),
                        EntityOperator.OR,
                        EntityCondition.makeCondition("billOfMaterialLevel", EntityOperator.EQUALS, bomLevel));
            } else {
                filterByConditions = EntityCondition.makeCondition("billOfMaterialLevel", EntityOperator.EQUALS, bomLevel);
            }
            // This pass must see ONLY this run's own events: a Constrained plan of record survives an Unconstrained
            // run, and inside a facility-group cycle the members planned earlier are still on file. Every event this
            // run reads it wrote under its own mrpId, so that alone selects them.
            filterByConditions = EntityCondition.makeCondition(filterByConditions, EntityOperator.AND,
                    EntityCondition.makeCondition("mrpId", mrpId));
            try {
                listInventoryEventForMRP = EntityQuery.use(delegator).from("MrpEventView")
                        .where(filterByConditions)
                        .orderBy("productId", "eventDate")
                        .queryList();
            } catch (GenericEntityException e) {
                Long bomLevelToString = bomLevel;
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpErrorForBomLevel", UtilMisc.toMap("bomLevel",
                        bomLevelToString.toString(), "errorString", e.getMessage()), locale));
            }

            if (UtilValidate.isNotEmpty(listInventoryEventForMRP)) {
                bomLevelWithNoEvent = 0;

                oldProductId = "";
                int eventCount = 0;
                // Phase A collects the level's proposed orders; Phase B, after this loop, schedules and creates them
                // in the order collected.
                List<PendingOrder> pendingOrders = new LinkedList<>();
                for (GenericValue inventoryEventForMRP : listInventoryEventForMRP) {
                    eventCount++;

                    productId = inventoryEventForMRP.getString("productId");
                    boolean isLastEvent = (eventCount == listInventoryEventForMRP.size()
                            || !productId.equals(listInventoryEventForMRP.get(eventCount).getString("productId")));
                    eventQuantity = inventoryEventForMRP.getBigDecimal("quantity");

                    if (!productId.equals(oldProductId)) {
                        BigDecimal positiveEventQuantity = eventQuantity.compareTo(BigDecimal.ZERO) > 0 ? eventQuantity : eventQuantity.negate();
                        // It's a new product, so it's necessary to  read the MrpQoh
                        try {
                            product = inventoryEventForMRP.getRelatedOne("Product", true);
                            productFacility = EntityUtil.getFirst(product.getRelated("ProductFacility", UtilMisc.toMap("facilityId", facilityId),
                                    null, true));
                        } catch (GenericEntityException e) {
                            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpCannotFindProductForEvent", locale));
                        }
                        stockTmp = findProductMrpQoh(mrpId, product, facilityId, dispatcher, delegator);
                        try {
                            InventoryEventPlannedServices.createOrUpdateMrpEvent(UtilMisc.<String, Object>toMap("mrpId", mrpId,
                                    "productId", product.getString("productId"),
                                    "mrpEventTypeId", "INITIAL_QOH", "eventDate", now),
                                    stockTmp, facilityId, null, false, delegator);
                        } catch (GenericEntityException e) {
                            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpCreateOrUpdateEvent",
                                    UtilMisc.toMap("parameters", parameters), locale));
                        }
                        // days to ship is only relevant for sales order to plan for preparatory days to ship.  Otherwise MRP will push event dates
                        // for manufacturing parts
                        // as well and cause problems
                        if (productFacility != null) {
                            reorderQuantity = (productFacility.getBigDecimal("reorderQuantity") != null ? productFacility.getBigDecimal(
                                    "reorderQuantity") : BigDecimal.ONE.negate());
                            minimumStock = (productFacility.getBigDecimal("minimumStock") != null ? productFacility.getBigDecimal("minimumStock")
                                    : BigDecimal.ZERO);
                        } else {
                            minimumStock = BigDecimal.ZERO;
                            reorderQuantity = BigDecimal.ONE.negate();
                        }
                        netting = new MrpUnconstrainedPegging.Netting(productId, stockTmp, minimumStock, now, ledger);
                        // -----------------------------------------------------
                        // The components are also loaded thru the configurator
                        Map<String, Object> serviceResponse = null;
                        try {
                            serviceResponse = dispatcher.runSync("getManufacturingComponents", UtilMisc.<String, Object>toMap("productId",
                                    product.getString("productId"), "quantity", positiveEventQuantity, "excludeWIPs", Boolean.FALSE, "userLogin",
                                    userLogin));
                            if (ServiceUtil.isError(serviceResponse)) {
                                return ServiceUtil.returnError(ServiceUtil.getErrorMessage(serviceResponse));
                            }
                        } catch (GenericServiceException e) {
                            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpErrorExplodingProduct",
                                    UtilMisc.toMap("productId", product.getString("productId")), locale));
                        }
                        components = UtilGenerics.cast(serviceResponse.get("components"));
                        if (UtilValidate.isNotEmpty(components)) {
                            BOMNode node = (components.get(0)).getParentNode();
                            isBuilt = node.isManufactured();
                        } else {
                            isBuilt = false;
                        }
                        // #####################################################

                        oldProductId = productId;
                    }

                    // Read before the order below moves the event's date back.
                    if (eventQuantity.signum() < 0) {
                        netting.demand(ledger.take(productId, inventoryEventForMRP.getTimestamp("eventDate"),
                                inventoryEventForMRP.getString("mrpEventTypeId"), eventQuantity.negate()));
                    } else if (eventQuantity.signum() > 0) {
                        netting.supply(eventQuantity);
                    }
                    stockTmp = stockTmp.add(eventQuantity);
                    if (stockTmp.compareTo(minimumStock) < 0 && (eventQuantity.compareTo(BigDecimal.ZERO) < 0 || isLastEvent)) { // No need to
                        // create a supply event/requirement if the current event is not a demand and there are other events to process
                        BigDecimal qtyToStock = minimumStock.subtract(stockTmp);
                        //need to buy or build the product as we have not enough stock
                        eventDate = inventoryEventForMRP.getTimestamp("eventDate");
                        // to be just before the requirement
                        eventDate.setTime(eventDate.getTime() - 1);
                        // The good units needed are started at the product's planned yield, then the reorder quantity
                        // applies to the units started; the parts below are exploded for those.
                        BigDecimal plannedYield = plannedYields.on(mrpId, product.getString("productId"), eventDate);
                        ProposedOrder proposedOrder = new ProposedOrder(product, facilityId, facilityId, isBuilt, eventDate,
                                MrpYield.startQuantity(qtyToStock, plannedYield));
                        proposedOrder.setPlannedYield(plannedYield);
                        proposedOrder.setMrpName(mrpName);
                        // calculate the ProposedOrder quantity and update the quantity object property.
                        proposedOrder.calculateQuantityToSupply(reorderQuantity, minimumStock, iteratorListInventoryEventForMRP);

                        // -----------------------------------------------------
                        // The components are also loaded thru the configurator
                        Map<String, Object> serviceResponse = null;
                        try {
                            serviceResponse = dispatcher.runSync("getManufacturingComponents", UtilMisc.<String, Object>toMap("productId",
                                    product.getString("productId"), "quantity", proposedOrder.getQuantity(), "excludeWIPs", Boolean.FALSE,
                                    "userLogin", userLogin));
                            if (ServiceUtil.isError(serviceResponse)) {
                                return ServiceUtil.returnError(ServiceUtil.getErrorMessage(serviceResponse));
                            }
                        } catch (GenericServiceException e) {
                            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpErrorExplodingProduct",
                                    UtilMisc.toMap("productId", product.getString("productId")), locale));
                        }
                        components = UtilGenerics.cast(serviceResponse.get("components"));
                        String routingId = (String) serviceResponse.get("workEffortId");
                        if (routingId != null) {
                            try {
                                routing = EntityQuery.use(delegator).from("WorkEffort").where("workEffortId", routingId).queryOne();
                            } catch (GenericEntityException e) {
                                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpCannotFindProductForEvent",
                                        locale));
                            }
                        } else {
                            routing = null;
                        }
                        if (UtilValidate.isNotEmpty(components)) {
                            BOMNode node = (components.get(0)).getParentNode();
                            isBuilt = node.isManufactured();
                        } else {
                            isBuilt = false;
                        }
                        // #####################################################

                        String mrpEventTypeId = inventoryEventForMRP.getString("mrpEventTypeId");
                        int facilityDaysToShip = 0;
                        if (productFacility != null && "SALES_ORDER_SHIP".equals(mrpEventTypeId)) {
                            facilityDaysToShip = (productFacility.getLong("daysToShip") != null
                                    ? productFacility.getLong("daysToShip").intValue() : 0);
                        }
                        int supplierLeadTimeDays = 0;
                        // Every bought proposal is ordered its main supplier's lead time ahead, as the Constrained run orders it.
                        if (!isBuilt) {
                            try {
                                supplierLeadTimeDays = getSupplierProductLeadTimeDays(delegator, product.getString("productId"), eventDate);
                            } catch (GenericEntityException e) {
                                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpCannotFindProductForEvent",
                                        locale));
                            }
                        }

                        // Phase A: collect the proposed order and continue the material netting.
                        pendingOrders.add(new PendingOrder(proposedOrder, product, productFacility, components, routing,
                                isBuilt, mrpEventTypeId, facilityDaysToShip, supplierLeadTimeDays, eventDate,
                                netting.order(proposedOrder.getExpectedOutput()).suppliedBy(isBuilt, leadTimeCalendarId)));
                        // Stock and pegs count the good units the order delivers.
                        stockTmp = stockTmp.add(proposedOrder.getExpectedOutput());
                    }
                }
                // Phase B: schedule and create the level's proposed orders (in the productId/eventDate order in
                // which Phase A collected them). Component demand generated here feeds the next BOM level.
                List<GenericValue> levelPegging = new LinkedList<>();
                for (PendingOrder po : pendingOrders) {
                    Map<String, Object> routingTaskStartDate = po.proposedOrder.calculateStartDate(po.mrpEventTypeId,
                            po.facilityDaysToShip, po.supplierLeadTimeDays, po.routing, delegator, dispatcher, userLogin);
                    List<MrpUnconstrainedPegging.ComponentDemand> componentDemands = new LinkedList<>();
                    if (po.isBuilt) {
                        // process the product components
                        String madeId = po.product.getString("productId");
                        processBomComponent(mrpId, po.product, po.proposedOrder.getQuantity(),
                                po.proposedOrder.getRequirementStartDate(), routingTaskStartDate, po.components,
                                facilityId, componentDemands,
                                operationId -> plannedYields.shareReaching(madeId, operationId, po.eventDate));
                    }
                    // create the ProposedOrder (only if the product is warehouse managed), and the MrpEvent associated
                    String requirementId = null;
                    if (po.productFacility != null) {
                        po.proposedOrder.setFacilityGroupId((String) context.get("runFacilityGroupId"));
                        po.proposedOrder.setSimulation(simulation);
                        requirementId = po.proposedOrder.create(ctx, userLogin);
                    }
                    // Reported whether bought or made: a made product the facility does not stock otherwise left
                    // the plan with a proposed receipt and nothing to say why no requirement stood behind it.
                    if (UtilValidate.isEmpty(po.productFacility)) {
                        logMrpError(mrpId, po.product.getString("productId"), now, notStockedMessage(facilityId), delegator);
                    }
                    // The demands this order serves become the components' demands one level down, with this
                    // requirement as their parent; the requirement itself is pegged to them.
                    for (MrpUnconstrainedPegging.ComponentDemand componentDemand : componentDemands) {
                        po.pegs.addComponentShares(ledger, componentDemand, requirementId);
                    }
                    if (UtilValidate.isNotEmpty(requirementId)) {
                        for (MrpPegging.PegRow row : MrpUnconstrainedPegging.rowsFor(requirementId, po.pegs, mrpId,
                                po.eventDate, po.proposedOrder.getRequirementStartDate(), now, primaryTaken)) {
                            levelPegging.add(delegator.makeValue(MrpPegging.ENTITY, row.fields()));
                            for (Map<String, Object> constraint : row.constraints()) {
                                levelPegging.add(delegator.makeValue(MrpPegging.CONSTRAINT_ENTITY, constraint));
                            }
                        }
                    }
                    String eventName = null;
                    if (UtilValidate.isNotEmpty(requirementId)) {
                        eventName = "*" + requirementId + " (" + po.proposedOrder.getRequirementStartDate() + ")*";
                    }
                    Map<String, Object> eventMap = UtilMisc.<String, Object>toMap("productId", po.product.getString("productId"),
                            "mrpId", mrpId,
                            "eventDate", po.eventDate,
                            "mrpEventTypeId", (po.isBuilt ? "PROP_MANUF_O_RECP" : "PROP_PUR_O_RECP"));
                    try {
                        InventoryEventPlannedServices.createOrUpdateMrpEvent(eventMap, po.proposedOrder.getExpectedOutput(), null,
                                eventName, (po.proposedOrder.getRequirementStartDate() != null
                                        && isProposedOrderLate(po.proposedOrder.getRequirementStartDate(), now,
                                                po.mrpEventTypeId)), delegator);
                    } catch (GenericEntityException e) {
                        return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpCreateOrUpdateEvent",
                                UtilMisc.toMap("parameters", po.product.getString("productId")), locale));
                    }
                }
                try {
                    for (GenericValue row : levelPegging) {
                        delegator.create(row);
                    }
                } catch (GenericEntityException e) {
                    // A failed write has already marked the transaction for rollback: stop with the reason.
                    Debug.logError(e, "executeMrp: could not record the pegging for " + facilityId, MODULE);
                    return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpPeggingNotRecorded",
                            UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
                }
            } else {
                bomLevelWithNoEvent += 1;
            }

            bomLevel += 1;
            // if there are 3 levels with no inventoryEvenPanned we stop
        } while (bomLevelWithNoEvent < 3);

        // Stamp this run's output as Unconstrained, so a plan can be attributed to (and searched by) its run
        // mode, and so the next run of each mode re-initializes only its own plan.
        stampUnconstrainedMode(delegator, facilityId, mrpId);
        try {
            // A member's header stays open until the group run publishes the whole group's plan.
            if (!cycleMember) {
                MrpRunHeader.close(delegator, mrpId);
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "executeMrp: could not close the run header for " + mrpId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpRunHeaderNotRecorded",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }

        result = new HashMap<>();
        List<Object> msgResult = new LinkedList<>(forecastMessages);
        result.put("msgResult", msgResult);
        result.put("mrpId", mrpId);
        result.put(ModelService.RESPONSE_MESSAGE, ModelService.RESPOND_SUCCESS);
        Debug.logInfo("return from executeMrp", MODULE);
        return result;
    }

    /**
     * Mark the {@code MrpEvent}s this Unconstrained run produced with {@code MRP_UNCONSTRAINED}. Scoped to this
     * run's {@code mrpId} and done once at the end, so the many classic event-creation call sites stay
     * untouched. Requirements carry their mode from their creation
     * ({@link ProposedOrder#create}), which is precise: a bulk update by facility would also relabel
     * proposed requirements this run did not create.
     */
    private static void stampUnconstrainedMode(Delegator delegator, String facilityId, String mrpId) {
        try {
            delegator.storeByCondition("MrpEvent", UtilMisc.toMap("mrpModeEnumId", MODE_UNCONSTRAINED),
                    EntityCondition.makeCondition(
                            EntityCondition.makeCondition("mrpId", mrpId),
                            EntityCondition.makeCondition("mrpModeEnumId", null)));
        } catch (GenericEntityException e) {
            // The plan itself is already written; a missing mode stamp must not fail the run.
            Debug.logWarning("Could not stamp the Unconstrained mode for facility " + facilityId + ": " + e.getMessage(), MODULE);
        }
    }

    /**
     * A proposed order collected during a BOM level's material netting (Phase A) and held until the level's
     * scheduling/creation pass (Phase B).
     */
    private static final class PendingOrder {
        private final ProposedOrder proposedOrder;
        private final GenericValue product;
        private final GenericValue productFacility;
        private final List<BOMNode> components;
        private final GenericValue routing;
        private final boolean isBuilt;
        private final String mrpEventTypeId;
        private final int facilityDaysToShip;
        private final int supplierLeadTimeDays;
        private final Timestamp eventDate;
        private final MrpUnconstrainedPegging.OrderPegs pegs;

        PendingOrder(ProposedOrder proposedOrder, GenericValue product, GenericValue productFacility,
                List<BOMNode> components, GenericValue routing, boolean isBuilt, String mrpEventTypeId,
                int facilityDaysToShip, int supplierLeadTimeDays, Timestamp eventDate,
                MrpUnconstrainedPegging.OrderPegs pegs) {
            this.proposedOrder = proposedOrder;
            this.product = product;
            this.productFacility = productFacility;
            this.components = components;
            this.routing = routing;
            this.isBuilt = isBuilt;
            this.mrpEventTypeId = mrpEventTypeId;
            this.facilityDaysToShip = facilityDaysToShip;
            this.supplierLeadTimeDays = supplierLeadTimeDays;
            this.eventDate = eventDate;
            this.pegs = pegs;
        }
    }

    /**
     * Refuses a run that names neither a facility nor a facility group. The Run MRP screen asks this before it queues
     * the run as a job: queued, such a run would only fail in the job queue, where the planner never sees why.
     * {@link #executeMrp} keeps its own check for runs that do not come through the screen. A run asked for exactly as
     * one still at work on this server is refused too, as {@link #executeMrp} would refuse it in the job queue.
     *
     * @param ctx the dispatch context
     * @param context facilityId and facilityGroupId, either of which may be empty
     * @return success, or an error saying that one of the two has to be chosen
     */
    public static Map<String, Object> checkMrpRun(DispatchContext ctx, Map<String, ? extends Object> context) {
        if (UtilValidate.isEmpty(context.get("facilityId")) && UtilValidate.isEmpty(context.get("facilityGroupId"))) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpChooseFacilityOrGroup",
                    (Locale) context.get("locale")));
        }
        if (RUNS_AT_WORK.contains(runAsked(context))) {
            return ServiceUtil.returnError(sameRunAtWork(context, (Locale) context.get("locale")));
        }
        return ServiceUtil.returnSuccess();
    }

    /**
     * What a run is asked for, as one key: the facility or the group, the mode, the rules picked, and whether it is a
     * simulation, with N and an empty value alike. Two runs asked for alike replace the same plan, so only one of them
     * may be at work at a time; runs asked for differently plan side by side.
     *
     * @param context the run's parameters
     * @return the key
     */
    static String runAsked(Map<String, ? extends Object> context) {
        StringBuilder asked = new StringBuilder();
        for (String field : RUN_ASKED) {
            String value = Objects.toString(context.get(field), "");
            asked.append("N".equals(value) ? "" : value).append('|');
        }
        return asked.toString();
    }

    /** Why a run is refused: the same run is still at work. */
    private static String sameRunAtWork(Map<String, ? extends Object> context, Locale locale) {
        Object facilityOrGroup = UtilValidate.isNotEmpty(context.get("facilityId")) ? context.get("facilityId")
                : context.get("facilityGroupId");
        return UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpSameRunAtWork",
                UtilMisc.toMap("facilityOrGroup", facilityOrGroup), locale);
    }
}
