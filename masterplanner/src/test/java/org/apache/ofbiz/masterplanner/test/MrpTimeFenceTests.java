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
import java.util.ArrayList;
import java.util.Comparator;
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
import org.apache.ofbiz.manufacturing.techdata.TechDataServices;
import org.apache.ofbiz.masterplanner.MrpDaysToShip;
import org.apache.ofbiz.masterplanner.MrpShippingLegs;
import org.apache.ofbiz.masterplanner.MrpTimeFence;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.apache.ofbiz.testtools.JupiterTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * The cases of OFBIZ-13900, planning time fences, end to end on a plant and a small network of the suite's own, built
 * through the services that maintain them where one exists, and removed by each case under the MRPTF_ prefix, so
 * nothing is attached to an existing facility and a leaked row is never planned by anyone else's run.
 *
 * <p>MRPTF_PLANT ships on a weekday calendar from 08:30 and makes SKATE on AMC, on the same calendar, from 4 WHEEL;
 * WHEEL and BOLT are bought from MRPTF_SUPPLIER. MRPTF_DC ships ITEM to the stores on the same weekday calendar, its
 * SHIPPING calendar, which is the one a transfer fence out of it is counted on.</p>
 *
 * <p>The ticket dates its cases from a run on a Monday morning. The engine plans from the clock, so here every need
 * date is a number of working days from the case's start, walked through the calendar it is counted on, and every
 * date the engine computes is expected through the same walk from the moment the run started, as its header records
 * it: a fence ends N working days after the run's start, whatever the hour or the weekday the suite runs.</p>
 */
@JunitJupiterTest
public final class MrpTimeFenceTests implements JupiterTestHelper {

    private static final String PREFIX = "MRPTF_";
    private static final String PLANT = PREFIX + "PLANT";
    private static final String DC = PREFIX + "DC";
    private static final String S1 = PREFIX + "S1";
    private static final String S2 = PREFIX + "S2";
    private static final String S3 = PREFIX + "S3";
    /** The facility group a case runs as a Facility Group run. */
    private static final String NET = PREFIX + "NET";
    private static final String ORG = PREFIX + "ORG";
    private static final String SUPPLIER = PREFIX + "SUPPLIER";
    /** Weekdays from 08:30 for eight hours: the SHIPPING calendar of the plant and the DC, and AMC's. */
    private static final String CALENDAR = PREFIX + "WEEKDAYS";
    private static final String AMC = PREFIX + "AMC";
    /** Made on AMC from 4 WHEEL. */
    private static final String SKATE = PREFIX + "SKATE";
    /** Bought; its supplier's terms are set by the case. */
    private static final String WHEEL = PREFIX + "WHEEL";
    /** Bought in two days from a supplier with no fence. */
    private static final String BOLT = PREFIX + "BOLT";
    /** Bought in three days; moved from the DC to the stores. */
    private static final String ITEM = PREFIX + "ITEM";
    /** Made by the released production run that loads AMC. */
    private static final String FILLER = PREFIX + "FILLER";
    private static final String RULE = PREFIX + "RULE";
    private static final String RULE2 = PREFIX + "RULE2";
    private static final String HONOR = "MRS_HONOR_PLAN_FENCE";
    private static final String GEN_XFER = "MRS_GEN_XFER_REQ";
    private static final String TIME_FENCE = "MRP_CNST_TIME_FENCE";
    private static final String LEAD_TIME = "MRP_CNST_LEAD_TIME";
    private static final String CONSTRAINED = "MRP_CONSTRAINED";
    private static final String UNCONSTRAINED = "MRP_UNCONSTRAINED";
    private static final String LANE = "BACKUP_FACILITY";
    private static final int HORIZON_DAYS = 60;
    /** The transit of every lane of the suite, in days. */
    private static final int TRANSIT_DAYS = 1;
    private static final long WORKDAY_MILLIS = MrpDaysToShip.MILLIS_PER_WORK_DAY;
    /** How far a date the engine computed from its own clock may lie from the test's; a fence moves whole days. */
    private static final long CLOCK_TOLERANCE_MILLIS = 10L * 60L * 1000L;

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
     * CASE-1: with a production fence of 3 days but a rule without MRS_HONOR_PLAN_FENCE, SO-X's production run is
     * proposed inside the fence, on time and with no time fence constraint, and the whole plan is the one made with
     * no fence at all.
     */
    @Test
    @Order(1)
    public void testWithoutTheSettingNothingChanges() throws Exception {
        stock(PLANT, WHEEL, 10000);
        fence(PLANT, 3L);
        String soX = salesOrder(PLANT, SKATE, 60, workingDays(2));
        rule(RULE, PLANT);
        runAlone(PLANT);
        List<PlanLine> withFenceSet = plan(PLANT);
        GenericValue made = requirementFor(PLANT, SKATE, "orderId", soX);
        assertTrue(made.getTimestamp("requirementStartDate")
                .before(fenceEnd(3L, CALENDAR, runStart(PLANT))),
                "proposed inside the fence");
        assertFlags(pegOf(made, "orderId", soX), "N", "N");
        assertFalse(reasons("orderId", soX).contains(TIME_FENCE));
        fence(PLANT, null);
        runAlone(PLANT);
        assertSamePlan(withFenceSet, plan(PLANT));
    }

    /**
     * CASE-2: with the setting on and a production fence of 3 days, SO-X, wanted inside the fence, gets its
     * production run proposed at the fence's end although AMC has time free before it, Late, with
     * MRP_CNST_TIME_FENCE as its primary constraint, counted on the plant's SHIPPING calendar.
     */
    @Test
    @Order(2)
    public void testANewProductionRunStartsNoEarlierThanTheProductionFence() throws Exception {
        stock(PLANT, WHEEL, 10000);
        fence(PLANT, 3L);
        releasedRun(240);
        String soX = salesOrder(PLANT, SKATE, 60, workingDays(2));
        rule(RULE, PLANT, HONOR, "Y");
        runAlone(PLANT);
        GenericValue made = requirementFor(PLANT, SKATE, "orderId", soX);
        assertAt("SO-X's run starts at the fence", firstWorkingMoment(fenceEnd(3L, CALENDAR, runStart(PLANT))),
                made.getTimestamp("requirementStartDate"));
        assertFlags(pegOf(made, "orderId", soX), "Y", "N");
        GenericValue primary = primaryOf("orderId", soX);
        assertEquals(TIME_FENCE, primary.getString("constraintReasonEnumId"));
        assertEquals(SKATE, primary.getString("constraintProductId"));
        assertEquals(CALENDAR, primary.getString("constraintCalendarId"));
    }

    /**
     * CASE-3: SO-Y, wanted the week after, beyond the fence, gets its production run where it gets it with no fence,
     * on time and with no MRP_CNST_TIME_FENCE, while SO-X, inside the fence, is held to it.
     */
    @Test
    @Order(3)
    public void testADemandBeyondTheFenceIsNotAffected() throws Exception {
        stock(PLANT, WHEEL, 10000);
        String soX = salesOrder(PLANT, SKATE, 60, workingDays(2));
        String soY = salesOrder(PLANT, SKATE, 60, workingDays(7));
        rule(RULE, PLANT, HONOR, "Y");
        runAlone(PLANT);
        GenericValue unfenced = requirementFor(PLANT, SKATE, "orderId", soY);
        fence(PLANT, 3L);
        runAlone(PLANT);
        GenericValue fenced = requirementFor(PLANT, SKATE, "orderId", soY);
        assertAt("SO-Y's run starts as without the fence", unfenced.getTimestamp("requirementStartDate"),
                fenced.getTimestamp("requirementStartDate"));
        assertAt("and completes as without it", unfenced.getTimestamp("requiredByDate"),
                fenced.getTimestamp("requiredByDate"));
        assertTrue(fenced.getTimestamp("requirementStartDate")
                .after(fenceEnd(3L, CALENDAR, runStart(PLANT))),
                "beyond the fence");
        assertFlags(pegOf(fenced, "orderId", soY), "N", "N");
        assertFalse(reasons("orderId", soY).contains(TIME_FENCE));
        assertEquals(TIME_FENCE, primaryOf("orderId", soX).getString("constraintReasonEnumId"));
    }

    /**
     * CASE-4: an approved production run requirement for 60 SKATE due inside the fence serves SO-X on time: nothing
     * new is proposed for it, and the approved requirement is left as it was.
     */
    @Test
    @Order(4)
    public void testFirmSupplyInsideTheFenceStillServesTheDemandsThere() throws Exception {
        stock(PLANT, WHEEL, 10000);
        fence(PLANT, 3L);
        Timestamp firmDue = workingDays(1);
        Timestamp need = workingDays(2);
        String soX = salesOrder(PLANT, SKATE, 60, need);
        // Written as data: created approved through createRequirement, an internal requirement has its production run
        // created at once by an ECA, and the case is about the approved requirement itself.
        String approved = PREFIX + delegator.getNextSeqId("Requirement");
        create("Requirement", "requirementId", approved, "requirementTypeId", "INTERNAL_REQUIREMENT", "statusId",
                "REQ_APPROVED", "facilityId", PLANT, "productId", SKATE, "quantity", BigDecimal.valueOf(60),
                "requiredByDate", firmDue);
        create("RequirementStatus", "requirementId", approved, "statusId", "REQ_APPROVED", "statusDate", now);
        rule(RULE, PLANT, HONOR, "Y");
        runAlone(PLANT);
        assertTrue(requirements(PLANT, SKATE).isEmpty(), "nothing new is proposed for SKATE");
        assertTrue(pegsOfDemand("orderId", soX).isEmpty(), "SO-X is pegged to no proposal");
        GenericValue firm = EntityQuery.use(delegator).from("Requirement").where("requirementId", approved).queryOne();
        assertEquals("REQ_APPROVED", firm.getString("statusId"));
        assertQuantity("the approved quantity", 60, firm.getBigDecimal("quantity"));
        assertEquals(firmDue, firm.getTimestamp("requiredByDate"));
        List<GenericValue> receipts = EntityQuery.use(delegator).from("MrpEvent").where("facilityId", PLANT,
                "productId", SKATE, "mrpEventTypeId", "INTERNAL_REQ_RECP").queryList();
        assertEquals(1, receipts.size());
        assertFalse(receipts.get(0).getTimestamp("eventDate").after(need), "the approved run is done in time for SO-X");
    }

    /**
     * CASE-5: WHEEL, bought in 2 days from a supplier with a purchasing fence of 5 days and needed on the third working
     * day, is proposed to arrive at the end of the fence, 5 working days of the SUPPLIER calendar after the run,
     * ordered its lead time before that, Late, with MRP_CNST_TIME_FENCE; BOLT, from a supplier with no fence, is
     * proposed as without the setting.
     */
    @Test
    @Order(5)
    public void testAPurchaseArrivesNoEarlierThanTheSuppliersFence() throws Exception {
        supplier(WHEEL, 2, 5L);
        Timestamp need = supplierDays(now, 3);
        String soWheel = salesOrder(PLANT, WHEEL, 100, need);
        String soBolt = salesOrder(PLANT, BOLT, 100, need);
        rule(RULE, PLANT, HONOR, "Y");
        runAlone(PLANT);
        Timestamp start = runStart(PLANT);
        Timestamp fenceEnd = fenceEnd(5L, MrpDaysToShip.SUPPLIER, start);
        GenericValue wheel = requirementFor(PLANT, WHEEL, "orderId", soWheel);
        assertEquals("PRODUCT_REQUIREMENT", wheel.getString("requirementTypeId"));
        assertAt("WHEEL arrives at the fence", fenceEnd, wheel.getTimestamp("requiredByDate"));
        Timestamp orderedBy = supplierDays(fenceEnd, -2);
        assertAt("ordered its lead time before", orderedBy.before(start) ? start : orderedBy,
                wheel.getTimestamp("requirementStartDate"));
        assertFlags(pegOf(wheel, "orderId", soWheel), "Y", "N");
        GenericValue primary = primaryOf("orderId", soWheel);
        assertEquals(TIME_FENCE, primary.getString("constraintReasonEnumId"));
        assertEquals(supplierCalendar() == null ? null : MrpDaysToShip.SUPPLIER,
                primary.getString("constraintCalendarId"));
        assertFalse(reasons("orderId", soWheel).contains(LEAD_TIME), "the lead time alone is in time");
        GenericValue bolt = requirementFor(PLANT, BOLT, "orderId", soBolt);
        assertAt("BOLT arrives when needed", need, bolt.getTimestamp("requiredByDate"));
        assertFlags(pegOf(bolt, "orderId", soBolt), "N", "N");
        assertTrue(reasons("orderId", soBolt).isEmpty());
    }

    /**
     * CASE-6: with a lead time of 8 days, longer than the fence of 5, WHEEL arrives after its lead time, as without the
     * fence, and its peg records MRP_CNST_LEAD_TIME, not MRP_CNST_TIME_FENCE.
     */
    @Test
    @Order(6)
    public void testALeadTimeLongerThanTheFenceWins() throws Exception {
        supplier(WHEEL, 8, 5L);
        String soWheel = salesOrder(PLANT, WHEEL, 100, supplierDays(now, 3));
        rule(RULE, PLANT, HONOR, "Y");
        runAlone(PLANT);
        GenericValue wheel = requirementFor(PLANT, WHEEL, "orderId", soWheel);
        assertAt("WHEEL arrives after its lead time", supplierDays(runStart(PLANT), 8),
                wheel.getTimestamp("requiredByDate"));
        assertFlags(pegOf(wheel, "orderId", soWheel), "Y", "N");
        assertEquals(LEAD_TIME, primaryOf("orderId", soWheel).getString("constraintReasonEnumId"));
        assertFalse(reasons("orderId", soWheel).contains(TIME_FENCE));
    }

    /**
     * CASE-7: the DC's lane to Store 1 has a transfer fence of 2 days, its lane to Store 2 none. Store 1's transfer
     * ships at the end of the fence, counted on the DC's SHIPPING calendar, and arrives a day of transit after,
     * Late, with MRP_CNST_TIME_FENCE; Store 2's ships as without the setting, on time.
     */
    @Test
    @Order(7)
    public void testATransferShipsNoEarlierThanItsLanesFence() throws Exception {
        stock(DC, ITEM, 1000);
        productFacility(S1, ITEM);
        productFacility(S2, ITEM);
        lane(DC, S1, 2L);
        lane(DC, S2, null);
        Timestamp need = workingDays(2);
        String so1 = salesOrder(S1, ITEM, 10, need);
        String so2 = salesOrder(S2, ITEM, 10, need);
        rule(RULE, S1, GEN_XFER, "Y", HONOR, "Y");
        defaultRule(S2, RULE);
        runAlone(S1);
        runAlone(S2);
        assertTransferHeldToTheFence(S1, so1, 2L);
        assertTransferAsWithoutTheFence(S2, so2, need, 2L);
    }

    /**
     * CASE-8: Store 1, short of SKATE wanted inside the plant's production fence of 3 days, sends the residual to the
     * plant, whose rule honours the fences: the plant's production run for it is proposed at the end of its own
     * fence, Late, with MRP_CNST_TIME_FENCE, and the residual ships after that run completes.
     */
    @Test
    @Order(8)
    public void testAResidualMadeAtTheSourceStartsNoEarlierThanTheSourcesProductionFence() throws Exception {
        stock(PLANT, WHEEL, 10000);
        productFacility(S1, SKATE);
        productLane(PLANT, S1, SKATE);
        lane(PLANT, S1, null);
        fence(PLANT, 3L);
        String so = salesOrder(S1, SKATE, 60, workingDays(2));
        rule(RULE, S1, GEN_XFER, "Y", "MRS_XFER_RESID_ENUM", "MRP_RESID_SOURCE");
        rule(RULE2, PLANT, HONOR, "Y");
        group(NET, S1, PLANT);
        runGroup(CONSTRAINED);
        GenericValue residual = requirementFor(S1, SKATE, "orderId", so);
        assertEquals("TRANSFER_REQUIREMENT", residual.getString("requirementTypeId"));
        assertEquals(PLANT, residual.getString("facilityIdFrom"));
        assertEquals("Y", residual.getString("isXferResidual"));
        String residualId = residual.getString("requirementId");
        GenericValue made = requirementFor(PLANT, SKATE, "fromRequirementId", residualId);
        assertEquals("INTERNAL_REQUIREMENT", made.getString("requirementTypeId"));
        assertAt("the plant's run for the residual starts at its fence",
                firstWorkingMoment(fenceEnd(3L, CALENDAR, runStart(PLANT))), made.getTimestamp("requirementStartDate"));
        assertFlags(pegOf(made, "fromRequirementId", residualId), "Y", "N");
        assertEquals(TIME_FENCE, primaryOf("fromRequirementId", residualId).getString("constraintReasonEnumId"));
        assertFalse(residual.getTimestamp("requirementStartDate")
                .before(made.getTimestamp("requiredByDate")),
                "the residual ships after the run completes");
        assertEquals("Y", pegOf(residual, "orderId", so).getString("isLate"));
    }

    /**
     * CASE-9: a fence counts working days. Six working days always take in a weekend, so a fence of 6 days ends more
     * than a week after the run's start, at the walk through the plant's weekday calendar, and the run held to it
     * starts on a weekday.
     */
    @Test
    @Order(9)
    public void testAFenceCountsWorkingDays() throws Exception {
        stock(PLANT, WHEEL, 10000);
        fence(PLANT, 6L);
        String soX = salesOrder(PLANT, SKATE, 60, workingDays(2));
        rule(RULE, PLANT, HONOR, "Y");
        runAlone(PLANT);
        Timestamp start = runStart(PLANT);
        Timestamp fenceEnd = fenceEnd(6L, CALENDAR, start);
        Timestamp aWeekLater = UtilDateTime.addDaysToTimestamp(start, 7);
        assertTrue(fenceEnd.after(aWeekLater), "a weekend lies inside the fence: " + fenceEnd);
        Timestamp madeFrom = requirementFor(PLANT, SKATE, "orderId", soX).getTimestamp("requirementStartDate");
        assertAt("SO-X's run starts at the fence", firstWorkingMoment(fenceEnd), madeFrom);
        DayOfWeek day = madeFrom.toLocalDateTime().getDayOfWeek();
        assertTrue(day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY, "starts on a working day: " + day);
        assertEquals(TIME_FENCE, primaryOf("orderId", soX).getString("constraintReasonEnumId"));
    }

    /**
     * CASE-10: with the setting on and the production fence left empty, or set to 0, the plan is the one of CASE-1,
     * made under a rule without the setting.
     */
    @Test
    @Order(10)
    public void testAFenceLeftEmptyMeansNoFence() throws Exception {
        stock(PLANT, WHEEL, 10000);
        String soX = salesOrder(PLANT, SKATE, 60, workingDays(2));
        rule(RULE, PLANT, HONOR, "Y");
        runAlone(PLANT);
        List<PlanLine> empty = plan(PLANT);
        GenericValue made = requirementFor(PLANT, SKATE, "orderId", soX);
        assertTrue(made.getTimestamp("requirementStartDate")
                .before(fenceEnd(3L, CALENDAR, runStart(PLANT))),
                "proposed inside where a fence would be");
        assertFlags(pegOf(made, "orderId", soX), "N", "N");
        assertFalse(reasons("orderId", soX).contains(TIME_FENCE));
        fence(PLANT, 0L);
        runAlone(PLANT);
        assertSamePlan(empty, plan(PLANT));
        fence(PLANT, 3L);
        rule(RULE2, PLANT);
        runAlone(PLANT);
        assertSamePlan(empty, plan(PLANT));
    }

    /**
     * CASE-11: in a Facility Group run the DC's lanes to Store 1 and Store 3 both have a transfer fence of 2 days;
     * Store 1's rule honours the fences and Store 3's does not, so Store 1's transfer ships no earlier than its fence
     * and Store 3's ships as without it.
     */
    @Test
    @Order(11)
    public void testInAGroupRunEachMemberFollowsItsOwnRule() throws Exception {
        stock(DC, ITEM, 1000);
        productFacility(S1, ITEM);
        productFacility(S3, ITEM);
        lane(DC, S1, 2L);
        lane(DC, S3, 2L);
        Timestamp need = workingDays(2);
        String so1 = salesOrder(S1, ITEM, 10, need);
        String so3 = salesOrder(S3, ITEM, 10, need);
        rule(RULE, S1, GEN_XFER, "Y", HONOR, "Y");
        rule(RULE2, S3, GEN_XFER, "Y");
        group(NET, S1, S3, DC);
        runGroup(CONSTRAINED);
        assertTransferHeldToTheFence(S1, so1, 2L);
        assertTransferAsWithoutTheFence(S3, so3, need, 2L);
    }

    /**
     * CASE-12: as CASE-2, run in the Unconstrained mode, the plan is the classic one: SO-X's production run is
     * proposed inside the fence, and no peg records MRP_CNST_TIME_FENCE. Run as a Facility Group run, as a
     * single-facility Unconstrained run clears every facility's events.
     */
    @Test
    @Order(12)
    public void testTheUnconstrainedModeIgnoresTheFences() throws Exception {
        stock(PLANT, WHEEL, 10000);
        fence(PLANT, 3L);
        String soX = salesOrder(PLANT, SKATE, 60, workingDays(2));
        backorder(soX, PLANT, SKATE, 60);
        rule(RULE, PLANT, HONOR, "Y");
        group(NET, PLANT);
        runGroup(UNCONSTRAINED);
        List<GenericValue> made = EntityQuery.use(delegator).from("Requirement").where("facilityId", PLANT,
                "productId", SKATE, "statusId", "REQ_PROPOSED", "mrpModeEnumId", UNCONSTRAINED).queryList();
        assertEquals(1, made.size(), "one classic proposal for SO-X");
        Timestamp start = made.get(0).getTimestamp("requirementStartDate") != null
                ? made.get(0).getTimestamp("requirementStartDate") : made.get(0).getTimestamp("requiredByDate");
        assertTrue(start.before(fenceEnd(3L, CALENDAR, now)), "proposed inside the fence");
        assertFalse(reasons("orderId", soX).contains(TIME_FENCE));
        assertTrue(EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", PLANT, "mrpModeEnumId", CONSTRAINED).queryList().isEmpty(),
                "no Constrained plan was made");
    }

    // ---- transfer assertions -------------------------------------------------------------------------------------

    /**
     * The destination's transfer from the DC ships at the end of the lane's fence, counted from the destination's run
     * on the DC's SHIPPING calendar, arrives the transit after it, Late, with MRP_CNST_TIME_FENCE as its primary
     * constraint.
     */
    private void assertTransferHeldToTheFence(String destination, String orderId, long fenceDays)
            throws GenericEntityException {
        Timestamp start = runStart(destination);
        Timestamp fenceEnd = fenceEnd(fenceDays, CALENDAR, start);
        GenericValue transfer = requirementFor(destination, ITEM, "orderId", orderId);
        assertEquals("TRANSFER_REQUIREMENT", transfer.getString("requirementTypeId"));
        assertEquals(DC, transfer.getString("facilityIdFrom"));
        assertEquals("N", transfer.getString("isXferResidual"));
        assertAt(destination + " ships at the fence", fenceEnd, transfer.getTimestamp("requirementStartDate"));
        assertAt(destination + " arrives the transit after", legs(start).forward(DC, ITEM, fenceEnd, 0, TRANSIT_DAYS),
                transfer.getTimestamp("requiredByDate"));
        assertFlags(pegOf(transfer, "orderId", orderId), "Y", "N");
        GenericValue primary = primaryOf("orderId", orderId);
        assertEquals(TIME_FENCE, primary.getString("constraintReasonEnumId"));
        assertEquals(CALENDAR, primary.getString("constraintCalendarId"));
    }

    /**
     * The destination's transfer from the DC ships when the need walked back by the legs says, never before its run,
     * as without the setting: inside the fence the lane has, on time, and with no MRP_CNST_TIME_FENCE.
     */
    private void assertTransferAsWithoutTheFence(String destination, String orderId, Timestamp need,
            long laneFenceDays) throws GenericEntityException {
        Timestamp start = runStart(destination);
        MrpShippingLegs legs = legs(start);
        Timestamp back = legs.back(DC, ITEM, need, 0, TRANSIT_DAYS);
        Timestamp ship = back.before(start) ? start : back;
        GenericValue transfer = requirementFor(destination, ITEM, "orderId", orderId);
        assertEquals("TRANSFER_REQUIREMENT", transfer.getString("requirementTypeId"));
        assertEquals(DC, transfer.getString("facilityIdFrom"));
        assertAt(destination + " ships as without the fence", ship, transfer.getTimestamp("requirementStartDate"));
        assertAt(destination + " arrives the transit after", legs.forward(DC, ITEM, ship, 0, TRANSIT_DAYS),
                transfer.getTimestamp("requiredByDate"));
        assertTrue(transfer.getTimestamp("requirementStartDate").before(fenceEnd(laneFenceDays, CALENDAR, start)),
                destination + " ships inside the " + laneFenceDays + " days a fence would keep");
        assertFlags(pegOf(transfer, "orderId", orderId), "N", "N");
        assertFalse(reasons("orderId", orderId).contains(TIME_FENCE));
    }

    // ---- fixture -------------------------------------------------------------------------------------------------

    /** The plant, the DC, the stores and the products every case plans, all under the prefix. */
    private void factory() throws Exception {
        service("createPartyGroup", "partyId", SUPPLIER, "groupName", SUPPLIER);
        service("createPartyRole", "partyId", SUPPLIER, "roleTypeId", "SUPPLIER");
        service("createPartyGroup", "partyId", ORG, "groupName", ORG);
        Map<String, Object> week = UtilMisc.toMap("calendarWeekId", CALENDAR, "description",
                "MRP time fence test week");
        for (String day : UtilMisc.toList("monday", "tuesday", "wednesday", "thursday", "friday")) {
            week.put(day + "StartTime", Time.valueOf("08:30:00"));
            week.put(day + "Capacity", (double) WORKDAY_MILLIS);
        }
        service("createCalendarWeek", week);
        service("createCalendar", "calendarId", CALENDAR, "calendarWeekId", CALENDAR,
                "description", "MRP time fence test calendar");
        // Written as data: stock createFacility sequences its own id and requires an owner, while the suite needs its
        // MRPTF_ ids, which removeFixture sweeps, and an owner on the plant only.
        for (String facilityId : UtilMisc.toList(PLANT, DC, S1, S2, S3)) {
            create("Facility", "facilityId", facilityId, "facilityTypeId", "WAREHOUSE",
                    "facilityName", "MRP time fence test " + facilityId, "ownerPartyId",
                    PLANT.equals(facilityId) ? ORG : null);
        }
        // No service maintains a facility's calendars.
        for (String facilityId : UtilMisc.toList(PLANT, DC)) {
            create("FacilityCalendar", "facilityId", facilityId, "calendarId", CALENDAR,
                    "facilityCalendarTypeId", "SHIPPING", "fromDate", days(-1));
        }
        service("createFixedAsset", "fixedAssetId", AMC, "fixedAssetTypeId", "PRODUCTION_EQUIPMENT",
                "fixedAssetName", "MRP time fence test AMC", "locatedAtFacilityId", PLANT, "calendarId", CALENDAR);
        product(SKATE, "FINISHED_GOOD", 0L);
        product(FILLER, "FINISHED_GOOD", 0L);
        product(WHEEL, "RAW_MATERIAL", 1L);
        product(BOLT, "RAW_MATERIAL", 0L);
        product(ITEM, "FINISHED_GOOD", 0L);
        service("createProductAssoc", "productId", SKATE, "productIdTo", WHEEL, "productAssocTypeId",
                "MANUF_COMPONENT", "fromDate", days(-1), "quantity", BigDecimal.valueOf(4));
        supplier(BOLT, 2, null);
        supplier(ITEM, 3, null);
        routing(SKATE);
        for (String productId : UtilMisc.toList(SKATE, FILLER, WHEEL, BOLT)) {
            productFacility(PLANT, productId);
        }
        // The levels of the network of OFBIZ-13666, so a Facility Group run plans the stores, then the DC, then the
        // plant. Written as data: stock createFacilityGroup sequences its own id.
        level(PREFIX + "L0", 0L, PLANT);
        level(PREFIX + "L1", 1L, DC);
        level(PREFIX + "L2", 2L, S1, S2, S3);
        // The bill of materials, the routing and the calendars are read through the entity cache.
        for (String entityName : UtilMisc.toList("ProductAssoc", "WorkEffortGoodStandard", "WorkEffortAssoc",
                "WorkEffort", "TechDataCalendar", "TechDataCalendarWeek", "FacilityCalendar", "SupplierProduct",
                "Facility")) {
            delegator.clearCacheLine(entityName);
        }
    }

    private void product(String productId, String typeId, Long bomLevel) throws Exception {
        service("createProduct", "productId", productId, "productTypeId", typeId, "internalName", productId,
                "isVirtual", "N", "isVariant", "N", "billOfMaterialLevel", bomLevel);
    }

    /** The product's main supplier, with its lead time and purchasing fence; a null fence is none. */
    private void supplier(String productId, long leadDays, Long fenceDays) throws Exception {
        service("createSupplierProduct", "productId", productId, "partyId", SUPPLIER, "currencyUomId", "USD",
                "supplierProductId", productId, "minimumOrderQuantity", BigDecimal.ZERO, "availableFromDate",
                days(-30), "supplierPrefOrderId", "10_MAIN_SUPPL", "standardLeadTimeDays", BigDecimal.valueOf(leadDays),
                "planFreezeFence", fenceDays, "lastPrice", BigDecimal.ONE);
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

    /**
     * A released production run of FILLER at the plant, one minute a unit on AMC from the run's start, so AMC is
     * partly loaded and still has time free before the fence. Written as data, as the run is firm supply the case
     * only needs on file, not created through the production run services.
     */
    private void releasedRun(long quantity) throws GenericEntityException {
        String runId = PREFIX + "RUN";
        create("WorkEffort", "workEffortId", runId, "workEffortTypeId", "PROD_ORDER_HEADER",
                "currentStatusId", "PRUN_DOC_PRINTED", "facilityId", PLANT, "quantityToProduce",
                BigDecimal.valueOf(quantity), "quantityProduced", BigDecimal.ZERO, "estimatedStartDate", now,
                "estimatedCompletionDate", days(1));
        create("WorkEffortGoodStandard", "workEffortId", runId, "productId", FILLER,
                "workEffortGoodStdTypeId", "PRUN_PROD_DELIV", "statusId", "WEGS_CREATED", "fromDate", days(-1),
                "estimatedQuantity", (double) quantity);
        create("WorkEffort", "workEffortId", PREFIX + "RUNTASK", "workEffortTypeId", "PROD_ORDER_TASK",
                "workEffortParentId", runId, "currentStatusId", "PRUN_DOC_PRINTED", "facilityId", PLANT,
                "fixedAssetId", AMC, "priority", 1L, "estimatedStartDate", now, "estimatedSetupMillis", 0D,
                "estimatedMilliSeconds", 60000D);
    }

    /** A ProductFacility row with no minimum and no days to ship. */
    private void productFacility(String facilityId, String productId) throws Exception {
        service("createProductFacility", "productId", productId, "facilityId", facilityId,
                "minimumStock", BigDecimal.ZERO, "daysToShip", 0L);
    }

    /**
     * A ProductFacility row and one non-serialised item holding the quantity on hand, received ten days ago. The item
     * is written as data: createInventoryItem needs an owner, which only the plant has.
     */
    private void stock(String facilityId, String productId, long quantity) throws Exception {
        productFacilityIfMissing(facilityId, productId);
        create("InventoryItem", "inventoryItemId", PREFIX + delegator.getNextSeqId("InventoryItem"),
                "inventoryItemTypeId", "NON_SERIAL_INV_ITEM", "productId", productId, "facilityId", facilityId,
                "quantityOnHandTotal", BigDecimal.valueOf(quantity), "availableToPromiseTotal",
                BigDecimal.valueOf(quantity), "datetimeReceived", days(-10));
    }

    private void productFacilityIfMissing(String facilityId, String productId) throws Exception {
        if (EntityQuery.use(delegator).from("ProductFacility").where("facilityId", facilityId, "productId", productId)
                .queryOne() == null) {
            productFacility(facilityId, productId);
        }
    }

    /** Sets the facility's production fence; null leaves it empty. */
    private void fence(String facilityId, Long fenceDays) throws Exception {
        if (fenceDays == null) {
            // updateFacility leaves a field it is not given as it is, so emptying one is done as data.
            untrackedDelegator().storeByCondition("Facility", UtilMisc.toMap("planFreezeFence", null),
                    EntityCondition.makeCondition("facilityId", facilityId));
        } else {
            service("updateFacility", "facilityId", facilityId, "planFreezeFence", fenceDays);
        }
        delegator.clearCacheLine("Facility");
    }

    /** A FacilityAssoc lane from the source into the destination, a day in transit, with its transfer fence. */
    private void lane(String source, String destination, Long fenceDays) throws Exception {
        service("createFacilityAssoc", "facilityId", source, "facilityIdTo", destination,
                "facilityAssocTypeId", LANE, "fromDate", days(-1), "sequenceNum", 1L,
                "transitTime", (long) TRANSIT_DAYS, "planFreezeFence", fenceDays);
    }

    /**
     * A product's own lane from the source into the destination. A residual travels only on a product list or a
     * group lane: a destination drawing on its own facility lanes makes or buys what they cannot cover (OFBIZ-13666).
     */
    private void productLane(String source, String destination, String productId) throws Exception {
        service("createProductFacilityAssoc", "productId", productId, "facilityId", source, "facilityIdTo",
                destination, "facilityAssocTypeId", LANE, "fromDate", days(-1), "sequenceNum", 1L,
                "transitTime", (long) TRANSIT_DAYS);
    }

    /** A levelled facility group of the network, written as data with its members. */
    private void level(String groupId, long level, String... members) throws Exception {
        create("FacilityGroup", "facilityGroupId", groupId, "facilityGroupTypeId", "MGMT_STRUCTURE",
                "facilityGroupName", groupId, "facilityGroupLevel", level);
        for (String member : members) {
            service("addFacilityToGroup", "facilityGroupId", groupId, "facilityId", member, "fromDate", days(-1));
        }
    }

    /** The group a case runs, its members planned in the order given unless their levels say otherwise. */
    private void group(String groupId, String... members) throws Exception {
        create("FacilityGroup", "facilityGroupId", groupId, "facilityGroupTypeId", "MGMT_STRUCTURE",
                "facilityGroupName", groupId);
        long sequenceNum = 1L;
        for (String member : members) {
            service("addFacilityToGroup", "facilityGroupId", groupId, "facilityId", member, "fromDate", days(-1),
                    "sequenceNum", sequenceNum++);
        }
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
     * Reserves the order's line against an item of the product at the facility with nothing on hand, backordered, as
     * order entry leaves an approved order for stock the facility does not have. The classic engine reads a sales
     * order's facility from its reservation's inventory item, so an order with none is no demand there. Written as
     * data, as the reservation services would reserve against stock the case means not to have.
     */
    private void backorder(String orderId, String facilityId, String productId, long quantity)
            throws GenericEntityException {
        String itemId = PREFIX + delegator.getNextSeqId("InventoryItem");
        create("InventoryItem", "inventoryItemId", itemId, "inventoryItemTypeId", "NON_SERIAL_INV_ITEM",
                "productId", productId, "facilityId", facilityId, "quantityOnHandTotal", BigDecimal.ZERO,
                "availableToPromiseTotal", BigDecimal.valueOf(-quantity), "datetimeReceived", days(-10));
        create("OrderItemShipGrpInvRes", "orderId", orderId, "shipGroupSeqId", "00001", "orderItemSeqId", "00001",
                "inventoryItemId", itemId, "quantity", BigDecimal.valueOf(quantity), "quantityNotAvailable",
                BigDecimal.valueOf(quantity), "reservedDatetime", now);
    }

    /** A rule saved through its services, from now, made the facility's default when one is given. */
    private void rule(String ruleId, String facilityId, String... settingsAndValues) throws Exception {
        service("createMrpRule", "mrpRuleId", ruleId, "ruleName", ruleId);
        for (int i = 0; i < settingsAndValues.length; i += 2) {
            service("createMrpRuleSetting", "mrpRuleId", ruleId, "settingEnumId", settingsAndValues[i],
                    "settingValue", settingsAndValues[i + 1]);
        }
        if (facilityId != null) {
            defaultRule(facilityId, ruleId);
        }
    }

    private void defaultRule(String facilityId, String ruleId) throws Exception {
        service("updateFacility", "facilityId", facilityId, "defaultMrpRuleId", ruleId);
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

    /** A Constrained run of the facility alone: its wipe is scoped to its own facility, so the suite may use it. */
    private void runAlone(String facilityId) throws Exception {
        Map<String, Object> result = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityId", facilityId,
                "mrpMode", CONSTRAINED, "planningHorizonDays", HORIZON_DAYS, "userLogin", userLogin()));
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
    }

    /** A Facility Group run of the case's group in the mode given; an Unconstrained one clears only its members. */
    private void runGroup(String mode) throws Exception {
        Map<String, Object> result = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityGroupId", NET,
                "mrpMode", mode, "planningHorizonDays", HORIZON_DAYS, "userLogin", userLogin()));
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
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

    /** The pegging rows naming a demand: an order by its orderId, a requirement by its fromRequirementId. */
    private List<GenericValue> pegsOfDemand(String field, String demandId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("RequirementPegging").where(field, demandId)
                .orderBy("requirementId", "peggingSeqId").queryList();
    }

    /** The one proposed Constrained requirement of a product at a facility pegged to the demand. */
    private GenericValue requirementFor(String facilityId, String productId, String field, String demandId)
            throws GenericEntityException {
        Set<String> ids = pegsOfDemand(field, demandId).stream().map(peg -> peg.getString("requirementId"))
                .collect(Collectors.toSet());
        List<GenericValue> found = requirements(facilityId, productId).stream()
                .filter(requirement -> ids.contains(requirement.getString("requirementId")))
                .collect(Collectors.toList());
        assertEquals(1, found.size(), "proposed " + productId + " at " + facilityId + " for " + demandId);
        return found.get(0);
    }

    /** The peg of a requirement naming a demand. */
    private GenericValue pegOf(GenericValue requirement, String field, String demandId) throws GenericEntityException {
        GenericValue peg = EntityQuery.use(delegator).from("RequirementPegging")
                .where("requirementId", requirement.getString("requirementId"), field, demandId).queryFirst();
        assertNotNull(peg, "no peg of " + requirement.getString("requirementId") + " for " + demandId);
        return peg;
    }

    private List<GenericValue> constraintsOf(GenericValue peg) throws GenericEntityException {
        return EntityQuery.use(delegator).from("RequirementPeggingConstraint").where("requirementId",
                peg.getString("requirementId"), "peggingSeqId", peg.getString("peggingSeqId"))
                .orderBy("constraintSeqId").queryList();
    }

    /** Every constraint reason recorded on any peg of the demand. */
    private Set<String> reasons(String field, String demandId) throws GenericEntityException {
        Set<String> reasons = new HashSet<>();
        for (GenericValue peg : pegsOfDemand(field, demandId)) {
            constraintsOf(peg).forEach(constraint -> reasons.add(constraint.getString("constraintReasonEnumId")));
        }
        return reasons;
    }

    /** The demand's main constraint: the one row among all its pegging marked primary. */
    private GenericValue primaryOf(String field, String demandId) throws GenericEntityException {
        List<GenericValue> primaries = new ArrayList<>();
        for (GenericValue peg : pegsOfDemand(field, demandId)) {
            constraintsOf(peg).stream().filter(constraint -> "Y".equals(constraint.getString("isPrimary")))
                    .forEach(primaries::add);
        }
        assertEquals(1, primaries.size(), "one primary constraint for " + demandId);
        return primaries.get(0);
    }

    private static void assertFlags(GenericValue peg, String late, String shorted) {
        assertEquals(late, peg.getString("isLate"), "late");
        assertEquals(shorted, peg.getString("isShort"), "short");
    }

    private static void assertQuantity(String what, long expected, BigDecimal actual) {
        assertNotNull(actual, what + ": no quantity");
        assertEquals(0, BigDecimal.valueOf(expected).compareTo(actual), what + ": " + actual);
    }

    /**
     * One proposed requirement of a plan: its type, product, source, quantity and each peg's demand, share, flags and
     * constraints, the primary one starred, as the key; its start and required-by dates beside it.
     */
    private record PlanLine(String key, Timestamp start, Timestamp requiredBy) {
    }

    /** Every proposed Constrained requirement of a facility's latest rule, sorted by its key, then its start. */
    private List<PlanLine> plan(String facilityId) throws GenericEntityException {
        List<PlanLine> lines = new ArrayList<>();
        for (GenericValue requirement : EntityQuery.use(delegator).from("Requirement").where(
                EntityCondition.makeCondition("facilityId", facilityId),
                EntityCondition.makeCondition("statusId", "REQ_PROPOSED"),
                EntityCondition.makeCondition("mrpModeEnumId", CONSTRAINED),
                EntityCondition.makeCondition("mrpRuleId",
                        MrpTestPlans.latestConstrainedRule(delegator, facilityId))).queryList()) {
            List<String> pegs = new ArrayList<>();
            for (GenericValue peg : EntityQuery.use(delegator).from("RequirementPegging")
                    .where("requirementId", requirement.getString("requirementId")).queryList()) {
                List<String> constraints = new ArrayList<>();
                for (GenericValue constraint : constraintsOf(peg)) {
                    constraints.add(constraint.getString("constraintReasonEnumId")
                            + ("Y".equals(constraint.getString("isPrimary")) ? "*" : ""));
                }
                constraints.sort(null);
                pegs.add(demandOf(peg) + "=" + number(peg.getBigDecimal("quantity")) + " " + peg.getString("isLate")
                        + peg.getString("isShort") + " " + constraints);
            }
            pegs.sort(null);
            lines.add(new PlanLine(String.join("|", requirement.getString("requirementTypeId"),
                    requirement.getString("productId"), String.valueOf(requirement.getString("facilityIdFrom")),
                    number(requirement.getBigDecimal("quantity")), String.join(", ", pegs)),
                    requirement.getTimestamp("requirementStartDate"), requirement.getTimestamp("requiredByDate")));
        }
        lines.sort(Comparator.comparing(PlanLine::key).thenComparing(PlanLine::start,
                Comparator.nullsFirst(Comparator.naturalOrder())));
        return lines;
    }

    /** Two plans alike: the same requirements and pegging, each dated alike within the clock tolerance. */
    private static void assertSamePlan(List<PlanLine> expected, List<PlanLine> actual) {
        assertEquals(expected.stream().map(PlanLine::key).collect(Collectors.toList()),
                actual.stream().map(PlanLine::key).collect(Collectors.toList()),
                "the same requirements");
        for (int i = 0; i < expected.size(); i++) {
            assertAlike(expected.get(i).key() + " start", expected.get(i).start(), actual.get(i).start());
            assertAlike(expected.get(i).key() + " required by", expected.get(i).requiredBy(),
                    actual.get(i).requiredBy());
        }
    }

    private static void assertAlike(String what, Timestamp expected, Timestamp actual) {
        if (expected == null || actual == null) {
            assertEquals(expected, actual, what);
        } else {
            assertAt(what, expected, actual);
        }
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

    /** The case's start walked forward so many working days through the suite's weekday calendar. */
    private Timestamp workingDays(int n) {
        return TechDataServices.addForward(calendar(), now, n * WORKDAY_MILLIS);
    }

    /**
     * A moment walked so many working days through the SUPPLIER calendar, forward or back, as the engine walks a
     * supplier's lead time; plain days when there is no SUPPLIER calendar.
     */
    private Timestamp supplierDays(Timestamp from, int n) {
        GenericValue supplier = supplierCalendar();
        if (supplier == null) {
            return UtilDateTime.addDaysToTimestamp(from, n);
        }
        return n < 0 ? TechDataServices.addBackward(supplier, from, -n * WORKDAY_MILLIS)
                : TechDataServices.addForward(supplier, from, n * WORKDAY_MILLIS);
    }

    /**
     * The end of a fence of so many days from a run's start, counted on the calendar given as the engine counts it
     * ({@link MrpTimeFence#of}); in plain days when there is no such calendar.
     */
    private Timestamp fenceEnd(long fenceDays, String calendarId, Timestamp runStart) {
        GenericValue calendar = MrpDaysToShip.techDataCalendar(delegator, calendarId);
        return MrpTimeFence.of(fenceDays, calendar, calendar == null ? null : calendarId, runStart,
                TechDataServices::addForward).end();
    }

    /** The first moment at or after the one given that AMC, on the suite's calendar, can work. */
    private Timestamp firstWorkingMoment(Timestamp moment) {
        GenericValue calendar = calendar();
        if (TechDataServices.capacityRemaining(calendar, moment) > 0L) {
            return moment;
        }
        return (Timestamp) TechDataServices.startNextDay(calendar, moment).get("dateTo");
    }

    private GenericValue calendar() {
        return MrpDaysToShip.techDataCalendar(delegator, CALENDAR);
    }

    private GenericValue supplierCalendar() {
        return MrpDaysToShip.techDataCalendar(delegator, MrpDaysToShip.SUPPLIER);
    }

    /**
     * The legs of a run started at the moment given. The DC, the only source, has a SHIPPING calendar, so the days to
     * ship and the transit are both walked through it and no product calendar is read.
     */
    private MrpShippingLegs legs(Timestamp runStart) {
        return new MrpShippingLegs(delegator, runStart, productId -> null);
    }

    /** The moment the facility's last Constrained run started, which every date of its plan is measured from. */
    private Timestamp runStart(String facilityId) throws GenericEntityException {
        GenericValue header = EntityQuery.use(delegator).from("MrpRun").where("facilityId", facilityId,
                "mrpModeEnumId", CONSTRAINED).queryFirst();
        assertNotNull(header, "no Constrained run header for " + facilityId);
        return header.getTimestamp("startDatetime");
    }

    /**
     * Asserts a date the engine wrote. The engine reads the clock a moment after the case does, so a date it holds at
     * its own run moment, or walks from it, can differ from the case's by that moment; a fence moves whole days.
     */
    private static void assertAt(String what, Timestamp expected, Timestamp actual) {
        assertNotNull(actual, what + ": no date");
        assertTrue(Math.abs(expected.getTime() - actual.getTime()) <= CLOCK_TOLERANCE_MILLIS,
                what + ": expected about " + expected + " but was " + actual);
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

    /** Removes every MRPTF_ row, children before parents; safe to call when nothing is there. */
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
        like(d, "OrderItemShipGrpInvRes", "orderId");
        like(d, "OrderItemShipGroupAssoc", "orderId");
        like(d, "OrderItem", "orderId");
        like(d, "OrderItemShipGroup", "orderId");
        like(d, "OrderStatus", "orderId");
        like(d, "OrderHeader", "orderId");
        // The fixture facilities' default rules are fixture rules, so they are cleared before the rules go.
        d.storeByCondition("Facility", UtilMisc.toMap("defaultMrpRuleId", null),
                EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%"));
        like(d, "MrpRuleSetting", "mrpRuleId");
        like(d, "MrpRule", "mrpRuleId");
        like(d, "FacilityGroupMember", "facilityGroupId");
        like(d, "FacilityGroupMember", "facilityId");
        like(d, "FacilityGroup", "facilityGroupId");
        like(d, "FacilityAssoc", "facilityId");
        like(d, "FacilityAssoc", "facilityIdTo");
        like(d, "ProductFacilityAssoc", "productId");
        like(d, "FacilityCalendar", "facilityId");
        // The inventory items' ids are the suite's own, but an item the engine or an ECA wrote is found by its product.
        Set<String> items = new HashSet<>(EntityQuery.use(d).from("InventoryItem")
                .where(EntityCondition.makeCondition("productId", EntityOperator.LIKE, PREFIX + "%"))
                .getFieldList("inventoryItemId"));
        for (String itemId : items) {
            d.removeByAnd("InventoryItemDetail", "inventoryItemId", itemId);
            d.removeByAnd("InventoryItemStatus", "inventoryItemId", itemId);
            d.removeByAnd("InventoryItem", "inventoryItemId", itemId);
        }
        like(d, "ProductFacility", "productId");
        like(d, "SupplierProduct", "productId");
        like(d, "ProductAssoc", "productId");
        like(d, "WorkEffortGoodStandard", "workEffortId");
        like(d, "WorkEffortAssoc", "workEffortIdFrom");
        // Written by the work effort keyword ECA and by createWorkEffort.
        like(d, "WorkEffortKeyword", "workEffortId");
        like(d, "WorkEffortStatus", "workEffortId");
        // A production run task before the run it belongs to.
        like(d, "WorkEffort", "workEffortParentId");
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
