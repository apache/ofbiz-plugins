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
package org.apache.ofbiz.masterplanner.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.masterplanner.MrpCapacityBuilder;
import org.apache.ofbiz.masterplanner.MrpCapacityContext;
import org.apache.ofbiz.masterplanner.MrpCapacityLedger;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner;
import org.apache.ofbiz.masterplanner.MrpMaterialLedger;
import org.apache.ofbiz.masterplanner.MrpYieldRows;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.service.eca.ServiceEcaAction;
import org.apache.ofbiz.service.eca.ServiceEcaRule;
import org.apache.ofbiz.service.eca.ServiceEcaUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * Planned yield on routings and their operations, as PROD_YIELD rows for a product: checked when saved, copied onto a new Production Run, and planned
 * with by both MRP engines. Built on the transfer fixture, so every row is MRPXF_ prefixed and removed afterwards,
 * and no demo row is touched.
 */
@JunitJupiterTest
public class MrpPlannedYieldTests extends MrpTransferFixture {

    private static final String ROUTING = PREFIX + "YLD_ROUTING";
    private static final String PRESS = PREFIX + "YLD_PRESS";
    private static final String FINISH = PREFIX + "YLD_FINISH";
    private static final String RUN = PREFIX + "YLD_RUN";
    private static final String DECK_FAMILY = PREFIX + "YLD_DECK_V";
    private static final String CAL = PREFIX + "YLD_CAL";
    private static final String PRESS_MACHINE = PREFIX + "YLD_M1";
    private static final String FINISH_MACHINE = PREFIX + "YLD_M2";
    private static final String BOARD = PREFIX + "YLD_BOARD";
    private static final String BOARD_ROUTING = PREFIX + "YLD_BRD_RTG";
    private static final String ASSEMBLE = PREFIX + "YLD_ASSEMBLE";
    private static final String ASSEMBLE_MACHINE = PREFIX + "YLD_M3";
    private static final String RULE = PREFIX + "YLD_RULE";
    private static final String UNCONSTRAINED = "MRP_UNCONSTRAINED";
    private static final long MINUTE = 60000L;
    private static final String[] EVERY_DAY = {"monday", "tuesday", "wednesday", "thursday", "friday", "saturday",
        "sunday"};

    // ---- the fixture ---------------------------------------------------------------------------------------

    /**
     * A routing for the deck with a press and a finishing operation, each yield for the deck given as a decimal or
     * null, in effect from yesterday. Each
     * operation runs on its own machine, working eight hours every day, at a minute a deck with no setup, so the
     * minutes booked on a machine are the decks it works.
     */
    private void routing(BigDecimal routingYield, BigDecimal pressYield, BigDecimal finishYield)
            throws GenericEntityException {
        Map<String, Object> week = UtilMisc.toMap("calendarWeekId", CAL, "description", CAL);
        for (String day : EVERY_DAY) {
            week.put(day + "StartTime", Time.valueOf("08:30:00"));
            week.put(day + "Capacity", (double) (8L * 60L * MINUTE));
        }
        untrackedDelegator().create("TechDataCalendarWeek", week);
        create("TechDataCalendar", "calendarId", CAL, "calendarWeekId", CAL, "description", CAL);
        for (String machine : new String[] {PRESS_MACHINE, FINISH_MACHINE}) {
            create("FixedAsset", "fixedAssetId", machine, "fixedAssetTypeId", "EQUIPMENT", "fixedAssetName", machine,
                    "calendarId", CAL, "locatedAtFacilityId", PLANT);
        }
        create("WorkEffort", "workEffortId", ROUTING, "workEffortTypeId", "ROUTING", "currentStatusId", "ROU_ACTIVE",
                "workEffortName", ROUTING, "quantityToProduce", BigDecimal.ONE);
        create("WorkEffort", "workEffortId", PRESS, "workEffortTypeId", "ROU_TASK", "currentStatusId", "ROU_ACTIVE",
                "workEffortPurposeTypeId", "ROU_ASSEMBLING", "workEffortName", PRESS,
                "fixedAssetId", PRESS_MACHINE, "estimatedSetupMillis", 0d, "estimatedMilliSeconds", (double) MINUTE);
        create("WorkEffort", "workEffortId", FINISH, "workEffortTypeId", "ROU_TASK", "currentStatusId", "ROU_ACTIVE",
                "workEffortPurposeTypeId", "ROU_ASSEMBLING", "workEffortName", FINISH,
                "fixedAssetId", FINISH_MACHINE, "estimatedSetupMillis", 0d, "estimatedMilliSeconds", (double) MINUTE);
        create("WorkEffortAssoc", "workEffortIdFrom", ROUTING, "workEffortIdTo", PRESS,
                "workEffortAssocTypeId", "ROUTING_COMPONENT", "sequenceNum", 10L, "fromDate", days(-1));
        create("WorkEffortAssoc", "workEffortIdFrom", ROUTING, "workEffortIdTo", FINISH,
                "workEffortAssocTypeId", "ROUTING_COMPONENT", "sequenceNum", 20L, "fromDate", days(-1));
        create("WorkEffortGoodStandard", "workEffortId", ROUTING, "productId", DECK,
                "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE", "statusId", "WEGS_CREATED", "fromDate", days(-1));
        yieldRow(ROUTING, DECK, routingYield, days(-1), null);
        yieldRow(PRESS, DECK, pressYield, days(-1), null);
        yieldRow(FINISH, DECK, finishYield, days(-1), null);
    }

    /** A PROD_YIELD row, written as data; nothing when the value is null. */
    private void yieldRow(String workEffortId, String productId, BigDecimal value, Timestamp from, Timestamp thru)
            throws GenericEntityException {
        if (value != null) {
            create("WorkEffortGoodStandard", "workEffortId", workEffortId, "productId", productId,
                    "workEffortGoodStdTypeId", MrpYieldRows.PROD_YIELD, "fromDate", from, "thruDate", thru,
                    "estimatedQuantity", value.doubleValue());
        }
    }

    /**
     * A Production Run of the deck as createProductionRun leaves it: a header, one task per operation and the
     * WORK_EFF_TEMPLATE link from each operation to its task. Written as data so its ids carry the fixture's prefix.
     */
    private void newRun(BigDecimal headerYield) throws GenericEntityException {
        create("WorkEffort", "workEffortId", RUN, "workEffortTypeId", "PROD_ORDER_HEADER",
                "currentStatusId", "PRUN_CREATED", "facilityId", PLANT, "quantityToProduce", new BigDecimal("108"),
                "estimatedStartDate", now());
        yieldRow(RUN, DECK, headerYield, days(-1), null);
        create("WorkEffortGoodStandard", "workEffortId", RUN, "productId", DECK,
                "workEffortGoodStdTypeId", "PRUN_PROD_DELIV", "statusId", "WEGS_CREATED", "fromDate", days(-1));
        String[] operations = {PRESS, FINISH};
        for (int i = 0; i < operations.length; i++) {
            String taskId = RUN + "_" + (i + 1);
            create("WorkEffort", "workEffortId", taskId, "workEffortTypeId", "PROD_ORDER_TASK",
                    "workEffortParentId", RUN, "currentStatusId", "PRUN_CREATED", "facilityId", PLANT,
                    "priority", (long) (i + 1), "estimatedStartDate", now());
            create("WorkEffortAssoc", "workEffortIdFrom", operations[i], "workEffortIdTo", taskId,
                    "workEffortAssocTypeId", "WORK_EFF_TEMPLATE", "fromDate", days(-1));
        }
    }

    /**
     * A running run of 108 decks at the plant, its press and finishing tasks on their machines at a minute a deck,
     * with the yields given copied onto it for the deck; the press has declared 100 good and 5 rejected.
     */
    private void runningRun(BigDecimal headerYield, BigDecimal pressYield, BigDecimal finishYield)
            throws GenericEntityException {
        routing(null, null, null);
        stock(PLANT, DECK, 0, 0, 0);
        rule(RULE, PLANTS, 1);
        create("WorkEffort", "workEffortId", RUN, "workEffortTypeId", "PROD_ORDER_HEADER",
                "currentStatusId", "PRUN_RUNNING", "facilityId", PLANT, "quantityToProduce", new BigDecimal("108"),
                "quantityProduced", BigDecimal.ZERO, "estimatedStartDate", now(), "actualStartDate", now(),
                "estimatedCompletionDate", days(3));
        create("WorkEffortGoodStandard", "workEffortId", RUN, "productId", DECK,
                "workEffortGoodStdTypeId", "PRUN_PROD_DELIV", "statusId", "WEGS_CREATED", "fromDate", days(-1),
                "estimatedQuantity", 108d);
        String[] machines = {PRESS_MACHINE, FINISH_MACHINE};
        for (int i = 0; i < machines.length; i++) {
            create("WorkEffort", "workEffortId", RUN + "_" + (i + 1), "workEffortTypeId", "PROD_ORDER_TASK",
                    "workEffortParentId", RUN, "currentStatusId", i == 0 ? "PRUN_RUNNING" : "PRUN_CREATED",
                    "facilityId", PLANT, "fixedAssetId", machines[i], "priority", (long) (i + 1),
                    "estimatedStartDate", now(), "estimatedSetupMillis", 0d, "estimatedMilliSeconds", (double) MINUTE);
        }
        untrackedDelegator().storeByCondition("WorkEffort", UtilMisc.toMap("quantityProduced", new BigDecimal("100"),
                "quantityRejected", new BigDecimal("5")), EntityCondition.makeCondition("workEffortId", RUN + "_1"));
        yieldRow(RUN, DECK, headerYield, days(-1), null);
        yieldRow(RUN + "_1", DECK, pressYield, days(-1), null);
        yieldRow(RUN + "_2", DECK, finishYield, days(-1), null);
    }

    /** The decks each unfinished task of the running run is booked for, as the Constrained run reads it. */
    private List<Double> bookedOnTheRun() {
        MrpCapacityBuilder builder = new MrpCapacityBuilder(delegator(),
                new MrpCapacityLedger(now().getTime(), HORIZON_DAYS), now(), HORIZON_DAYS, PLANT);
        List<Double> decks = new ArrayList<>();
        for (MrpCapacityBuilder.CommittedRun run : builder.readOpenRuns(PLANT)) {
            if (RUN.equals(run.getWorkEffortId())) {
                for (MrpCapacityBuilder.CommittedTask task : run.getTasks()) {
                    decks.add(task.getWorkMillis() / (double) MINUTE);
                }
            }
        }
        return decks;
    }

    /** The running run's one expected receipt of decks. */
    private double expectedFromTheRun() throws GenericEntityException {
        List<GenericValue> receipts = EntityQuery.use(delegator()).from("MrpEvent")
                .where("productId", DECK, "mrpEventTypeId", "MANUF_ORDER_RECP").queryList();
        assertEquals(1, receipts.size(), "one receipt from the run");
        return receipts.get(0).getDouble("quantity");
    }

    /** The deck as a variant of a product family, whose yields the deck has none of its own of. */
    private void deckInAFamily() throws GenericEntityException {
        product(DECK_FAMILY, "FINISHED_GOOD", null);
        create("ProductAssoc", "productId", DECK_FAMILY, "productIdTo", DECK, "productAssocTypeId", "PRODUCT_VARIANT",
                "fromDate", days(-1));
    }

    /**
     * The same need of 100 decks for the Unconstrained run, which counts only the reserved part of a sales order:
     * the deck's minimum stock of 100, with none on hand.
     */
    private void minimumStockOfAHundred() throws GenericEntityException {
        stock(PLANT, DECK, 0, 100, 0);
        stock(PLANT, VENEER, 0, 0, 0);
        untrackedDelegator().storeByCondition("ProductAssoc", UtilMisc.toMap("scrapFactor", new BigDecimal("5")),
                EntityCondition.makeCondition(UtilMisc.toMap("productId", DECK, "productIdTo", VENEER)));
        rule(RULE, PLANTS, 1);
    }

    /**
     * A sales order of 100 decks due in ten days at the plant, with no stock of the deck or its veneer. The veneer
     * is two a deck with a scrap factor of 5, so 2.1 a deck started.
     */
    private void demandForAHundred() throws GenericEntityException {
        stock(PLANT, DECK, 0, 0, 0);
        stock(PLANT, VENEER, 0, 0, 0);
        untrackedDelegator().storeByCondition("ProductAssoc", UtilMisc.toMap("scrapFactor", new BigDecimal("5")),
                EntityCondition.makeCondition(UtilMisc.toMap("productId", DECK, "productIdTo", VENEER)));
        rule(RULE, PLANTS, 1);
        salesOrder(PLANT, DECK, 100, 10);
    }

    private GenericValue deckRequirement() throws GenericEntityException {
        List<GenericValue> rows = proposedRows(PLANT, "INTERNAL_REQUIREMENT");
        assertEquals(1, rows.size(), "one production requirement");
        return rows.get(0);
    }

    /** The decks the requirement booked on a machine: its booked minutes, at a minute a deck. */
    private double decksBookedOn(GenericValue requirement, String machine) throws GenericEntityException {
        double millis = 0d;
        for (GenericValue row : EntityQuery.use(delegator()).from("RequirementFixedAsset")
                .where("requirementId", requirement.getString("requirementId"), "fixedAssetId", machine).queryList()) {
            millis += row.getDouble("estimatedMilliSeconds");
        }
        return millis / MINUTE;
    }

    /** The Unconstrained run's proposed requirement of a type at the plant. */
    private GenericValue unconstrainedRequirement(String typeId) throws GenericEntityException {
        List<GenericValue> rows = EntityQuery.use(delegator()).from("Requirement").where("facilityId", PLANT,
                "requirementTypeId", typeId, "statusId", "REQ_PROPOSED", "mrpModeEnumId", UNCONSTRAINED).queryList();
        assertEquals(1, rows.size(), "one Unconstrained " + typeId);
        return rows.get(0);
    }

    private BigDecimal veneerBought() throws GenericEntityException {
        List<GenericValue> rows = proposedRows(PLANT, "PRODUCT_REQUIREMENT");
        assertEquals(1, rows.size(), "one purchase requirement");
        return rows.get(0).getBigDecimal("quantity");
    }

    private BigDecimal peggedToTheOrder(GenericValue requirement) throws GenericEntityException {
        BigDecimal total = BigDecimal.ZERO;
        for (GenericValue peg : EntityQuery.use(delegator()).from("RequirementPegging")
                .where("requirementId", requirement.getString("requirementId")).queryList()) {
            if (peg.get("orderId") != null) {
                total = total.add(peg.getBigDecimal("quantity"));
            }
        }
        return total;
    }

    private static void assertClose(String what, double expected, double actual) {
        assertEquals(expected, actual, 0.05, what + ": " + actual);
    }

    /** The deck's PROD_YIELD on a work effort, or null when it has none. */
    private BigDecimal yieldOf(String workEffortId) throws GenericEntityException {
        GenericValue row = EntityQuery.use(delegator()).from("WorkEffortGoodStandard").where("workEffortId", workEffortId,
                "productId", DECK, "workEffortGoodStdTypeId", MrpYieldRows.PROD_YIELD).queryFirst();
        return row == null ? null : MrpYieldRows.valueOf(row);
    }

    private static void assertYield(String what, String expected, BigDecimal actual) {
        if (expected == null) {
            assertNull(actual, what + ": " + actual);
            return;
        }
        assertNotNull(actual, what + ": not set");
        assertEquals(0, new BigDecimal(expected).compareTo(actual), what + ": " + actual);
    }

    private Map<String, Object> copy() throws Exception {
        return getDispatcher().runSync("copyProductionRunYields",
                UtilMisc.toMap("productionRunId", RUN, "userLogin", userLogin()));
    }

    // ---- the cases -----------------------------------------------------------------------------------------

    /**
     * YLD-6: a new run gets the deck's yield on the routing as a row on its header, and its yield on each operation
     * as a row on the task made from it; the finishing operation has none, so its task has none.
     */
    @Test
    @Order(1)
    public void testANewRunCopiesTheYieldsOfItsRoutingAndOperations() throws Exception {
        routing(new BigDecimal("0.93"), new BigDecimal("0.95"), null);
        newRun(null);
        Map<String, Object> result = copy();
        assertTrue(ServiceUtil.isSuccess(result), ServiceUtil.getErrorMessage(result));
        assertYield("the header", "0.93", yieldOf(RUN));
        assertYield("the press task", "0.95", yieldOf(RUN + "_1"));
        assertYield("the finishing task", null, yieldOf(RUN + "_2"));
    }

    /** YLD-6b: a yield row already on the run is kept, so a run never takes a later change to its routing. */
    @Test
    @Order(2)
    public void testAYieldAlreadyOnTheRunIsKept() throws Exception {
        routing(new BigDecimal("0.93"), null, null);
        newRun(new BigDecimal("0.9"));
        copy();
        assertYield("the header", "0.9", yieldOf(RUN));
    }

    /** YLD-6c: the copy runs whenever createProductionRun creates a run. */
    @Test
    @Order(3)
    public void testTheCopyRunsWhenAProductionRunIsCreated() {
        Map<String, List<ServiceEcaRule>> events = ServiceEcaUtil.getServiceEventMap("createProductionRun");
        assertNotNull(events, "SECAs on createProductionRun");
        boolean found = false;
        for (ServiceEcaRule rule : events.getOrDefault("return", List.of())) {
            for (ServiceEcaAction action : rule.getEcaActionList()) {
                found |= "copyProductionRunYields".equals(action.getServiceName());
            }
        }
        assertTrue(found, "copyProductionRunYields runs on the return of createProductionRun");
    }

    /**
     * YLD-7a: a PROD_YIELD row with a yield above 1, such as 98 typed for 98%, of 0, or with none is refused when
     * saved; 0.98 is saved, and changing it to 98 is refused too.
     */
    @Test
    @Order(4)
    public void testAYieldOutsideZeroToOneIsRefusedOnSave() throws Exception {
        routing(null, null, null);
        for (Double bad : new Double[] {98d, 0d, null}) {
            Map<String, Object> result = getDispatcher().runSync("createWorkEffortGoodStandard", UtilMisc.toMap(
                    "workEffortId", PRESS, "productId", DECK, "workEffortGoodStdTypeId", MrpYieldRows.PROD_YIELD,
                    "fromDate", days(-1), "estimatedQuantity", bad, "userLogin", userLogin()));
            assertTrue(ServiceUtil.isError(result), "a yield of " + bad + " is refused");
        }
        assertYield("the press after the refused saves", null, yieldOf(PRESS));
        Map<String, Object> result = getDispatcher().runSync("createWorkEffortGoodStandard", UtilMisc.toMap(
                "workEffortId", PRESS, "productId", DECK, "workEffortGoodStdTypeId", MrpYieldRows.PROD_YIELD,
                "fromDate", days(-1), "estimatedQuantity", 0.98d, "userLogin", userLogin()));
        assertTrue(ServiceUtil.isSuccess(result), ServiceUtil.getErrorMessage(result));
        assertYield("the press", "0.98", yieldOf(PRESS));
        result = getDispatcher().runSync("updateWorkEffortGoodStandard", UtilMisc.toMap(
                "workEffortId", PRESS, "productId", DECK, "workEffortGoodStdTypeId", MrpYieldRows.PROD_YIELD,
                "fromDate", days(-1), "estimatedQuantity", 98d, "userLogin", userLogin()));
        assertTrue(ServiceUtil.isError(result), "a change to 98 is refused");
        assertYield("the press after the refused change", "0.98", yieldOf(PRESS));
    }

    /**
     * YLD-1: operations at 0.95 and 0.98 give 93.1%, so 108 decks are started for the 100 ordered. The press works
     * all 108 and finishing the 102.6 the press passes on; the veneer is bought for the 108 started, 108 x 2 x 1.05 =
     * 226.8, so 227 whole sheets; and the order is pegged its 100.
     */
    @Test
    @Order(5)
    public void testOperationYieldsStartEnoughForTheGoodUnitsNeeded() throws Exception {
        routing(null, new BigDecimal("0.95"), new BigDecimal("0.98"));
        demandForAHundred();
        runAlone(PLANT);
        GenericValue requirement = deckRequirement();
        assertQuantity("decks started", 108, requirement.getBigDecimal("quantity"));
        assertClose("decks pressed", 108d, decksBookedOn(requirement, PRESS_MACHINE));
        assertClose("decks finished", 102.6d, decksBookedOn(requirement, FINISH_MACHINE));
        assertClose("veneer bought", 227d, veneerBought().doubleValue());
        assertQuantity("pegged to the order", 100, peggedToTheOrder(requirement));
    }

    /** YLD-2: only the routing's overall 0.93: 108 started, and both operations work all 108. */
    @Test
    @Order(6)
    public void testAnOverallYieldBooksEveryOperationForTheStarts() throws Exception {
        routing(new BigDecimal("0.93"), null, null);
        demandForAHundred();
        runAlone(PLANT);
        GenericValue requirement = deckRequirement();
        assertQuantity("decks started", 108, requirement.getBigDecimal("quantity"));
        assertClose("decks pressed", 108d, decksBookedOn(requirement, PRESS_MACHINE));
        assertClose("decks finished", 108d, decksBookedOn(requirement, FINISH_MACHINE));
    }

    /** YLD-3: the routing's 0.93 is ignored once the press has 0.95 of its own: 106 started. */
    @Test
    @Order(7)
    public void testOperationYieldsWinOverTheRoutings() throws Exception {
        routing(new BigDecimal("0.93"), new BigDecimal("0.95"), null);
        demandForAHundred();
        runAlone(PLANT);
        assertQuantity("decks started", 106, deckRequirement().getBigDecimal("quantity"));
    }

    /** With no yield anywhere the deck is planned as before yield existed: 100 started, 210 veneer bought. */
    @Test
    @Order(8)
    public void testNoYieldPlansAsBefore() throws Exception {
        routing(null, null, null);
        demandForAHundred();
        runAlone(PLANT);
        GenericValue requirement = deckRequirement();
        assertQuantity("decks started", 100, requirement.getBigDecimal("quantity"));
        assertClose("decks finished", 100d, decksBookedOn(requirement, FINISH_MACHINE));
        assertClose("veneer bought", 210d, veneerBought().doubleValue());
    }

    /**
     * YLD-12: a level's time in its chain is the time of the units it starts. A board is assembled from one deck on a
     * third machine at a minute a board, and its assembly starts only once the decks are finished, so asked for far
     * more boards than the horizon holds, the boards made in time are those the press, the finishing and the assembly
     * can work one after the other: three minutes a board. With half the decks pressed coming out good, the press works
     * two for each good deck, four minutes a board, so about three quarters as many boards are made in time. Sized as
     * if the press worked one a deck, the decks were promised for a day the press could not finish them by, the
     * assembly started two days late and only a third as many boards were made in time.
     */
    @Test
    @Order(9)
    public void testAChainIsSizedForTheUnitsItStarts() throws Exception {
        routing(null, null, null);
        boardFromADeck();
        BigDecimal withoutLoss = boardsMadeInTime();
        yieldRow(PRESS, DECK, new BigDecimal("0.5"), days(-1), null);
        BigDecimal withLoss = boardsMadeInTime();
        assertTrue(withoutLoss.signum() > 0, "with no loss some boards are made in time: " + withoutLoss);
        double share = withLoss.doubleValue() / withoutLoss.doubleValue();
        assertTrue(share > 0.7d && share < 0.8d,
                "with half the decks lost at the press, " + withLoss + " boards are made in time against "
                        + withoutLoss + " with none, a share of " + share + " where about three quarters was expected");
    }

    /**
     * YLD-13: a part made here is planned for the units its parent starts, never short of them. A board loses 5 in 100
     * at its assembly and its deck 10 in 100 at the press, and 250 boards are asked for with machine time to spare. The
     * boards start 264, since 250 / 0.95 = 263.2 is rounded up, so 264 decks are needed and 294 are started. With the
     * ratio of the deck per board cut to six decimals, the need came out as 264.000106, the deck was taken as short, and
     * it was then held to the 263.157895 decks that 250 good boards would consume, short by 0.842106 although nothing
     * was.
     */
    @Test
    @Order(10)
    public void testAPartIsPlannedForTheUnitsItsParentStarts() throws Exception {
        routing(null, new BigDecimal("0.9"), null);
        boardFromADeck();
        yieldRow(ASSEMBLE, BOARD, new BigDecimal("0.95"), days(-1), null);
        Timestamp runStart = now();
        MrpMaterialLedger material = new MrpMaterialLedger();
        material.register(VENEER, new BigDecimal("100000000"));
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator(), getDispatcher(), userLogin(),
                material, MrpCapacityContext.createAndSeed(delegator(), PLANT, runStart, 10, null), runStart, PLANT)
                .planDemand(BOARD, new BigDecimal("250"), days(9), false);
        assertEquals(0, plan.getUnmetQuantity().signum(), "the boards are made in full");
        MrpConstrainedPlanner.SupplyOrder decks = plan.getSupplyOrders().stream()
                .filter(order -> DECK.equals(order.getProductId())).findFirst().orElse(null);
        assertNotNull(decks, "the decks are made");
        assertQuantity("decks started", 294, decks.getStartQuantity());
        assertEquals(1, decks.getPegShares().size(), "the boards' demand is the decks' one peg");
        assertQuantity("decks needed by the boards started", 264, decks.getPegShares().get(0).getQuantity());
        assertEquals(0,
                decks.getUnmetQuantity() == null ? 0 : decks.getUnmetQuantity().signum(),
                "no deck is short: " + decks.getUnmetQuantity());
    }

    /**
     * YLD-14: a part used twice in a deck does not cut a deck short. A board loses 5 in 100 at its assembly, the deck
     * loses nothing and takes two veneers, and 250 boards are asked for with machine time to spare. The boards start
     * 264, so 264 decks and 528 veneers are needed. The veneers per deck were taken as the veneers per board over the
     * decks per board, 2.1052631579 / 1.0526315789, which is 2.0000000001; the 528 veneers then supported 263.99999999
     * decks, rounded down to 263, and the 263 boards started made 249, one short of the order with nothing short. The
     * same quotient asked for 264 times 2.0000000001 veneers, rounded up to 529. The planned yield now turns the good
     * boards into boards started, and every part follows from those at the BoM's own quantity.
     */
    @Test
    @Order(11)
    public void testAPartUsedTwiceDoesNotCutItsParentShort() throws Exception {
        routing(null, null, null);
        boardFromADeck();
        untrackedDelegator().storeByCondition("ProductAssoc", UtilMisc.toMap("quantity", new BigDecimal("2")),
                EntityCondition.makeCondition(UtilMisc.toMap("productId", DECK, "productIdTo", VENEER)));
        yieldRow(ASSEMBLE, BOARD, new BigDecimal("0.95"), days(-1), null);
        Timestamp runStart = now();
        MrpMaterialLedger material = new MrpMaterialLedger();
        material.register(VENEER, new BigDecimal("100000000"));
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator(), getDispatcher(), userLogin(),
                material, MrpCapacityContext.createAndSeed(delegator(), PLANT, runStart, 10, null), runStart, PLANT)
                .planDemand(BOARD, new BigDecimal("250"), days(9), false);
        assertEquals(0, plan.getUnmetQuantity().signum(), "the boards are made in full: " + plan.getUnmetQuantity());
        MrpConstrainedPlanner.SupplyOrder decks = plan.getSupplyOrders().stream()
                .filter(order -> DECK.equals(order.getProductId())).findFirst().orElse(null);
        assertNotNull(decks, "the decks are made");
        assertQuantity("decks started", 264, decks.getStartQuantity());
        assertEquals(0,
                decks.getUnmetQuantity() == null ? 0 : decks.getUnmetQuantity().signum(),
                "no deck is short: " + decks.getUnmetQuantity());
        MrpConstrainedPlanner.ComponentNeed veneers = plan.getComponentNeeds().stream()
                .filter(need -> VENEER.equals(need.getProductId())).findFirst().orElse(null);
        assertNotNull(veneers, "the veneers are needed");
        assertQuantity("veneers for 264 decks", 528, veneers.getQuantity());
    }

    /** A board made from one deck, assembled on its own machine at a minute a board, on the routing's calendar. */
    private void boardFromADeck() throws GenericEntityException {
        product(BOARD, "FINISHED_GOOD", 0L);
        untrackedDelegator().storeByCondition("Product", UtilMisc.toMap("billOfMaterialLevel", 1L),
                EntityCondition.makeCondition("productId", DECK));
        create("ProductAssoc", "productId", BOARD, "productIdTo", DECK, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-1), "quantity", BigDecimal.ONE);
        create("FixedAsset", "fixedAssetId", ASSEMBLE_MACHINE, "fixedAssetTypeId", "EQUIPMENT",
                "fixedAssetName", ASSEMBLE_MACHINE, "calendarId", CAL, "locatedAtFacilityId", PLANT);
        create("WorkEffort", "workEffortId", BOARD_ROUTING, "workEffortTypeId", "ROUTING",
                "currentStatusId", "ROU_ACTIVE", "workEffortName", BOARD_ROUTING, "quantityToProduce", BigDecimal.ONE);
        create("WorkEffort", "workEffortId", ASSEMBLE, "workEffortTypeId", "ROU_TASK", "currentStatusId", "ROU_ACTIVE",
                "workEffortPurposeTypeId", "ROU_ASSEMBLING", "workEffortName", ASSEMBLE,
                "fixedAssetId", ASSEMBLE_MACHINE, "estimatedSetupMillis", 0d, "estimatedMilliSeconds",
                (double) MINUTE);
        create("WorkEffortAssoc", "workEffortIdFrom", BOARD_ROUTING, "workEffortIdTo", ASSEMBLE,
                "workEffortAssocTypeId", "ROUTING_COMPONENT", "sequenceNum", 10L, "fromDate", days(-1));
        create("WorkEffortGoodStandard", "workEffortId", BOARD_ROUTING, "productId", BOARD,
                "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE", "statusId", "WEGS_CREATED", "fromDate", days(-1));
        stock(PLANT, BOARD, 0, 0, 0);
        stock(PLANT, DECK, 0, 0, 0);
        stock(PLANT, VENEER, 0, 0, 0);
        rule(RULE, PLANTS, 1);
    }

    /** The boards a fresh Constrained planner can make in time of 50 000 asked for in nine days, veneer plentiful. */
    private BigDecimal boardsMadeInTime() throws Exception {
        Timestamp runStart = now();
        MrpMaterialLedger material = new MrpMaterialLedger();
        material.register(VENEER, new BigDecimal("100000000"));
        return new MrpConstrainedPlanner(delegator(), getDispatcher(), userLogin(), material,
                MrpCapacityContext.createAndSeed(delegator(), PLANT, runStart, 10, null), runStart, PLANT)
                .planDemand(BOARD, new BigDecimal("50000"), days(9), false).getFeasibleQuantity();
    }

    /**
     * YLD-8: the deck has no yield of its own, so it uses its family's 0.9 on the routing: 112 started, and a new run
     * of the deck carries 0.9 for the deck on its header.
     */
    @Test
    @Order(12)
    public void testAVariantUsesItsFamilysYields() throws Exception {
        routing(null, null, null);
        deckInAFamily();
        yieldRow(ROUTING, DECK_FAMILY, new BigDecimal("0.9"), days(-1), null);
        demandForAHundred();
        runAlone(PLANT);
        assertQuantity("decks started", 112, deckRequirement().getBigDecimal("quantity"));
        newRun(null);
        copy();
        assertYield("the header", "0.9", yieldOf(RUN));
    }

    /**
     * YLD-9: the routing yields 0.93 until five days from now and 0.9 after; the order is due in ten days, so it is
     * planned with 0.9: 112 started, not the 108 of the yield in effect today.
     */
    @Test
    @Order(13)
    public void testAnOrderUsesTheYieldInEffectWhenItIsNeeded() throws Exception {
        routing(null, null, null);
        yieldRow(ROUTING, DECK, new BigDecimal("0.93"), days(-1), days(5));
        yieldRow(ROUTING, DECK, new BigDecimal("0.9"), days(5), null);
        demandForAHundred();
        runAlone(PLANT);
        assertQuantity("decks started", 112, deckRequirement().getBigDecimal("quantity"));
    }

    /** YLD-7b: a yield of 98 already stored, written past the check, is ignored: 100 started. */
    @Test
    @Order(14)
    public void testAStoredYieldOutOfRangeIsIgnored() throws Exception {
        routing(null, new BigDecimal("98"), null);
        demandForAHundred();
        runAlone(PLANT);
        assertQuantity("decks started", 100, deckRequirement().getBigDecimal("quantity"));
    }

    /**
     * YLD-5: the Unconstrained run starts the same 108 decks for operations at 0.95 and 0.98, buys the veneer for
     * the 108 started, 108 x 2 x 1.05 = 226.8, so 227 whole sheets, and expects 100 good decks from them: 108 x 0.931 = 100.5, and a deck is
     * counted in whole units.
     */
    @Test
    @Order(15)
    public void testTheUnconstrainedRunStartsEnoughForTheGoodUnitsNeeded() throws Exception {
        routing(null, new BigDecimal("0.95"), new BigDecimal("0.98"));
        minimumStockOfAHundred();
        Map<String, Object> result = runGroup(PLANTS, UNCONSTRAINED);
        assertTrue(ServiceUtil.isSuccess(result), ServiceUtil.getErrorMessage(result));
        assertQuantity("decks started", 108, unconstrainedRequirement("INTERNAL_REQUIREMENT").getBigDecimal("quantity"));
        assertClose("veneer bought", 227d,
                unconstrainedRequirement("PRODUCT_REQUIREMENT").getBigDecimal("quantity").doubleValue());
        GenericValue receipt = EntityQuery.use(delegator()).from("MrpEvent").where("productId", DECK,
                "mrpEventTypeId", "PROP_MANUF_O_RECP").queryFirst();
        assertNotNull(receipt, "the proposed receipt of decks");
        assertClose("good decks expected", 100d, receipt.getDouble("quantity"));
    }

    /**
     * YLD-11: the veneer consumed at finishing, not at the press, is bought for the decks expected to reach finishing:
     * 108 started x 0.95 = 102.6, so 103 decks, x 2 x 1.05 = 216.3, so 217 whole sheets, not the 227 for all 108.
     */
    @Test
    @Order(16)
    public void testAPartIsNeededForTheUnitsReachingTheOperationConsumingIt() throws Exception {
        routing(null, new BigDecimal("0.95"), new BigDecimal("0.98"));
        demandForAHundred();
        veneerConsumedAtFinishing();
        runAlone(PLANT);
        assertQuantity("decks started", 108, deckRequirement().getBigDecimal("quantity"));
        assertClose("veneer bought", 217d, veneerBought().doubleValue());
    }

    /** YLD-11u: the Unconstrained run buys the same 217 sheets for the 103 decks expected to reach finishing. */
    @Test
    @Order(17)
    public void testTheUnconstrainedRunNeedsAPartForTheUnitsReachingItsOperation() throws Exception {
        routing(null, new BigDecimal("0.95"), new BigDecimal("0.98"));
        minimumStockOfAHundred();
        veneerConsumedAtFinishing();
        runGroup(PLANTS, UNCONSTRAINED);
        assertQuantity("decks started", 108, unconstrainedRequirement("INTERNAL_REQUIREMENT").getBigDecimal("quantity"));
        assertClose("veneer bought", 217d,
                unconstrainedRequirement("PRODUCT_REQUIREMENT").getBigDecimal("quantity").doubleValue());
    }

    private void veneerConsumedAtFinishing() throws GenericEntityException {
        untrackedDelegator().storeByCondition("ProductAssoc", UtilMisc.toMap("routingWorkEffortId", FINISH),
                EntityCondition.makeCondition(UtilMisc.toMap("productId", DECK, "productIdTo", VENEER)));
    }

    /**
     * YLD-10: a product weighed in pounds keeps the fraction: 108 x 0.931 = 100.548 expected. A product in any
     * unit other than weight, volume, length or area, like the deck in the other cases, is counted in whole units.
     */
    @Test
    @Order(18)
    public void testAProductNotCountedInEachKeepsTheFraction() throws Exception {
        routing(null, new BigDecimal("0.95"), new BigDecimal("0.98"));
        untrackedDelegator().storeByCondition("Product", UtilMisc.toMap("quantityUomId", "WT_lb"),
                EntityCondition.makeCondition("productId", DECK));
        minimumStockOfAHundred();
        runGroup(PLANTS, UNCONSTRAINED);
        GenericValue receipt = EntityQuery.use(delegator()).from("MrpEvent").where("productId", DECK,
                "mrpEventTypeId", "PROP_MANUF_O_RECP").queryFirst();
        assertNotNull(receipt, "the proposed receipt of the deck");
        assertClose("pounds expected", 100.548d, receipt.getDouble("quantity"));
    }

    /** YLD-7b in the Unconstrained run: a stored 98 is ignored, 100 decks are started, and the run says why. */
    @Test
    @Order(19)
    public void testTheUnconstrainedRunIgnoresAndReportsAYieldOutOfRange() throws Exception {
        routing(null, new BigDecimal("98"), null);
        minimumStockOfAHundred();
        Map<String, Object> result = runGroup(PLANTS, UNCONSTRAINED);
        assertQuantity("decks started", 100, unconstrainedRequirement("INTERNAL_REQUIREMENT").getBigDecimal("quantity"));
        boolean reported = false;
        for (GenericValue error : EntityQuery.use(delegator()).from("MrpEvent").where("productId", DECK,
                "mrpEventTypeId", "ERROR").queryList()) {
            reported |= error.getString("eventName").contains(PRESS);
        }
        assertTrue(reported, "the run reports the press's yield out of range");
    }

    /**
     * YLD-4: a running run of 108 with 0.95 on the press and 0.98 on finishing; the press declared 100 good and 5
     * rejected. The press is booked for the 3 still to pass it, finishing for the 100 good plus 3 x 0.95, about
     * 102.85, and the Constrained run expects 100 good decks from the run: about 100.79, in whole decks.
     */
    @Test
    @Order(20)
    public void testAnOpenRunExpectsItsPlannedLossesOnUnitsStillToPass() throws Exception {
        runningRun(null, new BigDecimal("0.95"), new BigDecimal("0.98"));
        List<Double> booked = bookedOnTheRun();
        assertEquals(2, booked.size(), "two tasks booked: " + booked);
        assertClose("decks still to press", 3d, booked.get(0));
        assertClose("decks still to finish", 102.85d, booked.get(1));
        runAlone(PLANT);
        assertClose("good decks expected", 100d, expectedFromTheRun());
    }

    /** YLD-4u: the same run planned by the Unconstrained run, which expects the same 100 decks. */
    @Test
    @Order(21)
    public void testTheUnconstrainedRunExpectsAnOpenRunsPlannedLosses() throws Exception {
        runningRun(null, new BigDecimal("0.95"), new BigDecimal("0.98"));
        runGroup(PLANTS, UNCONSTRAINED);
        assertClose("good decks expected", 100d, expectedFromTheRun());
    }

    /**
     * YLD-4b: only an overall 0.93 on the run's header; the 5 rejected are part of the planned loss, so the run
     * expects the smaller of 108 x 0.93 and 108 - 5, about 100.44, so 100 whole decks, not the 103 of the rejects
     * alone.
     */
    @Test
    @Order(22)
    public void testAnOverallYieldOnARunDoesNotCountDeclaredRejectsTwice() throws Exception {
        runningRun(new BigDecimal("0.93"), null, null);
        runGroup(PLANTS, UNCONSTRAINED);
        assertClose("good decks expected", 100d, expectedFromTheRun());
    }
}
