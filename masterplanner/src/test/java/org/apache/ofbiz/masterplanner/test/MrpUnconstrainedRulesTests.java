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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Time;
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.masterplanner.MrpRuleInForce;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * An Unconstrained run with Apply planning rules: planned by the Constrained engine with capacity off, so it differs
 * from a Constrained run only in capacity, and recorded as an Unconstrained plan under its rule, beside the classic
 * plan. Every case builds and removes its own {@code MRPXF_UNR_} fixture.
 */
@JunitJupiterTest
public class MrpUnconstrainedRulesTests extends MrpTransferFixture {

    private static final String UNCONSTRAINED = "MRP_UNCONSTRAINED";
    private static final String RULE = PREFIX + "UNR_RULE";
    private static final String CAL = PREFIX + "UNR_CAL";
    private static final String PRESS_MACHINE = PREFIX + "UNR_M1";
    private static final String ALT_MACHINE = PREFIX + "UNR_M2";
    private static final String ROUTING = PREFIX + "UNR_ROUTING";
    private static final String PRESS = PREFIX + "UNR_PRESS";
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

    /**
     * The deck made on one press at the minutes a deck given, from the fixture's two veneers a deck, with none on hand
     * and veneer enough for every case, so only the press dates the deck.
     */
    private void deckOnPress(long minutesPerDeck) throws GenericEntityException {
        calendar();
        machine(PRESS_MACHINE);
        create("WorkEffort", "workEffortId", ROUTING, "workEffortTypeId", "ROUTING", "currentStatusId", "ROU_ACTIVE",
                "workEffortName", ROUTING, "quantityToProduce", BigDecimal.ONE);
        create("WorkEffortGoodStandard", "workEffortId", ROUTING, "productId", DECK,
                "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE", "statusId", "WEGS_CREATED", "fromDate", days(-1));
        create("WorkEffort", "workEffortId", PRESS, "workEffortTypeId", "ROU_TASK", "currentStatusId", "ROU_ACTIVE",
                "workEffortPurposeTypeId", "ROU_ASSEMBLING", "workEffortName", PRESS, "fixedAssetId", PRESS_MACHINE,
                "estimatedSetupMillis", 0d, "estimatedMilliSeconds", (double) (minutesPerDeck * MINUTE));
        create("WorkEffortAssoc", "workEffortIdFrom", ROUTING, "workEffortIdTo", PRESS,
                "workEffortAssocTypeId", "ROUTING_COMPONENT", "sequenceNum", 10L, "fromDate", days(-1));
        stock(PLANT, DECK, 0, 0, 0);
        stock(PLANT, VENEER, 1000, 0, 0);
    }

    /** A Run MRP of the plant alone, as the screen posts it; the result is returned unchecked. */
    private Map<String, Object> runPlant(String mode, boolean applyRules, String ruleId, boolean simulation)
            throws Exception {
        Map<String, Object> in = UtilMisc.toMap("facilityId", PLANT, "mrpMode", mode,
                "planningHorizonDays", HORIZON_DAYS, "userLogin", userLogin());
        if (applyRules) {
            in.put("applyRules", "Y");
        }
        if (ruleId != null) {
            in.put("mrpRuleId", ruleId);
        }
        if (simulation) {
            in.put("isSimulation", "Y");
        }
        return getDispatcher().runSync("runMrp", in);
    }

    /** A run of the plant that must succeed. */
    private Map<String, Object> plant(String mode, boolean applyRules) throws Exception {
        Map<String, Object> result = runPlant(mode, applyRules, null, false);
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
        return result;
    }

    /** A facility's requirements of a type, mode, rule (null for none) and status. */
    private List<GenericValue> rows(String facilityId, String typeId, String mode, String ruleId, String statusId)
            throws GenericEntityException {
        return EntityQuery.use(delegator()).from("Requirement").where(EntityCondition.makeCondition(UtilMisc.toMap(
                "facilityId", facilityId, "requirementTypeId", typeId, "mrpModeEnumId", mode, "mrpRuleId", ruleId,
                "statusId", statusId))).orderBy("requirementId").queryList();
    }

    /** Whether any of these requirements is pegged to a demand of this type. */
    private boolean peggedTo(List<GenericValue> requirements, String demandTypeId) throws GenericEntityException {
        if (requirements.isEmpty()) {
            return false;
        }
        return !EntityQuery.use(delegator()).from("RequirementPegging").where(EntityCondition.makeCondition(
                EntityCondition.makeCondition("requirementId", EntityOperator.IN, requirements.stream()
                        .map(r -> r.getString("requirementId")).toList()),
                EntityCondition.makeCondition("mrpEventTypeId", demandTypeId))).queryList().isEmpty();
    }

    /** How many of these requirements serve a late demand. */
    private long late(List<GenericValue> requirements) throws GenericEntityException {
        long late = 0;
        for (GenericValue requirement : requirements) {
            if ("Y".equals(anyPeg(requirement, "isLate"))) {
                late++;
            }
        }
        return late;
    }

    // ---- the cases -----------------------------------------------------------------------------------------

    /**
     * Case 1: two orders due the same day on one press. Unconstrained with rules, both are dated alike, neither is
     * late, and each runs on the press; Constrained, the second queues behind the first and is late. Each order is
     * over sixteen hours of pressing, and the due date leaves twenty-four working hours whatever the hour the suite
     * runs.
     */
    @Test
    @Order(1)
    public void testOrdersOnOnePressRunSideBySide() throws Exception {
        deckOnPress(10);
        salesOrder(PLANT, DECK, 100, 3);
        salesOrder(PLANT, DECK, 100, 3);
        rule(RULE, PLANTS, 1);
        plant(UNCONSTRAINED, true);
        List<GenericValue> decks = rows(PLANT, "INTERNAL_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_PROPOSED");
        assertEquals(2, decks.size(), "one production run requirement per order");
        assertEquals(decks.get(0).getTimestamp("requirementStartDate"),
                decks.get(1).getTimestamp("requirementStartDate"), "nothing queues");
        assertEquals(0, late(decks), "neither is late");
        for (GenericValue deck : decks) {
            List<GenericValue> machines = EntityQuery.use(delegator()).from("RequirementFixedAsset")
                    .where("requirementId", deck.getString("requirementId")).queryList();
            assertEquals(1, machines.size(), deck.getString("requirementId"));
            assertEquals(PRESS_MACHINE, machines.get(0).getString("fixedAssetId"), "on its primary");
        }
        runAlone(PLANT);
        List<GenericValue> queued = rows(PLANT, "INTERNAL_REQUIREMENT", CONSTRAINED, RULE, "REQ_PROPOSED");
        assertEquals(2, queued.size());
        assertEquals(1, late(queued), "the Constrained run queues one order behind the other");
        assertEquals(2, rows(PLANT, "INTERNAL_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_PROPOSED").size(),
                "the Constrained run leaves the Unconstrained plan alone");
    }

    /**
     * Case 2: stock goes by the rule's order. Fifty on hand, a minimum of a hundred and an order of fifty due in ten
     * days: the order is served from stock and only the minimum is bought. The classic run serves by date, so the
     * minimum, dated now, takes the stock and the order is bought for.
     */
    @Test
    @Order(2)
    public void testStockGoesByTheRulesOrder() throws Exception {
        stock(PLANT, BUY01, 50, 100, 0);
        salesOrder(PLANT, BUY01, 50, 10);
        rule(RULE, PLANTS, 1);
        plant(UNCONSTRAINED, true);
        List<GenericValue> bought = rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_PROPOSED");
        assertFalse(bought.isEmpty(), "the minimum is bought");
        assertFalse(peggedTo(bought, "SALES_ORDER_SHIP"), "the sales order is served from stock");
        plant(UNCONSTRAINED, false);
        assertTrue(peggedTo(rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, null, "REQ_PROPOSED"),
                "SALES_ORDER_SHIP"), "the classic run buys for the sales order");
    }

    /**
     * Case 3: a store with a lane from the plant, in a group run with the box ticked, gets a transfer requirement from
     * the plant and buys nothing. The classic run of the same group buys at the store, and leaves the checked plan.
     */
    @Test
    @Order(3)
    public void testAStoreDrawsOnItsSourceInACheckedGroupRun() throws Exception {
        ruleXfer(RULE, NET, 50);
        stock(S1, BUY01, 0, 0, 0);
        stock(PLANT, BUY01, 100, 0, 0);
        salesOrder(S1, BUY01, 20, 20);
        Map<String, Object> result = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityGroupId", NET,
                "mrpMode", UNCONSTRAINED, "applyRules", "Y", "planningHorizonDays", HORIZON_DAYS,
                "userLogin", userLogin()));
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
        List<GenericValue> transfers = rows(S1, "TRANSFER_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_PROPOSED");
        assertEquals(1, transfers.size(), "one transfer into the store");
        assertEquals(PLANT, transfers.get(0).getString("facilityIdFrom"));
        assertQuantity("the order's quantity", 20, transfers.get(0).getBigDecimal("quantity"));
        assertTrue(rows(S1, "PRODUCT_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_PROPOSED").isEmpty(),
                "nothing bought at the store");
        runGroup(NET, UNCONSTRAINED);
        assertEquals(1, rows(S1, "PRODUCT_REQUIREMENT", UNCONSTRAINED, null, "REQ_PROPOSED").size(),
                "the classic run buys at the store");
        assertEquals(1, rows(S1, "TRANSFER_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_PROPOSED").size(),
                "and leaves the checked plan");
    }

    /**
     * Case 4: with no rule the engine default is recorded, and the classic and checked plans of the plant do not wipe
     * each other, in either order.
     */
    @Test
    @Order(4)
    public void testNoRuleRecordsTheEngineDefaultBesideTheClassicPlan() throws Exception {
        stock(PLANT, BUY01, 0, 0, 0);
        salesOrder(PLANT, BUY01, 30, 10);
        String engineDefault = MrpRuleInForce.ENGINE_DEFAULT_RULE_ID;
        Map<String, Object> result = plant(UNCONSTRAINED, true);
        assertTrue(messages(result).contains(engineDefault), messages(result));
        GenericValue header = EntityQuery.use(delegator()).from("MrpRun").where("facilityId", PLANT,
                "mrpModeEnumId", UNCONSTRAINED, "mrpRuleId", engineDefault).queryFirst();
        assertNotNull(header, "the run records the engine default");
        assertNull(header.getString("isRuleOverridden"));
        assertEquals(1, rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, engineDefault, "REQ_PROPOSED").size());
        plant(UNCONSTRAINED, false);
        assertEquals(1, rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, null, "REQ_PROPOSED").size(), "classic");
        assertEquals(1, rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, engineDefault, "REQ_PROPOSED").size(),
                "the classic run leaves the checked plan");
        plant(UNCONSTRAINED, true);
        assertEquals(1, rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, null, "REQ_PROPOSED").size(),
                "the checked run leaves the classic plan");
        assertEquals(1, rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, engineDefault, "REQ_PROPOSED").size(),
                "and replaces its own");
    }

    /** Case 5: a rule with alternates and split on keeps every task on its primary, and the run names the settings. */
    @Test
    @Order(5)
    public void testAlternatesAreNotRead() throws Exception {
        deckOnPress(10);
        machine(ALT_MACHINE);
        create("WorkEffortFixedAssetAssoc", "workEffortId", PRESS, "fixedAssetId", PRESS_MACHINE,
                "fixedAssetIdTo", ALT_MACHINE, "fixedAssetAssocTypeId", "FA_ASSOC_ALTERNATE", "fromDate", days(-1),
                "sequenceNum", 1L, "estimatedMilliSeconds", (double) (10L * MINUTE));
        salesOrder(PLANT, DECK, 100, 3);
        salesOrder(PLANT, DECK, 100, 3);
        rule(RULE, PLANTS, 1, MrpRuleInForce.SETTING_USE_ALT_RES, "Y", MrpRuleInForce.SETTING_SPLIT_ALT_RES, "Y");
        Map<String, Object> result = plant(UNCONSTRAINED, true);
        assertTrue(messages(result).contains(MrpRuleInForce.SETTING_USE_ALT_RES)
                && messages(result).contains(MrpRuleInForce.SETTING_SPLIT_ALT_RES), messages(result));
        List<GenericValue> decks = rows(PLANT, "INTERNAL_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_PROPOSED");
        assertEquals(2, decks.size());
        for (GenericValue deck : decks) {
            assertTrue(EntityQuery.use(delegator()).from("RequirementFixedAsset").where("requirementId",
                    deck.getString("requirementId"), "fixedAssetId", ALT_MACHINE).queryList().isEmpty(),
                    "never on the alternate");
        }
    }

    /** Case 6: the supplier's minimum order quantity is applied, where the classic run proposes the need itself. */
    @Test
    @Order(6)
    public void testTheSupplierMinimumIsApplied() throws Exception {
        stock(PLANT, BUY01, 0, 0, 0);
        salesOrder(PLANT, BUY01, 107, 10);
        untrackedDelegator().storeByCondition("SupplierProduct", UtilMisc.toMap("minimumOrderQuantity",
                new BigDecimal("500")), EntityCondition.makeCondition("productId", BUY01));
        rule(RULE, PLANTS, 1);
        plant(UNCONSTRAINED, true);
        List<GenericValue> checked = rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_PROPOSED");
        assertEquals(1, checked.size());
        assertQuantity("bought at the supplier's minimum", 500, checked.get(0).getBigDecimal("quantity"));
        plant(UNCONSTRAINED, false);
        List<GenericValue> classic = rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, null, "REQ_PROPOSED");
        assertEquals(1, classic.size());
        assertQuantity("the classic run is unchanged", 107, classic.get(0).getBigDecimal("quantity"));
    }

    /** Case 7: the box with Constrained is refused, and so is a rule without the box; nothing is written. */
    @Test
    @Order(7)
    public void testBothRefusals() throws Exception {
        stock(PLANT, BUY01, 0, 0, 0);
        salesOrder(PLANT, BUY01, 30, 10);
        rule(RULE, PLANTS, 1);
        assertTrue(ServiceUtil.isError(runPlant(CONSTRAINED, true, null, false)), "the box with Constrained");
        assertTrue(ServiceUtil.isError(runPlant(UNCONSTRAINED, false, RULE, false)), "a rule without the box");
        assertTrue(EntityQuery.use(delegator()).from("Requirement").where("facilityId", PLANT).queryList().isEmpty(),
                "no requirement written");
        assertTrue(EntityQuery.use(delegator()).from("MrpRun").where("facilityId", PLANT).queryList().isEmpty(),
                "no run recorded");
    }

    /** Case 8: a simulation with the box writes simulated requirements under its own key and leaves the proposed plan. */
    @Test
    @Order(8)
    public void testACheckedSimulation() throws Exception {
        stock(PLANT, BUY01, 0, 0, 0);
        salesOrder(PLANT, BUY01, 30, 10);
        rule(RULE, PLANTS, 1);
        plant(UNCONSTRAINED, true);
        String proposedId = rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_PROPOSED").get(0)
                .getString("requirementId");
        Map<String, Object> result = runPlant(UNCONSTRAINED, true, null, true);
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
        assertEquals(1, rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_SIMULATED").size());
        List<GenericValue> proposed = rows(PLANT, "PRODUCT_REQUIREMENT", UNCONSTRAINED, RULE, "REQ_PROPOSED");
        assertEquals(1, proposed.size());
        assertEquals(proposedId, proposed.get(0).getString("requirementId"), "the proposed plan is untouched");
    }

    /** Case 9: the engine default cannot be changed, so a plan recorded under it always means the engine's order. */
    @Test
    @Order(9)
    public void testTheEngineDefaultCannotBeChanged() throws Exception {
        String ruleId = MrpRuleInForce.ENGINE_DEFAULT_RULE_ID;
        assertTrue(ServiceUtil.isError(getDispatcher().runSync("updateMrpRule", UtilMisc.toMap("mrpRuleId", ruleId,
                "ruleName", "Changed", "userLogin", userLogin()))), "renamed");
        assertTrue(ServiceUtil.isError(getDispatcher().runSync("createMrpRuleSetting", UtilMisc.toMap(
                "mrpRuleId", ruleId, "settingEnumId", MrpRuleInForce.SETTING_GENERATE_TRANSFERS, "settingValue", "Y",
                "userLogin", userLogin()))), "given a setting");
        GenericValue rule = EntityQuery.use(delegator()).from("MrpRule").where("mrpRuleId", ruleId).queryOne();
        assertNotNull(rule, "the engine default is seeded");
        assertEquals("Engine default", rule.getString("ruleName"));
        assertTrue(EntityQuery.use(delegator()).from("MrpRuleSetting").where("mrpRuleId", ruleId).queryList()
                .isEmpty(), "it carries no setting");
    }
}
