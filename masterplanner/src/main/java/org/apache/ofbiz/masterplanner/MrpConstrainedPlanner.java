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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilGenerics;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.manufacturing.bom.BOMNode;
import org.apache.ofbiz.manufacturing.bom.BOMTree;
import org.apache.ofbiz.manufacturing.jobshopmgt.ProductionRun;
import org.apache.ofbiz.masterplanner.MrpBottleneckSizer.ConstraintNode;
import org.apache.ofbiz.masterplanner.MrpBottleneckSizer.SizingResult;
import org.apache.ofbiz.masterplanner.MrpCapacityContext.OrderSchedule;
import org.apache.ofbiz.masterplanner.MrpCapacityContext.TaskLoad;
import org.apache.ofbiz.manufacturing.techdata.TechDataServices;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.LocalDispatcher;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * Order-based constrained planner — gather, size, and commit one demand.
 *
 * <p>{@link #planDemand} explodes the demand's full BOM/routing tree once, sizes the finished good to its
 * binding bottleneck ({@link MrpBottleneckSizer}), then <b>commits</b> at the feasible quantity: it consumes
 * the material ledger for purchased nodes and the capacity ledger for manufactured nodes (via
 * {@link MrpCapacityContext#scheduleOrder}), and returns the resulting supply plan — manufactured supply
 * requirements plus a purchase requirement for each raw's unmet requirement. The plan is
 * returned as data; the driver persists it. Because the whole tree is resolved together, the finished good is
 * sized knowing every downstream constraint — cascade is solved by construction, no iteration.</p>
 */
public final class MrpConstrainedPlanner {

    private static final String MODULE = MrpConstrainedPlanner.class.getName();
    /** Prefix marking a level capped by one of its components, so the constraint can be traced to its origin. */
    private static final String CAPPED_BY_COMPONENT = "component ";
    /** Why a level bound its demand: it ran out of machine time, of material, or no cause could be traced. */
    public static final String CAPACITY = "capacity";
    public static final String MATERIAL = "material";
    public static final String DEMAND = "demand";
    private static final int QTY_SCALE = MrpBottleneckSizer.QTY_SCALE;
    /** Added to a chain's units before rounding down, so a quantity that fits exactly is not lost to floating point. */
    private static final double CHAIN_ROUNDING = 1e-6;
    private static final long MILLIS_PER_CALENDAR_DAY = 24L * 60L * 60L * 1000L;
    /** One working day, matching how the classic engine converts lead-time days for calendar walks. */
    private static final long MILLIS_PER_WORK_DAY = 8L * 60L * 60L * 1000L;

    private final Delegator delegator;
    private final LocalDispatcher dispatcher;
    private final GenericValue userLogin;
    private final MrpMaterialLedger materialLedger;
    private final MrpCapacityContext capacityContext;
    private final Timestamp referenceDate;
    /** The Planning Rule setting MRS_USE_ALT_RES: whether routing tasks may run on their alternate resources. */
    private boolean useAlternateResources;
    /** The Planning Rule setting MRS_SPLIT_ALT_RES, in force only together with MRS_USE_ALT_RES. */
    private boolean splitAmongAlternates;
    /** The moment a routing task's resource rows must be in force at. */
    private Timestamp resourcesAsOf = UtilDateTime.nowTimestamp();
    /** Each routing task's options, by its workEffortId, read once a run. */
    private final Map<String, List<MrpTaskResources.Option>> optionsByTask = new HashMap<>();

    // ProductPlan freeze layer: invariant structure resolved once per run and reused across demands, so
    // repeated per-demand explosions are arithmetic — never re-driving BOMTree / getProductRouting. Only
    // structure is frozen; material and capacity remain live ledger state read per demand.
    private final Map<String, List<FrozenNode>> bomCache = new HashMap<>();
    private final Map<String, List<GenericValue>> routingTasksCache = new HashMap<>();
    /** Each manufactured product's PROD_YIELD rows on its routing and operations, read with its routing tasks. */
    private final Map<String, MrpYieldRows> yieldRowsByProduct = new HashMap<>();
    /** A product's planned yield in one yield period ({@link #yieldPeriod}), picked from its rows. */
    private final Map<String, RoutingYield> yieldByProductAndPeriod = new HashMap<>();
    /** The moments after the run date at which any planned yield starts or ends, in order; read once, on first use. */
    private List<Long> yieldChanges;
    /**
     * The date the planned yields of the order being planned are read on: its demand's due date, never before the run
     * date, so a dated yield row applies to the orders needed while it is in effect. The run date outside a demand.
     */
    private Timestamp yieldDate;
    /** PROD_YIELD rows whose value is out of range, as "workEffortId / productId", planned at 100% and reported. */
    private final Set<String> invalidYields = new LinkedHashSet<>();

    private final String facilityId;
    /** Supplier lead time per product, resolved once per run (part of the freeze layer). */
    private final Map<String, Integer> supplierLeadTimeCache = new HashMap<>();
    /** Whether a product has any supplier at all, resolved once per run. */
    private final Map<String, Boolean> hasSupplierCache = new HashMap<>();
    /** Supplier minimum order quantity per product (null value = none on file), resolved once per run. */
    private final Map<String, BigDecimal> minimumOrderQuantityCache = new HashMap<>();
    /** The multiple the supplier sells each product in (null value = none on file), read with the minimum. */
    private final Map<String, BigDecimal> orderQtyIncrementsCache = new HashMap<>();
    /** The facility's minimum lot per product (null value = none on file), resolved once per run. */
    private final Map<String, BigDecimal> reorderQuantityCache = new HashMap<>();
    /** The destination's transfer search, set only when its rule proposes transfers; null means none (§5.1). */
    private MrpTransferSearch transferSearch;
    /** The products the facility stocks (ProductFacility rows), the only ones a transfer is searched for. */
    private Set<String> stockedProducts = Collections.emptySet();
    /** Component substitution, set only when the facility's rule allows it; null means none (OFBIZ-13794). */
    private MrpSubstitution substitution;
    /** The substitutions made since the service last took them, for its events and messages. */
    private final List<MrpSubstitution.Use> substitutionUses = new ArrayList<>();
    /** Requirement aggregation, set only when the facility's rule merges requirements; null means none (OFBIZ-13832). */
    private MrpRequirementMerges merges;
    /** Whether the facility's rule honours the planning time fences ({@link MrpTimeFence}); off means none is read. */
    private boolean honoursTimeFences;
    /** The facility's production fence while honoured; null when there is none. */
    private MrpTimeFence.Fence productionFence;
    /** The purchasing fence per product, read once per run; a null value means none. */
    private final Map<String, MrpTimeFence.Fence> purchaseFenceCache = new HashMap<>();

    public MrpConstrainedPlanner(Delegator delegator, LocalDispatcher dispatcher, GenericValue userLogin,
            MrpMaterialLedger materialLedger, MrpCapacityContext capacityContext, Timestamp referenceDate,
            String facilityId) {
        this.delegator = delegator;
        this.dispatcher = dispatcher;
        this.userLogin = userLogin;
        this.materialLedger = materialLedger;
        this.capacityContext = capacityContext;
        this.referenceDate = referenceDate;
        this.yieldDate = referenceDate;
        this.facilityId = facilityId;
    }

    /**
     * Turns transfer sourcing on for this planner; the search is bound to the facility being planned. A facility
     * plans only what it stocks, so only those products are searched: a transfer of anything else would claim a
     * source's spare and book a receipt for material nobody will be asked to send.
     */
    public void setTransferSearch(MrpTransferSearch transferSearch, Set<String> stockedProducts) {
        this.transferSearch = transferSearch;
        this.stockedProducts = stockedProducts;
    }

    /**
     * Turns requirement aggregation on for this planner (OFBIZ-13832): the purchase and transfer requirements it
     * proposes for the products the facility stocks join the run's merged ones. A product it does not stock raises no
     * requirement here, so it is never merged.
     */
    public void setRequirementMerges(MrpRequirementMerges merges, Set<String> stockedProducts) {
        this.merges = merges;
        this.stockedProducts = stockedProducts;
    }

    /** Turns component substitution on for this planner (OFBIZ-13794). */
    public void setSubstitution(MrpSubstitution substitution) {
        this.substitution = substitution;
    }

    /**
     * Has this planner honour the planning time fences, as the facility's rule asks: a production run proposed here
     * starts no earlier than the facility's own production fence, and a purchase proposed here arrives no earlier than
     * the fence of the supplier whose lead time the run uses. Transfers are fenced by the transfer search, with the
     * fence of the lane they ship on. Never called when the rule does not honour them, so nothing is read then.
     *
     * @param productionFence the facility's production fence, null when it has none
     */
    public void honourTimeFences(MrpTimeFence.Fence productionFence) {
        this.honoursTimeFences = true;
        this.productionFence = productionFence;
    }

    /**
     * What one unit of the product needs of itself and of every component, from the bill of materials this planner
     * caches for the run, so adding up a run's needs up front reads no bill of materials twice.
     */
    public Map<String, BigDecimal> grossNeedPerUnit(String productId) {
        Map<String, BigDecimal> perUnit = new HashMap<>();
        for (FrozenNode node : frozenBom(productId)) {
            perUnit.merge(node.productId, node.ratioPerRootUnit, BigDecimal::add);
        }
        perUnit.putIfAbsent(productId, BigDecimal.ONE);
        return perUnit;
    }

    /** The substitutions made since the last call; the list is emptied. */
    public List<MrpSubstitution.Use> takeSubstitutionUses() {
        List<MrpSubstitution.Use> uses = new ArrayList<>(substitutionUses);
        substitutionUses.clear();
        return uses;
    }

    /**
     * How products are made, for the transfer search to decide which source can make a residual from its spare
     * (decision 2026-10-09, item 11). The bill of materials is the one this planner explodes, cached for the run,
     * and making is OFBiz's own production run estimate - each routing task's estimated time walked forward through
     * its machine's calendar, as a production run dates itself - without capacity: a source's machines are not
     * loaded until that source is planned.
     */
    public MrpTransferSearch.Making making() {
        return new MrpTransferSearch.Making() {
            @Override
            public List<MrpTransferSearch.Part> parts(String productId) {
                List<MrpTransferSearch.Part> parts = new ArrayList<>();
                for (FrozenNode node : frozenBom(productId)) {
                    parts.add(new MrpTransferSearch.Part(node.productId, node.parentProductId, node.depth,
                            node.ratioPerRootUnit, node.manufactured));
                }
                return parts;
            }

            @Override
            public Timestamp madeBy(String productId, BigDecimal quantity, Timestamp start) {
                List<GenericValue> tasks = cachedRoutingTasks(productId);
                List<TaskLoad> loads = buildTaskLoads(productId, tasks, startsFor(productId, quantity));
                Timestamp end = start;
                for (int i = 0; i < tasks.size(); i++) {
                    long millis = loads.get(i).getTotalTimeMillis();
                    if (millis <= 0L) {
                        continue;
                    }
                    GenericValue calendar = TechDataServices.getTechDataCalendar(tasks.get(i));
                    end = calendar == null ? new Timestamp(end.getTime() + millis)
                            : TechDataServices.addForward(calendar, end, millis);
                }
                return end;
            }
        };
    }

    /**
     * Book an already-approved production run requirement into the capacity ledger and report when it finishes.
     *
     * <p>An approved {@code INTERNAL_REQUIREMENT} is a decision already taken: it will be made, so it occupies
     * its machines before any of this run's proposals are sized against what is left. Its completion is derived
     * the same way a planned requirement's required-by date is — its routing's cycle time placed against the
     * machine calendar and whatever load is already committed — so the two dates mean the same thing and the
     * output can be netted from the moment it genuinely exists.</p>
     *
     * @return when the order finishes, or null when it books no trackable machine time (no routing, no machine)
     */
    public Timestamp bookApprovedProductionRunRequirement(String requirementId, String productId,
            BigDecimal quantity, Timestamp requiredByDate) {
        return withYieldsOn(requiredByDate, () -> bookApproved(requirementId, productId, quantity, requiredByDate));
    }

    private Timestamp bookApproved(String requirementId, String productId, BigDecimal quantity,
            Timestamp requiredByDate) {
        List<GenericValue> tasks = cachedRoutingTasks(productId);
        if (UtilValidate.isEmpty(tasks) || quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        // An approved requirement carries the units to start, so its operations are booked for those.
        List<TaskLoad> loads = buildTaskLoads(productId, tasks, quantity);
        Map<String, List<MrpTaskResources.Booking>> recorded = MrpRequirementResources.recorded(delegator,
                requirementId);
        if (!recorded.isEmpty()) {
            loads = pinnedTo(recorded, tasks, loads, productId, quantity);
        }
        OrderSchedule schedule = capacityContext.scheduleOrder(loads, requiredByDate);
        return schedule.getCompletionDate();
    }

    /**
     * An approved requirement's loads, each task the run recorded held to what it was planned on: an alternate
     * machine at its own time, the primary (or its group) as the routing names it, and every resource recorded
     * beside it, with no alternate of its own. A planner approving a requirement approves where it runs.
     *
     * @param tasks the routing tasks, in the order of {@code loads}
     * @param productId the product the requirement makes, whose routing's planned yield shares the starts out
     * @param starts the units the requirement starts
     */
    private List<TaskLoad> pinnedTo(Map<String, List<MrpTaskResources.Booking>> recorded, List<GenericValue> tasks,
            List<TaskLoad> loads, String productId, BigDecimal starts) {
        List<TaskLoad> pinned = new ArrayList<>();
        RoutingYield routingYield = yieldOf(productId);
        for (int i = 0; i < loads.size(); i++) {
            TaskLoad load = loads.get(i);
            GenericValue task = tasks.get(i);
            BigDecimal quantity = starts.multiply(routingYield.arrival(i)).setScale(QTY_SCALE, RoundingMode.HALF_UP);
            List<MrpTaskResources.Booking> rows = recorded.get(load.getWorkEffortId());
            if (rows == null || load.getFixedAssetId() == null) {
                pinned.add(load);
                continue;
            }
            List<TaskLoad.Alternative> shared = sharedAmong(rows, task, quantity, load);
            if (shared.size() > 1) {
                // Planned shared among several resources: re-booked on those, shared again where the rule splits.
                pinned.add(load.withAlternatives(shared));
                continue;
            }
            List<MrpTaskResources.Companion> companions = new ArrayList<>();
            String alternateId = null;
            for (MrpTaskResources.Booking b : rows) {
                if (MrpTaskResources.SIMULTANEOUS.equals(b.assocTypeId())) {
                    companions.add(new MrpTaskResources.Companion(b.fixedAssetId(), List.of()));
                } else if (MrpTaskResources.ALTERNATE.equals(b.assocTypeId()) && alternateId == null) {
                    alternateId = b.fixedAssetId();
                }
            }
            MrpTaskResources.Option option = new MrpTaskResources.Option(load.getFixedAssetId(), null, 0L, null, null,
                    companions);
            if (alternateId != null) {
                // The alternate's own times, as its row stands now; the task's when the row is gone.
                MrpTaskResources.Option row = null;
                for (MrpTaskResources.Option candidate : MrpTaskResources.optionsOf(delegator, task, resourcesAsOf,
                        true)) {
                    if (!candidate.isPrimary() && alternateId.equals(candidate.fixedAssetId())) {
                        row = candidate;
                    }
                }
                option = new MrpTaskResources.Option(alternateId, MrpTaskResources.ALTERNATE, 0L,
                        row == null ? null : row.setupMillis(), row == null ? null : row.perUnitMillis(), companions);
            }
            TaskLoad onIt = loadOn(task, option, quantity, load);
            pinned.add(onIt.withAlternatives(List.of(new TaskLoad.Alternative(option, onIt))));
        }
        return pinned;
    }

    /**
     * The options of a task an approved requirement recorded more than one machine on, a task shared among its
     * resources: the primary when it had a piece, then each alternate that had one, as the routing defines them now,
     * with their own times and the resources each needs beside it. Empty or a single option for any other task.
     */
    private List<TaskLoad.Alternative> sharedAmong(List<MrpTaskResources.Booking> rows, GenericValue task,
            BigDecimal quantity, TaskLoad primaryLoad) {
        Set<String> machines = new HashSet<>();
        boolean onPrimary = false;
        for (MrpTaskResources.Booking b : rows) {
            if (b.assocTypeId() == null) {
                onPrimary = true;
            } else if (MrpTaskResources.ALTERNATE.equals(b.assocTypeId())) {
                machines.add(b.fixedAssetId());
            }
        }
        List<TaskLoad.Alternative> shared = new ArrayList<>();
        if (machines.isEmpty()) {
            return shared;
        }
        for (MrpTaskResources.Option option : MrpTaskResources.optionsOf(delegator, task, resourcesAsOf, true)) {
            if (option.isPrimary() ? onPrimary : machines.contains(option.fixedAssetId())) {
                shared.add(new TaskLoad.Alternative(option, loadOn(task, option, quantity, primaryLoad)));
            }
        }
        return shared;
    }

    /**
     * What an approved production run requirement will draw from stock: its product's <b>immediate</b>
     * components, scaled to the requirement's quantity.
     *
     * <p>Only the first BOM level, because those are the parts the order itself consumes. Anything deeper is
     * reached through the ordinary explosion when those component demands are planned in their own right, so
     * taking the whole tree here would count the lower levels twice.</p>
     *
     * @param productId the product the requirement makes
     * @param starts the units the requirement starts, its quantity
     * @param requiredByDate the requirement's required-by date, which dates the planned yields
     * @return each immediate component and the quantity drawn, rounded up for a part counted in whole units
     */
    public Map<String, BigDecimal> approvedProductionRunRequirementComponents(String productId, BigDecimal starts,
            Timestamp requiredByDate) {
        return withYieldsOn(requiredByDate, () -> immediateComponents(productId, starts));
    }

    private Map<String, BigDecimal> immediateComponents(String productId, BigDecimal starts) {
        Map<String, BigDecimal> needs = new LinkedHashMap<>();
        if (starts == null || starts.compareTo(BigDecimal.ZERO) <= 0) {
            return needs;
        }
        // Its parts are consumed by the units reaching each operation, at the BoM's own quantity per unit.
        for (FrozenNode frozen : frozenBom(productId)) {
            if (frozen.depth != 1) {
                continue;
            }
            needs.merge(frozen.productId, partsDrawn(productId, starts, frozen.uses, frozen.consumingOperationId,
                    partsPerStart(frozen.perParentStart, frozen.ratioPerRootUnit, productId, BigDecimal.ONE,
                            frozen.consumingOperationId)), BigDecimal::add);
        }
        needs.replaceAll((partId, need) -> partsNeeded(partId, need).setScale(QTY_SCALE, RoundingMode.HALF_UP));
        return needs;
    }

    /**
     * Size and commit one demand: consume the material + capacity ledgers at the feasible quantity and return
     * the supply plan. Ledgers are mutated (this order's consumption is visible to later, lower-priority
     * demands); no entity rows are written here (the driver persists the returned plan).
     *
     * <p>A demand shipping to a customer also reserves the facility's outbound fulfilment leg: goods must be
     * finished {@code ProductFacility.daysToShip} <b>before</b> the promised ship date, so production is dated
     * against that earlier date. Replenishment demand (below-minimum stock) has no outbound leg — the goods only
     * need to reach stock.</p>
     *
     * @param shipsToCustomer true for sales-order ship demand
     */
    public DemandPlan planDemand(String productId, BigDecimal requestedQuantity, Timestamp dueDate,
            boolean shipsToCustomer) {
        return planDemand(productId, List.of(new MrpDemandBatches.Member(requestedQuantity, dueDate, shipsToCustomer)),
                dueDate, shipsToCustomer, true);
    }

    /**
     * As {@link #planDemand(String, BigDecimal, Timestamp, boolean)}, for the members of one batch planned as one
     * demand (OFBIZ-13788), choosing whether the product they are for may be sourced from other facilities. A residual
     * received from a destination is served from what this facility can spare and the rest made or bought here: its
     * product is never searched on this facility's own lanes, so a residual is always exactly one hop and never becomes
     * a chain. Off for this call's own product only; the components its plan explodes are searched like any other
     * component ({@link #searchesLevel}).
     *
     * <p>The batch is sized and scheduled as one demand for its members' quantities together, due at
     * {@code dueDate}, and each member gets its own peg at every level it has a share of. A demand planned on its own
     * is a batch of one and is planned and pegged exactly as without aggregation.</p>
     *
     * @param members the batch's members in member order
     * @param dueDate when the batch is due: its earliest member's own due moment
     * @param shipsToCustomer whether a member is a sales order, so the batch must be ready to ship by that moment
     * @param searchOwnProduct false to plan this demand's own product without the transfer search
     */
    public DemandPlan planDemand(String productId, List<MrpDemandBatches.Member> members, Timestamp dueDate,
            boolean shipsToCustomer, boolean searchOwnProduct) {
        // Every level of the demand is planned with the yields in effect on its due date.
        return withYieldsOn(dueDate, () -> planBatch(productId, members, dueDate, shipsToCustomer, searchOwnProduct));
    }

    private DemandPlan planBatch(String productId, List<MrpDemandBatches.Member> members, Timestamp dueDate,
            boolean shipsToCustomer, boolean searchOwnProduct) {
        // One member's own quantity is the requested quantity itself, so a demand planned alone plans as before.
        BigDecimal requestedQuantity = members.stream().map(MrpDemandBatches.Member::quantity)
                .reduce(BigDecimal::add).orElse(BigDecimal.ZERO);
        Timestamp productionDueDate = shipsToCustomer ? beforeOutboundShippingLeg(productId, dueDate) : dueDate;
        // Production cannot start before every component it needs is on site, so a level that turns out to be
        // unmakeable is dated from this gate: the earliest it could have begun.
        MaterialGate gate = earliestMaterialAvailability(productId, requestedQuantity);
        Timestamp materialGate = (gate == null) ? null : gate.date;
        List<PlanNode> nodes = gather(productId, requestedQuantity, productionDueDate, searchOwnProduct);
        SizingResult sizing = MrpBottleneckSizer.size(requestedQuantity, toConstraintNodes(nodes));
        BigDecimal feasible = sizing.getFeasibleQuantity();
        // When a node caps the demand, report the numbers behind its ceiling, so "why did it stop there?" is
        // answered directly instead of having to reconstruct it from calendars and earlier consumption.
        if (sizing.isLimited() && Debug.verboseOn()) {
            logBindingNode(nodes, sizing, productId, requestedQuantity, gate);
        }

        List<SupplyOrder> supply = new LinkedList<>();
        List<ComponentNeed> componentNeeds = new LinkedList<>();
        boolean late = false;
        List<ManufacturedRun> runs = new LinkedList<>();
        List<PurchaseNeed> purchases = new LinkedList<>();

        // Phase 1 - net against stock, then schedule this demand's own BOM levels in dependency order:
        // parents before their children (depth ascending), each child dated from the parent operation that
        // consumes it. This is the classic lead-time offset, applied WITHIN one demand: the run stays
        // order-by-order, not a level-by-level pass across demands.
        nodes.sort(Comparator.comparingInt(n -> n.depth));
        // Why each level was capped, filled as the caps are applied, so a shortage can name what ran out.
        Map<String, String> capReasons = new HashMap<>();
        Map<String, List<PlanNode>> childrenByParent = childrenByParent(nodes);
        // What each level can actually produce or obtain inside the fence, in its own units, so every level
        // carries its own shortage rather than inheriting one tree-wide number.
        Map<String, BigDecimal> producible = producibleByNode(nodes, capReasons, childrenByParent);
        // Each level's net requirement: gross demand net of on-hand stock applied below. This demand's share of the
        // level, and what its shortfall is measured against.
        Map<String, BigDecimal> netRequirement = new HashMap<>();
        // Each made level's order quantity: the net requirement raised to the facility's minimum lot.
        Map<String, BigDecimal> lotRequirement = new HashMap<>();
        Map<String, BigDecimal> lotStartsByProduct = new HashMap<>();
        // On-hand stock consumed per level, so a parent's cap can count stock as well as fresh production.
        Map<String, BigDecimal> stockApplied = new HashMap<>();
        Map<String, PlanNode> nodesByProduct = new HashMap<>();
        for (PlanNode node : nodes) {
            nodesByProduct.put(node.productId, node);
        }
        // Where each product's supply must be complete: the start of the parent operation consuming it.
        Map<String, Timestamp> neededBy = new HashMap<>();
        // When each use of a component listed at several operations of its parent starts, by operation.
        Map<String, Map<String, Timestamp>> useStarts = new HashMap<>();
        Map<String, Timestamp> supplyArrivalFloors = new HashMap<>();
        // For a component listed at several operations of its parent: when the stock and supply claimed for each use
        // land, by operation, as each use waits for its own share.
        Map<String, Map<String, Timestamp>> supplyArrivalByUse = new HashMap<>();
        for (PlanNode node : nodes) {
            BigDecimal nodeProducible = producible.getOrDefault(node.productId, BigDecimal.ZERO);
            // Net against stock and every firm receipt in the horizon first, so a product already on hand or
            // already coming is not made or bought twice. Capped by this level's demand, not by what it could make:
            // consuming supply that already exists needs no capacity. A receipt landing after this level would like
            // to start still counts; the consuming level is pushed out to it below and flagged.
            BigDecimal onHandBefore = materialLedger.available(node.productId);
            BigDecimal consumeStock = materialLedger.availableWithFirmSupply(node.productId)
                    .min(node.dependentDemand);
            if (consumeStock.compareTo(BigDecimal.ZERO) > 0 && node.uses != null) {
                // Claimed use by use, earliest operation first, so each use knows when its own share lands.
                List<BigDecimal> claims = MrpPartUse.claims(node.uses, op -> shareReaching(node.parentProductId, op),
                        node.dependentDemand);
                Map<String, Timestamp> arrivals = new HashMap<>();
                BigDecimal left = consumeStock;
                for (int i = 0; i < node.uses.size() && left.compareTo(BigDecimal.ZERO) > 0; i++) {
                    BigDecimal slice = i == node.uses.size() - 1 ? left : claims.get(i).min(left);
                    MrpMaterialLedger.Allocation alloc = materialLedger.allocate(node.productId, slice);
                    left = left.subtract(slice);
                    if (alloc.getLatestArrivalDate() != null) {
                        arrivals.put(node.uses.get(i).operationId(), alloc.getLatestArrivalDate());
                        supplyArrivalFloors.merge(node.productId, alloc.getLatestArrivalDate(),
                                MrpConstrainedPlanner::later);
                    }
                }
                supplyArrivalByUse.put(node.productId, arrivals);
            } else if (consumeStock.compareTo(BigDecimal.ZERO) > 0) {
                MrpMaterialLedger.Allocation alloc = materialLedger.allocate(node.productId, consumeStock);
                if (alloc.getLatestArrivalDate() != null) {
                    supplyArrivalFloors.put(node.productId, alloc.getLatestArrivalDate());
                }
            }
            BigDecimal remainingToSupply = nodeProducible.subtract(consumeStock).max(BigDecimal.ZERO);
            // The order quantity for this level: its gross demand net of the stock just applied, as classic MRP
            // nets before proposing an order. Capacity does not reduce it - the shortfall is reported separately -
            // so quantity minus unmetQuantity is what can actually be made.
            BigDecimal orderQuantity = node.dependentDemand.subtract(consumeStock).max(BigDecimal.ZERO);
            netRequirement.put(node.productId, orderQuantity);
            stockApplied.put(node.productId, consumeStock);
            // A component listed at several operations of its parent gives its stock to the earliest first, so its
            // supply is needed when the first operation the stock leaves short starts, and that operation governs
            // when its parent may start for parts still to come.
            if (node.uses != null && useStarts.containsKey(node.productId)) {
                MrpPartUse shortUse = MrpPartUse.firstShort(node.uses, op -> shareReaching(node.parentProductId, op),
                        node.dependentDemand, consumeStock);
                Timestamp shortStart = shortUse == null ? null
                        : useStarts.get(node.productId).get(shortUse.operationId());
                if (shortStart != null) {
                    neededBy.put(node.productId, shortStart);
                    node.consumingOperationId = shortUse.operationId();
                }
            }
            Timestamp nodeDueDate = neededBy.getOrDefault(node.productId, productionDueDate);
            // The gross demand this level places on the component, before netting. Recorded as an event so the
            // trail reconciles: on hand, minus what parents consume, plus proposed receipts. The finished good
            // itself is the demand, not a dependent one, so it is excluded.
            if (node.depth > 0 && nodeProducible.compareTo(BigDecimal.ZERO) > 0) {
                componentNeeds.add(new ComponentNeed(node.productId, nodeProducible, nodeDueDate,
                        node.parentProductId));
            }

            if (node.manufactured) {
                // A level is planned whenever stock leaves anything to make, EVEN IF it can make none of it: the
                // order quantity, not what capacity allows, decides that a requirement exists, so a blocked level
                // is still reported as short and still dates the components below it.
                if (orderQuantity.compareTo(BigDecimal.ZERO) > 0) {
                    // The lot is started in whole units enough for the planned yield; the plan itself counts the
                    // good units those starts deliver.
                    BigDecimal lotStarts = MrpLotSize.made(startsFor(node.productId, orderQuantity),
                            reorderQuantity(node.productId));
                    BigDecimal lotQuantity = goodFrom(node.productId, lotStarts);
                    lotRequirement.put(node.productId, lotQuantity);
                    lotStartsByProduct.put(node.productId, lotStarts);
                    boolean makesSomething = remainingToSupply.compareTo(BigDecimal.ZERO) > 0;
                    // Size the work by what it can make when it can make something, otherwise by what the order
                    // asked for, so a blocked level's dates still reflect the work it would have taken.
                    List<TaskLoad> loads = buildTaskLoads(node.productId, node.taskWorkEfforts,
                            makesSomething ? startsFor(node.productId, remainingToSupply) : lotStarts);
                    // Capacity is booked only for output that will actually happen. A blocked level is dated from
                    // the material gate - the earliest it could have begun - without reserving machine time it
                    // cannot use, which would deny a later demand capacity that is genuinely free.
                    BigDecimal runQuantity = remainingToSupply;
                    // How its work centers stand before it is booked, so a late level can name each one that was
                    // full or had no working time before the need, without its own booking counting against it.
                    List<MrpConstraint.WorkCenter> beforeNeed = capacityContext.workCentersBefore(loads,
                            nodeDueDate);
                    OrderSchedule schedule;
                    if (makesSomething) {
                        schedule = capacityContext.scheduleOrder(loads, nodeDueDate);
                        if (schedule.isHorizonExceeded()) {
                            // The routing does not fit before the fence, so none of it can be made this run. The
                            // finite scheduler has already handed its capacity back; re-date the level from the
                            // material gate so the requirement shows the work running past the fence and carries
                            // the whole quantity as unmet.
                            schedule = capacityContext.unbookedSchedule(loads, materialGate);
                            runQuantity = BigDecimal.ZERO;
                        }
                    } else {
                        schedule = capacityContext.unbookedSchedule(loads, materialGate);
                    }
                    ManufacturedRun run = new ManufacturedRun(node, runQuantity, schedule, nodeDueDate);
                    run.workCentersBeforeNeed = beforeNeed;
                    runs.add(run);
                    // Date this node's components from the IDEAL backward schedule — what the due date demands —
                    // rather than from the finite schedule, which may already have slipped. Dating off a slipped
                    // plan would re-baseline the promise and hide the procurement exception.
                    Map<String, Timestamp> needStarts = capacityContext.idealTaskStartDates(loads, nodeDueDate);
                    if (runQuantity.compareTo(BigDecimal.ZERO) > 0) {
                        // ...but never later than the work actually booked. A level due after the horizon is booked
                        // on its last day while the ideal asks for its parts only by the due day, so parts whose
                        // machine also works that last day were booked behind the level consuming them, which was
                        // then pushed past the horizon and the demand reported short although both fitted.
                        schedule.getTaskStartDates().forEach((taskId, start) -> {
                            if (start != null) {
                                needStarts.merge(taskId, start, MrpConstrainedPlanner::earlier);
                            }
                        });
                    }
                    recordComponentNeedDates(node, needStarts, earliest(needStarts, nodeDueDate), childrenByParent,
                            neededBy, useStarts);
                }
            } else if (merges != null && stockedProducts.contains(node.productId)) {
                // Allocation takes stock on hand first, and only stock on hand can hold a merged requirement's spare.
                PurchaseNeed part = mergedPurchase(node, consumeStock.min(onHandBefore), nodeDueDate);
                if (part != null) {
                    purchases.add(part);
                }
            } else {
                // Raise a purchase requirement for the raw's unmet requirement (its own demand minus the stock
                // available before this order). The demand is this level's dependent demand, exploded from what its
                // parent has to make - not the root demand scaled by the BOM ratio, which would buy parts for
                // production already covered by supply.
                BigDecimal shortfall = node.dependentDemand.subtract(node.availableBefore);
                if (shortfall.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal ordered = purchaseQuantity(node.productId, shortfall);
                    purchases.add(new PurchaseNeed(node.productId, ordered, nodeDueDate, shortfall));
                    // What a minimum order, a minimum lot or a rounding multiple buys over the shortfall is real
                    // stock once it lands, so hand the surplus to the ledger: later demands in this run consume it
                    // instead of each triggering another full order.
                    BigDecimal surplus = ordered.subtract(shortfall);
                    if (surplus.compareTo(BigDecimal.ZERO) > 0) {
                        materialLedger.credit(node.productId, surplus);
                    }
                }
            }
        }

        // Phase 2 - back-schedule each purchase from the date its consuming operation needs it, through its
        // lead time. A purchase that would have had to be placed already starts now, is late, and cannot
        // deliver before its arrival date. Lateness is kept per product, so a late raw delays only the levels
        // that consume it, not the whole tree.
        Map<String, Timestamp> lateArrivalByComponent = new HashMap<>();
        for (PurchaseNeed purchase : purchases) {
            if (purchase.schedule == null) {
                purchase.schedule = schedulePurchase(purchase.productId, purchase.neededBy);
            }
            late = late || purchase.schedule.late;
            // A late arrival delays the level that needs it, but only when the goods can arrive inside the window.
            // Material that cannot has already capped the quantity (producibleByNode); flooring on its arrival as
            // well would push the level past the horizon and leave nothing runnable. Cap or delay, never both.
            if (purchase.schedule.late && deliverableWithinHorizon(purchase.productId)) {
                lateArrivalByComponent.merge(purchase.productId, purchase.schedule.arrivalDate,
                        MrpConstrainedPlanner::later);
            }
        }

        // Phase 3 - re-chain production FORWARD, deepest level first, so a parent never completes before the
        // parts feeding it exist. Phase 1 back-schedules each level from its own due date, so a level held back by
        // late material or by capacity can end up later than the parent consuming it. Each level is floored by its
        // own late components and by each child's completion and firm supply, each needed when the operation
        // consuming it starts, as its need date was set. A level the floor does not move keeps its Phase 1
        // placement; one it moves is re-sized and re-booked from the floor.
        runs.sort(Comparator.comparingInt((ManufacturedRun r) -> r.node.depth).reversed());
        // The runs grouped by the level they feed, in the same deepest-first order.
        Map<String, List<ManufacturedRun>> runsByParent = new HashMap<>();
        for (ManufacturedRun run : runs) {
            if (run.node.parentProductId != null) {
                runsByParent.computeIfAbsent(run.node.parentProductId, k -> new ArrayList<>()).add(run);
            }
        }
        Map<String, Timestamp> availableFrom = new HashMap<>();
        // What each level actually ends up making, so a parent is never planned beyond the parts below it.
        Map<String, BigDecimal> producedByProduct = new HashMap<>();
        for (ManufacturedRun run : runs) {
            String lateComponent = latestLateComponent(run, childrenByParent, lateArrivalByComponent);
            Timestamp floor = (lateComponent == null) ? null : startFloor(lateArrivalByComponent.get(lateComponent),
                    nodesByProduct.get(lateComponent), run.schedule);
            // Which input set the floor, for the diagnostic below: the requirement rows cannot tell a level that
            // waited for its child from one that took the machine as the child released it.
            String floorSource = (floor == null) ? "nothing" : "own component arrival";
            // And which part it was, so the level's constraint can name where the delay starts.
            String floorComponentId = lateComponent;
            FloorKind floorKind = (lateComponent == null) ? null : FloorKind.LATE_PURCHASE;
            boolean floorComponentMade = true;
            // Deliberately NOT floored on this level's own netted supply: units already coming do not gate the
            // units about to be made. A late arrival affects the CONSUMING level, floored here on its child's
            // completion and firm supply, and is flagged by the supply-late check once the runs are dated.
            List<ManufacturedRun> childRuns = runsByParent.getOrDefault(run.node.productId, List.of());
            for (ManufacturedRun other : childRuns) {
                Timestamp childReady = startFloor(availableFrom.get(other.node.productId), other.node, run.schedule);
                if (childReady != null && (floor == null || childReady.after(floor))) {
                    floor = childReady;
                    floorSource = "child " + other.node.productId + " completion";
                    floorComponentId = other.node.productId;
                    floorKind = FloorKind.CHILD_COMPLETION;
                }
                Timestamp childSupplyFloor = supplyFloor(other.node, run.schedule, supplyArrivalFloors,
                        supplyArrivalByUse);
                if (childSupplyFloor != null && (floor == null || childSupplyFloor.after(floor))) {
                    floor = childSupplyFloor;
                    floorSource = "child " + other.node.productId + " firm supply";
                    floorComponentId = other.node.productId;
                    floorKind = FloorKind.CHILD_SUPPLY;
                }
            }
            Timestamp finiteStart = run.schedule.getRequirementStartDate();
            Timestamp finiteCompletion = run.schedule.getCompletionDate();
            // A part with no new run of its own - bought, or made but wholly covered - is served by stock and supply
            // on order alone. Supply landing after the operation consuming it starts holds this level back as well,
            // as it does for a made child. Taken only where it moves the level, so on-time supply changes nothing.
            for (PlanNode child : childrenByParent.getOrDefault(run.node.productId, List.of())) {
                if (childRuns.stream().anyMatch(other -> other.node == child)) {
                    continue;
                }
                Timestamp partSupplyFloor = supplyFloor(child, run.schedule, supplyArrivalFloors, supplyArrivalByUse);
                if (partSupplyFloor != null && finiteStart != null && partSupplyFloor.after(finiteStart)
                        && (floor == null || partSupplyFloor.after(floor))) {
                    floor = partSupplyFloor;
                    floorSource = "component " + child.productId + " firm supply";
                    floorComponentId = child.productId;
                    floorKind = FloorKind.CHILD_SUPPLY;
                    floorComponentMade = child.manufactured;
                }
            }
            // A production run proposed here starts no earlier than the facility's production fence. The fence is one
            // more floor, the latest floor wins, and it counts only where it moves the run: one placed at or after the
            // fence's end is where it would have been without it.
            if (productionFence != null && productionFence.holdsBack(finiteStart)
                    && (floor == null || productionFence.end().after(floor))) {
                floor = productionFence.end();
                floorSource = "production time fence";
                floorComponentId = null;
                floorKind = FloorKind.TIME_FENCE;
            }
            if (floor != null && finiteStart != null && !floor.after(finiteStart)) {
                // Not pushed: each operation of this level already starts at or after its parts arrive. The hours
                // before that are still unusable BY IT, and handing them to the next demand would let a lower-priority
                // order run straight through a higher-priority order's wait. Hold them here, because the
                // re-booking below (the only other place that holds them) is reached only when the floor moves
                // the order, and placing work to finish when it is due makes that push uncommon.
                capacityContext.holdTimeAheadOf(
                        buildTaskLoads(run.node.productId, run.node.taskWorkEfforts,
                                startsFor(run.node.productId, run.quantity)), floor);
            }
            if (floor != null && (finiteStart == null || floor.after(finiteStart))) {
                // Pushed: the parts feeding this level are not ready until 'floor', so that is when it can begin -
                // pegged to its components' completion whether or not that falls inside the fence. What it can
                // actually make is then whatever machine time remains BETWEEN that moment and the fence, which may
                // be nothing. There is no separate fence gate: the quantity, the shortfall and the dates carry the
                // story, so a level that cannot run still reports its requirement, its pegged start and where it
                // would have finished.
                run.pushed = true;
                run.floorComponentId = floorComponentId;
                run.floorKind = floorKind;
                run.floorComponentMade = floorComponentMade;
                // Parts finished as a shift closes cannot be worked on that evening: roll the pegged start forward
                // to when this level's own machine next opens, so the start is a moment work can really begin.
                floor = capacityContext.nextWorkingMoment(primaryFixedAssetId(run.node.taskWorkEfforts), floor);
                run.effectiveStart = floor;
                long span = (finiteStart != null && finiteCompletion != null)
                        ? finiteCompletion.getTime() - finiteStart.getTime() : 0L;

                // Hand back the provisional booking so the re-measurement and the re-booking see the same free
                // capacity, then re-size to what fits from the pegged start.
                capacityContext.release(run.schedule);
                run.unitsFromFloorByAsset = capacityByAsset(run.node.productId, run.node.taskWorkEfforts, floor, false);
                BigDecimal fromFloor = fewestUnits(run.unitsFromFloorByAsset);
                BigDecimal runnable = (fromFloor == null) ? run.quantity : run.quantity.min(fromFloor);
                // Never plan more than the parts actually produced below can support.
                BigDecimal supported = supportedByChildren(run, runsByParent, nodesByProduct, producedByProduct,
                        stockApplied);
                run.cutByChildren = supported.compareTo(runnable) < 0;
                runnable = runnable.min(supported);
                runnable = runnable.max(BigDecimal.ZERO).setScale(QTY_SCALE, RoundingMode.DOWN);

                OrderSchedule rebooked = null;
                if (runnable.compareTo(BigDecimal.ZERO) > 0) {
                    // Held to the fence, the whole days before it are not held for this run: no new run may use them,
                    // so a later demand finds them free, is moved to the fence in its turn, and names the fence too.
                    rebooked = capacityContext.scheduleOrder(
                            buildTaskLoads(run.node.productId, run.node.taskWorkEfforts,
                                    startsFor(run.node.productId, runnable)), run.neededBy, floor,
                            floorKind != FloorKind.TIME_FENCE);
                    if (rebooked.isHorizonExceeded()) {
                        // Even re-sized, the routing cannot finish inside the fence from its pegged start, so this
                        // level makes nothing. Its capacity has already been handed back by the scheduler.
                        runnable = BigDecimal.ZERO;
                        rebooked = null;
                    }
                }
                if (rebooked != null) {
                    run.schedule = rebooked;
                    run.quantity = runnable;
                    // The scheduler was given this run's pegged start and holds its window to it, so its dates ARE
                    // the plan's dates: both are read straight back, never recomputed, so the requirement and the
                    // parent pegged to it agree on the same moment.
                    Timestamp bookedStart = run.schedule.getRequirementStartDate();
                    if (bookedStart != null) {
                        run.effectiveStart = bookedStart;
                    }
                    // A routing that books no machine time renders no completion; it still has to report where the
                    // work would have ended, so fall back to walking the finite span from the pegged start.
                    run.effectiveCompletion = run.schedule.getCompletionDate() != null
                            ? run.schedule.getCompletionDate()
                            : capacityContext.workingTimeEnd(primaryFixedAssetId(run.node.taskWorkEfforts),
                                    run.effectiveStart, Math.max(span, 1L));
                } else {
                    // No machine time left between the pegged start and the fence: nothing of this level can be
                    // made this run. Report where the order WOULD have finished - the machine time it needs walked
                    // through the working calendar from the pegged start, so the date is a real shop-floor moment
                    // that shows the work running past the fence rather than a raw clock offset landing overnight
                    // or at a weekend.
                    run.quantity = BigDecimal.ZERO;
                    long workMillis = workMillisOf(run.node.productId, run.node.taskWorkEfforts, lotRequirement.getOrDefault(
                            run.node.productId, run.node.dependentDemand));
                    // Behind any order already dated on this machine that cannot be made either.
                    String machine = primaryFixedAssetId(run.node.taskWorkEfforts);
                    run.effectiveStart = capacityContext.nextWorkingMoment(machine,
                            capacityContext.afterNotionalWork(machine, floor));
                    run.effectiveCompletion = capacityContext.workingTimeEnd(machine, run.effectiveStart,
                            workMillis > 0L ? workMillis : span);
                }
            }
            // What held the level back, whether that overrode the finite placement, and where it ended up. "kept"
            // against a start that coincides with a child's completion means the level took the machine as the
            // child released it, not that it was pegged to that child.
            if (Debug.verboseOn()) {
                Debug.logVerbose("Constrained MRP:   " + run.node.productId + " floor " + floor + " (" + floorSource
                        + "), finite start " + finiteStart + (floor != null
                                && (finiteStart == null || floor.after(finiteStart)) ? " -> pushed" : " -> kept")
                        + ", start " + run.effectiveStart + ", completes " + run.effectiveCompletion
                        + ", quantity " + run.quantity, MODULE);
            }
            producedByProduct.put(run.node.productId, run.quantity);
            availableFrom.put(run.node.productId,
                    run.effectiveCompletion != null ? run.effectiveCompletion : floor);
        }

        // Every constraint met at each level, by product. A level records only its own: what held back a component is
        // on that component's pegging.
        Map<String, List<MrpConstraint>> levelConstraints = new HashMap<>();
        Map<String, ManufacturedRun> runsByProduct = new HashMap<>();
        for (PurchaseNeed purchase : purchases) {
            // This raw's own shortfall. A raw that can be bought inside the fence is not short at all, even when the
            // plan above it is - the shortage belongs to the level that actually cannot cover.
            PlanNode purchaseNode = nodesByProduct.get(purchase.productId);
            if (purchaseNode != null) {
                purchase.unmetQuantity = purchaseNode.dependentDemand
                        .subtract(producible.getOrDefault(purchase.productId, BigDecimal.ZERO))
                        .max(BigDecimal.ZERO);
            }
            levelConstraints.put(purchase.productId, purchaseConstraints(purchase));
        }
        for (ManufacturedRun run : runs) {
            runsByProduct.put(run.node.productId, run);
            Timestamp supplyFloor = supplyArrivalFloors.get(run.node.productId);
            boolean supplyLate = supplyFloor != null && supplyFloor.after(run.neededBy);
            // A delayed component shows as run.pushed, set by the per-level floor.
            boolean runLate = run.schedule.isLate() || run.pushed || supplyLate;
            late = late || runLate;
            BigDecimal netQuantity = netRequirement.getOrDefault(run.node.productId, run.quantity);
            BigDecimal orderQuantity = lotRequirement.getOrDefault(run.node.productId, netQuantity);
            // Short against this level's own need, not against its lot: falling short of the lot alone only means
            // less surplus.
            BigDecimal unmet = netQuantity.subtract(run.quantity).max(BigDecimal.ZERO);
            BigDecimal unmade = orderQuantity.subtract(run.quantity).max(BigDecimal.ZERO);
            SupplyOrder made = SupplyOrder.manufactured(run.node.productId, run.quantity,
                    run.effectiveStart, runLate);
            made.resourceBookings = run.schedule.getResourceBookings();
            // When the requirement is finished: the whole order quantity walked through the working calendar,
            // whether or not that runs past the fence, so the date means the same for a partly-short level as for
            // a wholly-short one. How much can actually be made is what the pegging's unmet quantity and flags say.
            made.availableDate = wholeOrderCompletion(run, orderQuantity, unmade);
            if (unmade.compareTo(BigDecimal.ZERO) > 0) {
                // What cannot be made books no machine time, but where it would have run is kept, so the next order
                // on this machine that cannot be made either is dated after it, not over it. Recorded only now, once
                // this demand is planned, so its own levels never queue behind themselves.
                capacityContext.holdNotionally(primaryFixedAssetId(run.node.taskWorkEfforts), made.availableDate);
            }
            // What a minimum lot makes over this level's need is stock once the run finishes: later demands in
            // this run net it, as they net a supplier minimum's surplus, instead of each starting another lot.
            BigDecimal surplus = run.quantity.subtract(netQuantity);
            if (surplus.compareTo(BigDecimal.ZERO) > 0) {
                materialLedger.scheduleReceipt(run.node.productId, surplus, run.effectiveCompletion);
            }
            // What actually lands, and when: only the units this run can really make, dated at the end of the
            // machine time booked for them. The receipt trail must not claim stock arrives at the (later) moment
            // the untouched remainder would have finished.
            made.receiptDate = run.effectiveCompletion;
            made.neededByDate = run.neededBy;
            // The requirement asks for the whole lot; the demand's own share of it is the net requirement, and its
            // shortfall is that share less what the level can actually make - a level pushed past the fence makes
            // nothing and is therefore wholly short, without any special case. Recorded per level, so the pegging
            // reports where the constraint actually bites rather than only the finished good carrying the whole
            // plan's shortage.
            made.requirementQuantity = orderQuantity;
            made.startQuantity = lotStartsByProduct.get(run.node.productId);
            made.peggedQuantity = netQuantity;
            made.unmetQuantity = unmet;
            made.parentProductId = run.node.parentProductId;
            List<MrpConstraint> constraints = runConstraints(run, netQuantity, unmet, supplyLate, capReasons);
            levelConstraints.put(run.node.productId, constraints);
            supply.add(made);
        }
        for (PurchaseNeed purchase : purchases) {
            SupplyOrder bought = SupplyOrder.purchase(purchase.productId, purchase.quantity,
                    purchase.schedule.startDate, purchase.schedule.late);
            bought.availableDate = purchase.schedule.arrivalDate;
            bought.neededByDate = purchase.neededBy;
            // A purchase is already raised for the net shortfall, so its order quantity IS the requirement quantity
            // (a supplier minimum, a minimum lot or a rounding multiple may have raised it further); the demand's
            // own share is the shortfall.
            bought.requirementQuantity = purchase.quantity;
            bought.peggedQuantity = purchase.shortfall;
            bought.unmetQuantity = purchase.unmetQuantity;
            PlanNode purchaseNode = nodesByProduct.get(purchase.productId);
            bought.parentProductId = purchaseNode == null ? null : purchaseNode.parentProductId;
            bought.merged = purchase.merged;
            supply.add(bought);
        }

        // The demand-level answer follows the ROOT level's real outcome. Once a run has been re-sized to the
        // capacity left after its parts arrive, what the root actually makes (plus any of it taken from stock) is
        // the honest deliverable figure - the pre-scheduling sizing can be optimistic about a level whose inputs
        // only land at the very end of the fence.
        BigDecimal deliverable = feasible;
        for (ManufacturedRun run : runs) {
            if (run.node.depth == 0 && run.node.productId.equals(productId)) {
                deliverable = run.quantity.add(stockApplied.getOrDefault(productId, BigDecimal.ZERO))
                        .min(requestedQuantity);
                break;
            }
        }
        boolean shorted = deliverable.compareTo(requestedQuantity) < 0;
        BigDecimal unmet = shorted ? requestedQuantity.subtract(deliverable) : BigDecimal.ZERO;
        // Name the constraint only when there IS one: a demand that is met in full has nothing binding it, and
        // labelling it with whichever level came closest would read as a warning where none exists.
        Binding binding = shorted
                ? bindingLevel(productId, nodes, producible, capReasons, sizing.getBindingNodeLabel())
                : new Binding(sizing.getBindingNodeLabel(), null);
        // A level a transfer covers is pegged like any other: its requirement serves this demand's share. What held it
        // back is the transfer itself - a residual no source could spare, or an arrival after the need - and that
        // can hold the demand back even where nothing made here is short or late.
        boolean heldByTransfer = false;
        for (PlanNode node : nodes) {
            if (node.transfer != null) {
                SupplyOrder moved = SupplyOrder.transfer(node.productId, node.transfer);
                moved.parentProductId = node.parentProductId;
                if (merges != null && moved.availableDate != null) {
                    // A transfer adds its own quantity, as no lot applies to it, and leaves no spare to take.
                    moved.merged = merges.find(MrpRequirementMerges.TRANSFER, node.productId, moved.availableDate,
                            moved.facilityIdFrom, moved.residual, true);
                    moved.merged.add(moved.requirementQuantity, moved.requirementQuantity, null, moved.startDate,
                            moved.availableDate, moved.late);
                }
                supply.add(moved);
                if (node.transfer.getKind() == MrpTransferSearch.Kind.TRANSFER && node.transfer.getTimeFence() != null
                        && node.transfer.isLate()) {
                    // The lane's transfer fence moved the ship date later and made the arrival late: first, as it
                    // held the need back furthest. A residual keeps its transfer constraint alone: its ship date is
                    // held to the fence all the same, and its source's own plan dates it again.
                    MrpConstraint.addOnce(levelConstraints.computeIfAbsent(node.productId, k -> new ArrayList<>()),
                            MrpConstraint.timeFence(node.productId, node.transfer.getTimeFence().calendarId()));
                }
                if (node.transfer.heldBackWithoutFence()) {
                    MrpConstraint.addOnce(levelConstraints.computeIfAbsent(node.productId, k -> new ArrayList<>()),
                            MrpConstraint.transfer(node.productId));
                }
                heldByTransfer = heldByTransfer || node.transfer.heldBack();
            }
        }
        // The days to ship belong to the demand's own product: ready by the ship date, but after the earlier date
        // the days to ship ask for.
        boolean heldByDaysToShip = readyOnlyForShipDate(productId, dueDate, productionDueDate, supply);
        if (heldByDaysToShip) {
            MrpConstraint.addOnce(levelConstraints.computeIfAbsent(productId, k -> new ArrayList<>()),
                    MrpConstraint.shipping(productId, outboundShippingCalendarId(productId, dueDate)));
        }
        if (members.size() == 1) {
            Primary primary = (shorted || late || heldByTransfer)
                    ? mainConstraint(supply, levelConstraints, nodesByProduct, runsByProduct) : null;
            pegToDemand(productId, dueDate, late, levelConstraints, primary, supply);
        } else {
            pegToMembers(productId, members, dueDate, levelConstraints,
                    constraintCandidates(supply, levelConstraints, nodesByProduct, runsByProduct), supply,
                    nodesByProduct);
        }
        Map<String, String> parentProductIds = new HashMap<>();
        for (PlanNode node : nodes) {
            if (node.parentProductId != null) {
                parentProductIds.put(node.productId, node.parentProductId);
            }
        }
        return new DemandPlan(productId, requestedQuantity, deliverable, unmet, shorted, late,
                binding, supply, componentNeeds, parentProductIds, supplyArrivalFloors.get(productId));
    }

    /**
     * This demand's share of each level it raised supply at, as one peg per level, each with every constraint met
     * at that level. The demand's own product carries the demand's due date and is late when any level feeding it
     * is; every other level carries the date its consuming operation needs it and its own lateness. The main
     * constraint goes on the level it was met at, or on the demand's own product when that level raised nothing; the
     * demand's own product, when late or short, also names it, not as the primary one.
     */
    private static void pegToDemand(String productId, Timestamp dueDate, boolean late,
            Map<String, List<MrpConstraint>> levelConstraints, Primary primary, List<SupplyOrder> supply) {
        String primaryLevel = primary == null ? null : primary.productId();
        if (primaryLevel != null && supply.stream().noneMatch(so -> primary.productId().equals(so.productId))) {
            primaryLevel = productId;
        }
        for (SupplyOrder so : supply) {
            boolean demandLevel = productId.equals(so.productId);
            boolean madeDemandLevel = demandLevel && so.manufactured;
            boolean pegLate = so.late || (madeDemandLevel && late);
            Timestamp idealRequiredByDate = (madeDemandLevel || so.neededByDate == null) ? dueDate : so.neededByDate;
            List<MrpConstraint> constraints = new ArrayList<>(levelConstraints.getOrDefault(so.productId, List.of()));
            MrpConstraint primaryHere = so.productId.equals(primaryLevel) ? primary.constraint() : null;
            MrpConstraint.addOnce(constraints, primaryHere);
            if (demandLevel && primary != null) {
                MrpConstraint.addMainCause(constraints, primary.constraint(), pegLate, so.unmetQuantity);
            }
            so.pegShares.add(new PegShare(0, so.peggedQuantity != null ? so.peggedQuantity : so.requirementQuantity,
                    so.unmetQuantity, pegLate, idealRequiredByDate, constraints, primaryHere));
        }
    }

    /**
     * Each member's peg at each level of a batch's plan (OFBIZ-13788), one per member with a share there, as
     * {@link MrpDemandBatches#shares} splits the levels. At the demand's own product a member carries its own date -
     * its due moment where the product is made here, its due moment less the days to ship where it is bought or
     * moved in, as a demand planned alone does - and is late against its own need, its days to ship judged against
     * its own ship date; below it every member carries the level's need date, which is the batch's, and is late with
     * the level. A member records a level's constraints only where it is late or short there, and its main constraint
     * is the highest-ranked one met where it is short, else where it is late; a member neither has none. A member late
     * or short at the demand's own product also names its main constraint there, not as the primary one.
     */
    private void pegToMembers(String productId, List<MrpDemandBatches.Member> members, Timestamp dueDate,
            Map<String, List<MrpConstraint>> levelConstraints, List<MrpConstraint.Candidate> candidates,
            List<SupplyOrder> supply, Map<String, PlanNode> nodesByProduct) {
        List<MrpDemandBatches.Level> levels = new ArrayList<>();
        Timestamp ready = null;
        for (SupplyOrder so : supply) {
            PlanNode node = nodesByProduct.get(so.productId);
            PlanNode parent = so.parentProductId == null ? null : nodesByProduct.get(so.parentProductId);
            BigDecimal perParent = parent == null ? null : childPerParent(node, parent);
            levels.add(new MrpDemandBatches.Level(so.productId, so.parentProductId, node.depth,
                    perParent != null ? perParent : node.ratioPerFg, node.dependentDemand,
                    so.peggedQuantity != null ? so.peggedQuantity : so.requirementQuantity, so.unmetQuantity,
                    so.availableDate, so.late));
            if (productId.equals(so.productId)) {
                ready = so.availableDate;
            }
        }
        List<BigDecimal> quantities = new ArrayList<>();
        List<Timestamp> ownNeeds = new ArrayList<>();
        for (MrpDemandBatches.Member member : members) {
            quantities.add(member.quantity());
            ownNeeds.add(member.shipsToCustomer() ? beforeOutboundShippingLeg(productId, member.due()) : member.due());
        }
        Map<String, List<MrpDemandBatches.Share>> shares = MrpDemandBatches.shares(levels, quantities, ownNeeds);
        // The days to ship are each member's own, so the batch's judgement of them is set aside.
        List<MrpConstraint> rootConstraints = new ArrayList<>(levelConstraints.getOrDefault(productId, List.of()));
        rootConstraints.removeIf(constraint -> MrpConstraint.SHIPPING.equals(constraint.reasonEnumId()));
        List<MrpConstraint.Candidate> batchCandidates = new ArrayList<>(candidates);
        batchCandidates.removeIf(candidate -> MrpConstraint.SHIPPING.equals(candidate.constraint().reasonEnumId()));
        for (int index = 0; index < members.size(); index++) {
            int member = index;
            MrpDemandBatches.Member own = members.get(member);
            List<MrpConstraint> ownRoot = new ArrayList<>(rootConstraints);
            List<MrpConstraint.Candidate> ownCandidates = new ArrayList<>(batchCandidates);
            if (readyOnlyForShipDate(productId, own.due(), ownNeeds.get(member), supply)) {
                MrpConstraint shipping = MrpConstraint.shipping(productId,
                        outboundShippingCalendarId(productId, own.due()));
                ownRoot.add(shipping);
                ownCandidates.add(new MrpConstraint.Candidate(shipping, productId, 0, ownRoot.size() - 1, false,
                        BigDecimal.valueOf(ready.getTime() - ownNeeds.get(member).getTime())));
            }
            Map<String, MrpDemandBatches.Share> mine = new HashMap<>();
            shares.forEach((product, levelShares) -> levelShares.stream().filter(share -> share.member() == member)
                    .findFirst().ifPresent(share -> mine.put(product, share)));
            MrpConstraint.Candidate main = MrpConstraint.mainOf(ownCandidates.stream()
                    .filter(candidate -> isShort(mine.get(candidate.levelProductId()))).collect(Collectors.toList()));
            if (main == null) {
                main = MrpConstraint.mainOf(ownCandidates.stream()
                        .filter(candidate -> mine.containsKey(candidate.levelProductId())
                                && mine.get(candidate.levelProductId()).late())
                        .collect(Collectors.toList()));
            }
            for (SupplyOrder so : supply) {
                MrpDemandBatches.Share share = mine.get(so.productId);
                if (share == null) {
                    continue;
                }
                boolean demandLevel = productId.equals(so.productId);
                List<MrpConstraint> constraints = new ArrayList<>();
                if (share.late() || isShort(share)) {
                    constraints.addAll(demandLevel ? ownRoot : levelConstraints.getOrDefault(so.productId, List.of()));
                }
                MrpConstraint primaryHere = main != null && main.levelProductId().equals(so.productId)
                        ? main.constraint() : null;
                MrpConstraint.addOnce(constraints, primaryHere);
                if (demandLevel && main != null) {
                    MrpConstraint.addMainCause(constraints, main.constraint(), share.late(), share.unmet());
                }
                Timestamp ideal = so.neededByDate != null ? so.neededByDate : dueDate;
                if (demandLevel) {
                    ideal = so.manufactured || so.neededByDate == null ? own.due() : ownNeeds.get(member);
                }
                so.pegShares.add(new PegShare(member, share.quantity(), share.unmet(), share.late(), ideal,
                        constraints, primaryHere));
            }
        }
    }

    /** Whether a member's share of a level is short there. */
    private static boolean isShort(MrpDemandBatches.Share share) {
        return share != null && share.unmet() != null && share.unmet().signum() > 0;
    }

    // ------------------------------------------------------------------
    // Constraints
    // ------------------------------------------------------------------

    /** The main constraint of a demand and the level it was met at. */
    private record Primary(String productId, MrpConstraint constraint) {
    }

    /**
     * Every constraint met at a made level. When it is short: each of its work centers that cannot make the
     * shortfall in the time left - from when its parts were ready, for a level that waited for them - or that has no
     * working time left at all. Otherwise, when it is late: each work center that was full or had no working time
     * before the need, and its own supply on order landing late. A component it was limited by or waited for records
     * its own constraints; only a component that raised nothing here - covered by supply on order that lands late -
     * is recorded on this level, since it has no pegging of its own. A level that waited for a part and was then cut
     * by its own routing, not by the parts made below, records its own work center or production lead time. A level the
     * facility's production time fence moved later records the fence, first, whether it is then late or short.
     */
    private List<MrpConstraint> runConstraints(ManufacturedRun run, BigDecimal netQuantity, BigDecimal unmet,
            boolean supplyLate, Map<String, String> capReasons) {
        String productId = run.node.productId;
        List<MrpConstraint> constraints = new ArrayList<>();
        if (run.pushed && run.floorKind == FloorKind.CHILD_SUPPLY) {
            MrpConstraint.addOnce(constraints, firmSupplyConstraint(run.floorComponentId, run.floorComponentMade));
        }
        if (run.pushed && run.floorKind == FloorKind.TIME_FENCE) {
            // First, so that among the level's constraints the fence, which held it back furthest, is its main one.
            MrpConstraint.addOnce(constraints, MrpConstraint.timeFence(productId, productionFence.calendarId()));
        }
        if (unmet.compareTo(BigDecimal.ZERO) > 0) {
            boolean waited = run.pushed && run.unitsFromFloorByAsset != null;
            Map<String, Long> units = waited ? run.unitsFromFloorByAsset : run.node.unitsByAsset;
            Timestamp from = waited ? run.effectiveStart : referenceDate;
            // What each work center could make over the same span with nothing booked on it, counted as the free
            // units are: over the whole horizon for a level that did not wait.
            Map<String, Long> unitsIfFree = capacityByAsset(run.node.productId, run.node.taskWorkEfforts,
                    waited ? from : null, true);
            constraints.addAll(MrpConstraint.ofWorkCenters(productId,
                    capacityContext.workCentersToHorizon(units, unitsIfFree, netQuantity, from)));
            String reason = capReasons.get(productId);
            // Held by a component only where the parts made below are what cut it. A level that waited for a late
            // part and could then not fit its own routing before the fence is cut by that routing, and says so; the
            // part's lateness stays on the part.
            boolean heldByComponent = (reason != null && reason.startsWith(CAPPED_BY_COMPONENT)) || run.cutByChildren;
            if (constraints.isEmpty() && !heldByComponent) {
                // Short although no single work center is full: the routing's steps could not all be placed before
                // the fence, so the work center with the least time left is what ran out.
                constraints.add(tightestWorkCenter(productId, run.node.taskWorkEfforts));
            }
            return constraints;
        }
        if (supplyLate) {
            MrpConstraint.addOnce(constraints, firmSupplyConstraint(productId, true));
        }
        if (run.schedule.isLate()) {
            for (MrpConstraint constraint : MrpConstraint.ofWorkCenters(productId, run.workCentersBeforeNeed)) {
                MrpConstraint.addOnce(constraints, constraint);
            }
            if (constraints.isEmpty() && !run.pushed) {
                // Late although no single work center was full before the need: the steps queue behind one another,
                // and the work center with the least time left is where they lost it.
                constraints.add(tightestWorkCenter(productId, run.node.taskWorkEfforts));
            }
        }
        return constraints;
    }

    /**
     * The work center of a routing with the least time left over the horizon, as the level's constraint. Where its
     * calendar works and nothing is booked on it, what ran out was the time to make the level, not its capacity.
     */
    private MrpConstraint tightestWorkCenter(String productId, List<GenericValue> tasks) {
        String fixedAssetId = bottleneckAsset(tasks);
        String calendarId = capacityContext.calendarOf(fixedAssetId);
        boolean works = fixedAssetId == null || capacityContext.worksBetween(fixedAssetId, referenceDate,
                capacityContext.getHorizonEndDate());
        if (fixedAssetId != null && works && capacityContext.windowUsableFrom(fixedAssetId, referenceDate)
                >= capacityContext.windowGrossFrom(fixedAssetId, referenceDate)) {
            return MrpConstraint.productionLeadTime(productId, calendarId);
        }
        return MrpConstraint.workCenter(productId, fixedAssetId, calendarId, works);
    }

    /**
     * What held a bought level back: one that cannot be had within the horizon - no supplier, or a lead time running
     * past it - is a material constraint, or a time fence constraint where only the supplier's fence runs past it; one
     * that can, but is ordered too late for its need, is late by its lead time, and by the supplier's time fence where
     * that moved its arrival later.
     */
    private List<MrpConstraint> purchaseConstraints(PurchaseNeed purchase) {
        List<MrpConstraint> constraints = new ArrayList<>();
        if (purchase.unmetQuantity != null && purchase.unmetQuantity.compareTo(BigDecimal.ZERO) > 0) {
            constraints.add(cutByTimeFence(purchase.productId)
                    ? MrpConstraint.timeFence(purchase.productId, supplierCalendarId())
                    : MrpConstraint.material(purchase.productId));
        } else if (purchase.schedule.late) {
            // The fence first: it brings the goods in later than the lead time alone would. The lead time is recorded
            // only where it already made them late by itself.
            if (purchase.schedule.heldBy != null) {
                constraints.add(MrpConstraint.timeFence(purchase.productId, purchase.schedule.heldBy.calendarId()));
            }
            if (purchase.schedule.lateByLeadTime) {
                constraints.add(MrpConstraint.leadTime(purchase.productId, supplierCalendarId()));
            }
        }
        return constraints;
    }

    /**
     * Supply already on order that lands after a level needs it: for a made product, the work already booked for it
     * finishing late on its work center; for a bought one, the supplier delivering after the need.
     */
    private MrpConstraint firmSupplyConstraint(String productId, boolean made) {
        if (!made) {
            return MrpConstraint.leadTime(productId, supplierCalendarId());
        }
        String fixedAssetId = primaryFixedAssetId(cachedRoutingTasks(productId));
        return MrpConstraint.capacity(productId, fixedAssetId, capacityContext.calendarOf(fixedAssetId));
    }

    /**
     * The main constraint of a demand that is short or late, among every constraint met at every level of its plan
     * (decision 2026-10-28, ruling 8): one that cut the quantity beats one that only made it late; between two of the
     * same kind, the one that cut more units of the demand's product, or else delayed its level more; then the level
     * nearer the demand's own product, then the one found first at its level.
     */
    private Primary mainConstraint(List<SupplyOrder> supply, Map<String, List<MrpConstraint>> levelConstraints,
            Map<String, PlanNode> nodesByProduct, Map<String, ManufacturedRun> runsByProduct) {
        MrpConstraint.Candidate main = MrpConstraint.mainOf(constraintCandidates(supply, levelConstraints,
                nodesByProduct, runsByProduct));
        return main == null ? null : new Primary(main.levelProductId(), main.constraint());
    }

    /** Every constraint met at every level of a plan, each with its level and the units it cut or the time it cost. */
    private List<MrpConstraint.Candidate> constraintCandidates(List<SupplyOrder> supply,
            Map<String, List<MrpConstraint>> levelConstraints, Map<String, PlanNode> nodesByProduct,
            Map<String, ManufacturedRun> runsByProduct) {
        List<MrpConstraint.Candidate> candidates = new ArrayList<>();
        for (SupplyOrder so : supply) {
            List<MrpConstraint> constraints = levelConstraints.getOrDefault(so.productId, List.of());
            PlanNode node = nodesByProduct.get(so.productId);
            boolean cut = so.unmetQuantity != null && so.unmetQuantity.signum() > 0;
            for (int position = 0; position < constraints.size(); position++) {
                MrpConstraint constraint = constraints.get(position);
                BigDecimal amount = cut
                        ? inDemandUnits(unitsCutBy(constraint, so, node, runsByProduct.get(so.productId)), node)
                        : BigDecimal.valueOf(millisLate(so));
                candidates.add(new MrpConstraint.Candidate(constraint, so.productId, node == null ? 0 : node.depth,
                        position, cut, amount));
            }
        }
        return candidates;
    }

    /**
     * How many units of a short level one of its constraints cut: for a work center, what the level needed beyond
     * what that work center could still make; for anything else, the level's whole shortfall.
     */
    private static BigDecimal unitsCutBy(MrpConstraint constraint, SupplyOrder so, PlanNode node, ManufacturedRun run) {
        Map<String, Long> unitsByAsset = (run != null && run.pushed && run.unitsFromFloorByAsset != null)
                ? run.unitsFromFloorByAsset : node == null ? Map.of() : node.unitsByAsset;
        Long units = constraint.fixedAssetId() == null ? null : unitsByAsset.get(constraint.fixedAssetId());
        if (units == null || so.peggedQuantity == null) {
            return so.unmetQuantity;
        }
        return so.peggedQuantity.subtract(BigDecimal.valueOf(units)).max(BigDecimal.ZERO).min(so.unmetQuantity);
    }

    /** A level's quantity in units of the demand's own product, so cuts at different levels can be compared. */
    private static BigDecimal inDemandUnits(BigDecimal quantity, PlanNode node) {
        if (node == null || node.ratioPerFg == null || node.ratioPerFg.signum() <= 0) {
            return quantity;
        }
        return quantity.divide(node.ratioPerFg, QTY_SCALE, RoundingMode.HALF_UP);
    }

    /** How long after its need a level is available; zero when it is on time or either date is missing. */
    private static long millisLate(SupplyOrder so) {
        if (so.availableDate == null || so.neededByDate == null) {
            return 0L;
        }
        return Math.max(0L, so.availableDate.getTime() - so.neededByDate.getTime());
    }

    /**
     * Whether a demand's own product is ready by its ship date but only after the earlier date its days to ship ask
     * for, so the days to ship are what leave too little time.
     */
    private static boolean readyOnlyForShipDate(String rootProductId, Timestamp dueDate, Timestamp productionDueDate,
            List<SupplyOrder> supply) {
        Timestamp ready = supply.stream().filter(so -> rootProductId.equals(so.getProductId())).findFirst()
                .map(SupplyOrder::getAvailableDate).orElse(null);
        return ready != null && productionDueDate.before(dueDate) && ready.after(productionDueDate)
                && !ready.after(dueDate);
    }

    /**
     * The machine that limits how much a routing can make within the horizon - the one with the fewest units left
     * - or its first machine when none has a limit.
     */
    private String bottleneckAsset(List<GenericValue> tasks) {
        if (UtilValidate.isEmpty(tasks)) {
            return null;
        }
        String bottleneck = null;
        long fewest = Long.MAX_VALUE;
        for (GenericValue task : tasks) {
            String fixedAssetId = task.getString("fixedAssetId");
            if (fixedAssetId == null) {
                continue;
            }
            capacityContext.ensureAsset(fixedAssetId);
            long maxUnits = MrpCapacityScheduler.maxUnitsSchedulable(
                    capacityContext.windowUsableToHorizon(fixedAssetId),
                    longOrDefault(task.getBigDecimal("estimatedSetupMillis"), 0L),
                    longOrDefault(task.getBigDecimal("estimatedMilliSeconds"), 0L));
            if (maxUnits < fewest) {
                fewest = maxUnits;
                bottleneck = fixedAssetId;
            }
        }
        return bottleneck != null ? bottleneck : primaryFixedAssetId(tasks);
    }

    /** The SUPPLIER calendar's id when it is configured, the calendar every purchase lead time is walked through. */
    private String supplierCalendarId() {
        try {
            GenericValue calendar = supplierCalendar();
            return calendar == null ? null : calendar.getString("calendarId");
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not read the SUPPLIER calendar: " + e.getMessage(), MODULE);
            return null;
        }
    }

    /**
     * The calendar the days to ship of a product are walked back through from its ship date, chosen as
     * {@link #beforeOutboundShippingLeg} chooses it; null when they are counted as calendar days.
     */
    private String outboundShippingCalendarId(String productId, Timestamp shipDate) {
        try {
            boolean made = isMade(productId);
            List<GenericValue> tasks = made ? cachedRoutingTasks(productId) : null;
            GenericValue calendar = MrpDaysToShip.calendarFor(delegator, facilityId, made,
                    UtilValidate.isEmpty(tasks) ? null : tasks.get(0), shipDate);
            return calendar == null ? null : calendar.getString("calendarId");
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not read the shipping calendar of " + productId + ": "
                    + e.getMessage(), MODULE);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Gather
    // ------------------------------------------------------------------

    /**
     * Build this demand's plan nodes, exploding dependent demand from what each level actually has to
     * <b>make</b> rather than from the demand's gross quantity.
     *
     * <p>A level covered by stock or firm supply needs no components at all, so, as classic MRP explodes from the
     * planned order quantity, each level passes down only the demand net of what is already there.</p>
     *
     * <p>Netting here only <em>peeks</em> at availability; nothing is consumed but a substitute's draw, which leaves
     * the substitute what this demand needs of it. Phase 1 still performs the real allocation, and because no other
     * allocation happens in between it sees the same figures.</p>
     */
    private List<PlanNode> gather(String rootProductId, BigDecimal requestedQuantity, Timestamp dueDate,
            boolean searchOwnProduct) {
        List<PlanNode> nodes = new LinkedList<>();
        // Parents before children, so a level's net requirement is known before its components are exploded.
        List<FrozenNode> byDepth = new ArrayList<>(frozenBom(rootProductId));
        byDepth.sort(Comparator.comparingInt(f -> f.depth));
        Map<String, BigDecimal> netByProduct = new HashMap<>();
        Map<String, BigDecimal> ratioByProduct = new HashMap<>();
        Map<String, BigDecimal> startsByProduct = new HashMap<>();
        for (FrozenNode frozen : byDepth) {
            PlanNode node = new PlanNode();
            node.productId = frozen.productId;
            node.ratioPerFg = frozen.ratioPerRootUnit;
            node.manufactured = frozen.manufactured;
            // Everything on hand, plus any firm supply that will have landed by the time this demand needs it.
            // Ignoring the latter would re-buy and re-make what is already ordered; counting supply that lands
            // AFTER the due date would plan on parts that are still in transit.
            node.availableBefore = materialLedger.availableWithFirmSupply(frozen.productId);
            node.depth = frozen.depth;
            node.parentProductId = frozen.parentProductId;
            node.consumingOperationId = frozen.consumingOperationId;
            node.perParentStart = frozen.perParentStart;
            node.uses = frozen.uses;

            // This node's own demand, in NODE units: the ROOT takes the demand itself, every other level takes
            // what its parent still has to make, times how much of this component one parent unit consumes. That
            // is the planned-order explosion - a parent covered by supply passes nothing down.
            if (frozen.depth == 0 || frozen.parentProductId == null) {
                node.dependentDemand = requestedQuantity.setScale(QTY_SCALE, RoundingMode.HALF_UP);
            } else {
                BigDecimal parentNet = netByProduct.getOrDefault(frozen.parentProductId, BigDecimal.ZERO);
                BigDecimal parentRatio = ratioByProduct.get(frozen.parentProductId);
                BigDecimal perParentUnit = (parentRatio == null || parentRatio.compareTo(BigDecimal.ZERO) <= 0)
                        ? frozen.ratioPerRootUnit
                        : frozen.ratioPerRootUnit.divide(parentRatio, QTY_SCALE + 4, RoundingMode.HALF_UP);
                // A parent made here consumes a part for the units it starts that are expected to reach the operation
                // consuming it, not only for the good units they deliver; the order's need of a part counted in
                // whole units is rounded up.
                BigDecimal parentStarts = startsByProduct.get(frozen.parentProductId);
                BigDecimal need = parentStarts == null ? parentNet.multiply(perParentUnit)
                        : partsDrawn(frozen.parentProductId, parentStarts, frozen.uses, frozen.consumingOperationId,
                                partsPerStart(frozen.perParentStart, frozen.ratioPerRootUnit, frozen.parentProductId,
                                        parentRatio, frozen.consumingOperationId));
                node.dependentDemand = partsNeeded(frozen.productId, need).setScale(QTY_SCALE, RoundingMode.HALF_UP);
            }
            // Component substitution (OFBIZ-13794) comes first: what the facility's own shelf holds of a substitute is
            // used before goods are moved between facilities. The demand's own product is never substituted.
            if (frozen.depth > 0) {
                coverBySubstitute(node, dueDate);
            }
            // Transfer planning (OFBIZ-7356): the one shortfall branch, ahead of make-or-buy, so a level covered by a
            // transfer nets to nothing here and passes nothing down to explode (design 7.1, 7.11, 7.12). Every level
            // is searched except a received residual's own product (decision 2026-10-09, item 10).
            if (searchesLevel(frozen.depth, searchOwnProduct)) {
                coverByTransfer(node, dueDate);
            }
            // What this level still has to make once its own stock and firm supply are counted - the figure its
            // own components are exploded from. A level made here is made in the facility's minimum lot, so its
            // components are exploded from the lot: the parts for the surplus are consumed as surely as the rest.
            BigDecimal net = node.dependentDemand.subtract(node.availableBefore).max(BigDecimal.ZERO);
            if (frozen.manufactured) {
                BigDecimal lotStarts = MrpLotSize.made(startsFor(frozen.productId, net), reorderQuantity(frozen.productId));
                node.lotExtra = goodFrom(frozen.productId, lotStarts).subtract(net).max(BigDecimal.ZERO);
                startsByProduct.put(frozen.productId, lotStarts);
            }
            netByProduct.put(frozen.productId, net.add(node.lotExtra));
            ratioByProduct.put(frozen.productId, frozen.ratioPerRootUnit);

            if (frozen.manufactured) {
                node.taskWorkEfforts = cachedRoutingTasks(frozen.productId);
                // Capacity is measured over the WHOLE horizon, not from the material gate, so a short component
                // cannot erase machine time the level could genuinely use. Material limits the QUANTITY through a
                // component's own materialCeiling, and a procurable component is a lead-time delay dated by
                // Phases 2 and 3.
                // With capacity off no machine caps a quantity: the level makes what it needs.
                node.unitsByAsset = capacityContext.isCapacityOff() ? new LinkedHashMap<>()
                        : capacityByAsset(frozen.productId, node.taskWorkEfforts, null, false);
                BigDecimal capacityUnits = capacityContext.isCapacityOff() ? null : fewestUnits(node.unitsByAsset);
                node.ceiling = (capacityUnits == null) ? null
                        : MrpBottleneckSizer.capacityCeiling(node.availableBefore.add(capacityUnits), node.ratioPerFg);
                // Null capacity means capacity does not bind, so the whole demand - lot included - is makeable as far
                // as this level's own machines are concerned.
                node.supplyUnits = (capacityUnits == null) ? node.dependentDemand.add(node.lotExtra)
                        : node.availableBefore.add(capacityUnits);
            } else {
                node.ceiling = MrpBottleneckSizer.materialCeiling(node.availableBefore, node.ratioPerFg);
                // A shortfall that can still be bought and delivered inside the planning horizon is a
                // lead-time DELAY, not a shortage: raise the requisition, let production wait
                // for the arrival date, and impose no quantity ceiling. Only material that cannot be here by
                // the horizon end - no supplier, or a lead time that runs past it - caps the quantity.
                if (deliverableWithinHorizon(node.productId)) {
                    node.ceiling = null;
                    // Procurable in time, so the whole demand can be supplied: stock plus what we buy.
                    node.supplyUnits = node.dependentDemand;
                } else {
                    // Cannot be obtained for this run: only what is already on hand can be used.
                    node.supplyUnits = node.availableBefore;
                }
            }
            nodes.add(node);
        }
        return nodes;
    }

    /**
     * Covers what a component level is short of from its substitutes' spare (OFBIZ-13794). Each draw is taken from the
     * ledger at once, so a later level or demand sees it gone. Combined, a draw books the component as there from when
     * the substitute is: now when it came off the shelf, else when the latest receipt it was drawn from lands, which is
     * by the need date.
     *
     * <p>A whole-only draw covers the whole level and is booked as on hand whatever it was drawn from. The level's
     * allocation takes on-hand stock first, so it takes the draw and leaves the component's own stock and firm supply
     * for later demands; booked at a receipt's date, the draw would be left over instead, and the own stock taken.
     * Nothing else draws on the component before that allocation, which takes all of the draw.</p>
     */
    private void coverBySubstitute(PlanNode node, Timestamp dueDate) {
        if (substitution == null || substitution.substitutesOf(node.productId).isEmpty()) {
            return;
        }
        List<MrpSubstitution.Draw> draws = substitution.cover(node.productId, node.dependentDemand,
                node.availableBefore, substitute -> substitution.spare(substitute,
                        materialLedger.availableBy(substitute, dueDate)));
        for (MrpSubstitution.Draw draw : draws) {
            MrpMaterialLedger.Allocation taken = materialLedger.allocate(draw.substituteProductId(), draw.drawn());
            materialLedger.scheduleReceipt(node.productId, draw.covered(),
                    substitution.wholeOnly() ? null : taken.getLatestArrivalDate());
            node.availableBefore = node.availableBefore.add(draw.covered());
            substitutionUses.add(new MrpSubstitution.Use(node.productId, node.parentProductId, dueDate, draw));
        }
    }

    /**
     * Whether one level of a demand's plan is searched for transfer. A component (depth above 0) always is: demand
     * is pooled per product and facility, so a component's shortfall is sourced like any other, whatever demand it
     * was exploded from (decision 2026-10-09, item 10). The product the demand is for (depth 0) is searched unless
     * the demand is a residual this facility received, whose product is never sent on (item 7).
     *
     * @param depth the level's depth in the demand's bill of materials; 0 is the product the demand is for
     * @param searchOwnProduct whether the product the demand is for may be searched
     */
    static boolean searchesLevel(int depth, boolean searchOwnProduct) {
        return depth > 0 || searchOwnProduct;
    }

    /**
     * Sources this level's shortfall from another facility before anything is made or bought (design §7.1,
     * §7.12). A transfer or a residual brings the whole shortfall in, dated at its arrival, so the level nets to
     * nothing and passes nothing down: a transfer explodes nothing and books no capacity (§2.4). Whatever consumes
     * the receipt is floored at the arrival through the ledger's allocation, the existing mechanism (§8.4).
     *
     * <p>Every level is searched against the demand's own due date. A component's own need date is only known in
     * Phase 1, after explosion has been decided, so a transferred component may be dated a little early; the case
     * for transfers is the level a demand is for, where the two dates are the same.</p>
     */
    private void coverByTransfer(PlanNode node, Timestamp dueDate) {
        if (transferSearch == null || !stockedProducts.contains(node.productId)) {
            return;
        }
        BigDecimal shortfall = node.dependentDemand.subtract(node.availableBefore);
        if (shortfall.signum() <= 0) {
            return;
        }
        MrpTransferSearch.Decision decision = transferSearch.decide(node.productId, shortfall, dueDate);
        if (decision.getKind() == MrpTransferSearch.Kind.MAKE_OR_BUY) {
            return;
        }
        materialLedger.scheduleReceipt(node.productId, shortfall, decision.getArrivalDate());
        node.availableBefore = node.availableBefore.add(shortfall);
        node.transfer = decision;
    }

    /**
     * When this run's <b>whole</b> requirement would be finished, past the fence if that is where it lands.
     *
     * <p>A run that makes all of its order finishes when its booked work ends. One that makes only part of it
     * carries on from there through the working calendar for the units still outstanding — the incremental run
     * time, taken as the difference between the whole order's work content and the booked batch's, so the setup
     * already performed is not charged twice. A run that makes nothing already carries that full walk from its
     * pegged start, so it is returned untouched.</p>
     */
    private Timestamp wholeOrderCompletion(ManufacturedRun run, BigDecimal orderQuantity, BigDecimal unmet) {
        if (unmet.compareTo(BigDecimal.ZERO) <= 0 || run.quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return run.effectiveCompletion;
        }
        long outstanding = workMillisOf(run.node.productId, run.node.taskWorkEfforts, orderQuantity)
                - workMillisOf(run.node.productId, run.node.taskWorkEfforts, run.quantity);
        if (outstanding <= 0L) {
            return run.effectiveCompletion;
        }
        return capacityContext.workingTimeEnd(primaryFixedAssetId(run.node.taskWorkEfforts),
                run.effectiveCompletion, outstanding);
    }

    /** The machine time a level's routing takes to deliver the good units given, started for its planned yield. */
    private long workMillisOf(String productId, List<GenericValue> tasks, BigDecimal good) {
        return buildTaskLoads(productId, tasks, startsFor(productId, good)).stream()
                .mapToLong(TaskLoad::getTotalTimeMillis).sum();
    }

    /**
     * The bought component THIS level consumes that arrives last after its need, or null when none of its own is
     * late; its arrival, less how long after the level's start the operation consuming it starts, is when the level
     * can begin. Scoped to the level's own components on purpose: a late raw in another branch of the tree must not
     * hold it back.
     */
    private static String latestLateComponent(ManufacturedRun run, Map<String, List<PlanNode>> childrenByParent,
            Map<String, Timestamp> lateArrivalByComponent) {
        String latest = null;
        Timestamp latestFloor = null;
        for (PlanNode node : childrenByParent.getOrDefault(run.node.productId, List.of())) {
            Timestamp arrival = node.manufactured ? null : lateArrivalByComponent.get(node.productId);
            Timestamp floor = startFloor(arrival, node, run.schedule);
            if (floor != null && (latestFloor == null || floor.after(latestFloor))) {
                latest = node.productId;
                latestFloor = floor;
            }
        }
        return latest;
    }

    /**
     * The earliest a level can start for a part of it ready at {@code ready}. The part is needed when the operation
     * consuming it starts, as its need date is set ({@link #consumingStart}), so the level can start as long before
     * the part is ready as that operation starts after the level's own start in its schedule.
     *
     * @return the moment, or {@code ready} itself when the part is consumed at the level's start or either is unknown
     */
    private static Timestamp startFloor(Timestamp ready, PlanNode part, OrderSchedule schedule) {
        return part == null ? ready : startFloorAt(ready, part.consumingOperationId, schedule);
    }

    /** The earliest a level can start for a part ready at {@code ready} and consumed by the operation given. */
    private static Timestamp startFloorAt(Timestamp ready, String operationId, OrderSchedule schedule) {
        Timestamp start = schedule.getRequirementStartDate();
        Timestamp need = ready == null ? null : operationStart(operationId, schedule.getTaskStartDates(), start);
        if (start == null || need == null || !need.after(start)) {
            return ready;
        }
        return new Timestamp(ready.getTime() - (need.getTime() - start.getTime()));
    }

    /**
     * The earliest a level can start for the stock and supply on order already claimed for a part of it. A part its BoM
     * lists at several operations is checked use by use, each share against its own operation's start, the latest
     * winning; any other part against the operation consuming it.
     */
    private static Timestamp supplyFloor(PlanNode part, OrderSchedule schedule, Map<String, Timestamp> supplyArrivalFloors,
            Map<String, Map<String, Timestamp>> supplyArrivalByUse) {
        Map<String, Timestamp> byUse = part.uses == null ? null : supplyArrivalByUse.get(part.productId);
        if (byUse == null) {
            return startFloor(supplyArrivalFloors.get(part.productId), part, schedule);
        }
        Timestamp floor = null;
        for (Map.Entry<String, Timestamp> arrival : byUse.entrySet()) {
            floor = later(floor, startFloorAt(arrival.getValue(), arrival.getKey(), schedule));
        }
        return floor;
    }

    /** When the operation of a level consuming a part starts: the one its BOM line names, else the level's start. */
    private static Timestamp consumingStart(PlanNode part, Map<String, Timestamp> taskStarts, Timestamp orderStart) {
        return operationStart(part.consumingOperationId, taskStarts, orderStart);
    }

    /** When an operation of a level starts, else the level's own start when the operation is none or not scheduled. */
    private static Timestamp operationStart(String operationId, Map<String, Timestamp> taskStarts, Timestamp orderStart) {
        Timestamp start = (operationId == null || taskStarts == null) ? null : taskStarts.get(operationId);
        return start != null ? start : orderStart;
    }

    /**
     * The machine whose calendar governs when this routing can start: its first capacity-bearing task. Steps with
     * no machine are instantaneous and impose no calendar of their own.
     */
    private String primaryFixedAssetId(List<GenericValue> tasks) {
        return UtilValidate.isEmpty(tasks) ? null : tasks.stream().map(task -> task.getString("fixedAssetId"))
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * The most parent units the parts below can support: for each manufactured child, what it actually produced
     * plus the stock already applied to it, converted into parent units. Children that are purchased (or absent
     * from the run list) are covered by the material ledger and place no extra cap here.
     *
     * <p>Needed because a level re-sized down to the capacity left after its inputs arrive must not leave its
     * parent planning units for which no components exist.</p>
     */
    private BigDecimal supportedByChildren(ManufacturedRun run,
            Map<String, List<ManufacturedRun>> runsByParent, Map<String, PlanNode> nodesByProduct,
            Map<String, BigDecimal> producedByProduct, Map<String, BigDecimal> stockApplied) {
        BigDecimal supported = null;
        for (ManufacturedRun other : runsByParent.getOrDefault(run.node.productId, List.of())) {
            BigDecimal produced = producedByProduct.get(other.node.productId);
            if (produced == null) {
                continue; // not resolved yet (should not happen deepest-first) - do not cap on unknown
            }
            BigDecimal available = produced.add(
                    stockApplied.getOrDefault(other.node.productId, BigDecimal.ZERO));
            PlanNode childNode = nodesByProduct.get(other.node.productId);
            BigDecimal parentUnits = (childNode == null) ? null : parentsSupportedBy(childNode, run.node, available);
            if (parentUnits == null) {
                continue;
            }
            supported = (supported == null) ? parentUnits : supported.min(parentUnits);
        }
        return supported == null ? run.quantity : supported;
    }

    /**
     * This demand's nodes grouped by the level that consumes them, in node order, built once so every "children of
     * this level" lookup is direct rather than a scan of the whole tree (quadratic on a deep bill of materials).
     */
    private static Map<String, List<PlanNode>> childrenByParent(List<PlanNode> nodes) {
        Map<String, List<PlanNode>> byParent = new HashMap<>();
        for (PlanNode node : nodes) {
            if (node.parentProductId != null) {
                byParent.computeIfAbsent(node.parentProductId, k -> new ArrayList<>()).add(node);
            }
        }
        return byParent;
    }

    /**
     * How much of each level's own demand can actually be produced or obtained inside the planning fence, in that
     * level's units — the subtree bottleneck, resolved deepest-first.
     *
     * <p>A figure per level is what lets every requirement carry <b>its own</b> shortage, so a level whose children
     * can cover it and whose own capacity is ample is not short at all. A level is limited by four things: its own
     * demand, what it can make or buy in the fence ({@link PlanNode#supplyUnits}), what each child can supply —
     * the child's producible quantity converted into parent units by the per-parent BOM ratio — and, for a made
     * level, what the whole chain can make in time ({@link #chainSizing}): a component only by the moment the level
     * consuming it must start, the demand's own product by the horizon's end.</p>
     *
     * @param nodes this demand's exploded BOM
     * @return producible quantity per productId, in that product's own units
     */
    private Map<String, BigDecimal> producibleByNode(List<PlanNode> nodes, Map<String, String> reasons,
            Map<String, List<PlanNode>> childrenByParent) {
        List<PlanNode> deepestFirst = new LinkedList<>(nodes);
        deepestFirst.sort(Comparator.comparingInt((PlanNode n) -> n.depth).reversed());
        Map<String, BigDecimal> producible = new HashMap<>();
        Map<String, MrpChainSizer.Result> chain = chainSizing(nodes, childrenByParent);
        for (PlanNode node : deepestFirst) {
            // Sized for the lot, so a level able to make it makes it whole.
            BigDecimal planned = node.dependentDemand.add(node.lotExtra);
            BigDecimal capped = planned.min(node.supplyUnits);
            // Why this level fell short, recorded as the cap is applied. Reconstructing it afterwards is not
            // possible: once the minimum has been taken, the losing terms are gone.
            String reason = capped.compareTo(planned) < 0
                    ? (node.manufactured ? CAPACITY : MATERIAL) : null;
            // A made level can make no more than its chain can by the moment it is needed (R25). Where a component
            // limited in quantity bound it - made, or bought but only from stock - the component is named, as below,
            // so the reason leads to where it ran out; a part bought in time only delays, and leaves the level's own
            // capacity after it.
            MrpChainSizer.Result inChain = node.manufactured ? chain.get(node.productId) : null;
            if (inChain != null) {
                BigDecimal chainUnits = BigDecimal.valueOf(Math.floor(inChain.units() + CHAIN_ROUNDING))
                        .setScale(QTY_SCALE, RoundingMode.DOWN);
                if (chainUnits.compareTo(capped) < 0) {
                    capped = chainUnits;
                    PlanNode part = inChain.bindingPart() == null ? null
                            : nodes.stream().filter(n -> n.productId.equals(inChain.bindingPart())).findFirst()
                                    .orElse(null);
                    reason = part != null && (part.manufactured || !deliverableWithinHorizon(part.productId))
                            ? CAPPED_BY_COMPONENT + part.productId : CAPACITY;
                }
            }
            for (PlanNode child : childrenByParent.getOrDefault(node.productId, List.of())) {
                BigDecimal childProducible = producible.get(child.productId);
                BigDecimal supported = (childProducible == null) ? null
                        : parentsSupportedBy(child, node, childProducible);
                if (supported == null) {
                    continue;
                }
                // Whole parent units this child can support: partial sets cannot be assembled. The parent's own
                // firm supply is added back on, because components are exploded from the parent's NET requirement
                // and the netted units consume no components at all - so this figure has to be lifted onto the
                // same GROSS scale as the dependentDemand and supplyUnits it is compared against, or the firm
                // supply would be subtracted twice.
                BigDecimal supportedParents = supported.add(node.availableBefore);
                if (supportedParents.compareTo(capped) < 0) {
                    capped = supportedParents;
                    reason = CAPPED_BY_COMPONENT + child.productId;
                }
            }
            producible.put(node.productId, capped.max(BigDecimal.ZERO));
            // Only a level that cannot cover its own demand is held back: one that falls short of its lot alone just
            // makes less surplus.
            if (reason != null && capped.compareTo(node.dependentDemand) < 0) {
                reasons.put(node.productId, reason);
            }
        }
        if (!chain.isEmpty()) {
            capShortLevelsToTheirUse(nodes, producible);
        }
        return producible;
    }

    /**
     * What each made level of this demand can make in its chain, by productId (OFBIZ-13462, R25): the demand's own
     * product by the horizon's end, every other level by the moment the level consuming it must start, since a level
     * starts only once the whole batch of its components is finished. Empty when no routing of the tree books machine
     * time, so nothing changes for it.
     *
     * <p>A machine's free time is read per day as {@link #capacityByAsset} reads it. Where levels that run at the same
     * time - neither a component of the other - share a machine, each is given the machine's free time in proportion
     * to its time per unit of the demand's own product, so they are not both counted on the same hours. A level and its
     * own component never share hours: the component's work is before the switch-over moment, the level's after.</p>
     */
    private Map<String, MrpChainSizer.Result> chainSizing(List<PlanNode> nodes,
            Map<String, List<PlanNode>> childrenByParent) {
        // With capacity off a machine never cuts a quantity, so the chain is not sized (R25).
        if (capacityContext.isCapacityOff()) {
            return Map.of();
        }
        PlanNode root = nodes.stream().filter(n -> n.depth == 0 || n.parentProductId == null).findFirst().orElse(null);
        if (root == null) {
            return Map.of();
        }
        MrpCapacityLedger ledger = capacityContext.getLedger();
        int horizon = ledger.getHorizonDays();
        // Each made level's operations that book machine time, in routing order: {asset, setup, per unit}.
        Map<String, List<SizingOp>> operations = new HashMap<>();
        // Each machine's time per unit of the demand's own product, per level using it.
        Map<String, Map<String, Double>> loadByAsset = new HashMap<>();
        for (PlanNode node : nodes) {
            if (!node.manufactured || UtilValidate.isEmpty(node.taskWorkEfforts)) {
                continue;
            }
            List<SizingOp> steps = new ArrayList<>();
            RoutingYield routingYield = yieldOf(node.productId);
            for (int i = 0; i < node.taskWorkEfforts.size(); i++) {
                GenericValue task = node.taskWorkEfforts.get(i);
                // A task with alternates is sized on the one able to make the most, as the order can run there.
                MrpTaskResources.Option option = bestForSizing(task, capacityContext.getRunStartDate(), false);
                if (option == null) {
                    continue;
                }
                String fixedAssetId = option.fixedAssetId();
                long[] times = timesOn(task, option);
                long setup = times[0];
                long perUnit = times[1];
                if (!ledger.isTracked(fixedAssetId) || (setup <= 0L && perUnit <= 0L)) {
                    continue;
                }
                // The chain sizes a level in its good units, and a task works the units reaching it: for each good
                // unit, the share of the starts reaching the task over the yield.
                double perGoodUnit = perUnit * routingYield.arrival(i).doubleValue()
                        / routingYield.combined().doubleValue();
                steps.add(new SizingOp(fixedAssetId, setup, perGoodUnit, splitAmongAlternates
                        ? alternatesAtTheRateOf(task, perUnit) : Map.of()));
                double perRootUnit = perGoodUnit * (node.ratioPerFg == null ? 1d : node.ratioPerFg.doubleValue());
                loadByAsset.computeIfAbsent(fixedAssetId, k -> new HashMap<>()).merge(node.productId, perRootUnit,
                        Double::sum);
            }
            operations.put(node.productId, steps);
        }
        if (operations.values().stream().allMatch(List::isEmpty)) {
            return Map.of();
        }
        Map<String, PlanNode> byProduct = new HashMap<>();
        for (PlanNode node : nodes) {
            byProduct.put(node.productId, node);
        }
        Map<String, double[]> freeByAsset = new HashMap<>();
        MrpChainSizer.Level top = chainLevel(root, childrenByParent, operations, loadByAsset, byProduct, freeByAsset,
                ledger, horizon);
        return MrpChainSizer.size(top, horizon);
    }

    /**
     * A task's tracked alternates, each with the factor turning its free time into the primary's: the primary's time
     * per unit over the alternate's, so an hour on a slower machine counts for less than an hour on the primary.
     */
    private Map<String, Double> alternatesAtTheRateOf(GenericValue task, long primaryPerUnit) {
        Map<String, Double> alternates = new LinkedHashMap<>();
        for (MrpTaskResources.Option option : optionsFor(task)) {
            if (option.isPrimary()) {
                continue;
            }
            capacityContext.ensureAsset(option.fixedAssetId());
            long perUnit = timesOn(task, option)[1];
            if (capacityContext.getLedger().isTracked(option.fixedAssetId()) && perUnit > 0L && primaryPerUnit > 0L) {
                alternates.put(option.fixedAssetId(), (double) primaryPerUnit / perUnit);
            }
        }
        return alternates;
    }

    /**
     * One operation of a made level as the chain sizing reads it.
     *
     * @param assetId the machine it is sized on
     * @param setup its setup time, in milliseconds
     * @param perUnit its time per good unit of the level, in milliseconds
     * @param alternates the resources it may be shared with, each at its rate relative to the machine's; empty when
     *        it is not shared
     */
    private record SizingOp(String assetId, long setup, double perUnit, Map<String, Double> alternates) { }

    /** One level of {@link #chainSizing} and, under it, its components. */
    private MrpChainSizer.Level chainLevel(PlanNode node, Map<String, List<PlanNode>> childrenByParent,
            Map<String, List<SizingOp>> operations, Map<String, Map<String, Double>> loadByAsset,
            Map<String, PlanNode> byProduct, Map<String, double[]> freeByAsset, MrpCapacityLedger ledger,
            int horizon) {
        double stock = node.availableBefore == null ? 0d : node.availableBefore.doubleValue();
        MrpChainSizer.Level level;
        if (node.manufactured) {
            List<MrpChainSizer.Step> steps = new ArrayList<>();
            for (SizingOp op : operations.getOrDefault(node.productId, List.of())) {
                String asset = op.assetId();
                double[] free = freeByAsset.computeIfAbsent(asset, a -> {
                    double[] perDay = new double[horizon];
                    for (int d = 0; d < horizon; d++) {
                        perDay[d] = ledger.usable(a, d);
                    }
                    return perDay;
                });
                double share = shareOfMachine(node, asset, loadByAsset, byProduct);
                double[] scaled = free;
                Map<String, Double> alternates = op.alternates();
                if (share < 1d || !alternates.isEmpty()) {
                    scaled = new double[horizon];
                    for (int d = 0; d < horizon; d++) {
                        scaled[d] = free[d] * share;
                    }
                    // A task shared among its resources also has their free time, at the primary's rate.
                    for (Map.Entry<String, Double> alternate : alternates.entrySet()) {
                        for (int d = 0; d < horizon; d++) {
                            scaled[d] += ledger.usable(alternate.getKey(), d) * alternate.getValue();
                        }
                    }
                }
                steps.add(new MrpChainSizer.Step(op.setup(), op.perUnit(), scaled));
            }
            level = MrpChainSizer.Level.made(node.productId, stock, steps);
        } else {
            level = MrpChainSizer.Level.bought(node.productId, stock, arrivalPosition(node.productId, ledger));
        }
        for (PlanNode child : childrenByParent.getOrDefault(node.productId, List.of())) {
            BigDecimal perParent = childPerParent(child, node);
            if (perParent != null) {
                level.part(chainLevel(child, childrenByParent, operations, loadByAsset, byProduct, freeByAsset,
                        ledger, horizon), perParent.doubleValue());
            }
        }
        return level;
    }

    /**
     * The share of a machine's free time a level gets in its chain: all of it, unless levels running at the same time
     * as it - neither its component nor consuming it - use the machine too, then in proportion to its time per unit.
     */
    private static double shareOfMachine(PlanNode node, String asset, Map<String, Map<String, Double>> loadByAsset,
            Map<String, PlanNode> byProduct) {
        Map<String, Double> loads = loadByAsset.getOrDefault(asset, Map.of());
        double own = loads.getOrDefault(node.productId, 0d);
        double concurrent = 0d;
        for (Map.Entry<String, Double> load : loads.entrySet()) {
            String other = load.getKey();
            if (!other.equals(node.productId) && !isAbove(other, node.productId, byProduct)
                    && !isAbove(node.productId, other, byProduct)) {
                concurrent += load.getValue();
            }
        }
        return own <= 0d || concurrent <= 0d ? 1d : own / (own + concurrent);
    }

    /** Whether a level consumes another, directly or through levels in between. */
    private static boolean isAbove(String upper, String lower, Map<String, PlanNode> byProduct) {
        Set<String> seen = new HashSet<>();
        PlanNode cursor = byProduct.get(lower);
        while (cursor != null && cursor.parentProductId != null && seen.add(cursor.productId)) {
            if (cursor.parentProductId.equals(upper)) {
                return true;
            }
            cursor = byProduct.get(cursor.parentProductId);
        }
        return false;
    }

    /**
     * Holds a made level that is short anyway to what the level consuming it can use (R25), top down. By the moment its
     * parent must start, a component faster than its bottleneck sibling could have more ready than the parent will
     * ever consume, and making it would only fill its machine with parts nobody uses. A level able to cover its whole
     * demand is left as it is, so this never makes a level short.
     */
    private void capShortLevelsToTheirUse(List<PlanNode> nodes, Map<String, BigDecimal> producible) {
        Map<String, PlanNode> byProduct = new HashMap<>();
        for (PlanNode node : nodes) {
            byProduct.put(node.productId, node);
        }
        List<PlanNode> topDown = new ArrayList<>(nodes);
        topDown.sort(Comparator.comparingInt((PlanNode n) -> n.depth));
        for (PlanNode node : topDown) {
            PlanNode parent = node.parentProductId == null ? null : byProduct.get(node.parentProductId);
            BigDecimal own = producible.get(node.productId);
            BigDecimal parentMakes = parent == null ? null : producible.get(parent.productId);
            if (!node.manufactured || parent == null || own == null || parentMakes == null
                    || own.compareTo(node.dependentDemand) >= 0) {
                continue;
            }
            BigDecimal perParent = childPerParent(node, parent);
            if (perParent == null) {
                continue;
            }
            BigDecimal parentStock = parent.availableBefore == null ? BigDecimal.ZERO : parent.availableBefore;
            BigDecimal parentMade = parentMakes.subtract(parentStock).max(BigDecimal.ZERO);
            // A parent started for a planned yield consumes the parts of the units it starts, as its dependent
            // demand counts them, not of the good units they deliver.
            BigDecimal used = yieldOf(parent.productId).combined().compareTo(BigDecimal.ONE) == 0
                    ? parentMade.multiply(perParent)
                    : partsNeeded(node.productId, partsDrawn(parent.productId, startsFor(parent.productId, parentMade),
                            node.uses, node.consumingOperationId, partsPerStart(node, parent)));
            used = used.setScale(QTY_SCALE, RoundingMode.UP);
            if (used.compareTo(own) < 0) {
                producible.put(node.productId, used);
            }
        }
    }

    /**
     * The day position a purchase of this product ordered now arrives at ({@link #earliestArrivalIfOrderedNow}): from
     * then on it is there as wanted. Infinite when it cannot arrive inside the horizon, so only its stock counts.
     */
    private double arrivalPosition(String productId, MrpCapacityLedger ledger) {
        if (!deliverableWithinHorizon(productId)) {
            return Double.POSITIVE_INFINITY;
        }
        try {
            long arrival = earliestArrivalIfOrderedNow(productId).getTime();
            int day = ledger.dayOffset(arrival);
            if (day < 0) {
                return arrival < MrpCapacityLedger.floorToDay(referenceDate.getTime()) ? 0d : Double.POSITIVE_INFINITY;
            }
            return day + (arrival - MrpCapacityLedger.floorToDay(arrival)) / (double) MILLIS_PER_CALENDAR_DAY;
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not date the purchase of " + productId + ": " + e.getMessage(),
                    MODULE);
            return Double.POSITIVE_INFINITY;
        }
    }

    /**
     * Child units consumed per good parent unit, or null when either BOM ratio is absent or not positive, so a missing
     * ratio places no cap instead of being divided by. A fraction over the parent's planned yield, so it serves only
     * where a level is sized or shared out in fractions; whole units are turned into one another by
     * {@link #partsPerStart(PlanNode, PlanNode)}.
     */
    private BigDecimal childPerParent(PlanNode child, PlanNode parent) {
        if (child.ratioPerFg == null || child.ratioPerFg.compareTo(BigDecimal.ZERO) <= 0
                || parent.ratioPerFg == null || parent.ratioPerFg.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        if (child.uses != null) {
            BigDecimal perParent = MrpPartUse.perStart(child.uses, op -> shareReaching(parent.productId, op))
                    .divide(yieldOf(parent.productId).combined(), QTY_SCALE + 4, RoundingMode.HALF_UP);
            return perParent.compareTo(BigDecimal.ZERO) > 0 ? perParent : null;
        }
        BigDecimal perParent = child.perParentStart == null
                ? child.ratioPerFg.divide(parent.ratioPerFg, QTY_SCALE + 4, RoundingMode.HALF_UP)
                : child.perParentStart.multiply(shareReaching(parent.productId, child.consumingOperationId))
                        .divide(yieldOf(parent.productId).combined(), QTY_SCALE + 4, RoundingMode.HALF_UP);
        return perParent.compareTo(BigDecimal.ZERO) > 0 ? perParent : null;
    }

    /** The parts of a level per unit of its parent started and reaching the operation consuming it; null with none. */
    private BigDecimal partsPerStart(PlanNode child, PlanNode parent) {
        return partsPerStart(child.perParentStart, child.ratioPerFg, parent.productId, parent.ratioPerFg,
                child.consumingOperationId);
    }

    /**
     * The parts of a component per unit of its parent started and reaching the operation consuming it: the BoM's own
     * quantity, scrap included. The planned yield is applied once, where the parent's good units are turned into the
     * units it starts, and the parts follow from those at the BoM's quantity, as 264 boards started need 264 decks and
     * 528 veneers at two a deck. A component reached by more than one path has no one BoM quantity, and is given its
     * share of the ratios per root unit as before.
     *
     * @param perParentStart the BoM's quantity per parent unit, null for a component reached by more than one path
     * @param ratio the component's ratio per good root unit
     * @param parentId the parent the component is consumed by
     * @param parentRatio the parent's ratio per good root unit
     * @param operationId the parent's operation consuming the component, null when the BoM names none
     * @return the parts per unit reaching the operation, null when the ratios give none
     */
    private BigDecimal partsPerStart(BigDecimal perParentStart, BigDecimal ratio, String parentId,
            BigDecimal parentRatio, String operationId) {
        if (perParentStart != null) {
            return perParentStart;
        }
        if (ratio == null || ratio.signum() <= 0 || parentRatio == null || parentRatio.signum() <= 0) {
            return null;
        }
        return ratio.multiply(yieldOf(parentId).combined())
                .divide(parentRatio.multiply(shareReaching(parentId, operationId)), QTY_SCALE + 4, RoundingMode.HALF_UP);
    }

    /**
     * The whole good units of a parent the units of one of its parts support: the parts are turned into the units of
     * the parent started at the BoM's quantity, and those into the good units they deliver by the parent's planned
     * yield, so 528 veneers at two a deck support 264 decks started, and 264 boards started at 0.95 make 250 good.
     *
     * @return the whole good units, null when the ratios give no quantity per parent
     */
    private BigDecimal parentsSupportedBy(PlanNode child, PlanNode parent, BigDecimal available) {
        if (child.uses != null) {
            BigDecimal starts = MrpPartUse.startsCovered(child.uses, available,
                    op -> shareReaching(parent.productId, op), countedInWholeUnits(parent.productId));
            return starts == null ? null
                    : goodFrom(parent.productId, starts).setScale(0, RoundingMode.DOWN).setScale(QTY_SCALE);
        }
        BigDecimal perStart = partsPerStart(child, parent);
        if (perStart == null || perStart.signum() <= 0) {
            return null;
        }
        BigDecimal reaching = MrpBottleneckSizer.wholeUnits(available, perStart);
        BigDecimal share = shareReaching(parent.productId, child.consumingOperationId);
        BigDecimal starts = share.compareTo(BigDecimal.ONE) == 0 ? reaching : MrpBottleneckSizer.wholeUnits(reaching, share);
        return goodFrom(parent.productId, starts).setScale(0, RoundingMode.DOWN).setScale(QTY_SCALE);
    }

    /**
     * Which level actually bound this demand, and why — {@code "DSK15144-00 (capacity)"}.
     *
     * <p>The bottleneck sizer's own label is usually null: capacity is measured over the whole horizon and a
     * procurable raw imposes no ceiling, so most nodes carry none. A shortage must still say what ran out, and the
     * answer is in the per-level producible figures the plan is built from: the level whose own demand it falls
     * furthest below is the one that bound the order.</p>
     *
     * <p>The chain is followed from the demand's own product DOWN to where it originates: a level capped by a
     * component says so, and that component is asked in turn, until one is reached that ran out of capacity or
     * material itself. Naming the first level in the chain would always name the finished good — its shortfall is
     * by definition at least as large as that of whatever caused it — which is true and useless. What a planner
     * needs is the part that ran out, not the order that suffered for it.</p>
     *
     * <p>Where no chain resolves, the largest deficit is used, compared in ROOT units so levels consuming
     * different quantities per finished unit are weighed on the same scale.</p>
     */
    private Binding bindingLevel(String rootProductId, List<PlanNode> nodes, Map<String, BigDecimal> producible,
            Map<String, String> reasons, String fallback) {
        String cursor = rootProductId;
        Set<String> visited = new HashSet<>();
        while (cursor != null && visited.add(cursor)) {
            String reason = reasons.get(cursor);
            if (reason == null) {
                break;
            }
            if (!reason.startsWith(CAPPED_BY_COMPONENT)) {
                return new Binding(cursor, reason);
            }
            cursor = reason.substring(CAPPED_BY_COMPONENT.length());
        }
        Binding worst = null;
        BigDecimal worstInRootUnits = BigDecimal.ZERO;
        for (PlanNode node : nodes) {
            BigDecimal deficit = node.dependentDemand
                    .subtract(producible.getOrDefault(node.productId, BigDecimal.ZERO));
            if (deficit.compareTo(BigDecimal.ZERO) <= 0 || node.ratioPerFg == null
                    || node.ratioPerFg.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal inRootUnits = deficit.divide(node.ratioPerFg, QTY_SCALE, RoundingMode.HALF_UP);
            if (inRootUnits.compareTo(worstInRootUnits) > 0) {
                worstInRootUnits = inRootUnits;
                worst = new Binding(node.productId, reasons.getOrDefault(node.productId, DEMAND));
            }
        }
        return worst != null ? worst : new Binding(fallback, null);
    }

    /**
     * Frozen BOM structure for a root product: per-unit ratios + manufactured flags, exploded once per run and yield
     * period.
     */
    private List<FrozenNode> frozenBom(String rootProductId) {
        // The ratios hold the planned yields of the levels above each part, so they are kept per yield period.
        return bomCache.computeIfAbsent(rootProductId + "#" + yieldPeriod(), k -> explodeUnit(rootProductId));
    }

    /**
     * Explode a product's BOM into one node <b>per product</b>, not per BOM path.
     *
     * <p>A component used at more than one point in the tree comes back from the explosion once per path. Every
     * per-level figure this planner keeps — producible, net requirement, stock applied, need date — is held
     * against a product, so two nodes sharing a productId overwrote one another: the same on-hand stock was
     * applied twice, and the raw could raise a second requisition at its full minimum order quantity. Summing the
     * paths into a single node makes the data match that model and is what MRP means by dependent demand: the
     * total a product is needed for, netted once.</p>
     *
     * <p>The merged node keeps the <b>deepest</b> depth of its occurrences, so it is still planned after every
     * parent that consumes it and sized before them. It names only one consuming parent, so a shared component
     * caps that parent's producible quantity rather than all of them — a known limitation, and a far smaller one
     * than double-counting its stock.</p>
     */
    private List<FrozenNode> explodeUnit(String rootProductId) {
        Map<String, FrozenNode> byProduct = new LinkedHashMap<>();
        try {
            BOMTree tree = new BOMTree(rootProductId, "MANUF_COMPONENT", referenceDate, BOMTree.EXPLOSION, delegator,
                    dispatcher, userLogin);
            tree.setRootQuantity(BigDecimal.ONE); // explode at unit quantity: node quantities are per-root-unit ratios
            List<BOMNode> flat = new LinkedList<>();
            tree.print(flat);
            // The parent node each product was first reached under, and the products reached under more than one: a
            // second row under the same parent node is another use of the component, a second path is merged as before.
            Map<String, BOMNode> firstParent = new HashMap<>();
            Set<String> severalPaths = new HashSet<>();
            for (BOMNode bomNode : flat) {
                GenericValue product = bomNode.getProduct();
                if (product == null) {
                    continue;
                }
                BigDecimal ratio = bomNode.getQuantity();
                if (ratio == null || ratio.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                String productId = product.getString("productId");
                // Each level above is started for its planned yield, and a part is needed for the units reaching the
                // operation consuming it: the ratio is per good unit of the root.
                BOMNode below = bomNode;
                for (BOMNode above = bomNode.getParentNode(); above != null; below = above, above = above.getParentNode()) {
                    if (above.getProduct() != null) {
                        String aboveId = above.getProduct().getString("productId");
                        ratio = ratio.multiply(shareReaching(aboveId, consumingOperation(below)))
                                .divide(yieldOf(aboveId).combined(), QTY_SCALE + 4, RoundingMode.HALF_UP);
                    }
                }
                // Kept at the precision it was divided at: a ratio over a yield cut to the quantity scale, e.g.,
                // 1 / 0.95 as 1.052632, comes back times the yield as a part and a fraction too many.
                BigDecimal scaled = ratio.setScale(QTY_SCALE + 4, RoundingMode.HALF_UP);
                FrozenNode existing = byProduct.get(productId);
                if (existing != null) {
                    BigDecimal perParent = quantityPerParent(bomNode);
                    if (!severalPaths.contains(productId) && bomNode.getParentNode() == firstParent.get(productId)
                            && perParent != null && (existing.uses != null || existing.perParentStart != null)) {
                        // Listed again by the same parent at another operation: one more use, needed when its own
                        // operation starts. The earliest use governs until netting knows which one is left short.
                        List<MrpPartUse> uses = existing.uses != null ? existing.uses
                                : List.of(new MrpPartUse(existing.consumingOperationId, existing.perParentStart));
                        existing.uses = MrpPartUse.with(uses, new MrpPartUse(consumingOperation(bomNode), perParent),
                                routingOrder(existing.parentProductId));
                        existing.ratioPerRootUnit = existing.ratioPerRootUnit.add(scaled);
                        existing.perParentStart = null;
                        existing.consumingOperationId = existing.uses.get(0).operationId();
                        continue;
                    }
                    // Same product reached by another path: add its share, and treat the level as the deepest of
                    // its occurrences so it is still sized before - and planned after - every parent using it.
                    severalPaths.add(productId);
                    existing.uses = null;
                    existing.ratioPerRootUnit = existing.ratioPerRootUnit.add(scaled);
                    existing.perParentStart = null;
                    existing.depth = Math.max(existing.depth, bomNode.getDepth());
                    continue;
                }
                FrozenNode node = new FrozenNode();
                node.productId = productId;
                node.ratioPerRootUnit = scaled;
                node.perParentStart = quantityPerParent(bomNode);
                node.manufactured = bomNode.isManufactured();
                // Where this node sits in the tree, so one demand's levels can be scheduled in dependency
                // order, and WHICH operation of the parent consumes it - a component is needed when the
                // operation that consumes it starts, not merely when the parent order starts.
                node.depth = bomNode.getDepth();
                BOMNode parent = bomNode.getParentNode();
                if (parent != null && parent.getProduct() != null) {
                    node.parentProductId = parent.getProduct().getString("productId");
                }
                GenericValue assoc = bomNode.getProductAssoc();
                if (assoc != null) {
                    node.consumingOperationId = assoc.getString("routingWorkEffortId");
                }
                byProduct.put(productId, node);
                firstParent.put(productId, bomNode.getParentNode());
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "Constrained MRP: error exploding " + rootProductId + ": " + e.getMessage(), MODULE);
        }
        return new LinkedList<>(byProduct.values());
    }

    /** A made product's routing operations in the order they run, empty for a product with no routing. */
    private List<String> routingOrder(String productId) {
        if (productId == null) {
            return List.of();
        }
        List<String> order = new ArrayList<>();
        for (GenericValue task : cachedRoutingTasks(productId)) {
            order.add(task.getString("workEffortId"));
        }
        return order;
    }

    private List<GenericValue> cachedRoutingTasks(String productId) {
        return routingTasksCache.computeIfAbsent(productId, this::routingTasks);
    }

    private List<ConstraintNode> toConstraintNodes(List<PlanNode> nodes) {
        return nodes.stream().map(n -> new ConstraintNode(n.productId, n.ceiling)).collect(Collectors.toList());
    }

    // ------------------------------------------------------------------
    // Capacity helpers
    // ------------------------------------------------------------------

    /**
     * Max units each machine of a manufactured product's routing can produce from {@code notBefore} (the whole
     * planning horizon when null) to the horizon's end, for the machines on which capacity binds. Sizing against the
     * horizon (not the to-due window) means insufficient capacity before the due date <b>delays</b> the order rather
     * than shorting it — shorting happens only when the demand exceeds the entire horizon's capacity.
     *
     * @param ifFree true to count the machines as if nothing were booked on them
     * @return units per machine, in routing order; empty when capacity binds on none of them
     */
    private Map<String, Long> capacityByAsset(String productId, List<GenericValue> tasks, Timestamp notBefore,
            boolean ifFree) {
        Map<String, Long> unitsByAsset = new LinkedHashMap<>();
        if (UtilValidate.isEmpty(tasks)) {
            return unitsByAsset;
        }
        RoutingYield routingYield = yieldOf(productId);
        for (int i = 0; i < tasks.size(); i++) {
            GenericValue task = tasks.get(i);
            // A task with alternates is sized on the one able to make the most, as the order can run there.
            MrpTaskResources.Option option = bestForSizing(task, notBefore, ifFree);
            if (option == null) {
                continue;
            }
            String fixedAssetId = option.fixedAssetId();
            long[] times = timesOn(task, option);
            long setup = times[0];
            // No phantom floor: a step with neither setup nor run time is instantaneous (it consumes no capacity),
            // so it must not cap the quantity. A 1 ms/unit default would throttle such a step's product to the
            // machine's millisecond count instead of leaving it unbounded.
            long perUnit = times[1];
            if (setup <= 0L && perUnit <= 0L) {
                continue;
            }
            long usable = ifFree ? capacityContext.windowGrossFrom(fixedAssetId, notBefore)
                    : capacityContext.windowUsableFrom(fixedAssetId, notBefore);
            long maxUnits = MrpCapacityScheduler.maxUnitsSchedulable(usable, setup, perUnit);
            if (maxUnits == Long.MAX_VALUE) {
                continue;
            }
            if (splitAmongAlternates) {
                // Shared among its resources, the task can make what all of them make together.
                maxUnits = unitsOnEveryOption(task, notBefore, ifFree);
            }
            if (maxUnits != Long.MAX_VALUE) {
                // The units a task can work are those reaching it, so the good units of the product they stand for
                // are those times the yield, over the share of the starts reaching the task.
                maxUnits = BigDecimal.valueOf(maxUnits).multiply(routingYield.combined())
                        .divide(routingYield.arrival(i), 0, RoundingMode.DOWN).longValue();
            }
            unitsByAsset.merge(fixedAssetId, maxUnits, Math::min);
        }
        return unitsByAsset;
    }

    /**
     * What a task can make from {@code notBefore} to the horizon's end when it may be shared among its resources: the
     * sum of what each of them can make, each paying its own setup.
     */
    private long unitsOnEveryOption(GenericValue task, Timestamp notBefore, boolean ifFree) {
        long units = 0L;
        for (MrpTaskResources.Option option : optionsFor(task)) {
            capacityContext.ensureAsset(option.fixedAssetId());
            if (!capacityContext.getLedger().isTracked(option.fixedAssetId())) {
                continue;
            }
            long[] times = timesOn(task, option);
            long usable = ifFree ? capacityContext.windowGrossFrom(option.fixedAssetId(), notBefore)
                    : capacityContext.windowUsableFrom(option.fixedAssetId(), notBefore);
            long onIt = MrpCapacityScheduler.maxUnitsSchedulable(usable, times[0], times[1]);
            if (onIt == Long.MAX_VALUE) {
                return Long.MAX_VALUE;
            }
            units += onIt;
        }
        return units;
    }

    /** The fewest units any machine of a routing can make, or null when capacity binds on none of them. */
    private static BigDecimal fewestUnits(Map<String, Long> unitsByAsset) {
        return unitsByAsset.values().stream().min(Long::compare).map(BigDecimal::valueOf).orElse(null);
    }

    /** Resolve a manufactured product's routing tasks (the ToWorkEffort of each routing-component assoc). */
    private List<GenericValue> routingTasks(String productId) {
        List<GenericValue> tasks = new LinkedList<>();
        List<GenericValue> assocs;
        GenericValue routing;
        try {
            Map<String, Object> out = dispatcher.runSync("getProductRouting",
                    UtilMisc.<String, Object>toMap("productId", productId, "userLogin", userLogin));
            if (ServiceUtil.isError(out)) {
                return tasks;
            }
            assocs = UtilGenerics.cast(out.get("tasks"));
            routing = (GenericValue) out.get("routing");
        } catch (GenericServiceException e) {
            Debug.logWarning("Constrained MRP: getProductRouting failed for " + productId + ": " + e.getMessage(), MODULE);
            return tasks;
        }
        if (assocs == null) {
            return tasks;
        }
        for (GenericValue assoc : assocs) {
            try {
                GenericValue task = assoc.getRelatedOne("ToWorkEffort", true);
                if (task != null) {
                    tasks.add(task);
                }
            } catch (GenericEntityException e) {
                Debug.logWarning("Constrained MRP: cannot read routing task: " + e.getMessage(), MODULE);
            }
        }
        readYieldRows(productId, routing, tasks);
        return tasks;
    }

    /** Reads a product's PROD_YIELD rows on its routing and routing tasks, for every date. */
    private void readYieldRows(String productId, GenericValue routing, List<GenericValue> tasks) {
        List<String> taskIds = new ArrayList<>(tasks.size());
        for (GenericValue task : tasks) {
            taskIds.add(task.getString("workEffortId"));
        }
        try {
            yieldRowsByProduct.put(productId, MrpYieldRows.read(delegator, productId,
                    routing == null ? null : routing.getString("workEffortId"), taskIds, true, true));
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: cannot read the planned yields of " + productId + ", planned at 100%: "
                    + e.getMessage(), MODULE);
        }
    }

    /** The planned yield of a product's routing on {@link #yieldDate}, 100% for a product with none. */
    private RoutingYield yieldOf(String productId) {
        cachedRoutingTasks(productId);
        MrpYieldRows rows = yieldRowsByProduct.get(productId);
        if (rows == null || rows.isEmpty()) {
            return RoutingYield.NONE;
        }
        return yieldByProductAndPeriod.computeIfAbsent(productId + "#" + yieldPeriod(), k -> {
            MrpYieldRows.Applied applied = rows.on(yieldDate);
            invalidYields.addAll(applied.invalid());
            return new RoutingYield(applied.combined(), applied.arrivals());
        });
    }

    /**
     * Runs one piece of planning with the planned yields in effect on a date: the run date when the date is missing
     * or earlier.
     */
    private <T> T withYieldsOn(Timestamp date, Supplier<T> work) {
        Timestamp previous = yieldDate;
        yieldDate = date == null || date.before(referenceDate) ? referenceDate : date;
        try {
            return work.get();
        } finally {
            yieldDate = previous;
        }
    }

    /**
     * The yield period {@link #yieldDate} falls in: the number of moments after the run date, up to it, at which any
     * PROD_YIELD row starts or ends. Every planned yield is the same throughout a period, so yields and the BoM
     * ratios built on them are kept per period; with no dated change ahead, a run has one period.
     */
    private int yieldPeriod() {
        if (yieldChanges == null) {
            yieldChanges = readYieldChanges();
        }
        long at = yieldDate.getTime();
        int period = 0;
        while (period < yieldChanges.size() && yieldChanges.get(period) <= at) {
            period++;
        }
        return period;
    }

    private List<Long> readYieldChanges() {
        Set<Long> changes = new TreeSet<>();
        try {
            for (GenericValue row : EntityQuery.use(delegator).from("WorkEffortGoodStandard")
                    .where(EntityCondition.makeCondition("workEffortGoodStdTypeId", MrpYieldRows.PROD_YIELD),
                            EntityCondition.makeCondition(EntityCondition.makeCondition("fromDate",
                                    EntityOperator.GREATER_THAN, referenceDate), EntityOperator.OR,
                                    EntityCondition.makeCondition("thruDate", EntityOperator.GREATER_THAN, referenceDate)))
                    .select("fromDate", "thruDate").queryList()) {
                for (String field : List.of("fromDate", "thruDate")) {
                    Timestamp moment = row.getTimestamp(field);
                    if (moment != null && moment.after(referenceDate)) {
                        changes.add(moment.getTime());
                    }
                }
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: cannot read when planned yields change: " + e.getMessage(), MODULE);
        }
        return new ArrayList<>(changes);
    }

    /** The units to start, in whole units, for the good units of a product given. */
    private BigDecimal startsFor(String productId, BigDecimal good) {
        return MrpYield.startQuantity(good, yieldOf(productId).combined());
    }

    /** The good units the units started deliver under the product's planned yield. */
    private BigDecimal goodFrom(String productId, BigDecimal starts) {
        BigDecimal combined = yieldOf(productId).combined();
        return combined.compareTo(BigDecimal.ONE) == 0 ? starts
                : MrpYield.goodUnits(starts, combined, countedInWholeUnits(productId))
                        .setScale(QTY_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * The parts a parent's starts draw of a component: over its uses when the parent's BoM lists it at several
     * operations, each for the units reaching its own operation, else as one line at its one operation.
     */
    private BigDecimal partsDrawn(String parentId, BigDecimal starts, List<MrpPartUse> uses, String operationId,
            BigDecimal perUnitReaching) {
        if (uses == null) {
            return partsFor(parentId, starts, operationId, perUnitReaching);
        }
        return MrpPartUse.partsFor(uses, starts, op -> shareReaching(parentId, op), countedInWholeUnits(parentId));
    }

    /**
     * The parts of a component an order of a made product consumes: the units it starts that are expected to reach the
     * operation consuming the part, rounded up to whole units unless measured by weight, volume, length or area, times
     * the part per unit reaching it.
     *
     * @param parentId the product the order makes
     * @param starts the units the order starts
     * @param operationId the operation consuming the part, null when the BoM names none
     * @param perUnitReaching the part per unit of the parent reaching the operation, the BoM's quantity
     * @return the parts the order needs, before rounding the part itself to whole units
     */
    private BigDecimal partsFor(String parentId, BigDecimal starts, String operationId, BigDecimal perUnitReaching) {
        return MrpYield.unitsReaching(starts, shareReaching(parentId, operationId), countedInWholeUnits(parentId))
                .multiply(perUnitReaching);
    }

    /** The share of a made product's starts expected to reach one of its routing operations, 1 when none is named. */
    private BigDecimal shareReaching(String productId, String operationId) {
        if (operationId == null) {
            return BigDecimal.ONE;
        }
        cachedRoutingTasks(productId);
        MrpYieldRows rows = yieldRowsByProduct.get(productId);
        if (rows == null || rows.isEmpty()) {
            return BigDecimal.ONE;
        }
        return yieldOf(productId).arrival(rows.indexOf(operationId));
    }

    /**
     * The BoM's quantity of a node per unit of its parent, as OFBiz works it out: the quantity per times the scrap
     * factor, or what the line's formula gives. The tree only multiplies down from the root, so the quotient of the two
     * quantities is exact. Null for the root, or a parent of no quantity.
     */
    private static BigDecimal quantityPerParent(BOMNode node) {
        BOMNode parent = node.getParentNode();
        if (parent == null || parent.getQuantity() == null || parent.getQuantity().signum() <= 0) {
            return null;
        }
        return node.getQuantity().divide(parent.getQuantity(), QTY_SCALE + 4, RoundingMode.HALF_UP);
    }

    /** The routing operation the BoM line of a node names as consuming it, null when none. */
    private static String consumingOperation(BOMNode node) {
        GenericValue assoc = node.getProductAssoc();
        return assoc == null ? null : assoc.getString("routingWorkEffortId");
    }

    /** The parts one order needs of a component, rounded up when it is counted in whole units. */
    private BigDecimal partsNeeded(String productId, BigDecimal need) {
        return MrpYield.partsNeeded(need, countedInWholeUnits(productId));
    }

    /** Whether a product's good output is counted in whole units ({@link MrpYieldRows#countedInWholeUnits}). */
    private boolean countedInWholeUnits(String productId) {
        try {
            return MrpYieldRows.countedInWholeUnits(delegator, productId);
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: cannot read the unit of " + productId + ": " + e.getMessage(), MODULE);
            return true;
        }
    }

    /**
     * The good units a product's approved requirement delivers: it carries the units to start.
     *
     * @param productId the product made
     * @param starts the requirement's quantity
     * @param requiredByDate the requirement's required-by date, which dates the planned yield
     * @return the units expected out of it
     */
    public BigDecimal approvedRequirementOutput(String productId, BigDecimal starts, Timestamp requiredByDate) {
        return withYieldsOn(requiredByDate, () -> goodFrom(productId, starts));
    }

    /**
     * The PROD_YIELD rows whose value is out of range, so the run can report them. Each was planned at 100%.
     *
     * @return each as "workEffortId / productId", in the order met
     */
    public Set<String> getInvalidYields() {
        return Collections.unmodifiableSet(invalidYields);
    }

    /**
     * Whether routing tasks may run on their alternate resources in this run, the Planning Rule setting
     * MRS_USE_ALT_RES, and whether a task may be shared between its primary and its alternates, the setting
     * MRS_SPLIT_ALT_RES, read only when alternates are used at all. Simultaneous resources are honoured either way.
     *
     * @param on the value of MRS_USE_ALT_RES
     * @param split the value of MRS_SPLIT_ALT_RES
     * @param asOf the moment the resource rows must be in force at
     */
    public void useAlternateResources(boolean on, boolean split, Timestamp asOf) {
        this.useAlternateResources = on;
        this.splitAmongAlternates = on && split;
        this.resourcesAsOf = asOf;
        optionsByTask.clear();
        capacityContext.splitAmongAlternates(this.splitAmongAlternates);
    }

    /** A routing task's options, best first: empty when it names no machine. */
    private List<MrpTaskResources.Option> optionsFor(GenericValue task) {
        return optionsByTask.computeIfAbsent(task.getString("workEffortId"),
                id -> MrpTaskResources.optionsOf(delegator, task, resourcesAsOf, useAlternateResources));
    }

    /** {setup, per unit} of a task on an option: the option's own where set, otherwise the task's. */
    private static long[] timesOn(GenericValue task, MrpTaskResources.Option option) {
        long setup = option.setupMillis() != null ? option.setupMillis()
                : longOrDefault(task.getBigDecimal("estimatedSetupMillis"), 0L);
        long perUnit = option.perUnitMillis() != null ? option.perUnitMillis()
                : longOrDefault(task.getBigDecimal("estimatedMilliSeconds"), 0L);
        return new long[] {setup, perUnit};
    }

    /**
     * A task's load on an option's machine. The primary's is the task's own; an alternate with no time of its own
     * takes the task's total; one with its own times is setup plus quantity times its rate.
     */
    private static TaskLoad loadOn(GenericValue task, MrpTaskResources.Option option, BigDecimal quantity,
            TaskLoad primary) {
        if (option.isPrimary()) {
            return primary;
        }
        String workEffortId = task.getString("workEffortId");
        if (option.setupMillis() == null && option.perUnitMillis() == null) {
            return primary.getPerUnitMillis() > 0L
                    ? new TaskLoad(workEffortId, option.fixedAssetId(), primary.getSetupMillis(),
                            primary.getPerUnitMillis(), quantity, primary.getTotalTimeMillis())
                    : new TaskLoad(workEffortId, option.fixedAssetId(), primary.getTotalTimeMillis());
        }
        long[] times = timesOn(task, option);
        long total = times[0] + quantity.multiply(BigDecimal.valueOf(times[1])).setScale(0, RoundingMode.CEILING)
                .longValue();
        return times[1] > 0L
                ? new TaskLoad(workEffortId, option.fixedAssetId(), times[0], times[1], quantity, total)
                : new TaskLoad(workEffortId, option.fixedAssetId(), total);
    }

    /**
     * The option of a task that can make the most units from {@code notBefore} to the horizon's end: what sizing
     * counts on, since the order will run on whichever one has the room.
     *
     * @return null when none of the task's machines is tracked
     */
    private MrpTaskResources.Option bestForSizing(GenericValue task, Timestamp notBefore, boolean ifFree) {
        if (splitAmongAlternates) {
            // Shared among its resources, the task is sized on all of them together, counted on its own machine.
            for (MrpTaskResources.Option option : optionsFor(task)) {
                capacityContext.ensureAsset(option.fixedAssetId());
                if (option.isPrimary() && capacityContext.getLedger().isTracked(option.fixedAssetId())) {
                    return option;
                }
            }
        }
        MrpTaskResources.Option best = null;
        long bestUnits = -1L;
        for (MrpTaskResources.Option option : optionsFor(task)) {
            capacityContext.ensureAsset(option.fixedAssetId());
            if (!capacityContext.getLedger().isTracked(option.fixedAssetId())) {
                continue;
            }
            long[] times = timesOn(task, option);
            long usable = ifFree ? capacityContext.windowGrossFrom(option.fixedAssetId(), notBefore)
                    : capacityContext.windowUsableFrom(option.fixedAssetId(), notBefore);
            long units = MrpCapacityScheduler.maxUnitsSchedulable(usable, times[0], times[1]);
            if (units > bestUnits) {
                best = option;
                bestUnits = units;
            }
        }
        return best;
    }

    /**
     * The work each routing task of a level takes for the units started, each task worked for the share of the starts
     * reaching it under the routing's planned yield.
     */
    private List<TaskLoad> buildTaskLoads(String productId, List<GenericValue> tasks, BigDecimal starts) {
        List<TaskLoad> loads = new LinkedList<>();
        if (tasks == null) {
            return loads;
        }
        RoutingYield routingYield = yieldOf(productId);
        for (int i = 0; i < tasks.size(); i++) {
            GenericValue task = tasks.get(i);
            BigDecimal quantity = starts.multiply(routingYield.arrival(i)).setScale(QTY_SCALE, RoundingMode.HALF_UP);
            long totalTime = ProductionRun.getEstimatedTaskTime(task, quantity, dispatcher);
            if (task.get("fixedAssetId") == null && task.get("estimatedSetupMillis") == null
                    && task.get("estimatedMilliSeconds") == null && task.get("estimateCalcMethod") == null) {
                // No machine and no estimate on file: the step takes no time. OFBiz's estimate counts a missing time
                // as a millisecond a unit, and walked through a calendar those milliseconds carried a batch that ends
                // at a shift's close into the next working morning, past the fence on the horizon's last day.
                totalTime = 0L;
            }
            long perUnit = longOrDefault(task.getBigDecimal("estimatedMilliSeconds"), 0L);
            // A custom estimate service can return any total it likes, so such a total cannot be split back
            // into a setup and a rate - and a piece of the task could not be costed. Those steps, and any
            // step with no per-unit rate on file, stay one indivisible block.
            TaskLoad load;
            if (perUnit <= 0L || task.get("estimateCalcMethod") != null) {
                load = new TaskLoad(task.getString("workEffortId"), task.getString("fixedAssetId"), totalTime);
            } else {
                load = new TaskLoad(task.getString("workEffortId"), task.getString("fixedAssetId"),
                        longOrDefault(task.getBigDecimal("estimatedSetupMillis"), 0L), perUnit, quantity,
                        totalTime);
            }
            // A task with an alternate or a simultaneous resource carries every way it may run, best first.
            List<MrpTaskResources.Option> options = optionsFor(task);
            if (options.size() > 1 || (options.size() == 1 && !options.get(0).companions().isEmpty())) {
                List<TaskLoad.Alternative> alternatives = new ArrayList<>();
                for (MrpTaskResources.Option option : options) {
                    alternatives.add(new TaskLoad.Alternative(option, loadOn(task, option, quantity, load)));
                }
                load = load.withAlternatives(alternatives);
            }
            loads.add(load);
        }
        return loads;
    }

    private static long longOrDefault(BigDecimal value, long fallback) {
        return value != null ? value.longValue() : fallback;
    }

    /** Report the numbers behind the ceiling of the node that capped this demand. */
    private void logBindingNode(List<PlanNode> nodes, SizingResult sizing, String rootProductId,
            BigDecimal requestedQuantity, MaterialGate gate) {
        String bindingLabel = sizing.getBindingNodeLabel();
        for (PlanNode node : nodes) {
            if (!node.productId.equals(bindingLabel)) {
                continue;
            }
            String basis = node.manufactured
                    ? "capacity" + capacityDetail(node.taskWorkEfforts)
                    : "material [on hand=" + node.availableBefore + "]";
            // Name the gate as well: it dates a level that cannot run, so it explains a start far from the due date.
            String gateDetail = (gate == null) ? " [no material gate]"
                    : " [material gate " + gate.date + " set by " + gate.productId + "]";
            Debug.logVerbose("Constrained MRP: " + requestedQuantity + " of " + rootProductId + " capped at "
                    + sizing.getFeasibleQuantity() + " by " + bindingLabel + " (ratio " + node.ratioPerFg
                    + " per unit, ceiling " + node.ceiling + ") - limited by " + basis + gateDetail, MODULE);
            return;
        }
    }

    /**
     * Per-asset capacity behind a node's ceiling: the usable millis over the horizon (the window the ceiling is
     * measured over), setup and per-unit time, and the units that yields.
     */
    private String capacityDetail(List<GenericValue> tasks) {
        if (UtilValidate.isEmpty(tasks)) {
            return " [no routing tasks]";
        }
        StringBuilder detail = new StringBuilder();
        for (GenericValue task : tasks) {
            String fixedAssetId = task.getString("fixedAssetId");
            if (fixedAssetId == null) {
                detail.append(" [").append(task.getString("workEffortId")).append(": no fixed asset]");
                continue;
            }
            capacityContext.ensureAsset(fixedAssetId);
            long setup = longOrDefault(task.getBigDecimal("estimatedSetupMillis"), 0L);
            long perUnit = longOrDefault(task.getBigDecimal("estimatedMilliSeconds"), 0L);
            long usable = capacityContext.windowUsableToHorizon(fixedAssetId);
            detail.append(" [").append(fixedAssetId)
                    .append(": usable=").append(usable)
                    .append(", setup=").append(setup)
                    .append(", perUnit=").append(perUnit)
                    .append(", maxUnits=").append(MrpCapacityScheduler.maxUnitsSchedulable(usable, setup, perUnit))
                    .append(", tracked=").append(capacityContext.getLedger().isTracked(fixedAssetId))
                    .append(']');
        }
        return detail.toString();
    }

    /**
     * After a parent is scheduled, record when each of its components is needed — the start of the operation
     * that consumes it (falling back to the parent order's start), exactly as the classic engine dates dependent
     * requirements. Where several parents consume the same product, the earliest need wins. A component the parent's
     * BoM lists at several operations also gets when each of them starts, so netting can date it by the first one its
     * stock leaves short.
     */
    private static void recordComponentNeedDates(PlanNode parent, Map<String, Timestamp> taskStarts,
            Timestamp orderStart, Map<String, List<PlanNode>> childrenByParent, Map<String, Timestamp> neededBy,
            Map<String, Map<String, Timestamp>> useStarts) {
        for (PlanNode child : childrenByParent.getOrDefault(parent.productId, List.of())) {
            Timestamp need = consumingStart(child, taskStarts, orderStart);
            if (need != null) {
                neededBy.merge(child.productId, need, MrpConstrainedPlanner::earlier);
            }
            if (child.uses != null) {
                // A HashMap, as the use at the parent's start has no operation and is keyed by null.
                Map<String, Timestamp> starts = new HashMap<>();
                for (MrpPartUse use : child.uses) {
                    Timestamp start = use.operationId() == null || taskStarts == null ? null
                            : taskStarts.get(use.operationId());
                    starts.put(use.operationId(), start != null ? start : orderStart);
                }
                useStarts.put(child.productId, starts);
            }
        }
    }

    /** The earliest of a set of task starts — the order's own start — or the fallback when there are none. */
    private static Timestamp earliest(Map<String, Timestamp> taskStarts, Timestamp fallback) {
        return taskStarts.values().stream().filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(fallback);
    }

    /** The later of two moments, either of which may be null. */
    private static Timestamp later(Timestamp a, Timestamp b) {
        return (a == null || (b != null && b.after(a))) ? b : a;
    }

    /** The earlier of two moments, either of which may be null. */
    private static Timestamp earlier(Timestamp a, Timestamp b) {
        return (a == null || (b != null && b.before(a))) ? b : a;
    }

    /** A manufactured node awaiting (or holding) a finite schedule, so it can be re-scheduled if material slips. */
    private static final class ManufacturedRun {
        private final PlanNode node;
        /** Re-sized when the run is pushed: what it can still make from the moment its inputs are ready. */
        private BigDecimal quantity;
        private final Timestamp neededBy;
        private OrderSchedule schedule;
        // Dates after multi-level re-chaining (Phase 3); they default to the finite schedule's own dates.
        private Timestamp effectiveStart;
        private Timestamp effectiveCompletion;
        private boolean pushed;
        /** Its work centers as they stood before it was booked, up to its need date. */
        private List<MrpConstraint.WorkCenter> workCentersBeforeNeed = List.of();
        /** When it was pushed: what each machine could still make from the moment its parts were ready. */
        private Map<String, Long> unitsFromFloorByAsset;
        /** When it was pushed: whether the parts made below supported less than it could otherwise make. */
        private boolean cutByChildren;
        /** When the level was pushed, the part it waited for, and how that part held it back. */
        private String floorComponentId;
        private FloorKind floorKind;
        /** Whether that part is made, so its constraint names its machine rather than its supplier's lead time. */
        private boolean floorComponentMade = true;

        private ManufacturedRun(PlanNode node, BigDecimal quantity, OrderSchedule schedule, Timestamp neededBy) {
            this.node = node;
            this.quantity = quantity;
            this.schedule = schedule;
            this.neededBy = neededBy;
            this.effectiveStart = schedule.getRequirementStartDate();
            this.effectiveCompletion = schedule.getCompletionDate();
        }
    }

    /**
     * What a pushed level waited for: a bought part arriving late, a child run finishing late, a child's supply, or the
     * facility's production time fence.
     */
    private enum FloorKind {
        LATE_PURCHASE, CHILD_COMPLETION, CHILD_SUPPLY, TIME_FENCE
    }

    /**
     * When the last bought component of a demand can be on site, and which component that is. The date is the
     * earliest production can start; carrying the component with it is what lets a zero ceiling be explained
     * rather than just reported.
     */
    private static final class MaterialGate {
        private final Timestamp date;
        private final String productId;

        private MaterialGate(Timestamp date, String productId) {
            this.date = date;
            this.productId = productId;
        }
    }

    /** A purchased shortfall awaiting a lead-time schedule, and when its consuming operation needs it. */
    private static final class PurchaseNeed {
        private final String productId;
        private final BigDecimal quantity;
        private final Timestamp neededBy;
        /** What the demand itself is short of; the quantity bought may be more, its surplus going to stock. */
        private final BigDecimal shortfall;
        private PurchaseSchedule schedule;
        /** What cannot be bought within the horizon, once the plan knows. */
        private BigDecimal unmetQuantity;
        /** The merged requirement this purchase is a part of; null when it is a requirement of its own. */
        private MrpRequirementMerges.Merged merged;

        private PurchaseNeed(String productId, BigDecimal quantity, Timestamp neededBy, BigDecimal shortfall) {
            this.productId = productId;
            this.quantity = quantity;
            this.neededBy = neededBy;
            this.shortfall = shortfall;
        }
    }

    /**
     * When ordering must start for a purchased item, whether that date is already past, and the date the goods
     * can therefore actually arrive (the need date when on time; now + lead time when the order is late; the end of the
     * supplier's time fence when that is later still and the rule honours it).
     */
    private static final class PurchaseSchedule {
        private final Timestamp startDate;
        private final boolean late;
        private final Timestamp arrivalDate;
        /** The supplier's time fence when it moved the arrival later; null when it did not. */
        private final MrpTimeFence.Fence heldBy;
        /** Whether the lead time alone already brings the goods in after the need. */
        private final boolean lateByLeadTime;

        private PurchaseSchedule(Timestamp startDate, boolean late, Timestamp arrivalDate) {
            this(startDate, late, arrivalDate, null, late);
        }

        private PurchaseSchedule(Timestamp startDate, boolean late, Timestamp arrivalDate, MrpTimeFence.Fence heldBy,
                boolean lateByLeadTime) {
            this.startDate = startDate;
            this.late = late;
            this.arrivalDate = arrivalDate;
            this.heldBy = heldBy;
            this.lateByLeadTime = lateByLeadTime;
        }
    }

    /**
     * Back-schedule a purchased item from the date it is needed, through the <b>supplier's lead time</b> only,
     * using the SUPPLIER calendar as the classic engine does.
     *
     * <p>The receiving facility's {@code daysToShip} is deliberately NOT applied here: that is the outbound
     * fulfilment leg — the time to get finished goods from the facility to the customer once they exist — and
     * belongs after production, not on an inbound purchase from a supplier.</p>
     *
     * <p>The result is clamped to the run's reference date: ordering cannot begin in the past, so a purchase
     * that should already have been placed starts <b>now</b> and is reported <b>late</b>. The caller rolls
     * that lateness up to the demand, exactly as a delayed production run does.</p>
     *
     * <p>Where the rule honours the planning time fences, a purchase that would arrive inside the fence of its
     * supplier arrives at the fence's end instead, Late, ordered its lead time before that and never before now
     * ({@link MrpTimeFence#purchase}).</p>
     */
    private PurchaseSchedule schedulePurchase(String productId, Timestamp requiredByDate) {
        Timestamp startDate = requiredByDate;
        try {
            int leadTimeDays = supplierLeadTimeDays(productId);
            GenericValue calendar = supplierCalendar();
            if (leadTimeDays > 0) {
                startDate = addWorkingDays(calendar, startDate, -leadTimeDays);
            }
            if (startDate == null) {
                startDate = requiredByDate;
            }
            // Never plan an order start in the past: begin now, flag it late, and carry the date the goods can
            // actually arrive. That date is the lead time walked FORWARD from now through the supplier calendar -
            // the true soonest arrival - NOT the lead span measured around the (far-off) need date, which crosses
            // different weekends and overstates the wait. This is the same value the horizon fence tests against
            // (earliestArrivalIfOrderedNow), so a purchase judged deliverable-in-horizon actually lands in it.
            boolean late = startDate.before(referenceDate);
            MrpTimeFence.Purchase purchase = MrpTimeFence.purchase(late ? referenceDate : startDate,
                    late ? leadTimeArrivalIfOrderedNow(productId) : requiredByDate, late, referenceDate,
                    purchaseFence(productId),
                    arrival -> leadTimeDays > 0 ? addWorkingDays(calendar, arrival, -leadTimeDays) : arrival);
            return new PurchaseSchedule(purchase.startDate(), purchase.late(), purchase.arrivalDate(),
                    purchase.heldBy(), purchase.lateWithoutFence());
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not schedule purchase of " + productId + ": " + e.getMessage(), MODULE);
            return new PurchaseSchedule(requiredByDate, false, requiredByDate);
        }
    }

    /** The SUPPLIER working-day calendar used for purchase lead times, or null when none is configured. */
    private GenericValue supplierCalendar() throws GenericEntityException {
        return EntityQuery.use(delegator).from("TechDataCalendar").where("calendarId", "SUPPLIER").cache(true).queryOne();
    }

    /**
     * Move a moment by whole working days through a calendar, or by calendar days when there is none; a negative
     * count moves it back. A working day is {@link #MILLIS_PER_WORK_DAY}, as the classic engine counts it.
     */
    private static Timestamp addWorkingDays(GenericValue calendar, Timestamp from, int days) {
        if (calendar == null) {
            return UtilDateTime.addDaysToTimestamp(from, days);
        }
        return days < 0 ? TechDataServices.addBackward(calendar, from, -days * MILLIS_PER_WORK_DAY)
                : TechDataServices.addForward(calendar, from, days * MILLIS_PER_WORK_DAY);
    }

    /**
     * The soonest a purchase of this product could arrive if ordered now: the supplier lead time walked FORWARD
     * from the run date through the SUPPLIER working-day calendar (weekends/holidays excluded) — the same calendar
     * {@link #schedulePurchase} uses. A flat calendar-day count would understate the wait, so the delay-vs-short
     * fence would judge a raw deliverable-in-horizon that actually lands beyond it. Where the rule honours the planning
     * time fences, no sooner than the end of the supplier's fence.
     */
    private Timestamp earliestArrivalIfOrderedNow(String productId) throws GenericEntityException {
        Timestamp arrival = leadTimeArrivalIfOrderedNow(productId);
        MrpTimeFence.Fence fence = purchaseFence(productId);
        return fence == null ? arrival : fence.floor(arrival);
    }

    /** The soonest a purchase of this product could arrive if ordered now, by its supplier's lead time alone. */
    private Timestamp leadTimeArrivalIfOrderedNow(String productId) throws GenericEntityException {
        int leadTimeDays = supplierLeadTimeDays(productId);
        if (leadTimeDays <= 0) {
            return referenceDate;
        }
        return addWorkingDays(supplierCalendar(), referenceDate, leadTimeDays);
    }

    /**
     * Whether a bought product cannot be had within the horizon only because of its supplier's time fence: by its lead
     * time it would arrive inside the horizon, but the fence ends after it, so what the fence holds back is Short.
     */
    private boolean cutByTimeFence(String productId) {
        try {
            Timestamp horizonEnd = capacityContext.getHorizonEndDate();
            return hasSupplier(productId) && !leadTimeArrivalIfOrderedNow(productId).after(horizonEnd)
                    && earliestArrivalIfOrderedNow(productId).after(horizonEnd);
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not assess procurement of " + productId + ": " + e.getMessage(),
                    MODULE);
            return false;
        }
    }

    /**
     * The purchasing time fence of a product while the rule honours the fences, read once per run: the {@code
     * planFreezeFence} of the SupplierProduct row whose lead time the run uses
     * ({@link MrpServices#leadTimeSupplierProduct}), else, with no lead time on file, of the main supplier's row, else
     * of the first, walked through the SUPPLIER calendar as the lead time is. Null when the fences are not honoured, or
     * none is set.
     */
    private MrpTimeFence.Fence purchaseFence(String productId) throws GenericEntityException {
        if (!honoursTimeFences) {
            return null;
        }
        if (purchaseFenceCache.containsKey(productId)) {
            return purchaseFenceCache.get(productId);
        }
        List<GenericValue> rows = EntityQuery.use(delegator).from("SupplierProduct").where("productId", productId)
                .orderBy("availableFromDate", "supplierPrefOrderId", "partyId")
                .filterByDate(referenceDate, "availableFromDate", "availableThruDate").queryList();
        GenericValue row = MrpServices.leadTimeSupplierProduct(rows);
        if (row == null) {
            row = rows.stream().filter(candidate -> MrpServices.MAIN_SUPPLIER_PREF_ORDER_ID.equals(
                    candidate.getString("supplierPrefOrderId"))).findFirst()
                    .orElse(UtilValidate.isEmpty(rows) ? null : rows.get(0));
        }
        GenericValue calendar = supplierCalendar();
        MrpTimeFence.Fence fence = row == null ? null : MrpTimeFence.of(row.getLong("planFreezeFence"), calendar,
                calendar == null ? null : calendar.getString("calendarId"), referenceDate,
                TechDataServices::addForward);
        purchaseFenceCache.put(productId, fence);
        return fence;
    }

    /**
     * Can a shortfall of this purchased product still be ordered today and delivered before the planning
     * horizon ends? True only when it actually has a supplier and the soonest possible arrival — ordering now
     * and walking the lead time forward through the supplier's working-day calendar — falls inside the horizon.
     *
     * <p>When true the product is a lead-time delay rather than a shortage; when false (no supplier, or a lead
     * time that runs past the horizon) it genuinely cannot be obtained for this run and caps the quantity.</p>
     */
    private boolean deliverableWithinHorizon(String productId) {
        try {
            if (!hasSupplier(productId)) {
                return false;
            }
            return !earliestArrivalIfOrderedNow(productId).after(capacityContext.getHorizonEndDate());
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not assess procurement of " + productId + ": " + e.getMessage(), MODULE);
            return false;
        }
    }

    /**
     * The date goods must be finished and in stock to still meet a promised ship date: the ship date less the
     * facility's outbound fulfilment leg ({@code ProductFacility.daysToShip}). This is the leg that happens
     * <b>after</b> production, not before it.
     *
     * <p>The days are walked back through the facility's SHIPPING calendar when one is configured. Without one they
     * are counted as OFBiz's Unconstrained MRP counts them (decision 2026-10-14, A): through the calendar of the
     * first routing task, the one OFBiz adds the time to, for a made product, and through the SUPPLIER calendar for
     * a bought one ({@link MrpDaysToShip}).</p>
     */
    private Timestamp beforeOutboundShippingLeg(String productId, Timestamp shipDate) {
        try {
            int daysToShip = facilityDaysToShip(productId);
            if (daysToShip <= 0) {
                return shipDate;
            }
            boolean made = isMade(productId);
            List<GenericValue> tasks = made ? cachedRoutingTasks(productId) : null;
            return MrpDaysToShip.before(delegator, facilityId, productId, made,
                    UtilValidate.isEmpty(tasks) ? null : tasks.get(0), shipDate, daysToShip);
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not apply the outbound shipping leg for " + productId
                    + ": " + e.getMessage(), MODULE);
            return shipDate;
        }
    }

    /**
     * The soonest every purchased component of this demand could be on hand, or null when nothing has to be
     * bought. Any component whose stock will not cover the requested quantity has to be ordered, and ordering
     * cannot begin before now — so its arrival is the supplier lead time walked forward from now through the
     * SUPPLIER working-day calendar (inbound only; the facility's outbound shipping leg plays no part in
     * receiving from a supplier). The latest such arrival is when production can first start.
     */
    private MaterialGate earliestMaterialAvailability(String rootProductId, BigDecimal requestedQuantity) {
        Timestamp gate = null;
        String gatedBy = null;
        for (FrozenNode frozen : frozenBom(rootProductId)) {
            if (frozen.manufactured) {
                continue;
            }
            BigDecimal fullNeed = frozen.ratioPerRootUnit.multiply(requestedQuantity)
                    .setScale(QTY_SCALE, RoundingMode.HALF_UP);
            if (fullNeed.compareTo(materialLedger.available(frozen.productId)) <= 0) {
                continue; // covered from stock, no purchase and so no wait
            }
            // Supply already bought or already being made can cover this without raising anything new — the
            // wait is then simply until it lands, not a fresh lead time. Only when nothing on order covers the
            // need does a purchase have to be raised and its own lead time waited out.
            Timestamp onOrder = materialLedger.coveredFrom(frozen.productId, fullNeed);
            if (onOrder != null) {
                if (gate == null || onOrder.after(gate)) {
                    gate = onOrder;
                    gatedBy = frozen.productId;
                }
                continue;
            }
            try {
                // The same forward walk through the SUPPLIER working-day calendar that schedulePurchase and the
                // delay-vs-short fence use. Counting flat calendar days here would understate the wait and date
                // production before the material can physically be on site.
                Timestamp arrival = earliestArrivalIfOrderedNow(frozen.productId);
                if (!arrival.after(referenceDate)) {
                    continue; // no lead time on file, nothing to wait for
                }
                if (gate == null || arrival.after(gate)) {
                    gate = arrival;
                    gatedBy = frozen.productId;
                }
            } catch (GenericEntityException e) {
                Debug.logWarning("Constrained MRP: could not assess arrival of " + frozen.productId + ": "
                        + e.getMessage(), MODULE);
            }
        }
        return gate == null ? null : new MaterialGate(gate, gatedBy);
    }

    /**
     * How much to actually put on a purchase requirement: the shortfall, raised to the facility's minimum lot and the
     * supplier's minimum order quantity, then rounded up to the multiple the supplier sells in ({@link MrpLotSize}).
     * Suppliers will not accept less than their minimum or an odd quantity, so a requisition that ignored either is
     * not executable. With none of them on file the shortfall is used unchanged.
     */
    private BigDecimal purchaseQuantity(String productId, BigDecimal shortfall) {
        BigDecimal quantity = MrpLotSize.bought(shortfall, reorderQuantity(productId),
                supplierMinimumOrderQuantity(productId), supplierOrderQtyIncrements(productId));
        if (quantity.compareTo(shortfall) > 0 && Debug.verboseOn()) {
            Debug.logVerbose("Constrained MRP: raising purchase of " + productId + " from " + shortfall + " to "
                    + quantity + " for the minimum lot, the supplier minimum order quantity or its multiple", MODULE);
        }
        return quantity;
    }

    /**
     * A purchase level's part of the merged purchase requirement of its product and bucket (OFBIZ-13832), or null when
     * the level needs nothing bought and took nothing of a merged requirement's spare. The level first takes what is
     * still spare in the requirement of its bucket, which it drew as stock and which goes on its peg; only what it
     * still needs is added, and the lot applies to the merged total. What the lot adds over the shortfall is stock for
     * later demands, handed to the ledger as a purchase of its own hands it. The bucket is that of the date the part's
     * own requirement would carry, its arrival.
     *
     * @param fromOnHand what the level drew from stock on hand, which may be the merged requirement's spare
     * @param neededBy when the operation consuming the level needs it
     */
    private PurchaseNeed mergedPurchase(PlanNode node, BigDecimal fromOnHand, Timestamp neededBy) {
        BigDecimal shortfall = node.dependentDemand.subtract(node.availableBefore).max(BigDecimal.ZERO);
        PurchaseSchedule schedule = schedulePurchase(node.productId, neededBy);
        MrpRequirementMerges.Merged merged = merges.find(MrpRequirementMerges.PURCHASE, node.productId,
                schedule.arrivalDate, null, false, shortfall.signum() > 0);
        BigDecimal fromSpare = merged == null ? BigDecimal.ZERO : merged.takeSpare(fromOnHand);
        if (merged == null || shortfall.signum() <= 0 && fromSpare.signum() <= 0) {
            return null;
        }
        BigDecimal ownLot = merged.getQuantity().signum() == 0 ? purchaseQuantity(node.productId, shortfall) : null;
        BigDecimal added = merged.add(shortfall, ownLot, supplierOrderQtyIncrements(node.productId), schedule.startDate,
                schedule.arrivalDate, schedule.startDate.before(referenceDate));
        materialLedger.credit(node.productId, added.subtract(shortfall));
        PurchaseNeed part = new PurchaseNeed(node.productId, added, neededBy, fromSpare.add(shortfall));
        part.schedule = schedule;
        part.merged = merged;
        return part;
    }

    /**
     * The facility's minimum lot for a product, {@code ProductFacility.reorderQuantity}, as the classic engine applies
     * it; null when none is on file. Resolved once per run.
     */
    private BigDecimal reorderQuantity(String productId) {
        if (reorderQuantityCache.containsKey(productId)) {
            return reorderQuantityCache.get(productId);
        }
        BigDecimal reorderQuantity = null;
        try {
            GenericValue productFacility = EntityQuery.use(delegator).from("ProductFacility")
                    .where("productId", productId, "facilityId", facilityId).cache(true).queryOne();
            reorderQuantity = productFacility == null ? null : productFacility.getBigDecimal("reorderQuantity");
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not read the minimum lot of " + productId + " at " + facilityId
                    + ": " + e.getMessage(), MODULE);
        }
        reorderQuantityCache.put(productId, reorderQuantity);
        return reorderQuantity;
    }

    /**
     * The minimum order quantity of the supplier we would actually buy from, mirroring how the lead time picks a
     * supplier: the main supplier when one is flagged, otherwise the first on file. Null when that supplier
     * imposes no minimum. Resolved once per run.
     *
     * <p>A supplier normally has several {@code SupplierProduct} rows for one product — OFBiz uses
     * {@code minimumOrderQuantity} as the lower bound of each price break, so the tiers of a supplier who will
     * sell any quantity read 0/10/20. The supplier's real minimum is therefore the lowest bound across its own
     * rows, and a higher tier must never be mistaken for one. Reading a minimum off some other supplier's row is
     * equally wrong: we would inflate the requisition to a minimum belonging to a supplier we are not buying
     * from, while the lead time still came from the main supplier.</p>
     */
    private BigDecimal supplierMinimumOrderQuantity(String productId) {
        readSupplierTerms(productId);
        return minimumOrderQuantityCache.get(productId);
    }

    /**
     * The multiple the supplier we would buy from sells the product in, read from the same row as its minimum; null
     * when it sells any quantity. Resolved once per run.
     */
    private BigDecimal supplierOrderQtyIncrements(String productId) {
        readSupplierTerms(productId);
        return orderQtyIncrementsCache.get(productId);
    }

    /** Reads the supplier terms of a product in force at the run date once, for its minimum and its multiple. */
    private void readSupplierTerms(String productId) {
        if (minimumOrderQuantityCache.containsKey(productId)) {
            return;
        }
        BigDecimal minimumOrderQuantity = null;
        BigDecimal orderQtyIncrements = null;
        try {
            List<MrpSupplierTerms.Term> terms = new LinkedList<>();
            for (GenericValue supplierProduct : EntityQuery.use(delegator).from("SupplierProduct")
                    .where("productId", productId)
                    .orderBy("availableFromDate", "supplierPrefOrderId", "partyId")
                    .filterByDate(referenceDate, "availableFromDate", "availableThruDate")
                    .queryList()) {
                terms.add(new MrpSupplierTerms.Term(supplierProduct.getString("partyId"),
                        supplierProduct.getString("supplierPrefOrderId"),
                        supplierProduct.getBigDecimal("minimumOrderQuantity"),
                        supplierProduct.getBigDecimal("orderQtyIncrements")));
            }
            minimumOrderQuantity = MrpSupplierTerms.minimumOrderQuantity(terms,
                    MrpServices.MAIN_SUPPLIER_PREF_ORDER_ID);
            orderQtyIncrements = MrpSupplierTerms.orderQtyIncrements(terms, MrpServices.MAIN_SUPPLIER_PREF_ORDER_ID);
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not read the supplier terms for " + productId
                    + ": " + e.getMessage(), MODULE);
        }
        minimumOrderQuantityCache.put(productId, minimumOrderQuantity);
        orderQtyIncrementsCache.put(productId, orderQtyIncrements);
    }

    /** Whether the product has a supplier whose terms are in force at the run date, resolved once per run. */
    private boolean hasSupplier(String productId) throws GenericEntityException {
        Boolean cached = hasSupplierCache.get(productId);
        if (cached == null) {
            cached = EntityQuery.use(delegator).from("SupplierProduct").where("productId", productId)
                    .filterByDate(referenceDate, "availableFromDate", "availableThruDate").queryCount() > 0;
            hasSupplierCache.put(productId, cached);
        }
        return cached;
    }

    /**
     * Supplier lead time for a product, resolved once per run. Read at the run date, as the supplier and its
     * minimum order quantity are, so all three come from the same terms.
     */
    private int supplierLeadTimeDays(String productId) throws GenericEntityException {
        Integer cached = supplierLeadTimeCache.get(productId);
        if (cached == null) {
            cached = MrpServices.getSupplierProductLeadTimeDays(delegator, productId, referenceDate);
            supplierLeadTimeCache.put(productId, cached);
        }
        return cached;
    }

    /**
     * The calendar a product's days to ship are counted in at a facility without a SHIPPING calendar, null when there
     * is none (decision 2026-10-14, A): its first routing task's for a made product, the SUPPLIER then the DEFAULT
     * calendar for a bought one. Whether a product is made and how is not a facility's own, so a transfer's legs at
     * any source use it.
     */
    GenericValue daysToShipCalendar(String productId) {
        boolean made = isMade(productId);
        List<GenericValue> tasks = made ? cachedRoutingTasks(productId) : null;
        Supplier<GenericValue> taskCalendar = () -> UtilValidate.isEmpty(tasks) ? null
                : TechDataServices.getTechDataCalendar(tasks.get(0));
        return MrpDaysToShip.calendar(null, made, taskCalendar,
                calendarId -> MrpDaysToShip.techDataCalendar(delegator, calendarId));
    }

    /**
     * Whether planning never adds stock of the product on hand here (OFBIZ-13788): it is made here, by a routing with a
     * task, so what a lot makes over the need lands as a receipt dated when the run finishes. A bought product's lot
     * surplus is put on hand at once, and so is a made one's whose routing has no task to date it.
     */
    boolean addsNothingOnHand(String productId) {
        return isMade(productId) && UtilValidate.isNotEmpty(cachedRoutingTasks(productId));
    }

    /** Whether the product is made here rather than bought, as its bill of materials says at the run date. */
    private boolean isMade(String productId) {
        for (FrozenNode frozen : frozenBom(productId)) {
            if (frozen.depth == 0 && productId.equals(frozen.productId)) {
                return frozen.manufactured;
            }
        }
        return false;
    }

    private int facilityDaysToShip(String productId) throws GenericEntityException {
        GenericValue productFacility = EntityQuery.use(delegator).from("ProductFacility")
                .where("productId", productId, "facilityId", facilityId).cache(true).queryOne();
        Long daysToShip = (productFacility == null) ? null : productFacility.getLong("daysToShip");
        return daysToShip != null ? daysToShip.intValue() : 0;
    }

    // ------------------------------------------------------------------
    // Value types
    // ------------------------------------------------------------------

    private static final class PlanNode {
        private String productId;
        private BigDecimal ratioPerFg;
        /** The BoM's quantity per unit of the parent, scrap included; null when reached by more than one path. */
        private BigDecimal perParentStart;
        private boolean manufactured;
        private BigDecimal availableBefore;
        private BigDecimal ceiling;
        private List<GenericValue> taskWorkEfforts;
        private int depth;
        private String parentProductId;
        private String consumingOperationId;
        /** Its uses, in routing order, when its parent's BoM lists it at several operations; null otherwise. */
        private List<MrpPartUse> uses;
        /** This level's full gross demand for the whole order, in node units. */
        private BigDecimal dependentDemand;
        /** What the facility's minimum lot adds over this level's net requirement: surplus, not demand. */
        private BigDecimal lotExtra = BigDecimal.ZERO;
        /** Most of that demand obtainable inside the fence from this level alone (stock + own capacity/purchase). */
        private BigDecimal supplyUnits;
        /** What each machine of its routing can make over the horizon, for the machines on which capacity binds. */
        private Map<String, Long> unitsByAsset = Map.of();
        /** The transfer or residual that covers this level's whole shortfall; null when it is made or bought. */
        private MrpTransferSearch.Decision transfer;
    }

    /**
     * A routing's planned yield: the yield that applies, and the share of the starts reaching each routing task.
     *
     * @param combined the yield as a decimal, 1 for none
     * @param arrivals per routing task in order, the share of the starts reaching it
     */
    private record RoutingYield(BigDecimal combined, List<BigDecimal> arrivals) {
        private static final RoutingYield NONE = new RoutingYield(BigDecimal.ONE, List.of());

        private BigDecimal arrival(int i) {
            return i >= 0 && i < arrivals.size() ? arrivals.get(i) : BigDecimal.ONE;
        }
    }

    /**
     * Frozen (quantity-invariant) BOM node: product, per-root-unit ratio, whether it is manufactured, and its
     * position in the tree — depth, parent, and the parent operation that consumes it — so one demand's levels
     * can be dated in dependency order.
     */
    private static final class FrozenNode {
        private String productId;
        private BigDecimal ratioPerRootUnit;
        /** The BoM's quantity per unit of the parent, scrap included; null when reached by more than one path. */
        private BigDecimal perParentStart;
        private boolean manufactured;
        private int depth;
        private String parentProductId;
        private String consumingOperationId;
        /** Its uses, in routing order, when its parent's BoM lists it at several operations; null otherwise. */
        private List<MrpPartUse> uses;
    }

    /**
     * Gross demand one level of a plan places on a component: what the parent's bill of material calls for at the
     * feasible quantity, before any netting against stock. The demand side of the plan's arithmetic.
     */
    public static final class ComponentNeed {
        private final String productId;
        private final BigDecimal quantity;
        private final Timestamp neededByDate;
        private final String parentProductId;

        ComponentNeed(String productId, BigDecimal quantity, Timestamp neededByDate, String parentProductId) {
            this.productId = productId;
            this.quantity = quantity;
            this.neededByDate = neededByDate;
            this.parentProductId = parentProductId;
        }

        public String getProductId() {
            return productId;
        }

        public BigDecimal getQuantity() {
            return quantity;
        }

        /** When the consuming parent operation needs it. */
        public Timestamp getNeededByDate() {
            return neededByDate;
        }

        /** The product whose production consumes it — the reason this demand exists. */
        public String getParentProductId() {
            return parentProductId;
        }
    }

    /**
     * One supply line the driver will persist: a manufactured requirement, a raw purchase requirement, or a transfer
     * from another facility.
     */
    public static final class SupplyOrder {
        private final String productId;
        private final BigDecimal quantity;
        private final boolean manufactured;
        private final Timestamp startDate;
        private final boolean late;
        private Timestamp availableDate;
        private Timestamp neededByDate;
        private BigDecimal requirementQuantity;
        /** The units to start for a manufactured order under its routing's planned yield; null when not planned so. */
        private BigDecimal startQuantity;
        private BigDecimal unmetQuantity;
        private Timestamp receiptDate;
        /** The demand's own share of the requirement, before any lot, minimum or rounding raised it. */
        private BigDecimal peggedQuantity;
        /** The product one bill of materials level up, whose production consumes this one; null at the demand's. */
        private String parentProductId;
        private final List<PegShare> pegShares = new LinkedList<>();
        /** What each routing task of a manufactured order was booked on, by the task's workEffortId. */
        private Map<String, List<MrpTaskResources.Booking>> resourceBookings = Map.of();
        private boolean transfer;
        private boolean residual;
        private String facilityIdFrom;
        /** The merged requirement this line is a part of; null when it is a requirement of its own (OFBIZ-13832). */
        private MrpRequirementMerges.Merged merged;

        private SupplyOrder(String productId, BigDecimal quantity, boolean manufactured, Timestamp startDate, boolean late) {
            this.productId = productId;
            this.quantity = quantity;
            this.manufactured = manufactured;
            this.startDate = startDate;
            this.late = late;
        }

        static SupplyOrder manufactured(String productId, BigDecimal quantity, Timestamp startDate, boolean late) {
            return new SupplyOrder(productId, quantity, true, startDate, late);
        }

        static SupplyOrder purchase(String productId, BigDecimal quantity, Timestamp startDate, boolean late) {
            return new SupplyOrder(productId, quantity, false, startDate, late);
        }

        /**
         * A transfer or residual: inbound to the facility planned, from the source the search chose. Its start is
         * the ship date and it is available at the arrival; a residual is Short for its whole quantity, since no
         * source could give it and its source is asked to plan it (design §7.20, §9.1).
         */
        static SupplyOrder transfer(String productId, MrpTransferSearch.Decision decision) {
            SupplyOrder order = new SupplyOrder(productId, decision.getQuantity(), false, decision.getShipDate(),
                    decision.isLate());
            order.transfer = true;
            order.residual = decision.getKind() == MrpTransferSearch.Kind.RESIDUAL;
            order.facilityIdFrom = decision.getSourceFacilityId();
            order.availableDate = decision.getArrivalDate();
            order.receiptDate = decision.getArrivalDate();
            order.neededByDate = decision.getNeededBy();
            order.requirementQuantity = decision.getQuantity();
            order.unmetQuantity = order.residual ? decision.getQuantity() : BigDecimal.ZERO;
            return order;
        }

        /** Whether this line is a transfer (or residual) from another facility rather than made or bought here. */
        public boolean isTransfer() {
            return transfer;
        }

        /** Whether this transfer is a residual: the whole shortfall handed to its source to plan (design §7.20). */
        public boolean isResidual() {
            return residual;
        }

        /** The source facility of a transfer; null for anything made or bought here. */
        public String getFacilityIdFrom() {
            return facilityIdFrom;
        }

        /**
         * The merged requirement this line is a part of, which the run writes once, with a single receipt, when the
         * facility is planned; null when the line is a requirement of its own (OFBIZ-13832).
         */
        public MrpRequirementMerges.Merged getMerged() {
            return merged;
        }

        public String getProductId() {
            return productId;
        }

        public BigDecimal getQuantity() {
            return quantity;
        }

        public boolean isManufactured() {
            return manufactured;
        }

        public Timestamp getStartDate() {
            return startDate;
        }

        public boolean isLate() {
            return late;
        }

        /**
         * When this supply is actually available under the constrained plan — the production run's finish date,
         * or a purchase's delivery date. This is the plan's answer, which may be later than what the demand
         * asked for; the demand's own date is kept separately as the original required-by date.
         */
        public Timestamp getAvailableDate() {
            return availableDate;
        }

        /**
         * When the makeable (or purchasable) part of this order actually reaches stock — what the receipt event
         * is dated with. Distinct from {@link #getAvailableDate()}, when the WHOLE requirement would be finished:
         * a partly-short run delivers its makeable units early and leaves the rest outstanding. Falls back to the
         * available date for supply that arrives whole, such as a purchase, where the two are the same moment.
         */
        public Timestamp getReceiptDate() {
            return receiptDate != null ? receiptDate : availableDate;
        }

        /**
         * When this supply is genuinely needed under the plan - a component's own consuming-operation date, not
         * the end demand's ship date. Lateness for a component is this against {@link #getAvailableDate()}, so it
         * is the right baseline to store as the requirement's original required-by date.
         */
        public Timestamp getNeededByDate() {
            return neededByDate;
        }

        /**
         * The quantity the requirement records: this level's <b>net</b> requirement — its gross dependent demand
         * less the on-hand stock applied to it, exactly as classic MRP nets before creating a planned order — raised
         * to the facility's minimum lot and, for a purchase, to the supplier's minimum and multiple. The order keeps
         * that whole quantity even when only part of it can be made inside the horizon (capacity never shrinks the
         * order; it raises an exception on the pegging).
         */
        public BigDecimal getRequirementQuantity() {
            return requirementQuantity;
        }

        /**
         * The units a manufactured order starts: its requirement quantity raised for the routing's planned yield,
         * which is what the requirement records.
         *
         * @return the start quantity, or null when the order quantity is the requirement quantity
         */
        public BigDecimal getStartQuantity() {
            return startQuantity;
        }

        /**
         * How much of this level's net requirement cannot be covered within the planning horizon — an
         * <b>advisory</b> shortfall, not a reduction of the order.
         */
        public BigDecimal getUnmetQuantity() {
            return unmetQuantity;
        }

        /** The product one bill of materials level up whose production consumes this one; null at the demand's own. */
        public String getParentProductId() {
            return parentProductId;
        }

        /**
         * Each demand's share of this level, one per demand the level serves, in the order the plan's demands were
         * given. What a lot, a supplier minimum or a rounding multiple adds over the shares is not anyone's: it is
         * stock for later demands.
         */
        public List<PegShare> getPegShares() {
            return pegShares;
        }

        /**
         * What each routing task of a manufactured order was booked on, by the task's workEffortId: its machine,
         * then each resource held beside it. Empty for a purchase, a transfer, or an order booking no machine time.
         */
        public Map<String, List<MrpTaskResources.Booking>> getResourceBookings() {
            return resourceBookings;
        }
    }

    /**
     * One demand's share of one level of a plan, and how that demand fared at that level: the content of a
     * {@code RequirementPegging} row, less the requirement and the demand's identity, which the driver knows.
     */
    public static final class PegShare {
        private final int memberIndex;
        private final BigDecimal quantity;
        private final BigDecimal unmetQuantity;
        private final boolean late;
        private final Timestamp idealRequiredByDate;
        private final List<MrpConstraint> constraints;
        private final MrpConstraint primaryConstraint;

        /**
         * @param memberIndex which of the plan's demands this share belongs to, counted from 0
         * @param quantity the demand's share of the level, net of the stock given to it
         * @param unmetQuantity the part of the share that cannot be supplied within the horizon, or null
         * @param late whether the level is available only after this demand needs it
         * @param idealRequiredByDate when this demand needs the level
         * @param constraints every constraint met at the level, empty when nothing held it back
         * @param primaryConstraint the demand's main constraint when it was met at this level, one of
         *        {@code constraints}; null at every other level
         */
        PegShare(int memberIndex, BigDecimal quantity, BigDecimal unmetQuantity, boolean late,
                Timestamp idealRequiredByDate, List<MrpConstraint> constraints, MrpConstraint primaryConstraint) {
            this.memberIndex = memberIndex;
            this.quantity = quantity;
            this.unmetQuantity = unmetQuantity;
            this.late = late;
            this.idealRequiredByDate = idealRequiredByDate;
            this.constraints = constraints;
            this.primaryConstraint = primaryConstraint;
        }

        public int getMemberIndex() {
            return memberIndex;
        }

        public BigDecimal getQuantity() {
            return quantity;
        }

        public BigDecimal getUnmetQuantity() {
            return unmetQuantity;
        }

        public boolean isLate() {
            return late;
        }

        public Timestamp getIdealRequiredByDate() {
            return idealRequiredByDate;
        }

        /** Every constraint met at the level for this demand, in the order they were found. */
        public List<MrpConstraint> getConstraints() {
            return constraints;
        }

        /** The demand's main constraint when it was met at this level; null at every other level. */
        public MrpConstraint getPrimaryConstraint() {
            return primaryConstraint;
        }
    }

    /** The level that bound a demand, and why. */
    record Binding(String productId, String reason) {
    }

    /** The committed plan for one demand: feasible quantity, flags, binding node, and the supply lines. */
    public static final class DemandPlan {
        private final String productId;
        private final BigDecimal requestedQuantity;
        private final BigDecimal feasibleQuantity;
        private final BigDecimal unmetQuantity;
        private final boolean shorted;
        private final boolean late;
        private final Binding binding;
        private final List<SupplyOrder> supplyOrders;
        private final List<ComponentNeed> componentNeeds;
        private final Map<String, String> parentProductIds;
        private final Timestamp firmSupplyArrival;

        DemandPlan(String productId, BigDecimal requestedQuantity, BigDecimal feasibleQuantity,
                BigDecimal unmetQuantity, boolean shorted, boolean late, Binding binding,
                List<SupplyOrder> supplyOrders, List<ComponentNeed> componentNeeds,
                Map<String, String> parentProductIds, Timestamp firmSupplyArrival) {
            this.componentNeeds = componentNeeds;
            this.parentProductIds = parentProductIds;
            this.firmSupplyArrival = firmSupplyArrival;
            this.productId = productId;
            this.requestedQuantity = requestedQuantity;
            this.feasibleQuantity = feasibleQuantity;
            this.unmetQuantity = unmetQuantity;
            this.shorted = shorted;
            this.late = late;
            this.binding = binding;
            this.supplyOrders = supplyOrders;
        }

        public String getProductId() {
            return productId;
        }

        public BigDecimal getRequestedQuantity() {
            return requestedQuantity;
        }

        public BigDecimal getFeasibleQuantity() {
            return feasibleQuantity;
        }

        public BigDecimal getUnmetQuantity() {
            return unmetQuantity;
        }

        public boolean isShorted() {
            return shorted;
        }

        public boolean isLate() {
            return late;
        }

        /** The level that bound this demand and why, as {@code "DSK15144-00 (capacity)"}, for the log. */
        public String getBindingNodeLabel() {
            return binding.reason() == null ? binding.productId() : binding.productId() + " (" + binding.reason() + ")";
        }

        /** The product that bound this demand, or null when nothing did. */
        public String getBindingProductId() {
            return binding.productId();
        }

        /** Why it bound: {@link #CAPACITY}, {@link #MATERIAL} or {@link #DEMAND}; null when the sizer named it. */
        public String getBindingReason() {
            return binding.reason();
        }

        /**
         * The gross demand each level of this plan places on its components, before netting against stock. Recorded
         * as events so the plan's arithmetic can be read back: on hand, less what parents consume, plus receipts.
         */
        public List<ComponentNeed> getComponentNeeds() {
            return componentNeeds;
        }

        public List<SupplyOrder> getSupplyOrders() {
            return supplyOrders;
        }

        /**
         * Each product of the plan's bill of materials to the product whose production consumes it, so a level whose
         * parent raised no requirement here can be pegged to the nearest level above that did.
         */
        public Map<String, String> getParentProductIds() {
            return parentProductIds;
        }

        /**
         * The latest arrival among the firm receipts this demand's own product was netted against - a purchase
         * order, an open run's output, a transfer on its way - or null when stock on hand covered it, or nothing
         * was netted. With the demanded product's own supply orders, this says when the whole quantity can be had.
         */
        public Timestamp getFirmSupplyArrival() {
            return firmSupplyArrival;
        }
    }
}
