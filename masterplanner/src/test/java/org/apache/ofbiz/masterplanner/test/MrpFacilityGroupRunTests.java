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
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilHttp;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.DelegatorFactory;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.entity.util.EntityUtil;
import org.apache.ofbiz.masterplanner.MrpCapacityBuilder;
import org.apache.ofbiz.masterplanner.MrpCapacityLedger;
import org.apache.ofbiz.masterplanner.MrpDraftPlan;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.apache.ofbiz.testtools.JupiterTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * Integration tests for running MRP over a facility group: one plan, one mrpId and one header per member, joined
 * by a batch, with the cycle's wipe confined to its members and the whole cycle kept or lost together - each member
 * committed as a draft, the drafts made the plan of record only once every member is planned.
 *
 * <p>Everything here builds its own fixture and removes it again, and no case runs a single-facility
 * Unconstrained plan: that run clears every facility's Unconstrained events, the live database's included. The
 * Unconstrained cases therefore run as group cycles, whose wipe reaches only their members.</p>
 */
@JunitJupiterTest
public final class MrpFacilityGroupRunTests implements JupiterTestHelper {

    private static final String PREFIX = "MRPGRP_";
    private static final String FAC1 = "MRPGRP_FAC1";
    private static final String FAC2 = "MRPGRP_FAC2";
    /** Never a member of the cycle under test: the facility whose plan must survive it. */
    private static final String FAC3 = "MRPGRP_FAC3";
    private static final String NETWORK = "MRPGRP_NET";
    private static final String SOLO = "MRPGRP_SOLO";
    private static final String OTHER = "MRPGRP_OTHER";
    private static final String NET_RULE = "MRPGRP_NET_RULE";
    private static final String SOLO_RULE = "MRPGRP_SOLO_RULE";
    private static final String RUN_RULE = "MRPGRP_RUN_RULE";
    private static final String CALENDAR = "MRPGRP_CAL";
    private static final String WEEK = "MRPGRP_WEEK";
    private static final long TWO_HOURS = 2L * 60L * 60L * 1000L;
    private static final int HORIZON_DAYS = 14;
    private static final String PRODUCT = "MRPGRP_WIDGET";
    /** A made product, built from SUB, which is built from PART; only the cases that need it stock it anywhere. */
    private static final String ASSY = "MRPGRP_ASSY";
    private static final String SUB = "MRPGRP_SUB";
    private static final String PART = "MRPGRP_PART";
    private static final String ORDER = "MRPGRP_SO1";
    private static final String CONSTRAINED = "MRP_CONSTRAINED";
    private static final String UNCONSTRAINED = "MRP_UNCONSTRAINED";
    /** The organization that owns FAC1 and FAC2 in the forecast cases, as Company owns every MFGX_NETWORK facility. */
    private static final String ORG = "MRPGRP_ORG";

    private Delegator delegator;

    @BeforeEach
    protected void setUp() throws Exception {
        delegator = getDelegator();
        removeFixture();
        untracked().create("Product", UtilMisc.toMap("productId", PRODUCT, "productTypeId", "FINISHED_GOOD",
                "internalName", "MRP group run test widget", "isVirtual", "N", "isVariant", "N"));
        // Minimum stock with nothing on hand is demand without any order or inventory row, and a different figure
        // per facility makes a plan that leaked between facilities visible in its quantities.
        facility(FAC1, 5L);
        facility(FAC2, 7L);
        facility(FAC3, 11L);
    }

    @AfterEach
    protected void tearDown() throws Exception {
        removeFixture();
    }

    private void facility(String facilityId, long minimumStock) throws Exception {
        untracked().create("Facility", UtilMisc.toMap("facilityId", facilityId, "facilityTypeId", "WAREHOUSE",
                "facilityName", "MRP group run test " + facilityId));
        untracked().create("ProductFacility", UtilMisc.toMap("productId", PRODUCT, "facilityId", facilityId,
                "minimumStock", BigDecimal.valueOf(minimumStock)));
    }

    /** Delete every row this suite, or a run it starts, creates - children before parents. */
    private void removeFixture() throws Exception {
        EntityCondition facilityLike = EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%");
        // By product rather than by facility or run: classic events carry no facility, and an event whose run
        // header has since been replaced belongs to no run left to find it by. The fixture facilities stock and sell
        // only fixture products, so every event a fixture run writes is about one of them.
        EntityCondition productLike = EntityCondition.makeCondition("productId", EntityOperator.LIKE, PREFIX + "%");
        delegator.removeByCondition("MrpEvent", productLike);
        delegator.removeByCondition("MrpRun", facilityLike);
        // The fixture requirements' pegging first: it names the fixture orders and the requirements' parents.
        List<String> fixtureRequirementIds = EntityQuery.use(delegator).from("Requirement").where(facilityLike)
                .getFieldList("requirementId");
        if (!fixtureRequirementIds.isEmpty()) {
            EntityCondition ofRequirements = EntityCondition.makeCondition("requirementId", EntityOperator.IN,
                    fixtureRequirementIds);
            delegator.removeByCondition("RequirementFixedAsset", ofRequirements);
            delegator.removeByCondition("RequirementPeggingConstraint", ofRequirements);
            delegator.removeByCondition("RequirementPegging", ofRequirements);
        }
        EntityCondition orderLike = EntityCondition.makeCondition("orderId", EntityOperator.LIKE, PREFIX + "%");
        for (String orderEntity : UtilMisc.toList("OrderItemShipGroupAssoc", "OrderItem", "OrderItemShipGroup",
                "OrderHeader")) {
            untracked().removeByCondition(orderEntity, orderLike);
        }
        for (GenericValue requirement : EntityQuery.use(delegator).from("Requirement").where(facilityLike).queryList()) {
            String requirementId = requirement.getString("requirementId");
            delegator.removeByAnd("RequirementStatus", UtilMisc.toMap("requirementId", requirementId));
            delegator.removeByAnd("RequirementRole", UtilMisc.toMap("requirementId", requirementId));
            requirement.remove();
        }
        EntityCondition groupLike = EntityCondition.makeCondition("facilityGroupId", EntityOperator.LIKE, PREFIX + "%");
        // The fixture facilities' and groups' default rules are fixture rules, so they are cleared before the rules go.
        Map<String, Object> noDefault = UtilMisc.toMap("defaultMrpRuleId", null);
        untracked().storeByCondition("Facility", noDefault, facilityLike);
        untracked().storeByCondition("FacilityGroup", noDefault, groupLike);
        delegator.removeByCondition("MrpRule", EntityCondition.makeCondition("mrpRuleId", EntityOperator.LIKE,
                PREFIX + "%"));
        delegator.removeByCondition("FacilityGroupMember", groupLike);
        delegator.removeByCondition("FacilityGroup", groupLike);
        // Pool members before their pool, then the calendar the machines use.
        untracked().removeByCondition("FixedAsset",
                EntityCondition.makeCondition("parentFixedAssetId", EntityOperator.LIKE, PREFIX + "%"));
        untracked().removeByCondition("FixedAsset",
                EntityCondition.makeCondition("fixedAssetId", EntityOperator.LIKE, PREFIX + "%"));
        untracked().removeByAnd("TechDataCalendar", UtilMisc.toMap("calendarId", CALENDAR));
        untracked().removeByAnd("TechDataCalendarWeek", UtilMisc.toMap("calendarWeekId", WEEK));
        // Forecast lines name a fixture facility, and forecasts and periods the fixture organization.
        untracked().removeByCondition("SalesForecastDetail",
                EntityCondition.makeCondition("salesForecastId", EntityOperator.LIKE, PREFIX + "%"));
        untracked().removeByCondition("SalesForecast",
                EntityCondition.makeCondition("salesForecastId", EntityOperator.LIKE, PREFIX + "%"));
        untracked().removeByCondition("CustomTimePeriod",
                EntityCondition.makeCondition("customTimePeriodId", EntityOperator.LIKE, PREFIX + "%"));
        untracked().removeByCondition("ProductFacility", facilityLike);
        untracked().removeByCondition("ProductAssoc", productLike);
        untracked().removeByCondition("ProductKeyword", productLike);
        untracked().removeByCondition("Product", productLike);
        untracked().removeByCondition("Facility", facilityLike);
        // The facilities named the organization as their owner, so it goes after them.
        untracked().removeByAnd("Party", UtilMisc.toMap("partyId", ORG));
    }

    /**
     * The delegator without the test runner's operation journal, used for the fixture's master data.
     *
     * <p>The runner undoes a suite by replaying the inverse of every write it journalled, so a row this suite
     * deletes through the journalled delegator comes back afterwards. Off the journal, a create and its delete
     * simply pair up.</p>
     */
    private Delegator untracked() {
        return DelegatorFactory.getDelegator(delegator.getOriginalDelegatorName());
    }

    /**
     * The header of a facility's latest plan in one mode, or null. A facility keeps a plan per rule (Scenario Planning),
     * so a case that plans it under a second rule reads that run's header; the first rule's stays beside it.
     */
    private GenericValue header(String facilityId, String mode) throws Exception {
        return EntityQuery.use(delegator).from("MrpRun").where("facilityId", facilityId, "mrpModeEnumId", mode)
                .orderBy("-startDatetime").queryFirst();
    }

    /** FAC1 and FAC2 owned by one organization, so a forecast line of the organization could be planned at either. */
    private void ownedByOneOrganization() throws Exception {
        untracked().create("Party", UtilMisc.toMap("partyId", ORG, "partyTypeId", "PARTY_GROUP"));
        untracked().storeByCondition("Facility", UtilMisc.toMap("ownerPartyId", ORG),
                EntityCondition.makeCondition("facilityId", EntityOperator.IN, UtilMisc.toList(FAC1, FAC2)));
    }

    /**
     * A forecast of the organization for a period starting in two days, with line 00001 of PRODUCT at the facility
     * given, or at none when it is null; returns the forecast's id.
     */
    private String forecast(String facilityId, long quantity) throws Exception {
        return forecast(facilityId, quantity, true);
    }

    /** As {@link #forecast(String, long)}, or with no period at all when withPeriod is false. */
    private String forecast(String facilityId, long quantity, boolean withPeriod) throws Exception {
        String periodId = null;
        if (withPeriod) {
            periodId = PREFIX + delegator.getNextSeqId("CustomTimePeriod");
            Timestamp from = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 2);
            untracked().create("CustomTimePeriod", UtilMisc.toMap("customTimePeriodId", periodId,
                    "periodTypeId", "FISCAL_MONTH", "organizationPartyId", ORG, "fromDate", from,
                    "thruDate", UtilDateTime.addDaysToTimestamp(from, 30)));
        }
        String forecastId = PREFIX + delegator.getNextSeqId("SalesForecast");
        untracked().create("SalesForecast", UtilMisc.toMap("salesForecastId", forecastId, "organizationPartyId", ORG,
                "customTimePeriodId", periodId));
        untracked().create("SalesForecastDetail", UtilMisc.toMap("salesForecastId", forecastId,
                "salesForecastDetailId", "00001", "productId", PRODUCT, "quantity", BigDecimal.valueOf(quantity),
                "facilityId", facilityId));
        return forecastId;
    }

    /** The facilities whose requirements in one mode are pegged to line 00001 of the forecast, sorted and joined. */
    private String peggedAt(String forecastId, String mode) throws Exception {
        List<String> facilities = new ArrayList<>();
        for (GenericValue peg : EntityQuery.use(delegator).from("RequirementPegging")
                .where("salesForecastId", forecastId, "salesForecastDetailId", "00001").queryList()) {
            GenericValue requirement = EntityQuery.use(delegator).from("Requirement")
                    .where("requirementId", peg.getString("requirementId")).queryOne();
            if (mode.equals(requirement.getString("mrpModeEnumId"))
                    && !facilities.contains(requirement.getString("facilityId"))) {
                facilities.add(requirement.getString("facilityId"));
            }
        }
        Collections.sort(facilities);
        return String.join(",", facilities);
    }

    private static int occurrences(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
            count++;
        }
        return count;
    }

    private void assertAForecastLineIsPlannedOnlyAtItsFacility(String mode) throws Exception {
        assertAForecastLineIsPlannedOnlyAtItsFacility(mode, true);
    }

    private void assertAForecastLineIsPlannedOnlyAtItsFacility(String mode, boolean withPeriod) throws Exception {
        ownedByOneOrganization();
        String forecastId = forecast(FAC1, 20L, withPeriod);
        group(NETWORK, FAC1, 1L, FAC2, 2L);

        Map<String, Object> run = runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", mode));

        assertEquals(FAC1, peggedAt(forecastId, mode), "the line is planned at its own facility, and only there");
        String messages = String.valueOf(run.get("msgResult"));
        assertFalse(messages.contains("has no facility"), messages);
    }

    private void assertAForecastLineWithoutAFacilityIsReportedNotPlanned(String mode) throws Exception {
        ownedByOneOrganization();
        String forecastId = forecast(null, 20L);
        // A line with only an amount was never planned, so it is not reported either.
        untracked().create("SalesForecastDetail", UtilMisc.toMap("salesForecastId", forecastId,
                "salesForecastDetailId", "00002", "productId", PRODUCT, "amount", new BigDecimal("1000")));
        group(NETWORK, FAC1, 1L, FAC2, 2L);

        Map<String, Object> run = runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", mode));

        assertEquals("", peggedAt(forecastId, mode), "a line without a facility is planned nowhere");
        String messages = String.valueOf(run.get("msgResult"));
        assertEquals(2, occurrences(messages,
                "Sales forecast " + forecastId + ", line 00001 for " + PRODUCT + ", has no facility, so it was not planned."),
                "reported once by each member's run: " + messages);
        assertFalse(messages.contains("line 00002"), messages);
    }

    /** FC-1: a forecast line at FAC1 is planned at FAC1 only, though FAC2 has the same owner. */
    @Test
    @Order(1)
    public void testAForecastLineIsPlannedOnlyAtItsFacilityConstrained() throws Exception {
        assertAForecastLineIsPlannedOnlyAtItsFacility(CONSTRAINED);
    }

    /** FC-2: a forecast line without a facility is planned nowhere, and each member's run reports it once. */
    @Test
    @Order(2)
    public void testAForecastLineWithoutAFacilityIsReportedNotPlannedConstrained() throws Exception {
        assertAForecastLineWithoutAFacilityIsReportedNotPlanned(CONSTRAINED);
    }

    /** FC-3: FC-1 in the Unconstrained engine, run as a group because that engine must never run alone in a test. */
    @Test
    @Order(3)
    public void testAForecastLineIsPlannedOnlyAtItsFacilityUnconstrained() throws Exception {
        assertAForecastLineIsPlannedOnlyAtItsFacility(UNCONSTRAINED);
    }

    /** FC-4: FC-2 in the Unconstrained engine. */
    @Test
    @Order(4)
    public void testAForecastLineWithoutAFacilityIsReportedNotPlannedUnconstrained() throws Exception {
        assertAForecastLineWithoutAFacilityIsReportedNotPlanned(UNCONSTRAINED);
    }

    /** FC-5: a forecast without a period is due on the day of the run, as minimum stock is, so it is planned. */
    @Test
    @Order(5)
    public void testAForecastWithoutAPeriodIsPlannedAtItsFacilityConstrained() throws Exception {
        assertAForecastLineIsPlannedOnlyAtItsFacility(CONSTRAINED, false);
    }

    /** FC-6: FC-5 in the Unconstrained engine. */
    @Test
    @Order(6)
    public void testAForecastWithoutAPeriodIsPlannedAtItsFacilityUnconstrained() throws Exception {
        assertAForecastLineIsPlannedOnlyAtItsFacility(UNCONSTRAINED, false);
    }

    /** A single-facility run belongs to no batch: only a group run gives its headers one. */
    @Test
    @Order(7)
    public void testASingleFacilityRunBelongsToNoBatch() throws Exception {
        Map<String, Object> run = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityId", FAC3,
                "mrpMode", CONSTRAINED, "userLogin", getUserLogin()));

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        GenericValue header = header(FAC3, CONSTRAINED);
        assertNotNull(header);
        assertTrue(header.getModelEntity().isField("mrpBatchId"), "the header carries a batch field");
        assertNull(header.getString("mrpBatchId"));
    }

    /**
     * Run one facility as a cycle runs a member: marked by the group and a batch, so its plan is a draft of that
     * batch and neither engine clears anything. Nothing publishes it afterwards, which is exactly what a cycle stopped
     * with the server leaves behind.
     */
    private Map<String, Object> runAsCycleMember(String facilityId, String mode, String batchId) throws Exception {
        group(NETWORK);
        Map<String, Object> run = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityId", facilityId,
                "mrpMode", mode, "runFacilityGroupId", NETWORK, "mrpBatchId", batchId, "userLogin", getUserLogin()));
        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        return run;
    }

    /** A facility's proposed requirements in one mode, as one comparable string of product and quantity. */
    private String requirements(String facilityId, String mode) throws Exception {
        return requirements(facilityId, mode, "REQ_PROPOSED");
    }

    /** A facility's requirements in one mode and status, as one comparable string of product and quantity. */
    private String requirements(String facilityId, String mode, String statusId) throws Exception {
        StringBuilder out = new StringBuilder();
        for (GenericValue requirement : EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", facilityId, "mrpModeEnumId", mode, "statusId", statusId)
                .orderBy("productId", "quantity").queryList()) {
            out.append(requirement.getString("productId")).append('|')
                    .append(requirement.getBigDecimal("quantity").stripTrailingZeros().toPlainString()).append('\n');
        }
        return out.toString();
    }

    private long eventsOf(String mrpId) throws Exception {
        return EntityQuery.use(delegator).from("MrpEvent").where("mrpId", mrpId).queryCount();
    }

    /**
     * A classic run inside a cycle writes a header, reports its mrpId, and neither clears nor re-plans another
     * facility's events. Its requirement is a draft and its header stays open, for the cycle to publish.
     *
     * <p>Outside a cycle the classic engine deletes every Unconstrained event and reads whatever is left, which is
     * safe only because it has just deleted everything else. Inside a cycle the earlier members' events are still
     * there, so the engine must read its own run and leave the rest alone.</p>
     */
    @Test
    @Order(8)
    public void testAClassicCycleMemberKeepsToItsOwnRun() throws Exception {
        String fac3Run = (String) runAsCycleMember(FAC3, UNCONSTRAINED, "MRPGRP_B1").get("mrpId");
        long fac3Events = eventsOf(fac3Run);
        assertTrue(fac3Events > 0, "the first member's run must have planned something");

        String fac1Run = (String) runAsCycleMember(FAC1, UNCONSTRAINED, "MRPGRP_B1").get("mrpId");

        assertNotNull(fac1Run, "a classic run reports its mrpId");
        assertFalse(fac1Run.equals(fac3Run), "each member has its own mrpId");
        assertEquals(fac3Events, eventsOf(fac3Run), "the second member must not clear the first's events");
        assertEquals(PRODUCT + "|5\n", requirements(FAC1, UNCONSTRAINED, "REQ_DRAFT"),
                "nor plan them as its own: its requirement is its own minimum stock only");
        GenericValue header = header(FAC1, UNCONSTRAINED);
        assertNotNull(header, "a classic run writes a header");
        assertEquals(fac1Run, header.getString("mrpId"));
        assertEquals("MRPGRP_B1", header.getString("mrpBatchId"), "in the cycle's batch");
        assertNull(header.getTimestamp("endDatetime"), "and leaves it open until the cycle publishes the plan");
        assertNull(header.getString("mrpRuleId"), "an Unconstrained run uses no rule");
    }

    /** A fixture group with members at the given sequence numbers, in force since yesterday. */
    private void group(String groupId, Object... memberAndSequence) throws Exception {
        if (EntityQuery.use(delegator).from("FacilityGroup").where("facilityGroupId", groupId).queryOne() == null) {
            delegator.create("FacilityGroup", UtilMisc.toMap("facilityGroupId", groupId, "facilityGroupName", groupId));
        }
        for (int i = 0; i < memberAndSequence.length; i += 2) {
            delegator.create("FacilityGroupMember", UtilMisc.toMap("facilityGroupId", groupId,
                    "facilityId", memberAndSequence[i], "sequenceNum", memberAndSequence[i + 1],
                    "fromDate", UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), -1)));
        }
    }

    private Map<String, Object> runGroup(String groupId, Map<String, Object> extra) throws Exception {
        Map<String, Object> context = UtilMisc.toMap("facilityGroupId", groupId, "userLogin", getUserLogin());
        context.putAll(extra);
        return getDispatcher().runSync("runMrp", context);
    }

    private Map<String, Object> runGroupOk(String groupId, Map<String, Object> extra) throws Exception {
        Map<String, Object> run = runGroup(groupId, extra);
        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        return run;
    }

    /** A constrained single-facility run: its wipe is scoped to its own facility, so the suite may use it. */
    private void runConstrainedAlone(String facilityId) throws Exception {
        Map<String, Object> run = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityId", facilityId,
                "mrpMode", CONSTRAINED, "userLogin", getUserLogin()));
        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
    }

    /** GRP-1: a group of one plans exactly what naming the facility does - the promise the feature rests on. */
    @Test
    @Order(9)
    public void testAGroupOfOnePlansExactlyWhatTheFacilityAlonePlans() throws Exception {
        runConstrainedAlone(FAC1);
        String alone = requirements(FAC1, CONSTRAINED);
        GenericValue aloneHeader = header(FAC1, CONSTRAINED);
        group(SOLO, FAC1, 1L);

        runGroupOk(SOLO, UtilMisc.toMap("mrpMode", CONSTRAINED));

        assertEquals(alone, requirements(FAC1, CONSTRAINED));
        GenericValue inGroup = header(FAC1, CONSTRAINED);
        for (String field : UtilMisc.toList("mrpName", "mrpRuleId", "isRuleOverridden", "planningHorizonDays",
                "defaultYrsOffset")) {
            assertEquals(aloneHeader.get(field), inGroup.get(field), field);
        }
        assertFalse(aloneHeader.getString("mrpId").equals(inGroup.getString("mrpId")), "a new run is a new mrpId");
    }

    /** GRP-2: with nothing crossing facilities, a group of two is two independent runs. */
    @Test
    @Order(10)
    public void testAGroupOfTwoPlansWhatTwoSeparateRunsPlan() throws Exception {
        runConstrainedAlone(FAC1);
        runConstrainedAlone(FAC2);
        String separate = requirements(FAC1, CONSTRAINED) + requirements(FAC2, CONSTRAINED);
        group(NETWORK, FAC1, 1L, FAC2, 2L);

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED));

        assertEquals(separate, requirements(FAC1, CONSTRAINED) + requirements(FAC2, CONSTRAINED));
    }

    /** GRP-3: a cycle that plans nothing must not report success. */
    @Test
    @Order(11)
    public void testAnEmptyOrUnknownGroupIsAnError() throws Exception {
        group(NETWORK);
        assertTrue(ServiceUtil.isError(runGroup(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED))), "empty");
        assertTrue(ServiceUtil.isError(runGroup("MRPGRP_NO_SUCH", UtilMisc.toMap("mrpMode", CONSTRAINED))), "unknown");
    }

    /** GRP-4, group side: one rule for a whole group, a batch naming a group, and member rules alone are refused. */
    @Test
    @Order(12)
    public void testAGroupRunRefusesInputsThatCannotMeanAnything() throws Exception {
        group(NETWORK, FAC1, 1L);
        assertTrue(ServiceUtil.isError(runGroup(NETWORK, UtilMisc.toMap("mrpRuleId", "MRPGRP_ANY"))),
                "mrpRuleId names one facility's rule; a group run takes groupMrpRuleId and memberRuleIds");
        assertTrue(ServiceUtil.isError(runGroup(NETWORK, UtilMisc.toMap("mrpBatchId", "MRPGRP_B"))),
                "a cycle member names a facility, never a group, or the delegation recurses");
        // Constrained, so that should the refusal ever regress the run that follows clears only this facility.
        Map<String, Object> single = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityId", FAC1,
                "mrpMode", CONSTRAINED, "memberRuleIds", UtilMisc.toMap(FAC1, "MRPGRP_ANY"),
                "userLogin", getUserLogin()));
        assertTrue(ServiceUtil.isError(single), "member rules without a group would be dropped silently");
        Map<String, Object> singleWithGroupRule = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityId",
                FAC1, "mrpMode", CONSTRAINED, "groupMrpRuleId", "MRPGRP_ANY", "userLogin", getUserLogin()));
        assertTrue(ServiceUtil.isError(singleWithGroupRule), "so would a rule for a whole group run");
    }

    /** GRP-8: every member's header carries its own mrpId and the cycle's one batch and group. */
    @Test
    @Order(13)
    public void testEveryMemberHasItsOwnMrpIdAndTheCyclesBatch() throws Exception {
        group(NETWORK, FAC1, 1L, FAC2, 2L);

        Map<String, Object> run = runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED));

        String batch = (String) run.get("mrpBatchId");
        assertNotNull(batch);
        GenericValue one = header(FAC1, CONSTRAINED);
        GenericValue two = header(FAC2, CONSTRAINED);
        assertFalse(one.getString("mrpId").equals(two.getString("mrpId")));
        for (GenericValue member : UtilMisc.toList(one, two)) {
            assertEquals(batch, member.getString("mrpBatchId"));
            assertEquals(NETWORK, member.getString("facilityGroupId"));
            assertTrue(eventsOf(member.getString("mrpId")) > 0, "each member's events sit under its own mrpId");
        }
    }

    /** The Facility Group on each of a facility's proposed requirements in one mode, one line per requirement. */
    private String groupsOnRequirements(String facilityId, String mode) throws Exception {
        StringBuilder out = new StringBuilder();
        for (GenericValue requirement : EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", facilityId, "mrpModeEnumId", mode, "statusId", "REQ_PROPOSED")
                .orderBy("productId").queryList()) {
            out.append(requirement.getString("productId")).append('|')
                    .append(requirement.getString("facilityGroupId")).append('\n');
        }
        return out.toString();
    }

    /**
     * Every requirement a group run proposes names the group, whichever engine planned the member, so the run's
     * requirements can be found together; a single-facility run names none.
     */
    @Test
    @Order(14)
    public void testEveryRequirementAGroupRunProposesNamesTheGroup() throws Exception {
        defaultMode(FAC1, CONSTRAINED);
        defaultMode(FAC2, UNCONSTRAINED);
        group(NETWORK, FAC1, 1L, FAC2, 2L);

        runGroupOk(NETWORK, UtilMisc.toMap());
        runConstrainedAlone(FAC3);

        assertEquals(PRODUCT + "|" + NETWORK + "\n", groupsOnRequirements(FAC1, CONSTRAINED), "a Constrained member");
        assertEquals(PRODUCT + "|" + NETWORK + "\n",
                groupsOnRequirements(FAC2, UNCONSTRAINED),
                "an Unconstrained member");
        assertEquals(PRODUCT + "|null\n", groupsOnRequirements(FAC3, CONSTRAINED), "a single-facility run");
    }

    /** GRP-10: members run in sequenceNum then facilityId order, the same way every time. */
    @Test
    @Order(15)
    public void testMembersTraverseInSequenceThenFacilityOrder() throws Exception {
        group(NETWORK, FAC1, 2L, FAC2, 1L, FAC3, 2L);

        List<?> first = (List<?>) runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED)).get("facilitiesPlanned");
        List<?> second = (List<?>) runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED)).get("facilitiesPlanned");

        assertEquals(UtilMisc.toList(FAC2, FAC1, FAC3), first);
        assertEquals(first, second);
    }

    private void defaultMode(String facilityId, String mode) throws Exception {
        GenericValue facility = EntityQuery.use(untracked()).from("Facility").where("facilityId", facilityId).queryOne();
        facility.set("defaultMrpModeEnumId", mode);
        facility.store();
    }

    /** GRP-5: with no mode given, each member plans in its own default, so a group may be mixed. */
    @Test
    @Order(16)
    public void testAMixedGroupPlansEachMemberInItsOwnDefaultMode() throws Exception {
        defaultMode(FAC1, CONSTRAINED);
        defaultMode(FAC2, UNCONSTRAINED);
        group(NETWORK, FAC1, 1L, FAC2, 2L);

        runGroupOk(NETWORK, UtilMisc.toMap());

        assertEquals(PRODUCT + "|5\n", requirements(FAC1, CONSTRAINED));
        assertEquals(PRODUCT + "|7\n", requirements(FAC2, UNCONSTRAINED));
        assertNull(header(FAC1, UNCONSTRAINED), "no unconstrained plan was made for the constrained member");
        assertNull(header(FAC2, CONSTRAINED));
    }

    /** GRP-14: an explicit mode overrides every member's own default. */
    @Test
    @Order(17)
    public void testAnExplicitModeOverridesEveryMembersDefault() throws Exception {
        defaultMode(FAC1, UNCONSTRAINED);
        defaultMode(FAC2, UNCONSTRAINED);
        group(NETWORK, FAC1, 1L, FAC2, 2L);

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED));

        assertNotNull(header(FAC1, CONSTRAINED));
        assertNotNull(header(FAC2, CONSTRAINED));
        assertNull(header(FAC1, UNCONSTRAINED));
    }

    /** GRP-6: the cycle clears its members' plans and nobody else's - constrained. */
    @Test
    @Order(18)
    public void testAConstrainedCycleLeavesANonMembersPlanAlone() throws Exception {
        runConstrainedAlone(FAC3);
        String before = header(FAC3, CONSTRAINED).getString("mrpId");
        group(NETWORK, FAC1, 1L, FAC2, 2L);

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED));

        assertEquals(before, header(FAC3, CONSTRAINED).getString("mrpId"));
        assertEquals(PRODUCT + "|11\n", requirements(FAC3, CONSTRAINED));
        assertTrue(eventsOf(before) > 0);
    }

    /**
     * GRP-6, Unconstrained: a cycle clears only its members, even though a single-facility Unconstrained run clears
     * every facility's events. The non-member is planned by a cycle of its own, the only way this suite may.
     */
    @Test
    @Order(19)
    public void testAnUnconstrainedCycleLeavesANonMembersPlanAlone() throws Exception {
        group(OTHER, FAC3, 1L);
        runGroupOk(OTHER, UtilMisc.toMap("mrpMode", UNCONSTRAINED));
        String before = header(FAC3, UNCONSTRAINED).getString("mrpId");
        long beforeEvents = eventsOf(before);
        group(NETWORK, FAC1, 1L, FAC2, 2L);

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", UNCONSTRAINED));

        assertEquals(beforeEvents, eventsOf(before));
        assertEquals(PRODUCT + "|11\n", requirements(FAC3, UNCONSTRAINED));
        assertEquals(PRODUCT + "|5\n", requirements(FAC1, UNCONSTRAINED));
        assertEquals(PRODUCT + "|7\n", requirements(FAC2, UNCONSTRAINED));
    }

    /** Re-running a cycle replaces each member's previous plan in that mode instead of accumulating it. */
    @Test
    @Order(20)
    public void testReRunningAnUnconstrainedCycleReplacesItsMembersPlans() throws Exception {
        group(NETWORK, FAC1, 1L, FAC2, 2L);
        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", UNCONSTRAINED));
        String firstRun = header(FAC1, UNCONSTRAINED).getString("mrpId");

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", UNCONSTRAINED));

        assertEquals(0L, eventsOf(firstRun), "the previous cycle's events are gone");
        assertEquals(PRODUCT + "|5\n", requirements(FAC1, UNCONSTRAINED), "and its requirements replaced, not doubled");
    }

    /** A fixture rule with no settings, created once. */
    private void rule(String ruleId) throws Exception {
        if (EntityQuery.use(delegator).from("MrpRule").where("mrpRuleId", ruleId).queryOne() == null) {
            delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", ruleId, "ruleName", ruleId));
        }
    }

    /** Make a rule a fixture facility's default rule, off the journal so the teardown clearing it holds. */
    private void facilityDefault(String facilityId, String ruleId) throws Exception {
        rule(ruleId);
        untracked().storeByCondition("Facility", UtilMisc.toMap("defaultMrpRuleId", ruleId),
                EntityCondition.makeCondition("facilityId", facilityId));
    }

    /** Make a rule a fixture group's default rule, off the journal so the teardown clearing it holds. */
    private void groupDefault(String groupId, String ruleId) throws Exception {
        rule(ruleId);
        untracked().storeByCondition("FacilityGroup", UtilMisc.toMap("defaultMrpRuleId", ruleId),
                EntityCondition.makeCondition("facilityGroupId", groupId));
    }

    /**
     * The network's default rule, and FAC2's own default - the configuration a planner sets up when one plant must
     * follow a different rule in every run, scheduled ones included. FAC1 has no default of its own, so it plans under
     * the network's in a run of the network.
     */
    private void givenANetworkRuleAndASoloRuleForFac2() throws Exception {
        group(NETWORK, FAC1, 1L, FAC2, 2L);
        groupDefault(NETWORK, NET_RULE);
        facilityDefault(FAC2, SOLO_RULE);
    }

    /**
     * GRP-17: with nothing picked, a member with a default plans under it and one without plans under the group's,
     * neither recorded as overridden, and the run says where each rule came from.
     */
    @Test
    @Order(21)
    public void testWithNoChoicesEachMemberPlansUnderItsOwnDefault() throws Exception {
        givenANetworkRuleAndASoloRuleForFac2();

        Map<String, Object> run = runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED));

        assertEquals(NET_RULE, header(FAC1, CONSTRAINED).getString("mrpRuleId"));
        assertEquals(SOLO_RULE, header(FAC2, CONSTRAINED).getString("mrpRuleId"));
        assertEquals("N", header(FAC1, CONSTRAINED).getString("isRuleOverridden"));
        assertEquals("N", header(FAC2, CONSTRAINED).getString("isRuleOverridden"));
        String messages = String.valueOf(run.get("msgResult"));
        assertTrue(messages.contains(FAC1 + ": planned under planning rule " + NET_RULE
                + ", the default rule of facility group " + NETWORK),
                messages);
        assertTrue(messages.contains(FAC2 + ": planned under planning rule " + SOLO_RULE
                + ", the facility's default rule"),
                messages);
    }

    /**
     * A member with no default, in a group with none, plans under the engine's defaults and records no rule, beside a
     * member that has one: rules are settled per member, and one member's rule never reaches another.
     */
    @Test
    @Order(22)
    public void testAMemberWithNoRuleAnywherePlansUnderTheEngineDefaults() throws Exception {
        group(NETWORK, FAC1, 1L, FAC2, 2L);
        facilityDefault(FAC2, SOLO_RULE);

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED));

        GenericValue withoutRule = header(FAC1, CONSTRAINED);
        assertNull(withoutRule.getString("mrpRuleId"), "FAC1 has no rule anywhere");
        assertNull(withoutRule.getString("isRuleOverridden"), "and nothing was overridden, as opposed to N");
        assertEquals(PRODUCT + "|5\n", requirements(FAC1, CONSTRAINED), "it still plans, under the engine's defaults");
        assertEquals(SOLO_RULE, header(FAC2, CONSTRAINED).getString("mrpRuleId"));
        assertEquals("N", header(FAC2, CONSTRAINED).getString("isRuleOverridden"));
    }

    /** The group's default is read only in a run of that group: run on its own, a member without one uses none. */
    @Test
    @Order(23)
    public void testTheGroupDefaultIsNotUsedOutsideTheGroupsRun() throws Exception {
        givenANetworkRuleAndASoloRuleForFac2();

        runConstrainedAlone(FAC1);

        assertNull(header(FAC1, CONSTRAINED).getString("mrpRuleId"));
    }

    /**
     * A rule picked for the whole run is used by every member nothing was picked for, over each member's default,
     * and is recorded as overriding it; a rule picked for a member outranks it.
     */
    @Test
    @Order(24)
    public void testARulePickedForTheWholeRunOverridesEveryMembersDefault() throws Exception {
        givenANetworkRuleAndASoloRuleForFac2();
        rule(RUN_RULE);

        Map<String, Object> run = runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED,
                "groupMrpRuleId", RUN_RULE));

        assertEquals(RUN_RULE, header(FAC1, CONSTRAINED).getString("mrpRuleId"));
        assertEquals(RUN_RULE, header(FAC2, CONSTRAINED).getString("mrpRuleId"));
        assertEquals("Y", header(FAC1, CONSTRAINED).getString("isRuleOverridden"));
        assertEquals("Y", header(FAC2, CONSTRAINED).getString("isRuleOverridden"));
        assertTrue(String.valueOf(run.get("msgResult")).contains(FAC1 + ": planned under planning rule " + RUN_RULE
                + ", picked for the whole run of facility group " + NETWORK));

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED, "groupMrpRuleId", RUN_RULE,
                "memberRuleIds", UtilMisc.toMap(FAC2, SOLO_RULE)));

        assertEquals(RUN_RULE, header(FAC1, CONSTRAINED).getString("mrpRuleId"));
        assertEquals(SOLO_RULE,
                header(FAC2, CONSTRAINED).getString("mrpRuleId"),
                "the member's pick outranks the run's");
        assertEquals("N",
                header(FAC2, CONSTRAINED).getString("isRuleOverridden"),
                "and, being its default, overrides nothing");
    }

    /** A rule for the whole run is refused when the run's mode reads no rule, and when it does not exist. */
    @Test
    @Order(25)
    public void testARulePickedForTheWholeRunIsRefusedWhereItCannotApply() throws Exception {
        givenANetworkRuleAndASoloRuleForFac2();
        rule(RUN_RULE);

        Map<String, Object> unconstrained = runGroup(NETWORK, UtilMisc.toMap("mrpMode", UNCONSTRAINED,
                "groupMrpRuleId", RUN_RULE));
        assertTrue(ServiceUtil.isError(unconstrained));
        assertTrue(ServiceUtil.getErrorMessage(unconstrained).contains(UNCONSTRAINED));

        Map<String, Object> unknown = runGroup(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED,
                "groupMrpRuleId", "MRPGRP_NO_SUCH"));
        assertTrue(ServiceUtil.isError(unknown));
        assertTrue(ServiceUtil.getErrorMessage(unknown).contains("MRPGRP_NO_SUCH"));
        assertNull(header(FAC1, CONSTRAINED), "nothing was planned");
    }

    /** GRP-15: a member named in memberRuleIds plans under that rule and records the choice; the rest default. */
    @Test
    @Order(26)
    public void testAChosenMemberRuleIsUsedAndRecorded() throws Exception {
        givenANetworkRuleAndASoloRuleForFac2();

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED, "memberRuleIds", UtilMisc.toMap(FAC2, NET_RULE)));

        assertEquals(NET_RULE, header(FAC2, CONSTRAINED).getString("mrpRuleId"));
        assertEquals("Y", header(FAC2, CONSTRAINED).getString("isRuleOverridden"));
        assertEquals("N", header(FAC1, CONSTRAINED).getString("isRuleOverridden"));
    }

    /**
     * GRP-7 and GRP-16: a member that cannot be planned fails the whole cycle, and every previous plan survives -
     * including that of the member planned successfully before it, whose new plan is removed with the rest.
     */
    @Test
    @Order(27)
    public void testAFailingMemberRollsTheWholeCycleBack() throws Exception {
        givenANetworkRuleAndASoloRuleForFac2();
        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED));
        String fac1Before = header(FAC1, CONSTRAINED).getString("mrpId");
        String fac2Before = header(FAC2, CONSTRAINED).getString("mrpId");

        // FAC2 runs second, so FAC1 has been planned again, and committed as a draft, by the time FAC2 is refused.
        Map<String, Object> run = runGroup(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED,
                "memberRuleIds", UtilMisc.toMap(FAC2, "MRPGRP_NO_SUCH")));

        assertTrue(ServiceUtil.isError(run));
        assertTrue(ServiceUtil.getErrorMessage(run).contains("MRPGRP_NO_SUCH"), "the refusal names the rule");
        assertTrue(ServiceUtil.getErrorMessage(run).contains(FAC2), "and the member");
        assertEquals(fac1Before, header(FAC1, CONSTRAINED).getString("mrpId"),
                "the member planned before the failure keeps its previous plan");
        assertEquals(fac2Before, header(FAC2, CONSTRAINED).getString("mrpId"));
        assertTrue(eventsOf(fac1Before) > 0, "with its events");
        assertEquals(PRODUCT + "|5\n", requirements(FAC1, CONSTRAINED));
    }

    /**
     * Every row of the facilities' plans - headers, requirements with their status, role and pegging rows, and the
     * events of their runs - one string per row with every field, sorted, so a plan can be compared with itself later.
     */
    private List<String> plansOf(String... facilityIds) throws Exception {
        EntityCondition ofFacilities = EntityCondition.makeCondition("facilityId", EntityOperator.IN,
                UtilMisc.toList(facilityIds));
        List<GenericValue> rows = new ArrayList<>(EntityQuery.use(delegator).from("MrpRun").where(ofFacilities).queryList());
        List<String> mrpIds = EntityQuery.use(delegator).from("MrpRun").where(ofFacilities).getFieldList("mrpId");
        if (!mrpIds.isEmpty()) {
            rows.addAll(EntityQuery.use(delegator).from("MrpEvent")
                    .where(EntityCondition.makeCondition("mrpId", EntityOperator.IN, mrpIds)).queryList());
        }
        List<GenericValue> requirements = EntityQuery.use(delegator).from("Requirement").where(ofFacilities).queryList();
        rows.addAll(requirements);
        if (!requirements.isEmpty()) {
            EntityCondition ofRequirements = EntityCondition.makeCondition("requirementId", EntityOperator.IN,
                    EntityUtil.getFieldListFromEntityList(requirements, "requirementId", true));
            for (String child : UtilMisc.toList("RequirementStatus", "RequirementRole", "RequirementPegging",
                    "RequirementPeggingConstraint")) {
                rows.addAll(EntityQuery.use(delegator).from(child).where(ofRequirements).queryList());
            }
        }
        List<String> plan = new ArrayList<>();
        for (GenericValue row : rows) {
            plan.add(row.getEntityName() + new TreeMap<>(row.getAllFields()));
        }
        Collections.sort(plan);
        return plan;
    }

    /** The fixture's events under no header of a fixture facility: rows of a run that is not on file. */
    private long strayEvents() throws Exception {
        List<String> mrpIds = EntityQuery.use(delegator).from("MrpRun")
                .where(EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%")).getFieldList("mrpId");
        EntityCondition fixture = EntityCondition.makeCondition("productId", EntityOperator.LIKE, PREFIX + "%");
        return EntityQuery.use(delegator).from("MrpEvent").where(mrpIds.isEmpty() ? fixture
                : EntityCondition.makeCondition(fixture, EntityOperator.AND,
                        EntityCondition.makeCondition("mrpId", EntityOperator.NOT_IN, mrpIds))).queryCount();
    }

    private long drafts() throws Exception {
        return EntityQuery.use(delegator).from("Requirement").where(
                EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%"),
                EntityCondition.makeCondition("statusId", "REQ_DRAFT")).queryCount();
    }

    /**
     * A cycle that succeeds leaves no draft: every requirement of its members is proposed, with the one status row a
     * requirement proposed outright has, dated when it was created; every member has one finished header per mode,
     * and the previous cycle's events are gone. Run twice over a mixed group, so there was a plan to replace.
     */
    @Test
    @Order(28)
    public void testASuccessfulCycleLeavesOnlyProposedRequirementsAndFinishedHeaders() throws Exception {
        defaultMode(FAC1, CONSTRAINED);
        defaultMode(FAC2, UNCONSTRAINED);
        group(NETWORK, FAC1, 1L, FAC2, 2L);
        runGroupOk(NETWORK, UtilMisc.toMap());
        List<String> previousRuns = UtilMisc.toList(header(FAC1, CONSTRAINED).getString("mrpId"),
                header(FAC2, UNCONSTRAINED).getString("mrpId"));

        Map<String, Object> run = runGroupOk(NETWORK, UtilMisc.toMap());

        assertEquals(0L, drafts(), "no draft is left");
        assertEquals(PRODUCT + "|5\n", requirements(FAC1, CONSTRAINED));
        assertEquals(PRODUCT + "|7\n", requirements(FAC2, UNCONSTRAINED));
        for (GenericValue requirement : EntityQuery.use(delegator).from("Requirement").where(
                EntityCondition.makeCondition("facilityId", EntityOperator.IN, UtilMisc.toList(FAC1, FAC2))).queryList()) {
            List<GenericValue> history = EntityQuery.use(delegator).from("RequirementStatus")
                    .where("requirementId", requirement.getString("requirementId")).queryList();
            assertEquals(1, history.size(), "one status row, as for a requirement proposed outright");
            assertEquals("REQ_PROPOSED", history.get(0).getString("statusId"));
            assertEquals(requirement.getTimestamp("createdDate"),
                    history.get(0).getTimestamp("statusDate"),
                    "dated when the requirement was written");
        }
        for (GenericValue header : UtilMisc.toList(header(FAC1, CONSTRAINED), header(FAC2, UNCONSTRAINED))) {
            assertEquals(run.get("mrpBatchId"), header.getString("mrpBatchId"));
            assertNotNull(header.getTimestamp("endDatetime"), "the cycle closes every member's header");
        }
        for (String previous : previousRuns) {
            assertEquals(0L, eventsOf(previous), "the previous plan's events are gone");
        }
        assertEquals(0L, strayEvents());
    }

    /**
     * A member that fails leaves every member's previous plan exactly as it was, row for row and field for field -
     * the member planned and committed before it included, in either mode - and nothing of the failed cycle.
     */
    @Test
    @Order(29)
    public void testAFailedCycleLeavesEveryPreviousPlanExactlyAsItWas() throws Exception {
        defaultMode(FAC1, UNCONSTRAINED);
        defaultMode(FAC2, CONSTRAINED);
        group(NETWORK, FAC1, 1L, FAC2, 2L);
        runGroupOk(NETWORK, UtilMisc.toMap());
        List<String> before = plansOf(FAC1, FAC2);

        Map<String, Object> run = runGroup(NETWORK, UtilMisc.toMap("memberRuleIds",
                UtilMisc.toMap(FAC2, "MRPGRP_NO_SUCH")));

        assertTrue(ServiceUtil.isError(run));
        assertTrue(ServiceUtil.getErrorMessage(run).contains(FAC2), "the error names the member");
        assertEquals(before, plansOf(FAC1, FAC2));
        assertEquals(0L, drafts(), "no draft is left");
        assertEquals(0L, strayEvents(), "nor any event of the failed cycle");
    }

    /**
     * A cycle stopped with the server leaves drafts, an open header and its events behind; the next run of the same
     * facility removes them before it plans - a group run, and a run of one facility alike.
     */
    @Test
    @Order(30)
    public void testTheNextRunRemovesWhatAnUnfinishedCycleLeft() throws Exception {
        String leftInGroup = (String) runAsCycleMember(FAC1, CONSTRAINED, "MRPGRP_CRASH1").get("mrpId");
        String leftAlone = (String) runAsCycleMember(FAC3, CONSTRAINED, "MRPGRP_CRASH2").get("mrpId");
        assertEquals(2L, drafts(), "the unfinished cycle left drafts");
        group(SOLO, FAC1, 1L);

        runGroupOk(SOLO, UtilMisc.toMap("mrpMode", CONSTRAINED));
        runConstrainedAlone(FAC3);

        assertEquals(0L, drafts(), "no draft is left");
        for (String left : UtilMisc.toList(leftInGroup, leftAlone)) {
            assertNull(EntityQuery.use(delegator).from("MrpRun").where("mrpId", left)
                    .queryOne(),
                    "the unfinished header is gone");
            assertEquals(0L, eventsOf(left), "with its events");
        }
        assertEquals(PRODUCT + "|5\n", requirements(FAC1, CONSTRAINED));
        assertEquals(PRODUCT + "|11\n", requirements(FAC3, CONSTRAINED));
    }

    /**
     * A draft's status cannot be changed by hand, neither to approved nor to proposed: it is part of a plan the rest of
     * the network has not been planned against yet, and a draft proposed by hand would outlive a run that fails, as
     * the run removes only its drafts. Only the run proposes it, when it publishes the plan.
     */
    @Test
    @Order(31)
    public void testADraftRequirementCannotBeApprovedNorProposedByHand() throws Exception {
        runAsCycleMember(FAC1, CONSTRAINED, "MRPGRP_B2");
        GenericValue draft = EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", FAC1, "statusId", "REQ_DRAFT").queryFirst();
        assertNotNull(draft, "the member wrote a draft");

        Map<String, Object> approved = getDispatcher().runSync("approveRequirement", UtilMisc.toMap("requirementId",
                draft.getString("requirementId"), "userLogin", getUserLogin()));

        assertTrue(ServiceUtil.isError(approved), "approving a draft is refused");
        assertEquals("REQ_DRAFT", EntityQuery.use(delegator).from("Requirement")
                .where("requirementId", draft.getString("requirementId")).queryOne().getString("statusId"));

        Map<String, Object> proposed = getDispatcher().runSync("updateRequirement", UtilMisc.toMap("requirementId",
                draft.getString("requirementId"), "statusId", "REQ_PROPOSED", "userLogin", getUserLogin()));

        assertTrue(ServiceUtil.isError(proposed), "proposing a draft by hand is refused");
        assertEquals("REQ_DRAFT", EntityQuery.use(delegator).from("Requirement")
                .where("requirementId", draft.getString("requirementId")).queryOne().getString("statusId"));
    }

    /** GRP-18: an Unconstrained member takes no rule - naming one for it is refused, not ignored. */
    @Test
    @Order(32)
    public void testAnUnconstrainedMemberTakesNoRule() throws Exception {
        givenANetworkRuleAndASoloRuleForFac2();

        Map<String, Object> refused = runGroup(NETWORK, UtilMisc.toMap("mrpMode", UNCONSTRAINED,
                "memberRuleIds", UtilMisc.toMap(FAC1, NET_RULE)));
        assertTrue(ServiceUtil.isError(refused));
        assertTrue(ServiceUtil.getErrorMessage(refused).contains(UNCONSTRAINED));

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", UNCONSTRAINED));
        assertNull(header(FAC1, UNCONSTRAINED).getString("mrpRuleId"));
    }

    /** GRP-20: a job can carry memberRuleIds as text, converted exactly as the map would be. */
    @Test
    @Order(33)
    public void testMemberRulesGivenAsTextAreHonoured() throws Exception {
        givenANetworkRuleAndASoloRuleForFac2();

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED,
                "memberRuleIds", "{" + FAC2 + "=" + NET_RULE + ", " + FAC1 + "=" + NET_RULE + "}"));

        assertEquals(NET_RULE, header(FAC2, CONSTRAINED).getString("mrpRuleId"));
        assertEquals("Y", header(FAC2, CONSTRAINED).getString("isRuleOverridden"));
        assertEquals("N", header(FAC1, CONSTRAINED).getString("isRuleOverridden"));
    }

    /** A rule for a facility the group does not plan is refused before anything is touched. */
    @Test
    @Order(34)
    public void testARuleForANonMemberIsRefused() throws Exception {
        givenANetworkRuleAndASoloRuleForFac2();

        Map<String, Object> run = runGroup(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED,
                "memberRuleIds", UtilMisc.toMap(FAC3, NET_RULE)));

        assertTrue(ServiceUtil.isError(run));
        assertTrue(ServiceUtil.getErrorMessage(run).contains(FAC3));
    }

    /** A working week of two hours every day - unlike DEFAULT's, so an asset given a default calendar shows. */
    private void capacityFixture() throws Exception {
        Map<String, Object> week = UtilMisc.toMap("calendarWeekId", WEEK, "description", "MRP group run test week");
        for (String day : UtilMisc.toList("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")) {
            week.put(day + "StartTime", Time.valueOf("08:00:00"));
            week.put(day + "Capacity", (double) TWO_HOURS);
        }
        untracked().create("TechDataCalendarWeek", week);
        untracked().create("TechDataCalendar", UtilMisc.toMap("calendarId", CALENDAR, "calendarWeekId", WEEK,
                "description", "MRP group run test calendar"));
    }

    /**
     * A fixture machine. Every case uses ids of its own: the capacity builder reads assets through the entity
     * cache, and a row re-created under a reused id with a different location could be served stale.
     */
    private void asset(String fixedAssetId, String calendarId, String parentId, String locatedAt) throws Exception {
        untracked().create("FixedAsset", UtilMisc.toMap("fixedAssetId", fixedAssetId,
                "fixedAssetTypeId", "GROUP_EQUIPMENT", "fixedAssetName", "MRP group run test " + fixedAssetId,
                "calendarId", calendarId, "parentFixedAssetId", parentId, "locatedAtFacilityId", locatedAt));
    }

    private MrpCapacityLedger ledger() {
        return new MrpCapacityLedger(UtilDateTime.nowTimestamp().getTime(), HORIZON_DAYS);
    }

    /** Resolve one asset as a run of the given facility would, and return what resolving it found. */
    private List<MrpCapacityBuilder.Finding> resolveFrom(String facilityId, String fixedAssetId, MrpCapacityLedger ledger) {
        MrpCapacityBuilder builder = new MrpCapacityBuilder(delegator, ledger, UtilDateTime.nowTimestamp(), HORIZON_DAYS,
                facilityId);
        builder.ensureAsset(fixedAssetId);
        return builder.getFindings();
    }

    /**
     * GRP-9 and GRP-13: an unlocated asset is a class of machine - each facility gets its own full instance, and
     * planning work on it from any member raises nothing, because that is what a second plant legitimately does.
     */
    @Test
    @Order(35)
    public void testAnUnlocatedAssetIsEveryMembersOwnAndRaisesNothing() throws Exception {
        capacityFixture();
        asset("MRPGRP_PRESS_U", CALENDAR, null, null);
        MrpCapacityLedger one = ledger();
        MrpCapacityLedger two = ledger();

        assertTrue(resolveFrom(FAC1, "MRPGRP_PRESS_U", one).isEmpty());
        assertTrue(resolveFrom(FAC2, "MRPGRP_PRESS_U", two).isEmpty());
        assertEquals(TWO_HOURS, one.gross("MRPGRP_PRESS_U", 3), "a full instance for each member");
        assertEquals(TWO_HOURS, two.gross("MRPGRP_PRESS_U", 3));
    }

    /**
     * GRP-11: a unit another facility owns is reported when named, and still planned on its own calendar - not
     * handed a default week, which would invent a machine.
     */
    @Test
    @Order(36)
    public void testAUnitNamedFromAnotherFacilityIsReportedAndKeepsItsCalendar() throws Exception {
        capacityFixture();
        asset("MRPGRP_PRESS_L", CALENDAR, null, FAC1);
        MrpCapacityLedger ledger = ledger();

        List<MrpCapacityBuilder.Finding> findings = resolveFrom(FAC2, "MRPGRP_PRESS_L", ledger);

        assertEquals(1, findings.size());
        assertEquals("ManufacturingMrpAssetLocatedElsewhere", findings.get(0).getLabelKey());
        assertEquals(FAC1, findings.get(0).getArguments().get("locatedAtFacilityId"));
        assertEquals(TWO_HOURS, ledger.gross("MRPGRP_PRESS_L", 3), "its real two-hour day");
        assertTrue(resolveFrom(FAC1, "MRPGRP_PRESS_L", ledger()).isEmpty(), "its own facility raises nothing");
    }

    /** GRP-12: a pool whose members stand at two facilities cannot be one unit, and is reported. */
    @Test
    @Order(37)
    public void testAPoolWhoseMembersDisagreeIsReported() throws Exception {
        capacityFixture();
        asset("MRPGRP_POOL", null, null, null);
        asset("MRPGRP_POOL_M1", CALENDAR, "MRPGRP_POOL", FAC1);
        asset("MRPGRP_POOL_M2", CALENDAR, "MRPGRP_POOL", FAC2);

        MrpCapacityBuilder.Finding conflict = resolveFrom(FAC1, "MRPGRP_POOL", ledger()).stream()
                .filter(f -> "ManufacturingMrpPoolLocationConflict".equals(f.getLabelKey())).findFirst().orElse(null);

        assertNotNull(conflict, "the pool's disagreement is reported");
        assertEquals(FAC1 + ", " + FAC2, conflict.getArguments().get("locations"), "naming both facilities");
    }

    /**
     * GRP-19: the review form's fields reach the cycle as exactly the map a job would pass.
     *
     * <p>The form names each member's rule memberRule_&lt;facilityId&gt;, and the service engine gathers every field
     * with that prefix into memberRuleIds. Both halves are read from the running model rather than restated here, so
     * renaming either one fails this test instead of silently dropping every choice made on the screen.</p>
     */
    @Test
    @Order(38)
    public void testTheReviewFormsFieldsArriveAsTheMapAJobPasses() throws Exception {
        givenANetworkRuleAndASoloRuleForFac2();
        String prefix = getDispatcher().getDispatchContext().getModelService("runMrp")
                .getParam("memberRuleIds").getStringMapPrefix();
        Map<String, Object> posted = UtilMisc.toMap(prefix + FAC2, NET_RULE, "facilityGroupId", NETWORK);
        Map<String, Object> fromForm = UtilHttp.makeParamMapWithPrefix(posted, null, prefix, null);

        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED, "memberRuleIds", fromForm));
        GenericValue viaForm = header(FAC2, CONSTRAINED);
        runGroupOk(NETWORK, UtilMisc.toMap("mrpMode", CONSTRAINED, "memberRuleIds", UtilMisc.toMap(FAC2, NET_RULE)));
        GenericValue viaJob = header(FAC2, CONSTRAINED);

        assertEquals(UtilMisc.toMap(FAC2, NET_RULE), fromForm);
        for (String field : UtilMisc.toList("mrpRuleId", "isRuleOverridden", "mrpModeEnumId", "facilityGroupId")) {
            assertEquals(viaJob.get(field), viaForm.get(field), field);
        }
    }

    /**
     * ASSY is made from two SUB, and each SUB from three PART, with no supplier for any of them. Only ASSY is
     * stocked, and only at FAC1, where its minimum stock of four is the demand.
     *
     * <p>Each product carries its bill-of-materials level, which the classic engine plans level by level. A bill
     * of materials entered through the services gets it from an ECA; one written directly, as here, must set it.</p>
     */
    private void givenAnAssemblyStockedOnlyAtFac1() throws Exception {
        bomProduct(ASSY, "FINISHED_GOOD", 0L);
        bomProduct(SUB, "SUBASSEMBLY", 1L);
        bomProduct(PART, "RAW_MATERIAL", 2L);
        component(ASSY, SUB, 2L);
        component(SUB, PART, 3L);
        untracked().create("ProductFacility", UtilMisc.toMap("productId", ASSY, "facilityId", FAC1,
                "minimumStock", BigDecimal.valueOf(4L)));
    }

    private void bomProduct(String productId, String productTypeId, long billOfMaterialLevel) throws Exception {
        untracked().create("Product", UtilMisc.toMap("productId", productId, "productTypeId", productTypeId,
                "internalName", "MRP group run test " + productId, "isVirtual", "N", "isVariant", "N",
                "billOfMaterialLevel", billOfMaterialLevel));
    }

    private void component(String productId, String componentId, long quantity) throws Exception {
        untracked().create("ProductAssoc", UtilMisc.toMap("productId", productId, "productIdTo", componentId,
                "productAssocTypeId", "MANUF_COMPONENT", "quantity", BigDecimal.valueOf(quantity),
                "fromDate", UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), -1)));
    }

    /** One approved sales-order line for six ASSY, shipping from FAC2 in three days. */
    private void givenASalesOrderForTheAssemblyAtFac2() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        untracked().create("OrderHeader", UtilMisc.toMap("orderId", ORDER, "orderTypeId", "SALES_ORDER",
                "statusId", "ORDER_APPROVED", "orderDate", now, "entryDate", now));
        untracked().create("OrderItemShipGroup", UtilMisc.toMap("orderId", ORDER, "shipGroupSeqId", "00001",
                "facilityId", FAC2, "shipByDate", UtilDateTime.addDaysToTimestamp(now, 3)));
        untracked().create("OrderItem", UtilMisc.toMap("orderId", ORDER, "orderItemSeqId", "00001",
                "orderItemTypeId", "PRODUCT_ORDER_ITEM", "productId", ASSY, "quantity", BigDecimal.valueOf(6L),
                "unitPrice", BigDecimal.ONE, "statusId", "ITEM_APPROVED"));
        untracked().create("OrderItemShipGroupAssoc", UtilMisc.toMap("orderId", ORDER, "orderItemSeqId", "00001",
                "shipGroupSeqId", "00001", "quantity", BigDecimal.valueOf(6L)));
    }

    /** The products a run reported as not stocked where it planned, each with the facility the report names. */
    private String notStockedReports(String mrpId, String facilityId) throws Exception {
        StringBuilder out = new StringBuilder();
        for (GenericValue event : EntityQuery.use(delegator).from("MrpEvent")
                .where("mrpId", mrpId, "mrpEventTypeId", "ERROR").orderBy("productId").queryList()) {
            if (event.getString("eventName").contains("No ProductFacility record for [" + facilityId + "]")) {
                out.append(event.getString("productId")).append('\n');
            }
        }
        return out.toString();
    }

    private long eventsOf(String mrpId, String productId, String mrpEventTypeId) throws Exception {
        return EntityQuery.use(delegator).from("MrpEvent")
                .where("mrpId", mrpId, "productId", productId, "mrpEventTypeId", mrpEventTypeId).queryCount();
    }

    /**
     * The classic engine creates a requirement only for a product the planned facility stocks. It always said so
     * for a bought part; a made one was skipped without a word. Now both are reported.
     */
    @Test
    @Order(39)
    public void testTheClassicEngineReportsAMadeProductItDoesNotStock() throws Exception {
        givenAnAssemblyStockedOnlyAtFac1();
        group(SOLO, FAC1, 1L);

        runGroupOk(SOLO, UtilMisc.toMap("mrpMode", UNCONSTRAINED));

        assertEquals(ASSY + "|4\n" + PRODUCT + "|5\n",
                requirements(FAC1, UNCONSTRAINED),
                "only the stocked products get a requirement");
        assertEquals(PART + "\n" + SUB + "\n",
                notStockedReports(header(FAC1, UNCONSTRAINED).getString("mrpId"), FAC1),
                "the unstocked sub-assembly is reported as well as the part");
    }

    /**
     * The constrained engine follows the same rule: a level of the bill of materials this facility does not stock
     * gets no requirement and is reported, made or bought, while the stocked assembly above it is still planned.
     */
    @Test
    @Order(40)
    public void testTheConstrainedEngineRaisesNoRequirementForALevelItDoesNotStock() throws Exception {
        givenAnAssemblyStockedOnlyAtFac1();

        runConstrainedAlone(FAC1);

        assertEquals(ASSY + "|4\n" + PRODUCT + "|5\n", requirements(FAC1, CONSTRAINED));
        assertEquals(PART + "\n" + SUB + "\n",
                notStockedReports(header(FAC1, CONSTRAINED).getString("mrpId"), FAC1));
    }

    /**
     * A demand for a product the facility does not stock is recorded and reported, and nothing is planned for it:
     * no supply, no bill of materials exploded, and so no machine time booked for work that will never be done here.
     */
    @Test
    @Order(41)
    public void testTheConstrainedEnginePlansNothingForADemandItDoesNotStock() throws Exception {
        givenAnAssemblyStockedOnlyAtFac1();
        givenASalesOrderForTheAssemblyAtFac2();

        runConstrainedAlone(FAC2);

        String mrpId = header(FAC2, CONSTRAINED).getString("mrpId");
        assertEquals(PRODUCT + "|7\n", requirements(FAC2, CONSTRAINED), "FAC2 raises only its own widget");
        assertEquals(1L, eventsOf(mrpId, ASSY, "SALES_ORDER_SHIP"), "the demand is still on record");
        assertEquals(ASSY + "\n", notStockedReports(mrpId, FAC2), "and reported once");
        assertEquals(0L, eventsOf(mrpId, ASSY, "PROP_MANUF_O_RECP"), "with no supply proposed for it");
        assertEquals(0L,
                EntityQuery.use(delegator).from("MrpEvent").where("mrpId", mrpId, "productId", SUB).queryCount(),
                "nor any component demand");
    }

    /**
     * A facility group run still at work is no leftover: a run of the same facility meanwhile leaves its drafts and its
     * open member run alone, and removes only what a run no longer at work left.
     */
    @Test
    @Order(100)
    public void testARunLeavesAGroupRunAtWorkAlone() throws Exception {
        MrpDraftPlan.batchStarted("MRPGRP_AT_WORK");
        try {
            String atWork = (String) runAsCycleMember(FAC1, CONSTRAINED, "MRPGRP_AT_WORK").get("mrpId");
            String leftOver = (String) runAsCycleMember(FAC1, CONSTRAINED, "MRPGRP_LEFT_OVER").get("mrpId");
            assertTrue(draftsPeggedTo(atWork) > 0 && draftsPeggedTo(leftOver) > 0, "both runs wrote drafts");

            runConstrainedAlone(FAC1);

            assertTrue(draftsPeggedTo(atWork) > 0, "the drafts of the run at work stay");
            assertNotNull(EntityQuery.use(delegator).from("MrpRun").where("mrpId", atWork).queryOne(),
                    "and so does its open member run");
            assertEquals(0L, draftsPeggedTo(leftOver), "what a run no longer at work left is removed");
            assertNull(EntityQuery.use(delegator).from("MrpRun").where("mrpId", leftOver).queryOne(),
                    "with its open member run");
        } finally {
            MrpDraftPlan.batchEnded("MRPGRP_AT_WORK");
        }
        runConstrainedAlone(FAC1);
        assertEquals(0L, drafts(), "once the run is no longer at work, what it left is removed too");
    }

    /**
     * Two group runs planning the same facility at the same time: the one that publishes first proposes its own drafts
     * only, and the other's stay drafts until it publishes them itself.
     */
    @Test
    @Order(101)
    public void testAGroupRunPublishesOnlyItsOwnDrafts() throws Exception {
        String first = (String) runAsCycleMember(FAC1, CONSTRAINED, "MRPGRP_PUB_1").get("mrpId");
        MrpDraftPlan.batchStarted("MRPGRP_PUB_2");
        try {
            String second = (String) runAsCycleMember(FAC1, CONSTRAINED, "MRPGRP_PUB_2").get("mrpId");
            Map<String, Object> published = getDispatcher().runSync("publishMrpGroupRun", UtilMisc.toMap(
                    "mrpBatchId", "MRPGRP_PUB_1", "facilityIds", UtilMisc.toList(FAC1), "userLogin", getUserLogin()));
            assertFalse(ServiceUtil.isError(published), ServiceUtil.getErrorMessage(published));

            assertEquals(0L, draftsPeggedTo(first), "the run that published proposed its drafts");
            assertEquals(PRODUCT + "|5\n", requirements(FAC1, CONSTRAINED), "as its plan of record");
            assertTrue(draftsPeggedTo(second) > 0, "the other run's drafts are still drafts");
        } finally {
            MrpDraftPlan.batchEnded("MRPGRP_PUB_2");
        }
        runConstrainedAlone(FAC1);
        assertEquals(0L, drafts(), "the next run removes them once that run is no longer at work");
    }

    /** The requirements pegged under a run that are still drafts. */
    private long draftsPeggedTo(String mrpId) throws Exception {
        List<String> pegged = EntityQuery.use(delegator).from("RequirementPegging").where("mrpId", mrpId)
                .getFieldList("requirementId");
        return pegged.isEmpty() ? 0L : EntityQuery.use(delegator).from("Requirement").where(
                EntityCondition.makeCondition("requirementId", EntityOperator.IN, pegged),
                EntityCondition.makeCondition("statusId", "REQ_DRAFT")).queryCount();
    }
}
