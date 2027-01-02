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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.Binding;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.DemandPlan;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.PegShare;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.SupplyOrder;
import org.apache.ofbiz.masterplanner.MrpConstrainedService.Demand;
import org.apache.ofbiz.masterplanner.MrpPegging.PegRow;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpPegging}: which pegging rows a plan writes, how each names its demand and the level above,
 * where a demand's main constraint goes, and what a re-initialization clears on the rows that survive it.
 */
public class MrpPeggingTests {

    private static final String RUN = "MRP_RUN";
    private static final Timestamp DUE = Timestamp.valueOf("2026-11-02 08:30:00");
    private static final Timestamp NEED = Timestamp.valueOf("2026-10-30 08:30:00");
    private static final MrpConstraint DRILL_FULL = MrpConstraint.capacity("SUB", "DRILL", "DEFAULT");
    private static final MrpConstraint PRESS_FULL = MrpConstraint.capacity("SUB", "PRESS", "DEFAULT");
    private static final MrpConstraint RAW_LATE = MrpConstraint.leadTime("RAW", "SUPPLIER");

    private static Demand salesOrder() {
        return new Demand("FG", new BigDecimal("10"), DUE, "SALES_ORDER_SHIP", "SO1-00001",
                Demand.PRIORITY_SALES_ORDER).withPeggingIdentity(MrpPegging.salesOrderLine("SO1", "00001", "00001"));
    }

    private static SupplyOrder level(String productId, boolean made, PegShare... shares) {
        SupplyOrder so = made ? SupplyOrder.manufactured(productId, BigDecimal.TEN, NEED, false)
                : SupplyOrder.purchase(productId, BigDecimal.TEN, NEED, false);
        so.getPegShares().addAll(List.of(shares));
        return so;
    }

    private static PegShare share(int member, List<MrpConstraint> constraints, MrpConstraint primary) {
        return new PegShare(member, BigDecimal.TEN, null, false, NEED, constraints, primary);
    }

    /** FG made from SUB, made from RAW, bought: three levels of one plan. */
    private static DemandPlan plan(SupplyOrder... levels) {
        return new DemandPlan("FG", BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, false, false,
                new Binding(null, null), new LinkedList<>(List.of(levels)), new LinkedList<>(),
                UtilMisc.toMap("SUB", "FG", "RAW", "SUB"), null);
    }

    private static Map<String, String> requirements(String... productAndRequirement) {
        Map<String, String> byProduct = new HashMap<>();
        for (int i = 0; i < productAndRequirement.length; i += 2) {
            byProduct.put(productAndRequirement[i], productAndRequirement[i + 1]);
        }
        return byProduct;
    }

    private static List<Map<String, Object>> primaries(List<PegRow> rows) {
        return rows.stream().flatMap(row -> row.constraints().stream())
                .filter(c -> "Y".equals(c.get("isPrimary"))).collect(Collectors.toList());
    }

    @Test
    public void eachLevelThatRaisedARequirementGetsOnePegPerDemand() {
        DemandPlan plan = plan(level("FG", true, share(0, List.of(), null)),
                level("SUB", true, share(0, List.of(), null)), level("RAW", false, share(0, List.of(), null)));
        List<PegRow> rows = MrpPegging.rowsFor(plan, List.of(salesOrder()),
                requirements("FG", "R-FG", "SUB", "R-SUB", "RAW", "R-RAW"), RUN, 3L);

        assertEquals(3, rows.size());
        assertEquals(List.of("R-FG", "R-SUB", "R-RAW"),
                rows.stream().map(r -> r.fields().get("requirementId")).collect(Collectors.toList()));
        for (PegRow row : rows) {
            assertEquals("00001", row.fields().get("peggingSeqId"));
            assertEquals(RUN, row.fields().get("mrpId"));
            assertEquals(3L, row.fields().get("planningSequenceNum"));
        }
        assertNull(rows.get(0).fields().get("parentRequirementId"), "the demand's own product has no level above it");
        assertEquals("R-FG", rows.get(1).fields().get("parentRequirementId"));
        assertEquals("R-SUB", rows.get(2).fields().get("parentRequirementId"));
    }

    @Test
    public void severalDemandsOnOneRequirementAreNumberedWithinIt() {
        Demand other = new Demand("FG", BigDecimal.ONE, DUE, "SALES_ORDER_SHIP", "SO2-00001",
                Demand.PRIORITY_SALES_ORDER).withPeggingIdentity(MrpPegging.salesOrderLine("SO2", "00001", "00001"));
        DemandPlan plan = plan(level("FG", true, share(0, List.of(), null), share(1, List.of(), null)));
        List<PegRow> rows = MrpPegging.rowsFor(plan, List.of(salesOrder(), other), requirements("FG", "R-FG"), RUN, 1L);

        assertEquals(2, rows.size());
        assertEquals("00001", rows.get(0).fields().get("peggingSeqId"));
        assertEquals("SO1", rows.get(0).fields().get("orderId"));
        assertEquals("00002", rows.get(1).fields().get("peggingSeqId"));
        assertEquals("SO2", rows.get(1).fields().get("orderId"));
    }

    @Test
    public void eachDemandTypeIsNamedByItsOwnIdentity() {
        List<Demand> demands = List.of(
                salesOrder(),
                new Demand("FG", BigDecimal.ONE, DUE, "MANUF_ORDER_REQ", "WE1", Demand.PRIORITY_PRODUCTION_RUN)
                        .withPeggingIdentity(MrpPegging.productionRun("WE1")),
                new Demand("FG", BigDecimal.ONE, DUE, "INTERNAL_REQ_REQ", "REQ9",
                        Demand.PRIORITY_INTERNAL_REQUIREMENT).withPeggingIdentity(MrpPegging.fromRequirement("REQ9")),
                new Demand("FG", BigDecimal.ONE, DUE, "SALES_FORECAST", "D1", Demand.PRIORITY_FORECAST)
                        .withPeggingIdentity(MrpPegging.salesForecastLine("F1", "D1")),
                new Demand("FG", BigDecimal.ONE, DUE));
        List<Map<String, Object>> fields = new LinkedList<>();
        for (Demand demand : demands) {
            DemandPlan plan = plan(level("FG", true, share(0, List.of(), null)));
            fields.add(MrpPegging.rowsFor(plan, List.of(demand), requirements("FG", "R-FG"), RUN, 1L).get(0).fields());
        }

        assertEquals("SALES_ORDER_SHIP", fields.get(0).get("mrpEventTypeId"));
        assertEquals("SO1", fields.get(0).get("orderId"));
        assertEquals("00001", fields.get(0).get("shipGroupSeqId"), "a sales order item is planned per ship group");
        assertEquals("00001", fields.get(0).get("orderItemSeqId"));
        assertEquals("MANUF_ORDER_REQ", fields.get(1).get("mrpEventTypeId"));
        assertEquals("WE1", fields.get(1).get("workEffortId"));
        assertEquals("INTERNAL_REQ_REQ", fields.get(2).get("mrpEventTypeId"));
        assertEquals("REQ9", fields.get(2).get("fromRequirementId"));
        assertEquals("SALES_FORECAST", fields.get(3).get("mrpEventTypeId"));
        assertEquals("F1", fields.get(3).get("salesForecastId"));
        assertEquals("D1", fields.get(3).get("salesForecastDetailId"));
        assertEquals("REQUIRED_MRP", fields.get(4).get("mrpEventTypeId"));
        for (String identity : List.of("orderId", "workEffortId", "fromRequirementId", "salesForecastId")) {
            assertFalse(fields.get(4).containsKey(identity), "minimum stock needs no identity");
        }
    }

    @Test
    public void aLevelBelowOneNotStockedHereIsPeggedToTheNearestLevelAbove() {
        DemandPlan plan = plan(level("FG", true, share(0, List.of(), null)),
                level("SUB", true, share(0, List.of(), null)), level("RAW", false, share(0, List.of(), null)));
        List<PegRow> rows = MrpPegging.rowsFor(plan, List.of(salesOrder()), requirements("FG", "R-FG", "RAW", "R-RAW"),
                RUN, 1L);

        assertEquals(2, rows.size(), "SUB raised no requirement here, so it has no pegging");
        assertEquals("R-RAW", rows.get(1).fields().get("requirementId"));
        assertEquals("R-FG", rows.get(1).fields().get("parentRequirementId"));
    }

    @Test
    public void shortAndLateAreThisDemandsOwn() {
        SupplyOrder fg = level("FG", true, new PegShare(0, new BigDecimal("8"), new BigDecimal("3"), true, DUE,
                List.of(), null));
        SupplyOrder sub = level("SUB", true, new PegShare(0, new BigDecimal("8"), BigDecimal.ZERO, false, NEED,
                List.of(), null));
        List<PegRow> rows = MrpPegging.rowsFor(plan(fg, sub), List.of(salesOrder()),
                requirements("FG", "R-FG", "SUB", "R-SUB"), RUN, 1L);

        Map<String, Object> top = rows.get(0).fields();
        assertEquals("Y", top.get("isShort"));
        assertEquals(new BigDecimal("3"), top.get("unmetQuantity"));
        assertEquals("Y", top.get("isLate"));
        assertEquals(DUE, top.get("idealRequiredByDate"));
        assertEquals(new BigDecimal("8"), top.get("quantity"));
        Map<String, Object> below = rows.get(1).fields();
        assertEquals("N", below.get("isShort"));
        assertNull(below.get("unmetQuantity"), "no shortfall is recorded as no unmet quantity");
        assertEquals(NEED, below.get("idealRequiredByDate"));
    }

    @Test
    public void everyConstraintOfALevelIsRecordedOnItsOwnPeg() {
        DemandPlan plan = plan(level("FG", true, share(0, List.of(), null)),
                level("SUB", true, share(0, List.of(DRILL_FULL, PRESS_FULL), DRILL_FULL)),
                level("RAW", false, share(0, List.of(RAW_LATE), null)));
        List<PegRow> rows = MrpPegging.rowsFor(plan, List.of(salesOrder()),
                requirements("FG", "R-FG", "SUB", "R-SUB", "RAW", "R-RAW"), RUN, 1L);

        assertTrue(rows.get(0).constraints().isEmpty(), "a component's constraints are not repeated on the level above");
        List<Map<String, Object>> sub = rows.get(1).constraints();
        assertEquals(2, sub.size());
        assertEquals("DRILL", sub.get(0).get("constraintFixedAssetId"));
        assertEquals("PRESS", sub.get(1).get("constraintFixedAssetId"));
        assertEquals(List.of("00001", "00002"),
                sub.stream().map(c -> c.get("constraintSeqId")).collect(Collectors.toList()));
        assertEquals("R-SUB", sub.get(1).get("requirementId"));
        assertEquals(MrpConstraint.LEAD_TIME, rows.get(2).constraints().get(0).get("constraintReasonEnumId"));
        assertEquals("SUPPLIER", rows.get(2).constraints().get(0).get("constraintCalendarId"));
    }

    @Test
    public void exactlyOneConstraintOfADemandIsPrimaryAndComesFirst() {
        DemandPlan plan = plan(level("FG", true, share(0, List.of(), null)),
                level("SUB", true, share(0, List.of(DRILL_FULL, PRESS_FULL), PRESS_FULL)),
                level("RAW", false, share(0, List.of(RAW_LATE), null)));
        List<PegRow> rows = MrpPegging.rowsFor(plan, List.of(salesOrder()),
                requirements("FG", "R-FG", "SUB", "R-SUB", "RAW", "R-RAW"), RUN, 1L);

        List<Map<String, Object>> primaries = primaries(rows);
        assertEquals(1, primaries.size());
        assertEquals("R-SUB",
                primaries.get(0).get("requirementId"),
                "the main constraint sits on the lower level it was met at");
        assertEquals("PRESS", rows.get(1).constraints().get(0).get("constraintFixedAssetId"));
        assertEquals("00001", rows.get(1).constraints().get(0).get("constraintSeqId"));
        assertEquals("N", rows.get(1).constraints().get(1).get("isPrimary"));
    }

    @Test
    public void aMainConstraintMetAtALevelNotStockedHereGoesToTheLevelAbove() {
        DemandPlan plan = plan(level("FG", true, share(0, List.of(DRILL_FULL), null)),
                level("SUB", true, share(0, List.of(PRESS_FULL), PRESS_FULL)));
        List<PegRow> rows = MrpPegging.rowsFor(plan, List.of(salesOrder()), requirements("FG", "R-FG"), RUN, 1L);

        List<Map<String, Object>> primaries = primaries(rows);
        assertEquals(1, primaries.size());
        assertEquals("R-FG", primaries.get(0).get("requirementId"));
        assertEquals("PRESS", rows.get(0).constraints().get(0).get("constraintFixedAssetId"));
        assertEquals("00001", rows.get(0).constraints().get(0).get("constraintSeqId"));
        assertEquals("00002", rows.get(0).constraints().get(1).get("constraintSeqId"));
    }

    @Test
    public void aDemandNothingHeldBackHasNoPrimary() {
        DemandPlan plan = plan(level("FG", true, share(0, List.of(), null)));
        assertTrue(primaries(MrpPegging.rowsFor(plan, List.of(salesOrder()), requirements("FG", "R-FG"), RUN, 1L))
                .isEmpty());
    }

    @Test
    public void aSurvivingPegLosesOnlyItsReferenceToADeletedParent() {
        Map<String, Object> approvedComponent = UtilMisc.toMap("requirementId", "R-APPROVED",
                "parentRequirementId", "R-GONE", "fromRequirementId", "R-KEPT");
        assertEquals(List.of("parentRequirementId"),
                MrpPegging.referencesToClear(approvedComponent, Set.of("R-GONE")));
    }

    @Test
    public void anotherFacilitysPegPlannedFromADeletedTransferLosesThatReference() {
        Map<String, Object> sourcePeg = UtilMisc.toMap("requirementId", "R-AT-SOURCE",
                "fromRequirementId", "R-TRANSFER-AT-DESTINATION");
        assertEquals(List.of("fromRequirementId"),
                MrpPegging.referencesToClear(sourcePeg, Set.of("R-TRANSFER-AT-DESTINATION")));
    }

    @Test
    public void aPegOfADeletedRequirementIsDeletedNotCleared() {
        Map<String, Object> peg = UtilMisc.toMap("requirementId", "R-GONE", "parentRequirementId", "R-ALSO-GONE");
        assertTrue(MrpPegging.referencesToClear(peg, Set.of("R-GONE", "R-ALSO-GONE")).isEmpty());
    }

    @Test
    public void aPegPointingAtNothingDeletedIsLeftAlone() {
        Map<String, Object> peg = UtilMisc.toMap("requirementId", "R-KEPT", "parentRequirementId", "R-KEPT-TOO");
        assertTrue(MrpPegging.referencesToClear(peg, Set.of("R-GONE")).isEmpty());
    }

    @Test
    public void aComponentsMaterialAndLeadTimeStayOnItsOwnPeg() {
        MrpConstraint rawShort = MrpConstraint.material("RAW");
        DemandPlan plan = plan(level("FG", true, share(0, List.of(), null)),
                level("SUB", true, share(0, List.of(), null)),
                level("RAW", false, share(0, List.of(rawShort), rawShort)));
        List<PegRow> rows = MrpPegging.rowsFor(plan, List.of(salesOrder()),
                requirements("FG", "R-FG", "SUB", "R-SUB", "RAW", "R-RAW"), RUN, 1L);

        assertTrue(rows.get(0).constraints().isEmpty());
        assertTrue(rows.get(1).constraints().isEmpty(), "the level the component limited does not repeat it");
        assertEquals("R-RAW", rows.get(2).constraints().get(0).get("requirementId"));
        assertEquals("Y", rows.get(2).constraints().get(0).get("isPrimary"));
    }

    @Test
    public void aComponentNotStockedHereHasItsConstraintsOnTheNearestStockedLevelAbove() {
        MrpConstraint rawShort = MrpConstraint.material("RAW");
        DemandPlan plan = plan(level("FG", true, share(0, List.of(), null)),
                level("SUB", true, share(0, List.of(DRILL_FULL), null)),
                level("RAW", false, share(0, List.of(rawShort, RAW_LATE), rawShort)));
        List<PegRow> rows = MrpPegging.rowsFor(plan, List.of(salesOrder()), requirements("FG", "R-FG", "SUB", "R-SUB"),
                RUN, 1L);

        assertEquals(2, rows.size());
        List<Map<String, Object>> sub = rows.get(1).constraints();
        assertEquals(3, sub.size());
        assertEquals(MrpConstraint.MATERIAL, sub.get(0).get("constraintReasonEnumId"), "the main constraint comes first");
        assertEquals("RAW", sub.get(0).get("constraintProductId"), "still naming the component");
        assertEquals("Y", sub.get(0).get("isPrimary"));
        assertEquals("DRILL", sub.get(1).get("constraintFixedAssetId"));
        assertEquals(MrpConstraint.LEAD_TIME, sub.get(2).get("constraintReasonEnumId"));
        assertEquals("RAW", sub.get(2).get("constraintProductId"));
        assertEquals(List.of("00001", "00002", "00003"),
                sub.stream().map(c -> c.get("constraintSeqId")).collect(Collectors.toList()));
        assertEquals(1, primaries(rows).size());
    }

    private static Map<String, Object> peg(String requirementId, String mrpEventTypeId, String fromRequirementId) {
        Map<String, Object> row = new HashMap<>();
        row.put("requirementId", requirementId);
        row.put("mrpEventTypeId", mrpEventTypeId);
        row.put("fromRequirementId", fromRequirementId);
        return row;
    }

    /** A transfer pegged to a store's order serves a sales order there; one pegged to its replenishment, minimum stock. */
    @Test
    public void aTransferRequirementServesTheDemandTypesOfItsPegging() {
        Map<String, Set<String>> origins = MrpPegging.originTypesByRequirement(List.of(
                peg("R1", "SALES_ORDER_SHIP", null), peg("R2", "REQUIRED_MRP", null)), more -> {
                    throw new AssertionError("nothing further to read: " + more);
                });
        assertEquals(Set.of("SALES_ORDER_SHIP"), origins.get("R1"));
        assertEquals(Set.of("REQUIRED_MRP"), origins.get("R2"));
    }

    /** A residual passed on from a store to a DC and on to the plant is followed back, one read per hop. */
    @Test
    public void aChainOfTransfersIsFollowedToTheDemandItServes() {
        Map<String, List<Map<String, Object>>> further = Map.of(
                "DC1", List.of(peg("DC1", "TRANSFER_REQ_REQ", "ST1")),
                "ST1", List.of(peg("ST1", "SALES_ORDER_SHIP", null)));
        List<Set<String>> reads = new LinkedList<>();
        Map<String, Set<String>> origins = MrpPegging.originTypesByRequirement(
                List.of(peg("PL1", "TRANSFER_REQ_REQ", "DC1")), ids -> {
                    reads.add(Set.copyOf(ids));
                    return ids.stream().flatMap(id -> further.getOrDefault(id, List.of()).stream())
                            .collect(Collectors.toList());
                });
        assertEquals(Set.of("SALES_ORDER_SHIP"), origins.get("PL1"));
        assertEquals(List.of(Set.of("DC1"), Set.of("ST1")), reads);
    }

    /** A chain that comes back to a requirement already seen ends there, with no origin from it. */
    @Test
    public void aLoopInTheChainEndsTheWalkWithNoOrigin() {
        Map<String, List<Map<String, Object>>> further = Map.of(
                "DC1", List.of(peg("DC1", "TRANSFER_REQ_REQ", "PL1")));
        Map<String, Set<String>> origins = MrpPegging.originTypesByRequirement(
                List.of(peg("PL1", "TRANSFER_REQ_REQ", "DC1")), ids -> ids.stream()
                        .flatMap(id -> further.getOrDefault(id, List.of()).stream()).collect(Collectors.toList()));
        assertNull(origins.get("PL1"));
    }

    /** An aggregated transfer serving an order and a replenishment serves both types. */
    @Test
    public void anAggregatedTransferServesEveryTypeItIsPeggedTo() {
        Map<String, Set<String>> origins = MrpPegging.originTypesByRequirement(List.of(
                peg("R3", "REQUIRED_MRP", null), peg("R3", "SALES_ORDER_SHIP", null), peg("R3", "SALES_ORDER_SHIP",
                        null)), more -> List.of());
        assertEquals(Set.of("REQUIRED_MRP", "SALES_ORDER_SHIP"), origins.get("R3"));
    }

    /** A transfer row naming no requirement it was passed on from, and a transfer with no pegging, have no origin. */
    @Test
    public void aTransferWithNothingToFollowHasNoOrigin() {
        Map<String, Set<String>> origins = MrpPegging.originTypesByRequirement(
                List.of(peg("R4", "TRANSFER_REQ_REQ", null)), more -> List.of());
        assertTrue(origins.isEmpty());
    }

    /** A pegging row as a plan makes it, with the requirement id and number it was given. */
    private static Map<String, Object> pegRow(String requirementId, String seq) {
        return new HashMap<>(UtilMisc.toMap("requirementId", requirementId, "peggingSeqId", seq));
    }

    /** A constraint row of the pegging row before it. */
    private static Map<String, Object> constraintRow(String requirementId, String seq) {
        return new HashMap<>(UtilMisc.toMap("requirementId", requirementId, "peggingSeqId", seq,
                "constraintSeqId", "00001"));
    }

    /**
     * OFBIZ-13832: the rows two plans made for one merged requirement, each numbered from 1, are put on the
     * requirement written for it and numbered again, each constraint row with its pegging row; the rows of a merged
     * requirement that could not be written are dropped, and every other row is left as it is.
     */
    @Test
    public void mergedRequirementRowsArePutOnTheRequirementWritten() {
        List<Map<String, Object>> rows = new LinkedList<>(List.of(pegRow("~1", "00001"), constraintRow("~1", "00001"),
                pegRow("REQ_MADE", "00001"), pegRow("~1", "00001"), constraintRow("~1", "00001"),
                pegRow("~2", "00001")));
        Map<String, String> written = new HashMap<>();
        written.put("~1", "REQ_WHEEL");
        written.put("~2", null);
        MrpPegging.placeOnRequirements(rows, written);
        assertEquals("REQ_WHEEL/00001,REQ_WHEEL/00001/00001,REQ_MADE/00001,REQ_WHEEL/00002,REQ_WHEEL/00002/00001",
                rows.stream().map(row -> row.get("requirementId") + "/" + row.get("peggingSeqId")
                        + (row.containsKey("constraintSeqId") ? "/" + row.get("constraintSeqId") : ""))
                        .collect(Collectors.joining(",")));
    }
}
