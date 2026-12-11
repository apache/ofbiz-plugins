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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
    /** How many transfer requirements' pegging is read per statement, for the same reason. */
    private static final int PEGGING_READ_BATCH = 500;
    /** One working day, the unit OFBiz measures supplier lead times in. */
    private static final long MILLIS_PER_WORK_DAY = 8L * 60L * 60L * 1000L;
    /** How far apart two quantities may be and still be the same: well above a double's rounding, below any unit. */
    private static final BigDecimal QUANTITY_TOLERANCE = new BigDecimal("0.000001");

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
        MrpTransferNetwork transferNetwork = (MrpTransferNetwork) context.get("transferNetwork");
        Map<String, String> runMemberRuleIds = UtilGenerics.cast(context.get("runMemberRuleIds"));
        // The Facility Group whose run this member is planned for, put on every requirement it proposes.
        String runFacilityGroupId = (String) context.get("runFacilityGroupId");
        // The batch of that run: the member's plan is a draft of it until the whole group is planned.
        String mrpBatchId = (String) context.get("mrpBatchId");
        // A simulation (Scenario Planning): its requirements are simulated and replace only an earlier simulation.
        boolean simulation = "Y".equals(context.get("isSimulation"));
        List<Object> msgResult = new LinkedList<>();
        // The gaps found on approved transfer requirements, which a member of a group run leaves to the run to write.
        List<Map<String, Object>> approvedTransferGaps = new LinkedList<>();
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

        // A condition that must stop the run rather than let it write a wrong plan (a facility with two levels, two
        // facilities' events on one key) surfaces as a MrpRunFailure from anywhere below, and ends the run here
        // as the service's error, in the caller's language.
        try {
            // Demand aggregation (OFBIZ-13788), as the rule stands at the run's start. A value or a number of periods
            // the engine cannot use stops the run here, before anything is wiped, so the previous plan stays; in a
            // Facility Group run the member's failure fails the whole cycle.
            MrpDemandBatches.Aggregation aggregation = aggregationInForce(delegator,
                    MrpRuleInForce.SETTING_DEMAND_AGGREGATION, facilityId, activeRuleId, now);
            // Requirement aggregation (OFBIZ-13832), read and refused the same way, independent of the demands'.
            MrpDemandBatches.Aggregation requirementAggregation = aggregationInForce(delegator,
                    MrpRuleInForce.SETTING_REQUIREMENT_AGGREGATION, facilityId, activeRuleId, now);
            // 0. Regenerative, mode-scoped re-initialization: this run replaces the previous Constrained plan for
            // this facility and leaves any Unconstrained plan of record alone. Runs before anything is written so a
            // repeated run refreshes rather than accumulates. A member of a group run clears nothing: the previous
            // plan stays the plan of record until the whole group is planned, and the group run replaces it then.
            // Nothing here reads it - the run reads approved requirements, its own events and this run's drafts.
            String mrpId = delegator.getNextSeqId("MrpEvent");
            if (UtilValidate.isEmpty(mrpBatchId)) {
                Map<String, Object> cleared = reInitializeConstrainedPlan(delegator, facilityId, activeRuleId,
                        simulation, locale);
                if (ServiceUtil.isError(cleared)) {
                    return cleared;
                }
                msgResult.addAll(UtilGenerics.cast(cleared.get("msgResult")));
            }
            try {
                MrpRunHeader.write(delegator, mrpId, MrpServices.MODE_CONSTRAINED, facilityId, rule,
                        (String) context.get("mrpName"), horizonDays, (Integer) context.get("defaultYearsOffset"), now,
                        runFacilityGroupId, mrpBatchId, simulation);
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
            // Each product's own minimum, which a residual planned here leaves in place while this facility's rule
            // keeps it (design 7.22).
            Map<String, BigDecimal> minimumByProduct = new HashMap<>();
            for (GenericValue pf : productFacilities) {
                String productId = pf.getString("productId");
                stocked.add(productId);
                if (pf.getBigDecimal("minimumStock") != null && pf.getBigDecimal("minimumStock").signum() > 0) {
                    minimumByProduct.put(productId, pf.getBigDecimal("minimumStock"));
                }
                BigDecimal qoh = onHandByProduct.getOrDefault(productId, BigDecimal.ZERO);
                material.register(productId, qoh);
                // Record the starting balance the plan nets against, as classic MRP does.
                if (qoh.compareTo(BigDecimal.ZERO) != 0) {
                    recordMrpEvent(locale, delegator, mrpId, productId, now, "INITIAL_QOH", qoh, facilityId, null, false, msgResult);
                }
            }

            // Transfer planning (OFBIZ-7356). The network is always resolved: approved and in-flight transfers are
            // counted by every run (design 5.2) and need the pairs' transit. Proposing is the destination rule's call.
            MrpTransferSettings transferSettings = new MrpTransferSettings(delegator, now, runMemberRuleIds);
            MrpTransferNetwork network;
            try {
                network = transferNetwork != null ? transferNetwork
                        : MrpTransferNetwork.forFacility(delegator, now, facilityId);
            } catch (GenericEntityException e) {
                Debug.logError(e, "executeConstrainedMrp: could not read the transfer lanes for " + facilityId, MODULE);
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                        "ManufacturingMrpTransferNetworkNotReadable",
                        UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
            }

            // 1b. Approved purchase orders: firm supply already bought, each dated when it can be on site. Netted
            // before anything else so the run never re-buys what is already ordered - and so the production runs
            // placed next can be floored on parts that are still with the supplier.
            seedPurchaseOrderSupply(locale, delegator, material, facilityId, now, mrpId, msgResult);

            // Approved purchase requirements: a buyer has committed to these, so they are supply too, as the classic
            // engine's PROD_REQ_RECP; otherwise the run would raise a second requisition for the same need.
            seedProductRequirementSupply(locale, delegator, material, facilityId, now, mrpId, msgResult);
            // Transfers already agreed or already moving, at whichever end this facility is (design 10).
            seedTransferRequirementSupply(locale, delegator, material, facilityId, now, mrpId, msgResult);
            seedInventoryTransfers(locale, delegator, material, network, facilityId, now, mrpId, msgResult);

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
            // Routing tasks run on their alternate resources only where this facility's rule says so; the
            // resources a task needs together with its machine are held either way.
            planner.useAlternateResources(MrpRuleInForce.flagIsSet(delegator, activeRuleId,
                    MrpRuleInForce.SETTING_USE_ALT_RES, false, now), now);
            // The purchase and transfer requirements the facility proposes, merged while it plans (OFBIZ-13832).
            MrpRequirementMerges merges = null;
            if (requirementAggregation.merges()) {
                merges = new MrpRequirementMerges(bucketsFor(delegator, facilityId, requirementAggregation, now,
                        capacity));
                planner.setRequirementMerges(merges, stocked);
            }

            // The legs of a transfer out of a source, read lazily: the search walks them at a destination, and this
            // facility walks its own when it plans a transfer requirement it is the source of.
            MrpShippingLegs shippingLegs = new MrpShippingLegs(delegator, now, planner::daysToShipCalendar);
            // Proposing transfers is the destination rule's call; the search needs the horizon, so it is built here.
            MrpTransferSearch transferSearch = null;
            if (transferSettings.generates(activeRuleId)) {
                // The planner's bill of materials and routing estimates tell the search which source can make a
                // residual from its own spare (decision 2026-10-09, item 11).
                transferSearch = new MrpTransferSearch(facilityId, network,
                        new MrpSourcePosition(delegator, now, capacity.getHorizonEndDate(), transferSettings,
                                network, planner.making(), mrpBatchId), shippingLegs, now,
                        capacity.getHorizonEndDate(), transferSettings.residualToSource(activeRuleId),
                        planner.making());
                planner.setTransferSearch(transferSearch, stocked);
            }
            // Planning time fences, honoured where this facility's rule says so, as the rule stands at the run's
            // start: its own production fence, the purchasing fence of each supplier it buys from, and the transfer
            // fence of the lane from each source it draws on. Firm supply, stock and substitutes are never fenced.
            if (MrpRuleInForce.flagIsSet(delegator, activeRuleId, MrpRuleInForce.SETTING_HONOR_PLAN_FENCE, false,
                    now)) {
                MrpTimeFence.Fence productionFence = productionFence(delegator, facilityId, now, capacity);
                planner.honourTimeFences(productionFence);
                if (transferSearch != null) {
                    transferSearch.honourTransferFences(transferFences(network, facilityId, shippingLegs, now));
                }
                Debug.logInfo("executeConstrainedMrp: facility " + facilityId + " honours the planning time fences"
                        + (productionFence == null ? "" : ", its production fence ending " + productionFence.end()),
                        MODULE);
            }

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
            // The transfer requirements proposed earlier in this group run, still drafts, as opposed to approved ones.
            Set<String> transferDrafts = new HashSet<>();
            collectTransferDemands(delegator, network, shippingLegs, facilityId, mrpBatchId, now, demands,
                    transferDrafts);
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
            // Component substitution (OFBIZ-13794), when the rule allows it. Every need of each substitute among the
            // demands about to be planned is held back first, as a later demand's need for it is exploded only when
            // that demand is planned; the minimum stock's own top-up is the floor's to hold, not a need's.
            MrpSubstitution substitution = substitutionFor(delegator, locale, activeRuleId, now, facilityId, stocked,
                    minimumByProduct, msgResult);
            Map<Demand, Map<String, BigDecimal>> substituteNeeds = new IdentityHashMap<>();
            if (substitution != null) {
                planner.setSubstitution(substitution);
                for (Demand demand : demands) {
                    if (!stocked.contains(demand.getProductId())
                            || Demand.PRIORITY_SAFETY_STOCK == demand.getPriorityClass()) {
                        continue;
                    }
                    Map<String, BigDecimal> perUnit = demand.isConsumingOnly()
                            ? UtilMisc.toMap(demand.getProductId(), BigDecimal.ONE)
                            : planner.grossNeedPerUnit(demand.getProductId());
                    Map<String, BigDecimal> needs = MrpSubstitution.needsOf(perUnit, demand.getQuantity(),
                            substitution.substituteProducts());
                    substituteNeeds.put(demand, needs);
                    substitution.reserve(needs);
                }
            }
            // Whether this facility keeps its own minimum while it serves a residual, under the rule it plans under.
            boolean keepsOwnMinimum = transferSettings.keepsMinimumStockUnder(activeRuleId);
            // What the surplus transfers on this facility still have to draw, held back from every residual planned
            // before them so a residual never nets stock a surplus has already claimed.
            SurplusClaims surplusClaims = new SurplusClaims(demands);
            // Whether a residual of a product joins this facility's own batch of its bucket: where its limits change
            // nothing for the product here, decided once per product from what the run knows before it plans.
            boolean searchesLanes = transferSearch != null;
            Map<String, Boolean> residualJoinsOwn = new HashMap<>();
            Predicate<String> residualJoins = productId -> residualJoinsOwn.computeIfAbsent(productId,
                    product -> MrpDemandBatches.residualLimitsChangeNothing(
                            searchesLanes && !network.candidates(facilityId, product).isEmpty(),
                            keepsOwnMinimum ? minimumByProduct.getOrDefault(product, BigDecimal.ZERO) : BigDecimal.ZERO,
                            surplusClaims.outstanding(product), material.available(product),
                            planner.addsNothingOnHand(product)));
            // The sorted demands grouped into batches, whatever their rank, each where its most urgent member was, so
            // merging never delays the higher-ranked demand. Without aggregation every demand is a batch of one.
            List<MrpDemandBatches.Batch> batches = MrpDemandBatches.group(demands,
                    aggregation.merges() ? bucketsFor(delegator, facilityId, aggregation, now, capacity) : null,
                    ladder::rankOf, now, residualJoins);
            if (aggregation.merges()) {
                Debug.logInfo("executeConstrainedMrp: aggregated " + demands.size() + " demand(s) into "
                        + batches.size() + " batch(es) for facility " + facilityId, MODULE);
            }
            // Report what the run is planning against, per class. Which sales orders were recognised as shipping from
            // this facility is a common source of confusion when an order carries neither a ship-group facility nor an
            // inventory reservation here, so those are listed individually (verbose).
            Debug.logInfo("executeConstrainedMrp: collected " + salesDemandCount + " sales-order, "
                    + countOfClass(demands, Demand.PRIORITY_PRODUCTION_RUN) + " production-run component, "
                    + countOfClass(demands, Demand.PRIORITY_INTERNAL_REQUIREMENT) + " approved-production-run-requirement component, "
                    + countOfClass(demands, Demand.PRIORITY_TRANSFER_REQ) + " transfer-requirement"
                    + transferRanks(demands) + ", "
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
            for (MrpDemandBatches.Batch batch : batches) {
                List<Demand> members = batch.members();
                Demand demand = members.get(0);
                // An undated demand keeps its missing date for the sort, where the planning rule decides its place
                // in its class, and is planned against the run's own moment - as soon as possible. A transfer
                // requirement is sorted by when the destination needs it but planned by when it must leave here. A
                // batch is planned as one demand, due when its earliest member is, Minimum Stock at the run's start.
                Timestamp due = batch.date() != null ? batch.date() : now;
                // The demand side of the plan, one event per member at its own date, signed negative like classic
                // MRP's requirement events.
                for (Demand member : members) {
                    recordMrpEvent(locale, delegator, mrpId, member.getProductId(),
                            MrpDemandBatches.plannedAt(member, now), member.getMrpEventTypeId(),
                            member.getQuantity().negate(), facilityId, member.getEventName(), false, msgResult);
                }
                // A demand for a product this facility does not stock stays on record but is not planned: nothing is made
                // or bought for it here, so no bill of materials is exploded and no machine time is booked for it.
                if (!stocked.contains(demand.getProductId())) {
                    recordNotStocked(delegator, mrpId, demand.getProductId(), facilityId, now);
                    continue;
                }
                if (demand.isConsumingOnly()) {
                    // A surplus transfer - approved, or proposed earlier in this run - takes what is there: it was
                    // within the source's surplus when it was proposed, and whatever it cannot take is recorded on
                    // its pegging, never bought or built here (design §6.2). A batch of them, whatever their
                    // destinations, draws once, and what it gets goes to its members in member order.
                    BigDecimal draw = material.availableWithFirmSupply(demand.getProductId()).max(BigDecimal.ZERO)
                            .min(batch.quantity());
                    if (draw.signum() > 0) {
                        material.allocate(demand.getProductId(), draw);
                    }
                    for (Demand member : members) {
                        BigDecimal given = draw.min(member.getQuantity());
                        draw = draw.subtract(given);
                        BigDecimal gap = member.getQuantity().subtract(given);
                        surplusClaims.served(member);
                        // An approved transfer's pegging belongs to the plan of record: in a group run its gap is
                        // written when the run publishes, so a run that fails leaves it as it was. Nothing planned
                        // reads it.
                        if (UtilValidate.isNotEmpty(mrpBatchId) && !transferDrafts.contains(member.getEventName())) {
                            approvedTransferGaps.add(MrpDraftPlan.transferGap(facilityId, member.getEventName(),
                                    member.getProductId(), gap));
                        } else {
                            recordOutboundGap(delegator, facilityId, member.getEventName(), member.getProductId(), gap);
                        }
                        if (gap.signum() > 0) {
                            msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpTransferOutboundShort",
                                    UtilMisc.toMap("requirementId", member.getEventName(),
                                            "productId", member.getProductId(), "quantity", member.getQuantity(),
                                            "availableQuantity", given), locale));
                        }
                        if (substitution != null) {
                            substitution.release(substituteNeeds.get(member));
                        }
                    }
                    continue;
                }
                // Sales demand carries an outbound fulfilment leg (goods must be ready before the promised ship
                // date); below-minimum replenishment does not - it only has to reach stock.
                timer.mark(PhaseTimer.PERSIST);
                // A residual is served from what this facility can spare - above its floor while its own rule keeps
                // it (design 7.22) - and this facility makes or buys the rest itself; it never searches its own lanes
                // for the product of a residual it received, so a residual never becomes a chain. A batch of residuals
                // - to any destinations - is planned as one residual. A residual shares a batch with this facility's
                // own demands only where its limits change nothing for the product here, so that batch is planned as
                // the own demands are. Holding the floor back for the length of this one batch is what lets the
                // class-60 minimum find it still there.
                boolean holdsResidual = members.stream().noneMatch(MrpConstrainedService::searchesOwnProduct);
                MrpMaterialLedger.Allocation floorHeld = null;
                if (holdsResidual && keepsOwnMinimum) {
                    BigDecimal floor = minimumByProduct.getOrDefault(demand.getProductId(), BigDecimal.ZERO)
                            .min(material.available(demand.getProductId()).max(BigDecimal.ZERO));
                    if (floor.signum() > 0) {
                        floorHeld = material.allocate(demand.getProductId(), floor);
                    }
                }
                // Nothing already claimed is promised again: a residual sorted ahead of a surplus
                // transfer by its need date still leaves the surplus's stock where it is, the same way it leaves
                // the floor, so the surplus can draw it when its turn comes.
                MrpMaterialLedger.Allocation surplusHeld = null;
                if (holdsResidual) {
                    surplusHeld = surplusClaims.holdFor(material, demand.getProductId());
                }
                DemandPlan plan = planner.planDemand(demand.getProductId(), batch.plannerMembers(now), due,
                        batch.shipsToCustomer(), !holdsResidual);
                if (surplusHeld != null) {
                    material.release(surplusHeld);
                }
                if (floorHeld != null) {
                    material.release(floorHeld);
                }
                if (substitution != null) {
                    for (Demand member : members) {
                        substitution.release(substituteNeeds.get(member));
                    }
                    recordSubstitutions(locale, delegator, mrpId, facilityId, planner.takeSubstitutionUses(),
                            msgResult);
                }
                timer.mark(PhaseTimer.PLAN);
                // Report the outcome per demand, naming the node that bound it: with demands planned in priority
                // order against shared ledgers, "why is this one short?" is answered by which node ran out.
                if (Debug.verboseOn()) {
                    if (members.size() > 1) {
                        Debug.logVerbose("executeConstrainedMrp: batch in bucket " + batch.bucket() + " due " + due
                                + ": " + members.stream().map(Demand::getEventName).collect(Collectors.joining(", ")),
                                MODULE);
                    }
                    Debug.logVerbose("executeConstrainedMrp: demand " + batch.quantity() + " of " + demand.getProductId()
                            + " due " + due + " -> feasible " + plan.getFeasibleQuantity()
                            + (plan.isShorted() ? ", short by " + plan.getUnmetQuantity() : "")
                            + (plan.isLate() ? ", late" : "")
                            + ", bound by " + plan.getBindingNodeLabel(), MODULE);
                }
                // Each short member is reported on its own, with its own quantity and date, so the messages read as
                // they would had it been planned alone.
                List<BigDecimal> unmetByMember = MrpDemandBatches.unmetOfMembers(members, plan.getUnmetQuantity());
                for (int i = 0; i < members.size(); i++) {
                    Demand member = members.get(i);
                    BigDecimal unmet = unmetByMember.get(i);
                    if (unmet.signum() > 0) {
                        msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpConstrainedShortDemand",
                                UtilMisc.toMap("unmetQuantity", unmet,
                                        "requestedQuantity", member.getQuantity(),
                                        "productId", member.getProductId(),
                                        "requiredByDate", MrpDemandBatches.plannedAt(member, now),
                                        "bindingNode", boundBy(plan, locale)), locale));
                    }
                    if (unmet.compareTo(member.getQuantity()) >= 0) {
                        msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpConstrainedDemandFullyUnmet",
                                UtilMisc.toMap("quantity", member.getQuantity(),
                                        "productId", member.getProductId()), locale));
                    }
                }
                created += persist(locale, delegator, dispatcher, userLogin, facilityId, due, plan, members,
                        ++planningSequenceNum, pegging, mrpId, activeRuleId, runFacilityGroupId, simulation, now,
                        stocked, msgResult, timer);
                // Each residual of a batch is re-dated for its own destination, from its own date and shortfall.
                for (int i = 0; i < members.size(); i++) {
                    Demand member = members.get(i);
                    if (member.isRedatedWhenPlanned()) {
                        redateResidual(delegator, network, shippingLegs, facilityId, member,
                                readyToShip(plan, MrpDemandBatches.plannedAt(member, now)), unmetByMember.get(i));
                    }
                }
            }
            if (merges != null) {
                created += writeMergedRequirements(locale, delegator, dispatcher, userLogin, facilityId, merges,
                        pegging, mrpId, activeRuleId, runFacilityGroupId, simulation, msgResult, timer);
            }
            try {
                writePegging(delegator, pegging);
            } catch (GenericEntityException e) {
                // A failed write has already marked the whole transaction for rollback, so the plan could not be
                // kept: stop with the reason rather than fail at commit without one.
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
            if (transferSearch != null) {
                for (MrpTransferNetwork.Report report : transferSearch.reports()) {
                    msgResult.add(UtilProperties.getMessage(RESOURCE, report.label(), report.params(), locale));
                }
            }
            // A group run reports its network once for the whole cycle; a single facility reports its own here.
            if (transferNetwork == null) {
                for (MrpTransferNetwork.Report report : network.reports()) {
                    msgResult.add(UtilProperties.getMessage(RESOURCE, report.label(), report.params(), locale));
                }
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
            result.put("approvedTransferGaps", approvedTransferGaps);
            return result;
        } catch (MrpRunFailure e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, e.getLabel(), e.getParams(), locale));
        }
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
     * Remove the previous Constrained plan of this facility under this rule, of the run's own kind: its
     * {@code Requirement}s still waiting for the planner (with the child rows the create ECAs add, deleted first so the
     * parent delete cannot fail a foreign key), and the headers and {@code MrpEvent}s of its runs none of whose
     * requirements is left. A plan of the facility under another rule stays (Scenario Planning), so does the other
     * kind's plan under this rule, and so does any Unconstrained plan.
     *
     * <p>A run of one facility calls it before it plans, after removing what an unfinished facility-group run left
     * for the facility ({@link MrpDraftPlan#removeUnfinishedPlans}).</p>
     *
     * @param mrpRuleId the rule the run plans under, or null for none
     * @param simulation whether the run is a simulation, which replaces only the key's simulated requirements
     */
    static Map<String, Object> reInitializeConstrainedPlan(Delegator delegator, String facilityId, String mrpRuleId,
            boolean simulation, Locale locale) {
        try {
            MrpDraftPlan.removeUnfinishedPlans(delegator, UtilMisc.toList(facilityId), null);
        } catch (GenericEntityException e) {
            Debug.logError(e, "Error removing an unfinished group run's plan for " + facilityId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                    "ManufacturingMrpConstrainedReInitError",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()), locale));
        }
        return reInitializeConstrainedPlan(delegator,
                new MrpPlanKey(facilityId, MrpServices.MODE_CONSTRAINED, mrpRuleId), simulation,
                UtilMisc.toSet(facilityId), null, locale);
    }

    /**
     * As above, for the plan of one key, saying in the result's {@code msgResult} which requirement of a facility not
     * in {@code replanned} lost the transfer requirement it was raised for (OFBIZ-7356).
     *
     * <p>The requirements removed are the key's in the statuses the run replaces
     * ({@link MrpPlanKey#replacedStatuses}). Then the runs it replaces lose their events, and their headers go too
     * unless a requirement the planner approved or rejected still names them, so it can be traced back to its run
     * ({@link MrpRunHeader#replacedRuns}). The facility's events of the mode go except those of a run that stays and
     * those of {@code keptMrpIds}, so an event of no run at all is cleared, as it always was. A facility-group run
     * publishing its plan calls it for each Constrained member, with the member's own key and the run's member runs in
     * {@code keptMrpIds}: their events and headers stay, and so do the run's draft requirements, whose status no run
     * replaces.</p>
     *
     * @param simulation whether the run is a simulation
     * @param replanned the facilities the run plans again itself: this one, or every member of a group run
     * @param keptMrpIds further runs that stay with their events, or null
     */
    static Map<String, Object> reInitializeConstrainedPlan(Delegator delegator, MrpPlanKey key, boolean simulation,
            Set<String> replanned, Collection<String> keptMrpIds, Locale locale) {
        String facilityId = key.facilityId();
        try {
            List<GenericValue> requirements = EntityQuery.use(delegator).from("Requirement")
                    .where(key.requirements(MrpPlanKey.replacedStatuses(simulation))).queryList();
            Set<String> touchedRuns = MrpRunHeader.runsOf(delegator,
                    EntityUtil.getFieldListFromEntityList(requirements, "requirementId", true));
            Map<String, Set<String>> removedByRequirement = removePegging(delegator, requirements);
            List<Object> msgResult = new LinkedList<>();
            // A source's plan for a transfer requirement deleted here is the source's own: it is left as it is, and
            // the run says which facility to plan again.
            for (MrpPegging.Orphan orphan : MrpPegging.orphansElsewhere(removedByRequirement,
                    facilitiesOf(delegator, new LinkedList<>(removedByRequirement.keySet())), replanned)) {
                msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpTransferRequirementOrphaned",
                        UtilMisc.toMap("requirementId", String.join(", ", orphan.removedRequirementIds()),
                                "facilityId", facilityId, "orphanRequirementId", orphan.requirementId(),
                                "orphanFacilityId", orphan.facilityId()), locale));
            }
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
            Set<String> replacedRuns = MrpRunHeader.replacedRuns(delegator, key, simulation, touchedRuns, keptMrpIds);
            EntityCondition ofFacility = EntityCondition.makeCondition(
                    EntityCondition.makeCondition("facilityId", facilityId),
                    EntityCondition.makeCondition("mrpModeEnumId", MrpServices.MODE_CONSTRAINED));
            EntityCondition staying = replacedRuns.isEmpty() ? ofFacility : EntityCondition.makeCondition(ofFacility,
                    EntityOperator.AND, EntityCondition.makeCondition("mrpId", EntityOperator.NOT_IN, replacedRuns));
            delegator.removeByCondition("MrpEvent",
                    MrpRunHeader.eventsWithoutRun(delegator, ofFacility, staying, keptMrpIds));
            MrpRunHeader.remove(delegator, MrpRunHeader.withoutRequirements(delegator, replacedRuns));
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("msgResult", msgResult);
            return result;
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
     *
     * @return each surviving requirement whose rows lost a reference, with the deleted requirements they named
     */
    static Map<String, Set<String>> removePegging(Delegator delegator, List<GenericValue> requirements)
            throws GenericEntityException {
        Map<String, Set<String>> removedByRequirement = new HashMap<>();
        List<String> requirementIds = EntityUtil.getFieldListFromEntityList(requirements, "requirementId", true);
        if (UtilValidate.isEmpty(requirementIds)) {
            return removedByRequirement;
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
                        MrpPegging.noteRemoved(removedByRequirement, row, cleared);
                        cleared.forEach(clearedField -> row.set(clearedField, null));
                        row.store();
                    }
                }
            }
            EntityCondition ofBatch = EntityCondition.makeCondition("requirementId", EntityOperator.IN, batch);
            delegator.removeByCondition(MrpRequirementResources.ENTITY, ofBatch);
            delegator.removeByCondition(MrpPegging.CONSTRAINT_ENTITY, ofBatch);
            delegator.removeByCondition(MrpPegging.ENTITY, ofBatch);
        }
        return removedByRequirement;
    }

    /** The facility of each requirement, read in batches. */
    private static Map<String, String> facilitiesOf(Delegator delegator, List<String> requirementIds)
            throws GenericEntityException {
        Map<String, String> facilityByRequirement = new HashMap<>();
        for (int from = 0; from < requirementIds.size(); from += PEGGING_READ_BATCH) {
            for (GenericValue requirement : EntityQuery.use(delegator).select("requirementId", "facilityId")
                    .from("Requirement").where(EntityCondition.makeCondition("requirementId", EntityOperator.IN,
                            requirementIds.subList(from, Math.min(from + PEGGING_READ_BATCH, requirementIds.size()))))
                    .queryList()) {
                facilityByRequirement.put(requirement.getString("requirementId"), requirement.getString("facilityId"));
            }
        }
        return facilityByRequirement;
    }

    /**
     * Write one mode-stamped {@code MrpEvent} of this run's plan. A failure is reported but does not abort the
     * run: the events are the plan's readable projection, while the {@code Requirement}s are its output.
     */
    private static void recordMrpEvent(Locale locale, Delegator delegator, String mrpId, String productId, Timestamp eventDate,
            String mrpEventTypeId, BigDecimal quantity, String facilityId, String eventName, boolean isLate,
            List<Object> msgResult) {
        recordMrpEvent(locale, delegator, mrpId, productId, eventDate, mrpEventTypeId, quantity, facilityId, null,
                eventName, isLate, msgResult);
    }

    /**
     * As above, for an event that arrives from another facility: {@code facilityIdFrom} is recorded on it. A
     * {@link MrpRunFailure} from the write is deliberately not caught here — it stops the run (design §9.2).
     */
    private static void recordMrpEvent(Locale locale, Delegator delegator, String mrpId, String productId, Timestamp eventDate,
            String mrpEventTypeId, BigDecimal quantity, String facilityId, String facilityIdFrom, String eventName,
            boolean isLate, List<Object> msgResult) {
        if (productId == null || eventDate == null || quantity == null) {
            return;
        }
        try {
            InventoryEventPlannedServices.createOrUpdateMrpEvent(
                    UtilMisc.<String, Object>toMap("mrpId", mrpId, "productId", productId, "eventDate", eventDate,
                            "mrpEventTypeId", mrpEventTypeId),
                    quantity, facilityId, facilityIdFrom, eventName, isLate, MrpServices.MODE_CONSTRAINED, delegator);
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not record " + mrpEventTypeId + " event for " + productId + ": " + e.getMessage(), MODULE);
            msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpConstrainedEventRecordError",
                    UtilMisc.toMap("mrpEventTypeId", mrpEventTypeId, "productId", productId,
                            "errorString", e.getMessage()), locale));
        }
    }

    /**
     * The run's component substitution, or null when the rule does not allow it or no component the facility stocks
     * has a substitute in force (OFBIZ-13794). A failed read stops the run, as it has ended the run's transaction.
     */
    private static MrpSubstitution substitutionFor(Delegator delegator, Locale locale, String ruleId, Timestamp now,
            String facilityId, Set<String> stocked, Map<String, BigDecimal> minimumByProduct, List<Object> msgResult) {
        if (!MrpRuleInForce.flagIsSet(delegator, ruleId, MrpRuleInForce.SETTING_ALLOW_SUBSTITUTES, false, now)) {
            return null;
        }
        MrpSubstitutes.Loaded loaded;
        try {
            loaded = MrpSubstitutes.load(delegator, stocked, now);
        } catch (GenericEntityException e) {
            Debug.logError(e, "executeConstrainedMrp: could not read the product substitutes for " + facilityId,
                    MODULE);
            throw new MrpRunFailure("ManufacturingMrpSubstitutesNotReadable",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()));
        }
        for (MrpSubstitutes.Ignored row : loaded.ignored()) {
            msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpSubstituteRowIgnored",
                    UtilMisc.toMap("productId", row.productId(), "productIdTo", row.productIdTo(),
                            "quantity", row.quantity()), locale));
        }
        if (loaded.byComponent().isEmpty()) {
            return null;
        }
        boolean keepsMinimum = MrpRuleInForce.flagIsSet(delegator, ruleId,
                MrpRuleInForce.SETTING_SUBSTITUTE_KEEPS_MINIMUM, true, now);
        boolean wholeOnly = MrpRuleInForce.flagIsSet(delegator, ruleId, MrpRuleInForce.SETTING_SUBSTITUTE_WHOLE_ONLY,
                false, now);
        return new MrpSubstitution(loaded.byComponent(), keepsMinimum ? minimumByProduct : Map.of(), wholeOnly);
    }

    /**
     * Two events per substitution, so both products' trails add up on the MRP Log - the substitute's stock drawn and
     * the component covered, each naming the other product and the parent it served - and a line in the messages.
     */
    private static void recordSubstitutions(Locale locale, Delegator delegator, String mrpId, String facilityId,
            List<MrpSubstitution.Use> uses, List<Object> msgResult) {
        for (MrpSubstitution.Use use : uses) {
            MrpSubstitution.Draw draw = use.draw();
            String parent = UtilValidate.isEmpty(use.parentProductId()) ? "" : use.parentProductId();
            recordMrpEvent(locale, delegator, mrpId, draw.substituteProductId(), use.date(), "PROP_SUBST_ISSUE",
                    draw.drawn().negate(), facilityId, use.componentProductId() + ":" + parent, false, msgResult);
            recordMrpEvent(locale, delegator, mrpId, use.componentProductId(), use.date(), "PROP_SUBST_RECP",
                    draw.covered(), facilityId, draw.substituteProductId() + ":" + parent, false, msgResult);
            msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpSubstituteUsed",
                    UtilMisc.toMap("facilityId", facilityId, "covered", draw.covered().stripTrailingZeros()
                            .toPlainString(), "productId", use.componentProductId(), "parentProductId", parent,
                            "drawn", draw.drawn().stripTrailingZeros().toPlainString(),
                            "substituteProductId", draw.substituteProductId(),
                            "perUnit", draw.perUnit().stripTrailingZeros().toPlainString()), locale));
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
            for (FirmQuantity po : purchaseOrderReceipts(delegator, facilityId, now)) {
                material.scheduleReceipt(po.productId(), po.quantity(), po.date());
                recordMrpEvent(locale, delegator, mrpId, po.productId(), po.date(), "PUR_ORDER_RECP", po.quantity(),
                        facilityId, po.reference(), false, msgResult);
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: error reading approved purchase orders: " + e.getMessage(), MODULE);
        }
    }

    /** A dated firm quantity read from a document: what the run seeds, and what a source's netting reads. */
    record FirmQuantity(String productId, BigDecimal quantity, Timestamp date, String reference) { }

    /**
     * Approved purchase-order lines still to arrive at the facility, dated as {@link #seedPurchaseOrderSupply}
     * dates them. One reading for both uses: the facility's own run and another facility's netting of it as a
     * transfer source (design §7.15), so the same order can never be supply on one side and invisible on the other.
     */
    static List<FirmQuantity> purchaseOrderReceipts(Delegator delegator, String facilityId, Timestamp now)
            throws GenericEntityException {
        List<FirmQuantity> receipts = new LinkedList<>();
        // Scoped to orders actually delivering HERE, the same way the classic engine scopes them: a purchase
        // bound for another warehouse is not this facility's supply. Item-level ITEM_APPROVED rather than the
        // header's status, so a line pulled from an otherwise approved order brings nothing in.
        List<String> facilityContactMechIds = EntityUtil.getFieldListFromEntityList(
                EntityQuery.use(delegator).from("FacilityContactMech").where("facilityId", facilityId)
                        .filterByDate().queryList(), "contactMechId", true);
        if (UtilValidate.isEmpty(facilityContactMechIds)) {
            return receipts; // nothing is shipped to this facility, so no purchase can be counted as its supply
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
            receipts.add(new FirmQuantity(productId, outstanding, purchaseArrivalDate(delegator, item, now),
                    item.getString("orderId") + "-" + item.getString("orderItemSeqId")));
        }
        return receipts;
    }

    /** Sales-order ship demand of the facility, exactly as the run collects it (design §7.15). */
    static List<Demand> salesOrderDemands(Delegator delegator, String facilityId) {
        List<Demand> demands = new LinkedList<>();
        collectSalesOrderDemands(delegator, facilityId, demands, new LinkedList<>());
        return demands;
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
    static List<GenericValue> approvedRequirements(Delegator delegator, String requirementTypeId,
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

    /**
     * How the transfer requirements rank, by the demand type each ranks as, for the log: " (2 SALES_ORDER_SHIP, 1
     * REQUIRED_MRP)", or nothing when there are none.
     */
    private static String transferRanks(List<Demand> demands) {
        Map<String, Long> byType = demands.stream().filter(d -> d.getPriorityClass() == Demand.PRIORITY_TRANSFER_REQ)
                .collect(Collectors.groupingBy(d -> MrpDemandPriority.typeOfClass(d.getRankClass()), TreeMap::new,
                        Collectors.counting()));
        return byType.isEmpty() ? "" : byType.entrySet().stream().map(e -> e.getValue() + " " + e.getKey())
                .collect(Collectors.joining(", ", " (", ")"));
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
        for (Demand transfer : ladder.rankTransfersByOrigin(demands)) {
            msgResult.add(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleTransferOriginNotPlanned",
                    UtilMisc.toMap("mrpRuleId", mrpRuleId, "requirementId", transfer.getEventName(),
                            "destinationFacilityId", transfer.getDestinationFacilityId(),
                            "demandTypeNames", transfer.getOriginTypes().stream()
                                    .map(type -> MrpDemandPriority.nameOf(delegator, type, locale) + " (" + type + ")")
                                    .collect(Collectors.joining(", ")),
                            "facilityId", facilityId), locale));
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
            Timestamp due = horizonDate(it.next());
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

    /**
     * The date the horizon judges a demand by: when it must be served here. For a transfer requirement on this
     * facility as its source that is when it must leave, not when its destination needs it - a transfer
     * leaving inside the horizon is this plan's even when it arrives after it, and its claim on this facility is
     * counted by that same ship date.
     */
    static Timestamp horizonDate(Demand demand) {
        return demand.getPlanningDate() != null ? demand.getPlanningDate() : demand.getRequiredByDate();
    }

    /**
     * The run's aggregation buckets. Day buckets count the working days of the facility's SHIPPING calendar in force
     * on the run's date, else of the DEFAULT calendar, else plain days with a warning, each day read as the capacity
     * ledger reads it, so a holiday does not work. Weeks start on the server's own first day of the week, never the
     * user's, so a scheduled run and one started from the screen bucket the same data the same way.
     *
     * <p>Week buckets read no calendar at all, since a weekend or a holiday falls inside its week anyway, so a week
     * run goes ahead even when the SHIPPING calendar cannot be read; only a day run fails on that.</p>
     */
    private static MrpBatchBuckets bucketsFor(Delegator delegator, String facilityId,
            MrpDemandBatches.Aggregation aggregation, Timestamp now, MrpCapacityContext capacity) {
        if (aggregation.byWeek()) {
            // Before any calendar is read, so an unreadable one cannot stop a week run.
            return new MrpBatchBuckets(true, aggregation.periods(), now, null, Locale.getDefault());
        }
        GenericValue calendar;
        try {
            calendar = MrpDaysToShip.shippingCalendar(delegator, facilityId, now);
        } catch (GenericEntityException e) {
            Debug.logError(e, "executeConstrainedMrp: could not read the SHIPPING calendar of " + facilityId, MODULE);
            throw new MrpRunFailure("ManufacturingMrpAggregationCalendarNotReadable",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()));
        }
        String calendarId = bucketCalendar(facilityId, capacity::hasWorkingWeek,
                calendar == null ? null : calendar.getString("calendarId"), MrpDaysToShip.DEFAULT);
        return new MrpBatchBuckets(false, aggregation.periods(), now,
                calendarId == null ? null : day -> capacity.worksOn(calendarId, day), Locale.getDefault());
    }

    /**
     * The aggregation an aggregation setting of the rule asks for at the run's start, or the failure that stops the run
     * before anything is wiped ({@link MrpDemandBatches#aggregationOf}).
     */
    private static MrpDemandBatches.Aggregation aggregationInForce(Delegator delegator, String settingEnumId,
            String facilityId, String mrpRuleId, Timestamp now) {
        return MrpDemandBatches.aggregationOf(settingEnumId, facilityId, mrpRuleId, now,
                MrpRuleInForce.valueOf(delegator, mrpRuleId, settingEnumId, null, now),
                MrpRuleInForce.qualifierOf(delegator, mrpRuleId, settingEnumId, now));
    }

    /**
     * The calendar day buckets are counted on: the first of the facility's SHIPPING calendar and the DEFAULT calendar
     * that has a working week. A calendar without one counts the same as none, so the next is tried, and with neither
     * the buckets are plain days from midnight with a warning, so a calendar set up without its week is reported in the
     * log rather than silently read as working every day.
     *
     * @param facilityId the facility, for the warning
     * @param hasWorkingWeek whether a calendar has a working week to read
     * @param calendarIds the calendars in the order they are tried, an absent one as null
     * @return the calendar to count working days on, or null for plain days
     */
    static String bucketCalendar(String facilityId, Predicate<String> hasWorkingWeek, String... calendarIds) {
        return calendarWithWorkingWeek(facilityId, "its aggregation buckets are counted in plain days from midnight",
                hasWorkingWeek, calendarIds);
    }

    /**
     * The first of the calendars given that has a working week, as {@link #bucketCalendar} chooses it; null, with a
     * warning ending as given, when none has.
     */
    private static String calendarWithWorkingWeek(String facilityId, String plainDays, Predicate<String> hasWorkingWeek,
            String... calendarIds) {
        for (String calendarId : calendarIds) {
            if (calendarId != null && hasWorkingWeek.test(calendarId)) {
                return calendarId;
            }
        }
        Debug.logWarning("executeConstrainedMrp: " + facilityId + " has no SHIPPING or DEFAULT calendar with a working"
                + " week, so " + plainDays, MODULE);
        return null;
    }

    /**
     * The facility's production time fence, counted from the run's start on the calendar its day buckets are counted
     * on (OFBIZ-13788): its SHIPPING calendar, else its DEFAULT calendar, else plain days. Null when no fence is set.
     * A facility that cannot be read stops the run, as a plan made without the fence its rule asks for is not one to
     * keep.
     */
    private static MrpTimeFence.Fence productionFence(Delegator delegator, String facilityId, Timestamp now,
            MrpCapacityContext capacity) {
        try {
            Long days = fenceDays(delegator, facilityId);
            if (!MrpTimeFence.isSet(days)) {
                return null;
            }
            GenericValue shipping = MrpDaysToShip.shippingCalendar(delegator, facilityId, now);
            String calendarId = calendarWithWorkingWeek(facilityId,
                    "its production time fence is counted in plain days", capacity::hasWorkingWeek,
                    shipping == null ? null : shipping.getString("calendarId"), MrpDaysToShip.DEFAULT);
            GenericValue calendar = calendarId == null ? null : MrpDaysToShip.techDataCalendar(delegator, calendarId);
            return MrpTimeFence.of(days, calendar, calendarId, now, TechDataServices::addForward);
        } catch (GenericEntityException e) {
            Debug.logError(e, "executeConstrainedMrp: could not read the production time fence of " + facilityId,
                    MODULE);
            throw new MrpRunFailure("ManufacturingMrpTimeFenceNotReadable",
                    UtilMisc.toMap("facilityId", facilityId, "errorString", e.getMessage()));
        }
    }

    /**
     * The transfer time fence of the lane from each source into this destination, as set on its FacilityAssoc row
     * for the pair whichever lane allowed the transfer, the way its transit time is read; counted from the run's start
     * on the source's SHIPPING calendar, as its shipping legs are, else in plain days; null for a pair with none. Read
     * once per source for the run.
     */
    private static Function<String, MrpTimeFence.Fence> transferFences(MrpTransferNetwork network,
            String destination, MrpShippingLegs legs, Timestamp now) {
        Map<String, MrpTimeFence.Fence> fences = new HashMap<>();
        return source -> fences.computeIfAbsent(source, s -> {
            Long days = network.planFreezeFence(s, destination);
            if (!MrpTimeFence.isSet(days)) {
                return null;
            }
            GenericValue shipping = legs.shippingCalendar(s);
            return MrpTimeFence.of(days, shipping, shipping == null ? null : shipping.getString("calendarId"), now,
                    TechDataServices::addForward);
        });
    }

    /** The facility's production fence, as set on Edit Facility; null when it is empty or the facility is unknown. */
    private static Long fenceDays(Delegator delegator, String facilityId) throws GenericEntityException {
        GenericValue facility = EntityQuery.use(delegator).from("Facility").where("facilityId", facilityId).cache(true)
                .queryOne();
        return facility == null ? null : facility.getLong("planFreezeFence");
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
     * Approved transfer requirements into this facility: committed supply, counted by every run whatever the rule
     * says (design 5.2, 10), on their required-by date - the achievable arrival - and naming their source. Never
     * deleted by a run.
     */
    private static void seedTransferRequirementSupply(Locale locale, Delegator delegator, MrpMaterialLedger material,
            String facilityId, Timestamp now, String mrpId, List<Object> msgResult) {
        try {
            for (GenericValue requirement : approvedRequirements(delegator, "TRANSFER_REQUIREMENT", facilityId)) {
                String productId = requirement.getString("productId");
                BigDecimal quantity = requirement.getBigDecimal("quantity");
                Timestamp arrival = notBeforeHorizonStart(requirement.getTimestamp("requiredByDate"), now);
                material.scheduleReceipt(productId, quantity, arrival);
                recordMrpEvent(locale, delegator, mrpId, productId, arrival, "TRANSFER_REQ_RECP", quantity,
                        facilityId, requirement.getString("facilityIdFrom"), requirement.getString("requirementId"),
                        false, msgResult);
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: error reading approved transfer requirements: " + e.getMessage(),
                    MODULE);
        }
    }

    /**
     * Stock already moving (design 10, 10.1): at the destination a receipt on its receive date, else its send date
     * plus the pair's transit; at the source a deduction on its send date, since the item stays in the source's
     * on-hand until the transfer completes. One row per item moved, so the quantity is the item's.
     */
    private static void seedInventoryTransfers(Locale locale, Delegator delegator, MrpMaterialLedger material,
            MrpTransferNetwork network, String facilityId, Timestamp now, String mrpId, List<Object> msgResult) {
        try {
            for (GenericValue transfer : EntityQuery.use(delegator).from("InventoryTransfer").where(
                    EntityCondition.makeCondition("statusId", EntityOperator.IN,
                            UtilMisc.toList("IXF_REQUESTED", "IXF_SCHEDULED", "IXF_EN_ROUTE")),
                    EntityCondition.makeCondition(EntityOperator.OR,
                            EntityCondition.makeCondition("facilityId", facilityId),
                            EntityCondition.makeCondition("facilityIdTo", facilityId))).queryList()) {
                if (isMoveWithinFacility(transfer)) {
                    continue;
                }
                GenericValue item = transfer.getRelatedOne("InventoryItem", false);
                if (item == null || !isPlannable(item.getString("productId"),
                        item.getBigDecimal("quantityOnHandTotal"))) {
                    continue;
                }
                String productId = item.getString("productId");
                BigDecimal quantity = item.getBigDecimal("quantityOnHandTotal");
                String transferId = transfer.getString("inventoryTransferId");
                if (facilityId.equals(transfer.getString("facilityIdTo"))) {
                    Timestamp receipt = transfer.getTimestamp("receiveDate");
                    if (receipt == null && transfer.getTimestamp("sendDate") != null) {
                        receipt = UtilDateTime.addDaysToTimestamp(transfer.getTimestamp("sendDate"),
                                network.transitDays(transfer.getString("facilityId"), facilityId));
                    }
                    receipt = notBeforeHorizonStart(receipt, now);
                    material.scheduleReceipt(productId, quantity, receipt);
                    recordMrpEvent(locale, delegator, mrpId, productId, receipt, "INV_XFER_RECP", quantity, facilityId,
                            transfer.getString("facilityId"), transferId, false, msgResult);
                } else {
                    // Deducted whatever the facility's ladder says, even one that leaves INV_XFER_REQ out:
                    // the item is physically leaving and still counted in on-hand until the transfer completes, so
                    // not deducting it would plan the same stock twice. The ladder decides which demand is planned;
                    // stock already committed to a movement is not demand to plan.
                    Timestamp dispatch = notBeforeHorizonStart(transfer.getTimestamp("sendDate"), now);
                    material.allocate(productId, quantity);
                    recordMrpEvent(locale, delegator, mrpId, productId, dispatch, "INV_XFER_REQ", quantity.negate(),
                            facilityId, null, transferId, false, msgResult);
                }
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: error reading inventory transfers in flight: " + e.getMessage(),
                    MODULE);
        }
    }

    /**
     * True for an InventoryTransfer between two locations of one facility. The item never leaves the facility's
     * on-hand, so the move is neither a receipt nor a departure: counting it would add the item's stock twice.
     */
    static boolean isMoveWithinFacility(GenericValue transfer) {
        String from = transfer.getString("facilityId");
        return from != null && from.equals(transfer.getString("facilityIdTo"));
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
                Timestamp completion = planner.bookApprovedProductionRunRequirement(
                        requirement.getString("requirementId"), productId, quantity, requiredBy);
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
     * Transfer requirements on this facility as their source, as class-50 demand:
     * every approved one, whatever its destination, and - in a group run - every one proposed earlier in the same
     * run by a member planned before this one, surplus and residual alike: the run's drafts, pegged under one of its
     * member runs ({@link MrpDraftPlan#transferDraftsOfRun}). A member's previous plan stays on file until the run
     * publishes, and its proposals are never demand here, nor is a draft of any other run; outside a group run only
     * approved ones are demand. In-flight Inventory Transfers are not collected here: their stock is deducted up
     * front.
     *
     * <p>Each ranks as the demand it serves at its destination, read from its pegging (ruling 17), and is dated by
     * when it must leave here, so a store's customer order meets this facility's own orders on the same terms and a
     * store's replenishment its own minimum stock, whichever cycle or member asked for it. A surplus transfer is
     * consuming-only: it draws what the facility has and is recorded short for the rest, never a reason to buy or
     * build here (§6.2). A residual is planned like the facility's own demand (§7.22), due when it must leave,
     * except that what this facility cannot spare it makes or buys itself: the transfer search does not run for the
     * product of a residual it received, so a residual is never passed on. The components it is made from are
     * searched like any other (decision 2026-10-09, item 10).</p>
     */
    private static void collectTransferDemands(Delegator delegator, MrpTransferNetwork network,
            MrpTransferSearch.Legs legs, String facilityId, String mrpBatchId, Timestamp now, List<Demand> demands,
            Set<String> transferDrafts) {
        try {
            List<GenericValue> requirements = new LinkedList<>(EntityQuery.use(delegator).from("Requirement")
                    .where("requirementTypeId", "TRANSFER_REQUIREMENT", "facilityIdFrom", facilityId,
                            "statusId", "REQ_APPROVED").queryList());
            if (UtilValidate.isNotEmpty(mrpBatchId)) {
                List<GenericValue> drafts = MrpDraftPlan.transferDraftsOfRun(delegator, mrpBatchId, facilityId);
                transferDrafts.addAll(EntityUtil.getFieldListFromEntityList(drafts, "requirementId", true));
                requirements.addAll(drafts);
            }
            // In requirement order, approved and proposed together, as the order demands of one date are planned in.
            requirements = EntityUtil.orderBy(requirements, UtilMisc.toList("requirementId"));
            List<GenericValue> pegging = readTransferPegging(delegator,
                    EntityUtil.getFieldListFromEntityList(requirements, "requirementId", true));
            Map<String, Timestamp> peggedNeed = MrpPegging.earliestNeedByRequirement(pegging);
            Map<String, Set<String>> origins = MrpPegging.originTypesByRequirement(pegging, further -> {
                try {
                    return readTransferPegging(delegator, new LinkedList<>(further));
                } catch (GenericEntityException e) {
                    Debug.logWarning("Constrained MRP: error reading the pegging of transfer requirements " + further
                            + "; they rank by their own class: " + e.getMessage(), MODULE);
                    return List.of();
                }
            });
            for (GenericValue requirement : requirements) {
                String requirementId = requirement.getString("requirementId");
                addTransferDemand(requirement, peggedNeed.get(requirementId), origins.get(requirementId), network,
                        legs, facilityId, now, demands);
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: error reading outbound transfer requirements: " + e.getMessage(),
                    MODULE);
        }
    }

    /**
     * The pegging of transfer requirements, as much of it as the source needs: the date each demand served wants it,
     * and which demand that is - its type, or the transfer requirement it was passed on from. A requirement with no
     * pegging - made by hand - has no rows.
     */
    private static List<GenericValue> readTransferPegging(Delegator delegator, List<String> requirementIds)
            throws GenericEntityException {
        List<GenericValue> rows = new LinkedList<>();
        for (int from = 0; from < requirementIds.size(); from += PEGGING_READ_BATCH) {
            rows.addAll(EntityQuery.use(delegator).select("requirementId", "idealRequiredByDate", "mrpEventTypeId",
                            "fromRequirementId")
                    .from(MrpPegging.ENTITY).where(EntityCondition.makeCondition("requirementId", EntityOperator.IN,
                            requirementIds.subList(from, Math.min(from + PEGGING_READ_BATCH, requirementIds.size()))))
                    .queryList());
        }
        return rows;
    }

    /**
     * One transfer requirement as demand here, sorted by its need date. A surplus transfer is consuming-only and is
     * recorded on its ship date; a residual is planned due when it must leave to arrive by the need date - the need
     * date walked back by this facility's days-to-ship and the pair's transit, never before the run.
     *
     * @param peggedNeed the earliest need date of its pegging; null for a requirement made by hand
     * @param originTypes the demand types it serves at its destination; null for a requirement made by hand
     */
    private static void addTransferDemand(GenericValue requirement, Timestamp peggedNeed, Set<String> originTypes,
            MrpTransferNetwork network, MrpTransferSearch.Legs legs, String facilityId, Timestamp now,
            List<Demand> demands) {
        String productId = requirement.getString("productId");
        BigDecimal quantity = requirement.getBigDecimal("quantity");
        if (!isPlannable(productId, quantity)) {
            return;
        }
        boolean residual = "Y".equals(requirement.getString("isXferResidual"));
        String destination = requirement.getString("facilityId");
        Timestamp needBy = transferNeedDate(peggedNeed, requirement.getTimestamp("requiredByDate"),
                requirement.getTimestamp("requirementStartDate"), now);
        Timestamp storedStart = requirement.getTimestamp("requirementStartDate");
        boolean proposedInRun = MrpDraftPlan.STATUS_DRAFT.equals(requirement.getString("statusId"));
        Timestamp shipBy;
        if (residual) {
            shipBy = residualShipBy(legsBack(legs, network, facilityId, destination, productId, needBy), storedStart,
                    proposedInRun, now);
        } else {
            shipBy = storedStart != null ? notBeforeHorizonStart(storedStart, now)
                    : latestShipDate(legs, network, facilityId, destination, productId, needBy, now);
        }
        demands.add(Demand.transferRequirement(productId, quantity, needBy, shipBy,
                requirement.getString("requirementId"), destination, !residual, residual && proposedInRun,
                originTypes));
    }

    /**
     * When a residual is planned to leave here: its need date walked back by the legs, never before the run.
     *
     * <p>For a residual proposed earlier in this run the floor is its stored start instead of this member's own
     * moment. The destination clamped that start to its own run moment, a little earlier than this
     * one, so clamping to this one would move an overdue or undated residual served from stock by that gap on every
     * run - re-dating it, moving its receipt, and with no legs turning it Late against an ideal date of the
     * destination's moment.</p>
     *
     * @param walkedBack the need date walked back by this facility's days-to-ship and the pair's transit
     * @param storedStart the requirement's stored start, the destination's estimate of the ship date
     * @param proposedInRun whether the residual was proposed earlier in this run, rather than approved
     * @param now this member's run moment, the floor for any other residual
     */
    static Timestamp residualShipBy(Timestamp walkedBack, Timestamp storedStart, boolean proposedInRun,
            Timestamp now) {
        return proposedInRun && storedStart != null ? later(walkedBack, storedStart)
                : notBeforeHorizonStart(walkedBack, now);
    }

    /**
     * The date a transfer requirement's destination wanted the goods: the earliest ideal date of its pegging - the
     * demands it was proposed for - else, for one made by hand, which has no pegging, its required-by date, else its
     * start, else the run's own moment.
     */
    static Timestamp transferNeedDate(Timestamp peggedNeed, Timestamp requiredBy, Timestamp start, Timestamp now) {
        return Stream.of(peggedNeed, requiredBy, start).filter(Objects::nonNull).findFirst().orElse(now);
    }

    /**
     * The date walked back from {@code from} by the legs of a transfer from the source to the destination: the
     * source's days-to-ship and the pair's transit.
     */
    private static Timestamp legsBack(MrpTransferSearch.Legs legs, MrpTransferNetwork network, String source,
            String destination, String productId, Timestamp from) {
        int shipDays = legs.daysToShip(source, productId);
        int transitDays = network.transitDays(source, destination);
        return shipDays + transitDays <= 0 ? from : legs.back(source, productId, from, shipDays, transitDays);
    }

    /** The date walked forward from {@code from} by the same legs. */
    private static Timestamp legsForward(MrpTransferSearch.Legs legs, MrpTransferNetwork network, String source,
            String destination, String productId, Timestamp from) {
        int shipDays = legs.daysToShip(source, productId);
        int transitDays = network.transitDays(source, destination);
        return shipDays + transitDays <= 0 ? from : legs.forward(source, productId, from, shipDays, transitDays);
    }

    /** When the goods must leave this facility to arrive by the need date: walked back by the legs, never before now. */
    private static Timestamp latestShipDate(MrpTransferSearch.Legs legs, MrpTransferNetwork network, String source,
            String destination, String productId, Timestamp needBy, Timestamp now) {
        return notBeforeHorizonStart(legsBack(legs, network, source, destination, productId, needBy), now);
    }

    /**
     * Whether the product a demand is for may be sourced from other facilities. A residual received from a
     * destination - a class-50 demand that is not consuming-only - may not: this facility serves what it can spare
     * and makes or buys the rest itself, never passing the residual's product on, so a residual never becomes a
     * chain. The components its plan explodes are searched like any other component (decision 2026-10-09, item 10).
     * A surplus transfer never reaches the planner, and every demand of the facility's own searches as before.
     */
    static boolean searchesOwnProduct(Demand demand) {
        return !(demand.getPriorityClass() == Demand.PRIORITY_TRANSFER_REQ && !demand.isConsumingOnly());
    }

    /**
     * The quantity each product's surplus transfers on this facility - consuming-only class-50 demands - have still
     * to draw. A residual is planned in the same class, ordered with the surpluses by need date, and nets stock
     * like any demand of the facility's own; without this a residual needed sooner would take the stock a surplus
     * on the same source has already claimed, and the surplus would be left Short with nothing made or bought
     * for it.
     *
     * <p>Held from stock on hand only, as the minimum-stock floor is: a release returns quantity to stock on hand,
     * so holding firm supply still to land would make it available early. A surplus waiting on such supply is
     * therefore not protected from a residual planned ahead of it.</p>
     */
    static final class SurplusClaims {
        private final Map<String, BigDecimal> outstanding = new HashMap<>();

        SurplusClaims(List<Demand> demands) {
            for (Demand demand : demands) {
                if (isSurplus(demand)) {
                    outstanding.merge(demand.getProductId(), demand.getQuantity(), BigDecimal::add);
                }
            }
        }

        private static boolean isSurplus(Demand demand) {
            return demand.getPriorityClass() == Demand.PRIORITY_TRANSFER_REQ && demand.isConsumingOnly();
        }

        /** The surplus has had its turn - drawn, or recorded short - so it no longer needs its stock held. */
        void served(Demand demand) {
            if (isSurplus(demand)) {
                outstanding.computeIfPresent(demand.getProductId(), (k, v) -> v.subtract(demand.getQuantity())
                        .max(BigDecimal.ZERO));
            }
        }

        /** What is still to be drawn of the product by surpluses not yet served. */
        BigDecimal outstanding(String productId) {
            return outstanding.getOrDefault(productId, BigDecimal.ZERO);
        }

        /** Holds back what the surpluses still need, as far as stock on hand allows; null when there is nothing. */
        MrpMaterialLedger.Allocation holdFor(MrpMaterialLedger material, String productId) {
            BigDecimal hold = outstanding(productId).min(material.available(productId).max(BigDecimal.ZERO));
            return hold.signum() > 0 ? material.allocate(productId, hold) : null;
        }
    }

    /**
     * When the goods a demand asked for can leave: the date it was planned for, or later when this facility's plan
     * has them later - the demanded product's own production run finishing, its purchase or inbound transfer
     * arriving, or the firm supply it was netted against landing. A demand served from stock on hand leaves on the
     * date it was planned for.
     */
    static Timestamp readyToShip(DemandPlan plan, Timestamp plannedFor) {
        Timestamp ready = later(plannedFor, plan.getFirmSupplyArrival());
        for (SupplyOrder so : plan.getSupplyOrders()) {
            if (plan.getProductId().equals(so.getProductId())) {
                ready = later(ready, so.getAvailableDate());
            }
        }
        return ready;
    }

    private static Timestamp later(Timestamp a, Timestamp b) {
        return b == null || (a != null && !b.after(a)) ? a : b;
    }

    /**
     * Writes back the dates of a residual proposed earlier in this run, now that this facility - its source - has
     * planned it: it starts on the ship date this plan gives and is required by that date walked forward by the legs.
     * The demands it serves at the destination are late before they are short (decision 2026-10-28, ruling 9): what
     * this plan covers within the horizon is not short, and only what it cannot cover by the horizon's end stays
     * short, the demand needing it latest first; each demand is late, on its own pegging, when the arrival falls after
     * its own ideal date, short or not (ruling 14, {@link MrpPegging#residualOutcome}). The destination's receipt
     * event moves with it, late when any of them is. Until now the requirement and its pegging carried the
     * destination's estimate, short for the whole quantity.
     *
     * <p>Only a change is written: a run that finds the same dates writes nothing. A failed read or write stops the
     * run with {@link MrpRunFailure}, since it has already ended the run's transaction. Approved residuals are never
     * re-dated: a planner has agreed to their dates.</p>
     *
     * <p>A re-date is never cascaded. A facility planning a residual it received does not search its own lanes for
     * the residual's product ({@link #searchesOwnProduct}), so that product is served from stock or made or bought
     * here, and a residual is always exactly one hop for its own product. The components this facility makes it from
     * are searched like any other (decision 2026-10-09, item 10), so one of them may itself arrive as a residual
     * from a facility planned later; when that facility re-dates it, the residual this facility ships is not
     * re-dated again, and keeps the date this plan gave it from the component's estimated arrival. A residual sent
     * to a source that could make it from its spare (item 11) needs no component from elsewhere, so this arises
     * only for one that fell back to the last candidate, or when this plan finds a part counted as spare already
     * taken by this facility's own production, which the destination could not see.</p>
     */
    private static void redateResidual(Delegator delegator, MrpTransferNetwork network, MrpTransferSearch.Legs legs,
            String facilityId, Demand demand, Timestamp ship, BigDecimal uncovered) {
        String requirementId = demand.getEventName();
        try {
            GenericValue requirement = EntityQuery.use(delegator).from("Requirement")
                    .where("requirementId", requirementId).queryOne();
            if (requirement == null || !MrpDraftPlan.STATUS_DRAFT.equals(requirement.getString("statusId"))) {
                return;
            }
            Timestamp arrival = legsForward(legs, network, facilityId, demand.getDestinationFacilityId(),
                    demand.getProductId(), ship);
            List<GenericValue> pegs = pegsOf(delegator, requirementId);
            Map<String, MrpPegging.PegOutcome> outcomes = MrpPegging.residualOutcome(pegs, arrival, uncovered);
            boolean pegsUnchanged = pegs.stream()
                    .allMatch(peg -> outcomes.get(peg.getString("peggingSeqId")).recordedOn(peg));
            Timestamp shippedBefore = requirement.getTimestamp("requirementStartDate");
            Timestamp arrivedBefore = requirement.getTimestamp("requiredByDate");
            if (sameMoment(shippedBefore, ship) && sameMoment(arrivedBefore, arrival) && pegsUnchanged) {
                return;
            }
            requirement.set("requirementStartDate", ship);
            requirement.set("requiredByDate", arrival);
            requirement.store();
            boolean late = false;
            for (GenericValue peg : pegs) {
                MrpPegging.PegOutcome outcome = outcomes.get(peg.getString("peggingSeqId"));
                late = late || outcome.late();
                if (!outcome.recordedOn(peg)) {
                    boolean wasShort = "Y".equals(peg.getString("isShort"));
                    outcome.applyTo(peg);
                    peg.store();
                    holdTransferConstraint(delegator, peg, demand.getProductId(), wasShort);
                }
            }
            if (Debug.verboseOn()) {
                Debug.logVerbose("executeConstrainedMrp: residual " + requirementId + " re-dated by its source "
                        + facilityId + ": ships " + shippedBefore + " -> " + ship + ", arrives " + arrivedBefore
                        + " -> " + arrival + ", late " + late, MODULE);
            }
            moveReceiptEvent(delegator, requirement, facilityId, arrival, late);
        } catch (GenericEntityException e) {
            // A failed read or write has already marked the whole run's transaction - the whole group cycle's - for
            // rollback, so the plan cannot be kept: stop now, with the reason, as a failed run header does, rather
            // than plan on and fail at commit without one.
            Debug.logError(e, "executeConstrainedMrp: could not write the dates of " + facilityId
                    + "'s plan back onto residual " + requirementId, MODULE);
            throw new MrpRunFailure("ManufacturingMrpTransferResidualNotRedated", UtilMisc.toMap(
                    "facilityId", facilityId, "requirementId", requirementId, "errorString", e.getMessage()));
        }
    }

    /**
     * Moves the destination's proposed receipt for a re-dated residual to its new arrival. The event is found by
     * the requirement it names - persist names a transfer receipt {@code *requirementId (ship date)*} - among the
     * destination's proposed transfer receipts of the product. Where it was merged with another requirement's
     * receipt on the same date, only this requirement's quantity and name are taken out of it. An event that cannot
     * be matched with certainty is left where it is, and the run says so in its verbose log.
     */
    private static void moveReceiptEvent(Delegator delegator, GenericValue requirement, String source,
            Timestamp arrival, boolean late) throws GenericEntityException {
        String requirementId = requirement.getString("requirementId");
        String destination = requirement.getString("facilityId");
        String productId = requirement.getString("productId");
        BigDecimal quantity = requirement.getBigDecimal("quantity");
        List<GenericValue> named = EntityQuery.use(delegator).from("MrpEvent")
                .where("facilityId", destination, "productId", productId, "mrpEventTypeId", "PROP_TRANSFER_RECP",
                        "mrpModeEnumId", MrpServices.MODE_CONSTRAINED).queryList().stream()
                .filter(event -> ReceiptName.split(event.getString("eventName"), requirementId) != null)
                .collect(Collectors.toList());
        GenericValue event = named.size() == 1 ? named.get(0) : null;
        ReceiptName name = event == null ? null : ReceiptName.split(event.getString("eventName"), requirementId);
        BigDecimal eventQuantity = event == null ? null : eventQuantity(event.getDouble("quantity"));
        if (name == null || eventQuantity == null || compareQuantities(eventQuantity, quantity) < 0) {
            if (Debug.verboseOn()) {
                Debug.logVerbose("executeConstrainedMrp: the receipt of residual " + requirementId + " at "
                        + destination + " could not be matched (" + named.size() + " candidate event(s)), so it"
                        + " keeps its earlier date", MODULE);
            }
            return;
        }
        if (name.isAlone()) {
            if (compareQuantities(eventQuantity, quantity) != 0) {
                if (Debug.verboseOn()) {
                    Debug.logVerbose("executeConstrainedMrp: the receipt of residual " + requirementId + " at "
                            + destination + " carries " + eventQuantity + " rather than " + quantity
                            + ", so it keeps its earlier date", MODULE);
                }
                return;
            }
            event.remove();
        } else {
            // Merged with another receipt on the same date: take this requirement's share and its name out.
            event.set("quantity", eventQuantity.subtract(quantity).doubleValue());
            event.set("eventName", name.rest());
            event.store();
        }
        InventoryEventPlannedServices.createOrUpdateMrpEvent(UtilMisc.<String, Object>toMap(
                "mrpId", event.getString("mrpId"), "productId", productId, "eventDate", arrival,
                "mrpEventTypeId", "PROP_TRANSFER_RECP"), quantity, destination, source,
                "*" + requirementId + " (" + requirement.getTimestamp("requirementStartDate") + ")*", late,
                MrpServices.MODE_CONSTRAINED, delegator);
    }

    /**
     * One requirement's part of a proposed transfer receipt's event name. Persist names a transfer receipt
     * {@code *requirementId (ship date)*}, and an event merged with others on the same key joins their names with
     * {@code ", "}. The part is matched on {@code *requirementId (}, so one id is never taken for a longer one that
     * starts with it.
     *
     * @param segment this requirement's part of the name, {@code *requirementId (ship date)*}
     * @param rest the name with that part and its separator taken out; empty when the event is this one alone
     */
    record ReceiptName(String segment, String rest) {

        /** The requirement's part of the name and what is left without it; null when the name holds no such part. */
        static ReceiptName split(String eventName, String requirementId) {
            if (eventName == null || requirementId == null) {
                return null;
            }
            int at = eventName.indexOf("*" + requirementId + " (");
            int end = at < 0 ? -1 : eventName.indexOf(")*", at);
            if (end < 0) {
                return null;
            }
            String before = eventName.substring(0, at);
            String after = eventName.substring(end + 2);
            if (before.endsWith(", ")) {
                before = before.substring(0, before.length() - 2);
            } else if (after.startsWith(", ")) {
                after = after.substring(2);
            }
            return new ReceiptName(eventName.substring(at, end + 2), before + after);
        }

        /** Whether the event names this requirement only, rather than a merge of several receipts. */
        boolean isAlone() {
            return rest.isEmpty();
        }
    }

    /**
     * An MrpEvent's quantity, which is stored as a floating-point number, read as the decimal it was written from.
     * {@code getBigDecimal} would expand the double exactly, so 1.2 would read as 1.1999999999999999555... and never
     * equal the requirement's 1.2.
     */
    static BigDecimal eventQuantity(Double stored) {
        return stored == null ? null : BigDecimal.valueOf(stored);
    }

    /**
     * Compares quantities as an event and a requirement record them: equal within {@link #QUANTITY_TOLERANCE}, since
     * a merged event's quantity is a sum of doubles (0.1 + 0.2 is 0.30000000000000004).
     */
    static int compareQuantities(BigDecimal a, BigDecimal b) {
        BigDecimal difference = a.subtract(b);
        return difference.abs().compareTo(QUANTITY_TOLERANCE) <= 0 ? 0 : difference.signum();
    }

    /** Two dates to the second, as a database may store them; two missing dates are the same. */
    private static boolean sameMoment(Timestamp a, Timestamp b) {
        return a == null ? b == null : b != null && Math.abs(a.getTime() - b.getTime()) < 1000L;
    }

    /**
     * Writes the gap back onto the pegging of the surplus transfer it belongs to - approved, or proposed earlier in
     * this run - and clears it when there is none (§6.2). The gap is split across the demands the transfer serves at
     * its destination, the one needing it latest short first ({@link MrpPegging#splitShortfall}), so the demand
     * needing it first keeps what could be sent. A demand left short has the transfer recorded as what held it back.
     * Stored only where it changes, so a run that finds the same gap as the last one writes nothing.
     *
     * <p>A transfer requirement made by hand has no pegging, so its gap is reported in the run's messages only.</p>
     *
     * <p>A failed read or write stops the run with {@link MrpRunFailure}, as a failed re-date does: it has already
     * marked the run's transaction for rollback, so the plan could not be kept.</p>
     */
    static void recordOutboundGap(Delegator delegator, String facilityId, String requirementId, String productId,
            BigDecimal gap) {
        try {
            List<GenericValue> pegs = pegsOf(delegator, requirementId);
            Map<String, BigDecimal> unmetBySeq = MrpPegging.splitShortfall(pegs, gap);
            for (GenericValue peg : pegs) {
                BigDecimal unmet = unmetBySeq.get(peg.getString("peggingSeqId"));
                boolean shorted = unmet.signum() > 0;
                String isShort = shorted ? "Y" : "N";
                BigDecimal stored = peg.getBigDecimal("unmetQuantity");
                boolean unmetUnchanged = shorted ? stored != null && stored.compareTo(unmet) == 0 : stored == null;
                if (isShort.equals(peg.getString("isShort")) && unmetUnchanged) {
                    continue;
                }
                boolean wasShort = "Y".equals(peg.getString("isShort"));
                peg.set("isShort", isShort);
                peg.set("unmetQuantity", shorted ? unmet : null);
                peg.store();
                holdTransferConstraint(delegator, peg, productId, wasShort);
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "executeConstrainedMrp: could not record the gap of " + facilityId
                    + " on transfer requirement " + requirementId, MODULE);
            throw new MrpRunFailure("ManufacturingMrpTransferGapNotRecorded", UtilMisc.toMap(
                    "facilityId", facilityId, "requirementId", requirementId, "errorString", e.getMessage()));
        }
    }

    /** The pegging rows of a requirement, in the order they were written. */
    private static List<GenericValue> pegsOf(Delegator delegator, String requirementId) throws GenericEntityException {
        return EntityQuery.use(delegator).from(MrpPegging.ENTITY).where("requirementId", requirementId)
                .orderBy("peggingSeqId").queryList();
    }

    /**
     * Keeps a transfer requirement's pegging row carrying a {@link MrpConstraint#TRANSFER} constraint exactly while
     * the demand it serves is short or late on it, as the transfer's source has just found it.
     *
     * <p>The constraint added is the demand's main one when the demand has none, or when the main one only made it
     * late and the transfer cut its quantity (decision 2026-10-28, ruling 8); the one it displaces stays, not main.
     * When the constraint taken off was the main one, the main one is chosen again from the rest of the demand's
     * pegging in that run ({@link MrpPegging#chooseMainAgain}).</p>
     *
     * <p>A constraint that stays because the demand is still held back is weighed again when the demand turns from
     * short to late or back, since a cut and a delay rank differently ({@link MrpPegging#mainAfterTransferChange}).</p>
     *
     * @param wasShort whether the pegging row was short before the change just stored on it
     */
    private static void holdTransferConstraint(Delegator delegator, GenericValue peg, String productId,
            boolean wasShort) throws GenericEntityException {
        MrpConstraint transfer = MrpConstraint.transfer(productId);
        boolean held = "Y".equals(peg.getString("isShort")) || "Y".equals(peg.getString("isLate"));
        List<GenericValue> rows = constraintsOf(delegator, peg);
        GenericValue recorded = rows.stream().filter(row -> MrpPegging.records(row, transfer)).findFirst()
                .orElse(null);
        if (held && recorded != null) {
            if (wasShort != "Y".equals(peg.getString("isShort"))) {
                weighMainAgain(delegator, peg, recorded, wasShort);
            }
            return;
        }
        if (held == (recorded != null)) {
            return;
        }
        List<MrpPegging.PeggedConstraint> demandRows = demandConstraints(delegator, peg);
        if (held) {
            MrpPegging.PeggedConstraint main = demandRows.stream().filter(MrpPegging.PeggedConstraint::isMain)
                    .findFirst().orElse(null);
            boolean takesMain = MrpPegging.transferTakesMain("Y".equals(peg.getString("isShort")),
                    main == null ? null : main.peg());
            if (takesMain && main != null) {
                GenericValue displaced = (GenericValue) main.constraint();
                displaced.set("isPrimary", "N");
                displaced.store();
            }
            delegator.create(MrpPegging.CONSTRAINT_ENTITY,
                    MrpPegging.constraintRow(peg, MrpPegging.nextConstraintSeq(rows), transfer, takesMain));
            return;
        }
        recorded.remove();
        if ("Y".equals(recorded.getString("isPrimary"))) {
            demandRows.removeIf(row -> MrpPegging.sameConstraintRow(row.constraint(), recorded));
            MrpPegging.PeggedConstraint next = MrpPegging.chooseMainAgain(demandRows);
            if (next != null) {
                GenericValue nextRow = (GenericValue) next.constraint();
                nextRow.set("isPrimary", "Y");
                nextRow.store();
            }
        }
    }

    /**
     * Moves a demand's main constraint where {@link MrpPegging#mainAfterTransferChange} puts it, once a transfer
     * that still holds the demand back has turned it from short to late or back.
     */
    private static void weighMainAgain(Delegator delegator, GenericValue peg, GenericValue recorded, boolean wasShort)
            throws GenericEntityException {
        List<MrpPegging.PeggedConstraint> demandRows = demandConstraints(delegator, peg);
        MrpPegging.PeggedConstraint transferRow = demandRows.stream()
                .filter(row -> MrpPegging.sameConstraintRow(row.constraint(), recorded)).findFirst().orElse(null);
        if (transferRow == null) {
            return;
        }
        MrpPegging.PeggedConstraint main = demandRows.stream().filter(MrpPegging.PeggedConstraint::isMain)
                .findFirst().orElse(null);
        MrpPegging.PeggedConstraint next = MrpPegging.mainAfterTransferChange(transferRow, wasShort, demandRows);
        if (next == null || next == main) {
            return;
        }
        if (main != null) {
            GenericValue mainRow = (GenericValue) main.constraint();
            mainRow.set("isPrimary", "N");
            mainRow.store();
        }
        GenericValue nextRow = (GenericValue) next.constraint();
        nextRow.set("isPrimary", "Y");
        nextRow.store();
    }

    /** The constraint rows of one pegging row, in the order they were written. */
    private static List<GenericValue> constraintsOf(Delegator delegator, GenericValue peg)
            throws GenericEntityException {
        return EntityQuery.use(delegator).from(MrpPegging.CONSTRAINT_ENTITY)
                .where("requirementId", peg.getString("requirementId"), "peggingSeqId", peg.getString("peggingSeqId"))
                .orderBy("constraintSeqId").queryList();
    }

    /**
     * Every constraint row of the demand a pegging row serves, across that demand's pegging in the run that planned
     * it - the rows sharing its run and planning sequence - each with its pegging row and its depth in the plan.
     */
    private static List<MrpPegging.PeggedConstraint> demandConstraints(Delegator delegator, GenericValue peg)
            throws GenericEntityException {
        List<GenericValue> demandPegs = peg.get("mrpId") == null || peg.get("planningSequenceNum") == null
                ? UtilMisc.toList(peg)
                : EntityQuery.use(delegator).from(MrpPegging.ENTITY).where("mrpId", peg.getString("mrpId"),
                        "planningSequenceNum", peg.get("planningSequenceNum")).queryList();
        List<MrpPegging.PeggedConstraint> constraints = new LinkedList<>();
        for (GenericValue demandPeg : demandPegs) {
            int depth = MrpPegging.depthOf(demandPeg, demandPegs);
            for (GenericValue row : constraintsOf(delegator, demandPeg)) {
                constraints.add(new MrpPegging.PeggedConstraint(demandPeg, row, depth));
            }
        }
        return constraints;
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
            List<GenericValue> pegging, String mrpId, String mrpRuleId, String facilityGroupId, boolean simulation,
            Timestamp now, Set<String> stocked, List<Object> msgResult, PhaseTimer timer) {
        int count = 0;
        Map<String, String> requirementIdByProduct = new HashMap<>();
        for (SupplyOrder so : plan.getSupplyOrders()) {
            if (so.getMerged() != null) {
                // A part of a requirement merged across demands (OFBIZ-13832): its pegging names the merged one, which
                // is written, with its one receipt, once the facility is planned.
                requirementIdByProduct.put(so.getProductId(), so.getMerged().getPlaceholderId());
                continue;
            }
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
                requirementId = createRequirement(locale, dispatcher, userLogin, facilityId,
                        requirementFields(so, requiredByDate), mrpRuleId, facilityGroupId, simulation);
                timer.mark(PhaseTimer.REQUIREMENTS);
            } else {
                recordNotStocked(delegator, mrpId, so.getProductId(), facilityId, now);
            }
            if (requirementId != null) {
                count++;
                requirementIdByProduct.put(so.getProductId(), requirementId);
                if (so.isManufactured()) {
                    // What each routing task was booked on, written with the pegging once the facility is planned.
                    pegging.addAll(MrpRequirementResources.rows(delegator, requirementId, so.getResourceBookings()));
                }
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
            // A transfer's start is held at the run, never before it, so the start-before-now rule could never flag
            // it: its own lateness - arriving after the need date - is what the receipt carries (design 9.1).
            boolean late = so.isTransfer() ? so.isLate() : startDate != null && startDate.compareTo(now) < 0;
            String eventName = (requirementId != null)
                    ? "*" + requirementId + " (" + startDate + ")*" : null;
            String eventType = so.isTransfer() ? "PROP_TRANSFER_RECP"
                    : (so.isManufactured() ? "PROP_MANUF_O_RECP" : "PROP_PUR_O_RECP");
            recordMrpEvent(locale, delegator, mrpId, so.getProductId(), receiptDate, eventType,
                    so.getQuantity(), facilityId, so.getFacilityIdFrom(), eventName, late, msgResult);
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

    /**
     * Writes the requirements merged across demands (OFBIZ-13832), each once with one proposed receipt for its whole
     * quantity on its date, and puts the pegging rows of their parts on them.
     *
     * @return how many were written
     */
    private static int writeMergedRequirements(Locale locale, Delegator delegator, LocalDispatcher dispatcher,
            GenericValue userLogin, String facilityId, MrpRequirementMerges merges, List<GenericValue> pegging,
            String mrpId, String mrpRuleId, String facilityGroupId, boolean simulation, List<Object> msgResult,
            PhaseTimer timer) {
        int count = 0;
        Map<String, String> requirementIdByPlaceholder = new HashMap<>();
        for (MrpRequirementMerges.Merged merged : merges.requirements()) {
            timer.mark(PhaseTimer.PERSIST);
            String requirementId = createRequirement(locale, dispatcher, userLogin, facilityId, merged.fields(),
                    mrpRuleId, facilityGroupId, simulation);
            timer.mark(PhaseTimer.REQUIREMENTS);
            requirementIdByPlaceholder.put(merged.getPlaceholderId(), requirementId);
            if (requirementId == null) {
                continue;
            }
            count++;
            recordMrpEvent(locale, delegator, mrpId, merged.getProductId(), merged.getRequiredByDate(),
                    merged.isTransfer() ? "PROP_TRANSFER_RECP" : "PROP_PUR_O_RECP", merged.getQuantity(), facilityId,
                    merged.getFacilityIdFrom(), "*" + requirementId + " (" + merged.getStartDate() + ")*",
                    merged.isLate(), msgResult);
        }
        MrpPegging.placeOnRequirements(pegging, requirementIdByPlaceholder);
        return count;
    }

    /** The fields of the requirement a supply line raises, the ones every requirement of the run shares aside. */
    private static Map<String, Object> requirementFields(SupplyOrder so, Timestamp requiredByDate) {
        Map<String, Object> fields = new HashMap<>();
        fields.put("productId", so.getProductId());
        fields.put("requirementTypeId", so.isManufactured() ? "INTERNAL_REQUIREMENT" : "PRODUCT_REQUIREMENT");
        // The order quantity is this level's NET requirement (demand less on-hand), as classic MRP nets before
        // proposing an order, raised to the lot it is made or bought in. Capacity never shrinks it - it raises an
        // exception on the pegging instead. Storing only the producible amount would hide the size of the true
        // requirement.
        fields.put("quantity", so.getRequirementQuantity() != null ? so.getRequirementQuantity() : so.getQuantity());
        // requiredByDate carries the CONSTRAINED plan's answer - when this supply can actually be available -
        // so a delayed order shows its delayed date. When each demand it serves needed it, and whether it is late
        // for that demand, is on its pegging.
        fields.put("requiredByDate", so.getAvailableDate() != null ? so.getAvailableDate() : requiredByDate);
        if (so.getStartDate() != null) {
            fields.put("requirementStartDate", so.getStartDate());
        }
        // A transfer overrides the type and both dates set above for what is made or bought here.
        if (so.isTransfer()) {
            // The requirement is for the destination (facilityId), from its source, dated as OFBIZ-13462 dates
            // every requirement: started on the ship date, required by the achievable arrival - the ship date walked
            // forward by the source's days-to-ship and the pair's transit. The need date - now for an overdue or
            // undated demand - and whether it arrives late for it are on its pegging. A residual asks its source to
            // plan the whole quantity, Short on its pegging; its source re-dates it once planned.
            fields.put("requirementTypeId", "TRANSFER_REQUIREMENT");
            fields.put("facilityIdFrom", so.getFacilityIdFrom());
            fields.put("isXferResidual", so.isResidual() ? "Y" : "N");
            fields.put("requirementStartDate", so.getStartDate());
            fields.put("requiredByDate", so.getAvailableDate());
        }
        return fields;
    }

    private static String createRequirement(Locale locale, LocalDispatcher dispatcher, GenericValue userLogin,
            String facilityId, Map<String, Object> fields, String mrpRuleId, String facilityGroupId,
            boolean simulation) {
        // The run is already permitted: its requirements are written by the system user, as stock MRP's are.
        Map<String, Object> params = UtilMisc.toMap("userLogin",
                MrpRequirementServices.systemUserLogin(dispatcher.getDelegator()));
        params.putAll(fields);
        params.put("facilityId", facilityId);
        // A draft in a group run, until the run has planned every member and publishes the whole plan; otherwise
        // proposed, or simulated in a simulation (Scenario Planning).
        params.put("statusId", MrpDraftPlan.proposalStatus(facilityGroupId, simulation));
        params.put("isSimulation", simulation ? "Y" : "N");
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
            Debug.logError(e, "Error creating constrained requirement for " + fields.get("productId") + ": "
                    + e.getMessage(), MODULE);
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
     * Demand priority: the class a demand ranks as, in the order a planning rule asks for, then dated before
     * undated, then the earliest date it must be served here, ties broken by productId for a total, deterministic
     * order. Contended material and capacity go to the most urgent demand.
     *
     * <p>A null ladder means the engine's own order. Only the ORDER comes from the rule; which class a demand
     * belongs to is still the engine's decision, so nothing has to change where demands are collected. A transfer
     * requirement ranks as the demand it serves at its destination (ruling 17), and is dated by when it must leave
     * here, so it meets this facility's own demand of that class on the same terms.</p>
     */
    public static Comparator<Demand> byPriority(MrpDemandPriority ladder) {
        boolean datedFirst = ladder == null || ladder.isDatedFirst();
        return Comparator.comparingInt((Demand demand) -> ladder == null ? demand.getRankClass()
                        : ladder.rankOf(demand.getRankClass()))
                // Dated against undated, INSIDE the rank the key above already fixed - one class, or the classes
                // a rule ranks equally, whose demands then queue together by date. Placing it here rather than
                // before the rank is what makes "this never crosses a rank" a property of the sort rather than a
                // rule someone has to remember. A demand is undated when it carries no required-by date at all;
                // there is no separate category for it.
                .thenComparingInt(demand -> {
                    boolean undated = demand.getRequiredByDate() == null;
                    return undated == datedFirst ? 1 : 0;
                })
                .thenComparing(MrpConstrainedService::horizonDate, Comparator.nullsLast(Comparator.naturalOrder()))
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
        // Spaced, so a feature can insert a demand class without renumbering the others: transfers added two classes,
        // 40 and 50, and minimum stock and forecast moved to 60 and 70. With no rule they are the order demand is
        // served in. A rule names a class by its demand type, the MrpEventType its demand is recorded as
        // (MrpDemandPriority), never by these values, which are never persisted.
        /** Approved sales orders — a customer is waiting, so they outrank everything. */
        public static final int PRIORITY_SALES_ORDER = 10;
        /** Components an open production run will consume: work already on the floor has first call on parts. */
        public static final int PRIORITY_PRODUCTION_RUN = 20;
        /** Components an approved internal requirement will consume: released to make, but not yet started. */
        public static final int PRIORITY_INTERNAL_REQUIREMENT = 30;
        /** Inventory Transfers already in flight out of the facility. Their stock is committed to a movement, so
         *  it is deducted up front rather than planned as a demand; the class names them in a rule's ladder, and a
         *  source ranks them ahead of every transfer requirement it is asked for. */
        public static final int PRIORITY_TRANSFER_OUT = 40;
        /** Transfer requirements on the facility as their source - approved, or proposed earlier in the same run
         *  by a facility planned before it, surplus and residual alike. Each ranks as the demand it serves at its
         *  destination (ruling 17), a store's sales order as a sales order here and its replenishment as minimum
         *  stock, dated by when it must leave. Only one with no such demand, made by hand, ranks at this class:
         *  after the facility's own customer orders and production and immediately above topping its own stock up.
         *  A rule's ladder naming this class is also what lets the facility serve transfers at all. */
        public static final int PRIORITY_TRANSFER_REQ = 50;
        /** Below-minimum replenishment: the buffer is rebuilt from what committed demand leaves behind. */
        public static final int PRIORITY_SAFETY_STOCK = 60;
        /** Unconsumed sales forecast: planned last, since nothing has committed to it yet. */
        public static final int PRIORITY_FORECAST = 70;

        private final String productId;
        private final BigDecimal quantity;
        private final Timestamp requiredByDate;
        private final String mrpEventTypeId;
        private final String eventName;
        private final int priorityClass;
        /** The class the demand ranks as: its own, or for a transfer requirement the demand it serves (ruling 17). */
        private int rankClass;
        /** For a transfer requirement: the demand types it serves at its destination; empty for any other demand. */
        private Set<String> originTypes = Set.of();
        private final boolean consumingOnly;
        /** When to plan it, where that differs from the date it is sorted by; null means the same date. */
        private Timestamp planningDate;
        /** For a transfer requirement on this facility as its source: the facility it goes to. */
        private String destinationFacilityId;
        /** A residual proposed earlier in this run, whose dates are written back once it is planned here. */
        private boolean redatedWhenPlanned;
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
            this(productId, quantity, requiredByDate, mrpEventTypeId, eventName, priorityClass, false);
        }

        /**
         * A demand that may be consuming-only: a surplus transfer draws on what the facility can spare
         * and records a gap as short, but never raises a purchase or production run requirement here — a source
         * never buys or builds for someone else's surplus transfer (design §2.5, §6.2).
         */
        public Demand(String productId, BigDecimal quantity, Timestamp requiredByDate, String mrpEventTypeId,
                String eventName, int priorityClass, boolean consumingOnly) {
            this.productId = productId;
            this.quantity = quantity;
            this.requiredByDate = requiredByDate;
            this.mrpEventTypeId = mrpEventTypeId;
            this.eventName = eventName;
            this.priorityClass = priorityClass;
            this.rankClass = priorityClass;
            this.consumingOnly = consumingOnly;
        }

        /**
         * A transfer requirement on this facility as its source, class 50. Sorted by the date
         * the destination needs it, so every transfer on the source is served in need order; planned on the date it
         * must leave here.
         *
         * @param needBy the destination's need date - the sort date
         * @param shipBy when it must leave this facility - the date it is planned and recorded on
         * @param requirementId the transfer requirement, which names the demand's events
         * @param consumingOnly true for a surplus transfer, which only draws on stock
         * @param redatedWhenPlanned true for a residual proposed earlier in this run, re-dated once planned here
         * @param originTypes the demand types it serves at its destination; empty for one made by hand. Ranked as
         *        the most urgent of them in the engine's own order until a rule's ladder ranks it
         */
        static Demand transferRequirement(String productId, BigDecimal quantity, Timestamp needBy, Timestamp shipBy,
                String requirementId, String destinationFacilityId, boolean consumingOnly,
                boolean redatedWhenPlanned, Set<String> originTypes) {
            Demand demand = new Demand(productId, quantity, needBy, "TRANSFER_REQ_REQ", requirementId,
                    PRIORITY_TRANSFER_REQ, consumingOnly);
            demand.originTypes = originTypes == null ? Set.of() : Collections.unmodifiableSet(originTypes);
            demand.originTypes.stream().map(MrpDemandPriority::classOf).filter(Objects::nonNull)
                    .min(Integer::compare).ifPresent(demand::rankAs);
            demand.planningDate = shipBy;
            demand.destinationFacilityId = destinationFacilityId;
            demand.redatedWhenPlanned = redatedWhenPlanned;
            // What this facility raises for it - for a residual it plans - is pegged to the transfer requirement.
            demand.peggingIdentity = MrpPegging.fromRequirement(requirementId);
            return demand;
        }

        /**
         * A transfer requirement serving no demand the engine plans, one made by hand: it ranks as a transfer
         * requirement.
         */
        static Demand transferRequirement(String productId, BigDecimal quantity, Timestamp needBy, Timestamp shipBy,
                String requirementId, String destinationFacilityId, boolean consumingOnly,
                boolean redatedWhenPlanned) {
            return transferRequirement(productId, quantity, needBy, shipBy, requirementId, destinationFacilityId,
                    consumingOnly, redatedWhenPlanned, Set.of());
        }

        /** When to plan the demand, where that differs from the date it is sorted by; null when it does not. */
        public Timestamp getPlanningDate() {
            return planningDate;
        }

        /** The destination of a transfer requirement this facility is the source of; null for any other demand. */
        public String getDestinationFacilityId() {
            return destinationFacilityId;
        }

        /** Whether this is a residual proposed earlier in this run, whose dates follow this facility's plan. */
        public boolean isRedatedWhenPlanned() {
            return redatedWhenPlanned;
        }

        /** Whether this demand only draws on stock and never raises a requirement of its own. */
        public boolean isConsumingOnly() {
            return consumingOnly;
        }

        /** Which class of demand this is; lower plans first, dates breaking ties inside a class. */
        public int getPriorityClass() {
            return priorityClass;
        }

        /**
         * The class the demand ranks as: its own, except for a transfer requirement, which ranks as the demand it
         * serves at its destination (ruling 17). Only the order uses it; what the demand is - consuming-only, a
         * residual, how it is recorded - stays with its priority class.
         */
        public int getRankClass() {
            return rankClass;
        }

        /** Rank the demand as another class: a transfer requirement, as the demand it serves. */
        void rankAs(int rankClass) {
            this.rankClass = rankClass;
        }

        /** For a transfer requirement: the demand types it serves at its destination; empty for any other demand. */
        public Set<String> getOriginTypes() {
            return originTypes;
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
