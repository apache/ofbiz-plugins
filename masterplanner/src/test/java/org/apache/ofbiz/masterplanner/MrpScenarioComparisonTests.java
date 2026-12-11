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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.apache.ofbiz.masterplanner.MrpScenarioComparison.RunPlan;
import org.junit.jupiter.api.Test;

/**
 * Comparing scenarios against a baseline (Scenario Planning): how many demands of each type each scenario planned and
 * how many are Late or Short, which demands and products differ, in which scenario, how a demand on several pegs is
 * summed up, and a group run compared with another Facility by Facility.
 */
public class MrpScenarioComparisonTests {

    private static final String FACILITY = "F";

    private static Map<String, Object> peg(String orderId, String late, String shorted, long unmet, long achievable,
            String constraint) {
        Map<String, Object> peg = new HashMap<>();
        peg.put("mrpEventTypeId", "SALES_ORDER_SHIP");
        peg.put("orderId", orderId);
        peg.put("shipGroupSeqId", "00001");
        peg.put("orderItemSeqId", "00001");
        peg.put("productId", "P");
        peg.put("isLate", late);
        peg.put("isShort", shorted);
        peg.put("unmetQuantity", BigDecimal.valueOf(unmet));
        peg.put("requiredByDate", new Timestamp(achievable));
        peg.put("primaryConstraint", constraint);
        return peg;
    }

    /** A peg that also names its requirement, for the per-product counts, required by day 1 of December. */
    private static Map<String, Object> peg(String orderId, String requirementId, long quantity) {
        return peg(orderId, requirementId, quantity, "2026-12-01 09:00:00");
    }

    private static Map<String, Object> peg(String orderId, String requirementId, long quantity, String requiredBy) {
        Map<String, Object> peg = peg(orderId, "N", "N", 0, Timestamp.valueOf(requiredBy).getTime(), null);
        peg.put("requirementId", requirementId);
        peg.put("requirementTypeId", "PRODUCT_REQUIREMENT");
        peg.put("requirementQuantity", BigDecimal.valueOf(quantity));
        return peg;
    }

    /** A peg of a transfer requirement the destination raised in this run, under the id that run gave it. */
    private static Map<String, Object> transfer(String fromRequirementId, String destination, String day, String late) {
        Map<String, Object> peg = peg(null, late, "N", 0, Timestamp.valueOf(day + " 10:00:00").getTime(), null);
        peg.put("mrpEventTypeId", "TRANSFER_REQ_REQ");
        peg.remove("orderId");
        peg.remove("shipGroupSeqId");
        peg.remove("orderItemSeqId");
        peg.put("fromRequirementId", fromRequirementId);
        peg.put("demandFacilityId", destination);
        peg.put("demandDate", Date.valueOf(day));
        return peg;
    }

    /** A peg of a product kept to its minimum stock, which names no demand but its product. */
    private static Map<String, Object> minimumStock(String productId, String late) {
        Map<String, Object> peg = peg(null, late, "N", 0, 1000, null);
        peg.put("mrpEventTypeId", "REQUIRED_MRP");
        peg.remove("orderId");
        peg.remove("shipGroupSeqId");
        peg.remove("orderItemSeqId");
        peg.put("productId", productId);
        return peg;
    }

    private static RunPlan plan(List<Map<String, Object>> pegs) {
        return new RunPlan(pegs, Map.of());
    }

    /** Scenarios of one run of the one Facility each, the baseline's pegs first, then each other's, by name. */
    private static Map<String, Object> against(List<Map<String, Object>> baseline, Object... scenariosAndPegs) {
        Map<String, Map<String, RunPlan>> scenarios = new LinkedHashMap<>();
        scenarios.put("BASE", Map.of(FACILITY, plan(baseline)));
        for (int i = 0; i < scenariosAndPegs.length; i += 2) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> pegs = (List<Map<String, Object>>) scenariosAndPegs[i + 1];
            scenarios.put((String) scenariosAndPegs[i], Map.of(FACILITY, plan(pegs)));
        }
        return MrpScenarioComparison.againstBaseline("BASE", scenarios);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> groups(Map<String, Object> comparison) {
        return (List<Map<String, Object>>) comparison.get("demands");
    }

    /** Every demand's rows, type after type. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> demands(Map<String, Object> comparison) {
        return groups(comparison).stream().flatMap(group -> ((List<Map<String, Object>>) group.get("details")).stream())
                .collect(Collectors.toList());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> summary(Map<String, Object> comparison, String facilityId,
            String demandTypeId) {
        return groups(comparison).stream().filter(group -> facilityId.equals(group.get("facilityId"))
                && Objects.equals(demandTypeId, group.get("demandTypeId")))
                .map(group -> (List<Map<String, Object>>) group.get("summary")).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> products(Map<String, Object> comparison) {
        return (List<Map<String, Object>>) comparison.get("products");
    }

    @Test
    public void eachDemandHasTheBaselineRowThenOneRowPerScenario() {
        List<Map<String, Object>> rows = demands(against(List.of(peg("SO1", "N", "N", 0, 1000, null)),
                "X", List.of(peg("SO1", "N", "N", 0, 1000, null)), "Y", List.of(peg("SO1", "N", "N", 0, 1000, null))));
        assertEquals(3, rows.size());
        assertEquals("BASE", rows.get(0).get("scenarioId"));
        assertEquals("Y", rows.get(0).get("isBaseline"));
        assertNull(rows.get(0).get("differs"), "the baseline differs from nothing");
        assertEquals("X", rows.get(1).get("scenarioId"));
        assertEquals("N", rows.get(1).get("differs"));
        assertEquals("Y", rows.get(2).get("scenarioId"));
        assertEquals("P", rows.get(2).get("productId"));
        assertEquals("SO1 00001 00001", rows.get(2).get("demand"));
    }

    @Test
    public void aLaterAchievableDateDiffersInThatScenarioOnly() {
        List<Map<String, Object>> rows = demands(against(List.of(peg("SO1", "N", "N", 0, 1000, null)),
                "X", List.of(peg("SO1", "Y", "N", 0, 5000, "MRP_CNST_CAPACITY")),
                "Y", List.of(peg("SO1", "N", "N", 0, 1000, null))));
        assertEquals("Y", rows.get(1).get("differs"));
        assertEquals("Y", rows.get(1).get("isLate"));
        assertEquals("MRP_CNST_CAPACITY", rows.get(1).get("primaryConstraint"));
        assertEquals("N", rows.get(2).get("differs"));
    }

    @Test
    public void aDemandAScenarioHasNoPegForDiffersThereWithNothingPlanned() {
        List<Map<String, Object>> rows = demands(against(
                List.of(peg("SO1", "N", "N", 0, 1000, null), peg("SO2", "N", "N", 0, 1000, null)),
                "X", List.of(peg("SO1", "N", "N", 0, 1000, null))));
        assertEquals(4, rows.size());
        Map<String, Object> so2 = rows.get(3);
        assertEquals("X", so2.get("scenarioId"));
        assertEquals("Y", so2.get("differs"));
        assertNull(so2.get("achievable"));
    }

    @Test
    public void aDemandOnlyAScenarioHasShowsAnEmptyBaselineRow() {
        List<Map<String, Object>> rows = demands(against(List.of(), "X", List.of(peg("SO1", "N", "N", 0, 1000,
                null))));
        assertEquals(2, rows.size());
        assertNull(rows.get(0).get("achievable"));
        assertEquals("Y", rows.get(1).get("differs"));
    }

    @Test
    public void aDemandOnSeveralPegsTakesTheLatestDateAndTheSumOfUnmet() {
        Map<String, Object> row = demands(against(List.of(peg("SO1", "N", "N", 0, 1000, null),
                peg("SO1", "Y", "Y", 4, 3000, "MRP_CNST_MATERIAL")))).get(0);
        assertEquals(new Timestamp(3000), row.get("achievable"));
        assertEquals("Y", row.get("isLate"));
        assertEquals("Y", row.get("isShort"));
        assertEquals(0, BigDecimal.valueOf(4).compareTo((BigDecimal) row.get("unmetQuantity")));
        assertEquals("MRP_CNST_MATERIAL", row.get("primaryConstraint"));
    }

    @Test
    public void achievableDatesCompareByDayNotByTheRunsClock() {
        long noon = Timestamp.valueOf("2026-12-10 12:00:00").getTime();
        long secondsLater = noon + 20_000L;
        long nextDay = noon + 24L * 3600L * 1000L;
        List<Map<String, Object>> rows = demands(against(List.of(peg("SO1", "Y", "N", 0, noon, null)),
                "X", List.of(peg("SO1", "Y", "N", 0, secondsLater, null)),
                "Y", List.of(peg("SO1", "Y", "N", 0, nextDay, null))));
        assertEquals("N", rows.get(1).get("differs"), "a run made seconds later dates a late demand seconds later");
        assertEquals(new Timestamp(secondsLater), rows.get(1).get("achievable"));
        assertEquals("Y", rows.get(2).get("differs"), "a day later is a difference");
    }

    @Test
    public void unmetQuantitiesCompareByValue() {
        Map<String, Object> scaled = peg("SO1", "Y", "Y", 0, 1000, null);
        scaled.put("unmetQuantity", new BigDecimal("4.000"));
        List<Map<String, Object>> rows = demands(against(List.of(peg("SO1", "Y", "Y", 4, 1000, null)),
                "X", List.of(scaled)));
        assertEquals("N", rows.get(1).get("differs"));
    }

    @Test
    public void aTransferIsTheSameDemandUnderEachRunsRequirement() {
        List<Map<String, Object>> rows = demands(against(List.of(transfer("21405", "STORE1", "2026-12-10", "Y")),
                "X", List.of(transfer("21457", "STORE1", "2026-12-10", "Y")),
                "Y", List.of(transfer("21460", "STORE1", "2026-12-11", "Y"))));
        assertEquals("STORE1 2026-12-10", rows.get(0).get("demand"));
        assertEquals("N", rows.get(1).get("differs"), "the same transfer under another id");
        assertEquals("Y", rows.get(2).get("differs"), "a transfer required a day later is another demand");
        assertNull(rows.get(2).get("achievable"));
        assertEquals("STORE1 2026-12-11", rows.get(3).get("demand"));
        assertEquals(6, rows.size());
    }

    @Test
    public void eachProductKeptToItsMinimumStockIsADemandOfItsOwn() {
        List<Map<String, Object>> rows = demands(against(List.of(minimumStock("A", "Y"), minimumStock("B", "N")),
                "X", List.of(minimumStock("A", "Y"), minimumStock("B", "N"))));
        assertEquals(4, rows.size());
        assertEquals("A", rows.get(0).get("productId"));
        assertEquals("B", rows.get(2).get("productId"));
        assertEquals("N", rows.get(3).get("differs"));
    }

    @Test
    public void eachTypeCountsWhatEachScenarioPlannedAndHowManyAreLateOrShort() {
        Map<String, Map<String, RunPlan>> scenarios = new LinkedHashMap<>();
        scenarios.put("BASE", Map.of(FACILITY, new RunPlan(List.of(peg("SO1", "Y", "N", 0, 1000, null),
                peg("SO2", "Y", "Y", 3, 1000, null), minimumStock("A", "N")),
                Map.of("SALES_ORDER_SHIP", 4L, "REQUIRED_MRP", 1L))));
        scenarios.put("X", Map.of(FACILITY, new RunPlan(List.of(peg("SO1", "Y", "N", 0, 1000, null)),
                Map.of("SALES_ORDER_SHIP", 4L, "REQUIRED_MRP", 1L))));
        Map<String, Object> comparison = MrpScenarioComparison.againstBaseline("BASE", scenarios);

        List<Map<String, Object>> orders = summary(comparison, FACILITY, "SALES_ORDER_SHIP");
        assertEquals(4L, orders.get(0).get("plannedCount"), "the demands served from stock count too");
        assertEquals(2L, orders.get(0).get("lateCount"));
        assertEquals(1L, orders.get(0).get("shortCount"));
        assertEquals(new BigDecimal("50.0"), orders.get(0).get("latePercent"));
        assertEquals(new BigDecimal("25.0"), orders.get(0).get("shortPercent"));
        assertEquals(1L, orders.get(1).get("lateCount"));
        assertEquals("Y", orders.get(1).get("differs"));
        List<Map<String, Object>> minimum = summary(comparison, FACILITY, "REQUIRED_MRP");
        assertEquals("N", minimum.get(1).get("differs"));
        assertNull(groups(comparison).get(0).get("demandTypeId"), "the totals come first");
        List<Map<String, Object>> total = summary(comparison, FACILITY, null);
        assertEquals(5L, total.get(0).get("plannedCount"));
        assertEquals(2L, total.get(0).get("lateCount"));
        assertEquals(new BigDecimal("40.0"), total.get(0).get("latePercent"));
        assertEquals(1L, total.get(1).get("lateCount"));
    }

    @Test
    public void aScenarioPlannedAtLeastWhatItPegged() {
        List<Map<String, Object>> orders = summary(against(List.of(peg("SO1", "N", "N", 0, 1000, null),
                peg("SO2", "N", "N", 0, 1000, null))), FACILITY, "SALES_ORDER_SHIP");
        assertEquals(2L, orders.get(0).get("plannedCount"));
    }

    @Test
    public void nothingPlannedHasNoPercentage() {
        Map<String, Map<String, RunPlan>> scenarios = new LinkedHashMap<>();
        scenarios.put("BASE", Map.of(FACILITY, new RunPlan(List.of(), Map.of("SALES_FORECAST", 2L))));
        scenarios.put("X", Map.of(FACILITY, plan(List.of())));
        List<Map<String, Object>> forecasts = summary(MrpScenarioComparison.againstBaseline("BASE", scenarios),
                FACILITY, "SALES_FORECAST");
        assertEquals(new BigDecimal("0.0"), forecasts.get(0).get("latePercent"));
        assertNull(forecasts.get(1).get("latePercent"));
        assertEquals("Y", forecasts.get(1).get("differs"));
    }

    @Test
    public void groupRunsCompareFacilityByFacility() {
        Map<String, Map<String, RunPlan>> scenarios = new LinkedHashMap<>();
        Map<String, RunPlan> baseline = new LinkedHashMap<>();
        baseline.put("STORE", plan(List.of(peg("SO1", "N", "N", 0, 1000, null))));
        baseline.put("PLANT", plan(List.of(transfer("21401", "STORE", "2026-12-10", "Y"))));
        scenarios.put("B1", baseline);
        Map<String, RunPlan> simulation = new LinkedHashMap<>();
        simulation.put("PLANT", plan(List.of(transfer("21453", "STORE", "2026-12-10", "Y"))));
        simulation.put("STORE", plan(List.of(peg("SO1", "Y", "N", 0, 5000, null))));
        scenarios.put("B2", simulation);
        Map<String, Object> comparison = MrpScenarioComparison.againstBaseline("B1", scenarios);

        assertEquals(List.of("STORE", "STORE", "PLANT", "PLANT"),
                groups(comparison).stream().map(group -> group.get("facilityId")).collect(Collectors.toList()),
                "the baseline's members lead, in its order");
        assertEquals("Y", summary(comparison, "STORE", "SALES_ORDER_SHIP").get(1).get("differs"));
        assertEquals("N", summary(comparison, "PLANT", "TRANSFER_REQ_REQ").get(1).get("differs"));
    }

    @Test
    public void productsAreCountedPerScenarioAgainstTheBaseline() {
        List<Map<String, Object>> rows = products(against(List.of(peg("SO1", "R1", 10), peg("SO2", "R2", 20)),
                "X", List.of(peg("SO1", "R3", 30), peg("SO2", "R3", 30)), "Y", List.of()));
        assertEquals(3, rows.size());
        assertEquals(FACILITY, rows.get(0).get("facilityId"));
        assertEquals(2L, rows.get(0).get("requirementCount"));
        assertEquals(0, BigDecimal.valueOf(30).compareTo((BigDecimal) rows.get(0).get("quantity")));
        assertEquals(1L, rows.get(1).get("requirementCount"), "one merged requirement");
        assertEquals("Y", rows.get(1).get("differs"), "same quantity, fewer requirements");
        assertEquals(0L, rows.get(2).get("requirementCount"));
        assertEquals("Y", rows.get(2).get("differs"));
    }

    @Test
    public void productsShowTheirFirstAndLastDateAndDifferWhenTheyMove() {
        List<Map<String, Object>> rows = products(against(
                List.of(peg("SO1", "R1", 10, "2026-12-01 09:00:00"), peg("SO2", "R2", 20, "2026-12-08 09:00:00")),
                "X", List.of(peg("SO1", "R3", 10, "2026-12-01 15:00:00"), peg("SO2", "R4", 20, "2026-12-08 15:00:00")),
                "Y", List.of(peg("SO1", "R5", 10, "2026-12-01 09:00:00"), peg("SO2", "R6", 20, "2026-12-15 09:00:00"))));
        assertEquals(Timestamp.valueOf("2026-12-01 09:00:00"), rows.get(0).get("firstRequiredBy"));
        assertEquals(Timestamp.valueOf("2026-12-08 09:00:00"), rows.get(0).get("lastRequiredBy"));
        assertEquals("N", rows.get(1).get("differs"), "the same days, other hours");
        assertEquals("Y", rows.get(2).get("differs"), "the same count and quantity, a week later");
    }
}
