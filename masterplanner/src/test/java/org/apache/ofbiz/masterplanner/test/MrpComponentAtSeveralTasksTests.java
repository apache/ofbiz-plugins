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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.masterplanner.MrpYieldRows;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * A component the deck's Bill of Materials lists at two operations of its routing, the press and finishing: each row is
 * needed when its own operation starts, for the decks expected to reach it, and stock goes to the press first.
 */
@JunitJupiterTest
public class MrpComponentAtSeveralTasksTests extends MrpTransferFixture {

    private static final String ROUTING = PREFIX + "CST_ROUTING";
    private static final String PRESS = PREFIX + "CST_PRESS";
    private static final String FINISH = PREFIX + "CST_FINISH";
    private static final String CAL = PREFIX + "CST_CAL";
    private static final String PRESS_MACHINE = PREFIX + "CST_M1";
    private static final String FINISH_MACHINE = PREFIX + "CST_M2";
    private static final String CORE = PREFIX + "CST_CORE";
    private static final String CORE_ROUTING = PREFIX + "CST_CORE_RTG";
    private static final String CORE_TASK = PREFIX + "CST_CORE_TASK";
    private static final String CORE_MACHINE = PREFIX + "CST_M3";
    private static final String VENEERB = PREFIX + "CST_VENEERB";
    private static final String RULE = PREFIX + "CST_RULE";
    private static final long MINUTE = 60000L;
    private static final String[] EVERY_DAY = {"monday", "tuesday", "wednesday", "thursday", "friday", "saturday",
        "sunday"};

    // ---- the fixture ---------------------------------------------------------------------------------------

    /** A calendar of eight hours every day, from 08:30. */
    private void calendar() throws GenericEntityException {
        Map<String, Object> week = UtilMisc.toMap("calendarWeekId", CAL, "description", CAL);
        for (String day : EVERY_DAY) {
            week.put(day + "StartTime", Time.valueOf("08:30:00"));
            week.put(day + "Capacity", (double) (8L * 60L * MINUTE));
        }
        untrackedDelegator().create("TechDataCalendarWeek", week);
        create("TechDataCalendar", "calendarId", CAL, "calendarWeekId", CAL, "description", CAL);
    }

    private void machine(String fixedAssetId) throws GenericEntityException {
        create("FixedAsset", "fixedAssetId", fixedAssetId, "fixedAssetTypeId", "EQUIPMENT", "fixedAssetName",
                fixedAssetId, "calendarId", CAL, "locatedAtFacilityId", PLANT);
    }

    private void task(String routingId, String taskId, String fixedAssetId, long sequenceNum)
            throws GenericEntityException {
        task(routingId, taskId, fixedAssetId, sequenceNum, 1L);
    }

    private void task(String routingId, String taskId, String fixedAssetId, long sequenceNum, long minutesPerUnit)
            throws GenericEntityException {
        create("WorkEffort", "workEffortId", taskId, "workEffortTypeId", "ROU_TASK", "currentStatusId", "ROU_ACTIVE",
                "workEffortPurposeTypeId", "ROU_ASSEMBLING", "workEffortName", taskId, "fixedAssetId", fixedAssetId,
                "estimatedSetupMillis", 0d, "estimatedMilliSeconds", (double) (minutesPerUnit * MINUTE));
        create("WorkEffortAssoc", "workEffortIdFrom", routingId, "workEffortIdTo", taskId,
                "workEffortAssocTypeId", "ROUTING_COMPONENT", "sequenceNum", sequenceNum, "fromDate", days(-1));
    }

    private void routingOf(String productId, String routingId) throws GenericEntityException {
        create("WorkEffort", "workEffortId", routingId, "workEffortTypeId", "ROUTING", "currentStatusId", "ROU_ACTIVE",
                "workEffortName", routingId, "quantityToProduce", BigDecimal.ONE);
        create("WorkEffortGoodStandard", "workEffortId", routingId, "productId", productId,
                "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE", "statusId", "WEGS_CREATED", "fromDate", days(-1));
    }

    /**
     * The deck's routing: the press, then finishing, each on its own machine at a minute a deck, so finishing starts
     * as many minutes after the press as decks are pressed. With a yield at the press, only that share of the decks
     * started reaches finishing.
     */
    private void deckRouting(BigDecimal pressYield) throws GenericEntityException {
        deckRouting(pressYield, 1L);
    }

    /** The deck's routing with a press of the given minutes a deck, e.g., ten, so pressing 100 decks takes two days. */
    private void deckRouting(BigDecimal pressYield, long pressMinutes) throws GenericEntityException {
        calendar();
        machine(PRESS_MACHINE);
        machine(FINISH_MACHINE);
        routingOf(DECK, ROUTING);
        task(ROUTING, PRESS, PRESS_MACHINE, 10L, pressMinutes);
        task(ROUTING, FINISH, FINISH_MACHINE, 20L);
        if (pressYield != null) {
            create("WorkEffortGoodStandard", "workEffortId", PRESS, "productId", DECK,
                    "workEffortGoodStdTypeId", MrpYieldRows.PROD_YIELD, "fromDate", days(-1),
                    "estimatedQuantity", pressYield.doubleValue());
        }
    }

    /**
     * The component listed twice on the deck, the given quantity a deck each time: at finishing, read first
     * (sequence 1), and at the press (sequence 2). Different from-dates keep both rows in effect.
     */
    private void atBothOperations(String componentId, String quantity) throws GenericEntityException {
        create("ProductAssoc", "productId", DECK, "productIdTo", componentId, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-3), "quantity", new BigDecimal(quantity), "routingWorkEffortId", FINISH,
                "sequenceNum", 1L);
        create("ProductAssoc", "productId", DECK, "productIdTo", componentId, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-2), "quantity", new BigDecimal(quantity), "routingWorkEffortId", PRESS,
                "sequenceNum", 2L);
    }

    /** The veneer, two a deck at each operation, in place of the fixture's single row of two a deck. */
    private void veneerAtBothOperations() throws GenericEntityException {
        untrackedDelegator().removeByCondition("ProductAssoc",
                EntityCondition.makeCondition(UtilMisc.toMap("productId", DECK, "productIdTo", VENEER)));
        atBothOperations(VENEER, "2");
    }

    /**
     * A sales order of 100 decks at the plant, with none on hand and this much veneer. It is due in twenty days, after
     * bought veneer can arrive, so the deck is on time and starts at the press when its ideal schedule says.
     */
    private void demand(long veneerOnHand) throws GenericEntityException {
        stock(PLANT, DECK, 0, 0, 0);
        stock(PLANT, VENEER, veneerOnHand, 0, 0);
        salesOrder(PLANT, DECK, 100, 20);
    }

    private GenericValue requirement(String typeId, String productId) throws GenericEntityException {
        List<GenericValue> rows = EntityQuery.use(delegator()).from("Requirement").where("facilityId", PLANT,
                "requirementTypeId", typeId, "productId", productId, "statusId", "REQ_PROPOSED",
                "mrpModeEnumId", CONSTRAINED).queryList();
        assertEquals(1, rows.size(), "one " + typeId + " for " + productId);
        return rows.get(0);
    }

    /**
     * The core, made of one veneer on its own machine at the minutes a core given, with none on hand. Enough veneer is
     * on hand for the deck and the cores, so only the deck and the core are planned.
     */
    private void madeCore(long minutesPerCore) throws GenericEntityException {
        machine(CORE_MACHINE);
        product(CORE, "SUBASSEMBLY", 1L);
        routingOf(CORE, CORE_ROUTING);
        task(CORE_ROUTING, CORE_TASK, CORE_MACHINE, 10L, minutesPerCore);
        create("ProductAssoc", "productId", CORE, "productIdTo", VENEER, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-1), "quantity", BigDecimal.ONE);
        stock(PLANT, CORE, 0, 0, 0);
    }

    /** When the demand needs a level: the ideal required-by date on its peg. */
    private Timestamp neededAt(GenericValue requirement) throws GenericEntityException {
        return pegOf(requirement).getTimestamp("idealRequiredByDate");
    }

    // ---- the cases -----------------------------------------------------------------------------------------

    /** Case 1: the row read first is finishing's, yet the veneer is needed when the press starts. */
    @Test
    @Order(1)
    public void testABoughtComponentIsNeededAtTheEarliestOperation() throws Exception {
        deckRouting(null);
        veneerAtBothOperations();
        demand(0);
        rule(RULE, PLANTS, 1);
        runGroup(PLANTS);
        GenericValue deck = requirement("INTERNAL_REQUIREMENT", DECK);
        GenericValue veneer = requirement("PRODUCT_REQUIREMENT", VENEER);
        assertQuantity("veneer for both operations", 400, veneer.getBigDecimal("quantity"));
        assertEquals(deck.getTimestamp("requirementStartDate"), neededAt(veneer),
                "the veneer is needed when the press starts");
    }

    /**
     * Case 2: with a yield of 0.95 at the press, 106 decks are started for 100 good. The press needs 2 x 106 and
     * finishing 2 x 101, the 100.7 decks reaching it rounded up there: 414, where rounding once at finishing gave 415.
     */
    @Test
    @Order(2)
    public void testEachOperationsShareIsForTheDecksReachingIt() throws Exception {
        deckRouting(new BigDecimal("0.95"));
        veneerAtBothOperations();
        demand(0);
        rule(RULE, PLANTS, 1);
        runGroup(PLANTS);
        assertQuantity("decks started", 106, requirement("INTERNAL_REQUIREMENT", DECK).getBigDecimal("quantity"));
        assertQuantity("veneer", 414, requirement("PRODUCT_REQUIREMENT", VENEER).getBigDecimal("quantity"));
    }

    /**
     * Case 3: a made core, one a deck at each operation, is made for both and needed when the press starts. The core is
     * made of one veneer, as a product is made only when its BoM has components; the 400 veneer on hand cover the
     * deck's own 200 and the cores' 200, so only the core is planned.
     */
    @Test
    @Order(3)
    public void testAMadeComponentIsMadeForBothOperationsByTheEarliest() throws Exception {
        deckRouting(null);
        machine(CORE_MACHINE);
        product(CORE, "SUBASSEMBLY", 1L);
        routingOf(CORE, CORE_ROUTING);
        task(CORE_ROUTING, CORE_TASK, CORE_MACHINE, 10L);
        create("ProductAssoc", "productId", CORE, "productIdTo", VENEER, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-1), "quantity", BigDecimal.ONE);
        stock(PLANT, CORE, 0, 0, 0);
        atBothOperations(CORE, "1");
        demand(400);
        rule(RULE, PLANTS, 1);
        runGroup(PLANTS);
        GenericValue deck = requirement("INTERNAL_REQUIREMENT", DECK);
        GenericValue core = requirement("INTERNAL_REQUIREMENT", CORE);
        assertQuantity("cores for both operations", 200, core.getBigDecimal("quantity"));
        assertEquals(deck.getTimestamp("requirementStartDate"), neededAt(core),
                "the core is needed when the press starts");
    }

    /**
     * Case 4: the Unconstrained run, as the stock MRP, raises the veneer's demand once per row, 200 at each operation's
     * start, the press's first.
     */
    @Test
    @Order(4)
    public void testTheUnconstrainedRunNeedsEachRowAtItsOwnOperation() throws Exception {
        deckRouting(null);
        veneerAtBothOperations();
        demand(0);
        runGroup(PLANTS, "MRP_UNCONSTRAINED");
        List<GenericValue> needs = EntityQuery.use(delegator()).from("MrpEvent").where("facilityId", PLANT,
                "productId", VENEER, "mrpEventTypeId", "MRP_REQUIREMENT").orderBy("eventDate").queryList();
        assertEquals(2, needs.size(), "one need per row: " + needs);
        for (GenericValue need : needs) {
            assertEquals(0, new BigDecimal("200").compareTo(BigDecimal.valueOf(need.getDouble("quantity")).abs()),
                    "200 at each operation: " + need.get("quantity"));
        }
        assertTrue(needs.get(0).getTimestamp("eventDate").before(needs.get(1).getTimestamp("eventDate")),
                "the press's need comes first: " + needs);
    }

    /**
     * Case 5: 200 veneer on hand serve the press, which takes 2 x 100 first. Only finishing's 200 are bought, needed
     * when finishing starts, after the press, and the purchase is on time.
     */
    @Test
    @Order(5)
    public void testStockServesTheEarliestOperationFirst() throws Exception {
        deckRouting(null);
        veneerAtBothOperations();
        demand(200);
        rule(RULE, PLANTS, 1);
        runGroup(PLANTS);
        GenericValue deck = requirement("INTERNAL_REQUIREMENT", DECK);
        GenericValue veneer = requirement("PRODUCT_REQUIREMENT", VENEER);
        assertQuantity("veneer bought for finishing", 200, veneer.getBigDecimal("quantity"));
        Timestamp pressStart = deck.getTimestamp("requirementStartDate");
        assertTrue(neededAt(veneer).after(pressStart),
                "needed when finishing starts, after the press at " + pressStart + ": " + neededAt(veneer));
        assertEquals("N", pegOf(veneer).getString("isLate"), "the purchase is on time");
    }

    /** Case 6: a substitute on the shelf covers part of the veneer listed at both operations; the rest is bought. */
    @Test
    @Order(6)
    public void testASubstituteCoversPartOfAComponentAtTwoOperations() throws Exception {
        deckRouting(null);
        veneerAtBothOperations();
        demand(0);
        product(VENEERB, "RAW_MATERIAL", 1L);
        supplier(VENEERB, 7);
        stock(PLANT, VENEERB, 200, 0, 0);
        create("ProductAssoc", "productId", VENEER, "productIdTo", VENEERB, "productAssocTypeId", "PRODUCT_SUBSTITUTE",
                "fromDate", days(-1), "sequenceNum", 1L);
        rule(RULE, PLANTS, 1, "MRS_ALLOW_PROD_SUBST", "Y");
        runGroup(PLANTS);
        List<GenericValue> issues = events(PLANT, "PROP_SUBST_ISSUE");
        assertEquals(1, issues.size(), "one substitute issue");
        assertEquals(0, new BigDecimal("-200").compareTo(BigDecimal.valueOf(issues.get(0).getDouble("quantity"))),
                "200 substituted: " + issues.get(0).get("quantity"));
        assertQuantity("veneer bought for the rest", 200,
                requirement("PRODUCT_REQUIREMENT", VENEER).getBigDecimal("quantity"));
    }

    /**
     * Case 7: veneer at the press and at finishing, with a press of two days. 200 sheets already bought arrive on day
     * 19, after the press would start and before finishing, and serve the press, so the deck may not start pressing
     * before they arrive.
     */
    @Test
    @Order(7)
    public void testBoughtPartsArrivingLateHoldThePressBack() throws Exception {
        deckRouting(null, 10L);
        veneerAtBothOperations();
        demand(0);
        Timestamp arrival = days(19);
        requirement("PRODUCT_REQUIREMENT", "REQ_APPROVED", PLANT, VENEER, 200, 19);
        rule(RULE, PLANTS, 1);
        runGroup(PLANTS);
        Timestamp pressStart = requirement("INTERNAL_REQUIREMENT", DECK).getTimestamp("requirementStartDate");
        assertTrue(!pressStart.before(arrival), "the press waits for its veneer, due " + arrival + ": " + pressStart);
    }

    /**
     * Case 8: the same with a made core, one at the press and one at finishing. 100 cores already approved arrive on day
     * 19 and serve the press, so the deck may not start pressing before they arrive.
     */
    @Test
    @Order(8)
    public void testMadePartsArrivingLateHoldThePressBack() throws Exception {
        deckRouting(null, 10L);
        madeCore(1L);
        atBothOperations(CORE, "1");
        demand(400);
        Timestamp arrival = days(19);
        requirement("INTERNAL_REQUIREMENT", "REQ_APPROVED", PLANT, CORE, 100, 19);
        rule(RULE, PLANTS, 1);
        runGroup(PLANTS);
        Timestamp pressStart = requirement("INTERNAL_REQUIREMENT", DECK).getTimestamp("requirementStartDate");
        assertTrue(!pressStart.before(arrival), "the press waits for its cores, due " + arrival + ": " + pressStart);
    }

    /**
     * Case 9: a made core at the press and at finishing, on a machine of 30 minutes a core, so the 200 cores take
     * twelve days and the deck, due in eight, waits for them. The cores are needed when the press starts, so the deck
     * may not start pressing before they are made.
     */
    @Test
    @Order(9)
    public void testAMadePartGatesTheEarliestOperation() throws Exception {
        deckRouting(null, 10L);
        madeCore(30L);
        atBothOperations(CORE, "1");
        stock(PLANT, DECK, 0, 0, 0);
        stock(PLANT, VENEER, 400, 0, 0);
        salesOrder(PLANT, DECK, 100, 8);
        rule(RULE, PLANTS, 1);
        runGroup(PLANTS);
        Timestamp coresMade = requirement("INTERNAL_REQUIREMENT", CORE).getTimestamp("requiredByDate");
        Timestamp pressStart = requirement("INTERNAL_REQUIREMENT", DECK).getTimestamp("requirementStartDate");
        assertTrue(!pressStart.before(coresMade), "the press waits for the cores made by " + coresMade + ": " + pressStart);
    }
}
