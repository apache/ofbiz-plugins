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
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityListIterator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.entity.util.EntityUtil;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.DemandPlan;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.SupplyOrder;
import org.apache.ofbiz.manufacturing.techdata.TechDataServices;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.LocalDispatcher;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * Order-based constrained MRP driver.
 *
 * <p>Seeds the material and capacity ledgers, collects the facility's demands, sorts them by priority class and
 * then date, and for each — in priority order — calls {@link MrpConstrainedPlanner#planDemand} (which consumes
 * both ledgers so later, lower-priority demands see the remainder) and persists the resulting supply as
 * mode-stamped, flagged {@code Requirement}s. Single pass, no iteration, cascade solved by construction.</p>
 *
 * <p>Runs as its own service, {@code executeConstrainedMrp}, to which {@code executeMrp} delegates a
 * Constrained run.</p>
 */
public final class MrpConstrainedService {

    private static final String MODULE = MrpConstrainedService.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";
    private static final Map<String, String> BOUND_BY_LABELS = UtilMisc.toMap(
            MrpConstrainedPlanner.CAPACITY, "ManufacturingMrpConstrainedBoundByCapacity",
            MrpConstrainedPlanner.MATERIAL, "ManufacturingMrpConstrainedBoundByMaterial",
            MrpConstrainedPlanner.DEMAND, "ManufacturingMrpConstrainedBoundByDemand");
    private static final int DEFAULT_HORIZON_DAYS = 180;
    /** How many requirements' pegging a re-initialization clears per statement, to keep each IN list short. */
    private static final int PEGGING_DELETE_BATCH = 500;
    /** One working day, the unit OFBiz measures supplier lead times in. */
    private static final long MILLIS_PER_WORK_DAY = 8L * 60L * 60L * 1000L;

    private MrpConstrainedService() {
    }

    public static Map<String, Object> executeConstrainedMrp(DispatchContext ctx, Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        LocalDispatcher dispatcher = ctx.getDispatcher();
        GenericValue userLogin = (GenericValue) context.get("userLogin");
        Timestamp now = UtilDateTime.nowTimestamp();
        String facilityId = (String) context.get("facilityId");
        Locale locale = (Locale) context.get("locale");
        Integer horizonParam = (Integer) context.get("planningHorizonDays");
        int horizonDays = (horizonParam != null && horizonParam > 0) ? horizonParam : DEFAULT_HORIZON_DAYS;
        // The Facility Group whose run this member is planned for, put on every requirement it proposes.
        String runFacilityGroupId = (String) context.get("runFacilityGroupId");
        // The batch of that run: the member's plan is a draft of it until the whole group is planned.
        String mrpBatchId = (String) context.get("mrpBatchId");
        List<Object> msgResult = new LinkedList<>();
        // Where a run spends its time, phase by phase. Planning behaviour never depends on it; it is reported so a
        // slow run can be diagnosed without a profiler, and a network run can say which member was slow and why.
        PhaseTimer timer = new PhaseTimer();

        if (UtilValidate.isEmpty(facilityId)) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                    "ManufacturingMrpConstrainedFacilityRequired", locale));
        }
        // A member of a group run writes a draft that only the run's batch can publish; a group without a batch, or a
        // batch without a group, would leave drafts nothing ever publishes.
        if (UtilValidate.isEmpty(runFacilityGroupId) != UtilValidate.isEmpty(mrpBatchId)) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                    "ManufacturingMrpCycleMemberNeedsGroupAndBatch", UtilMisc.toMap("facilityId", facilityId,
                            "facilityGroupId", runFacilityGroupId, "mrpBatchId", mrpBatchId), locale));
        }
        Debug.logInfo("executeConstrainedMrp: order-based constrained run for facility " + facilityId
                + ", horizon " + horizonDays + " days", MODULE);

        // The rule is settled before anything is wiped: a pick the run cannot use must fail while the previous plan
        // is still intact. Settled ONCE and handed to everything that needs it - the ladder, the idle-capacity guard
        // and the run header - so the three cannot disagree about which rule a plan was made under.
        MrpRuleInForce.SettledRule rule;
        try {
            rule = MrpRuleInForce.settle(delegator, MrpServices.MODE_CONSTRAINED, facilityId, runFacilityGroupId,
                    (String) context.get("mrpRuleId"), (String) context.get("groupMrpRuleId"));
        } catch (GenericEntityException e) {
            Debug.logError(e, "executeConstrainedMrp: could not read the planning rules for " + facilityId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleNotReadable",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }
        if (rule == null) {
            String unknownRuleId;
            try {
                unknownRuleId = MrpRuleInForce.unknownRule(delegator, (String) context.get("mrpRuleId"),
                        (String) context.get("groupMrpRuleId"));
            } catch (GenericEntityException e) {
                unknownRuleId = (String) context.get("mrpRuleId");
            }
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleNotFound",
                    UtilMisc.toMap("mrpRuleId", unknownRuleId), locale));
        }
        String activeRuleId = rule.getMrpRuleId();
        // Said for every facility, none included: a plan made under no rule looks like any other unless the run
        // says so.
        msgResult.add(UtilProperties.getMessage(RESOURCE, rule.getSource().getMessageKey(),
                UtilMisc.toMap("facilityId", facilityId, "mrpRuleId", activeRuleId,
                        "facilityGroupId", runFacilityGroupId), locale));

        // 0. Regenerative, mode-scoped re-initialization: this run replaces the previous Constrained plan for
        // this facility and leaves any Unconstrained plan of record alone. Runs before anything is written so a
        // repeated run refreshes rather than accumulates. A member of a group run clears nothing: the previous plan
        // stays the plan of record until the whole group is planned, and the group run replaces it then. Nothing
        // here reads it - the run reads approved requirements and its own events only.
        String mrpId = delegator.getNextSeqId("MrpEvent");
        if (UtilValidate.isEmpty(mrpBatchId)) {
            Map<String, Object> cleared = reInitializeConstrainedPlan(delegator, facilityId, locale);
            if (ServiceUtil.isError(cleared)) {
                return cleared;
            }
        }
        try {
            MrpRunHeader.write(delegator, mrpId, MrpServices.MODE_CONSTRAINED, facilityId, rule,
                    (String) context.get("mrpName"), horizonDays, (Integer) context.get("defaultYearsOffset"), now,
                    runFacilityGroupId, mrpBatchId);
        } catch (GenericEntityException e) {
            // A failed write has already marked the whole transaction for rollback, so the plan could not be kept
            // even if the run went on: stop now, with the reason, rather than fail at commit without one.
            Debug.logError(e, "executeConstrainedMrp: could not record the run header for " + facilityId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRunHeaderNotRecorded",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }

        timer.mark(PhaseTimer.PREPARE);

        // 1. Seed ledgers. Material first and capacity last, because placing the production runs already on the
        // floor needs to know when their parts can be there - including parts still on an approved purchase
        // order - and a run cannot be dated before the parts feeding it.
        MrpMaterialLedger material = new MrpMaterialLedger();
        List<GenericValue> productFacilities;
        try {
            productFacilities = EntityQuery.use(delegator).from("ProductFacility").where("facilityId", facilityId).queryList();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Error reading ProductFacility for " + facilityId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                    "ManufacturingMrpConstrainedProductFacilityError",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }
        // On-hand stock for the whole facility, read once. Every product this facility stocks is REGISTERED,
        // including those at zero: registration is what makes a product tracked, and the engine uses that to tell
        // "stocked here, currently none" from "not stocked here at all". Iterating the inventory rows alone would
        // silently drop the out-of-stock items and change how they net.
        Map<String, BigDecimal> onHandByProduct = onHandForFacility(delegator, facilityId);
        // What this facility stocks is also what it plans, as in the classic engine: supply for any other product
        // is reported rather than raised here.
        Set<String> stocked = new HashSet<>();
        for (GenericValue pf : productFacilities) {
            String productId = pf.getString("productId");
            stocked.add(productId);
            BigDecimal qoh = onHandByProduct.getOrDefault(productId, BigDecimal.ZERO);
            material.register(productId, qoh);
            // Record the starting balance the plan nets against, as classic MRP does.
            if (qoh.compareTo(BigDecimal.ZERO) != 0) {
                recordMrpEvent(locale, delegator, mrpId, productId, now, "INITIAL_QOH", qoh, facilityId, null, false, msgResult);
            }
        }

        // 1b. Approved purchase orders: firm supply already bought, each dated when it can be on site. Netted
        // before anything else so the run never re-buys what is already ordered - and so the production runs
        // placed next can be floored on parts that are still with the supplier.
        seedPurchaseOrderSupply(locale, delegator, material, facilityId, now, mrpId, msgResult);

        // Approved purchase requirements: a buyer has committed to these, so they are supply too, as the classic
        // engine's PROD_REQ_RECP; otherwise the run would raise a second requisition for the same need.
        seedProductRequirementSupply(locale, delegator, material, facilityId, now, mrpId, msgResult);

        // 1c. Capacity, with the runs already on the floor laid into it: chained through their routings, held
        // back until their components can be there, and stacked behind each other. Their output is credited to
        // the material ledger at the moment each run really finishes.
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, facilityId, now,
                horizonDays, material);
        capacity.setIdleWindowFillingAllowed(
                MrpRuleInForce.idleWindowFillingAllowed(delegator, activeRuleId, now));
        recordProductionRunSupply(locale, delegator, capacity, facilityId, mrpId, msgResult);

        // The planner is built here rather than at step 3 because booking the approved production run requirements
        // below needs its routing resolution, and they must occupy their machines before any proposal is sized
        // against the rest.
        MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, dispatcher, userLogin, material,
                capacity, now, facilityId);

        // 1d. Approved production run requirements, booked into capacity and netted as supply.
        List<GenericValue> approvedInternal = seedInternalRequirementSupply(locale, delegator, planner, material,
                facilityId, now, mrpId, msgResult);
        timer.mark(PhaseTimer.SEED);

        // 2. Collect demands and sort them by priority class, then date.
        List<Demand> demands = new LinkedList<>();
        collectSalesOrderDemands(delegator, facilityId, demands, msgResult);
        int salesDemandCount = demands.size();
        collectProductionRunComponentDemands(capacity, demands);
        collectInternalRequirementComponentDemands(planner, approvedInternal, demands);
        collectSafetyStockDemands(productFacilities, demands);
        collectSalesForecastDemands(delegator, facilityId, now, demands);
        // A rule that ranks demand types plans only those here. The rest is taken out before the horizon is applied,
        // so a demand the rule does not plan is never reported as left for a later run, which would not plan it
        // either.
        MrpDemandPriority ladder = MrpDemandPriority.forRule(delegator, activeRuleId, now);
        leaveDemandTypesTheRuleDoesNotPlan(delegator, locale, ladder, activeRuleId, facilityId, demands, msgResult);
        leaveDemandBeyondTheHorizon(locale, demands, capacity.getHorizonEndDate(), msgResult);
        // Sales orders first, then the components of work already released - production runs, then approved shop
        // orders - then rebuilding the buffer, then forecast. Each class takes only what the class above leaves,
        // with dates ordering the demands inside a class. A planning rule can reorder the classes without a code
        // change; with no rule this is the engine's own order.
        demands.sort(byPriority(ladder));
        // Report what the run is planning against, per class. Which sales orders were recognised as shipping from
        // this facility is a common source of confusion when an order carries neither a ship-group facility nor an
        // inventory reservation here, so those are listed individually (verbose).
        Debug.logInfo("executeConstrainedMrp: collected " + salesDemandCount + " sales-order, "
                + countOfClass(demands, Demand.PRIORITY_PRODUCTION_RUN) + " production-run component, "
                + countOfClass(demands, Demand.PRIORITY_INTERNAL_REQUIREMENT) + " approved-production-run-requirement component, "
                + countOfClass(demands, Demand.PRIORITY_SAFETY_STOCK) + " safety-stock and "
                + countOfClass(demands, Demand.PRIORITY_FORECAST) + " forecast demand(s) for facility "
                + facilityId, MODULE);
        if (Debug.verboseOn()) {
            for (Demand demand : demands) {
                if ("SALES_ORDER_SHIP".equals(demand.getMrpEventTypeId())) {
                    Debug.logVerbose("executeConstrainedMrp:   sales demand " + demand.getEventName() + " -> "
                            + demand.getQuantity() + " of " + demand.getProductId()
                            + (demand.getRequiredByDate() == null ? " undated" : " due " + demand.getRequiredByDate()),
                            MODULE);
                }
            }
        }
        if (salesDemandCount == 0) {
            msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpConstrainedNoSalesDemand",
                    UtilMisc.toMap("facilityId", facilityId), locale));
        }

        timer.mark(PhaseTimer.COLLECT);

        // 3 + 4. Plan each demand in priority order, then persist its supply.
        int created = 0;
        // The pegging of every requirement this run proposes, written together once the facility is planned.
        List<GenericValue> pegging = new LinkedList<>();
        long planningSequenceNum = 0;
        for (Demand demand : demands) {
            // An undated demand keeps its missing date for the sort, where the planning rule decides its place
            // in its class, and is planned against the run's own moment - as soon as possible.
            Timestamp due = demand.getRequiredByDate() != null ? demand.getRequiredByDate() : now;
            // The demand side of the plan, signed negative like classic MRP's requirement events.
            recordMrpEvent(locale, delegator, mrpId, demand.getProductId(), due, demand.getMrpEventTypeId(),
                    demand.getQuantity().negate(), facilityId, demand.getEventName(), false, msgResult);
            // A demand for a product this facility does not stock stays on record but is not planned: nothing is made
            // or bought for it here, so no bill of materials is exploded and no machine time is booked for it.
            if (!stocked.contains(demand.getProductId())) {
                recordNotStocked(delegator, mrpId, demand.getProductId(), facilityId, now);
                continue;
            }
            // Sales demand carries an outbound fulfilment leg (goods must be ready before the promised ship
            // date); below-minimum replenishment does not - it only has to reach stock.
            timer.mark(PhaseTimer.PERSIST);
            DemandPlan plan = planner.planDemand(demand.productId, demand.quantity, due,
                    "SALES_ORDER_SHIP".equals(demand.getMrpEventTypeId()));
            timer.mark(PhaseTimer.PLAN);
            // Report the outcome per demand, naming the node that bound it: with demands planned in priority
            // order against shared ledgers, "why is this one short?" is answered by which node ran out.
            if (Debug.verboseOn()) {
                Debug.logVerbose("executeConstrainedMrp: demand " + demand.getQuantity() + " of " + demand.getProductId()
                        + " due " + due + " -> feasible " + plan.getFeasibleQuantity()
                        + (plan.isShorted() ? ", short by " + plan.getUnmetQuantity() : "")
                        + (plan.isLate() ? ", late" : "")
                        + ", bound by " + plan.getBindingNodeLabel(), MODULE);
            }
            if (plan.isShorted()) {
                msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpConstrainedShortDemand",
                        UtilMisc.toMap("unmetQuantity", plan.getUnmetQuantity(),
                                "requestedQuantity", plan.getRequestedQuantity(),
                                "productId", demand.getProductId(),
                                "requiredByDate", due,
                                "bindingNode", boundBy(plan, locale)), locale));
            }
            if (plan.getFeasibleQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpConstrainedDemandFullyUnmet",
                        UtilMisc.toMap("quantity", plan.getRequestedQuantity(),
                                "productId", demand.getProductId()), locale));
            }
            created += persist(locale, delegator, dispatcher, userLogin, facilityId, due, plan,
                    UtilMisc.toList(demand), ++planningSequenceNum, pegging, mrpId, activeRuleId, runFacilityGroupId,
                    now, stocked, msgResult, timer);
        }
        try {
            writePegging(delegator, pegging);
        } catch (GenericEntityException e) {
            // A failed write has already marked the whole transaction for rollback, so the plan could not be kept:
            // stop with the reason rather than fail at commit without one.
            Debug.logError(e, "executeConstrainedMrp: could not record the pegging for " + facilityId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                    "ManufacturingMrpConstrainedPeggingNotRecorded",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }

        Debug.logInfo("executeConstrainedMrp: created " + created + " constrained requirements (mrpId " + mrpId + ")", MODULE);
        // Where a machine stands never changes this plan; what the planner is told is where the plan may be wrong.
        for (MrpCapacityBuilder.Finding finding : capacity.getAssetFindings()) {
            msgResult.add(UtilProperties.getMessage(RESOURCE, finding.getLabelKey(), finding.getArguments(), locale));
        }
        try {
            // A member's header stays open until the group run publishes the whole group's plan.
            if (UtilValidate.isEmpty(mrpBatchId)) {
                MrpRunHeader.close(delegator, mrpId);
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "executeConstrainedMrp: could not close the run header for " + mrpId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRunHeaderNotRecorded",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }
        timer.mark(PhaseTimer.PERSIST);
        Map<String, Long> timingMillis = timer.toMillis();
        Debug.logInfo("executeConstrainedMrp: timing for facility " + facilityId + " (ms) " + timingMillis
                + " over " + demands.size() + " demand(s)", MODULE);
        Map<String, Object> result = ServiceUtil.returnSuccess();
        result.put("msgResult", msgResult);
        result.put("requirementsCreated", (long) created);
        result.put("mrpId", mrpId);
        result.put("timingMillis", timingMillis);
        return result;
    }

    /**
     * Elapsed time per phase of one run. Each {@link #mark} charges the time since the previous mark to the phase
     * named, so a phase that recurs - planning and persisting alternate once per demand - accumulates.
     */
    static final class PhaseTimer {
        static final String PREPARE = "prepare";
        static final String SEED = "seed";
        static final String COLLECT = "collect";
        static final String PLAN = "plan";
        static final String PERSIST = "persist";
        /** The share of persisting spent creating requirements; the rest of persist is events and reporting. */
        static final String REQUIREMENTS = "requirements";
        private final long start = System.nanoTime();
        private long last = start;
        private final Map<String, Long> nanos = new LinkedHashMap<>();

        PhaseTimer() {
            for (String phase : UtilMisc.toList(PREPARE, SEED, COLLECT, PLAN, PERSIST, REQUIREMENTS)) {
                nanos.put(phase, 0L);
            }
        }

        void mark(String phase) {
            long now = System.nanoTime();
            nanos.merge(phase, now - last, Long::sum);
            last = now;
        }

        /** Milliseconds per phase, in the order the run goes through them, with {@code total} last. */
        Map<String, Long> toMillis() {
            Map<String, Long> millis = new LinkedHashMap<>();
            nanos.forEach((phase, value) -> millis.put(phase, value / 1_000_000L));
            millis.put("total", (last - start) / 1_000_000L);
            return millis;
        }
    }

    /**
     * Remove the previous Constrained plan for this facility: its {@code MrpEvent}s and its proposed
     * {@code Requirement}s (with the child rows the create ECAs add, deleted first so the parent delete cannot
     * fail a foreign key). Scoped by {@code mrpModeEnumId} so an Unconstrained plan of record is untouched —
     * the {@code REQ_MRPMODE_IDX} index keeps the requirement lookup on an index range.
     *
     * <p>A run of one facility calls it before it plans, after removing what an unfinished facility-group run left
     * for the facility ({@link MrpDraftPlan#removeUnfinishedPlans}).</p>
     */
    static Map<String, Object> reInitializeConstrainedPlan(Delegator delegator, String facilityId, Locale locale) {
        try {
            MrpDraftPlan.removeUnfinishedPlans(delegator, UtilMisc.toList(facilityId), null);
        } catch (GenericEntityException e) {
            Debug.logError(e, "Error removing an unfinished group run's plan for " + facilityId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                    "ManufacturingMrpConstrainedReInitError",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }
        return reInitializeConstrainedPlan(delegator, facilityId, null, locale);
    }

    /**
     * As above, for a facility-group run publishing its plan: the facility's previous Constrained plan goes, while the
     * events of the run's own members - in {@code keptMrpIds} - stay. The run's draft requirements stay too, as only
     * proposed ones are removed.
     *
     * @param keptMrpIds the runs whose events stay, or null to remove every Constrained event of the facility
     */
    static Map<String, Object> reInitializeConstrainedPlan(Delegator delegator, String facilityId,
            Collection<String> keptMrpIds, Locale locale) {
        try {
            List<GenericValue> events = EntityQuery.use(delegator).from("MrpEvent")
                    .where("facilityId", facilityId, "mrpModeEnumId", MrpServices.MODE_CONSTRAINED).queryList();
            if (UtilValidate.isNotEmpty(keptMrpIds)) {
                events = EntityUtil.filterOutByCondition(events,
                        EntityCondition.makeCondition("mrpId", EntityOperator.IN, keptMrpIds));
            }
            if (UtilValidate.isNotEmpty(events)) {
                delegator.removeAll(events);
            }
            List<GenericValue> requirements = EntityQuery.use(delegator).from("Requirement")
                    .where("facilityId", facilityId, "statusId", "REQ_PROPOSED", "mrpModeEnumId", MrpServices.MODE_CONSTRAINED)
                    .queryList();
            removePegging(delegator, requirements);
            for (GenericValue requirement : requirements) {
                // Delete the FK children directly by requirementId rather than through getRelated: a direct
                // DELETE clears every child row, whereas a relation fetch can return a stale set and leave a
                // RequirementStatus behind, which then fails the REQ_STTS_REQ constraint when the parent is
                // removed.
                String requirementId = requirement.getString("requirementId");
                delegator.removeByAnd("RequirementStatus", "requirementId", requirementId);
                delegator.removeByAnd("RequirementRole", "requirementId", requirementId);
                requirement.remove();
            }
            return ServiceUtil.returnSuccess();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Error re-initializing the constrained plan for " + facilityId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                    "ManufacturingMrpConstrainedReInitError",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }
    }

    /**
     * Clears the pegging of the requirements a re-initialization deletes, before any of them is deleted: their own
     * rows and the constraint rows under them go, and a row that survives - of an approved requirement, or of
     * another facility's requirement planned from one of these - keeps its place and has its reference to a deleted
     * requirement set to null, as its parent or as the requirement it was planned from.
     *
     * <p>Every row is cleared before any requirement goes, because a row of one deleted requirement can name
     * another as its parent. The Unconstrained run clears its own requirements' pegging with this too.</p>
     */
    static void removePegging(Delegator delegator, List<GenericValue> requirements)
            throws GenericEntityException {
        List<String> requirementIds = EntityUtil.getFieldListFromEntityList(requirements, "requirementId", true);
        if (UtilValidate.isEmpty(requirementIds)) {
            return;
        }
        Set<String> deleted = new HashSet<>(requirementIds);
        for (int from = 0; from < requirementIds.size(); from += PEGGING_DELETE_BATCH) {
            List<String> batch = requirementIds.subList(from, Math.min(from + PEGGING_DELETE_BATCH,
                    requirementIds.size()));
            for (String field : MrpPegging.REQUIREMENT_REFERENCES) {
                for (GenericValue row : EntityQuery.use(delegator).from(MrpPegging.ENTITY)
                        .where(EntityCondition.makeCondition(field, EntityOperator.IN, batch)).queryList()) {
                    List<String> cleared = MrpPegging.referencesToClear(row, deleted);
                    if (UtilValidate.isNotEmpty(cleared)) {
                        cleared.forEach(clearedField -> row.set(clearedField, null));
                        row.store();
                    }
                }
            }
            EntityCondition ofBatch = EntityCondition.makeCondition("requirementId", EntityOperator.IN, batch);
            delegator.removeByCondition(MrpPegging.CONSTRAINT_ENTITY, ofBatch);
            delegator.removeByCondition(MrpPegging.ENTITY, ofBatch);
        }
    }

    /**
     * Write one mode-stamped {@code MrpEvent} of this run's plan. A failure is reported but does not abort the
     * run: the events are the plan's readable projection, while the {@code Requirement}s are its output.
     */
    private static void recordMrpEvent(Locale locale, Delegator delegator, String mrpId, String productId, Timestamp eventDate,
            String mrpEventTypeId, BigDecimal quantity, String facilityId, String eventName, boolean isLate,
            List<Object> msgResult) {
        if (productId == null || eventDate == null || quantity == null) {
            return;
        }
        try {
            InventoryEventPlannedServices.createOrUpdateMrpEvent(
                    UtilMisc.<String, Object>toMap("mrpId", mrpId, "productId", productId, "eventDate", eventDate,
                            "mrpEventTypeId", mrpEventTypeId),
                    quantity, facilityId, eventName, isLate, MrpServices.MODE_CONSTRAINED, delegator);
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not record " + mrpEventTypeId + " event for " + productId + ": " + e.getMessage(), MODULE);
            msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpConstrainedEventRecordError",
                    UtilMisc.toMap("mrpEventTypeId", mrpEventTypeId, "productId", productId,
                            "errorString", e.getMessage()), locale));
        }
    }

    /**
     * Report, as the classic engine does, that supply was needed for a product this facility does not stock, so
     * none was raised for it here. Dated at the run's start, the report is one row per product however many demands
     * reach it; it carries the facility and mode so the next constrained run clears it with the rest of the plan.
     */
    private static void recordNotStocked(Delegator delegator, String mrpId, String productId, String facilityId,
            Timestamp now) {
        try {
            delegator.createOrStore(delegator.makeValue("MrpEvent", UtilMisc.toMap("mrpId", mrpId,
                    "productId", productId, "eventDate", now, "mrpEventTypeId", "ERROR",
                    "eventName", MrpServices.notStockedMessage(facilityId), "facilityId", facilityId,
                    "mrpModeEnumId", MrpServices.MODE_CONSTRAINED)));
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not report that " + productId + " is not stocked at " + facilityId, MODULE);
        }
    }

    /**
     * Safety-stock demand: for each ProductFacility with a minimum stock, a demand for the <b>gross</b>
     * minimum-stock target. On-hand is netted exactly once during planning (the material ledger consumes it), so
     * this must NOT pre-subtract on-hand — doing so would net on-hand twice and under-produce. When stock already
     * covers the minimum the plan simply makes nothing.
     *
     * <p>Undated: topping a buffer back up has no due date of its own, so it is planned as soon as possible.
     * Every demand in this class is undated, so the dated-first setting has nothing to reorder within it.</p>
     */
    private static void collectSafetyStockDemands(List<GenericValue> productFacilities, List<Demand> demands) {
        for (GenericValue pf : productFacilities) {
            BigDecimal minStock = pf.getBigDecimal("minimumStock");
            if (minStock != null && minStock.compareTo(BigDecimal.ZERO) > 0) {
                demands.add(new Demand(pf.getString("productId"), minStock, null));
            }
        }
    }

    /**
     * Sales-order ship demand: approved sales-order items shipping from this facility, each a demand for its
     * (ship-group less cancelled) quantity due by its ship date. Netting against on-hand happens during
     * planning (the material ledger).
     *
     * <p>A ship group is treated as belonging to this facility when:</p>
     * <ol>
     * <li>{@code OrderItemShipGroup.facilityId} is set to it — an explicit fulfillment facility, which also
     *     covers make-to-order sales that carry no inventory reservation at all; or</li>
     * <li>it names no facility, and its inventory <b>reservation</b> is against stock in this facility
     *     ({@code OrderItemShipGrpInvResAndItem.facilityId}) — the criterion the classic engine uses via
     *     {@code OrderHeaderItemAndShipGroup}, so a normally created and reserved order is planned by both
     *     engines rather than only by the classic one.</li>
     * </ol>
     * A group that names a facility belongs to that facility alone, whatever its reservations say: reserved
     * elsewhere, it would otherwise be planned at two facilities, each raising supply for the same line. Groups
     * matched by both sources are planned once.
     */
    private static void collectSalesOrderDemands(Delegator delegator, String facilityId, List<Demand> demands,
            List<Object> msgResult) {
        try {
            // Resolve the set of ship groups fulfilled from this facility, keyed orderId + shipGroupSeqId so a
            // group seen through both sources is planned exactly once (insertion-ordered for determinism).
            Map<String, String[]> shipGroupKeys = new LinkedHashMap<>();
            for (GenericValue sg : EntityQuery.use(delegator).from("OrderItemShipGroup")
                    .where("facilityId", facilityId).queryList()) {
                String orderId = sg.getString("orderId");
                String shipGroupSeqId = sg.getString("shipGroupSeqId");
                shipGroupKeys.put(orderId + "|" + shipGroupSeqId, new String[] {orderId, shipGroupSeqId});
            }
            for (GenericValue res : EntityQuery.use(delegator).from("OrderItemShipGrpInvResAndItem")
                    .where("facilityId", facilityId).queryList()) {
                String orderId = res.getString("orderId");
                String shipGroupSeqId = res.getString("shipGroupSeqId");
                if (orderId == null || shipGroupSeqId == null) {
                    continue;
                }
                shipGroupKeys.putIfAbsent(orderId + "|" + shipGroupSeqId, new String[] {orderId, shipGroupSeqId});
            }

            for (String[] key : shipGroupKeys.values()) {
                String orderId = key[0];
                GenericValue shipGroup = EntityQuery.use(delegator).from("OrderItemShipGroup")
                        .where("orderId", orderId, "shipGroupSeqId", key[1]).queryOne();
                if (shipGroup == null || !shipsFrom(facilityId, shipGroup.getString("facilityId"))) {
                    continue;
                }
                GenericValue header = EntityQuery.use(delegator).from("OrderHeader")
                        .where("orderId", orderId).cache(true).queryOne();
                if (header == null || !"SALES_ORDER".equals(header.getString("orderTypeId"))) {
                    continue;
                }
                List<GenericValue> assocs = EntityQuery.use(delegator).from("OrderItemShipGroupAssoc")
                        .where("orderId", orderId, "shipGroupSeqId", shipGroup.getString("shipGroupSeqId")).queryList();
                for (GenericValue assoc : assocs) {
                    GenericValue item = EntityQuery.use(delegator).from("OrderItem")
                            .where("orderId", orderId, "orderItemSeqId", assoc.getString("orderItemSeqId")).queryOne();
                    if (item == null || !"ITEM_APPROVED".equals(item.getString("statusId"))) {
                        continue;
                    }
                    String productId = item.getString("productId");
                    BigDecimal quantity = zeroIfNull(assoc.getBigDecimal("quantity"))
                            .subtract(zeroIfNull(assoc.getBigDecimal("cancelQuantity")));
                    if (productId == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
                        continue;
                    }
                    demands.add(new Demand(productId, quantity, salesRequiredByDate(shipGroup, item),
                            "SALES_ORDER_SHIP", orderId + "-" + assoc.getString("orderItemSeqId"),
                            Demand.PRIORITY_SALES_ORDER).withPeggingIdentity(MrpPegging.salesOrderLine(orderId,
                            shipGroup.getString("shipGroupSeqId"), assoc.getString("orderItemSeqId"))));
                }
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: error reading sales demand: " + e.getMessage(), MODULE);
        }
    }

    /**
     * Whether a ship group is this facility's to plan: one naming a facility ships from it alone, while one naming none
     * is planned where it is reserved, which the caller has already matched.
     */
    static boolean shipsFrom(String facilityId, String shipGroupFacilityId) {
        return UtilValidate.isEmpty(shipGroupFacilityId) || shipGroupFacilityId.equals(facilityId);
    }

    /**
     * Net approved purchase orders as firm incoming supply, each dated when it can realistically be on site.
     *
     * <p>Three sources of that date, in descending order of authority:</p>
     * <ol>
     * <li>the ship group's own {@code estimatedDeliveryDate} — someone has committed to a date, so use it;</li>
     * <li>otherwise the supplier's lead time added to the moment the order was <b>approved</b>, since that is
     *     when the clock actually started, not when the order was keyed;</li>
     * <li>otherwise the order date itself: with no supplier terms on file there is nothing to wait on, so the
     *     goods are treated as arriving immediately rather than never.</li>
     * </ol>
     *
     * <p>Only the outstanding quantity is netted — ordered less already received — so a partly-received order
     * contributes just the balance still to come; what has landed is already in the on-hand figure.</p>
     */
    private static void seedPurchaseOrderSupply(Locale locale, Delegator delegator, MrpMaterialLedger material,
            String facilityId, Timestamp now, String mrpId, List<Object> msgResult) {
        try {
            // Scoped to orders actually delivering HERE, the same way the classic engine scopes them: a purchase
            // bound for another warehouse is not this facility's supply. Item-level ITEM_APPROVED rather than the
            // header's status, so a line pulled from an otherwise approved order brings nothing in.
            List<String> facilityContactMechIds = EntityUtil.getFieldListFromEntityList(
                    EntityQuery.use(delegator).from("FacilityContactMech").where("facilityId", facilityId)
                            .filterByDate().queryList(), "contactMechId", true);
            if (UtilValidate.isEmpty(facilityContactMechIds)) {
                return; // nothing is shipped to this facility, so no purchase can be counted as its supply
            }
            for (GenericValue item : EntityQuery.use(delegator)
                    .select("orderId", "orderItemSeqId", "productId", "quantity", "cancelQuantity",
                            "oiEstimatedDeliveryDate", "orderDate")
                    .from("OrderHeaderItemAndShipGroup")
                    .where(EntityCondition.makeCondition("orderTypeId", EntityOperator.EQUALS, "PURCHASE_ORDER"),
                            EntityCondition.makeCondition("oiStatusId", EntityOperator.EQUALS, "ITEM_APPROVED"),
                            EntityCondition.makeCondition("contactMechId", EntityOperator.IN,
                                    facilityContactMechIds))
                    .orderBy("orderDate").queryList()) {
                String productId = item.getString("productId");
                BigDecimal ordered = item.getBigDecimal("quantity");
                if (!isPlannable(productId, ordered)) {
                    continue;
                }
                BigDecimal outstanding = ordered.subtract(zeroIfNull(item.getBigDecimal("cancelQuantity")));
                // Both accepted AND rejected receipts close out the line: a rejected delivery is not coming again
                // under this order, so neither part is still on its way in.
                for (GenericValue receipt : EntityQuery.use(delegator)
                        .select("quantityAccepted", "quantityRejected").from("ShipmentReceipt")
                        .where("orderId", item.getString("orderId"),
                                "orderItemSeqId", item.getString("orderItemSeqId")).queryList()) {
                    outstanding = outstanding.subtract(zeroIfNull(receipt.getBigDecimal("quantityAccepted")))
                            .subtract(zeroIfNull(receipt.getBigDecimal("quantityRejected")));
                }
                if (outstanding.compareTo(BigDecimal.ZERO) <= 0) {
                    continue; // fully received; it is in the on-hand figure already and must not be counted twice
                }
                Timestamp arrival = purchaseArrivalDate(delegator, item, now);
                material.scheduleReceipt(productId, outstanding, arrival);
                recordMrpEvent(locale, delegator, mrpId, productId, arrival, "PUR_ORDER_RECP", outstanding,
                        facilityId, item.getString("orderId") + "-" + item.getString("orderItemSeqId"), false,
                        msgResult);
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: error reading approved purchase orders: " + e.getMessage(), MODULE);
        }
    }

    /**
     * Resolve when an approved purchase-order line can be on site; see {@link #seedPurchaseOrderSupply}.
     *
     * <p>Whatever the source, the answer is never allowed to fall before the run starts. A date already in the
     * past means the goods either arrived — in which case they are in the on-hand figure and this line's
     * outstanding balance is what is still owed — or the order is overdue; either way the earliest the plan can
     * count on them is now, and a receipt dated outside the horizon could not be netted at all.</p>
     */
    private static Timestamp purchaseArrivalDate(Delegator delegator, GenericValue item, Timestamp now)
            throws GenericEntityException {
        return notBeforeHorizonStart(resolvePurchaseArrival(delegator, item, now), now);
    }

    private static Timestamp resolvePurchaseArrival(Delegator delegator, GenericValue item, Timestamp now)
            throws GenericEntityException {
        // A promised date, in the order the classic engine trusts them: the line's own delivery schedule, the
        // order's ("_NA_"), then the line's estimated delivery date.
        for (String orderItemSeqId : UtilMisc.toList(item.getString("orderItemSeqId"), "_NA_")) {
            GenericValue schedule = EntityQuery.use(delegator).from("OrderDeliverySchedule")
                    .where("orderId", item.getString("orderId"), "orderItemSeqId", orderItemSeqId).queryOne();
            if (schedule != null && schedule.getTimestamp("estimatedReadyDate") != null) {
                return schedule.getTimestamp("estimatedReadyDate");
            }
        }
        if (item.getTimestamp("oiEstimatedDeliveryDate") != null) {
            return item.getTimestamp("oiEstimatedDeliveryDate");
        }
        // Nobody has promised a date, so work one out: the supplier's lead time from the moment the order was
        // approved, walked through the SUPPLIER working calendar. The classic engine simply falls back to "now"
        // here, which would have a constrained plan build on parts nobody has committed to delivering.
        Timestamp approvedAt = approvalDate(delegator, item.getString("orderId"), item, now);
        int leadTimeDays = MrpServices.getSupplierProductLeadTimeDays(delegator, item.getString("productId"),
                approvedAt);
        if (leadTimeDays <= 0) {
            return approvedAt; // no supplier terms on file, so there is nothing to wait on
        }
        GenericValue calendar = EntityQuery.use(delegator).from("TechDataCalendar")
                .where("calendarId", "SUPPLIER").cache(true).queryOne();
        Timestamp arrival = (calendar != null)
                ? TechDataServices.addForward(calendar, approvedAt, leadTimeDays * MILLIS_PER_WORK_DAY)
                : UtilDateTime.addDaysToTimestamp(approvedAt, leadTimeDays);
        return arrival != null ? arrival : approvedAt;
    }

    /** Firm supply can never be netted before the plan begins; anything earlier lands at the fence start. */
    private static Timestamp notBeforeHorizonStart(Timestamp arrival, Timestamp horizonStart) {
        return (arrival == null || arrival.before(horizonStart)) ? horizonStart : arrival;
    }

    /** When the order was approved — the moment the supplier's clock started — falling back to its order date. */
    private static Timestamp approvalDate(Delegator delegator, String orderId, GenericValue item, Timestamp now)
            throws GenericEntityException {
        GenericValue approved = EntityQuery.use(delegator).from("OrderStatus")
                .where("orderId", orderId, "statusId", "ORDER_APPROVED")
                .orderBy("-statusDatetime").queryFirst();
        if (approved != null && approved.getTimestamp("statusDatetime") != null) {
            return approved.getTimestamp("statusDatetime");
        }
        return item.getTimestamp("orderDate") != null ? item.getTimestamp("orderDate") : now;
    }

    private static BigDecimal zeroIfNull(BigDecimal value) {
        return value != null ? value : BigDecimal.ZERO;
    }

    /** True when a supply or demand row names a product and a positive quantity, so there is something to plan. */
    private static boolean isPlannable(String productId, BigDecimal quantity) {
        return UtilValidate.isNotEmpty(productId) && quantity != null && quantity.compareTo(BigDecimal.ZERO) > 0;
    }

    /** Approved requirements of one type at the facility that are worth netting, earliest required first. */
    private static List<GenericValue> approvedRequirements(Delegator delegator, String requirementTypeId,
            String facilityId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("Requirement")
                .where("requirementTypeId", requirementTypeId, "statusId", "REQ_APPROVED", "facilityId", facilityId)
                .orderBy("requiredByDate", "requirementId").queryList().stream()
                .filter(requirement -> isPlannable(requirement.getString("productId"),
                        requirement.getBigDecimal("quantity")))
                .collect(Collectors.toList());
    }

    /**
     * Net the output of open production runs as firm supply. The classic engine takes the same quantity —
     * {@code quantityToProduce} less {@code quantityProduced} — but dates it from the header's stored estimate.
     * A constrained run cannot: that estimate ignores the queue in front of the machine. The date used here is
     * where the run's remaining work actually came to rest once stacked into the capacity ledger behind
     * everything already committed, which is the same end-of-booked-work rule a planned requirement is dated by.
     *
     * <p>A run whose work is untrackable — no machine on its tasks, or anchored beyond the fence — has no such
     * moment, so its output is left out rather than credited at a date the plan cannot stand behind.</p>
     */
    private static void recordProductionRunSupply(Locale locale, Delegator delegator, MrpCapacityContext capacity,
            String facilityId, String mrpId, List<Object> msgResult) {
        for (MrpCapacityBuilder.CommittedRun run : capacity.getCommittedRuns()) {
            String productId = run.getProductId();
            if (productId == null) {
                // The run declares no output, yet still consumes capacity and demands its components: warn, so the
                // parts pulled for a run that delivers nothing can be explained.
                Debug.logWarning("executeConstrainedMrp: open run " + run.getWorkEffortId() + " declares no"
                        + " product to deliver (no effective PRUN_PROD_DELIV row), so it contributes component"
                        + " demand and capacity but NO supply. Check that run's product association.", MODULE);
                continue;
            }
            if (run.getRemainingQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                continue; // already fully produced; its output is in the on-hand figure
            }
            Timestamp completion = capacity.committedRunCompletion(run);
            if (completion == null) {
                // Only a run whose machine work cannot be placed inside the fence, because its components cannot
                // arrive in the window. A run whose steps are all finished still delivers, dated from its header.
                if (Debug.verboseOn()) {
                    Debug.logVerbose("executeConstrainedMrp: open run " + run.getWorkEffortId() + " cannot place its"
                            + " remaining machine work inside the planning window, so its output is not netted as"
                            + " supply", MODULE);
                }
                continue;
            }
            if (Debug.verboseOn()) {
                // A run already turning is reported by when it REALLY began; the date the plan is built on stays
                // the clamped estimate, since nothing can be scheduled into the past.
                String startedAt = run.getActualStartDate() != null
                        ? " (running since " + run.getActualStartDate() + ")"
                        : " (estimated start " + run.getEstimatedStartDate() + ")";
                Debug.logVerbose("executeConstrainedMrp: open run " + run.getWorkEffortId() + " delivers "
                        + run.getRemainingQuantity() + " of " + productId + " from " + completion + startedAt, MODULE);
            }
            recordMrpEvent(locale, delegator, mrpId, productId, completion, "MANUF_ORDER_RECP",
                    run.getRemainingQuantity(), facilityId, run.getWorkEffortId(), false, msgResult);
        }
    }

    /**
     * What open production runs will consume, as demand. A run already on the floor has first call on its
     * components, so this ranks just below sales orders in {@link Demand#PRIORITY_PRODUCTION_RUN} — planning around it would
     * otherwise hand its parts to a demand that merely happens to be dated earlier.
     *
     * <p>Only the <b>unissued</b> remainder counts: what has already been issued to the run has left inventory
     * and must not be claimed twice. That is the same {@code estimatedQuantity} less
     * {@code WorkEffortAndInventoryAssign} arithmetic the classic engine uses for {@code MANUF_ORDER_REQ}. The
     * demand is due when the run is due to start, since that is when the parts have to be there; a run with no
     * estimated start is undated, and the planning rule decides where it sits among the dated ones.</p>
     */
    private static void collectProductionRunComponentDemands(MrpCapacityContext capacity, List<Demand> demands) {
        for (MrpCapacityBuilder.CommittedRun run : capacity.getCommittedRuns()) {
            Timestamp neededBy = run.getEstimatedStartDate();
            for (Map.Entry<String, BigDecimal> need : run.getComponentNeeds().entrySet()) {
                demands.add(new Demand(need.getKey(), need.getValue(), neededBy, "MANUF_ORDER_REQ",
                        run.getWorkEffortId(), Demand.PRIORITY_PRODUCTION_RUN)
                        .withPeggingIdentity(MrpPegging.productionRun(run.getWorkEffortId())));
            }
        }
    }

    /** How many demands of one priority class the run collected, for the per-class breakdown in the log. */
    private static long countOfClass(List<Demand> demands, int priorityClass) {
        return demands.stream().filter(d -> d.getPriorityClass() == priorityClass).count();
    }

    /**
     * Take out the demand of every type the rule does not plan, and tell the planner, type by type, how many demands
     * that left unplanned.
     *
     * <p>Leaving a type out of a rule's ladder is how a planner keeps that kind of demand away from the facilities
     * the rule plans, so it is honoured rather than served at some default place. It is reported, not only logged:
     * a type left out by mistake would otherwise be work missing from the plan with nobody told.</p>
     */
    private static void leaveDemandTypesTheRuleDoesNotPlan(Delegator delegator, Locale locale,
            MrpDemandPriority ladder, String mrpRuleId, String facilityId, List<Demand> demands, List<Object> msgResult) {
        for (Map.Entry<String, Integer> unplanned : ladder.removeUnplanned(demands).entrySet()) {
            msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleDemandTypeNotPlanned",
                    UtilMisc.toMap("mrpRuleId", mrpRuleId, "demandType", unplanned.getKey(),
                            "demandTypeName", MrpDemandPriority.nameOf(delegator, unplanned.getKey(), locale),
                            "count", unplanned.getValue(), "facilityId", facilityId), locale));
        }
    }

    /**
     * Take out the dated demand due after the horizon, and say how much was left out.
     *
     * <p>The horizon is how far ahead the run plans. Inside it, a demand due later could only be made early or
     * reported short, and neither is what the horizon was set for; the next run, its window moved on, plans it.
     * Undated demand has no due date to compare, so it always stays, and the planning rule decides its place among
     * the dated.</p>
     */
    private static void leaveDemandBeyondTheHorizon(Locale locale, List<Demand> demands, Timestamp horizonEnd,
            List<Object> msgResult) {
        int leftOut = 0;
        Timestamp earliestDue = null;
        for (Iterator<Demand> it = demands.iterator(); it.hasNext();) {
            Timestamp due = it.next().getRequiredByDate();
            if (due != null && due.after(horizonEnd)) {
                it.remove();
                leftOut++;
                earliestDue = (earliestDue == null || due.before(earliestDue)) ? due : earliestDue;
            }
        }
        if (leftOut > 0) {
            msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpConstrainedDemandBeyondHorizon",
                    UtilMisc.toMap("count", leftOut, "horizonEnd", horizonEnd, "earliestDue", earliestDue), locale));
        }
    }

    /** The level that bound a short demand and why, in the planner's language. */
    private static String boundBy(DemandPlan plan, Locale locale) {
        if (plan.getBindingReason() == null) {
            return plan.getBindingProductId();
        }
        return UtilProperties.getMessage(RESOURCE, BOUND_BY_LABELS.get(plan.getBindingReason()),
                UtilMisc.toMap("productId", plan.getBindingProductId()), locale);
    }

    /**
     * Approved purchase requirements: material already committed to be bought, netted rather than re-ordered.
     *
     * <p>Approving a requirement is what firms it — the regenerative delete only removes {@code REQ_PROPOSED}
     * rows — so an approved purchase requirement survives every later run, and without reading it back the plan
     * would raise a second requisition for material a buyer has already committed to.</p>
     *
     * <p>Dated at the requirement's own required-by date, clamped to the run start exactly as approved purchase
     * orders are: supply cannot be netted before the plan begins, and a date already past means the goods are
     * overdue rather than unavailable.</p>
     */
    private static void seedProductRequirementSupply(Locale locale, Delegator delegator,
            MrpMaterialLedger material, String facilityId, Timestamp now, String mrpId, List<Object> msgResult) {
        try {
            for (GenericValue requirement : approvedRequirements(delegator, "PRODUCT_REQUIREMENT", facilityId)) {
                String productId = requirement.getString("productId");
                BigDecimal quantity = requirement.getBigDecimal("quantity");
                Timestamp arrival = notBeforeHorizonStart(requirement.getTimestamp("requiredByDate"), now);
                material.scheduleReceipt(productId, quantity, arrival);
                recordMrpEvent(locale, delegator, mrpId, productId, arrival, "PROD_REQ_RECP", quantity,
                        facilityId, requirement.getString("requirementId"), false, msgResult);
                if (Debug.verboseOn()) {
                    Debug.logVerbose("executeConstrainedMrp: approved purchase requirement "
                            + requirement.getString("requirementId") + " brings " + quantity + " of " + productId
                            + " from " + arrival, MODULE);
                }
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: error reading approved purchase requirements: " + e.getMessage(),
                    MODULE);
        }
    }

    /**
     * Approved internal (manufacturing) requirements: firm supply the plan must net against rather than re-plan.
     *
     * <p>Approving a requirement is what firms it — the regenerative delete only removes {@code REQ_PROPOSED}
     * rows, so an approved one survives every later run. The classic engine reads approved
     * {@code PRODUCT_REQUIREMENT}s back as supply but ignores approved {@code INTERNAL_REQUIREMENT}s entirely;
     * without this an approved production run requirement would be invisible and its output planned twice.</p>
     *
     * <p>Each is booked into the capacity ledger before any proposal is sized, because the decision to make it has
     * already been taken and its machines are committed. Its completion comes from that placement — routing cycle
     * time against the machine calendar and the load already committed — so it means the same thing as a planned
     * requirement's required-by date, and the output is netted only from the moment it genuinely exists.</p>
     *
     * @return the approved requirements that were booked, so their components can be raised as demand
     */
    private static List<GenericValue> seedInternalRequirementSupply(Locale locale, Delegator delegator,
            MrpConstrainedPlanner planner, MrpMaterialLedger material, String facilityId, Timestamp now,
            String mrpId, List<Object> msgResult) {
        List<GenericValue> booked = new LinkedList<>();
        try {
            for (GenericValue requirement : approvedRequirements(delegator, "INTERNAL_REQUIREMENT", facilityId)) {
                String productId = requirement.getString("productId");
                BigDecimal quantity = requirement.getBigDecimal("quantity");
                Timestamp requiredBy = requirement.getTimestamp("requiredByDate") != null
                        ? requirement.getTimestamp("requiredByDate") : now;
                Timestamp completion = planner.bookApprovedProductionRunRequirement(productId, quantity, requiredBy);
                if (completion == null) {
                    // No routing or no tracked machine, so there is no placement to date it from. Treated as
                    // available when it was wanted rather than dropped: the decision to make it still stands.
                    completion = requiredBy;
                }
                material.scheduleReceipt(productId, quantity, completion);
                recordMrpEvent(locale, delegator, mrpId, productId, completion, "INTERNAL_REQ_RECP", quantity,
                        facilityId, requirement.getString("requirementId"), false, msgResult);
                if (Debug.verboseOn()) {
                    Debug.logVerbose("executeConstrainedMrp: approved internal requirement "
                            + requirement.getString("requirementId") + " delivers " + quantity + " of " + productId
                            + " from " + completion, MODULE);
                }
                booked.add(requirement);
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: error reading approved internal requirements: " + e.getMessage(),
                    MODULE);
        }
        return booked;
    }

    /**
     * What approved internal requirements will consume, as demand.
     *
     * <p>Ranked below sales orders and open production runs but above below-minimum replenishment: the order is
     * released to be made, so it has a stronger claim on parts than rebuilding a buffer, but a weaker one than
     * work already on the floor. Due when the order itself is due, so its parts are wanted when it needs them; an
     * order with no required-by date is undated, and the planning rule decides where it sits among the dated
     * ones.</p>
     */
    private static void collectInternalRequirementComponentDemands(MrpConstrainedPlanner planner,
            List<GenericValue> approved, List<Demand> demands) {
        for (GenericValue requirement : approved) {
            Timestamp neededBy = requirement.getTimestamp("requiredByDate");
            Map<String, BigDecimal> components = planner.approvedProductionRunRequirementComponents(
                    requirement.getString("productId"), requirement.getBigDecimal("quantity"));
            for (Map.Entry<String, BigDecimal> need : components.entrySet()) {
                demands.add(new Demand(need.getKey(), need.getValue(), neededBy, "INTERNAL_REQ_REQ",
                        requirement.getString("requirementId"), Demand.PRIORITY_INTERNAL_REQUIREMENT)
                        .withPeggingIdentity(MrpPegging.fromRequirement(requirement.getString("requirementId"))));
            }
        }
    }

    /**
     * Unconsumed sales-forecast demand, harvested exactly as the classic engine does: every {@code SalesForecast}
     * of the facility's owning organisation whose {@code CustomTimePeriod} has not already expired, one demand per
     * {@code SalesForecastDetail} line, due at the period's start - or undated when the period has none.
     *
     * <p>Planned in the last priority class, so a forecast never takes material or machine time from committed
     * demand or from rebuilding the buffer — it consumes only what those leave behind.</p>
     */
    private static void collectSalesForecastDemands(Delegator delegator, String facilityId, Timestamp now,
            List<Demand> demands) {
        try {
            GenericValue facility = EntityQuery.use(delegator).from("Facility")
                    .where("facilityId", facilityId).cache(true).queryOne();
            if (facility == null || facility.getString("ownerPartyId") == null) {
                return; // no owning organisation, so no forecast to read
            }
            for (GenericValue forecast : EntityQuery.use(delegator).from("SalesForecast")
                    .where("organizationPartyId", facility.getString("ownerPartyId")).queryList()) {
                GenericValue period = EntityQuery.use(delegator).from("CustomTimePeriod")
                        .where("customTimePeriodId", forecast.getString("customTimePeriodId")).cache(true).queryOne();
                if (period == null) {
                    continue;
                }
                Timestamp thruDate = period.getTimestamp("thruDate");
                if (thruDate != null && thruDate.before(now)) {
                    continue; // the period is over; its forecast can no longer be consumed
                }
                Timestamp dueDate = period.getTimestamp("fromDate");
                for (GenericValue detail : EntityQuery.use(delegator).from("SalesForecastDetail")
                        .where("salesForecastId", forecast.getString("salesForecastId")).queryList()) {
                    String productId = detail.getString("productId");
                    BigDecimal quantity = detail.getBigDecimal("quantity");
                    if (!isPlannable(productId, quantity)) {
                        continue;
                    }
                    demands.add(new Demand(productId, quantity, dueDate, "SALES_FORECAST",
                            detail.getString("salesForecastDetailId"), Demand.PRIORITY_FORECAST)
                            .withPeggingIdentity(MrpPegging.salesForecastLine(detail.getString("salesForecastId"),
                                    detail.getString("salesForecastDetailId"))));
                }
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: error reading forecast demand: " + e.getMessage(), MODULE);
        }
    }

    /**
     * Ship-date resolution for a sales-order line, in the order classic MRP considers them, or null when the line
     * carries none of the five.
     *
     * <p>Null rather than a substitute date: an undated line is undated, and the planning rule decides where it
     * sits among the dated lines of its class. Substituting the run's own moment would put every undated line
     * ahead of every future-dated one and leave that rule nothing to decide.</p>
     */
    private static Timestamp salesRequiredByDate(GenericValue shipGroup, GenericValue item) {
        return Stream.of(shipGroup.getTimestamp("shipByDate"), shipGroup.getTimestamp("shipAfterDate"),
                item.getTimestamp("shipBeforeDate"), item.getTimestamp("shipAfterDate"),
                item.getTimestamp("estimatedDeliveryDate")).filter(Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * Persist a demand's supply plan as mode-stamped requirements, each mirrored by a mode-stamped
     * {@code MrpEvent} receipt (proposed manufacturing or purchase order) so the plan is visible through the
     * standard MRP event views. Returns the count of requirements created.
     *
     * <p>How each demand fared is recorded on the pegging rather than on the requirements, since one requirement
     * can serve demands that fared differently: each requirement raised gets one {@code RequirementPegging} row per
     * demand of the plan ({@code members}), carrying that demand's share, its own need date, whether the level is
     * late or short for it, and every constraint met at the level. The rows are added to {@code pegging}, which the
     * run writes once the facility is planned.</p>
     *
     * @param members the demands the plan was made for, in the order the plan's shares count them
     * @param planningSequenceNum the place of the plan in the order the run plans its demands
     * @param pegging the pegging rows of the run so far, added to here
     */
    private static int persist(Locale locale, Delegator delegator, LocalDispatcher dispatcher, GenericValue userLogin, String facilityId,
            Timestamp requiredByDate, DemandPlan plan, List<Demand> members, long planningSequenceNum,
            List<GenericValue> pegging, String mrpId, String mrpRuleId, String facilityGroupId, Timestamp now,
            Set<String> stocked, List<Object> msgResult, PhaseTimer timer) {
        int count = 0;
        Map<String, String> requirementIdByProduct = new HashMap<>();
        for (SupplyOrder so : plan.getSupplyOrders()) {
            // Write a requirement whenever this level HAS a requirement, even if the fence means none of it can be
            // covered this run: that row is the shortage exception (quantity = requirement, unmetQuantity = all of
            // it). Judging by the schedulable quantity instead would silently drop the exception.
            BigDecimal orderQuantity = so.getRequirementQuantity() != null ? so.getRequirementQuantity()
                    : so.getQuantity();
            if (orderQuantity == null || orderQuantity.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            // As in the classic engine, a level this facility does not stock is still planned - the level above
            // needs it - but raises no requirement here, and is reported. Its receipt below is left unnamed.
            String requirementId = null;
            if (stocked.contains(so.getProductId())) {
                timer.mark(PhaseTimer.PERSIST);
                requirementId = createRequirement(locale, dispatcher, userLogin, facilityId, requiredByDate, so,
                        mrpRuleId, facilityGroupId);
                timer.mark(PhaseTimer.REQUIREMENTS);
            } else {
                recordNotStocked(delegator, mrpId, so.getProductId(), facilityId, now);
            }
            if (requirementId != null) {
                count++;
                requirementIdByProduct.put(so.getProductId(), requirementId);
            }
            // Supply receipt: positive quantity, dated when the supply actually lands under this plan (the same
            // date the requirement carries, so the event view and the requirement agree), and flagged late when
            // the finite schedule had to start it in the past (classic MRP's lateness rule). A level that can
            // produce nothing inside the fence receives nothing, so it gets no receipt event.
            if (so.getQuantity() == null || so.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            Timestamp startDate = so.getStartDate();
            // The units that actually land, dated when they land - which for a partly-short run is earlier than
            // the requirement's own date, since that carries the whole order through to its finish.
            Timestamp receiptDate = so.getReceiptDate() != null ? so.getReceiptDate() : requiredByDate;
            boolean late = startDate != null && startDate.compareTo(now) < 0;
            String eventName = (requirementId != null)
                    ? "*" + requirementId + " (" + startDate + ")*" : null;
            recordMrpEvent(locale, delegator, mrpId, so.getProductId(), receiptDate,
                    so.isManufactured() ? "PROP_MANUF_O_RECP" : "PROP_PUR_O_RECP",
                    so.getQuantity(), facilityId, eventName, late, msgResult);
        }
        // Demand side: what each level of this plan takes from its components, so the event trail reconciles -
        // on hand, less what parent production consumes, plus the proposed receipts above. Recorded as
        // MRP_REQUIREMENT with a negative quantity, the same type and sign the classic engine uses for
        // dependent demand, and named with the parent that consumes it.
        for (MrpConstrainedPlanner.ComponentNeed need : plan.getComponentNeeds()) {
            if (need.getQuantity() == null || need.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            recordMrpEvent(locale, delegator, mrpId, need.getProductId(), need.getNeededByDate(), "MRP_REQUIREMENT",
                    need.getQuantity().negate(), facilityId, "*" + need.getParentProductId() + "*", false,
                    msgResult);
        }
        for (MrpPegging.PegRow row : MrpPegging.rowsFor(plan, members, requirementIdByProduct, mrpId,
                planningSequenceNum)) {
            pegging.add(delegator.makeValue(MrpPegging.ENTITY, row.fields()));
            for (Map<String, Object> constraint : row.constraints()) {
                pegging.add(delegator.makeValue(MrpPegging.CONSTRAINT_ENTITY, constraint));
            }
        }
        return count;
    }

    /**
     * Writes the pegging of the requirements a run proposed, each row followed by its constraint rows, in one pass
     * once the facility is planned: the rows are made as each demand is persisted and inserted together here, so
     * planning a demand costs no round trip for them.
     */
    private static void writePegging(Delegator delegator, List<GenericValue> pegging) throws GenericEntityException {
        for (GenericValue row : pegging) {
            delegator.create(row);
        }
    }

    private static String createRequirement(Locale locale, LocalDispatcher dispatcher, GenericValue userLogin,
            String facilityId, Timestamp requiredByDate, SupplyOrder so, String mrpRuleId, String facilityGroupId) {
        // The run is already permitted: its requirements are written by the system user, as stock MRP's are.
        Map<String, Object> params = UtilMisc.toMap("userLogin",
                MrpRequirementServices.systemUserLogin(dispatcher.getDelegator()));
        params.put("productId", so.getProductId());
        params.put("facilityId", facilityId);
        // A draft in a group run, until the run has planned every member and publishes the whole plan.
        params.put("statusId", MrpDraftPlan.proposalStatus(facilityGroupId));
        params.put("requirementTypeId", so.isManufactured() ? "INTERNAL_REQUIREMENT" : "PRODUCT_REQUIREMENT");
        // The order quantity is this level's NET requirement (demand less on-hand), as classic MRP nets before
        // proposing an order, raised to the lot it is made or bought in. Capacity never shrinks it - it raises an
        // exception on the pegging instead. Storing only the producible amount would hide the size of the true
        // requirement.
        params.put("quantity", so.getRequirementQuantity() != null ? so.getRequirementQuantity() : so.getQuantity());
        // requiredByDate carries the CONSTRAINED plan's answer - when this supply can actually be available -
        // so a delayed order shows its delayed date. When each demand it serves needed it, and whether it is late
        // for that demand, is on its pegging.
        params.put("requiredByDate", so.getAvailableDate() != null ? so.getAvailableDate() : requiredByDate);
        if (so.getStartDate() != null) {
            params.put("requirementStartDate", so.getStartDate());
        }
        params.put("description", UtilProperties.getMessage(RESOURCE,
                "ManufacturingMrpConstrainedRequirementDescription", locale));
        // Everything below goes in on the one create, rather than being read back and stored a second time: the
        // service takes every non-key Requirement field, its hooks see the same values, and a run writing thousands
        // of requirements saves two round trips on each.
        // Mode goes on every constrained requirement (mode-scoped re-initialization depends on it).
        params.put("mrpModeEnumId", MrpServices.MODE_CONSTRAINED);
        // So is the rule it was planned under: an approved requirement outlives the run header that recorded it, and
        // with the rule's dated settings and this row's creation time it can still be read against exactly the
        // settings that produced it.
        params.put("mrpRuleId", mrpRuleId);
        // And the group run it was proposed in, when there was one, so a group run's requirements are found together
        // whichever member they were planned for.
        params.put("facilityGroupId", facilityGroupId);

        try {
            Map<String, Object> out = dispatcher.runSync("createMrpRequirement", params);
            if (ServiceUtil.isError(out)) {
                Debug.logError("createMrpRequirement failed: " + ServiceUtil.getErrorMessage(out), MODULE);
                return null;
            }
            return (String) out.get("requirementId");
        } catch (GenericServiceException e) {
            Debug.logError(e, "Error creating constrained requirement for " + so.getProductId() + ": " + e.getMessage(), MODULE);
            return null;
        }
    }

    /**
     * On-hand quantity per product for the whole facility, read in ONE pass.
     *
     * <p>Equivalent to calling {@code getInventoryAvailableByFacility} per stocked product: with only a product and
     * a facility supplied that service is a plain sum of the matching {@code InventoryItem} rows, with no status,
     * ownership or serialised filtering to reproduce, so summing the rows directly is exact. One query matters
     * because this is the only seeding step that grows with the ENTIRE stocked catalogue rather than with the work
     * in flight.</p>
     *
     * <p>Only {@code quantityOnHandTotal} is used, exactly as the classic engine does: MRP nets against what is
     * physically there and accounts for commitments through demand, not by removing reservations from stock.</p>
     *
     * @return quantity on hand by productId; a product with no inventory row is simply absent
     */
    private static Map<String, BigDecimal> onHandForFacility(Delegator delegator, String facilityId) {
        Map<String, BigDecimal> onHand = new HashMap<>();
        try (EntityListIterator items = EntityQuery.use(delegator).from("InventoryItem")
                .where("facilityId", facilityId)
                .select("productId", "quantityOnHandTotal")
                .queryIterator()) {
            // Streamed rather than listed: a large facility can hold far more inventory rows than products, and
            // only the running total per product is kept.
            GenericValue item;
            while ((item = items.next()) != null) {
                String productId = item.getString("productId");
                BigDecimal quantity = item.getBigDecimal("quantityOnHandTotal");
                if (UtilValidate.isEmpty(productId) || quantity == null) {
                    continue;
                }
                onHand.merge(productId, quantity, BigDecimal::add);
            }
        } catch (GenericEntityException e) {
            // Reported, never fatal: an unreadable inventory table leaves every product at zero, which over-plans
            // rather than under-plans, and the warning says why the plan looks like that.
            Debug.logWarning("Constrained MRP: could not read inventory for facility " + facilityId + ": "
                    + e.getMessage() + " - planning as though nothing is on hand", MODULE);
        }
        return onHand;
    }

    /**
     * Demand priority: priority class first, in the order a planning rule asks for, then dated before undated,
     * then earliest required-by date, ties broken by productId for a total, deterministic order. Contended
     * material and capacity go to the most urgent demand.
     *
     * <p>A null ladder means the engine's own order. Only the ORDER comes from the rule; which class a demand
     * belongs to is still the engine's decision, so nothing has to change where demands are collected.</p>
     */
    public static Comparator<Demand> byPriority(MrpDemandPriority ladder) {
        boolean datedFirst = ladder == null || ladder.isDatedFirst();
        return Comparator.comparingInt((Demand demand) -> ladder == null ? demand.getPriorityClass()
                        : ladder.rankOf(demand.getPriorityClass()))
                // Dated against undated, INSIDE the rank the key above already fixed - one class, or the classes
                // a rule ranks equally, whose demands then queue together by date. Placing it here rather than
                // before the rank is what makes "this never crosses a rank" a property of the sort rather than a
                // rule someone has to remember. A demand is undated when it carries no required-by date at all;
                // there is no separate category for it.
                .thenComparingInt(demand -> {
                    boolean undated = demand.getRequiredByDate() == null;
                    return undated == datedFirst ? 1 : 0;
                })
                .thenComparing(Demand::getRequiredByDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Demand::getProductId);
    }

    /**
     * One end-item demand to plan, with the class that decides which demand wins contended material and
     * capacity before dates are even compared.
     *
     * <p>Priority and date are deliberately separate inputs. Ranking on date alone makes the policy accidental:
     * where undated below-minimum replenishment or a forecast falls against the order book would then depend on
     * how the data happens to be dated, rather than on which kind of demand should win.</p>
     */
    public static final class Demand {
        // Spaced, so a demand class a later feature inserts can take 40 without renumbering the others; with no
        // rule they are the order demand is served in. A rule names a class by its demand type, the MrpEventType
        // its demand is recorded as (MrpDemandPriority), never by these values, which are never persisted.
        /** Approved sales orders — a customer is waiting, so they outrank everything. */
        public static final int PRIORITY_SALES_ORDER = 10;
        /** Components an open production run will consume: work already on the floor has first call on parts. */
        public static final int PRIORITY_PRODUCTION_RUN = 20;
        /** Components an approved internal requirement will consume: released to make, but not yet started. */
        public static final int PRIORITY_INTERNAL_REQUIREMENT = 30;
        /** Below-minimum replenishment: the buffer is rebuilt from what committed demand leaves behind. */
        public static final int PRIORITY_SAFETY_STOCK = 50;
        /** Unconsumed sales forecast: planned last, since nothing has committed to it yet. */
        public static final int PRIORITY_FORECAST = 60;

        private final String productId;
        private final BigDecimal quantity;
        private final Timestamp requiredByDate;
        private final String mrpEventTypeId;
        private final String eventName;
        private final int priorityClass;
        /** Which demand this is, as its pegging names it: the order line, run, requirement or forecast line. */
        private Map<String, Object> peggingIdentity = new HashMap<>();

        public Demand(String productId, BigDecimal quantity, Timestamp requiredByDate) {
            this(productId, quantity, requiredByDate, "REQUIRED_MRP", null, PRIORITY_SAFETY_STOCK);
        }

        /**
         * @param mrpEventTypeId the demand's MRP event type ({@code SALES_ORDER_SHIP} for sales-order ship
         *        demand, {@code MANUF_ORDER_REQ} for open production run components, {@code INTERNAL_REQ_REQ}
         *        for approved internal requirement components, {@code REQUIRED_MRP} for below-minimum
         *        replenishment, {@code SALES_FORECAST} for forecast) — used when the run records its demand side
         *        as {@code MrpEvent}s
         * @param eventName optional human-readable origin (e.g. {@code orderId-orderItemSeqId})
         * @param priorityClass one of the {@code PRIORITY_*} constants; lower plans first
         */
        public Demand(String productId, BigDecimal quantity, Timestamp requiredByDate, String mrpEventTypeId,
                String eventName, int priorityClass) {
            this.productId = productId;
            this.quantity = quantity;
            this.requiredByDate = requiredByDate;
            this.mrpEventTypeId = mrpEventTypeId;
            this.eventName = eventName;
            this.priorityClass = priorityClass;
        }

        /** Which class of demand this is; lower plans first, dates breaking ties inside a class. */
        public int getPriorityClass() {
            return priorityClass;
        }

        public String getProductId() {
            return productId;
        }

        public BigDecimal getQuantity() {
            return quantity;
        }

        public Timestamp getRequiredByDate() {
            return requiredByDate;
        }

        public String getMrpEventTypeId() {
            return mrpEventTypeId;
        }

        public String getEventName() {
            return eventName;
        }

        /**
         * Names the demand on the pegging of the requirements planned for it, with the identity
         * {@link MrpPegging} builds for its type; minimum stock needs none.
         *
         * @return this demand
         */
        public Demand withPeggingIdentity(Map<String, Object> identity) {
            this.peggingIdentity = identity;
            return this;
        }

        /** The fields that name this demand on a {@code RequirementPegging} row; empty for minimum stock. */
        public Map<String, Object> getPeggingIdentity() {
            return peggingIdentity;
        }
    }
}
