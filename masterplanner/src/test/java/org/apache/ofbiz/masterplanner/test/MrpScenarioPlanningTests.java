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
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import java.util.stream.Collectors;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.DelegatorFactory;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.masterplanner.MrpScenarioComparison;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.apache.ofbiz.testtools.JupiterTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * Scenario Planning end to end: a plan is replaced by Facility, mode and Planning Rule, a run can be a simulation, and
 * a simulation can be promoted, approved from, deleted and compared.
 *
 * <p>A plant and a store of the suite's own, built and removed by each case under the MRPSC_ prefix, so nothing is
 * attached to an existing facility and the suite is inert on a database someone is using. Master data goes through
 * the untracked delegator, as in {@link MrpTransferFixture}: the test runner undoes a suite by replaying a journal, and
 * rows it did not journal are exactly the ones this class removes itself.</p>
 */
@JunitJupiterTest
public final class MrpScenarioPlanningTests implements JupiterTestHelper {

    private static final String PREFIX = "MRPSC_";
    private static final String PLANT = PREFIX + "PLANT";
    private static final String S1 = PREFIX + "S1";
    private static final String NET = PREFIX + "NET";
    private static final String ORG = PREFIX + "ORG";
    private static final String SUPPLIER = PREFIX + "SUPPLIER";
    private static final String ITEM = PREFIX + "ITEM";
    private static final String RULE_A = PREFIX + "RULE_A";
    private static final String RULE_B = PREFIX + "RULE_B";
    private static final String CONSTRAINED = "MRP_CONSTRAINED";
    private static final String UNCONSTRAINED = "MRP_UNCONSTRAINED";
    private static final String LANE = "BACKUP_FACILITY";
    private static final int HORIZON_DAYS = 60;
    /** How long tearDown waits for the status rows stock writes after its commit, and how often it looks. */
    private static final long STATUS_ROW_WAIT_MILLIS = 20_000L;
    private static final long STATUS_ROW_POLL_MILLIS = 200L;

    private Delegator delegator;
    private Timestamp now;

    @BeforeEach
    protected void setUp() throws Exception {
        delegator = getDelegator();
        now = UtilDateTime.nowTimestamp();
        removeFixture();
        network();
    }

    @AfterEach
    protected void tearDown() throws Exception {
        awaitStatusRows();
        removeFixture();
    }

    // ---- step 1: one plan per Facility, mode and rule ------------------------------------------------------------

    /** Case 1: a rule B run leaves the rule A plan, its events and its header. */
    @Test
    @Order(1)
    public void testAnotherRulesRunLeavesThePlan() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        runAlone(PLANT, RULE_A);
        Set<String> planA = planIds(PLANT, RULE_A);
        List<String> headersA = headerIds(PLANT, RULE_A);
        assertFalse(planA.isEmpty(), "rule A proposed something");
        assertEquals(1, headersA.size(), "one rule A header");
        long eventsA = eventCount(headersA.get(0));
        assertTrue(eventsA > 0, "rule A wrote events");

        runAlone(PLANT, RULE_B);

        assertEquals(planA, planIds(PLANT, RULE_A), "rule A's requirements");
        assertEquals(headersA, headerIds(PLANT, RULE_A), "rule A's header");
        assertEquals(eventsA, eventCount(headersA.get(0)), "rule A's events");
        assertFalse(planIds(PLANT, RULE_B).isEmpty(), "rule B proposed its own");
    }

    /** Case 2: a rule A re-run replaces only rule A's plan. */
    @Test
    @Order(2)
    public void testARerunReplacesOnlyItsOwnRule() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        runAlone(PLANT, RULE_A);
        runAlone(PLANT, RULE_B);
        Set<String> planA = planIds(PLANT, RULE_A);
        Set<String> planB = planIds(PLANT, RULE_B);
        List<String> headersA = headerIds(PLANT, RULE_A);

        runAlone(PLANT, RULE_A);

        Set<String> again = planIds(PLANT, RULE_A);
        assertFalse(again.isEmpty(), "rule A planned again");
        assertTrue(disjoint(planA, again), "rule A's earlier requirements are gone");
        assertEquals(planB, planIds(PLANT, RULE_B), "rule B's plan");
        assertEquals(1, headerIds(PLANT, RULE_A).size(), "one rule A header");
        assertEquals(0L, eventCount(headersA.get(0)), "rule A's earlier events are gone");
    }

    /** Case 3: a group run with a member on its own rule replaces only that member's plan of that rule. */
    @Test
    @Order(3)
    public void testAGroupRunReplacesEachMembersOwnRule() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        runAlone(PLANT, RULE_A);
        Set<String> planA = planIds(PLANT, RULE_A);

        runGroup(CONSTRAINED, UtilMisc.toMap("memberRuleIds", UtilMisc.toMap(PLANT, RULE_B)));

        assertEquals(planA, planIds(PLANT, RULE_A), "the plant's rule A plan");
        assertFalse(planIds(PLANT, RULE_B).isEmpty(), "the plant's rule B plan");
        assertEquals(1, headerIds(PLANT, RULE_A).size(), "one rule A header");
        assertEquals(1, headerIds(PLANT, RULE_B).size(), "one rule B header");

        runGroup(CONSTRAINED, UtilMisc.toMap("memberRuleIds", UtilMisc.toMap(PLANT, RULE_A)));

        assertTrue(disjoint(planA, planIds(PLANT, RULE_A)), "the plant's rule A plan was replaced");
        assertFalse(planIds(PLANT, RULE_A).isEmpty(), "the plant's rule A plan is there");
        assertFalse(planIds(PLANT, RULE_B).isEmpty(), "the plant's rule B plan stays");
        assertEquals(1, headerIds(PLANT, RULE_A).size(), "one rule A header");
    }

    /**
     * Case 4: an Unconstrained run of one facility leaves another facility's Unconstrained events, including one
     * written with no facility, which belongs to the other facility through its run header.
     */
    @Test
    @Order(4)
    public void testAnUnconstrainedRunLeavesOtherFacilitiesEvents() throws Exception {
        String otherRun = PREFIX + "M1";
        create("MrpRun", "mrpId", otherRun, "facilityId", S1, "mrpModeEnumId", UNCONSTRAINED,
                "startDatetime", now, "endDatetime", now);
        create("MrpEvent", "mrpId", otherRun, "productId", ITEM, "eventDate", now, "mrpEventTypeId", "INITIAL_QOH",
                "quantity", 1D, "mrpModeEnumId", UNCONSTRAINED);

        service("runMrp", "facilityId", PLANT, "mrpMode", UNCONSTRAINED);

        assertEquals(1L, eventCount(otherRun), "the store's Unconstrained event");
    }

    /**
     * Case 5: an approved requirement of the key survives a re-run of the key, and so does the header of the run that
     * proposed it, so it can be traced back to it, while that run's other requirements and its events are replaced.
     */
    @Test
    @Order(5)
    public void testAnApprovedRequirementSurvivesARerunWithItsRun() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        salesOrder(PLANT, ITEM, 20, days(30));
        runAlone(PLANT, RULE_A);
        String firstRun = headerIds(PLANT, RULE_A).get(0);
        Set<String> firstPlan = planIds(PLANT, RULE_A);
        assertTrue(firstPlan.size() > 1, "two requirements, one per order: " + firstPlan);
        String approved = firstPlan.iterator().next();
        service("updateRequirement", "requirementId", approved, "statusId", "REQ_APPROVED");

        runAlone(PLANT, RULE_A);

        GenericValue requirement = EntityQuery.use(delegator).from("Requirement").where("requirementId", approved)
                .queryOne();
        assertNotNull(requirement, "the approved requirement is still there");
        assertEquals("REQ_APPROVED", requirement.getString("statusId"));
        firstPlan.remove(approved);
        assertTrue(disjoint(firstPlan, planIds(PLANT, RULE_A)), "the first run's other requirements are gone");
        assertTrue(headerIds(PLANT, RULE_A).contains(firstRun), "the first run's header stays");
        assertEquals(0L, eventCount(firstRun), "but not its events");
        assertEquals(2, headerIds(PLANT, RULE_A).size(), "beside the new run's");
    }

    // ---- step 2: simulated runs ----------------------------------------------------------------------------------

    /** Case 6: a simulation writes simulated requirements under a simulation header; a group one for every member. */
    @Test
    @Order(6)
    public void testASimulationWritesSimulatedRequirements() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        simulate(PLANT, RULE_A);
        assertFalse(simulatedIds(PLANT, RULE_A).isEmpty(), "simulated");
        assertTrue(proposedIds(PLANT, RULE_A).isEmpty(), "nothing proposed");
        assertEquals("Y", header(PLANT, RULE_A, true).getString("isSimulation"));
        assertNotNull(EntityQuery.use(delegator)
                .from("RequirementStatus").where("requirementId", simulatedIds(PLANT, RULE_A).iterator().next(),
                        "statusId", "REQ_SIMULATED").queryOne(),
                "each simulated requirement has its status row");

        salesOrder(S1, ITEM, 5, days(12));
        runGroup(CONSTRAINED, UtilMisc.toMap("isSimulation", "Y"));
        for (String facilityId : UtilMisc.toList(PLANT, S1)) {
            assertFalse(simulatedIds(facilityId, RULE_A).isEmpty(), facilityId + " simulated");
            assertTrue(proposedIds(facilityId, RULE_A).isEmpty(), facilityId + " proposed nothing");
            assertEquals("Y", header(facilityId, RULE_A, true).getString("isSimulation"), facilityId);
        }
        assertEquals(0L, EntityQuery.use(delegator).from("Requirement").where(
                EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%"),
                EntityCondition.makeCondition("statusId", "REQ_DRAFT")).queryCount(),
                "no draft left");
    }

    /**
     * Case 7: a simulation and the proposed plan of a key leave each other alone: a simulation replaces only the
     * earlier simulation, a real run only the earlier proposed plan, and another rule's plan is untouched.
     */
    @Test
    @Order(7)
    public void testASimulationAndTheProposedPlanLeaveEachOtherAlone() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        runAlone(PLANT, RULE_A);
        runAlone(PLANT, RULE_B);
        Set<String> planB = planIds(PLANT, RULE_B);
        Set<String> proposedA = proposedIds(PLANT, RULE_A);

        simulate(PLANT, RULE_A);
        Set<String> simulatedA = simulatedIds(PLANT, RULE_A);
        assertFalse(simulatedA.isEmpty(), "simulated");
        assertEquals(proposedA, proposedIds(PLANT, RULE_A), "the proposed rule A plan stays");

        simulate(PLANT, RULE_A);
        Set<String> simulatedAgain = simulatedIds(PLANT, RULE_A);
        assertTrue(disjoint(simulatedA, simulatedAgain), "the earlier simulation was replaced");
        assertEquals(proposedA, proposedIds(PLANT, RULE_A), "the proposed rule A plan still stays");
        assertEquals(1, EntityQuery.use(delegator).from("MrpRun").where("facilityId", PLANT,
                "mrpModeEnumId", CONSTRAINED, "mrpRuleId", RULE_A, "isSimulation", "Y").queryCount(),
                "one simulation header");

        runAlone(PLANT, RULE_A);
        assertTrue(disjoint(proposedA, proposedIds(PLANT, RULE_A)), "the proposed plan was replaced");
        assertFalse(proposedIds(PLANT, RULE_A).isEmpty());
        assertEquals(simulatedAgain, simulatedIds(PLANT, RULE_A), "the simulation stays");
        assertNotNull(header(PLANT, RULE_A, true), "with its header");
        assertEquals(planB, planIds(PLANT, RULE_B), "rule B untouched");
    }

    /** Case 8: a simulation plans exactly as a real run of the same rule, apart from the status. */
    @Test
    @Order(8)
    public void testASimulationPlansAsARealRun() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        salesOrder(PLANT, ITEM, 25, days(20));
        runAlone(PLANT, RULE_A);
        simulate(PLANT, RULE_A);
        List<String> real = planLines(PLANT, RULE_A, "REQ_PROPOSED");
        assertFalse(real.isEmpty());
        assertEquals(real, planLines(PLANT, RULE_A, "REQ_SIMULATED"));
    }

    /**
     * Case 9: in a group simulation the plant plans the store's simulated transfer, as a real group run plans its own,
     * and a later real run of the plant plans none of it.
     */
    @Test
    @Order(9)
    public void testAGroupSimulationsSourcesPlanOnlyItsOwnTransfers() throws Exception {
        // The plant can spare 2 of the 5, so the store's shortfall goes up its group lane to it whole, as a residual,
        // and the plant buys the rest, pegged to the transfer (as TCASE-64 of the transfer suite).
        stock(PLANT, ITEM, 2);
        salesOrder(S1, ITEM, 5, days(12));
        runGroup(CONSTRAINED, UtilMisc.toMap("isSimulation", "Y"));
        List<GenericValue> transfers = EntityQuery.use(delegator).from("Requirement").where("facilityId", S1,
                "requirementTypeId", "TRANSFER_REQUIREMENT", "statusId", "REQ_SIMULATED").queryList();
        assertEquals(1, transfers.size(), "the store's simulated transfer");
        String transferId = transfers.get(0).getString("requirementId");
        String plantSimulation = header(PLANT, RULE_A, true).getString("mrpId");
        assertTrue(EntityQuery.use(delegator).from("RequirementPegging")
                .where("fromRequirementId", transferId, "mrpId", plantSimulation).queryCount() > 0,
                "the plant planned it in the simulation");

        runAlone(PLANT, RULE_B);
        String realRun = header(PLANT, RULE_B, false).getString("mrpId");
        assertEquals(0L, EntityQuery.use(delegator)
                .from("RequirementPegging").where("fromRequirementId", transferId, "mrpId", realRun).queryCount(),
                "a real run plans no simulated transfer");
    }

    // ---- step 2: approving, promoting and deleting a simulation ------------------------------------------------

    /**
     * Case 10: a simulated requirement is approved directly, never proposed; it stays approved through a later
     * simulation, a promotion and a deletion, and the simulation it came from keeps its header.
     */
    @Test
    @Order(10)
    public void testASimulatedRequirementCanBeApprovedDirectly() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        salesOrder(PLANT, ITEM, 20, days(25));
        simulate(PLANT, RULE_A);
        String firstSimulation = simulationRun(PLANT, RULE_A);
        List<String> simulated = new ArrayList<>(simulatedIds(PLANT, RULE_A));
        assertEquals(2, simulated.size(), "one per order");
        Map<String, Object> proposed = serviceResult("updateRequirement", UtilMisc.toMap("requirementId",
                simulated.get(1), "statusId", "REQ_PROPOSED"));
        assertTrue(ServiceUtil.isError(proposed), "a simulated requirement is never proposed");
        String approved = simulated.get(0);
        service("updateRequirement", "requirementId", approved, "statusId", "REQ_APPROVED");

        simulate(PLANT, RULE_A);
        service("promoteMrpSimulation", "mrpId", simulationRun(PLANT, RULE_A), "statusId", "REQ_APPROVED");
        simulate(PLANT, RULE_A);
        service("deleteMrpSimulation", "mrpId", simulationRun(PLANT, RULE_A));

        assertEquals("REQ_APPROVED", statusOf(approved));
        assertNotNull(EntityQuery.use(delegator).from("MrpRun")
                .where("mrpId", firstSimulation).queryOne(),
                "the first simulation's header stays with it");
        assertEquals(0L, eventCount(firstSimulation), "not its events");
    }

    /**
     * Case 11: promoting a simulation approves its requirements still simulated, leaves one rejected directly as it
     * is, keeps its header a simulation, and leaves the key's proposed plan alone; another one promoted to rejected
     * rejects its requirements; a real run, or a status other than approved or rejected, is refused.
     */
    @Test
    @Order(11)
    public void testPromotingASimulationApprovesOrRejectsIt() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        salesOrder(PLANT, ITEM, 20, days(25));
        runAlone(PLANT, RULE_A);
        Set<String> proposedA = proposedIds(PLANT, RULE_A);
        simulate(PLANT, RULE_A);
        simulate(PLANT, RULE_B);
        Set<String> simulatedB = simulatedIds(PLANT, RULE_B);
        List<String> simulatedA = new ArrayList<>(simulatedIds(PLANT, RULE_A));
        String rejected = simulatedA.remove(0);
        service("updateRequirement", "requirementId", rejected, "statusId", "REQ_REJECTED");
        String runA = simulationRun(PLANT, RULE_A);

        assertTrue(ServiceUtil.isError(serviceResult("promoteMrpSimulation",
                UtilMisc.toMap("mrpId", runA, "statusId", "REQ_PROPOSED"))),
                "only approved or rejected");
        assertTrue(ServiceUtil.isError(serviceResult("promoteMrpSimulation",
                UtilMisc.toMap("mrpId", header(PLANT, RULE_A, false).getString("mrpId"), "statusId", "REQ_APPROVED"))),
                "a real run is no simulation");
        Map<String, Object> promoted = service("promoteMrpSimulation", "mrpId", runA, "statusId", "REQ_APPROVED");

        assertEquals((long) simulatedA.size(), promoted.get("requirementCount"), "what was still simulated");
        for (String requirementId : simulatedA) {
            assertEquals("REQ_APPROVED", statusOf(requirementId), requirementId);
        }
        assertEquals("REQ_REJECTED", statusOf(rejected));
        assertEquals("Y", header(PLANT, RULE_A, true)
                .getString("isSimulation"),
                "the header still says it was a simulation");
        assertEquals(proposedA, proposedIds(PLANT, RULE_A), "the proposed plan is untouched");

        service("promoteMrpSimulation", "mrpId", simulationRun(PLANT, RULE_B), "statusId", "REQ_REJECTED");
        for (String requirementId : simulatedB) {
            assertEquals("REQ_REJECTED", statusOf(requirementId), requirementId);
        }
    }

    /**
     * Case 12: a group simulation is promoted as a whole; a member alone is refused; promoting again changes nothing.
     */
    @Test
    @Order(12)
    public void testAGroupSimulationIsPromotedWhole() throws Exception {
        stock(PLANT, ITEM, 2);
        salesOrder(S1, ITEM, 5, days(12));
        String batch = (String) runGroup(CONSTRAINED, UtilMisc.toMap("isSimulation", "Y")).get("mrpBatchId");

        Map<String, Object> member = serviceResult("promoteMrpSimulation", UtilMisc.toMap("mrpId",
                header(S1, RULE_A, true).getString("mrpId"), "statusId", "REQ_APPROVED"));
        assertTrue(ServiceUtil.isError(member), "a member alone is refused");
        assertFalse(simulatedIds(S1, RULE_A).isEmpty(), "so nothing changed");

        service("promoteMrpSimulation", "mrpBatchId", batch, "statusId", "REQ_APPROVED");
        for (String facilityId : UtilMisc.toList(PLANT, S1)) {
            assertTrue(simulatedIds(facilityId, RULE_A).isEmpty(), facilityId + " has nothing simulated left");
            assertFalse(idsIn(facilityId, RULE_A, "REQ_APPROVED").isEmpty(), facilityId + " approved");
            assertEquals("Y", header(facilityId, RULE_A, true).getString("isSimulation"), facilityId);
        }

        Map<String, Object> again = service("promoteMrpSimulation", "mrpBatchId", batch, "statusId", "REQ_APPROVED");
        assertEquals(0L, again.get("requirementCount"), "nothing is left to promote");
    }

    /** Case 13: deleting a simulation nothing was approved from removes exactly it, header and events included. */
    @Test
    @Order(13)
    public void testDeletingASimulationRemovesOnlyIt() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        runAlone(PLANT, RULE_A);
        runAlone(PLANT, RULE_B);
        Set<String> proposedA = proposedIds(PLANT, RULE_A);
        Set<String> planB = planIds(PLANT, RULE_B);
        simulate(PLANT, RULE_A);
        String mrpId = simulationRun(PLANT, RULE_A);

        Map<String, Object> deleted = service("deleteMrpSimulation", "mrpId", mrpId);

        assertTrue((Long) deleted.get("requirementCount") > 0, "deleted something");
        assertTrue(simulatedIds(PLANT, RULE_A).isEmpty());
        assertNull(EntityQuery.use(delegator).from("MrpRun").where("mrpId", mrpId).queryOne(), "its header");
        assertEquals(0L, eventCount(mrpId), "its events");
        assertEquals(0L, EntityQuery.use(delegator).from("RequirementPegging").where("mrpId", mrpId)
                .queryCount(),
                "its pegs");
        assertEquals(proposedA, proposedIds(PLANT, RULE_A), "the proposed plan is untouched");
        assertEquals(planB, planIds(PLANT, RULE_B), "rule B untouched");
        assertTrue(ServiceUtil.isError(serviceResult("deleteMrpSimulation",
                UtilMisc.toMap("mrpId", header(PLANT, RULE_A, false).getString("mrpId")))),
                "a real run can't be deleted this way");
    }

    /**
     * Case 13b: deleting a simulation one requirement was approved from keeps that one and the header, not the rest.
     */
    @Test
    @Order(14)
    public void testDeletingASimulationKeepsWhatWasApprovedWithItsHeader() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        salesOrder(PLANT, ITEM, 20, days(25));
        simulate(PLANT, RULE_A);
        String mrpId = simulationRun(PLANT, RULE_A);
        String approved = simulatedIds(PLANT, RULE_A).iterator().next();
        service("updateRequirement", "requirementId", approved, "statusId", "REQ_APPROVED");

        service("deleteMrpSimulation", "mrpId", mrpId);

        assertTrue(simulatedIds(PLANT, RULE_A).isEmpty(), "the rest is gone");
        assertEquals("REQ_APPROVED", statusOf(approved));
        assertNotNull(EntityQuery.use(delegator).from("MrpRun").where("mrpId", mrpId).queryOne(), "the header stays");
        assertEquals(0L, eventCount(mrpId), "its events don't");
    }

    // ---- step 2: comparing scenarios -----------------------------------------------------------------------------

    /**
     * Case 14: the plant's rule A plan as the baseline, against a rule A simulation made before stock arrived and a
     * rule B simulation made after: the order counts as planned in all three, and the second simulation, which served
     * it from stock, raised no purchase.
     */
    @SuppressWarnings("unchecked")
    @Test
    @Order(15)
    public void testCompareScenariosAgainstABaseline() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(1));
        runAlone(PLANT, RULE_A);
        simulate(PLANT, RULE_A);
        stock(PLANT, ITEM, 10);
        simulate(PLANT, RULE_B);
        String baseline = header(PLANT, RULE_A, false).getString("mrpId");
        String same = simulationRun(PLANT, RULE_A);
        String fromStock = simulationRun(PLANT, RULE_B);

        Map<String, Map<String, String>> scenarios = new LinkedHashMap<>();
        for (String mrpId : List.of(baseline, same, fromStock)) {
            scenarios.put(mrpId, Map.of(PLANT, mrpId));
        }
        Map<String, Object> comparison = MrpScenarioComparison.compare(delegator, baseline, scenarios);

        Map<String, Object> orders = ((List<Map<String, Object>>) comparison.get("demands")).stream()
                .filter(group -> "SALES_ORDER_SHIP".equals(group.get("demandTypeId"))).findFirst().orElseThrow();
        List<Map<String, Object>> summary = (List<Map<String, Object>>) orders.get("summary");
        assertEquals(List.of(baseline, same, fromStock),
                summary.stream().map(row -> row.get("scenarioId")).collect(Collectors.toList()),
                "the baseline's row, then one per run");
        assertEquals(List.of(1L, 1L, 1L),
                summary.stream().map(row -> row.get("plannedCount")).collect(Collectors.toList()),
                "the order counts as planned in every run, from stock too");
        List<Map<String, Object>> purchases = ((List<Map<String, Object>>) comparison.get("products")).stream()
                .filter(row -> "PRODUCT_REQUIREMENT".equals(row.get("requirementTypeId")))
                .collect(Collectors.toList());
        assertEquals(List.of(1L, 1L, 0L),
                purchases.stream().map(row -> row.get("requirementCount")).collect(Collectors.toList()),
                "rule B served the order from stock, so raised nothing");
    }

    /**
     * Case 15: Find Requirements reads a run's requirements through the plugin's view, so one simulation's are told
     * from the proposed plan's and from another simulation's of the same facility.
     */
    @Test
    @Order(16)
    public void testARunsRequirementsAreFoundByItsRun() throws Exception {
        salesOrder(PLANT, ITEM, 10, days(10));
        runAlone(PLANT, RULE_A);
        simulate(PLANT, RULE_A);
        simulate(PLANT, RULE_B);
        String simulationA = simulationRun(PLANT, RULE_A);
        String simulationB = simulationRun(PLANT, RULE_B);
        String real = header(PLANT, RULE_A, false).getString("mrpId");

        assertEquals(simulatedIds(PLANT, RULE_A), requirementsOfRun(simulationA));
        assertEquals(simulatedIds(PLANT, RULE_B), requirementsOfRun(simulationB));
        assertEquals(proposedIds(PLANT, RULE_A), requirementsOfRun(real));
        assertEquals(1L, EntityQuery.use(delegator).from("MrpRequirementAndRun")
                .where("requirementId", simulatedIds(PLANT, RULE_A).iterator().next()).queryCount(),
                "one row per requirement");
    }

    /**
     * Case 16: a whole Facility Group simulation's requirements are found by its batch, every member's, and nothing
     * of a single-facility plan of a member.
     */
    @Test
    @Order(17)
    public void testAGroupRunsRequirementsAreFoundByItsBatch() throws Exception {
        stock(PLANT, ITEM, 2);
        salesOrder(S1, ITEM, 5, days(12));
        salesOrder(PLANT, ITEM, 10, days(10));
        runAlone(PLANT, RULE_A);
        String batch = (String) runGroup(CONSTRAINED, UtilMisc.toMap("isSimulation", "Y")).get("mrpBatchId");

        Set<String> simulated = new HashSet<>(simulatedIds(PLANT, RULE_A));
        simulated.addAll(simulatedIds(S1, RULE_A));
        assertFalse(simulatedIds(S1, RULE_A).isEmpty());
        assertEquals(simulated, new HashSet<>(EntityQuery.use(delegator)
                .from("MrpRequirementAndRun").where("mrpBatchId", batch).getFieldList("requirementId")),
                "every member's, none of the plant's own plan");
    }

    /**
     * Case 17: getMrpRunDemands reads a run's demands as Compare Scenarios does: the peg of the order's purchase, named
     * the same in the plan and in a simulation of it, and the run's count of sales order demands.
     */
    @SuppressWarnings("unchecked")
    @Test
    @Order(18)
    public void testARunsDemandsAreReadAsCompareScenariosReadsThem() throws Exception {
        String order = salesOrder(PLANT, ITEM, 10, days(1));
        runAlone(PLANT, RULE_A);
        simulate(PLANT, RULE_A);
        String plan = header(PLANT, RULE_A, false).getString("mrpId");
        String simulation = simulationRun(PLANT, RULE_A);

        Map<String, Object> ofPlan = service("getMrpRunDemands", "mrpId", plan);
        List<Map<String, Object>> pegs = ((List<Map<String, Object>>) ofPlan.get("pegs")).stream()
                .filter(peg -> order.equals(peg.get("orderId"))).collect(Collectors.toList());
        assertFalse(pegs.isEmpty(), "the purchase raised for the order");
        assertEquals(ITEM, pegs.get(0).get("productId"));
        assertTrue(((String) pegs.get(0).get("demandName")).contains(order), "its name gives the order");
        Map<String, Long> counts = (Map<String, Long>) ofPlan.get("demandCounts");
        assertEquals(Long.valueOf(1L), counts.get("SALES_ORDER_SHIP"), "one sales order planned");
        Map<String, Object> ofSimulation = service("getMrpRunDemands", "mrpId", simulation);
        List<Object> keysInSimulation = ((List<Map<String, Object>>) ofSimulation.get("pegs")).stream()
                .map(peg -> peg.get("demandKey")).collect(Collectors.toList());
        assertTrue(keysInSimulation.contains(pegs.get(0).get("demandKey")),
                "the same demand has the same key in every run");
    }

    // ---- fixture -------------------------------------------------------------------------------------------------

    /**
     * MRPSC_PLANT, owned by MRPSC_ORG, and the store MRPSC_S1; MRPSC_ITEM bought from MRPSC_SUPPLIER in three days and
     * stocked at both; the plant on level 0 and the store on level 1, with a group lane from the plant's level to the
     * store's, one day in transit, both in the group MRPSC_NET; and the rules MRPSC_RULE_A, both facilities' default,
     * and MRPSC_RULE_B, which generate transfers, send what a source can't spare upstream, and carry no ladder, so
     * every demand type is planned.
     */
    private void network() throws GenericEntityException {
        create("Party", "partyId", SUPPLIER, "partyTypeId", "PARTY_GROUP");
        // A purchase requirement names its supplier in the SUPPLIER role, which the party must hold.
        create("PartyRole", "partyId", SUPPLIER, "roleTypeId", "SUPPLIER");
        create("Party", "partyId", ORG, "partyTypeId", "PARTY_GROUP");
        create("Facility", "facilityId", PLANT, "facilityTypeId", "WAREHOUSE", "facilityName", PLANT,
                "ownerPartyId", ORG);
        create("Facility", "facilityId", S1, "facilityTypeId", "RETAIL_STORE", "facilityName", S1);
        create("Product", "productId", ITEM, "productTypeId", "FINISHED_GOOD", "internalName", ITEM,
                "isVirtual", "N", "isVariant", "N", "billOfMaterialLevel", 0L);
        create("SupplierProduct", "productId", ITEM, "partyId", SUPPLIER, "currencyUomId", "USD",
                "minimumOrderQuantity", BigDecimal.ZERO, "availableFromDate", days(-30),
                "supplierPrefOrderId", "10_MAIN_SUPPL", "standardLeadTimeDays", BigDecimal.valueOf(3),
                "lastPrice", BigDecimal.ONE);
        for (String facilityId : UtilMisc.toList(PLANT, S1)) {
            create("ProductFacility", "productId", ITEM, "facilityId", facilityId,
                    "minimumStock", BigDecimal.ZERO, "daysToShip", 0L);
        }
        group(PREFIX + "L0", 0L, PLANT);
        group(PREFIX + "L1", 1L, S1);
        // A group lane from the plant's level to the store's, so what the plant can't spare of a store's shortfall
        // goes up to it whole (case 9); the facility row only gives the pair's transit.
        create("FacilityGroupAssoc", "facilityGroupId", PREFIX + "L0", "facilityGroupIdTo", PREFIX + "L1",
                "facilityGroupAssocTypeId", LANE, "fromDate", days(-1), "sequenceNum", 10L);
        create("FacilityAssoc", "facilityId", PLANT, "facilityIdTo", S1, "facilityAssocTypeId", LANE,
                "fromDate", days(-1), "transitTime", 1L);
        group(NET, null, S1, PLANT);
        for (String ruleId : UtilMisc.toList(RULE_A, RULE_B)) {
            create("MrpRule", "mrpRuleId", ruleId, "ruleName", ruleId);
            create("MrpRuleSetting", "mrpRuleId", ruleId, "mrpRuleSettingSeqId", "01",
                    "settingEnumId", "MRS_GEN_XFER_REQ", "settingValue", "Y", "fromDate", days(-1));
            // What a store's source can't spare goes upstream whole, and the source makes or buys it (case 9).
            create("MrpRuleSetting", "mrpRuleId", ruleId, "mrpRuleSettingSeqId", "02",
                    "settingEnumId", "MRS_XFER_RESID_ENUM", "settingValue", "MRP_RESID_SOURCE", "fromDate", days(-1));
        }
        untrackedDelegator().storeByCondition("Facility", UtilMisc.toMap("defaultMrpRuleId", RULE_A),
                EntityCondition.makeCondition("facilityId", EntityOperator.IN, UtilMisc.toList(PLANT, S1)));
    }

    /** A facility group with an optional level and its members in sequence 1, 2, 3 and so on. */
    private void group(String groupId, Long level, String... members) throws GenericEntityException {
        create("FacilityGroup", "facilityGroupId", groupId, "facilityGroupName", groupId,
                "facilityGroupLevel", level);
        long sequence = 1;
        for (String member : members) {
            create("FacilityGroupMember", "facilityGroupId", groupId, "facilityId", member,
                    "fromDate", days(-1), "sequenceNum", sequence++);
        }
    }

    /** Stock on hand at a facility, received ten days ago. */
    private void stock(String facilityId, String productId, long quantity) throws GenericEntityException {
        create("InventoryItem", "inventoryItemId", PREFIX + delegator.getNextSeqId("InventoryItem"),
                "inventoryItemTypeId", "NON_SERIAL_INV_ITEM", "productId", productId, "facilityId", facilityId,
                "quantityOnHandTotal", BigDecimal.valueOf(quantity), "availableToPromiseTotal",
                BigDecimal.valueOf(quantity), "datetimeReceived", days(-10));
    }

    /** An approved sales order shipping from the facility by the moment given, written as data. */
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

    // ---- running -------------------------------------------------------------------------------------------------

    /** A Constrained run of the facility alone under the rule given. */
    private Map<String, Object> runAlone(String facilityId, String ruleId) throws Exception {
        return service("runMrp", "facilityId", facilityId, "mrpMode", CONSTRAINED, "mrpRuleId", ruleId,
                "planningHorizonDays", HORIZON_DAYS);
    }

    /** A Constrained simulation of the facility alone under the rule given. */
    private Map<String, Object> simulate(String facilityId, String ruleId) throws Exception {
        return service("runMrp", "facilityId", facilityId, "mrpMode", CONSTRAINED, "mrpRuleId", ruleId,
                "planningHorizonDays", HORIZON_DAYS, "isSimulation", "Y");
    }

    /** A Facility Group run of the suite's network in the mode given, with any further input. */
    private Map<String, Object> runGroup(String mode, Map<String, Object> extra) throws Exception {
        Map<String, Object> in = UtilMisc.toMap("facilityGroupId", NET, "mrpMode", mode,
                "planningHorizonDays", HORIZON_DAYS);
        in.putAll(extra);
        return service("runMrp", in);
    }

    private Map<String, Object> service(String name, Object... fieldsAndValues) throws Exception {
        return service(name, UtilMisc.<String, Object>toMap(fieldsAndValues));
    }

    private Map<String, Object> service(String name, Map<String, Object> fields) throws Exception {
        Map<String, Object> result = serviceResult(name, fields);
        assertFalse(ServiceUtil.isError(result), name + ": " + ServiceUtil.getErrorMessage(result));
        return result;
    }

    /** Runs a service as the system user and returns its result, error or not. */
    private Map<String, Object> serviceResult(String name, Map<String, Object> fields) throws Exception {
        Map<String, Object> in = new HashMap<>(fields);
        in.values().removeIf(Objects::isNull);
        in.put("userLogin", EntityQuery.use(delegator).from("UserLogin").where("userLoginId", "system").cache()
                .queryOne());
        in.put("locale", Locale.ENGLISH);
        in.put("timeZone", TimeZone.getDefault());
        return getDispatcher().runSync(name, in);
    }

    // ---- reading -------------------------------------------------------------------------------------------------

    /** The ids of a facility's Constrained requirements under a rule still waiting for the planner. */
    private Set<String> planIds(String facilityId, String ruleId) throws GenericEntityException {
        return new HashSet<>(EntityQuery.use(delegator).from("Requirement").where(
                EntityCondition.makeCondition("facilityId", facilityId),
                EntityCondition.makeCondition("mrpModeEnumId", CONSTRAINED),
                EntityCondition.makeCondition("mrpRuleId", ruleId),
                EntityCondition.makeCondition("statusId", EntityOperator.IN,
                        UtilMisc.toList("REQ_PROPOSED", "REQ_SIMULATED"))).getFieldList("requirementId"));
    }

    private Set<String> simulatedIds(String facilityId, String ruleId) throws GenericEntityException {
        return idsIn(facilityId, ruleId, "REQ_SIMULATED");
    }

    private Set<String> proposedIds(String facilityId, String ruleId) throws GenericEntityException {
        return idsIn(facilityId, ruleId, "REQ_PROPOSED");
    }

    private Set<String> idsIn(String facilityId, String ruleId, String statusId) throws GenericEntityException {
        return new HashSet<>(EntityQuery.use(delegator).from("Requirement").where("facilityId", facilityId,
                "mrpModeEnumId", CONSTRAINED, "mrpRuleId", ruleId, "statusId", statusId).getFieldList("requirementId"));
    }

    /** The facility's one Constrained header under the rule of the kind given, simulation or real. */
    private GenericValue header(String facilityId, String ruleId, boolean simulation) throws GenericEntityException {
        EntityCondition kind = simulation ? EntityCondition.makeCondition("isSimulation", "Y")
                : EntityCondition.makeCondition(EntityCondition.makeCondition("isSimulation", null), EntityOperator.OR,
                        EntityCondition.makeCondition("isSimulation", "N"));
        return EntityQuery.use(delegator).from("MrpRun").where(EntityCondition.makeCondition("facilityId", facilityId),
                EntityCondition.makeCondition("mrpModeEnumId", CONSTRAINED),
                EntityCondition.makeCondition("mrpRuleId", ruleId), kind).queryOne();
    }

    /** A facility's requirements under a rule in one status, as lines of type, product, quantity and dates, sorted. */
    private List<String> planLines(String facilityId, String ruleId, String statusId) throws GenericEntityException {
        List<String> lines = new ArrayList<>();
        for (GenericValue r : EntityQuery.use(delegator).from("Requirement").where("facilityId", facilityId,
                "mrpRuleId", ruleId, "statusId", statusId).queryList()) {
            lines.add(r.getString("requirementTypeId") + " " + r.getString("productId") + " "
                    + r.getBigDecimal("quantity").stripTrailingZeros().toPlainString() + " "
                    + r.getTimestamp("requirementStartDate") + " " + r.getTimestamp("requiredByDate"));
        }
        lines.sort(null);
        return lines;
    }

    /** The facility's latest Constrained simulation under the rule, as an older one may be kept by what it proposed. */
    private String simulationRun(String facilityId, String ruleId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpRun").where("facilityId", facilityId, "mrpModeEnumId", CONSTRAINED,
                "mrpRuleId", ruleId, "isSimulation", "Y").orderBy("-startDatetime").queryFirst().getString("mrpId");
    }

    private Set<String> requirementsOfRun(String mrpId) throws GenericEntityException {
        return new HashSet<>(EntityQuery.use(delegator).from("MrpRequirementAndRun").where("mrpId", mrpId)
                .getFieldList("requirementId"));
    }

    private String statusOf(String requirementId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("Requirement").where("requirementId", requirementId).queryOne()
                .getString("statusId");
    }

    private List<String> headerIds(String facilityId, String ruleId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpRun").where("facilityId", facilityId, "mrpModeEnumId",
                CONSTRAINED, "mrpRuleId", ruleId).orderBy("mrpId").getFieldList("mrpId");
    }

    private long eventCount(String mrpId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpEvent").where("mrpId", mrpId).queryCount();
    }

    private static boolean disjoint(Set<String> a, Set<String> b) {
        Set<String> both = new HashSet<>(a);
        both.retainAll(b);
        return both.isEmpty();
    }

    private Timestamp days(int n) {
        return UtilDateTime.addDaysToTimestamp(now, n);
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

    /**
     * Wait until each fixture requirement has the status row of its status. Stock updateRequirement writes that row by
     * an async ECA after its commit, so a requirement approved or rejected by a case may get its row only after the
     * fixture's status rows are removed, and then its own delete fails on REQ_STTS_REQ. Waiting for the row prevents
     * that, where catching the failed delete could not, as it has already spoiled the transaction.
     */
    private void awaitStatusRows() throws Exception {
        long deadline = System.currentTimeMillis() + STATUS_ROW_WAIT_MILLIS;
        while (true) {
            boolean missing = false;
            for (GenericValue r : EntityQuery.use(untrackedDelegator()).from("Requirement").where(
                    EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%")).queryList()) {
                if (EntityQuery.use(untrackedDelegator()).from("RequirementStatus").where("requirementId",
                        r.getString("requirementId"), "statusId", r.getString("statusId")).queryOne() == null) {
                    missing = true;
                    break;
                }
            }
            if (!missing || System.currentTimeMillis() > deadline) {
                return;
            }
            Thread.sleep(STATUS_ROW_POLL_MILLIS);
        }
    }

    /** Removes every MRPSC_ row, children before parents; safe to call when nothing is there. */
    private void removeFixture() throws GenericEntityException {
        Delegator d = untrackedDelegator();
        EntityCondition fixtureRequirement = EntityCondition.makeCondition(EntityOperator.OR,
                EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%"),
                EntityCondition.makeCondition("facilityIdFrom", EntityOperator.LIKE, PREFIX + "%"),
                EntityCondition.makeCondition("productId", EntityOperator.LIKE, PREFIX + "%"));
        List<GenericValue> requirements = EntityQuery.use(d).from("Requirement").where(fixtureRequirement).queryList();
        // Their pegging first, all of it before any requirement: a row names its parent requirement and the
        // requirement it was planned from, which may be another fixture requirement.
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
        like(d, "MrpEvent", "productId");
        like(d, "MrpEvent", "facilityId");
        like(d, "MrpEvent", "mrpId");
        like(d, "MrpRun", "facilityId");
        like(d, "MrpRun", "mrpId");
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
        like(d, "FacilityGroupAssoc", "facilityGroupId");
        like(d, "FacilityGroupAssoc", "facilityGroupIdTo");
        like(d, "FacilityAssoc", "facilityId");
        like(d, "FacilityAssoc", "facilityIdTo");
        like(d, "FacilityGroupMember", "facilityGroupId");
        like(d, "FacilityGroupMember", "facilityId");
        like(d, "FacilityGroup", "facilityGroupId");
        like(d, "InventoryItemDetail", "inventoryItemId");
        // Written by the inventory status ECA when an item is created with a status.
        like(d, "InventoryItemStatus", "inventoryItemId");
        like(d, "InventoryItem", "inventoryItemId");
        like(d, "ProductFacility", "productId");
        like(d, "SupplierProduct", "productId");
        // Written by the product keyword ECA when a product is created.
        like(d, "ProductKeyword", "productId");
        like(d, "Product", "productId");
        like(d, "Facility", "facilityId");
        // The organisation and the supplier go last: the facilities and supplier rows naming them are gone by now.
        like(d, "PartyRole", "partyId");
        like(d, "Party", "partyId");
    }

    private static void like(Delegator d, String entityName, String field) throws GenericEntityException {
        d.removeByCondition(entityName, EntityCondition.makeCondition(field, EntityOperator.LIKE, PREFIX + "%"));
    }
}
