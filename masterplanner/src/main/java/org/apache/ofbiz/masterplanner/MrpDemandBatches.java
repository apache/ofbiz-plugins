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
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.masterplanner.MrpConstrainedService.Demand;

/**
 * Demand aggregation (OFBIZ-13788): the demands of one product that fall due in the same bucket, whatever their rank in
 * the rule's ladder, planned as one batch that raises one requirement per level and gives each member its own peg.
 * Merging never delays the higher-ranked demand: a batch is planned where its most urgent member stood in the
 * priority order, and supply goes to its members by rank first, so a shortfall falls on the lowest-ranked. Kept free
 * of the entity engine, so the rules can be read and tested on their own.
 */
public final class MrpDemandBatches {

    /** The aggregation values the engine knows. */
    private static final List<String> KNOWN_PERIODS = UtilMisc.toList(MrpRuleInForce.AGGREGATION_NONE,
            MrpRuleInForce.AGGREGATION_DAY, MrpRuleInForce.AGGREGATION_WEEK);
    /** The fields of a demand's fixed id, in the order they are joined, whatever its type. */
    private static final List<String> IDENTITY_FIELDS = UtilMisc.toList("orderId", "shipGroupSeqId",
            "orderItemSeqId", "workEffortId", "fromRequirementId", "salesForecastId", "salesForecastDetailId");
    /** The MRP event type of a Minimum Stock demand, which carries no date of its own. */
    private static final String MINIMUM_STOCK = "REQUIRED_MRP";

    private MrpDemandBatches() {
    }

    /**
     * What a rule's aggregation setting asks for.
     *
     * @param period the MRS_DMD_AGGR_ENUM value: none, by working day or by week
     * @param periods how many working days or weeks one bucket covers, the row's qualifierValue
     */
    public record Aggregation(String period, int periods) {

        /** No aggregation: every demand is a batch of one, as without the settings. */
        public static final Aggregation NONE = new Aggregation(MrpRuleInForce.AGGREGATION_NONE, 1);

        /** Whether demands merge at all. */
        public boolean merges() {
            return !MrpRuleInForce.AGGREGATION_NONE.equals(period);
        }

        /** Whether a bucket is a calendar week rather than a working day. */
        public boolean byWeek() {
            return MrpRuleInForce.AGGREGATION_WEEK.equals(period);
        }
    }

    /**
     * A batch member as the planner takes it.
     *
     * @param quantity what the member asks for
     * @param due its own due moment, as stored; the run's moment when it has none
     * @param shipsToCustomer whether it is a sales order, ready by its date less the facility's days to ship
     */
    public record Member(BigDecimal quantity, Timestamp due, boolean shipsToCustomer) {
    }

    /**
     * One batch to plan.
     *
     * @param members its demands in member order, the most urgent first; one for a demand that merges with nothing
     * @param bucket the bucket its members fall in; null when the run does not aggregate or the demand is undated
     * @param date the batch's own due moment, as stored: its earliest member's, whatever that member's rank, so the
     *        batch is ready for every member, a Minimum Stock member counting as due at the run's start; null for an
     *        undated sales order, alone
     */
    public record Batch(List<Demand> members, Integer bucket, Timestamp date) {

        /** What the batch asks for: its members' quantities added up. */
        public BigDecimal quantity() {
            return members.stream().map(Demand::getQuantity).reduce(BigDecimal::add).orElse(BigDecimal.ZERO);
        }

        /** Whether a member is a sales order, so the whole batch is planned to be ready to ship. */
        public boolean shipsToCustomer() {
            return members.stream().anyMatch(MrpDemandBatches::shipsToCustomer);
        }

        /** The members as the planner takes them, an undated one due at the run's moment. */
        public List<Member> plannerMembers(Timestamp now) {
            List<Member> planned = new ArrayList<>(members.size());
            for (Demand member : members) {
                // Qualified: unqualified, the name would find only this record's own shipsToCustomer().
                planned.add(new Member(member.getQuantity(), plannedAt(member, now),
                        MrpDemandBatches.shipsToCustomer(member)));
            }
            return planned;
        }
    }

    /**
     * One level of a batch's plan, as the split reads it.
     *
     * @param productId the level's product
     * @param parentProductId the product one level up; null at the demand's own product
     * @param depth 0 at the demand's own product
     * @param perParent how much of this product one unit of the parent takes; unused at depth 0
     * @param gross the level's whole need before its own stock and firm supply
     * @param pegged what the level raised for the members: its need net of stock and firm supply, before its own lot
     * @param unmet what of that cannot be had within the horizon; null for none
     * @param available when the level's whole quantity is available
     * @param late whether the level is available only after the batch needs it there
     */
    public record Level(String productId, String parentProductId, int depth, BigDecimal perParent, BigDecimal gross,
            BigDecimal pegged, BigDecimal unmet, Timestamp available, boolean late) {
    }

    /**
     * One member's share of one level.
     *
     * @param member the member's place in the batch, counted from 0
     * @param quantity its share, net of the stock given to it; never zero
     * @param unmet what of its share cannot be had within the horizon
     * @param late whether the level is available only after the member needs it there
     */
    public record Share(int member, BigDecimal quantity, BigDecimal unmet, boolean late) {
    }

    /**
     * The aggregation a rule's aggregation row asks for as the run's start finds it, or the failure that stops the run
     * before anything is wiped: a value the engine does not know, or periods it cannot use, being not a whole number
     * of 1 or more or beside a value that makes no buckets. A refused setting is never read as what its absence means,
     * so the planner is told rather than given a plan made under a setting they never chose. Demands (OFBIZ-13788)
     * and requirements (OFBIZ-13832) are aggregated each by a setting of its own, read and refused alike.
     *
     * @param settingEnumId the aggregation setting, MRS_DMD_AGGR_ENUM or MRS_REQ_AGGR_ENUM
     * @param period the setting's value in force, null when absent
     * @param periods the row's qualifierValue, its number of periods; null when it has none, which means 1
     * @throws MrpRunFailure naming the facility, the rule, the setting and the values
     */
    public static Aggregation aggregationOf(String settingEnumId, String facilityId, String mrpRuleId,
            Timestamp runDate, String period, String periods) {
        if (period != null && !KNOWN_PERIODS.contains(period)) {
            throw new MrpRunFailure("ManufacturingMrpAggregationValueUnknown", UtilMisc.toMap("facilityId", facilityId,
                    "mrpRuleId", mrpRuleId, "runDate", runDate, "settingEnumId", settingEnumId,
                    "settingValue", period));
        }
        boolean bucketed = period != null && !MrpRuleInForce.AGGREGATION_NONE.equals(period);
        Integer count = periods == null ? Integer.valueOf(1) : MrpRuleInForce.aggregationPeriodsOf(periods);
        if (count == null || periods != null && !bucketed) {
            throw new MrpRunFailure("ManufacturingMrpAggregationPeriodsUnusable", UtilMisc.toMap("facilityId",
                    facilityId, "mrpRuleId", mrpRuleId, "runDate", runDate, "settingEnumId", settingEnumId,
                    "settingValue", period, "qualifierValue", periods));
        }
        return bucketed ? new Aggregation(period, count) : Aggregation.NONE;
    }

    /**
     * The batches to plan, in planning order: the demands, already sorted by priority, grouped by product and bucket
     * whatever their rank, a surplus or a residual transfer only with transfers of its own kind, whatever their
     * destination, unless the residual's limits change nothing for its product here, when it joins the rest. Each batch
     * stands where its first member stood in the sorted demands, which is its most urgent member's place, so merging
     * never delays the higher-ranked demand. Inside a batch the members go by rank, then by the moment they are batched
     * by, then by a fixed id, so a shortfall falls on the lowest-ranked first; the engine's type order counts only
     * where the rule has no ladder, through the rank. A Minimum Stock demand is batched as due at the run's start. Any
     * other undated demand, and every demand when the run does not aggregate, is a batch of one.
     *
     * @param sorted the demands in the order the run plans them, {@link MrpConstrainedService#byPriority}
     * @param buckets the run's buckets; null when the rule does not aggregate
     * @param rankOf the ladder's rank of the class a demand ranks as; the class itself when the rule has no ladder
     * @param now the run's start
     * @param residualJoinsOwn whether a residual of a product, received here, joins the facility's own batch of its
     *        bucket, as {@link #residualLimitsChangeNothing} decides for the product; asked only when the run
     *        aggregates
     */
    public static List<Batch> group(List<Demand> sorted, MrpBatchBuckets buckets, IntUnaryOperator rankOf,
            Timestamp now, Predicate<String> residualJoinsOwn) {
        Comparator<Demand> memberOrder = Comparator.comparingInt((Demand demand) ->
                rankOf.applyAsInt(demand.getRankClass()))
                .thenComparing(demand -> batchedAt(demand, now))
                .thenComparing(MrpDemandBatches::idOf);
        Map<Object, List<Demand>> byKey = new LinkedHashMap<>();
        Map<Object, Integer> bucketByKey = new HashMap<>();
        for (Demand demand : sorted) {
            Timestamp due = batchedAt(demand, now);
            if (buckets == null || due == null) {
                byKey.put(new Object(), new ArrayList<>(List.of(demand)));
                continue;
            }
            int bucket = buckets.bucketOf(due);
            List<Object> key = mergeKey(demand, bucket, residualJoinsOwn);
            byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(demand);
            bucketByKey.put(key, bucket);
        }
        List<Batch> batches = new ArrayList<>(byKey.size());
        byKey.forEach((key, members) -> {
            members.sort(memberOrder);
            Timestamp date = members.stream().map(member -> batchedAt(member, now)).filter(Objects::nonNull)
                    .min(Comparator.naturalOrder()).orElse(null);
            batches.add(new Batch(Collections.unmodifiableList(members), bucketByKey.get(key), date));
        });
        return batches;
    }

    /**
     * Each member's share of each level of a batch's plan, by product: stock to the first members, shortfall to the
     * last, a component's need from the member's share of the level above, and no share - so no peg - where stock
     * covered the member. The parts a parent's lot adds are raised for the batch but needed by no member: they go to
     * the last member, so a level's shares still add up to what it raised; what the level's own lot adds is no one's,
     * stock for later demands. At the demand's own product a member is late against its own need; below it the
     * component is made or bought for the batch as a whole, so every member is late with the level.
     *
     * @param levels the plan's levels, in any order
     * @param quantities each member's own quantity, in member order
     * @param ownNeeds when each member needs its own product: its own due moment, less the days to ship for a sales
     *        order
     */
    public static Map<String, List<Share>> shares(List<Level> levels, List<BigDecimal> quantities,
            List<Timestamp> ownNeeds) {
        List<Level> parentsFirst = new ArrayList<>(levels);
        parentsFirst.sort(Comparator.comparingInt(Level::depth));
        Map<String, List<Share>> byProduct = new HashMap<>();
        for (Level level : parentsFirst) {
            BigDecimal[] pegs = level.depth() == 0 ? quantities.toArray(new BigDecimal[0])
                    : basesFromParent(level, byProduct.get(level.parentProductId()), quantities.size());
            BigDecimal stock = level.gross().subtract(level.pegged()).max(BigDecimal.ZERO);
            BigDecimal shared = BigDecimal.ZERO;
            for (int i = 0; i < pegs.length; i++) {
                BigDecimal given = stock.min(pegs[i]);
                stock = stock.subtract(given);
                pegs[i] = pegs[i].subtract(given);
                shared = shared.add(pegs[i]);
            }
            // What the level raised beyond the members' own needs is the parts a parent's lot adds.
            BigDecimal lotParts = level.pegged().subtract(shared);
            if (lotParts.signum() > 0) {
                pegs[pegs.length - 1] = pegs[pegs.length - 1].add(lotParts);
            }
            BigDecimal[] unmet = lastFirst(pegs, level.unmet());
            List<Share> shares = new ArrayList<>();
            for (int i = 0; i < pegs.length; i++) {
                if (pegs[i].signum() <= 0) {
                    continue;
                }
                boolean late = level.depth() == 0 && level.available() != null
                        ? level.available().after(ownNeeds.get(i)) : level.late();
                shares.add(new Share(i, pegs[i], unmet[i], late));
            }
            byProduct.put(level.productId(), shares);
        }
        return byProduct;
    }

    /**
     * What each member of a batch goes without: the batch's shortfall falls on the last members first, each up to its
     * own quantity.
     */
    static List<BigDecimal> unmetOfMembers(List<Demand> members, BigDecimal unmet) {
        return Arrays.asList(lastFirst(members.stream().map(Demand::getQuantity).toArray(BigDecimal[]::new), unmet));
    }

    /** Each member's need of a component: its share of the parent level times what one parent unit takes. */
    private static BigDecimal[] basesFromParent(Level level, List<Share> parentShares, int memberCount) {
        BigDecimal[] bases = new BigDecimal[memberCount];
        Arrays.fill(bases, BigDecimal.ZERO);
        if (parentShares != null) {
            for (Share share : parentShares) {
                bases[share.member()] = share.quantity().multiply(level.perParent())
                        .setScale(MrpBottleneckSizer.QTY_SCALE, RoundingMode.HALF_UP);
            }
        }
        return bases;
    }

    /** A total spread over the caps from the last backwards, each taking up to its cap. */
    private static BigDecimal[] lastFirst(BigDecimal[] caps, BigDecimal total) {
        BigDecimal left = total == null ? BigDecimal.ZERO : total.max(BigDecimal.ZERO);
        BigDecimal[] taken = new BigDecimal[caps.length];
        for (int i = caps.length - 1; i >= 0; i--) {
            taken[i] = left.min(caps[i]);
            left = left.subtract(taken[i]);
        }
        return taken;
    }

    /**
     * Whether a residual's limits change nothing for its product at the source planning it, so the residual may join
     * the source's own batch of its bucket and be planned with it as one demand (OFBIZ-13788). A batch is planned with
     * a residual's limits or without them; this answers true only where both give the same plan, so the residual gets
     * exactly what its limits allow and the source's own demands exactly what they get without them. The limits are:
     * <ul>
     * <li>its product is never sourced over the source's own lanes, so a residual never becomes a chain. That changes
     * nothing where the source would search no lane for the product: its rule proposes no transfers, or its lanes -
     * product, facility group and facility, as the transfer search reads them - name no candidate for it;</li>
     * <li>the source's floor, while its rule keeps its minimum stock, and the stock its surplus transfers have claimed
     * are held back. Both are held from stock on hand only, at most what is on hand when the batch is planned; firm
     * receipts are never held. That holds nothing where neither has anything to hold (no minimum kept and no surplus
     * transfer of the product), or where the product's stock on hand is nil and stays nil while the run plans: what
     * planning adds on hand is a bought product's lot surplus, and a made product's whose routing has no task to date
     * it, while a made product's lot surplus lands as a receipt dated when its run finishes, and a whole substitute
     * drawn for a component is taken by that level at once.</li>
     * </ul>
     * Each input is known before the first batch is planned and does not change while the run plans, so the answer
     * holds for every batch of the product in the run.
     *
     * @param searchesLanes whether the source would search a lane for the product
     * @param floor the minimum stock a residual leaves in place: the product's minimum while the source's rule keeps
     *        it, else zero
     * @param surplusClaimed what the source's surplus transfers of the product draw in this run
     * @param onHand the product's stock on hand at the source as the batches are formed
     * @param addsNothingOnHand whether planning never adds stock of the product on hand at the source
     */
    static boolean residualLimitsChangeNothing(boolean searchesLanes, BigDecimal floor, BigDecimal surplusClaimed,
            BigDecimal onHand, boolean addsNothingOnHand) {
        if (searchesLanes) {
            return false;
        }
        boolean nothingOnHand = onHand.signum() <= 0 && addsNothingOnHand;
        return nothingOnHand || floor.signum() <= 0 && surplusClaimed.signum() <= 0;
    }

    /**
     * What two dated demands must share to be planned together: the product, the bucket and the kind. A surplus
     * transfer takes only what its source can spare and never raises a requirement, and a residual transfer is
     * planned with limits the source's own demands do not have, so each merges only with transfers of its own kind,
     * whatever their destination; every other demand merges with the rest. A residual whose limits change nothing for
     * its product here is planned the same with them or without, so it joins the rest. The destination is not in the
     * key: each member keeps its own peg, and so its own destination.
     */
    private static List<Object> mergeKey(Demand demand, int bucket, Predicate<String> residualJoinsOwn) {
        boolean residual = demand.getPriorityClass() == Demand.PRIORITY_TRANSFER_REQ && !demand.isConsumingOnly()
                && !residualJoinsOwn.test(demand.getProductId());
        return List.of(demand.getProductId(), bucket, demand.isConsumingOnly(), residual);
    }

    /** A demand's own due moment, as stored: for a transfer at its source when it must leave, else when it is wanted. */
    static Timestamp dueOf(Demand demand) {
        return MrpConstrainedService.horizonDate(demand);
    }

    /**
     * The moment a demand is batched by: its own due moment, as stored. A Minimum Stock demand has none, and is
     * batched as due at the run's start, the need date its peg names, so it merges with the demands of its product and
     * kind in the bucket the run's start falls in. Null for any other undated demand, e.g. a sales order with no ship
     * date, which merges with nothing.
     */
    static Timestamp batchedAt(Demand demand, Timestamp now) {
        Timestamp due = dueOf(demand);
        return due == null && MINIMUM_STOCK.equals(demand.getMrpEventTypeId()) ? now : due;
    }

    /** When a demand is planned and its event dated: its own due moment, or the run's moment when it has none. */
    static Timestamp plannedAt(Demand demand, Timestamp now) {
        Timestamp due = dueOf(demand);
        return due != null ? due : now;
    }

    /** Whether a demand is a sales order, to be ready by its date less the facility's days to ship. */
    static boolean shipsToCustomer(Demand demand) {
        return "SALES_ORDER_SHIP".equals(demand.getMrpEventTypeId());
    }

    /**
     * A demand's fixed id, whatever its type: the values of its pegging identity joined in field order, e.g. order,
     * ship group and item, or the requirement id, so two members of one rank due at one moment always go in the same
     * order, and never by their type.
     */
    private static String idOf(Demand demand) {
        Map<String, Object> identity = demand.getPeggingIdentity();
        return IDENTITY_FIELDS.stream().map(identity::get).filter(Objects::nonNull).map(String::valueOf)
                .collect(Collectors.joining("/"));
    }
}
