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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * The cases of OFBIZ-13832, requirement aggregation, end to end on plants and a small network of the suite's own,
 * built through the services that maintain them, where one exists, and removed by each case under the MRQAGG_ prefix,
 * so nothing is attached to an existing facility and a leaked row is never planned by anyone else's run.
 *
 * <p>MRQAGG_PLANT ships on a weekday calendar from 08:30 and makes SKATEA and SKATEB on AMC, on the same calendar, each
 * from 4 WHEEL, which it buys in five days and has none of. The engine plans from the clock, so every date is a weekday
 * found from the case's own start, at least two weeks ahead.</p>
 */
@JunitJupiterTest
public final class MrpRequirementAggregationTests implements JupiterTestHelper {

    private static final String PREFIX = "MRQAGG_";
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
    /** Made on AMC from 4 WHEEL. */
    private static final String SKATEA = PREFIX + "SKATEA";
    private static final String SKATEB = PREFIX + "SKATEB";
    /** Bought in five days; none on hand. */
    private static final String WHEEL = PREFIX + "WHEEL";
    /** Made at PLANT2, with no routing, from 4 WHEEL. */
    private static final String KITA = PREFIX + "KITA";
    private static final String KITB = PREFIX + "KITB";
    /** Bought in three days; moved between the DC and the stores. */
    private static final String ITEM = PREFIX + "ITEM";
    private static final String RULE = PREFIX + "RULE";
    private static final String RULE2 = PREFIX + "RULE2";
    private static final String ENUM = "MRS_REQ_AGGR_ENUM";
    private static final String DEMAND_ENUM = "MRS_DMD_AGGR_ENUM";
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

    /** CASE-1: without MRS_REQ_AGGR_ENUM, and with it at MRP_AGGR_NONE, each order gets its own WHEEL requirement. */
    @Test
    @Order(1)
    public void testWithoutTheSettingNothingChanges() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        String soA = salesOrder(PLANT, SKATEA, 10, wednesday);
        String soB = salesOrder(PLANT, SKATEB, 15, wednesday);
        rule(RULE, PLANT);
        runAlone(PLANT);
        String expected = "40 " + soA + "=40\n60 " + soB + "=60";
        assertEquals(expected, plan(PLANT, WHEEL));
        save(RULE, ENUM, "MRP_AGGR_NONE", null);
        runAlone(PLANT);
        assertEquals(expected, plan(PLANT, WHEEL));
    }

    /**
     * CASE-2: SKATEA and SKATEB made on one Tuesday share one WHEEL requirement for 100, required by the earlier run,
     * with a peg per order pointing at its own skateboard requirement, neither Late, and one proposed receipt (R7).
     */
    @Test
    @Order(2)
    public void testAComponentSharedOnOneDayGetsOneRequirement() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        String soA = salesOrder(PLANT, SKATEA, 10, wednesday);
        String soB = salesOrder(PLANT, SKATEB, 15, wednesday);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("100 " + soA + "=40 " + soB + "=60", plan(PLANT, WHEEL));
        GenericValue wheel = requirementFor(PLANT, WHEEL, 100);
        List<GenericValue> pegs = pegs(wheel);
        Timestamp earliest = pegs.stream().map(peg -> peg.getTimestamp("idealRequiredByDate"))
                .min(Timestamp::compareTo).orElseThrow();
        assertEquals(earliest.getTime(), wheel.getTimestamp("requiredByDate").getTime());
        assertEquals(plusDays(wednesday, -1).toLocalDateTime().toLocalDate(),
                earliest.toLocalDateTime().toLocalDate());
        assertEquals("NN", lateFlags(wheel));
        assertEquals(requirementFor(PLANT, SKATEA, 10).getString("requirementId"),
                pegOf(wheel, soA).getString("parentRequirementId"));
        assertEquals(requirementFor(PLANT, SKATEB, 15).getString("requirementId"),
                pegOf(wheel, soB).getString("parentRequirementId"));
        List<GenericValue> receipts = events(PLANT, WHEEL, "PROP_PUR_O_RECP");
        assertEquals(1, receipts.size());
        assertEquals(100D, receipts.get(0).getDouble("quantity"), 0.000001D);
    }

    /** CASE-3: with SKATEB made on the Wednesday, Tuesday and Wednesday are two buckets. */
    @Test
    @Order(3)
    public void testInDayBucketsDifferentDaysStayApart() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        String soA = salesOrder(PLANT, SKATEA, 10, wednesday);
        String soB = salesOrder(PLANT, SKATEB, 15, plusDays(wednesday, 1));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("40 " + soA + "=40\n60 " + soB + "=60", plan(PLANT, WHEEL));
    }

    /**
     * CASE-4: with two periods, Tuesday and Wednesday merge exactly when they fall in the same two working days counted
     * from the run's first working day, which depends on the day the case runs.
     */
    @Test
    @Order(4)
    public void testNWorkingDaysMakeOneBucket() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        String soA = salesOrder(PLANT, SKATEA, 10, wednesday);
        String soB = salesOrder(PLANT, SKATEB, 15, plusDays(wednesday, 1));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY:2");
        runAlone(PLANT);
        LocalDate tuesday = plusDays(wednesday, -1).toLocalDateTime().toLocalDate();
        // Counted from the day the run started, which is the case's own day unless the run crossed midnight.
        LocalDate runDay = runStart(PLANT).toLocalDateTime().toLocalDate();
        boolean together = workingDayIndex(runDay, tuesday) / 2 == workingDayIndex(runDay, tuesday.plusDays(1)) / 2;
        assertEquals(together ? "100 " + soA + "=40 " + soB + "=60" : "40 " + soA + "=40\n60 " + soB + "=60",
                plan(PLANT, WHEEL));
    }

    /**
     * CASE-5: a week bucket merges Tuesday's and Wednesday's needs into one requirement dated Tuesday, and SO-B's peg
     * keeps its own need date of Wednesday, not Late.
     */
    @Test
    @Order(5)
    public void testAWeekBucketMergesTheWeek() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        String soA = salesOrder(PLANT, SKATEA, 10, wednesday);
        String soB = salesOrder(PLANT, SKATEB, 15, plusDays(wednesday, 1));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_WEEK");
        runAlone(PLANT);
        assertEquals("100 " + soA + "=40 " + soB + "=60", plan(PLANT, WHEEL));
        GenericValue wheel = requirementFor(PLANT, WHEEL, 100);
        assertEquals(plusDays(wednesday, -1).toLocalDateTime().toLocalDate(),
                wheel.getTimestamp("requiredByDate").toLocalDateTime().toLocalDate());
        assertEquals(wednesday.toLocalDateTime().toLocalDate(),
                pegOf(wheel, soB).getTimestamp("idealRequiredByDate").toLocalDateTime().toLocalDate());
        assertEquals("NN", lateFlags(wheel));
    }

    /**
     * CASE-6: with a supplier minimum of 50, needs of 20 and 32 on one day make one requirement for 52, against two of
     * 50 without the setting. Without it SO-B draws the 30 SO-A's lot leaves over from stock, as any later demand
     * does, so its own requirement is pegged with the 2 it still lacks.
     */
    @Test
    @Order(6)
    public void testLotRulesApplyToTheMergedQuantity() throws Exception {
        minimumOrderQuantity(50);
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        String soA = salesOrder(PLANT, SKATEA, 5, wednesday);
        String soB = salesOrder(PLANT, SKATEB, 8, wednesday);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_NONE");
        runAlone(PLANT);
        assertEquals("50 " + soA + "=20\n50 " + soB + "=2", plan(PLANT, WHEEL));
        rule(RULE2, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("52 " + soA + "=20 " + soB + "=32", plan(PLANT, WHEEL));
    }

    /**
     * CASE-6: an order for 30 WHEEL wanted on the Friday, planned between the two, takes SO-A's spare 30 as stock, so
     * they are no longer spare and the requirement becomes 82. SO-B is a forecast here, so that the Friday order is
     * planned before it; the Friday order is covered from stock and has no peg.
     */
    @Test
    @Order(7)
    public void testASpareIsUsedOnlyOnce() throws Exception {
        minimumOrderQuantity(50);
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        String soA = salesOrder(PLANT, SKATEA, 5, wednesday);
        salesOrder(PLANT, WHEEL, 30, plusDays(wednesday, 2));
        String fcB = forecast(SKATEB, 8, wednesday);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals(sorted("82", soA + "=20", fcB + "=32"), plan(PLANT, WHEEL));
    }

    /**
     * CASE-8: a third order for SKATEA on the same day gets a production run requirement of its own, whereas the WHEEL
     * needs of all three orders share one requirement.
     */
    @Test
    @Order(8)
    public void testProductionRunRequirementsNeverMerge() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        String soA = salesOrder(PLANT, SKATEA, 10, wednesday);
        String soB = salesOrder(PLANT, SKATEB, 15, wednesday);
        String soC = salesOrder(PLANT, SKATEA, 5, wednesday);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("10 " + soA + "=10\n5 " + soC + "=5", plan(PLANT, SKATEA));
        for (GenericValue skate : requirements(PLANT, SKATEA)) {
            assertEquals("INTERNAL_REQUIREMENT", skate.getString("requirementTypeId"));
        }
        assertEquals(sorted("120", soA + "=40", soB + "=60", soC + "=20"), plan(PLANT, WHEEL));
    }

    /**
     * CASE-9: Store 1's two residual orders from the DC on one day travel as one transfer requirement for 80, a peg for
     * each order, and Store 3's order as one of 30.
     */
    @Test
    @Order(9)
    public void testTransferRequirementsMergePerDestinationAndSource() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        productLane(DC, S1, ITEM);
        productLane(DC, S3, ITEM);
        String so1 = salesOrder(S1, ITEM, 40, wednesday);
        String so2 = salesOrder(S1, ITEM, 40, wednesday);
        String so3 = salesOrder(S3, ITEM, 30, wednesday);
        rule(RULE, S1, "MRS_GEN_XFER_REQ", "Y", "MRS_XFER_RESID_ENUM", "MRP_RESID_SOURCE", ENUM, "MRP_AGGR_DAY");
        defaultRule(S3, RULE);
        runAlone(S1);
        runAlone(S3);
        assertEquals(sorted("80", so1 + "=40", so2 + "=40"), plan(S1, ITEM));
        assertEquals("30 " + so3 + "=30", plan(S3, ITEM));
        GenericValue transfer = requirementFor(S1, ITEM, 80);
        assertEquals("TRANSFER_REQUIREMENT", transfer.getString("requirementTypeId"));
        assertEquals(DC, transfer.getString("facilityIdFrom"));
        assertEquals("Y", transfer.getString("isXferResidual"));
        assertEquals(1, events(S1, ITEM, "PROP_TRANSFER_RECP").size());
    }

    /** CASE-10: one order covered from what the DC can spare and the other as a residual travel apart. */
    @Test
    @Order(10)
    public void testResidualAndSurplusTransferRequirementsStayApart() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        productLane(DC, S1, ITEM);
        stock(DC, ITEM, 40);
        salesOrder(S1, ITEM, 40, wednesday);
        salesOrder(S1, ITEM, 40, wednesday);
        rule(RULE, S1, "MRS_GEN_XFER_REQ", "Y", "MRS_XFER_RESID_ENUM", "MRP_RESID_SOURCE", ENUM, "MRP_AGGR_DAY");
        runAlone(S1);
        List<GenericValue> transfers = requirements(S1, ITEM);
        assertEquals(2, transfers.size());
        Set<String> kinds = transfers.stream().map(transfer -> transfer.getString("isXferResidual"))
                .collect(Collectors.toSet());
        assertEquals(Set.of("Y", "N"), kinds);
    }

    /**
     * CASE-11: Store 1's orders at 08:00 and 16:00 of one day travel as one transfer of 80; when the DC, once it is
     * approved, can give only 50, the 16:00 order's peg is Short by 30 and the 08:00 order's keeps its 40.
     */
    @Test
    @Order(11)
    public void testASourcesShortfallOnAMergedTransferGoesToTheLatestNeed() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        lane(DC, S1);
        stock(DC, ITEM, 80);
        String early = salesOrder(S1, ITEM, 40, plusHours(wednesday, 8));
        String later = salesOrder(S1, ITEM, 40, plusHours(wednesday, 16));
        rule(RULE, S1, "MRS_GEN_XFER_REQ", "Y", ENUM, "MRP_AGGR_DAY");
        runAlone(S1);
        assertEquals(sorted("80", early + "=40", later + "=40"), plan(S1, ITEM));
        GenericValue transfer = requirementFor(S1, ITEM, 80);
        assertEquals("N", transfer.getString("isXferResidual"));
        service("updateRequirement", "requirementId", transfer.getString("requirementId"), "statusId", "REQ_APPROVED");
        salesOrder(DC, ITEM, 30, plusDays(wednesday, -5));
        runAlone(DC);
        assertEquals("N", pegOf(transfer, early).getString("isShort"));
        GenericValue latest = pegOf(transfer, later);
        assertEquals("Y", latest.getString("isShort"));
        assertEquals(0, BigDecimal.valueOf(30).compareTo(latest.getBigDecimal("unmetQuantity")));
    }

    /**
     * CASE-13: an approved WHEEL requirement for 40 covers SO-A as before and is not touched, no peg added, while the
     * run proposes one requirement for SO-B's 60.
     */
    @Test
    @Order(12)
    public void testFirmSupplyStaysAsItIs() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        String soA = salesOrder(PLANT, SKATEA, 10, wednesday);
        String soB = salesOrder(PLANT, SKATEB, 15, wednesday);
        String approved = (String) service("createRequirement", "requirementTypeId", "PRODUCT_REQUIREMENT",
                "facilityId", PLANT, "productId", WHEEL, "quantity", BigDecimal.valueOf(40),
                "requiredByDate", plusDays(wednesday, -1), "statusId", "REQ_APPROVED").get("requirementId");
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals("60 " + soB + "=60", plan(PLANT, WHEEL));
        GenericValue firm = EntityQuery.use(delegator).from("Requirement").where("requirementId", approved).queryOne();
        assertEquals("REQ_APPROVED", firm.getString("statusId"));
        assertEquals(0, BigDecimal.valueOf(40).compareTo(firm.getBigDecimal("quantity")));
        assertTrue(pegs(firm).isEmpty());
        assertFalse(plan(PLANT, WHEEL).contains(soA));
    }

    /**
     * CASE-14, on save: MRS_REQ_AGGR_ENUM at MRP_AGGR_NONE with 2 periods, at MRP_AGGR_DAY with 0 periods and at "X" are
     * each refused, naming the value; MRP_AGGR_DAY with 2 periods is saved with them.
     */
    @Test
    @Order(13)
    public void testASettingTheEngineCannotUseIsRefusedOnSave() throws Exception {
        rule(RULE, null);
        assertRefused(save(RULE, ENUM, "MRP_AGGR_NONE", "2"), "MRP_AGGR_NONE takes no qualifier value");
        assertRefused(save(RULE, ENUM, "MRP_AGGR_DAY", "0"), "not 0");
        assertRefused(save(RULE, ENUM, "X", null), "X");
        String day = saved(save(RULE, ENUM, "MRP_AGGR_DAY", "2"));
        assertEquals("2", EntityQuery.use(delegator).from("MrpRuleSetting")
                .where("mrpRuleId", RULE, "mrpRuleSettingSeqId", day).queryOne().getString("qualifierValue"));
    }

    /**
     * CASE-14, a run of the facility alone: periods of 0 loaded as data fail the run before anything is deleted,
     * naming the rule and the setting, so the previous plan stays.
     */
    @Test
    @Order(14)
    public void testARunWithASettingItCannotUseFailsAndKeepsThePreviousPlan() throws Exception {
        salesOrder(PLANT, SKATEA, 10, next(DayOfWeek.WEDNESDAY));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        List<String> before = requirementIds(PLANT);
        assertFalse(before.isEmpty(), "the first run planned");
        storeSetting(RULE, ENUM, "qualifierValue", "0");
        String error = runAloneExpectingError(PLANT);
        assertTrue(error.contains(PLANT) && error.contains(RULE)
                && error.contains(ENUM + " MRP_AGGR_DAY with periods 0"),
                error);
        assertEquals(before, requirementIds(PLANT));
    }

    /**
     * CASE-14, a Facility Group run: one member's unknown value "X" loaded as data fails the whole run, naming that
     * member, and neither member's plan changes.
     */
    @Test
    @Order(15)
    public void testAGroupRunWithARefusedMemberChangesNoPlan() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        salesOrder(PLANT, SKATEA, 10, wednesday);
        salesOrder(PLANT2, KITA, 10, wednesday);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        rule(RULE2, PLANT2);
        runGroup();
        List<String> plant = requirementIds(PLANT);
        List<String> plant2 = requirementIds(PLANT2);
        assertFalse(plant.isEmpty());
        assertFalse(plant2.isEmpty());
        storeSetting(RULE, ENUM, "settingValue", "X");
        String error = runGroupExpectingError();
        assertTrue(error.contains(PLANT) && error.contains(ENUM + " X"), error);
        assertEquals(plant, requirementIds(PLANT));
        assertEquals(plant2, requirementIds(PLANT2));
    }

    /**
     * CASE-15: with demands by day and requirements by week, SO-A and SO-A2 share one SKATEA batch, and the WHEEL needs
     * of that batch and of SO-B share one requirement for the week, a peg each.
     */
    @Test
    @Order(16)
    public void testDemandAndRequirementAggregationEachGoByTheirOwnBucket() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        String soA = salesOrder(PLANT, SKATEA, 10, wednesday);
        String soA2 = salesOrder(PLANT, SKATEA, 5, wednesday);
        String soB = salesOrder(PLANT, SKATEB, 15, plusDays(wednesday, 1));
        rule(RULE, PLANT, ENUM, "MRP_AGGR_WEEK", DEMAND_ENUM, "MRP_AGGR_DAY");
        runAlone(PLANT);
        assertEquals(sorted("15", soA + "=10", soA2 + "=5"), plan(PLANT, SKATEA));
        assertEquals(sorted("120", soA + "=40", soA2 + "=20", soB + "=60"), plan(PLANT, WHEEL));
    }

    /**
     * CASE-16: in a Facility Group run each member follows its own rule: one WHEEL requirement at PLANT, under
     * MRP_AGGR_DAY, and two at PLANT2, under a rule without it.
     */
    @Test
    @Order(17)
    public void testInAGroupRunEachMemberFollowsItsOwnRule() throws Exception {
        Timestamp wednesday = next(DayOfWeek.WEDNESDAY);
        salesOrder(PLANT, SKATEA, 10, wednesday);
        salesOrder(PLANT, SKATEB, 15, wednesday);
        String kitA = salesOrder(PLANT2, KITA, 10, wednesday);
        String kitB = salesOrder(PLANT2, KITB, 15, wednesday);
        rule(RULE, PLANT, ENUM, "MRP_AGGR_DAY");
        rule(RULE2, PLANT2);
        runGroup();
        assertEquals(1, requirements(PLANT, WHEEL).size());
        assertEquals("40 " + kitA + "=40\n60 " + kitB + "=60", plan(PLANT2, WHEEL));
    }

    // ---- fixture -------------------------------------------------------------------------------------------------

    /** The plants, the network and the products every case plans, all under the prefix. */
    private void factory() throws Exception {
        service("createPartyGroup", "partyId", SUPPLIER, "groupName", SUPPLIER);
        service("createPartyRole", "partyId", SUPPLIER, "roleTypeId", "SUPPLIER");
        service("createPartyGroup", "partyId", ORG, "groupName", ORG);
        Map<String, Object> week = UtilMisc.toMap("calendarWeekId", CALENDAR, "description", "MRP requirement aggregation test week");
        for (String day : UtilMisc.toList("monday", "tuesday", "wednesday", "thursday", "friday")) {
            week.put(day + "StartTime", Time.valueOf("08:30:00"));
            week.put(day + "Capacity", (double) WORKDAY_MILLIS);
        }
        service("createCalendarWeek", week);
        service("createCalendar", "calendarId", CALENDAR, "calendarWeekId", CALENDAR,
                "description", "MRP requirement aggregation test calendar");
        // Written as data: stock createFacility sequences its own id and requires an owner, while the suite needs
        // its MRQAGG_ ids, which removeFixture sweeps, and an owner on the plant only.
        for (String facilityId : UtilMisc.toList(PLANT, PLANT2, DC, S1, S3)) {
            // The plant's forecasts are read through its owner.
            create("Facility", "facilityId", facilityId, "facilityTypeId", "WAREHOUSE",
                    "facilityName", "MRP requirement aggregation test " + facilityId, "ownerPartyId",
                    PLANT.equals(facilityId) ? ORG : null);
        }
        // No service maintains a facility's calendars.
        create("FacilityCalendar", "facilityId", PLANT, "calendarId", CALENDAR, "facilityCalendarTypeId", "SHIPPING",
                "fromDate", days(-1));
        service("createFixedAsset", "fixedAssetId", AMC, "fixedAssetTypeId", "PRODUCTION_EQUIPMENT",
                "fixedAssetName", "MRP requirement aggregation test AMC", "locatedAtFacilityId", PLANT,
                "calendarId", CALENDAR);
        product(SKATEA, "FINISHED_GOOD", 0L);
        product(SKATEB, "FINISHED_GOOD", 0L);
        product(KITA, "FINISHED_GOOD", 0L);
        product(KITB, "FINISHED_GOOD", 0L);
        product(WHEEL, "RAW_MATERIAL", 1L);
        product(ITEM, "FINISHED_GOOD", 0L);
        for (String made : UtilMisc.toList(SKATEA, SKATEB, KITA, KITB)) {
            service("createProductAssoc", "productId", made, "productIdTo", WHEEL, "productAssocTypeId",
                    "MANUF_COMPONENT", "fromDate", days(-1), "quantity", BigDecimal.valueOf(4));
        }
        supplier(WHEEL, 5, BigDecimal.ZERO);
        supplier(ITEM, 3, BigDecimal.ZERO);
        routing(SKATEA);
        routing(SKATEB);
        for (String productId : UtilMisc.toList(SKATEA, SKATEB, WHEEL)) {
            productFacility(PLANT, productId);
        }
        for (String productId : UtilMisc.toList(KITA, KITB, WHEEL)) {
            productFacility(PLANT2, productId);
        }
        for (String facilityId : UtilMisc.toList(DC, S1, S3)) {
            productFacility(facilityId, ITEM);
        }
        // Written as data for the same reason: stock createFacilityGroup sequences its own id.
        create("FacilityGroup", "facilityGroupId", GROUP, "facilityGroupTypeId", "MGMT_STRUCTURE",
                "facilityGroupName", GROUP);
        service("addFacilityToGroup", "facilityGroupId", GROUP, "facilityId", PLANT, "fromDate", days(-1),
                "sequenceNum", 1L);
        service("addFacilityToGroup", "facilityGroupId", GROUP, "facilityId", PLANT2, "fromDate", days(-1),
                "sequenceNum", 2L);
        // The bill of materials, the routing and the calendars are read through the entity cache.
        for (String entityName : UtilMisc.toList("ProductAssoc", "WorkEffortGoodStandard", "WorkEffortAssoc",
                "WorkEffort", "TechDataCalendar", "TechDataCalendarWeek", "FacilityCalendar", "SupplierProduct")) {
            delegator.clearCacheLine(entityName);
        }
    }

    private void product(String productId, String typeId, Long bomLevel) throws Exception {
        service("createProduct", "productId", productId, "productTypeId", typeId, "internalName", productId,
                "isVirtual", "N", "isVariant", "N", "billOfMaterialLevel", bomLevel);
    }

    private void supplier(String productId, long leadDays, BigDecimal minimum) throws Exception {
        service("createSupplierProduct", "productId", productId, "partyId", SUPPLIER, "currencyUomId", "USD",
                "supplierProductId", productId, "minimumOrderQuantity", minimum, "availableFromDate", days(-30),
                "supplierPrefOrderId", "10_MAIN_SUPPL", "standardLeadTimeDays", BigDecimal.valueOf(leadDays),
                "lastPrice", BigDecimal.ONE);
    }

    /** Replaces WHEEL's supplier terms with a minimum order quantity. */
    private void minimumOrderQuantity(long minimum) throws Exception {
        GenericValue terms = EntityQuery.use(delegator).from("SupplierProduct").where("productId", WHEEL).queryFirst();
        service("removeSupplierProduct", "productId", WHEEL, "partyId", SUPPLIER, "currencyUomId", "USD",
                "minimumOrderQuantity", terms.getBigDecimal("minimumOrderQuantity"),
                "availableFromDate", terms.getTimestamp("availableFromDate"));
        supplier(WHEEL, 5, BigDecimal.valueOf(minimum));
        delegator.clearCacheLine("SupplierProduct");
    }

    /** A routing of one task on AMC: 15 minutes of setup and one minute a unit. */
    private void routing(String productId) throws Exception {
        String routingId = productId + "_ROU";
        String taskId = productId + "_AMC";
        service("createWorkEffort", "workEffortId", routingId, "workEffortTypeId", "ROUTING",
                "currentStatusId", "ROU_ACTIVE", "workEffortName", routingId, "revisionNumber", 1L);
        service("createWorkEffort", "workEffortId", taskId, "workEffortTypeId", "ROU_TASK",
                "currentStatusId", "ROU_ACTIVE", "workEffortName", taskId, "workEffortPurposeTypeId",
                "ROU_MANUFACTURING", "fixedAssetId", AMC, "revisionNumber", 1L, "estimatedSetupMillis", 900000D,
                "estimatedMilliSeconds", 60000D);
        service("createWorkEffortAssoc", "workEffortIdFrom", routingId, "workEffortIdTo", taskId,
                "workEffortAssocTypeId", "ROUTING_COMPONENT", "sequenceNum", 10L, "fromDate", days(-1));
        service("createWorkEffortGoodStandard", "workEffortId", routingId, "productId", productId,
                "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE", "fromDate", days(-1));
    }

    /** A ProductFacility row with no minimum and no days to ship. */
    private void productFacility(String facilityId, String productId) throws Exception {
        service("createProductFacility", "productId", productId, "facilityId", facilityId,
                "minimumStock", BigDecimal.ZERO, "daysToShip", 0L);
    }

    /** An inventory item holding the quantity on hand, received ten days ago. */
    private void stock(String facilityId, String productId, long quantity) throws Exception {
        // createInventoryItem needs an owner, which it otherwise takes from the facility, and only the plant has one.
        String itemId = (String) service("createInventoryItem", "productId", productId, "facilityId", facilityId,
                "inventoryItemTypeId", "NON_SERIAL_INV_ITEM", "ownerPartyId", ORG, "datetimeReceived", days(-10))
                .get("inventoryItemId");
        service("createInventoryItemDetail", "inventoryItemId", itemId, "quantityOnHandDiff",
                BigDecimal.valueOf(quantity), "availableToPromiseDiff", BigDecimal.valueOf(quantity));
    }

    /** A lane from the source into the destination, one day in transit. */
    private void lane(String source, String destination) throws Exception {
        service("createFacilityAssoc", "facilityId", source, "facilityIdTo", destination,
                "facilityAssocTypeId", "BACKUP_FACILITY", "fromDate", days(-1), "sequenceNum", 1L, "transitTime", 1L);
    }

    /**
     * A product's own lane from the source into the destination, one day in transit. A residual travels only on a
     * product list or a group lane: a destination drawing on its own facility lanes makes or buys what they cannot
     * cover (OFBIZ-13666).
     */
    private void productLane(String source, String destination, String productId) throws Exception {
        service("createProductFacilityAssoc", "productId", productId, "facilityId", source, "facilityIdTo",
                destination, "facilityAssocTypeId", "BACKUP_FACILITY", "fromDate", days(-1), "sequenceNum", 1L,
                "transitTime", 1L);
    }

    /**
     * An approved sales order shipping from the facility by the moment given. Written as data: OFBiz has no service
     * that writes an approved order without a cart and a store.
     */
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

    /**
     * A sales forecast of the plant's owner, with its line at the plant, for a period starting at the moment given; returns the forecast's id.
     * Written as data, as no service writes a forecast with its period.
     */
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
     * A rule saved through its services, made the facility's default when one is given. A value may end in ":" and the
     * number of periods.
     */
    private void rule(String ruleId, String facilityId, String... settingsAndValues) throws Exception {
        service("createMrpRule", "mrpRuleId", ruleId, "ruleName", ruleId);
        for (int i = 0; i < settingsAndValues.length; i += 2) {
            String[] value = settingsAndValues[i + 1].split(":");
            saved(save(ruleId, settingsAndValues[i], value[0], value.length > 1 ? value[1] : null));
        }
        if (facilityId != null) {
            defaultRule(facilityId, ruleId);
        }
    }

    private void defaultRule(String facilityId, String ruleId) throws Exception {
        service("updateFacility", "facilityId", facilityId, "defaultMrpRuleId", ruleId);
    }

    /** Saves a setting through createMrpRuleSetting, from now. */
    private Map<String, Object> save(String ruleId, String setting, String value, String qualifier) throws Exception {
        return getDispatcher().runSync("createMrpRuleSetting", UtilMisc.toMap("mrpRuleId", ruleId,
                "settingEnumId", setting, "settingValue", value, "qualifierValue", qualifier,
                "userLogin", userLogin(), "locale", Locale.ENGLISH));
    }

    /** Sets one field of a rule's rows of one setting as data, not through its services, as an import would. */
    private void storeSetting(String ruleId, String setting, String field, Object value) throws GenericEntityException {
        untrackedDelegator().storeByCondition("MrpRuleSetting", UtilMisc.toMap(field, value),
                EntityCondition.makeCondition(EntityCondition.makeCondition("mrpRuleId", ruleId),
                        EntityCondition.makeCondition("settingEnumId", setting)));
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

    /** Runs a service as the system user, failing the case when it fails. */
    private Map<String, Object> service(String name, Object... fieldsAndValues) throws Exception {
        return service(name, UtilMisc.<String, Object>toMap(fieldsAndValues));
    }

    private Map<String, Object> service(String name, Map<String, Object> fields) throws Exception {
        Map<String, Object> in = new HashMap<>(fields);
        in.values().removeIf(Objects::isNull);
        in.put("userLogin", userLogin());
        in.put("locale", Locale.ENGLISH);
        Map<String, Object> result = getDispatcher().runSync(name, in);
        assertFalse(ServiceUtil.isError(result), name + ": " + ServiceUtil.getErrorMessage(result));
        return result;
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

    private List<GenericValue> pegs(GenericValue requirement) throws GenericEntityException {
        return EntityQuery.use(delegator).from("RequirementPegging")
                .where("requirementId", requirement.getString("requirementId")).orderBy("peggingSeqId").queryList();
    }

    /** The peg of a requirement naming a demand. */
    private GenericValue pegOf(GenericValue requirement, String demandId) throws GenericEntityException {
        return pegs(requirement).stream().filter(peg -> demandId.equals(demandOf(peg))).findFirst()
                .orElseThrow(() -> new AssertionError("no peg for " + demandId));
    }

    /**
     * One line per requirement proposed at the facility for the product, the lines sorted: its quantity, then each peg
     * as the demand it names and its share, the pegs sorted by demand.
     */
    private String plan(String facilityId, String productId) throws GenericEntityException {
        List<String> lines = new ArrayList<>();
        for (GenericValue requirement : requirements(facilityId, productId)) {
            List<String> parts = new ArrayList<>();
            for (GenericValue peg : pegs(requirement)) {
                parts.add(demandOf(peg) + "=" + number(peg.getBigDecimal("quantity")));
            }
            parts.sort(null);
            parts.add(0, number(requirement.getBigDecimal("quantity")));
            lines.add(String.join(" ", parts));
        }
        lines.sort(null);
        return String.join("\n", lines);
    }

    /** A plan line: the quantity, then the pegs sorted. */
    private static String sorted(String quantity, String... pegs) {
        List<String> parts = new ArrayList<>(List.of(pegs));
        parts.sort(null);
        parts.add(0, quantity);
        return String.join(" ", parts);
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

    private List<GenericValue> events(String facilityId, String productId, String typeId)
            throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpEvent").where("facilityId", facilityId, "productId", productId,
                "mrpEventTypeId", typeId).queryList();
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

    /** The first such weekday at least two weeks from now, at 00:00: inside the horizon, past today's buckets. */
    private Timestamp next(DayOfWeek day) {
        LocalDate date = now.toLocalDateTime().toLocalDate().plusDays(14);
        while (date.getDayOfWeek() != day) {
            date = date.plusDays(1);
        }
        return Timestamp.valueOf(date.atStartOfDay());
    }

    /** The moment the facility's last Constrained run started, which its buckets are numbered from. */
    private Timestamp runStart(String facilityId) throws GenericEntityException {
        GenericValue header = EntityQuery.use(delegator).from("MrpRun").where("facilityId", facilityId,
                "mrpModeEnumId", CONSTRAINED).queryFirst();
        assertNotNull(header, "no Constrained run header for " + facilityId);
        return header.getTimestamp("startDatetime");
    }

    private static Timestamp plusDays(Timestamp moment, int days) {
        return Timestamp.valueOf(moment.toLocalDateTime().plusDays(days));
    }

    private static Timestamp plusHours(Timestamp moment, int hours) {
        return Timestamp.valueOf(moment.toLocalDateTime().plusHours(hours));
    }

    /**
     * How many weekdays lie between the first weekday on or after the run's day and a weekday: its day bucket at one
     * period, as the engine numbers the working days of its calendar from the day of the run's start.
     */
    private static int workingDayIndex(LocalDate runDay, LocalDate day) {
        int index = 0;
        for (LocalDate d = runDay; d.isBefore(day); d = d.plusDays(1)) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) {
                index++;
            }
        }
        return index;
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

    /** Removes every MRQAGG_ row, children before parents; safe to call when nothing is there. */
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
        // The inventory items' ids are the service's own, so they are found by their product.
        Set<String> items = new HashSet<>(EntityQuery.use(d).from("InventoryItem")
                .where(EntityCondition.makeCondition("productId", EntityOperator.LIKE, PREFIX + "%"))
                .getFieldList("inventoryItemId"));
        for (String itemId : items) {
            d.removeByAnd("InventoryItemDetail", "inventoryItemId", itemId);
            d.removeByAnd("InventoryItemStatus", "inventoryItemId", itemId);
            d.removeByAnd("InventoryItem", "inventoryItemId", itemId);
        }
        like(d, "ProductFacility", "productId");
        like(d, "ProductFacilityAssoc", "productId");
        like(d, "SupplierProduct", "productId");
        like(d, "ProductAssoc", "productId");
        like(d, "WorkEffortGoodStandard", "workEffortId");
        like(d, "WorkEffortAssoc", "workEffortIdFrom");
        // Written by the work effort keyword ECA and by createWorkEffort.
        like(d, "WorkEffortKeyword", "workEffortId");
        like(d, "WorkEffortStatus", "workEffortId");
        like(d, "WorkEffort", "workEffortId");
        like(d, "FixedAsset", "fixedAssetId");
        like(d, "TechDataCalendar", "calendarId");
        like(d, "TechDataCalendarWeek", "calendarWeekId");
        // Written by the product keyword ECA when a product is created.
        like(d, "ProductKeyword", "productId");
        like(d, "Product", "productId");
        like(d, "Facility", "facilityId");
        like(d, "PartyRole", "partyId");
        like(d, "PartyStatus", "partyId");
        like(d, "PartyGroup", "partyId");
        like(d, "Party", "partyId");
    }

    private static void like(Delegator d, String entityName, String field) throws GenericEntityException {
        d.removeByCondition(entityName, EntityCondition.makeCondition(field, EntityOperator.LIKE, PREFIX + "%"));
    }
}
