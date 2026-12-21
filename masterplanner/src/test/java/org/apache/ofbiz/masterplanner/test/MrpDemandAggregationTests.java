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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.DelegatorFactory;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.apache.ofbiz.testtools.JupiterTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * The cases of OFBIZ-13788, demand aggregation, end to end on a plant and a small network of the suite's own, built
 * and removed by each case under the MRPAGG_ prefix through the untracked delegator, so nothing is attached to an
 * existing facility and a leaked row is never planned by anyone else's run.
 *
 * <p>MRPAGG_PLANT ships on a weekday calendar from 08:30 and makes the skateboard on AMC, on the same calendar, from a
 * deck it makes from a veneer it buys. The engine plans from the clock, so every date is a weekday found from the
 * case's own start; the cases that need the run itself on a given weekday (CASE-4, CASE-6) are unit tests of
 * {@code MrpBatchBuckets}.</p>
 */
@JunitJupiterTest
public final class MrpDemandAggregationTests implements JupiterTestHelper {

    private static final String PREFIX = "MRPAGG_";
    private static final String PLANT = PREFIX + "PLANT";
    private static final String PLANT2 = PREFIX + "PLANT2";
    private static final String DC = PREFIX + "DC";
    private static final String S1 = PREFIX + "S1";
    private static final String S3 = PREFIX + "S3";
    private static final String GROUP = PREFIX + "GRP";
    private static final String ORG = PREFIX + "ORG";
    private static final String SUPPLIER = PREFIX + "SUPPLIER";
    /** Weekdays from 08:30 for eight hours: the plant's SHIPPING calendar and AMC's. */
    private static final String CALENDAR = PREFIX + "WEEKDAYS";
    private static final String AMC = PREFIX + "AMC";
    private static final String ROUTING = PREFIX + "ROU";
    private static final String TASK = PREFIX + "ROU_AMC";
    /** Made on AMC from one deck. */
    private static final String SKATE = PREFIX + "SKATE";
    /** Made, with no routing, from one veneer; none on hand. */
    private static final String DECK = PREFIX + "DECK";
    /** Bought in three days; plenty on hand. */
    private static final String VENEER = PREFIX + "VENEER";
    /** Made, with no routing, from one LIMITED. */
    private static final String BOARD = PREFIX + "BOARD";
    /** 80 on hand and no supplier: all the BOARD that can be made. */
    private static final String LIMITED = PREFIX + "LIMITED";
    /** Bought, with no supplier; 50 on hand. */
    private static final String PART = PREFIX + "PART";
    /** Bought in three days; moved between the DC and the stores. */
    private static final String ITEM = PREFIX + "ITEM";
    private static final String RULE = PREFIX + "RULE";
    private static final String RULE2 = PREFIX + "RULE2";
    private static final String ENUM = "MRS_DMD_AGGR_ENUM";
    private static final String LADDER = "MRS_DMD_EVT_TYPE";
    private static final String CONSTRAINED = "MRP_CONSTRAINED";
    private static final int HORIZON_DAYS = 60;
    private static final long WORKDAY_MILLIS = 8L * 60L * 60L * 1000L;

    private Delegator delegator;
    private Timestamp now;

    @BeforeEach
    protected void setUp() throws Exception {
        delegator = getDelegator();
        now = UtilDateTime.nowTimestamp();
        removeFixture();
        factory();
    }

    @AfterEach
    protected void tearDown() throws Exception {
        removeFixture();
    }

    /**
     * CASE-17: periods that are not a whole number of 1 or more, periods with MRP_AGGR_NONE or on another setting, and a
     * value of MRS_DMD_AGGR_ENUM the engine does not know are refused when saved, each naming the value; empty periods
     * are saved as none, which means 1.
     */
    @Test
    @Order(1)
    public void testAnAggregationValueTheEngineCannotUseIsRefusedOnSave() throws Exception {
        rule(RULE, null);
        assertRefused(save(RULE, ENUM, "MRP_AGGR_DAY", "0", null), "not 0");
        assertRefused(save(RULE, ENUM, "MRP_AGGR_DAY", "1.5", null), "not 1.5");
        String day = saved(save(RULE, ENUM, "MRP_AGGR_DAY", "2", null));
        assertEquals("2", setting(RULE, day).getString("qualifierValue"));
        assertRefused(save(RULE, ENUM, "MRP_AGGR_NONE", "2", null), "MRP_AGGR_NONE takes no qualifier value");
        assertRefused(save(RULE, "MRS_DATED_DMD_FIRST", "Y", "2", null), "MRS_DATED_DMD_FIRST Y takes no qualifier value");
        assertRefused(save(RULE, ENUM, "MRP_AGGR_MONTH", null, null), "MRP_AGGR_MONTH");
        String week = saved(save(RULE, ENUM, "MRP_AGGR_WEEK", "", null));
        assertNull(setting(RULE, week).getString("qualifierValue"));
    }

    /**
     * CASE-17, dated: each row carries its own periods, so a change from a date stands alone. A row changed to another
     * value keeps its periods, which must fit that value. NONE from day 30 is saved after DAY with periods 2 from day
     * 20, and a row with periods can be deleted or expired, where two paired settings were refused. A row not yet in
     * force is corrected in place, and withdrawn when replaced or expired, as for every setting.
     */
    @Test
    @Order(2)
    public void testADatedChangeKeepsThePeriodsOfItsRow() throws Exception {
        rule(RULE, null);
        saved(save(RULE, ENUM, "MRP_AGGR_NONE", null, null));
        String week = saved(save(RULE, ENUM, "MRP_AGGR_WEEK", "2", days(20)));
        assertRefused(call("updateMrpRuleSetting", "mrpRuleId", RULE, "mrpRuleSettingSeqId", week,
                "settingValue", "MRP_AGGR_NONE"), "MRP_AGGR_NONE takes no qualifier value");
        String day = saved(call("updateMrpRuleSetting", "mrpRuleId", RULE, "mrpRuleSettingSeqId", week,
                "settingValue", "MRP_AGGR_DAY"));
        assertEquals("MRP_AGGR_DAY", setting(RULE, day).getString("settingValue"));
        assertEquals("2", setting(RULE, day).getString("qualifierValue"));
        saved(save(RULE, ENUM, "MRP_AGGR_NONE", null, days(30)));
        assertNull(setting(RULE, day), "the DAY row, not yet in force, is withdrawn");
        String week3 = saved(save(RULE, ENUM, "MRP_AGGR_WEEK", "3", days(40)));
        saved(call("deleteMrpRuleSetting", "mrpRuleId", RULE, "mrpRuleSettingSeqId", week3));
        assertNull(setting(RULE, week3));
        String day3 = saved(save(RULE, ENUM, "MRP_AGGR_DAY", "3", days(40)));
        saved(call("expireMrpRuleSetting", "mrpRuleId", RULE, "mrpRuleSettingSeqId", day3,
                "effectiveFromDate", days(50)));
        assertNull(setting(RULE, day3), "expiring a row not yet in force withdraws it");
    }

    /** CASE-1: without MRS_DMD_AGGR_ENUM, and with it at MRP_AGGR_NONE, two orders on one day get a requirement each. */
    @Test
    @Order(3)
    public void testWithoutTheSettingEveryDemandKeepsItsOwnRequirement() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY, 0, 0);
        String soA = salesOrder(PLANT, SKATE, 60, wednesday);
        String soB = salesOrder(PLANT, SKATE, 50, wednesday);
        rule(RULE, PLANT);
        runAlone(PLANT);
        String expected = "50 " + soB + "=50\n60 " + soA + "=60";
        assertEquals(expected, plan(PLANT, SKATE));
        settingRow(RULE, "01", ENUM, "MRP_AGGR_NONE", null, null, days(-1), null);
        runAlone(PLANT);
        assertEquals(expected, plan(PLANT, SKATE));
    }

    /**
     * CASE-2: two orders wanted on one Wednesday at 00:00 become one requirement for 110, ready by then, with a peg
     * each carrying its own date.
     */
    @Test
    @Order(4)
    public void testTwoOrdersDueOnOneDayBecomeOneBatch() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY, 0, 0);
        String soA = salesOrder(PLANT, SKATE, 60, wednesday);
        String soB = salesOrder(PLANT, SKATE, 50, wednesday);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("110 " + soA + "=60 " + soB + "=50", plan(PLANT, SKATE));
        GenericValue skate = requirements(PLANT, SKATE).get(0);
        assertFalse(skate.getTimestamp("requiredByDate").after(wednesday), "ready by Wednesday 00:00");
        for (GenericValue peg : pegs(skate)) {
            assertEquals(wednesday.getTime(), peg.getTimestamp("idealRequiredByDate").getTime());
            assertEquals("N", peg.getString("isLate"));
        }
    }

    /**
     * CASE-18, a run of the facility alone: periods of "x" loaded as data fail the run before anything is wiped, naming
     * the rule and the setting, so the previous plan stays as it was, never planned with a guess such as buckets of 1.
     */
    @Test
    @Order(5)
    public void testARunWithPeriodsItCannotUseFailsAndKeepsThePreviousPlan() throws Exception {
        salesOrder(PLANT, SKATE, 60, next(DayOfWeek.WEDNESDAY, 0, 0));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY:2");
        runAlone(PLANT);
        List<String> before = requirementIds(PLANT);
        long headers = runHeaders(PLANT);
        assertFalse(before.isEmpty(), "the first run planned");
        storeSetting(RULE, ENUM, "qualifierValue", "x");
        String error = runAloneExpectingError(PLANT);
        assertTrue(error.contains(PLANT) && error.contains(RULE) && error.contains("MRP_AGGR_DAY with periods x"), error);
        assertEquals(before, requirementIds(PLANT));
        assertEquals(headers, runHeaders(PLANT));
    }

    /**
     * CASE-18, a Facility Group run: one member's periods of "x" fail the whole run, naming that member, and neither
     * member's plan changes, not even the one whose rule is fine.
     */
    @Test
    @Order(6)
    public void testAGroupRunWithARefusedMemberChangesNoPlan() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY, 0, 0);
        salesOrder(PLANT, SKATE, 60, wednesday);
        salesOrder(PLANT2, ITEM, 40, wednesday);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY:2");
        rule(RULE2, PLANT2);
        runGroup();
        List<String> plant = requirementIds(PLANT);
        List<String> plant2 = requirementIds(PLANT2);
        assertFalse(plant.isEmpty());
        assertFalse(plant2.isEmpty());
        storeSetting(RULE, ENUM, "qualifierValue", "x");
        String error = runGroupExpectingError();
        assertTrue(error.contains(PLANT) && error.contains("MRP_AGGR_DAY with periods x"), error);
        assertEquals(plant, requirementIds(PLANT));
        assertEquals(plant2, requirementIds(PLANT2));
    }

    /** CASE-18, periods beside NONE loaded as data are refused when the run starts too: there are no buckets to count. */
    @Test
    @Order(7)
    public void testPeriodsWithNoneAreRefusedWhenARunStarts() throws Exception {
        salesOrder(PLANT, SKATE, 60, next(DayOfWeek.WEDNESDAY, 0, 0));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_NONE:2");
        String error = runAloneExpectingError(PLANT);
        assertTrue(error.contains("MRP_AGGR_NONE with periods 2") && error.contains("only MRP_AGGR_DAY"), error);
        assertTrue(requirementIds(PLANT).isEmpty(), "nothing was planned");
    }

    /**
     * CASE-3: a sales order wanted Wednesday at 15:00 and a forecast from Wednesday 00:00, of which only 80 can be made,
     * merge whatever their ranks. Under the engine's own order the order is served first and the forecast is short 30;
     * ranked together they go by due time, so the forecast is served first and the order is short 30.
     */
    @Test
    @Order(8)
    public void testDemandsOfAnyRankMergeAndTheLowerRankIsShortFirst() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY, 0, 0);
        String so = salesOrder(PLANT, BOARD, 60, plusHours(wednesday, 15));
        String fc = forecast(BOARD, 50, wednesday);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("110 " + so + "=60 " + fc + "=50 short 30", plan(PLANT, BOARD));
        rule(RULE2, PLANT, ENUM, "MRP_AGGR_DAY", LADDER, "SALES_ORDER_SHIP:10", LADDER, "SALES_FORECAST:10");
        runAlone(PLANT);
        assertEquals("110 " + fc + "=50 " + so + "=60 short 30", plan(PLANT, BOARD));
    }

    /** CASE-5: a week's batch is due when its earliest order is, and each order is on time by its own date. */
    @Test
    @Order(9)
    public void testAWeekBatchIsDatedByItsEarliestOrder() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY, 0, 0);
        String soA = salesOrder(PLANT, SKATE, 60, wednesday);
        String soC = salesOrder(PLANT, SKATE, 30, plusDays(wednesday, 2));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_WEEK");
        runAlone(PLANT);
        assertEquals("90 " + soA + "=60 " + soC + "=30", plan(PLANT, SKATE));
        GenericValue batch = requirementFor(PLANT, SKATE, 90);
        assertFalse(batch.getTimestamp("requiredByDate").after(wednesday), "ready by Wednesday");
        assertEquals("NN", lateFlags(batch));
    }

    /**
     * CASE-7: an order already past due joins the first bucket - the run's first two working days - and dates the batch;
     * it is Late against its own date, the other order in the batch is not.
     */
    @Test
    @Order(10)
    public void testAPastDueDemandJoinsTheFirstBucket() throws Exception {
        LocalDate first = workingDayFrom(now.toLocalDateTime().toLocalDate());
        Timestamp second = Timestamp.valueOf(workingDayFrom(first.plusDays(1)).atTime(12, 0));
        String pastDue = salesOrder(PLANT, SKATE, 30, days(-3));
        String soT = salesOrder(PLANT, SKATE, 40, second);
        String soB = salesOrder(PLANT, SKATE, 50, next(DayOfWeek.WEDNESDAY, 0, 0));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY:2");
        runAlone(PLANT);
        assertEquals("50 " + soB + "=50\n70 " + pastDue + "=30 " + soT + "=40", plan(PLANT, SKATE));
        assertEquals("YN", lateFlags(requirementFor(PLANT, SKATE, 70)));
    }

    /** CASE-8: in day buckets the Saturday and Sunday orders are a batch of their own, apart from Friday's. */
    @Test
    @Order(11)
    public void testAWeekendIsABatchOfItsOwnInDayBuckets() throws Exception {
        Timestamp friday = next(DayOfWeek.FRIDAY, 0, 0);
        String soF = salesOrder(PLANT, SKATE, 50, friday);
        String soSat = salesOrder(PLANT, SKATE, 40, plusDays(friday, 1));
        String soSun = salesOrder(PLANT, SKATE, 20, plusDays(friday, 2));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("50 " + soF + "=50\n60 " + soSat + "=40 " + soSun + "=20", plan(PLANT, SKATE));
    }

    /** CASE-9: in week buckets the Saturday order joins the week's batch with Friday's. */
    @Test
    @Order(12)
    public void testTheWeekendFallsInsideTheWeekInWeekBuckets() throws Exception {
        Timestamp friday = next(DayOfWeek.FRIDAY, 0, 0);
        String soF = salesOrder(PLANT, SKATE, 50, friday);
        String soSat = salesOrder(PLANT, SKATE, 40, plusDays(friday, 1));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_WEEK");
        runAlone(PLANT);
        assertEquals("90 " + soF + "=50 " + soSat + "=40", plan(PLANT, SKATE));
    }

    /**
     * CASE-10: two orders on one day, 60 at 10:00 and 50 at 15:00, of which only 80 can be made: the 10:00 order gets its
     * 60, the 15:00 order is short 30, and it is Late exactly when the whole 110 would be finished after 15:00.
     */
    @Test
    @Order(13)
    public void testAShortBatchServesItsMembersByDueTime() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY, 0, 0);
        String early = salesOrder(PLANT, BOARD, 60, plusHours(wednesday, 10));
        String later = salesOrder(PLANT, BOARD, 50, plusHours(wednesday, 15));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("110 " + early + "=60 " + later + "=50 short 30", plan(PLANT, BOARD));
        GenericValue board = requirementFor(PLANT, BOARD, 110);
        String lateFlag = board.getTimestamp("requiredByDate").after(plusHours(wednesday, 15)) ? "Y" : "N";
        assertEquals(lateFlag, pegs(board).get(1).getString("isLate"));
    }

    /**
     * CASE-11: two sales orders and a forecast, all due at one moment, share too few parts (50 on hand, no supplier).
     * Ranked together they go by their fixed ids, whatever their type, and the one whose id comes last takes the
     * shortfall; under the engine's own order the orders come first, by id, and the forecast takes it.
     */
    @Test
    @Order(14)
    public void testEqualRanksAndDueTimesFallBackToTheIdNeverTheType() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY, 0, 0);
        // Each demand under its fixed id: order, ship group and item for an order; forecast and line for a forecast.
        Map<String, String> byId = new TreeMap<>();
        for (int i = 0; i < 2; i++) {
            String so = salesOrder(PLANT, PART, 30, wednesday);
            byId.put(so + "/00001/00001", so);
        }
        String fc = forecast(PART, 30, wednesday);
        byId.put(fc + "/00001", fc);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY", LADDER, "SALES_ORDER_SHIP:10", LADDER, "SALES_FORECAST:10");
        runAlone(PLANT);
        // The first by id takes 30 of the 50 on hand and has no peg, the second the other 20, the third none.
        List<String> inIdOrder = new ArrayList<>(byId.values());
        assertEquals("40 " + inIdOrder.get(1) + "=10 short 10 " + inIdOrder.get(2) + "=30 short 30", plan(PLANT, PART));
        rule(RULE2, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        List<String> orders = inIdOrder.stream().filter(id -> !id.equals(fc)).collect(Collectors.toList());
        assertEquals("40 " + orders.get(1) + "=10 short 10 " + fc + "=30 short 30", plan(PLANT, PART));
    }

    /**
     * CASE-12: the batch's deck is one requirement for 110 with a peg per order, each pointing at the batch's skateboard
     * requirement and carrying the batch's need date; the demand events stay one per order. A demand event is keyed by
     * its product, moment and type, so the orders are due at two moments of one day, each with its own event.
     */
    @Test
    @Order(15)
    public void testEachLevelGetsOneRequirementPerBatch() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY, 0, 0);
        String soA = salesOrder(PLANT, SKATE, 60, wednesday);
        String soB = salesOrder(PLANT, SKATE, 50, plusHours(wednesday, 10));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("110 " + soA + "=60 " + soB + "=50", plan(PLANT, DECK));
        String skate = requirementFor(PLANT, SKATE, 110).getString("requirementId");
        List<GenericValue> deckPegs = pegs(requirementFor(PLANT, DECK, 110));
        for (GenericValue peg : deckPegs) {
            assertEquals(skate, peg.getString("parentRequirementId"));
        }
        assertEquals(deckPegs.get(0).getTimestamp("idealRequiredByDate"), deckPegs.get(1).getTimestamp("idealRequiredByDate"));
        assertEquals(2L, events(PLANT, SKATE, "SALES_ORDER_SHIP"));
        assertEquals(1L, events(PLANT, DECK, "PROP_MANUF_O_RECP"));
    }

    /**
     * CASE-13: a week's batch of 120 due Monday cannot be ready by then, though the 20 due Monday alone could, so the
     * 20-unit order is Late and the 100 due Friday are not; in day buckets the 20 units are a batch of their own and on
     * time. AMC's speed is set from the working time left before Monday, two working days short for 120, so the case
     * does not depend on the day it runs; at that speed the 100 alone cannot be placed whole before Friday behind the
     * 20, so their own lateness in day buckets is not this case's to judge.
     */
    @Test
    @Order(16)
    public void testAnEarlierMemberCanTurnLateBecauseOfTheLaterOnes() throws Exception {
        Timestamp monday = next(DayOfWeek.MONDAY, 0, 0);
        long perUnit = (workingMillisUntil(monday) + 2L * WORKDAY_MILLIS) / 120L;
        untrackedDelegator().storeByCondition("WorkEffort", UtilMisc.toMap("estimatedSetupMillis", 0D,
                "estimatedMilliSeconds", (double) perUnit), EntityCondition.makeCondition("workEffortId", TASK));
        delegator.clearCacheLine("WorkEffort");
        String small = salesOrder(PLANT, SKATE, 20, monday);
        String large = salesOrder(PLANT, SKATE, 100, plusDays(monday, 4));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_WEEK");
        runAlone(PLANT);
        assertEquals("120 " + small + "=20 " + large + "=100", plan(PLANT, SKATE));
        assertEquals("YN", lateFlags(requirementFor(PLANT, SKATE, 120)));
        rule(RULE2, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("100 " + large + "=100\n20 " + small + "=20", plan(PLANT, SKATE));
        assertEquals("N", lateFlags(requirementFor(PLANT, SKATE, 20)));
    }

    /** CASE-14: two orders with no ship date never merge. */
    @Test
    @Order(17)
    public void testUndatedDemandNeverMerges() throws Exception {
        String soA = salesOrder(PLANT, SKATE, 60, null);
        String soB = salesOrder(PLANT, SKATE, 50, null);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("50 " + soB + "=50\n60 " + soA + "=60", plan(PLANT, SKATE));
    }

    /**
     * CASE-15: at the DC three batches. Two residuals for Store 1 and one for Store 3 share one requirement, made or
     * bought at the DC, pegged to each by its id. The DC's own sales order is a batch of its own, planned as today, so
     * it still draws on the lane from PLANT2. The surplus transfers for Store 1 and Store 3 are the third batch, which
     * raises nothing, each short what the DC cannot spare on its own transfer requirement.
     */
    @Test
    @Order(18)
    public void testTransfersAtASourceMergeAcrossDestinationsByKind() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY, 0, 0);
        lane(PLANT2, DC);
        item(PLANT2, ITEM, 12);
        // Each residual under its fixed id, the requirement id, which orders the residuals among themselves.
        Map<String, Long> residuals = new TreeMap<>();
        residuals.put(transferRequirement(S1, 10, wednesday, true), 10L);
        residuals.put(transferRequirement(S1, 20, wednesday, true), 20L);
        residuals.put(transferRequirement(S3, 15, wednesday, true), 15L);
        List<String> surpluses = List.of(transferRequirement(S1, 5, wednesday, false),
                transferRequirement(S3, 8, wednesday, false));
        String so = salesOrder(DC, ITEM, 12, wednesday);
        rule(RULE, DC, "MRS_GEN_XFER_REQ", "Y", ENUM, "MRP_AGGR_DAY");
        runAlone(DC);
        StringBuilder expected = new StringBuilder("12 " + so + "=12\n45");
        residuals.forEach((requirementId, quantity) -> expected.append(' ').append(requirementId).append('=')
                .append(quantity));
        assertEquals(expected.toString(), plan(DC, ITEM));
        // The order alone searches the DC's own lanes, as today; the residuals' batch never does.
        assertEquals("TRANSFER_REQUIREMENT", requirementFor(DC, ITEM, 12).getString("requirementTypeId"));
        assertFalse("TRANSFER_REQUIREMENT".equals(requirementFor(DC, ITEM, 45).getString("requirementTypeId")));
        for (String requirementId : surpluses) {
            GenericValue surplus = EntityQuery.use(delegator).from("Requirement").where("requirementId", requirementId)
                    .queryOne();
            assertEquals("Y", pegs(surplus).get(0).getString("isShort"), requirementId);
        }
    }

    /**
     * Minimum Stock is batched as due at the run's start: the plant's minimum of 100 skateboards joins an order already
     * past due in the first week, as one requirement for 160 with a peg each, while an order with no ship date stays a
     * requirement of its own. Week buckets, so the run's start and the past-due order share the first bucket whatever
     * day the suite runs on.
     */
    @Test
    @Order(19)
    public void testMinimumStockJoinsTheFirstBucket() throws Exception {
        minimum(PLANT, SKATE, 100);
        String pastDue = salesOrder(PLANT, SKATE, 60, days(-1));
        String undated = salesOrder(PLANT, SKATE, 40, null);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_WEEK");
        runAlone(PLANT);
        assertEquals("160 " + pastDue + "=60 REQUIRED_MRP=100\n40 " + undated + "=40", plan(PLANT, SKATE));
    }

    /**
     * Swapnil's DCGAPSOSR12 case: the plant's Minimum Stock and a store's residual, both needed at the run's start,
     * become one production requirement for 200 with a peg each. The plant has no lane in for the skateboard, makes it
     * and has none on hand, so the residual's limits change nothing there. The residual serves the store's Minimum
     * Stock, so it ranks as Minimum Stock (ruling 17), level with the plant's own, and the two share one moment: the
     * plant's own peg comes first by the batch's fixed order of ids.
     */
    @Test
    @Order(20)
    public void testAResidualJoinsThePlantsOwnBatchWhereItsLimitsChangeNothing() throws Exception {
        minimum(PLANT, SKATE, 100);
        String residual = transferRequirement(PLANT, S1, SKATE, 100, days(-1), true);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("200 REQUIRED_MRP=100 " + residual + "=100", plan(PLANT, SKATE));
    }

    /**
     * Swapnil's counter-case: with a lane in from PLANT2, which a residual may not use and the plant's own Minimum
     * Stock may, the residual stays a batch of its own.
     */
    @Test
    @Order(21)
    public void testAResidualStaysApartWithALaneIn() throws Exception {
        lane(PLANT2, PLANT);
        minimum(PLANT, SKATE, 100);
        String residual = transferRequirement(PLANT, S1, SKATE, 100, days(-1), true);
        rule(RULE, PLANT, "MRS_GEN_XFER_REQ", "Y", ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("100 " + residual + "=100\n100 REQUIRED_MRP=100", plan(PLANT, SKATE));
    }

    /**
     * With 30 skateboards on hand under a minimum of 100, the residual must leave the 30 alone, so it stays apart: it
     * gets 100 made, and the Minimum Stock nets the 30 and gets 70.
     */
    @Test
    @Order(22)
    public void testAResidualStaysApartWhereStockIsHeldBack() throws Exception {
        minimum(PLANT, SKATE, 100);
        item(PLANT, SKATE, 30);
        String residual = transferRequirement(PLANT, S1, SKATE, 100, days(-1), true);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("100 " + residual + "=100\n70 REQUIRED_MRP=70", plan(PLANT, SKATE));
    }

    /**
     * CASE-16: a store's two orders of one week travel as one transfer from the DC, pegged to both; when the DC, once
     * approved, can spare only 50, the order needed later is recorded short by 30 and the earlier one keeps its 40.
     */
    @Test
    @Order(23)
    public void testASourcesShortfallOnAMergedTransferGoesToTheLatestNeed() throws Exception {
        Timestamp tuesday = next(DayOfWeek.TUESDAY, 0, 0);
        lane(DC, S1);
        item(DC, ITEM, 80);
        String early = salesOrder(S1, ITEM, 40, tuesday);
        String later = salesOrder(S1, ITEM, 40, plusDays(tuesday, 2));
        rule(RULE, S1, "MRS_GEN_XFER_REQ", "Y", ENUM, "MRP_AGGR_WEEK");
        runAlone(S1);
        assertEquals("80 " + early + "=40 " + later + "=40", plan(S1, ITEM));
        GenericValue transfer = requirementFor(S1, ITEM, 80);
        assertEquals("TRANSFER_REQUIREMENT", transfer.getString("requirementTypeId"));
        untrackedDelegator().storeByCondition("Requirement", UtilMisc.toMap("statusId", "REQ_APPROVED"),
                EntityCondition.makeCondition("requirementId", transfer.getString("requirementId")));
        salesOrder(DC, ITEM, 30, plusDays(tuesday, -5));
        runAlone(DC);
        List<GenericValue> transferPegs = pegs(transfer);
        assertEquals("N", transferPegs.get(0).getString("isShort"));
        assertEquals("Y", transferPegs.get(1).getString("isShort"));
        assertEquals(0, BigDecimal.valueOf(30).compareTo(transferPegs.get(1).getBigDecimal("unmetQuantity")));
    }

    // ---- fixture -------------------------------------------------------------------------------------------------

    /** The plant, the network and the products every case plans, all under the prefix. */
    private void factory() throws GenericEntityException {
        create("Party", "partyId", SUPPLIER, "partyTypeId", "PARTY_GROUP");
        create("PartyRole", "partyId", SUPPLIER, "roleTypeId", "SUPPLIER");
        create("Party", "partyId", ORG, "partyTypeId", "PARTY_GROUP");
        Map<String, Object> week = UtilMisc.toMap("calendarWeekId", CALENDAR, "description", "MRP aggregation test week");
        for (String day : UtilMisc.toList("monday", "tuesday", "wednesday", "thursday", "friday")) {
            week.put(day + "StartTime", Time.valueOf("08:30:00"));
            week.put(day + "Capacity", (double) WORKDAY_MILLIS);
        }
        untrackedDelegator().create("TechDataCalendarWeek", week);
        create("TechDataCalendar", "calendarId", CALENDAR, "calendarWeekId", CALENDAR,
                "description", "MRP aggregation test calendar");
        for (String facilityId : UtilMisc.toList(PLANT, PLANT2, DC, S1, S3)) {
            // The plant's forecasts are read through its owner.
            create("Facility", "facilityId", facilityId, "facilityTypeId", "WAREHOUSE",
                    "facilityName", "MRP aggregation test " + facilityId, "ownerPartyId", PLANT.equals(facilityId) ? ORG : null);
        }
        create("FacilityCalendar", "facilityId", PLANT, "calendarId", CALENDAR, "facilityCalendarTypeId", "SHIPPING",
                "fromDate", days(-1));
        create("FixedAsset", "fixedAssetId", AMC, "fixedAssetTypeId", "PRODUCTION_EQUIPMENT",
                "fixedAssetName", "MRP aggregation test AMC", "locatedAtFacilityId", PLANT, "calendarId", CALENDAR);
        product(SKATE, "FINISHED_GOOD", 0L);
        product(DECK, "WIP", 1L);
        product(VENEER, "RAW_MATERIAL", 2L);
        component(SKATE, DECK);
        component(DECK, VENEER);
        supplier(VENEER);
        create("WorkEffort", "workEffortId", ROUTING, "workEffortTypeId", "ROUTING", "currentStatusId", "ROU_ACTIVE",
                "workEffortName", "MRP aggregation test routing", "revisionNumber", 1L);
        create("WorkEffort", "workEffortId", TASK, "workEffortTypeId", "ROU_TASK", "currentStatusId", "ROU_ACTIVE",
                "workEffortName", "MRP aggregation test AMC task", "workEffortPurposeTypeId", "ROU_MANUFACTURING",
                "fixedAssetId", AMC, "revisionNumber", 1L, "estimatedSetupMillis", 900000D,
                "estimatedMilliSeconds", 60000D);
        create("WorkEffortAssoc", "workEffortIdFrom", ROUTING, "workEffortIdTo", TASK,
                "workEffortAssocTypeId", "ROUTING_COMPONENT", "sequenceNum", 10L, "fromDate", days(-1));
        create("WorkEffortGoodStandard", "workEffortId", ROUTING, "productId", SKATE,
                "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE", "fromDate", days(-1));
        product(BOARD, "FINISHED_GOOD", 0L);
        product(LIMITED, "RAW_MATERIAL", 1L);
        component(BOARD, LIMITED);
        product(PART, "RAW_MATERIAL", 0L);
        product(ITEM, "FINISHED_GOOD", 0L);
        supplier(ITEM);
        stock(PLANT, SKATE, 0);
        stock(PLANT, DECK, 0);
        stock(PLANT, VENEER, 1000);
        stock(PLANT, BOARD, 0);
        stock(PLANT, LIMITED, 80);
        stock(PLANT, PART, 50);
        for (String facilityId : UtilMisc.toList(PLANT2, DC, S1, S3)) {
            stock(facilityId, ITEM, 0);
        }
        create("FacilityGroup", "facilityGroupId", GROUP, "facilityGroupName", GROUP);
        create("FacilityGroupMember", "facilityGroupId", GROUP, "facilityId", PLANT, "fromDate", days(-1),
                "sequenceNum", 1L);
        create("FacilityGroupMember", "facilityGroupId", GROUP, "facilityId", PLANT2, "fromDate", days(-1),
                "sequenceNum", 2L);
        // The bill of materials, the routing and the calendars are read through the entity cache.
        for (String entityName : UtilMisc.toList("ProductAssoc", "WorkEffortGoodStandard", "WorkEffortAssoc",
                "WorkEffort", "TechDataCalendar", "TechDataCalendarWeek", "FacilityCalendar")) {
            delegator.clearCacheLine(entityName);
        }
    }

    private void product(String productId, String typeId, Long bomLevel) throws GenericEntityException {
        create("Product", "productId", productId, "productTypeId", typeId, "internalName", productId,
                "isVirtual", "N", "isVariant", "N", "billOfMaterialLevel", bomLevel);
    }

    private void component(String productId, String componentId) throws GenericEntityException {
        create("ProductAssoc", "productId", productId, "productIdTo", componentId,
                "productAssocTypeId", "MANUF_COMPONENT", "fromDate", days(-1), "quantity", BigDecimal.ONE);
    }

    private void supplier(String productId) throws GenericEntityException {
        create("SupplierProduct", "productId", productId, "partyId", SUPPLIER, "currencyUomId", "USD",
                "minimumOrderQuantity", BigDecimal.ZERO, "availableFromDate", days(-30),
                "supplierPrefOrderId", "10_MAIN_SUPPL", "standardLeadTimeDays", BigDecimal.valueOf(3L),
                "lastPrice", BigDecimal.ONE);
    }

    /** A ProductFacility row with no minimum and no days to ship and, when onHand is positive, one item holding it. */
    private void stock(String facilityId, String productId, long onHand) throws GenericEntityException {
        create("ProductFacility", "productId", productId, "facilityId", facilityId,
                "minimumStock", BigDecimal.ZERO, "daysToShip", 0L);
        if (onHand > 0) {
            item(facilityId, productId, onHand);
        }
    }

    /** Sets the facility's minimum stock of a product, as data. */
    private void minimum(String facilityId, String productId, long quantity) throws GenericEntityException {
        untrackedDelegator().storeByCondition("ProductFacility", UtilMisc.toMap("minimumStock",
                BigDecimal.valueOf(quantity)), EntityCondition.makeCondition(UtilMisc.toMap("facilityId", facilityId,
                "productId", productId)));
    }

    private void item(String facilityId, String productId, long quantity) throws GenericEntityException {
        create("InventoryItem", "inventoryItemId", PREFIX + delegator.getNextSeqId("InventoryItem"),
                "inventoryItemTypeId", "NON_SERIAL_INV_ITEM", "productId", productId, "facilityId", facilityId,
                "quantityOnHandTotal", BigDecimal.valueOf(quantity), "availableToPromiseTotal",
                BigDecimal.valueOf(quantity), "datetimeReceived", days(-10));
    }

    /** An approved sales order shipping from the facility by the moment given, or undated when it is null. */
    private String salesOrder(String facilityId, String productId, long quantity, Timestamp shipBy)
            throws GenericEntityException {
        String orderId = PREFIX + delegator.getNextSeqId("OrderHeader");
        create("OrderHeader", "orderId", orderId, "orderTypeId", "SALES_ORDER", "statusId", "ORDER_APPROVED",
                "orderDate", now, "entryDate", now);
        create("OrderItemShipGroup", "orderId", orderId, "shipGroupSeqId", "00001", "facilityId", facilityId,
                "shipByDate", shipBy);
        create("OrderItem", "orderId", orderId, "orderItemSeqId", "00001", "productId", productId,
                "statusId", "ITEM_APPROVED", "quantity", BigDecimal.valueOf(quantity), "orderItemTypeId",
                "PRODUCT_ORDER_ITEM", "unitPrice", BigDecimal.ONE);
        create("OrderItemShipGroupAssoc", "orderId", orderId, "orderItemSeqId", "00001", "shipGroupSeqId", "00001",
                "quantity", BigDecimal.valueOf(quantity));
        return orderId;
    }

    /** A sales forecast of the plant's owner, with its line at the plant, for a period starting at the moment given; returns the forecast's id. */
    private String forecast(String productId, long quantity, Timestamp from) throws GenericEntityException {
        String periodId = PREFIX + delegator.getNextSeqId("CustomTimePeriod");
        create("CustomTimePeriod", "customTimePeriodId", periodId, "periodTypeId", "FISCAL_MONTH",
                "organizationPartyId", ORG, "fromDate", from, "thruDate", plusDays(from, 30));
        String forecastId = PREFIX + delegator.getNextSeqId("SalesForecast");
        create("SalesForecast", "salesForecastId", forecastId, "organizationPartyId", ORG,
                "customTimePeriodId", periodId);
        create("SalesForecastDetail", "salesForecastId", forecastId, "salesForecastDetailId", "00001",
                "productId", productId, "quantity", BigDecimal.valueOf(quantity), "facilityId", PLANT);
        return forecastId;
    }

    /**
     * An approved transfer of ITEM from the DC to a store, leaving and wanted at the moment given, pegged to the
     * store's own minimum stock as the run that proposed it would have left it.
     */
    private String transferRequirement(String destination, long quantity, Timestamp date, boolean residual)
            throws GenericEntityException {
        return transferRequirement(DC, destination, ITEM, quantity, date, residual);
    }

    /** An approved transfer of a product from a source to a destination, otherwise as the DC's transfers of ITEM. */
    private String transferRequirement(String source, String destination, String productId, long quantity,
            Timestamp date, boolean residual) throws GenericEntityException {
        String requirementId = PREFIX + delegator.getNextSeqId("Requirement");
        create("Requirement", "requirementId", requirementId, "requirementTypeId", "TRANSFER_REQUIREMENT",
                "statusId", "REQ_APPROVED", "facilityId", destination, "facilityIdFrom", source, "productId", productId,
                "quantity", BigDecimal.valueOf(quantity), "requiredByDate", date, "requirementStartDate", date,
                "isXferResidual", residual ? "Y" : "N", "mrpModeEnumId", CONSTRAINED);
        create("RequirementStatus", "requirementId", requirementId, "statusId", "REQ_APPROVED", "statusDate", now);
        create("RequirementPegging", "requirementId", requirementId, "peggingSeqId", "00001",
                "mrpEventTypeId", "REQUIRED_MRP", "quantity", BigDecimal.valueOf(quantity), "idealRequiredByDate", date,
                "isLate", "N", "isShort", "N");
        return requirementId;
    }

    /** A lane from the source into the destination, one day in transit. */
    private void lane(String source, String destination) throws GenericEntityException {
        create("FacilityAssoc", "facilityId", source, "facilityIdTo", destination,
                "facilityAssocTypeId", "BACKUP_FACILITY", "fromDate", days(-1), "sequenceNum", 1L, "transitTime", 1L);
    }

    /**
     * A rule written as data, its settings from yesterday, made the facility's default when one is given. A value may
     * end in ":" and a number: the rank of a MRS_DMD_EVT_TYPE row, which may be repeated, or the qualifier of any other.
     */
    private void rule(String ruleId, String facilityId, String... settingsAndValues) throws GenericEntityException {
        create("MrpRule", "mrpRuleId", ruleId, "ruleName", ruleId);
        for (int i = 0; i < settingsAndValues.length; i += 2) {
            String value = settingsAndValues[i + 1];
            String extra = value.contains(":") ? value.substring(value.indexOf(':') + 1) : null;
            value = extra != null ? value.substring(0, value.indexOf(':')) : value;
            boolean ladder = LADDER.equals(settingsAndValues[i]);
            settingRow(ruleId, String.format("%02d", i / 2 + 1), settingsAndValues[i], value, ladder ? null : extra,
                    ladder ? Long.valueOf(extra) : null, days(-1), null);
        }
        if (facilityId != null) {
            untrackedDelegator().storeByCondition("Facility", UtilMisc.toMap("defaultMrpRuleId", ruleId),
                    EntityCondition.makeCondition("facilityId", facilityId));
        }
    }

    private void settingRow(String ruleId, String seqId, String setting, String value, String qualifier, Long rank,
            Timestamp from, Timestamp thru) throws GenericEntityException {
        create("MrpRuleSetting", "mrpRuleId", ruleId, "mrpRuleSettingSeqId", seqId, "settingEnumId", setting,
                "settingValue", value, "qualifierValue", qualifier, "sequenceNum", rank, "fromDate", from,
                "thruDate", thru);
    }

    /** Sets one field of a rule's rows of one setting as data, not through its services, as an import would. */
    private void storeSetting(String ruleId, String setting, String field, Object value) throws GenericEntityException {
        untrackedDelegator().storeByCondition("MrpRuleSetting", UtilMisc.toMap(field, value),
                EntityCondition.makeCondition(EntityCondition.makeCondition("mrpRuleId", ruleId),
                        EntityCondition.makeCondition("settingEnumId", setting)));
    }

    private GenericValue setting(String ruleId, String seqId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpRuleSetting").where("mrpRuleId", ruleId, "mrpRuleSettingSeqId", seqId)
                .queryOne();
    }

    /** Saves a setting through createMrpRuleSetting with its qualifier, from the moment given or from now. */
    private Map<String, Object> save(String ruleId, String setting, String value, String qualifier, Timestamp from)
            throws Exception {
        Map<String, Object> in = UtilMisc.toMap("mrpRuleId", ruleId, "settingEnumId", setting, "settingValue", value,
                "qualifierValue", qualifier, "userLogin", userLogin(), "locale", Locale.ENGLISH);
        if (from != null) {
            in.put("effectiveFromDate", from);
        }
        return getDispatcher().runSync("createMrpRuleSetting", in);
    }

    private Map<String, Object> call(String service, Object... fieldsAndValues) throws Exception {
        Map<String, Object> in = UtilMisc.toMap(fieldsAndValues);
        in.put("userLogin", userLogin());
        in.put("locale", Locale.ENGLISH);
        return getDispatcher().runSync(service, in);
    }

    private static String saved(Map<String, Object> result) {
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
        return (String) result.get("mrpRuleSettingSeqId");
    }

    private static void assertRefused(Map<String, Object> result, String expected) {
        assertTrue(ServiceUtil.isError(result), "should be refused");
        String message = ServiceUtil.getErrorMessage(result);
        assertTrue(message.contains(expected), message);
    }

    private Map<String, Object> run(String key, String id) throws Exception {
        return getDispatcher().runSync("runMrp", UtilMisc.toMap(key, id, "mrpMode", CONSTRAINED,
                "planningHorizonDays", HORIZON_DAYS, "userLogin", userLogin()));
    }

    /** A Constrained run of the facility alone: its wipe is scoped to its own facility, so the suite may use it. */
    private void runAlone(String facilityId) throws Exception {
        Map<String, Object> result = run("facilityId", facilityId);
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
    }

    private String runAloneExpectingError(String facilityId) throws Exception {
        Map<String, Object> result = run("facilityId", facilityId);
        assertTrue(ServiceUtil.isError(result), "the run should fail");
        return ServiceUtil.getErrorMessage(result);
    }

    private void runGroup() throws Exception {
        Map<String, Object> result = run("facilityGroupId", GROUP);
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
    }

    private String runGroupExpectingError() throws Exception {
        Map<String, Object> result = run("facilityGroupId", GROUP);
        assertTrue(ServiceUtil.isError(result), "the group run should fail");
        return ServiceUtil.getErrorMessage(result);
    }

    private GenericValue userLogin() throws GenericEntityException {
        return EntityQuery.use(delegator).from("UserLogin").where("userLoginId", "system").cache().queryOne();
    }

    // ---- reading the plan ----------------------------------------------------------------------------------------

    /** The proposed Constrained requirements of a product at a facility, in the order they were created. */
    private List<GenericValue> requirements(String facilityId, String productId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("Requirement").where(
                EntityCondition.makeCondition("facilityId", facilityId),
                EntityCondition.makeCondition("productId", productId),
                EntityCondition.makeCondition("statusId", "REQ_PROPOSED"),
                EntityCondition.makeCondition("mrpModeEnumId", CONSTRAINED),
                EntityCondition.makeCondition("mrpRuleId",
                        MrpTestPlans.latestConstrainedRule(delegator, facilityId)))
                .orderBy("requirementId").queryList();
    }

    /** Every Constrained requirement of a facility, whatever its status, by id. */
    private List<String> requirementIds(String facilityId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("Requirement").where("facilityId", facilityId,
                "mrpModeEnumId", CONSTRAINED).orderBy("requirementId").getFieldList("requirementId");
    }

    private long runHeaders(String facilityId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpRun").where("facilityId", facilityId).queryCount();
    }

    private List<GenericValue> pegs(GenericValue requirement) throws GenericEntityException {
        return EntityQuery.use(delegator).from("RequirementPegging")
                .where("requirementId", requirement.getString("requirementId")).orderBy("peggingSeqId").queryList();
    }

    /**
     * One line per requirement proposed at the facility for the product, sorted: its quantity, then each peg in order
     * as the demand it names and its share, with "short n" after a short one.
     */
    private String plan(String facilityId, String productId) throws GenericEntityException {
        List<String> lines = new ArrayList<>();
        for (GenericValue requirement : requirements(facilityId, productId)) {
            StringBuilder line = new StringBuilder(number(requirement.getBigDecimal("quantity")));
            for (GenericValue peg : pegs(requirement)) {
                line.append(' ').append(demandOf(peg)).append('=').append(number(peg.getBigDecimal("quantity")));
                if ("Y".equals(peg.getString("isShort"))) {
                    line.append(" short ").append(number(peg.getBigDecimal("unmetQuantity")));
                }
            }
            lines.add(line.toString());
        }
        lines.sort(null);
        return String.join("\n", lines);
    }

    /** The Late flags of a requirement's pegs, in order, as "YN". */
    private String lateFlags(GenericValue requirement) throws GenericEntityException {
        return pegs(requirement).stream().map(peg -> peg.getString("isLate")).collect(Collectors.joining());
    }

    /** The proposed requirement of a product at a facility for the given quantity. */
    private GenericValue requirementFor(String facilityId, String productId, long quantity)
            throws GenericEntityException {
        return requirements(facilityId, productId).stream()
                .filter(requirement -> requirement.getBigDecimal("quantity").compareTo(BigDecimal.valueOf(quantity)) == 0)
                .findFirst().orElseThrow(() -> new AssertionError("no requirement for " + quantity + " " + productId));
    }

    private long events(String facilityId, String productId, String typeId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpEvent").where("facilityId", facilityId, "productId", productId,
                "mrpEventTypeId", typeId).queryCount();
    }

    private static String demandOf(GenericValue peg) {
        return Stream.of("orderId", "workEffortId", "fromRequirementId", "salesForecastId").map(peg::getString)
                .filter(Objects::nonNull).findFirst().orElse(peg.getString("mrpEventTypeId"));
    }

    private static String number(BigDecimal quantity) {
        return quantity.stripTrailingZeros().toPlainString();
    }

    // ---- dates ---------------------------------------------------------------------------------------------------

    private Timestamp days(int n) {
        return UtilDateTime.addDaysToTimestamp(now, n);
    }

    /** The first such weekday at least two weeks from now, at the given time: inside the horizon, past today's buckets. */
    private Timestamp next(DayOfWeek day, int hour, int minute) {
        LocalDate date = now.toLocalDateTime().toLocalDate().plusDays(14);
        while (date.getDayOfWeek() != day) {
            date = date.plusDays(1);
        }
        return Timestamp.valueOf(date.atTime(hour, minute));
    }

    private static Timestamp plusDays(Timestamp moment, int days) {
        return Timestamp.valueOf(moment.toLocalDateTime().plusDays(days));
    }

    private static Timestamp plusHours(Timestamp moment, int hours) {
        return Timestamp.valueOf(moment.toLocalDateTime().plusHours(hours));
    }

    /** The first weekday on or after a day: a working day of the fixture's calendar. */
    private static LocalDate workingDayFrom(LocalDate day) {
        LocalDate working = day;
        while (working.getDayOfWeek() == DayOfWeek.SATURDAY || working.getDayOfWeek() == DayOfWeek.SUNDAY) {
            working = working.plusDays(1);
        }
        return working;
    }

    /** AMC's working time left between now and a moment: weekdays from 08:30 to 16:30, as the fixture's calendar. */
    private long workingMillisUntil(Timestamp end) {
        LocalDateTime from = now.toLocalDateTime();
        LocalDateTime until = end.toLocalDateTime();
        long total = 0L;
        for (LocalDate day = from.toLocalDate(); day.atStartOfDay().isBefore(until); day = day.plusDays(1)) {
            if (day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY) {
                continue;
            }
            LocalDateTime open = day.atTime(8, 30).isBefore(from) ? from : day.atTime(8, 30);
            LocalDateTime close = day.atTime(16, 30).isAfter(until) ? until : day.atTime(16, 30);
            if (open.isBefore(close)) {
                total += Duration.between(open, close).toMillis();
            }
        }
        return total;
    }

    // ---- writing and removing fixture rows -----------------------------------------------------------------------

    private Delegator untrackedDelegator() {
        return DelegatorFactory.getDelegator(delegator.getOriginalDelegatorName());
    }

    private GenericValue create(String entityName, Object... fieldsAndValues) throws GenericEntityException {
        Map<String, Object> fields = UtilMisc.toMap(fieldsAndValues);
        fields.values().removeIf(Objects::isNull);
        return untrackedDelegator().create(entityName, fields);
    }

    /** Removes every MRPAGG_ row, children before parents; safe to call when nothing is there. */
    private void removeFixture() throws GenericEntityException {
        Delegator d = untrackedDelegator();
        EntityCondition fixtureRequirement = EntityCondition.makeCondition(EntityOperator.OR,
                EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%"),
                EntityCondition.makeCondition("facilityIdFrom", EntityOperator.LIKE, PREFIX + "%"),
                EntityCondition.makeCondition("productId", EntityOperator.LIKE, PREFIX + "%"));
        List<GenericValue> requirements = EntityQuery.use(d).from("Requirement").where(fixtureRequirement).queryList();
        // Every requirement's pegging before any requirement: a peg names its parent and the requirement it serves.
        for (GenericValue r : requirements) {
            d.removeByAnd("RequirementFixedAsset", "requirementId", r.getString("requirementId"));
            d.removeByAnd("RequirementPeggingConstraint", "requirementId", r.getString("requirementId"));
            d.removeByAnd("RequirementPegging", "requirementId", r.getString("requirementId"));
        }
        for (GenericValue r : requirements) {
            d.removeByAnd("RequirementStatus", "requirementId", r.getString("requirementId"));
            d.removeByAnd("RequirementRole", "requirementId", r.getString("requirementId"));
            r.remove();
        }
        like(d, "MrpEvent", "facilityId");
        like(d, "MrpEvent", "productId");
        like(d, "MrpRun", "facilityId");
        like(d, "OrderItemShipGroupAssoc", "orderId");
        like(d, "OrderItem", "orderId");
        like(d, "OrderItemShipGroup", "orderId");
        like(d, "OrderStatus", "orderId");
        like(d, "OrderHeader", "orderId");
        like(d, "SalesForecastDetail", "salesForecastId");
        like(d, "SalesForecast", "salesForecastId");
        like(d, "CustomTimePeriod", "customTimePeriodId");
        d.storeByCondition("Facility", UtilMisc.toMap("defaultMrpRuleId", null),
                EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%"));
        like(d, "MrpRuleSetting", "mrpRuleId");
        like(d, "MrpRule", "mrpRuleId");
        like(d, "FacilityGroupMember", "facilityGroupId");
        like(d, "FacilityGroup", "facilityGroupId");
        like(d, "FacilityAssoc", "facilityId");
        like(d, "FacilityCalendar", "facilityId");
        // Written by the inventory ECAs when an item is created.
        like(d, "InventoryItemDetail", "inventoryItemId");
        like(d, "InventoryItemStatus", "inventoryItemId");
        like(d, "InventoryItem", "inventoryItemId");
        like(d, "ProductFacility", "productId");
        like(d, "SupplierProduct", "productId");
        like(d, "ProductAssoc", "productId");
        like(d, "WorkEffortGoodStandard", "workEffortId");
        like(d, "WorkEffortAssoc", "workEffortIdFrom");
        // Written by the work effort keyword ECA when a work effort is created.
        like(d, "WorkEffortKeyword", "workEffortId");
        like(d, "WorkEffort", "workEffortId");
        like(d, "FixedAsset", "fixedAssetId");
        like(d, "TechDataCalendar", "calendarId");
        like(d, "TechDataCalendarWeek", "calendarWeekId");
        // Written by the product keyword ECA when a product is created.
        like(d, "ProductKeyword", "productId");
        like(d, "Product", "productId");
        like(d, "Facility", "facilityId");
        like(d, "PartyRole", "partyId");
        like(d, "Party", "partyId");
    }

    private static void like(Delegator d, String entityName, String field) throws GenericEntityException {
        d.removeByCondition(entityName, EntityCondition.makeCondition(field, EntityOperator.LIKE, PREFIX + "%"));
    }
}
