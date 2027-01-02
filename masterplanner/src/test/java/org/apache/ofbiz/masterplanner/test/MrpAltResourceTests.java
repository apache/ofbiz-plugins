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
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * The alternate and simultaneous resources of a routing task in the Constrained run (the cases of the ticket, by
 * TCASE number). The plate of the cases is made from a blank, stocked in plenty, on one routing task on press P1 at
 * 60 seconds a plate; P2 is its alternate at 80 seconds a plate; DIE1 and DIE2 are dies.
 *
 * <p>Every case builds and removes its own MRPXF_ fixture. Calendars are chosen so the outcome does not depend on the
 * day or the hour the suite runs: P1 working one hour a weekday cannot make five hours of work in three calendar
 * days, and three calendar days always hold a whole eight-hour weekday for P2.</p>
 */
@JunitJupiterTest
public class MrpAltResourceTests extends MrpTransferFixture {

    private static final String PLATE = PREFIX + "PLATE";
    private static final String BLANK = PREFIX + "BLANK";
    private static final String OTHER = PREFIX + "OTHER";
    private static final String ROUTING = PREFIX + "ROU";
    private static final String TASK = PREFIX + "TSK";
    private static final String P1 = PREFIX + "P1";
    private static final String P2 = PREFIX + "P2";
    private static final String DIE1 = PREFIX + "DIE1";
    private static final String DIE2 = PREFIX + "DIE2";
    private static final String RULE_ON = PREFIX + "ALT_ON";
    private static final String CAL_1H = PREFIX + "CAL_1H";
    private static final String CAL_8H = PREFIX + "CAL_8H";
    private static final String CAL_PM = PREFIX + "CAL_PM";
    private static final String CAL_WEEKEND = PREFIX + "CAL_WE";
    private static final String CAL_2H_DAILY = PREFIX + "CAL_2HD";
    private static final String CAL_8H_DAILY = PREFIX + "CAL_8HD";
    private static final String CAL_10H_DAILY = PREFIX + "CAL_10HD";
    private static final String[] EVERY_DAY = {"monday", "tuesday", "wednesday", "thursday", "friday", "saturday",
        "sunday"};
    private static final String ALTERNATE = "FA_ASSOC_ALTERNATE";
    private static final String SIMULTANEOUS = "FA_ASSOC_SIMULT";
    private static final long HOUR = 3600000L;

    // ---- the fixture ---------------------------------------------------------------------------------------

    private void calendar(String id, String startTime, long capacityMillis, String... days)
            throws GenericEntityException {
        Map<String, Object> week = UtilMisc.toMap("calendarWeekId", id, "description", id);
        for (String day : days) {
            week.put(day + "StartTime", Time.valueOf(startTime));
            week.put(day + "Capacity", (double) capacityMillis);
        }
        untrackedDelegator().create("TechDataCalendarWeek", week);
        create("TechDataCalendar", "calendarId", id, "calendarWeekId", id, "description", id);
    }

    private void asset(String id, String calendarId) throws GenericEntityException {
        create("FixedAsset", "fixedAssetId", id, "fixedAssetTypeId", "EQUIPMENT", "fixedAssetName", id,
                "calendarId", calendarId, "locatedAtFacilityId", PLANT);
    }

    /** The plate, made from the blank on one task on P1 at 60 s a plate, and the four calendars; P1 on the one given. */
    private void plate(String p1Calendar) throws GenericEntityException {
        String[] weekdays = {"monday", "tuesday", "wednesday", "thursday", "friday"};
        calendar(CAL_1H, "08:30:00", HOUR, weekdays);
        calendar(CAL_8H, "08:30:00", 8L * HOUR, weekdays);
        calendar(CAL_PM, "12:30:00", 4L * HOUR, weekdays);
        calendar(CAL_WEEKEND, "08:30:00", 8L * HOUR, "saturday", "sunday");
        asset(P1, p1Calendar);
        product(PLATE, "FINISHED_GOOD", 0L);
        product(BLANK, "RAW_MATERIAL", 1L);
        supplier(BLANK, 3);
        create("ProductAssoc", "productId", PLATE, "productIdTo", BLANK, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-1), "quantity", BigDecimal.ONE);
        stock(PLANT, BLANK, 100000, 0, 0);
        stock(PLANT, PLATE, 0, 0, 0);
        create("WorkEffort", "workEffortId", ROUTING, "workEffortTypeId", "ROUTING", "currentStatusId", "ROU_ACTIVE",
                "workEffortName", ROUTING);
        create("WorkEffortGoodStandard", "workEffortId", ROUTING, "productId", PLATE,
                "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE", "fromDate", days(-1));
        create("WorkEffort", "workEffortId", TASK, "workEffortTypeId", "ROU_TASK", "currentStatusId", "ROU_ACTIVE",
                "workEffortName", TASK, "fixedAssetId", P1, "estimatedSetupMillis", 0d,
                "estimatedMilliSeconds", 60000d);
        create("WorkEffortAssoc", "workEffortIdFrom", ROUTING, "workEffortIdTo", TASK,
                "workEffortAssocTypeId", "ROUTING_COMPONENT", "sequenceNum", 10L, "fromDate", days(-1));
    }

    private void row(String from, String to, String type, Long sequenceNum, Double perUnitMillis)
            throws GenericEntityException {
        create("WorkEffortFixedAssetAssoc", "workEffortId", TASK, "fixedAssetId", from, "fixedAssetIdTo", to,
                "fixedAssetAssocTypeId", type, "fromDate", days(-1), "sequenceNum", sequenceNum,
                "estimatedMilliSeconds", perUnitMillis);
    }

    private void useAlternates() throws GenericEntityException {
        rule(RULE_ON, PLANTS, 1, "MRS_USE_ALT_RES", "Y");
    }

    private void useAlternates(String split) throws GenericEntityException {
        rule(RULE_ON, PLANTS, 1, "MRS_USE_ALT_RES", "Y", "MRS_SPLIT_ALT_RES", split);
    }

    /**
     * P1 and P2 both working two hours every day, P2 the alternate at 80 seconds a plate, and 800 plates due in five
     * days. Five days hold 600 plates on P1 and 450 on P2, so neither makes the date alone and both together do,
     * whatever the day and the hour the suite runs.
     */
    private void sharedPresses(String split) throws Exception {
        calendar(CAL_2H_DAILY, "08:30:00", 2L * HOUR, EVERY_DAY);
        plate(CAL_2H_DAILY);
        asset(P2, CAL_2H_DAILY);
        row(P1, P2, ALTERNATE, 1L, 80000d);
        useAlternates(split);
        salesOrder(PLANT, PLATE, 800, 5);
        runAlone(PLANT);
    }

    /** The one proposed production requirement at the plant. */
    private GenericValue plateRequirement() throws GenericEntityException {
        List<GenericValue> rows = proposedRows(PLANT, "INTERNAL_REQUIREMENT");
        assertEquals(1, rows.size(), "one production requirement");
        return rows.get(0);
    }

    /** A requirement's planned resources, the machine (no type, or the alternate) before the simultaneous ones. */
    private List<GenericValue> resources(GenericValue requirement) throws GenericEntityException {
        // Sorted here, not by the query: the machine's row has no type, and the database puts nulls last.
        List<GenericValue> rows = new ArrayList<>(EntityQuery.use(delegator()).from("RequirementFixedAsset")
                .where("requirementId", requirement.getString("requirementId"))
                .orderBy("fixedAssetId").queryList());
        rows.sort(Comparator.comparing(row -> SIMULTANEOUS.equals(row.getString("fixedAssetAssocTypeId"))));
        return rows;
    }

    private static boolean late(GenericValue peg) {
        return "Y".equals(peg.getString("isLate"));
    }

    // ---- the cases -----------------------------------------------------------------------------------------

    /** TCASE-1: with the rule's switch off, the alternate is ignored and the order goes Late on the primary. */
    @Test
    @Order(1)
    public void testSwitchOffIgnoresAlternates() throws Exception {
        plate(CAL_1H);
        asset(P2, CAL_8H);
        row(P1, P2, ALTERNATE, 1L, 80000d);
        salesOrder(PLANT, PLATE, 300, 3);
        runAlone(PLANT);
        GenericValue requirement = plateRequirement();
        List<GenericValue> rows = resources(requirement);
        assertEquals(1, rows.size());
        assertEquals(P1, rows.get(0).getString("fixedAssetId"));
        assertNull(rows.get(0).getString("fixedAssetAssocTypeId"));
        assertTrue(late(pegOf(requirement)), "late on P1");
    }

    /** TCASE-2: the primary is kept whenever it makes the date, even with an alternate free. */
    @Test
    @Order(2)
    public void testPrimaryKeptWhenOnTime() throws Exception {
        plate(CAL_1H);
        asset(P2, CAL_8H);
        row(P1, P2, ALTERNATE, 1L, 80000d);
        useAlternates();
        salesOrder(PLANT, PLATE, 100, 6);
        runAlone(PLANT);
        GenericValue requirement = plateRequirement();
        assertEquals(P1, resources(requirement).get(0).getString("fixedAssetId"));
        assertFalse(late(pegOf(requirement)), "on time");
    }

    /** TCASE-3: the primary cannot make the date, so the whole task moves to the alternate and is on time. */
    @Test
    @Order(3)
    public void testAlternateWhenPrimaryFull() throws Exception {
        plate(CAL_1H);
        asset(P2, CAL_8H);
        row(P1, P2, ALTERNATE, 1L, 80000d);
        useAlternates();
        salesOrder(PLANT, PLATE, 300, 3);
        runAlone(PLANT);
        GenericValue requirement = plateRequirement();
        List<GenericValue> rows = resources(requirement);
        assertEquals(1, rows.size());
        assertEquals(P2, rows.get(0).getString("fixedAssetId"));
        assertEquals(ALTERNATE, rows.get(0).getString("fixedAssetAssocTypeId"));
        assertFalse(late(pegOf(requirement)), "on time on P2");
    }

    /** TCASE-4: the alternate books its own time: 300 plates at 80 seconds is 24,000,000 ms. */
    @Test
    @Order(4)
    public void testAlternateBooksItsOwnTime() throws Exception {
        testAlternateWhenPrimaryFull();
        GenericValue row = resources(plateRequirement()).get(0);
        assertEquals(24000000d, row.getDouble("estimatedMilliSeconds"), 1d);
    }

    /**
     * TCASE-5: neither makes the date; the one finishing earlier is kept. On the same one-hour calendar, P1 needs
     * five hours and P2 seven, so P1 is kept, Late.
     */
    @Test
    @Order(5)
    public void testNoOptionOnTimeTakesTheEarliest() throws Exception {
        plate(CAL_1H);
        asset(P2, CAL_1H);
        row(P1, P2, ALTERNATE, 1L, 80000d);
        useAlternates();
        salesOrder(PLANT, PLATE, 300, 3);
        runAlone(PLANT);
        GenericValue requirement = plateRequirement();
        assertEquals(P1, resources(requirement).get(0).getString("fixedAssetId"));
        assertTrue(late(pegOf(requirement)), "late");
    }

    /** TCASE-6: DIE1 works afternoons only, so P1's work lands in an afternoon, with DIE1 held for the same window. */
    @Test
    @Order(6)
    public void testCompanionHeldForTheSameWindow() throws Exception {
        plate(CAL_8H);
        asset(DIE1, CAL_PM);
        row(P1, DIE1, SIMULTANEOUS, null, null);
        salesOrder(PLANT, PLATE, 60, 6);
        runAlone(PLANT);
        List<GenericValue> rows = resources(plateRequirement());
        assertEquals(2, rows.size());
        GenericValue machine = rows.get(0);
        GenericValue die = rows.get(1);
        assertEquals(P1, machine.getString("fixedAssetId"));
        assertEquals(DIE1, die.getString("fixedAssetId"));
        assertEquals(SIMULTANEOUS, die.getString("fixedAssetAssocTypeId"));
        assertEquals(machine.getTimestamp("estimatedStartDate"), die.getTimestamp("estimatedStartDate"));
        assertEquals(machine.getTimestamp("estimatedCompletionDate"), die.getTimestamp("estimatedCompletionDate"));
        Calendar start = Calendar.getInstance();
        start.setTime(die.getTimestamp("estimatedStartDate"));
        assertTrue(start.get(Calendar.HOUR_OF_DAY) >= 12, "starts in the afternoon: " + start.getTime());
    }

    /** TCASE-7: DIE1 never works when P1 does, so its alternate DIE2 is held instead (switch on). */
    @Test
    @Order(7)
    public void testCompanionAlternate() throws Exception {
        plate(CAL_8H);
        asset(DIE1, CAL_WEEKEND);
        asset(DIE2, CAL_8H);
        row(P1, DIE1, SIMULTANEOUS, null, null);
        row(DIE1, DIE2, ALTERNATE, 1L, null);
        useAlternates();
        salesOrder(PLANT, PLATE, 60, 6);
        runAlone(PLANT);
        List<GenericValue> rows = resources(plateRequirement());
        assertEquals(2, rows.size());
        assertEquals(DIE2, rows.get(1).getString("fixedAssetId"));
        assertEquals(SIMULTANEOUS, rows.get(1).getString("fixedAssetAssocTypeId"));
    }

    /**
     * TCASE-8: P1 needs DIE1, which never works when P1 does; P2 has no row for DIE1, so it runs alone. Nothing is
     * inherited from the primary.
     */
    @Test
    @Order(8)
    public void testNothingInheritedFromThePrimary() throws Exception {
        plate(CAL_8H);
        asset(P2, CAL_8H);
        asset(DIE1, CAL_WEEKEND);
        row(P1, P2, ALTERNATE, 1L, 80000d);
        row(P1, DIE1, SIMULTANEOUS, null, null);
        useAlternates();
        salesOrder(PLANT, PLATE, 60, 6);
        runAlone(PLANT);
        List<GenericValue> rows = resources(plateRequirement());
        assertEquals(1, rows.size());
        assertEquals(P2, rows.get(0).getString("fixedAssetId"));
    }

    /**
     * TCASE-9: an open Production Run on P2 holds DIE1 for its 40 hours of work, five weekdays from now; the new order
     * needs DIE1 beside P1 within three days, so it cannot have it in time and goes Late, though P1 itself is free.
     */
    @Test
    @Order(9)
    public void testOpenRunHoldsItsAssignedResources() throws Exception {
        plate(CAL_8H);
        asset(P2, CAL_8H);
        asset(DIE1, CAL_8H);
        row(P1, DIE1, SIMULTANEOUS, null, null);
        product(OTHER, "FINISHED_GOOD", 0L);
        String run = PREFIX + "RUN";
        String runTask = PREFIX + "RUNTSK";
        create("WorkEffort", "workEffortId", run, "workEffortTypeId", "PROD_ORDER_HEADER",
                "currentStatusId", "PRUN_DOC_PRINTED", "facilityId", PLANT, "quantityToProduce", new BigDecimal("2400"),
                "estimatedStartDate", now(), "workEffortName", run);
        create("WorkEffortGoodStandard", "workEffortId", run, "productId", OTHER,
                "workEffortGoodStdTypeId", "PRUN_PROD_DELIV", "statusId", "WEGS_CREATED", "fromDate", days(-1),
                "estimatedQuantity", 2400d);
        create("WorkEffort", "workEffortId", runTask, "workEffortTypeId", "PROD_ORDER_TASK",
                "currentStatusId", "PRUN_DOC_PRINTED", "workEffortParentId", run, "fixedAssetId", P2,
                "estimatedSetupMillis", 0d, "estimatedMilliSeconds", 60000d, "estimatedStartDate", now(),
                "priority", 10L, "workEffortName", runTask);
        create("WorkEffortFixedAssetAssign", "workEffortId", runTask, "fixedAssetId", P2, "fromDate", days(-1),
                "statusId", "FA_ASGN_ASSIGNED");
        create("WorkEffortFixedAssetAssign", "workEffortId", runTask, "fixedAssetId", DIE1, "fromDate", days(-1),
                "statusId", "FA_ASGN_ASSIGNED");
        salesOrder(PLANT, PLATE, 60, 3);
        runAlone(PLANT);
        GenericValue requirement = plateRequirement();
        List<GenericValue> rows = resources(requirement);
        assertEquals(DIE1, rows.get(1).getString("fixedAssetId"));
        assertTrue(late(pegOf(requirement)), "DIE1 is held by the open run until after the need");
    }

    /**
     * TCASE-10: approving a requirement planned on P2 gives a Production Run whose task runs on P2 at P2's own time,
     * with P2 assigned to it for the planned window.
     */
    @Test
    @Order(10)
    public void testCarriedOntoTheProductionRun() throws Exception {
        testAlternateWhenPrimaryFull();
        GenericValue requirement = plateRequirement();
        GenericValue planned = resources(requirement).get(0);
        Map<String, Object> out = getDispatcher().runSync("updateRequirement", UtilMisc.toMap("requirementId",
                requirement.getString("requirementId"), "requirementTypeId", "INTERNAL_REQUIREMENT",
                "statusId", "REQ_APPROVED", "userLogin", userLogin()));
        assertFalse(ServiceUtil.isError(out), ServiceUtil.getErrorMessage(out));
        GenericValue made = EntityQuery.use(delegator()).from("WorkEffortGoodStandard")
                .where("productId", PLATE, "workEffortGoodStdTypeId", "PRUN_PROD_DELIV").queryFirst();
        assertNotNull(made, "a Production Run was made");
        String productionRunId = made.getString("workEffortId");
        try {
            GenericValue task = EntityQuery.use(delegator()).from("WorkEffort")
                    .where("workEffortParentId", productionRunId, "workEffortTypeId", "PROD_ORDER_TASK").queryFirst();
            assertEquals(P2, task.getString("fixedAssetId"));
            assertEquals(80000d, task.getDouble("estimatedMilliSeconds"), 0.5d);
            List<GenericValue> assigned = EntityQuery.use(delegator()).from("WorkEffortFixedAssetAssign")
                    .where("workEffortId", task.getString("workEffortId")).queryList();
            assertEquals(1, assigned.size());
            assertEquals(P2, assigned.get(0).getString("fixedAssetId"));
            assertEquals("FA_ASGN_ASSIGNED", assigned.get(0).getString("statusId"));
            assertEquals(planned.getTimestamp("estimatedStartDate"), assigned.get(0).getTimestamp("fromDate"));
        } finally {
            removeProductionRun(productionRunId);
        }
    }

    /**
     * TCASE-12: with splitting on, the 800 plates are shared: one requirement, booked on P1 and on P2, each at its
     * own time per plate, the two shares making the 800, on time.
     */
    @Test
    @Order(11)
    public void testSplitSharesThePrimaryAndTheAlternate() throws Exception {
        sharedPresses("Y");
        GenericValue requirement = plateRequirement();
        List<GenericValue> rows = resources(requirement);
        assertEquals(2, rows.size());
        GenericValue primary = P1.equals(rows.get(0).getString("fixedAssetId")) ? rows.get(0) : rows.get(1);
        GenericValue alternate = primary == rows.get(0) ? rows.get(1) : rows.get(0);
        assertEquals(P1, primary.getString("fixedAssetId"));
        assertNull(primary.getString("fixedAssetAssocTypeId"));
        assertEquals(P2, alternate.getString("fixedAssetId"));
        assertEquals(ALTERNATE, alternate.getString("fixedAssetAssocTypeId"));
        double plates = primary.getDouble("estimatedMilliSeconds") / 60000d
                + alternate.getDouble("estimatedMilliSeconds") / 80000d;
        assertEquals(800d, plates, 0.01d);
        assertFalse(late(pegOf(requirement)), "on time when shared");
    }

    /** TCASE-13: with splitting off, the same 800 plates stay whole on one press, Late. */
    @Test
    @Order(12)
    public void testWithoutSplittingTheOrderStaysOnOnePress() throws Exception {
        sharedPresses("N");
        GenericValue requirement = plateRequirement();
        assertEquals(1, resources(requirement).size());
        assertTrue(late(pegOf(requirement)), "late on one press");
    }

    /**
     * TCASE-14: approving a shared requirement gives one Production Run whose task stays on P1 at P1's time, with P1
     * and P2 both assigned to it.
     */
    @Test
    @Order(13)
    public void testSharedRequirementApprovedOntoOneRun() throws Exception {
        sharedPresses("Y");
        GenericValue requirement = plateRequirement();
        Map<String, Object> out = getDispatcher().runSync("updateRequirement", UtilMisc.toMap("requirementId",
                requirement.getString("requirementId"), "requirementTypeId", "INTERNAL_REQUIREMENT",
                "statusId", "REQ_APPROVED", "userLogin", userLogin()));
        assertFalse(ServiceUtil.isError(out), ServiceUtil.getErrorMessage(out));
        GenericValue made = EntityQuery.use(delegator()).from("WorkEffortGoodStandard")
                .where("productId", PLATE, "workEffortGoodStdTypeId", "PRUN_PROD_DELIV").queryFirst();
        assertNotNull(made, "a Production Run was made");
        String productionRunId = made.getString("workEffortId");
        try {
            GenericValue task = EntityQuery.use(delegator()).from("WorkEffort")
                    .where("workEffortParentId", productionRunId, "workEffortTypeId", "PROD_ORDER_TASK").queryFirst();
            assertEquals(P1, task.getString("fixedAssetId"));
            assertEquals(60000d, task.getDouble("estimatedMilliSeconds"), 0.5d);
            List<String> assigned = EntityQuery.use(delegator()).from("WorkEffortFixedAssetAssign")
                    .where("workEffortId", task.getString("workEffortId")).orderBy("fixedAssetId")
                    .getFieldList("fixedAssetId");
            assertEquals(List.of(P1, P2), assigned);
        } finally {
            removeProductionRun(productionRunId);
        }
    }

    /**
     * TCASE-15: P1 works ten hours a day and its die DIE1 eight. The 600 plates, ten hours of work, are booked inside
     * the hours DIE1 works, on time, instead of being refused for the two hours DIE1 is not there.
     */
    @Test
    @Order(14)
    public void testMachineWorksItsDiesHours() throws Exception {
        calendar(CAL_10H_DAILY, "08:30:00", 10L * HOUR, EVERY_DAY);
        calendar(CAL_8H_DAILY, "08:30:00", 8L * HOUR, EVERY_DAY);
        plate(CAL_10H_DAILY);
        asset(DIE1, CAL_8H_DAILY);
        row(P1, DIE1, SIMULTANEOUS, null, null);
        salesOrder(PLANT, PLATE, 600, 3);
        runAlone(PLANT);
        GenericValue requirement = plateRequirement();
        List<GenericValue> rows = resources(requirement);
        assertEquals(2, rows.size());
        assertEquals(P1, rows.get(0).getString("fixedAssetId"));
        assertEquals(DIE1, rows.get(1).getString("fixedAssetId"));
        assertFalse(late(pegOf(requirement)), "on time inside the die's hours");
    }

    /**
     * TCASE-11: the Unconstrained run reads none of the rows and records no planned resources, even with the switch
     * on. It is run on the plant's group, since the classic engine run on a single facility clears every facility.
     * The classic engine reads only reserved sales orders, so its demand here is the plate's minimum stock.
     */
    @Test
    @Order(15)
    public void testUnconstrainedUnchanged() throws Exception {
        plate(CAL_1H);
        asset(P2, CAL_8H);
        row(P1, P2, ALTERNATE, 1L, 80000d);
        useAlternates();
        untrackedDelegator().storeByCondition("ProductFacility", UtilMisc.toMap("minimumStock", new BigDecimal("300")),
                EntityCondition.makeCondition(UtilMisc.toMap("productId", PLATE, "facilityId", PLANT)));
        Map<String, Object> out = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityGroupId", PLANTS,
                "mrpMode", "MRP_UNCONSTRAINED", "userLogin", userLogin()));
        assertFalse(ServiceUtil.isError(out), ServiceUtil.getErrorMessage(out));
        List<GenericValue> made = EntityQuery.use(delegator()).from("Requirement")
                .where("facilityId", PLANT, "productId", PLATE, "mrpModeEnumId", "MRP_UNCONSTRAINED").queryList();
        assertFalse(made.isEmpty(), "the classic plan makes the plate");
        for (GenericValue requirement : made) {
            assertTrue(resources(requirement).isEmpty());
        }
    }
}
