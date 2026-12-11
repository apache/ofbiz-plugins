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
import java.sql.Date;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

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
 * Scenarios against a baseline (Scenario Planning). A scenario is one run of a Facility, or the member runs of one
 * Facility Group run, one per member; the planner picks one as the baseline and any number of others, and sees, per
 * Facility:
 * <ul>
 * <li>per demand type, how many demands each scenario planned and how many of them are Late or Short, with the
 * percentages, and under each type the demands one by one: when each scenario can serve it, whether it is Late or
 * Short, how much is unmet and what holds it back;</li>
 * <li>per product and requirement type, how many requirements each scenario raised and how much.</li>
 * </ul>
 * Each scenario's row is marked where it differs from the baseline's. It only reads what the runs wrote: the demands a
 * run planned are its demand events, and its requirements are those it pegged.
 *
 * <p>A demand is the Sales Order line, the Forecast line, the Production Run, the product kept to its minimum stock,
 * or the requirement it was raised for, as its pegs name it. A transfer requirement a destination raised is a
 * different requirement in each run, Proposed in one, Simulated in another, so at the source it is named by what it
 * stands for, the destination and the day it is required by. A demand a run served from what the facility already has
 * raises no requirement, so has no peg: it counts as planned, on time and not short, and its row is empty.</p>
 */
public final class MrpScenarioComparison {

    private static final List<String> DEMAND_FIELDS = List.of("mrpEventTypeId", "orderId", "shipGroupSeqId",
            "orderItemSeqId", "workEffortId", "fromRequirementId", "salesForecastId", "salesForecastDetailId");
    private static final String TRANSFER_DEMAND = "TRANSFER_REQ_REQ";
    /** How the engine joins the names of the demands one event sums up, as it merges them on product and date. */
    private static final String EVENT_NAME_SEPARATOR = ", ";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private MrpScenarioComparison() {
    }

    /** What one run gives a comparison: the pegs that serve a demand directly, and how many demands of each type it planned. */
    public static final class RunPlan {
        private final List<Map<String, Object>> pegs;
        private final Map<String, Long> demandCounts;

        /**
         * @param pegs the run's top-level pegs, as {@link #againstBaseline} reads them
         * @param demandCounts per demand type (MrpEventType), how many demands the run planned
         */
        public RunPlan(List<Map<String, Object>> pegs, Map<String, Long> demandCounts) {
            this.pegs = pegs;
            this.demandCounts = demandCounts;
        }
    }

    /**
     * Compare scenarios against a baseline, read from their runs' pegs, requirements and demand events.
     *
     * @param baselineId the scenario compared against, a key of {@code scenarios}
     * @param scenarios per scenario, in the order its rows follow, the run of each Facility it covers
     * @return {@code products} and {@code demands}, as {@link #againstBaseline} gives them
     */
    public static Map<String, Object> compare(Delegator delegator, String baselineId,
            Map<String, Map<String, String>> scenarios) throws GenericEntityException {
        Map<String, Map<String, RunPlan>> plans = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> scenario : scenarios.entrySet()) {
            Map<String, RunPlan> runs = new LinkedHashMap<>();
            for (Map.Entry<String, String> run : scenario.getValue().entrySet()) {
                runs.put(run.getKey(), new RunPlan(pegsOf(delegator, run.getValue()),
                        demandCountsOf(delegator, run.getValue())));
            }
            plans.put(scenario.getKey(), runs);
        }
        return againstBaseline(baselineId, plans);
    }

    /**
     * The rows of a comparison against a baseline, Facility by Facility in the order the baseline's runs are given:
     *
     * <p>{@code demands}: per Facility, one group for all its demand types, then one per type, each with
     * {@code facilityId}, {@code demandTypeId} (empty on the group of all types), {@code summary} and {@code details}.
     * A summary row, the baseline's first and then one per scenario, has {@code scenarioId}, {@code plannedCount},
     * {@code lateCount}, {@code shortCount}, {@code latePercent} and {@code shortPercent} (empty when nothing was
     * planned), {@code isBaseline} and {@code differs}. A detail row, per demand the baseline's and then each
     * scenario's, has {@code demand}, {@code productId}, {@code scenarioId}, {@code achievable}, {@code isLate},
     * {@code isShort}, {@code unmetQuantity}, {@code primaryConstraint}, {@code isBaseline} and {@code differs}. A
     * demand on several pegs takes the latest achievable date, Late or Short when any peg is, the unmet quantity of
     * all, and the first primary constraint found.</p>
     *
     * <p>{@code products}: per Facility, product and requirement type, the baseline's row and then each scenario's,
     * with {@code facilityId}, {@code productId}, {@code requirementTypeId}, {@code scenarioId},
     * {@code requirementCount}, {@code quantity}, the {@code firstRequiredBy} and {@code lastRequiredBy} dates of
     * those requirements, {@code isBaseline} and {@code differs}.</p>
     *
     * <p>{@code differs} is Y or N on another scenario's row and empty on the baseline's.</p>
     *
     * @param scenarios per scenario, the baseline among them, the plan of each Facility's run; each peg with its
     *        requirement's {@code productId}, its {@code requiredByDate} as the achievable date, the demand's
     *        {@code primaryConstraint}, for a transfer its destination as {@code demandFacilityId} and day as
     *        {@code demandDate}, and for the counts its {@code requirementId}, {@code requirementTypeId} and
     *        {@code requirementQuantity}
     */
    public static Map<String, Object> againstBaseline(String baselineId, Map<String, Map<String, RunPlan>> scenarios) {
        Set<String> facilities = new LinkedHashSet<>(scenarios.getOrDefault(baselineId, Map.of()).keySet());
        scenarios.values().forEach(runs -> facilities.addAll(runs.keySet()));
        List<Map<String, Object>> demands = new ArrayList<>();
        List<Map<String, Object>> products = new ArrayList<>();
        for (String facilityId : facilities) {
            // The baseline's plan first, so its rows lead each block; a scenario that did not plan the Facility
            // compares as one that planned nothing there.
            Map<String, RunPlan> runs = new LinkedHashMap<>();
            runs.put(baselineId, planOf(scenarios.get(baselineId), facilityId));
            scenarios.forEach((scenarioId, plans) -> runs.putIfAbsent(scenarioId, planOf(plans, facilityId)));
            demands.addAll(demandGroups(facilityId, baselineId, runs));
            productRows(facilityId, baselineId, runs).forEach(products::add);
        }
        return UtilMisc.toMap("products", products, "demands", demands);
    }

    private static RunPlan planOf(Map<String, RunPlan> plans, String facilityId) {
        RunPlan plan = plans == null ? null : plans.get(facilityId);
        return plan == null ? new RunPlan(List.of(), Map.of()) : plan;
    }

    private static List<Map<String, Object>> demandGroups(String facilityId, String baselineId,
            Map<String, RunPlan> runs) {
        Map<String, Map<String, Map<String, Object>>> sidesByScenario = new LinkedHashMap<>();
        // Per demand type, each demand met in any scenario, with its product.
        Map<String, Map<String, Map<String, Object>>> demandsByType = new TreeMap<>();
        runs.forEach((scenarioId, plan) -> {
            sidesByScenario.put(scenarioId, byDemand(plan.pegs));
            plan.demandCounts.keySet().forEach(type -> demandsByType.computeIfAbsent(type, t -> new LinkedHashMap<>()));
            for (Map<String, Object> peg : plan.pegs) {
                demandsByType.computeIfAbsent((String) peg.get("mrpEventTypeId"), t -> new LinkedHashMap<>())
                        .putIfAbsent(demandKey(peg), UtilMisc.toMap("demand", demandName(peg),
                                "productId", peg.get("productId")));
            }
        });
        List<Map<String, Object>> groups = new ArrayList<>();
        Map<String, long[]> totals = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Map<String, Object>>> type : demandsByType.entrySet()) {
            Map<String, long[]> counts = new LinkedHashMap<>();
            runs.forEach((scenarioId, plan) -> {
                long[] count = count(type.getValue().keySet(), sidesByScenario.get(scenarioId));
                // An event sums up the demands of one product on one date; were its names cut short, the pegs still
                // tell how many demands a scenario had to raise supply for.
                count[0] = Math.max(count[0], plan.demandCounts.getOrDefault(type.getKey(), 0L));
                counts.put(scenarioId, count);
                long[] total = totals.computeIfAbsent(scenarioId, s -> new long[3]);
                for (int i = 0; i < 3; i++) {
                    total[i] += count[i];
                }
            });
            groups.add(UtilMisc.toMap("facilityId", facilityId, "demandTypeId", type.getKey(),
                    "summary", summaryRows(baselineId, counts),
                    "details", detailRows(baselineId, type.getValue(), sidesByScenario)));
        }
        // The totals of all types lead, the first thing a planner reads of a facility.
        if (!groups.isEmpty()) {
            groups.add(0, UtilMisc.toMap("facilityId", facilityId, "demandTypeId", null,
                    "summary", summaryRows(baselineId, totals), "details", List.of()));
        }
        return groups;
    }

    /** Of a type's demands, how many a scenario pegged, and how many of those are Late and Short. */
    private static long[] count(Set<String> demandKeys, Map<String, Map<String, Object>> sides) {
        long[] count = new long[3];
        for (String key : demandKeys) {
            Map<String, Object> side = sides.get(key);
            if (side != null) {
                count[0]++;
                count[1] += "Y".equals(side.get("isLate")) ? 1 : 0;
                count[2] += "Y".equals(side.get("isShort")) ? 1 : 0;
            }
        }
        return count;
    }

    private static List<Map<String, Object>> summaryRows(String baselineId, Map<String, long[]> counts) {
        long[] baseline = counts.get(baselineId);
        List<Map<String, Object>> rows = new ArrayList<>();
        counts.forEach((scenarioId, count) -> {
            boolean isBaseline = scenarioId.equals(baselineId);
            rows.add(UtilMisc.toMap("scenarioId", scenarioId, "plannedCount", count[0], "lateCount", count[1],
                    "shortCount", count[2], "latePercent", percent(count[1], count[0]),
                    "shortPercent", percent(count[2], count[0]), "isBaseline", isBaseline ? "Y" : "N",
                    "differs", isBaseline ? null : Arrays.equals(count, baseline) ? "N" : "Y"));
        });
        return rows;
    }

    private static BigDecimal percent(long part, long whole) {
        return whole == 0 ? null : BigDecimal.valueOf(part).multiply(HUNDRED)
                .divide(BigDecimal.valueOf(whole), 1, RoundingMode.HALF_UP);
    }

    private static List<Map<String, Object>> detailRows(String baselineId, Map<String, Map<String, Object>> demands,
            Map<String, Map<String, Map<String, Object>>> sidesByScenario) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> demand : demands.entrySet()) {
            Map<String, Object> baseline = sidesByScenario.get(baselineId).get(demand.getKey());
            for (Map.Entry<String, Map<String, Map<String, Object>>> scenario : sidesByScenario.entrySet()) {
                Map<String, Object> side = scenario.getValue().get(demand.getKey());
                boolean isBaseline = scenario.getKey().equals(baselineId);
                Map<String, Object> row = new HashMap<>();
                if (side != null) {
                    row.putAll(side);
                }
                row.putAll(demand.getValue());
                row.put("scenarioId", scenario.getKey());
                row.put("isBaseline", isBaseline ? "Y" : "N");
                row.put("differs", isBaseline ? null : Objects.equals(byDay(side), byDay(baseline)) ? "N" : "Y");
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * A demand's side as it is compared: its achievable date by the day. A late demand is dated from the moment its run
     * started, so two runs made seconds apart date it seconds apart, which is no difference a planner would act on.
     */
    private static Map<String, Object> byDay(Map<String, Object> side) {
        if (side == null || side.get("achievable") == null) {
            return side;
        }
        Map<String, Object> compared = new HashMap<>(side);
        compared.put("achievable", UtilDateTime.getDayStart((Timestamp) side.get("achievable")));
        return compared;
    }

    private static Map<String, Map<String, Object>> byDemand(List<Map<String, Object>> pegs) {
        Map<String, Map<String, Object>> sides = new LinkedHashMap<>();
        for (Map<String, Object> peg : pegs) {
            Map<String, Object> side = sides.computeIfAbsent(demandKey(peg), key -> new HashMap<>(UtilMisc.toMap(
                    "isLate", "N", "isShort", "N", "unmetQuantity", BigDecimal.ZERO)));
            Timestamp achievable = (Timestamp) peg.get("requiredByDate");
            Timestamp latest = (Timestamp) side.get("achievable");
            if (achievable != null && (latest == null || achievable.after(latest))) {
                side.put("achievable", achievable);
            }
            if ("Y".equals(peg.get("isLate"))) {
                side.put("isLate", "Y");
            }
            if ("Y".equals(peg.get("isShort"))) {
                side.put("isShort", "Y");
            }
            if (peg.get("unmetQuantity") != null) {
                side.put("unmetQuantity", ((BigDecimal) side.get("unmetQuantity"))
                        .add((BigDecimal) peg.get("unmetQuantity")));
            }
            if (side.get("primaryConstraint") == null && peg.get("primaryConstraint") != null) {
                side.put("primaryConstraint", peg.get("primaryConstraint"));
            }
        }
        // A sum compares by value, so 4 and 4.000 are the same unmet quantity.
        for (Map<String, Object> side : sides.values()) {
            BigDecimal unmet = (BigDecimal) side.get("unmetQuantity");
            side.put("unmetQuantity", unmet.stripTrailingZeros());
        }
        return sides;
    }

    /**
     * The demand a top-level peg serves, the same in every run: its type, the product it is for, and its name. The
     * product tells apart the demands that carry no other field, such as each product kept to its minimum stock.
     */
    static String demandKey(Map<String, Object> peg) {
        return peg.get("mrpEventTypeId") + " " + peg.get("productId") + " " + demandName(peg);
    }

    /**
     * What names a demand on its row: its order line, forecast line, production run or requirement, as its pegs name
     * it; a transfer requirement by its destination and day; nothing more for a product kept to its minimum stock.
     */
    static String demandName(Map<String, Object> peg) {
        if (TRANSFER_DEMAND.equals(peg.get("mrpEventTypeId")) && peg.get("demandFacilityId") != null) {
            return peg.get("demandFacilityId") + " " + peg.get("demandDate");
        }
        StringBuilder name = new StringBuilder();
        for (String field : DEMAND_FIELDS.subList(1, DEMAND_FIELDS.size())) {
            if (peg.get(field) != null) {
                name.append(name.length() == 0 ? "" : " ").append(peg.get(field));
            }
        }
        return name.toString();
    }

    /** The demand a peg row names, by its fields alone, as the rows of one run share it at every level. */
    private static String demandFields(Map<String, Object> row) {
        StringBuilder key = new StringBuilder();
        for (String field : DEMAND_FIELDS) {
            key.append(row.get(field)).append('|');
        }
        return key.toString();
    }

    /**
     * How many demands of each type a run planned: its demand events, each summing up the demands of one product on
     * one date under the names the engine joined.
     */
    private static Map<String, Long> demandCountsOf(Delegator delegator, String mrpId) throws GenericEntityException {
        List<String> demandTypes = EntityQuery.use(delegator).from("MrpEventType")
                .where("mrpEventClassEnumId", MrpDemandPriority.DEMAND_CLASS).getFieldList("mrpEventTypeId");
        Map<String, Long> counts = new TreeMap<>();
        if (demandTypes.isEmpty()) {
            return counts;
        }
        for (GenericValue event : EntityQuery.use(delegator).from("MrpEvent").select("mrpEventTypeId", "eventName")
                .where(EntityCondition.makeCondition("mrpId", mrpId),
                        EntityCondition.makeCondition("mrpEventTypeId", EntityOperator.IN, demandTypes))
                .queryList()) {
            String eventName = event.getString("eventName");
            long demands = UtilValidate.isEmpty(eventName) ? 1 : eventName.split(EVENT_NAME_SEPARATOR).length;
            counts.merge(event.getString("mrpEventTypeId"), demands, Long::sum);
        }
        return counts;
    }

    /**
     * The pegs a run wrote that serve a demand directly, i.e. at its top level, each with its requirement's product,
     * type, quantity and achievable date, the demand's primary constraint, and for a transfer requirement its
     * destination and the day it is required by. The primary constraint is the one row marked primary among the
     * demand's pegs below that requirement, which may sit at a component's level.
     */
    private static List<Map<String, Object>> pegsOf(Delegator delegator, String mrpId) throws GenericEntityException {
        List<GenericValue> rows = EntityQuery.use(delegator).from("RequirementPegging").where("mrpId", mrpId)
                .orderBy("planningSequenceNum", "requirementId", "peggingSeqId").queryList();
        Set<String> requirementIds = new LinkedHashSet<>();
        Map<String, String> parentOf = new HashMap<>();
        for (GenericValue row : rows) {
            requirementIds.add(row.getString("requirementId"));
            if (TRANSFER_DEMAND.equals(row.getString("mrpEventTypeId")) && row.get("fromRequirementId") != null) {
                requirementIds.add(row.getString("fromRequirementId"));
            }
            parentOf.put(demandFields(row.getAllFields()) + row.getString("requirementId"),
                    row.getString("parentRequirementId"));
        }
        Map<String, GenericValue> requirements = new HashMap<>();
        Map<String, String> primaryByPeg = new HashMap<>();
        for (List<String> batch : MrpIdBatches.of(new ArrayList<>(requirementIds))) {
            EntityCondition ofBatch = EntityCondition.makeCondition("requirementId", EntityOperator.IN, batch);
            // Only what a scenario line shows of a requirement, not the whole row.
            for (GenericValue requirement : EntityQuery.use(delegator).from("Requirement").select("requirementId",
                    "productId", "facilityId", "requiredByDate", "requirementTypeId", "quantity").where(ofBatch)
                    .queryList()) {
                requirements.put(requirement.getString("requirementId"), requirement);
            }
            for (GenericValue constraint : EntityQuery.use(delegator).from(MrpPegging.CONSTRAINT_ENTITY).where(ofBatch,
                    EntityCondition.makeCondition("isPrimary", "Y")).queryList()) {
                primaryByPeg.put(constraint.getString("requirementId") + "|" + constraint.getString("peggingSeqId"),
                        constraint.getString("constraintReasonEnumId"));
            }
        }
        // A component's peg names the same demand as the top-level requirement it was exploded from: its primary
        // constraint belongs to that requirement's demand, found by walking its parents up.
        Map<String, String> primaryByDemand = new HashMap<>();
        for (GenericValue row : rows) {
            String primary = primaryByPeg.get(row.getString("requirementId") + "|" + row.getString("peggingSeqId"));
            if (primary != null) {
                String fields = demandFields(row.getAllFields());
                primaryByDemand.putIfAbsent(fields + topOf(fields, row.getString("requirementId"), parentOf),
                        primary);
            }
        }
        List<Map<String, Object>> pegs = new ArrayList<>();
        for (GenericValue row : rows) {
            if (row.get("parentRequirementId") != null) {
                continue;
            }
            Map<String, Object> peg = new HashMap<>(row.getAllFields());
            GenericValue requirement = requirements.get(row.getString("requirementId"));
            if (requirement != null) {
                peg.put("productId", requirement.getString("productId"));
                peg.put("requiredByDate", requirement.getTimestamp("requiredByDate"));
                peg.put("requirementTypeId", requirement.getString("requirementTypeId"));
                peg.put("requirementQuantity", requirement.getBigDecimal("quantity"));
            }
            GenericValue transfer = TRANSFER_DEMAND.equals(row.getString("mrpEventTypeId"))
                    ? requirements.get(row.getString("fromRequirementId")) : null;
            if (transfer != null && transfer.get("requiredByDate") != null) {
                peg.put("demandFacilityId", transfer.getString("facilityId"));
                peg.put("demandDate", new Date(UtilDateTime.getDayStart(transfer.getTimestamp("requiredByDate"))
                        .getTime()));
            }
            peg.put("primaryConstraint", primaryByDemand.get(demandFields(row.getAllFields())
                    + row.getString("requirementId")));
            pegs.add(peg);
        }
        return pegs;
    }

    /** The top-level requirement a demand's requirement was exploded from, itself when it is one. */
    private static String topOf(String fields, String requirementId, Map<String, String> parentOf) {
        String top = requirementId;
        Set<String> seen = new HashSet<>();
        String parent = parentOf.get(fields + top);
        while (parent != null && seen.add(parent)) {
            top = parent;
            parent = parentOf.get(fields + top);
        }
        return top;
    }

    /** Per product and requirement type, each scenario's number and quantity of requirements, the baseline's first. */
    private static List<Map<String, Object>> productRows(String facilityId, String baselineId,
            Map<String, RunPlan> runs) {
        Map<String, Map<String, Map<String, Object>>> countsByScenario = new LinkedHashMap<>();
        Map<String, Map<String, Object>> productTypes = new TreeMap<>();
        runs.forEach((scenarioId, plan) -> countsByScenario.put(scenarioId, count(plan.pegs, productTypes)));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> productType : productTypes.entrySet()) {
            Map<String, Object> baseline = countsByScenario.get(baselineId).get(productType.getKey());
            for (Map.Entry<String, Map<String, Map<String, Object>>> scenario : countsByScenario.entrySet()) {
                Map<String, Object> counted = scenario.getValue().get(productType.getKey());
                boolean isBaseline = scenario.getKey().equals(baselineId);
                Map<String, Object> row = new HashMap<>(productType.getValue());
                row.put("facilityId", facilityId);
                row.put("scenarioId", scenario.getKey());
                row.put("requirementCount", counted == null ? 0L : counted.get("requirementCount"));
                row.put("quantity", counted == null ? BigDecimal.ZERO : counted.get("quantity"));
                row.put("firstRequiredBy", counted == null ? null : counted.get("firstRequiredBy"));
                row.put("lastRequiredBy", counted == null ? null : counted.get("lastRequiredBy"));
                row.put("isBaseline", isBaseline ? "Y" : "N");
                row.put("differs", isBaseline ? null : sameCount(counted, baseline) ? "N" : "Y");
                rows.add(row);
            }
        }
        return rows;
    }

    /** Whether two runs raised as many requirements of a product and type, as much, over the same days. */
    private static boolean sameCount(Map<String, Object> a, Map<String, Object> b) {
        long countA = a == null ? 0L : (Long) a.get("requirementCount");
        long countB = b == null ? 0L : (Long) b.get("requirementCount");
        BigDecimal quantityA = a == null ? BigDecimal.ZERO : (BigDecimal) a.get("quantity");
        BigDecimal quantityB = b == null ? BigDecimal.ZERO : (BigDecimal) b.get("quantity");
        return countA == countB && quantityA.compareTo(quantityB) == 0
                && sameDay(dateOf(a, "firstRequiredBy"), dateOf(b, "firstRequiredBy"))
                && sameDay(dateOf(a, "lastRequiredBy"), dateOf(b, "lastRequiredBy"));
    }

    private static Timestamp dateOf(Map<String, Object> counted, String field) {
        return counted == null ? null : (Timestamp) counted.get(field);
    }

    private static boolean sameDay(Timestamp a, Timestamp b) {
        return a == null || b == null ? a == b : UtilDateTime.getDayStart(a).equals(UtilDateTime.getDayStart(b));
    }

    /** One run's requirements counted per product and type, each requirement once; every key seen is noted. */
    private static Map<String, Map<String, Object>> count(List<Map<String, Object>> pegs,
            Map<String, Map<String, Object>> productTypes) {
        Map<String, Map<String, Object>> counts = new HashMap<>();
        Set<Object> seen = new HashSet<>();
        for (Map<String, Object> peg : pegs) {
            if (peg.get("requirementTypeId") == null || !seen.add(peg.get("requirementId"))) {
                continue;
            }
            String key = peg.get("productId") + " " + peg.get("requirementTypeId");
            productTypes.putIfAbsent(key, UtilMisc.toMap("productId", peg.get("productId"), "requirementTypeId",
                    peg.get("requirementTypeId")));
            Map<String, Object> counted = counts.computeIfAbsent(key, k -> new HashMap<>(UtilMisc.toMap(
                    "requirementCount", 0L, "quantity", BigDecimal.ZERO)));
            counted.put("requirementCount", (Long) counted.get("requirementCount") + 1);
            BigDecimal quantity = (BigDecimal) peg.get("requirementQuantity");
            if (quantity != null) {
                counted.put("quantity", ((BigDecimal) counted.get("quantity")).add(quantity));
            }
            // The span of the run's dates for the product, so a plan that moves them shows even at the same quantity.
            Timestamp requiredBy = (Timestamp) peg.get("requiredByDate");
            if (requiredBy != null) {
                Timestamp first = (Timestamp) counted.get("firstRequiredBy");
                Timestamp last = (Timestamp) counted.get("lastRequiredBy");
                if (first == null || requiredBy.before(first)) {
                    counted.put("firstRequiredBy", requiredBy);
                }
                if (last == null || requiredBy.after(last)) {
                    counted.put("lastRequiredBy", requiredBy);
                }
            }
        }
        return counts;
    }
}
