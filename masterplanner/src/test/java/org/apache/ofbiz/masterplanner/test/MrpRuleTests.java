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
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.DelegatorFactory;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.transaction.TransactionUtil;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.masterplanner.MrpConstrainedService;
import org.apache.ofbiz.masterplanner.MrpDemandPriority;
import org.apache.ofbiz.masterplanner.MrpRuleInForce;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.apache.ofbiz.testtools.JupiterTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * Integration tests for MRP planning rules: the vocabulary they are built from, which rule governs a
 * facility - the one picked for the run, else the facility's default rule - and the validation that stops a rule
 * asking for something the engine cannot honour.
 *
 * <p>Everything here builds its own fixture and removes it again. No demo or seed row is modified: the suite
 * runs against the live database, so a fixture that mutated one would corrupt the next real MRP run.</p>
 */
@JunitJupiterTest
public final class MrpRuleTests implements JupiterTestHelper {

    /**
     * The suite's own facility, created and removed by the fixture.
     *
     * <p>Deliberately not a demo facility. This suite runs against the live database, and the rule model is
     * independent of what a site stocks, so borrowing a demo facility would risk corrupting a real plan for
     * no benefit. The MRP runs below therefore plan an empty facility, which is enough: what they assert is
     * the run header and the run's own messages, not a plan.</p>
     */
    private static final String FACILITY = "MRPRULE_FAC";
    /** Fixture ids all share this prefix, which is what teardown deletes on. */
    private static final String FIXTURE_PREFIX = "MRPRULE_";
    private static final String GROUP_ONE = "MRPRULE_GRP1";
    /** A bought product with no bill of material, stocked only at the fixture facility. */
    private static final String PRODUCT = "MRPRULE_WIDGET";
    private static final String INVENTORY = "MRPRULE_INV";

    private Delegator delegator;

    @BeforeEach
    protected void setUp() throws Exception {
        delegator = getDelegator();
        removeFixture();
        if (EntityQuery.use(untracked()).from("Facility").where("facilityId", FACILITY).queryOne() == null) {
            untracked().create("Facility", UtilMisc.toMap("facilityId", FACILITY,
                    "facilityTypeId", "WAREHOUSE", "facilityName", "MRP rule test facility"));
        }
    }

    @AfterEach
    protected void tearDown() throws Exception {
        removeFixture();
        removeFixtureFacility();
    }

    /** Delete every row this suite creates, children before parents. */
    private void removeFixture() throws Exception {
        // The runs below write a header, events and requirements against the fixture facility. They go first: a
        // requirement names the rule it was planned under, so the rules cannot be removed while it remains.
        delegator.removeByAnd("MrpRun", UtilMisc.toMap("facilityId", FACILITY));
        delegator.removeByAnd("MrpEvent", UtilMisc.toMap("facilityId", FACILITY));
        // The createRequirement ECAs add children to every requirement, so they go first or the parent delete fails
        // its foreign key.
        List<GenericValue> fixtureRequirements = EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", FACILITY).queryList();
        // Their pegging first: a requirement's pegging names its parent requirement.
        for (GenericValue requirement : fixtureRequirements) {
            delegator.removeByAnd("RequirementFixedAsset",
                    UtilMisc.toMap("requirementId", requirement.getString("requirementId")));
            delegator.removeByAnd("RequirementPeggingConstraint",
                    UtilMisc.toMap("requirementId", requirement.getString("requirementId")));
            delegator.removeByAnd("RequirementPegging",
                    UtilMisc.toMap("requirementId", requirement.getString("requirementId")));
        }
        for (GenericValue requirement : fixtureRequirements) {
            String requirementId = requirement.getString("requirementId");
            delegator.removeByAnd("RequirementStatus", UtilMisc.toMap("requirementId", requirementId));
            delegator.removeByAnd("RequirementRole", UtilMisc.toMap("requirementId", requirementId));
            requirement.remove();
        }
        // The fixture facility's default rule is a fixture rule, so it is cleared before the rules go.
        untracked().storeByCondition("Facility", UtilMisc.toMap("defaultMrpRuleId", null),
                EntityCondition.makeCondition("facilityId", FACILITY));
        EntityCondition ruleLike = EntityCondition.makeCondition("mrpRuleId",
                EntityOperator.LIKE, FIXTURE_PREFIX + "%");
        delegator.removeByCondition("MrpRuleSetting", ruleLike);
        delegator.removeByCondition("MrpRule", ruleLike);
        EntityCondition groupLike = EntityCondition.makeCondition("facilityGroupId",
                EntityOperator.LIKE, FIXTURE_PREFIX + "%");
        delegator.removeByCondition("FacilityGroupMember", groupLike);
        delegator.removeByCondition("FacilityGroup", groupLike);
        removeSalesOrderFixture();
    }

    /**
     * Remove the fixture facility itself.
     *
     * <p>Separate from {@link #removeFixture} because the facility is created in {@code setUp} and torn down at
     * the end, rather than between cases. The suite runs against the live database, so it has to leave nothing
     * behind — an empty facility plans nothing, but "harmless" is not the standard.</p>
     */
    private void removeFixtureFacility() throws Exception {
        untracked().removeByAnd("Facility", UtilMisc.toMap("facilityId", FACILITY));
    }

    /**
     * The delegator without the test runner's operation journal, used for the fixture facility and only for it.
     *
     * <p>The runner does not undo a suite in the database sense: it journals every write the test delegator makes
     * and afterwards replays each one's inverse. Undoing this suite's own delete of the facility therefore put it
     * back, so a facility left over from before the teardown existed was restored at the end of every run.
     * Off the journal, the create and the delete simply pair up, and a leftover is removed for good.</p>
     */
    private Delegator untracked() {
        return DelegatorFactory.getDelegator(delegator.getOriginalDelegatorName());
    }

    /** A rule with no settings yet. */
    private void createRule(String ruleId) throws Exception {
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", ruleId, "ruleName", ruleId));
    }

    /**
     * Make a rule the fixture facility's default rule.
     *
     * <p>Written off the runner's journal, as the facility itself is, so the teardown clearing it is not undone
     * afterwards.</p>
     */
    private void makeDefault(String ruleId) throws Exception {
        untracked().storeByCondition("Facility", UtilMisc.toMap("defaultMrpRuleId", ruleId),
                EntityCondition.makeCondition("facilityId", FACILITY));
    }

    /** Create a fixture facility group if it does not exist. */
    private void ensureGroup(String groupId) throws Exception {
        if (EntityQuery.use(delegator).from("FacilityGroup")
                .where("facilityGroupId", groupId).queryOne() == null) {
            delegator.create("FacilityGroup", UtilMisc.toMap("facilityGroupId", groupId,
                    "facilityGroupName", groupId));
        }
    }

    /**
     * The rule vocabulary is seeded, and carries nothing the engine cannot honour.
     *
     * <p>Reference data has no behaviour of its own to assert, so what this pins is that the seed files loaded
     * and that every value arrived for the features this build has: the three settings of the rule model and the
     * three transfer planning (OFBIZ-7356) adds, and seven demand types, i.e., MRP event types of class Demand - the
     * five of the rule model and the two of transfer, in-flight Inventory Transfers and transfer requirements. The
     * rule screens' drop-downs filter by enumeration type, and the ladder's by event class, and no other test would
     * notice a missing value until a planner saw an empty list.</p>
     */
    @Test
    @Order(1)
    public void testRuleVocabularyIsSeeded() throws Exception {
        assertEquals(14,
                EntityQuery.use(delegator)
                        .from("Enumeration").where("enumTypeId", "MRP_RULE_SETTING").queryCount(),
                "three rule-model settings, three transfer settings, three substitution settings, two"
                        + " aggregation settings, the time fence setting and the two alternate resources settings, all"
                        + " honoured by this build");
        assertEquals(7,
                EntityQuery.use(delegator).from("MrpEventType")
                        .where("mrpEventClassEnumId", MrpDemandPriority.DEMAND_CLASS).queryCount(),
                "five demand types and the two of transfer");
        assertEquals(3,
                EntityQuery.use(delegator).from("Enumeration")
                        .where("enumTypeId", "MRP_IDLE_CAPC_USE").queryCount(),
                "three idle-capacity options");
        for (String demandType : UtilMisc.toList("INV_XFER_REQ", "TRANSFER_REQ_REQ")) {
            GenericValue type = EntityQuery.use(delegator).from("MrpEventType")
                    .where("mrpEventTypeId", demandType).queryOne();
            assertEquals(MrpDemandPriority.DEMAND_CLASS,
                    type.getString("mrpEventClassEnumId"),
                    demandType + " is a demand type");
            assertTrue(UtilValidate.isNotEmpty(type.getString("eventTypeName")), demandType + " has a name to pick it by");
        }
    }

    /**
     * Every seeded value of every rule vocabulary is one the engine actually handles.
     *
     * <p>The guard against the gap this whole design exists to avoid: a value a planner can pick from a
     * drop-down that the engine then ignores. Reference data and engine are checked against each other here
     * rather than by reading both, so seeding a value nothing reads fails a test instead of shipping.</p>
     */
    @Test
    @Order(2)
    public void testEverySeededSettingAndValueIsHandledByTheEngine() throws Exception {
        for (GenericValue setting : EntityQuery.use(delegator).from("Enumeration")
                .where("enumTypeId", "MRP_RULE_SETTING").queryList()) {
            assertTrue(MrpRuleInForce.knownSettings().contains(setting.getString("enumId")),
                    "the engine reads no setting called " + setting.getString("enumId")
                            + ", so a planner could configure it and be ignored");
        }
        for (GenericValue demandType : EntityQuery.use(delegator).from("MrpEventType")
                .where("mrpEventClassEnumId", MrpDemandPriority.DEMAND_CLASS).queryList()) {
            assertTrue(MrpDemandPriority.knownDemandTypes().contains(demandType.getString("mrpEventTypeId")),
                    "the engine plans no demand class for " + demandType.getString("mrpEventTypeId")
                            + ", so ranking it in a ladder would rank nothing");
        }
        for (GenericValue idleUse : EntityQuery.use(delegator).from("Enumeration")
                .where("enumTypeId", "MRP_IDLE_CAPC_USE").queryList()) {
            assertTrue(UtilMisc.toList(MrpRuleInForce.IDLE_CAPACITY_FULL, MrpRuleInForce.IDLE_CAPACITY_NONE,
                            MrpRuleInForce.IDLE_CAPACITY_PARTIAL).contains(idleUse.getString("enumId")),
                    "the engine does not recognise idle-capacity value " + idleUse.getString("enumId"));
        }
        for (GenericValue period : EntityQuery.use(delegator).from("Enumeration")
                .where("enumTypeId", "MRP_AGGR_PERIOD").queryList()) {
            assertTrue(UtilMisc.toList(MrpRuleInForce.AGGREGATION_NONE, MrpRuleInForce.AGGREGATION_DAY,
                            MrpRuleInForce.AGGREGATION_WEEK).contains(period.getString("enumId")),
                    "the engine does not recognise aggregation value " + period.getString("enumId"));
        }
    }

    /**
     * Each idle-capacity value produces the behaviour it names, and an unrecognised one does not pick a
     * behaviour by accident.
     *
     * <p>{@code PARTIAL} is seeded so the option is visible but cannot be placed, so it plans as
     * {@code FULL} rather than failing a facility's whole run. Anything the engine does not know does the
     * same, and says so.</p>
     */
    @Test
    @Order(3)
    public void testEveryIdleCapacityValueResolvesToADefinedBehaviour() throws Exception {
        removeFixture();
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", "MRPRULE_IDLE", "ruleName", "idle"));

        assertTrue(MrpRuleInForce.idleWindowFillingAllowed(delegator, "MRPRULE_IDLE", UtilDateTime.nowTimestamp()),
                "an absent setting means FULL, which is today's behaviour");

        assertFalse(idleAllowedWith(MrpRuleInForce.IDLE_CAPACITY_NONE), "NONE refuses the window");
        assertTrue(idleAllowedWith(MrpRuleInForce.IDLE_CAPACITY_FULL), "FULL permits it");
        assertTrue(idleAllowedWith(MrpRuleInForce.IDLE_CAPACITY_PARTIAL),
                "PARTIAL is not placeable, so it plans as FULL rather than failing the run");
        assertTrue(idleAllowedWith("MRP_CAPC_NOT_A_VALUE"),
                "an unrecognised value falls back to FULL rather than choosing NONE by accident");
    }

    /** Set the idle-capacity setting on the fixture rule directly, bypassing validation, and read it back. */
    private boolean idleAllowedWith(String value) throws Exception {
        delegator.removeByAnd("MrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_IDLE",
                "settingEnumId", MrpRuleInForce.SETTING_IDLE_CAPACITY_USE));
        delegator.create("MrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_IDLE",
                "mrpRuleSettingSeqId", delegator.getNextSeqId("MrpRuleSetting"),
                "settingEnumId", MrpRuleInForce.SETTING_IDLE_CAPACITY_USE, "settingValue", value));
        return MrpRuleInForce.idleWindowFillingAllowed(delegator, "MRPRULE_IDLE", UtilDateTime.nowTimestamp());
    }

    /**
     * A dated-demand value that is neither Y nor N keeps the default rather than silently meaning N.
     *
     * <p>Saving such a value is refused, so it can only arrive by a data load — and reading it as N would
     * reverse the order inside every priority class on the strength of a typo.</p>
     */
    @Test
    @Order(4)
    public void testAnUnrecognisedFlagValueKeepsTheDefault() throws Exception {
        removeFixture();
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", "MRPRULE_FLAG", "ruleName", "flag"));
        delegator.create("MrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_FLAG",
                "mrpRuleSettingSeqId", "00001",
                "settingEnumId", MrpRuleInForce.SETTING_DATED_DEMAND_FIRST, "settingValue", "MAYBE"));

        assertTrue(MrpRuleInForce.flagIsSet(delegator, "MRPRULE_FLAG",
                        MrpRuleInForce.SETTING_DATED_DEMAND_FIRST, true, UtilDateTime.nowTimestamp()),
                "the default is Y, and a value the engine cannot read must not overturn it");
    }

    /** No rule at all means the engine's defaults, which is what keeps an upgrade inert. */
    @Test
    @Order(5)
    public void testNoRuleMeansTheEnginesDefaults() throws Exception {
        removeFixture();

        assertNull(defaultRuleFor("MRP_CONSTRAINED"));
        assertTrue(MrpRuleInForce.flagIsSet(delegator, null, "MRS_DATED_DMD_FIRST", true,
                        UtilDateTime.nowTimestamp()),
                "an absent dated-demand setting means Y, which is today's behaviour");
        assertEquals("MRP_CAPC_FULL",
                MrpRuleInForce.valueOf(delegator, null, "MRS_IDL_CAP_USE_ENUM", "MRP_CAPC_FULL",
                        UtilDateTime.nowTimestamp()),
                "an absent idle-capacity setting means FULL, which is today's behaviour");
    }

    /** A setting the engine cannot honour is refused on save, never silently ignored. */
    @Test
    @Order(6)
    public void testPartialIdleCapacityIsRefusedOnSave() throws Exception {
        removeFixture();
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", "MRPRULE_V", "ruleName", "v"));

        Map<String, Object> result = getDispatcher().runSync("createMrpRuleSetting", UtilMisc.toMap(
                "mrpRuleId", "MRPRULE_V", "settingEnumId", "MRS_IDL_CAP_USE_ENUM",
                "settingValue", "MRP_CAPC_PARTIAL", "userLogin", getUserLogin()));

        assertTrue(ServiceUtil.isError(result),
                "splitting a job around a waiting order is not placeable yet, so refuse the value");
    }

    /**
     * A demand type the engine does not plan is refused, because ranking it would rank nothing. The transfer classes
     * are planned by this build, so the refusal is shown with an id that names no demand type at all.
     */
    @Test
    @Order(7)
    public void testAnUnknownDemandTypeIsRefused() throws Exception {
        removeFixture();
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", "MRPRULE_V", "ruleName", "v"));

        Map<String, Object> result = getDispatcher().runSync("createMrpRuleSetting", UtilMisc.toMap(
                "mrpRuleId", "MRPRULE_V", "settingEnumId", "MRS_DMD_EVT_TYPE",
                "settingValue", "NO_SUCH_EVENT_TYPE", "sequenceNum", 10L,
                "userLogin", getUserLogin()));

        assertTrue(ServiceUtil.isError(result), "a type the engine has no class for");
    }

    /** An MRP event type that is not demand, such as a receipt, is refused: the ladder ranks demand. */
    @Test
    @Order(8)
    public void testAnEventTypeThatIsNotDemandIsRefused() throws Exception {
        removeFixture();
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", "MRPRULE_V", "ruleName", "v"));

        Map<String, Object> result = getDispatcher().runSync("createMrpRuleSetting", UtilMisc.toMap(
                "mrpRuleId", "MRPRULE_V", "settingEnumId", "MRS_DMD_EVT_TYPE",
                "settingValue", "PUR_ORDER_RECP", "sequenceNum", 10L,
                "userLogin", getUserLogin()));

        assertTrue(ServiceUtil.isError(result), "a purchase order receipt is supply, not a demand type");
    }

    /** The same demand type cannot be ranked twice in one rule. */
    @Test
    @Order(9)
    public void testADemandTypeCannotBeRankedTwice() throws Exception {
        removeFixture();
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", "MRPRULE_V", "ruleName", "v"));
        Map<String, Object> context = UtilMisc.toMap("mrpRuleId", "MRPRULE_V",
                "settingEnumId", "MRS_DMD_EVT_TYPE", "settingValue", "SALES_ORDER_SHIP",
                "sequenceNum", 10L, "userLogin", getUserLogin());

        assertFalse(ServiceUtil.isError(getDispatcher().runSync("createMrpRuleSetting", context)));
        assertTrue(ServiceUtil.isError(getDispatcher().runSync("createMrpRuleSetting", context)),
                "a second rank for the same type is ambiguous");
    }

    /** Save one ladder row through the service the rule screen posts to. */
    private Map<String, Object> rankDemandType(String demandType, Long sequenceNum) throws Exception {
        return getDispatcher().runSync("createMrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_V",
                "settingEnumId", "MRS_DMD_EVT_TYPE", "settingValue", demandType, "sequenceNum", sequenceNum,
                "userLogin", getUserLogin()));
    }

    /**
     * Two demand types may share a sequence number, and then share one priority.
     *
     * <p>A shared number is how a planner says two kinds of demand are equally urgent: the plan serves them
     * together by date rather than exhausting one before the other. The next number is the next rank.</p>
     */
    @Test
    @Order(10)
    public void testTwoDemandTypesMayShareASequenceNumber() throws Exception {
        removeFixture();
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", "MRPRULE_V", "ruleName", "v"));

        for (Map<String, Object> saved : UtilMisc.toList(rankDemandType("SALES_ORDER_SHIP", 10L),
                rankDemandType("MANUF_ORDER_REQ", 10L), rankDemandType("REQUIRED_MRP", 20L))) {
            assertFalse(ServiceUtil.isError(saved), ServiceUtil.getErrorMessage(saved));
        }

        MrpDemandPriority ladder = MrpDemandPriority.forRule(delegator, "MRPRULE_V", UtilDateTime.nowTimestamp());
        int salesOrders = ladder.rankOf(MrpConstrainedService.Demand.PRIORITY_SALES_ORDER);
        assertEquals(salesOrders,
                ladder.rankOf(MrpConstrainedService.Demand.PRIORITY_PRODUCTION_RUN),
                "a shared number is one priority");
        assertTrue(ladder.rankOf(MrpConstrainedService.Demand.PRIORITY_SAFETY_STOCK) > salesOrders,
                "and the next number still comes after it");
    }

    /** A ladder row with no sequence number is refused: the number is its place in the ladder. */
    @Test
    @Order(11)
    public void testALadderRowNeedsASequenceNumber() throws Exception {
        removeFixture();
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", "MRPRULE_V", "ruleName", "v"));

        Map<String, Object> result = rankDemandType("SALES_ORDER_SHIP", null);

        assertTrue(ServiceUtil.isError(result));
        assertTrue(ServiceUtil.getErrorMessage(result).contains("SALES_ORDER_SHIP"),
                "the refusal names the demand type");
        assertEquals(0, EntityQuery.use(delegator).from("MrpRuleSetting").where("mrpRuleId", "MRPRULE_V").queryCount());
    }

    /** A rule ranking sales orders at 10 and production-run components at 20, saved through the service. */
    private String givenSalesOrdersAheadOfProduction() throws Exception {
        removeFixture();
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", "MRPRULE_V", "ruleName", "v"));
        Map<String, Object> salesOrders = rankDemandType("SALES_ORDER_SHIP", 10L);
        assertFalse(ServiceUtil.isError(salesOrders), ServiceUtil.getErrorMessage(salesOrders));
        assertFalse(ServiceUtil.isError(rankDemandType("MANUF_ORDER_REQ", 20L)));
        return (String) salesOrders.get("mrpRuleSettingSeqId");
    }

    /** The rule a run of the fixture facility uses when nobody picks one, or null for the engine's defaults. */
    private String defaultRuleFor(String mrpModeEnumId) throws Exception {
        return settled(mrpModeEnumId, null).getMrpRuleId();
    }

    /** The rule a run of the fixture facility on its own settles on, given a pick or none. */
    private MrpRuleInForce.SettledRule settled(String mrpModeEnumId, String pickedRuleId) throws Exception {
        return MrpRuleInForce.settle(delegator, mrpModeEnumId, FACILITY, null, pickedRuleId, null);
    }

    /** Change one setting row through the service the rule screen posts to. */
    private Map<String, Object> changeSetting(String seqId, Long sequenceNum, Timestamp effectiveFromDate)
            throws Exception {
        return getDispatcher().runSync("updateMrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_V",
                "mrpRuleSettingSeqId", seqId, "sequenceNum", sequenceNum, "effectiveFromDate", effectiveFromDate,
                "userLogin", getUserLogin()));
    }

    /**
     * Wait until the clock has moved past that moment. The Windows clock advances only every 15 ms or so, so a
     * change made in the same tick would end the old row at that very moment, and a read there would miss it.
     */
    private static void waitUntilAfter(Timestamp moment) throws InterruptedException {
        while (!UtilDateTime.nowTimestamp().after(moment)) {
            Thread.sleep(1);
        }
    }

    /** Whether, in the ladder in force at that moment, sales orders are served before production-run components. */
    private boolean salesOrdersFirstAsOf(Timestamp moment) {
        MrpDemandPriority ladder = MrpDemandPriority.forRule(delegator, "MRPRULE_V", moment);
        return ladder.rankOf(MrpConstrainedService.Demand.PRIORITY_SALES_ORDER)
                < ladder.rankOf(MrpConstrainedService.Demand.PRIORITY_PRODUCTION_RUN);
    }

    private List<GenericValue> ladderRowsFor(String demandType) throws Exception {
        return EntityQuery.use(delegator).from("MrpRuleSetting")
                .where("mrpRuleId", "MRPRULE_V", "settingValue", demandType).orderBy("mrpRuleSettingSeqId").queryList();
    }

    /**
     * Changing a setting ends the row in force and starts a new one, so a typo is corrected without cloning the
     * rule - and without rewriting what a plan already made under the old value used.
     */
    @Test
    @Order(12)
    public void testChangingASettingEndsTheOldRowAndStartsANewOne() throws Exception {
        String salesOrderRow = givenSalesOrdersAheadOfProduction();
        Timestamp before = UtilDateTime.nowTimestamp();
        waitUntilAfter(before);

        Map<String, Object> changed = changeSetting(salesOrderRow, 30L, null);

        assertFalse(ServiceUtil.isError(changed), ServiceUtil.getErrorMessage(changed));
        List<GenericValue> rows = ladderRowsFor("SALES_ORDER_SHIP");
        assertEquals(2, rows.size(), "the old value is kept as history, beside the new one");
        assertNotNull(rows.get(0).getTimestamp("thruDate"), "the old row is ended, not deleted");
        assertEquals(Long.valueOf(30L), rows.get(1).getLong("sequenceNum"));
        assertTrue(salesOrdersFirstAsOf(before), "a plan made before the change still reads the old order");
        assertFalse(salesOrdersFirstAsOf(UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 1)),
                "a plan made now reads the new one");
    }

    /**
     * A change may take effect later, so several rows can change together: a run before that moment still
     * plans under the old ladder, never a half-edited one.
     */
    @Test
    @Order(13)
    public void testAChangeCanTakeEffectLater() throws Exception {
        String salesOrderRow = givenSalesOrdersAheadOfProduction();
        Timestamp tomorrow = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 1);

        assertFalse(ServiceUtil.isError(changeSetting(salesOrderRow, 30L, tomorrow)));

        assertTrue(salesOrdersFirstAsOf(UtilDateTime.nowTimestamp()), "until then, the old order stands");
        assertFalse(salesOrdersFirstAsOf(UtilDateTime.addDaysToTimestamp(tomorrow, 1)), "from then, the new one");
    }

    /** A change cannot take effect in the past: that would rewrite what plans already made there used. */
    @Test
    @Order(14)
    public void testAChangeCannotTakeEffectInThePast() throws Exception {
        String salesOrderRow = givenSalesOrdersAheadOfProduction();

        Map<String, Object> result = changeSetting(salesOrderRow, 30L,
                UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), -1));

        assertTrue(ServiceUtil.isError(result));
        assertEquals(1, ladderRowsFor("SALES_ORDER_SHIP").size(), "nothing changed");
    }

    /** A row that has not yet taken effect is corrected in place: no plan can have used it. */
    @Test
    @Order(15)
    public void testASettingNotYetInForceIsCorrectedInPlace() throws Exception {
        String salesOrderRow = givenSalesOrdersAheadOfProduction();
        Timestamp tomorrow = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 1);
        assertFalse(ServiceUtil.isError(changeSetting(salesOrderRow, 30L, tomorrow)));
        String pendingRow = ladderRowsFor("SALES_ORDER_SHIP").get(1).getString("mrpRuleSettingSeqId");

        assertFalse(ServiceUtil.isError(changeSetting(pendingRow, 25L, null)));

        List<GenericValue> rows = ladderRowsFor("SALES_ORDER_SHIP");
        assertEquals(2, rows.size(), "corrected, not added to");
        assertEquals(Long.valueOf(25L), rows.get(1).getLong("sequenceNum"));
        assertEquals(tomorrow, rows.get(1).getTimestamp("fromDate"), "and still takes effect when it was going to");
    }

    /**
     * A change cannot take effect after the row it changes has ended: the new row would end before it started,
     * and the old one would be stretched past the end the planner gave it.
     */
    @Test
    @Order(16)
    public void testAChangeAfterTheRowEndsIsRefused() throws Exception {
        String salesOrderRow = givenSalesOrdersAheadOfProduction();
        Timestamp tomorrow = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 1);
        assertFalse(ServiceUtil.isError(getDispatcher().runSync("expireMrpRuleSetting", UtilMisc.toMap(
                "mrpRuleId", "MRPRULE_V", "mrpRuleSettingSeqId", salesOrderRow, "effectiveFromDate", tomorrow,
                "userLogin", getUserLogin()))));

        Map<String, Object> result = changeSetting(salesOrderRow, 30L, UtilDateTime.addDaysToTimestamp(tomorrow, 1));

        assertTrue(ServiceUtil.isError(result));
        List<GenericValue> rows = ladderRowsFor("SALES_ORDER_SHIP");
        assertEquals(1, rows.size(), "nothing added");
        assertEquals(tomorrow, rows.get(0).getTimestamp("thruDate"), "and the end kept");
    }

    /** Setting a flag again ends the previous value instead of deleting it. */
    @Test
    @Order(17)
    public void testSettingAFlagAgainEndsThePreviousValue() throws Exception {
        givenSalesOrdersAheadOfProduction();
        Map<String, Object> flag = UtilMisc.toMap("mrpRuleId", "MRPRULE_V", "settingEnumId", "MRS_DATED_DMD_FIRST",
                "settingValue", "Y", "userLogin", getUserLogin());
        assertFalse(ServiceUtil.isError(getDispatcher().runSync("createMrpRuleSetting", flag)));
        Timestamp whileY = UtilDateTime.nowTimestamp();
        waitUntilAfter(whileY);
        flag.put("settingValue", "N");

        assertFalse(ServiceUtil.isError(getDispatcher().runSync("createMrpRuleSetting", flag)));

        assertEquals(2, EntityQuery.use(delegator).from("MrpRuleSetting")
                .where("mrpRuleId", "MRPRULE_V", "settingEnumId", "MRS_DATED_DMD_FIRST").queryCount(),
                "both values are kept");
        assertTrue(MrpRuleInForce.flagIsSet(delegator, "MRPRULE_V", "MRS_DATED_DMD_FIRST", false, whileY));
        assertFalse(MrpRuleInForce.flagIsSet(delegator, "MRPRULE_V", "MRS_DATED_DMD_FIRST", true,
                UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 1)));
    }

    /**
     * Expiring a setting keeps its row as history, the engine stops reading it, and the demand type can then be
     * ranked again.
     */
    @Test
    @Order(18)
    public void testExpiringASettingKeepsItsHistory() throws Exception {
        String salesOrderRow = givenSalesOrdersAheadOfProduction();

        Map<String, Object> expired = getDispatcher().runSync("expireMrpRuleSetting", UtilMisc.toMap(
                "mrpRuleId", "MRPRULE_V", "mrpRuleSettingSeqId", salesOrderRow, "userLogin", getUserLogin()));

        assertFalse(ServiceUtil.isError(expired), ServiceUtil.getErrorMessage(expired));
        assertNotNull(ladderRowsFor("SALES_ORDER_SHIP").get(0).getTimestamp("thruDate"), "kept, with an end date");
        assertFalse(MrpDemandPriority.forRule(delegator, "MRPRULE_V",
                UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 1))
                .plans(MrpConstrainedService.Demand.PRIORITY_SALES_ORDER),
                "no longer ranked, so no longer planned");
        Map<String, Object> again = rankDemandType("SALES_ORDER_SHIP", 5L);
        assertFalse(ServiceUtil.isError(again),
                "an ended rank does not block ranking the type again: " + ServiceUtil.getErrorMessage(again));
    }

    /** Every requirement a constrained run proposes names the rule it was planned under. */
    @Test
    @Order(19)
    public void testARequirementRecordsTheRuleItWasPlannedUnder() throws Exception {
        givenADefaultAndAnotherRule();
        givenStockForOneOfTwoSalesOrders();

        Map<String, Object> run = runMrp(UtilMisc.toMap());

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        assertEquals("MRPRULE_OWN", uncoveredRequirement().getString("mrpRuleId"),
                "an approved requirement outlives its run header, so it carries the rule itself");
    }

    private Map<String, Object> deleteSetting(String seqId) throws Exception {
        return getDispatcher().runSync("deleteMrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_V",
                "mrpRuleSettingSeqId", seqId, "userLogin", getUserLogin()));
    }

    /** A setting of a rule no plan was made under can be deleted outright: nothing has read it. */
    @Test
    @Order(20)
    public void testASettingOfAnUnusedRuleCanBeDeleted() throws Exception {
        String salesOrderRow = givenSalesOrdersAheadOfProduction();

        Map<String, Object> deleted = deleteSetting(salesOrderRow);

        assertFalse(ServiceUtil.isError(deleted), ServiceUtil.getErrorMessage(deleted));
        assertTrue(ladderRowsFor("SALES_ORDER_SHIP").isEmpty(), "gone, not merely ended");
    }

    /**
     * Once a plan on record was made under a rule, its settings can only be expired, so the plan stays readable
     * against what it was made under - except a row not yet in force, which nothing can have read.
     */
    @Test
    @Order(21)
    public void testOnceAPlanIsOnRecordASettingCanOnlyBeExpired() throws Exception {
        String salesOrderRow = givenSalesOrdersAheadOfProduction();
        makeDefault("MRPRULE_V");
        Map<String, Object> run = runMrp(UtilMisc.toMap());
        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        assertEquals("MRPRULE_V", constrainedHeader().getString("mrpRuleId"));

        Map<String, Object> refused = deleteSetting(salesOrderRow);
        assertTrue(ServiceUtil.isError(refused));
        assertTrue(ServiceUtil.getErrorMessage(refused).contains("MRPRULE_V"), "the refusal names the rule");

        Map<String, Object> pending = getDispatcher().runSync("createMrpRuleSetting", UtilMisc.toMap(
                "mrpRuleId", "MRPRULE_V", "settingEnumId", "MRS_DMD_EVT_TYPE", "settingValue", "REQUIRED_MRP",
                "sequenceNum", 40L, "effectiveFromDate", UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 1),
                "userLogin", getUserLogin()));
        assertFalse(ServiceUtil.isError(deleteSetting((String) pending.get("mrpRuleSettingSeqId"))));
        assertFalse(ServiceUtil.isError(getDispatcher().runSync("expireMrpRuleSetting", UtilMisc.toMap(
                "mrpRuleId", "MRPRULE_V", "mrpRuleSettingSeqId", salesOrderRow, "userLogin", getUserLogin()))));
    }

    /**
     * A rule already some facility's default can still be corrected: its settings are dated, so there is nothing to
     * freeze.
     *
     * <p>The service is what enforces this, not the screen, so a job or a webtools call is held to the same
     * rules as the rule screen.</p>
     */
    @Test
    @Order(22)
    public void testASettingOfARuleInUseCanBeCorrected() throws Exception {
        String salesOrderRow = givenSalesOrdersAheadOfProduction();
        makeDefault("MRPRULE_V");

        Map<String, Object> changed = changeSetting(salesOrderRow, 30L, null);

        assertFalse(ServiceUtil.isError(changed), ServiceUtil.getErrorMessage(changed));
    }

    /** A Y/N setting rejects anything else. */
    @Test
    @Order(23)
    public void testAFlagSettingRejectsANonBooleanValue() throws Exception {
        removeFixture();
        delegator.create("MrpRule", UtilMisc.toMap("mrpRuleId", "MRPRULE_V", "ruleName", "v"));

        Map<String, Object> result = getDispatcher().runSync("createMrpRuleSetting", UtilMisc.toMap(
                "mrpRuleId", "MRPRULE_V", "settingEnumId", "MRS_DATED_DMD_FIRST",
                "settingValue", "MAYBE", "userLogin", getUserLogin()));

        assertTrue(ServiceUtil.isError(result));
    }

    /** Cloning copies the settings, and the copy is no facility's default until a planner makes it one. */
    @Test
    @Order(24)
    public void testCloningARuleCopiesItsSettingsButMakesItNoDefault() throws Exception {
        removeFixture();
        createRule("MRPRULE_SRC");
        makeDefault("MRPRULE_SRC");
        delegator.create("MrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_SRC",
                "mrpRuleSettingSeqId", "00001", "settingEnumId", "MRS_DMD_EVT_TYPE",
                "settingValue", "SALES_ORDER_SHIP", "sequenceNum", 10L));

        Map<String, Object> result = getDispatcher().runSync("cloneMrpRule", UtilMisc.toMap(
                "mrpRuleId", "MRPRULE_SRC", "newMrpRuleId", "MRPRULE_COPY",
                "userLogin", getUserLogin()));

        assertFalse(ServiceUtil.isError(result));
        assertEquals(1,
                EntityQuery.use(delegator).from("MrpRuleSetting")
                        .where("mrpRuleId", "MRPRULE_COPY").queryCount(),
                "the settings come with the copy");
        assertEquals("MRPRULE_SRC",
                defaultRuleFor("MRP_CONSTRAINED"),
                "making it a default is a separate, deliberate act");
    }

    /**
     * A rule that ranks only some demand types plans only those: demand of a type it leaves out is not planned,
     * and the run tells the planner, type by type, how much was left unplanned.
     *
     * <p>Ten in stock and two sales orders for ten each leave one order to a requirement when sales orders are
     * planned, as {@link #testAnUndatedSalesOrderIsServedAfterADatedOneByDefault} shows. Under a rule whose ladder
     * names only minimum stock neither order is planned: no requirement and no sales-order event. Reported rather
     * than only logged, so a type left out by mistake is not work missing from the plan with nobody told.</p>
     */
    @Test
    @Order(25)
    public void testADemandTypeTheLadderLeavesOutIsNotPlanned() throws Exception {
        removeFixture();
        createRule("MRPRULE_PARTIAL");
        makeDefault("MRPRULE_PARTIAL");
        delegator.create("MrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_PARTIAL",
                "mrpRuleSettingSeqId", "00001", "settingEnumId", "MRS_DMD_EVT_TYPE",
                "settingValue", "REQUIRED_MRP", "sequenceNum", 10L));
        givenStockForOneOfTwoSalesOrders();

        Map<String, Object> result = runMrp(UtilMisc.toMap());

        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
        assertEquals(0,
                EntityQuery.use(delegator).from("Requirement").where("facilityId", FACILITY, "productId", PRODUCT,
                        "mrpModeEnumId", "MRP_CONSTRAINED").queryCount(),
                "neither sales order is planned, so neither needs a requirement");
        assertEquals(0,
                EntityQuery.use(delegator).from("MrpEvent").where("facilityId", FACILITY, "productId", PRODUCT,
                        "mrpEventTypeId", "SALES_ORDER_SHIP").queryCount(),
                "and no sales-order demand is written to the plan");
        String messages = String.valueOf(result.get("msgResult"));
        assertTrue(messages.contains("demand type Sales Order (SALES_ORDER_SHIP), so that type is not planned at "
                        + FACILITY + ": 2 demand(s)"),
                "the run names the type the rule leaves out and how many demands it left unplanned: " + messages);
        assertTrue(messages.contains("demand type Sales Forecast (SALES_FORECAST)"),
                "and every other type it leaves out, even with nothing to leave unplanned: " + messages);
    }

    /** A run records the parameters and the rule it was given, so a plan can be read back against them. */
    @Test
    @Order(26)
    public void testARunRecordsItsParametersAndItsRule() throws Exception {
        removeFixture();
        Map<String, Object> run = getDispatcher().runSync("runMrp", UtilMisc.toMap(
                "facilityId", FACILITY, "mrpMode", "MRP_CONSTRAINED", "userLogin", getUserLogin()));
        assertFalse(ServiceUtil.isError(run));

        GenericValue header = EntityQuery.use(delegator).from("MrpRun")
                .where("facilityId", FACILITY, "mrpModeEnumId", "MRP_CONSTRAINED")
                .orderBy("-startDatetime").queryFirst();
        assertNotNull(header, "a constrained run must leave a header");
        assertNotNull(header.get("planningHorizonDays"), "recording the horizon it was given");
        assertNotNull(header.get("startDatetime"), "and the moment every date was measured against");
        assertNotNull(header.get("endDatetime"), "a finished run is stamped as finished");
        assertTrue(UtilValidate.isNotEmpty(header.getString("mrpId")),
                "the header carries the run id that joins it to the run's events");
        // Whatever events the run wrote belong to THIS header. Vacuously true on a facility that stocks
        // nothing, and the real check on one that does.
        assertEquals(0,
                EntityQuery.use(delegator).from("MrpEvent")
                        .where(EntityCondition.makeCondition(
                                EntityCondition.makeCondition("facilityId", FACILITY),
                                EntityOperator.AND,
                                EntityCondition.makeCondition("mrpId", EntityOperator.NOT_EQUAL,
                                        header.getString("mrpId")))).queryCount(),
                "every event of this run must carry the header's id");
    }

    /**
     * A rule restating the engine's own defaults produces exactly the plan no rule produces.
     *
     * <p>The load-bearing assertion of the whole feature: the rule model is a way to express the engine's
     * behaviour, so expressing the behaviour it already has must change nothing. If this fails, the rule
     * layer has altered something it was designed not to touch.</p>
     *
     * <p>How strong it is depends on the database it runs against. Here the fixture facility stocks nothing,
     * so both plans are empty and what is proved is that the rule path errors nowhere and produces the same
     * rows. Run against a database carrying the manufacturing demo it compares two real plans, which is the
     * form worth trusting.</p>
     */
    @Test
    @Order(27)
    public void testARuleRestatingTheDefaultsProducesTheSamePlan() throws Exception {
        removeFixture();
        String withoutRule = planSignature();

        createRule("MRPRULE_DEFAULTS");
        makeDefault("MRPRULE_DEFAULTS");
        // Every type the engine plans, at its own class: a ladder that leaves a type out does not plan it.
        String[] ladder = {"SALES_ORDER_SHIP", "MANUF_ORDER_REQ", "INTERNAL_REQ_REQ", "INV_XFER_REQ",
                "TRANSFER_REQ_REQ", "REQUIRED_MRP", "SALES_FORECAST"};
        long[] ranks = {10L, 20L, 30L, 40L, 50L, 60L, 70L};
        for (int i = 0; i < ladder.length; i++) {
            delegator.create("MrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_DEFAULTS",
                    "mrpRuleSettingSeqId", String.format("%05d", i + 1),
                    "settingEnumId", "MRS_DMD_EVT_TYPE", "settingValue", ladder[i],
                    "sequenceNum", ranks[i]));
        }
        delegator.create("MrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_DEFAULTS",
                "mrpRuleSettingSeqId", "00008", "settingEnumId", "MRS_DATED_DMD_FIRST",
                "settingValue", "Y"));
        delegator.create("MrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_DEFAULTS",
                "mrpRuleSettingSeqId", "00009", "settingEnumId", "MRS_IDL_CAP_USE_ENUM",
                "settingValue", "MRP_CAPC_FULL"));

        assertEquals("MRPRULE_DEFAULTS", defaultRuleFor("MRP_CONSTRAINED"));
        assertEquals(withoutRule, planSignature(),
                "a rule stating the defaults must plan exactly as no rule does");
    }

    /** Every proposed requirement this facility carries, as one comparable string. */
    private String planSignature() throws Exception {
        Map<String, Object> run = getDispatcher().runSync("runMrp", UtilMisc.toMap(
                "facilityId", FACILITY, "mrpMode", "MRP_CONSTRAINED", "userLogin", getUserLogin()));
        assertFalse(ServiceUtil.isError(run),
                "the run itself must succeed: " + ServiceUtil.getErrorMessage(run));
        StringBuilder signature = new StringBuilder();
        for (GenericValue requirement : EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", FACILITY, "mrpModeEnumId", "MRP_CONSTRAINED")
                .orderBy("productId", "requiredByDate", "quantity").queryList()) {
            GenericValue peg = pegOf(requirement);
            signature.append(requirement.getString("productId")).append('|')
                    .append(requirement.getBigDecimal("quantity")).append('|')
                    .append(requirement.getTimestamp("requiredByDate")).append('|')
                    .append(peg == null ? null : peg.getString("isLate")).append('|')
                    .append(peg == null ? null : peg.getString("isShort")).append('|')
                    .append(peg == null ? null : peg.getBigDecimal("unmetQuantity")).append('\n');
        }
        return signature.toString();
    }

    /** Re-running a mode replaces its header rather than accumulating one per run. */
    @Test
    @Order(28)
    public void testReRunningAModeReplacesItsHeader() throws Exception {
        removeFixture();
        getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityId", FACILITY,
                "mrpMode", "MRP_CONSTRAINED", "userLogin", getUserLogin()));
        getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityId", FACILITY,
                "mrpMode", "MRP_CONSTRAINED", "userLogin", getUserLogin()));

        assertEquals(1,
                EntityQuery.use(delegator).from("MrpRun")
                        .where("facilityId", FACILITY, "mrpModeEnumId", "MRP_CONSTRAINED").queryCount(),
                "one header per facility per mode");
    }

    /** Picking nothing gives the facility's default rule, recorded as not overridden. */
    @Test
    @Order(29)
    public void testSettlingNothingGivesTheDefault() throws Exception {
        givenADefaultAndAnotherRule();

        MrpRuleInForce.SettledRule rule = settled("MRP_CONSTRAINED", null);

        assertEquals("MRPRULE_OWN", rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.FACILITY_DEFAULT, rule.getSource());
        assertEquals("N", rule.overriddenIndicator(), "not overridden");
    }

    /** Any rule may be picked for any facility; picking one other than its default records that it was picked. */
    @Test
    @Order(30)
    public void testSettlingAnotherRuleMarksItOverridden() throws Exception {
        givenADefaultAndAnotherRule();

        MrpRuleInForce.SettledRule rule = settled("MRP_CONSTRAINED", "MRPRULE_OTHER");

        assertEquals("MRPRULE_OTHER", rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.PICKED, rule.getSource());
        assertEquals("Y", rule.overriddenIndicator());
    }

    /**
     * Settling the same request twice gives the same answer, and picking the default is no override.
     *
     * <p>{@code executeMrp} settles before it chooses an engine and {@code executeConstrainedMrp} settles the same
     * request again; this is the property that stops the two disagreeing about a run's rule. Run MRP preselects the
     * facility's default, so a run started there without a change picks it.</p>
     */
    @Test
    @Order(31)
    public void testSettlingIsIdempotent() throws Exception {
        givenADefaultAndAnotherRule();

        MrpRuleInForce.SettledRule byDefault = settled("MRP_CONSTRAINED", null);
        MrpRuleInForce.SettledRule defaultPicked = settled("MRP_CONSTRAINED", byDefault.getMrpRuleId());
        assertEquals(byDefault.getMrpRuleId(), defaultPicked.getMrpRuleId());
        assertEquals("N",
                defaultPicked.overriddenIndicator(),
                "picking the default must not turn it into an override");

        assertEquals("Y", settled("MRP_CONSTRAINED", "MRPRULE_OTHER").overriddenIndicator());
        assertEquals("Y", settled("MRP_CONSTRAINED", "MRPRULE_OTHER").overriddenIndicator());
    }

    /** A picked rule that does not exist is refused, never quietly replaced by the default. */
    @Test
    @Order(32)
    public void testAnUnknownRuleIsRefused() throws Exception {
        givenADefaultAndAnotherRule();

        assertNull(settled("MRP_CONSTRAINED", "MRPRULE_NO_SUCH"));
    }

    /** With nothing picked and no default there is no rule to use, and nothing to have overridden. */
    @Test
    @Order(33)
    public void testWithNoDefaultSettlingGivesNoRule() throws Exception {
        removeFixture();
        createRule("MRPRULE_OTHER");

        MrpRuleInForce.SettledRule rule = settled("MRP_CONSTRAINED", null);

        assertNull(rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.NONE, rule.getSource());
        assertNull(rule.overriddenIndicator(), "no rule and a rule nobody overrode are different facts");
    }

    /**
     * A mode whose engine reads no setting takes no rule: picking none is fine and ignores the facility's default,
     * picking one is refused.
     */
    @Test
    @Order(34)
    public void testAModeThatTakesNoRulesRefusesARule() throws Exception {
        givenADefaultAndAnotherRule();

        assertNull(settled("MRP_UNCONSTRAINED", "MRPRULE_OTHER"));
        assertNull(settled("MRP_UNCONSTRAINED", null).getMrpRuleId());
    }

    /** Run constrained MRP for the fixture facility by calling the engine's own service directly. */
    private Map<String, Object> runConstrainedDirectly(Map<String, Object> extra) throws Exception {
        Map<String, Object> context = UtilMisc.toMap("facilityId", FACILITY, "userLogin", getUserLogin());
        context.putAll(extra);
        return getDispatcher().runSync("executeConstrainedMrp", context);
    }

    /** The header of the fixture facility's current constrained plan, or null when it has none. */
    private GenericValue constrainedHeader() throws Exception {
        return EntityQuery.use(delegator).from("MrpRun")
                .where("facilityId", FACILITY, "mrpModeEnumId", "MRP_CONSTRAINED").queryFirst();
    }

    /**
     * The header records the name and year offset the run was given.
     *
     * <p>Revision 1 read both but never declared them on the service, and the service engine drops undeclared
     * parameters silently, so both were always null. Nothing asserted them, which is how that shipped.</p>
     */
    @Test
    @Order(35)
    public void testTheHeaderRecordsTheNameAndOffsetTheRunWasGiven() throws Exception {
        removeFixture();

        Map<String, Object> run = runConstrainedDirectly(UtilMisc.toMap("mrpName", "MRPRULE named run",
                "defaultYearsOffset", 2));

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        GenericValue header = constrainedHeader();
        assertEquals("MRPRULE named run", header.getString("mrpName"));
        assertEquals(Long.valueOf(2L), header.getLong("defaultYrsOffset"));
    }

    /** With no rule picked, the run uses the facility's default, records that nobody overrode it, and says so. */
    @Test
    @Order(36)
    public void testADirectRunUsesTheDefaultAndSaysSo() throws Exception {
        givenADefaultAndAnotherRule();

        Map<String, Object> run = runConstrainedDirectly(UtilMisc.toMap());

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        assertEquals("MRPRULE_OWN", constrainedHeader().getString("mrpRuleId"));
        assertEquals("N", constrainedHeader().getString("isRuleOverridden"));
        String messages = String.valueOf(run.get("msgResult"));
        assertTrue(messages.contains(FACILITY + ": planned under planning rule MRPRULE_OWN, the facility's default rule"),
                "the run names the rule and where it came from: " + messages);
    }

    /** A picked rule governs the run, and the header and the run's message say it was picked. */
    @Test
    @Order(37)
    public void testADirectRunWithAChosenRuleRecordsTheOverride() throws Exception {
        givenADefaultAndAnotherRule();

        Map<String, Object> run = runConstrainedDirectly(UtilMisc.toMap("mrpRuleId", "MRPRULE_OTHER"));

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        assertEquals("MRPRULE_OTHER", constrainedHeader().getString("mrpRuleId"));
        assertEquals("Y", constrainedHeader().getString("isRuleOverridden"));
        assertTrue(String.valueOf(run.get("msgResult")).contains("MRPRULE_OTHER, picked for this run"));
    }

    /** A picked rule that does not exist is refused, and the plan of record from the previous run survives. */
    @Test
    @Order(38)
    public void testAnUnknownRuleIsRefusedAndThePreviousPlanKept() throws Exception {
        givenADefaultAndAnotherRule();
        assertFalse(ServiceUtil.isError(runConstrainedDirectly(UtilMisc.toMap())));
        String previous = constrainedHeader().getString("mrpId");

        Map<String, Object> refused = runConstrainedDirectly(UtilMisc.toMap("mrpRuleId", "MRPRULE_NO_SUCH"));

        assertTrue(ServiceUtil.isError(refused));
        // Naming the rule shows the run was refused by the rule check, not by some other failure along the way.
        assertTrue(ServiceUtil.getErrorMessage(refused).contains("MRPRULE_NO_SUCH"));
        assertEquals(previous,
                constrainedHeader().getString("mrpId"),
                "the refused run must not have replaced the plan of record");
    }

    /**
     * With nothing picked and no default the run plans on the engine's defaults, the header records no rule at all,
     * and the run says so.
     */
    @Test
    @Order(39)
    public void testWithNoDefaultTheHeaderRecordsNoRule() throws Exception {
        removeFixture();

        Map<String, Object> run = runConstrainedDirectly(UtilMisc.toMap());

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        assertNull(constrainedHeader().getString("mrpRuleId"));
        assertNull(constrainedHeader().getString("isRuleOverridden"));
        assertTrue(String.valueOf(run.get("msgResult")).contains(FACILITY + ": planned under no planning rule"));
    }

    /** Run constrained MRP for the fixture facility through the service the Run MRP screen posts to. */
    private Map<String, Object> runMrp(Map<String, Object> extra) throws Exception {
        Map<String, Object> context = UtilMisc.toMap("facilityId", FACILITY, "mrpMode", "MRP_CONSTRAINED",
                "userLogin", getUserLogin());
        context.putAll(extra);
        return getDispatcher().runSync("runMrp", context);
    }

    /**
     * Every parameter the Run MRP screen sends reaches the plan's header.
     *
     * <p>The screen posts straight to this service, so its fields are these attributes, and a scheduled job
     * sending the same attributes runs the same plan. This is that parity, asserted.</p>
     */
    @Test
    @Order(40)
    public void testEveryParameterTheScreenSendsReachesTheHeader() throws Exception {
        removeFixture();

        Map<String, Object> run = runMrp(UtilMisc.toMap("mrpName", "MRPRULE screen run",
                "defaultYearsOffset", 2, "planningHorizonDays", 30));

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        GenericValue header = constrainedHeader();
        assertEquals("MRPRULE screen run", header.getString("mrpName"));
        assertEquals(Long.valueOf(2L), header.getLong("defaultYrsOffset"));
        assertEquals(Long.valueOf(30L), header.getLong("planningHorizonDays"));
    }

    /** A rule picked on Run MRP survives the hand-off to the constrained engine. */
    @Test
    @Order(41)
    public void testAChosenRuleSurvivesTheHandOffToTheEngine() throws Exception {
        givenADefaultAndAnotherRule();

        Map<String, Object> run = runMrp(UtilMisc.toMap("mrpRuleId", "MRPRULE_OTHER"));

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        assertEquals("MRPRULE_OTHER",
                constrainedHeader().getString("mrpRuleId"),
                "a dropped parameter would silently turn the pick into the default");
        assertEquals("Y", constrainedHeader().getString("isRuleOverridden"));
    }

    /** Run MRP preselects the facility's default: a run submitted with it unchanged records no override. */
    @Test
    @Order(42)
    public void testRunningWithThePreselectedDefaultIsNoOverride() throws Exception {
        givenADefaultAndAnotherRule();

        Map<String, Object> run = runMrp(UtilMisc.toMap("mrpRuleId", "MRPRULE_OWN"));

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        assertEquals("MRPRULE_OWN", constrainedHeader().getString("mrpRuleId"));
        assertEquals("N", constrainedHeader().getString("isRuleOverridden"));
    }

    /** A rule cannot be picked for an unconstrained run, whose engine reads no setting. */
    @Test
    @Order(43)
    public void testARuleCannotBeChosenForAnUnconstrainedRun() throws Exception {
        givenADefaultAndAnotherRule();

        Map<String, Object> run = runMrp(UtilMisc.toMap("mrpMode", "MRP_UNCONSTRAINED",
                "mrpRuleId", "MRPRULE_OTHER"));

        assertTrue(ServiceUtil.isError(run));
        assertTrue(ServiceUtil.getErrorMessage(run).contains("MRP_UNCONSTRAINED"), "the refusal must name the mode");
    }

    /** A picked rule that does not exist is refused by the service the screen posts to. */
    @Test
    @Order(44)
    public void testAnUnknownRuleIsRefusedByExecuteMrp() throws Exception {
        givenADefaultAndAnotherRule();

        Map<String, Object> run = runMrp(UtilMisc.toMap("mrpRuleId", "MRPRULE_NO_SUCH"));

        assertTrue(ServiceUtil.isError(run));
        assertTrue(ServiceUtil.getErrorMessage(run).contains("MRPRULE_NO_SUCH"), "the refusal must name the rule");
        assertNull(constrainedHeader(), "no plan may have been made under the default instead");
    }

    /**
     * Ten units in stock and two approved sales orders for ten each, one dated five days out and one with no date.
     *
     * <p>Only one order can be served from stock, so which one the plan leaves uncovered shows which it served
     * first - the one thing a dated/undated ordering setting decides. Built off the runner's journal so every row
     * is removed for good; the sales orders would otherwise surface in a planner's order lists.</p>
     *
     * @return the dated order's ship-by date
     */
    private Timestamp givenStockForOneOfTwoSalesOrders() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp datedDue = UtilDateTime.addDaysToTimestamp(now, 5);
        untracked().create("Product", UtilMisc.toMap("productId", PRODUCT, "productTypeId", "FINISHED_GOOD",
                "internalName", "MRP rule test widget", "isVirtual", "N", "isVariant", "N"));
        untracked().create("ProductFacility", UtilMisc.toMap("productId", PRODUCT, "facilityId", FACILITY));
        untracked().create("InventoryItem", UtilMisc.toMap("inventoryItemId", INVENTORY, "productId", PRODUCT,
                "facilityId", FACILITY, "inventoryItemTypeId", "NON_SERIAL_INV_ITEM",
                "quantityOnHandTotal", BigDecimal.TEN, "availableToPromiseTotal", BigDecimal.TEN));
        salesOrder("MRPRULE_SO_DATED", datedDue, now);
        salesOrder("MRPRULE_SO_UNDATED", null, now);
        return datedDue;
    }

    /** One approved sales-order line for ten of the fixture product, shipping from the fixture facility. */
    private void salesOrder(String orderId, Timestamp shipByDate, Timestamp now) throws Exception {
        untracked().create("OrderHeader", UtilMisc.toMap("orderId", orderId, "orderTypeId", "SALES_ORDER",
                "statusId", "ORDER_APPROVED", "orderDate", now, "entryDate", now));
        untracked().create("OrderItemShipGroup", UtilMisc.toMap("orderId", orderId, "shipGroupSeqId", "00001",
                "facilityId", FACILITY, "shipByDate", shipByDate));
        untracked().create("OrderItem", UtilMisc.toMap("orderId", orderId, "orderItemSeqId", "00001",
                "orderItemTypeId", "PRODUCT_ORDER_ITEM", "productId", PRODUCT, "quantity", BigDecimal.TEN,
                "unitPrice", BigDecimal.ONE, "statusId", "ITEM_APPROVED"));
        untracked().create("OrderItemShipGroupAssoc", UtilMisc.toMap("orderId", orderId,
                "orderItemSeqId", "00001", "shipGroupSeqId", "00001", "quantity", BigDecimal.TEN));
    }

    /** Remove the sales-order fixture, children first, including the rows the inventory ECAs write. */
    private void removeSalesOrderFixture() throws Exception {
        EntityCondition orderLike = EntityCondition.makeCondition("orderId", EntityOperator.LIKE,
                FIXTURE_PREFIX + "%");
        untracked().removeByCondition("OrderItemShipGroupAssoc", orderLike);
        untracked().removeByCondition("OrderItem", orderLike);
        untracked().removeByCondition("OrderItemShipGroup", orderLike);
        untracked().removeByCondition("OrderHeader", orderLike);
        for (String child : UtilMisc.toList("InventoryItemVariance", "InventoryItemDetail", "InventoryItemStatus",
                "InventoryItem")) {
            untracked().removeByAnd(child, UtilMisc.toMap("inventoryItemId", INVENTORY));
        }
        untracked().removeByAnd("ProductFacility", UtilMisc.toMap("productId", PRODUCT));
        // Creating a product indexes its keywords through an entity ECA, and that row blocks the product's delete.
        untracked().removeByAnd("ProductKeyword", UtilMisc.toMap("productId", PRODUCT));
        untracked().removeByAnd("Product", UtilMisc.toMap("productId", PRODUCT));
    }

    /**
     * The pegging of a requirement this test's run proposed: how the demand it was planned for fared at its level,
     * which the requirement itself no longer carries. Null when it has none.
     */
    private GenericValue pegOf(GenericValue requirement) throws Exception {
        return EntityQuery.use(delegator).from("RequirementPegging")
                .where("requirementId", requirement.getString("requirementId")).orderBy("peggingSeqId").queryFirst();
    }

    /** The one requirement the plan raised for the fixture product: the demand stock could not cover. */
    private GenericValue uncoveredRequirement() throws Exception {
        List<GenericValue> requirements = EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", FACILITY, "productId", PRODUCT, "mrpModeEnumId", "MRP_CONSTRAINED").queryList();
        assertEquals(1,
                requirements.size(),
                "stock covers exactly one of the two orders, so exactly one needs a requirement");
        return requirements.get(0);
    }

    /**
     * An undated sales order is served after a dated one in its class by default, through the real collector.
     *
     * <p>Revision 1 made this setting live in the sort, but every collector gave an undated demand the run's own
     * moment instead, so nothing reaching the sort was ever undated and the setting changed nothing. Its tests
     * built undated demands by hand and never saw that. This one goes through the sales-order collector.</p>
     */
    @Test
    @Order(45)
    public void testAnUndatedSalesOrderIsServedAfterADatedOneByDefault() throws Exception {
        removeFixture();
        Timestamp datedDue = givenStockForOneOfTwoSalesOrders();
        Timestamp midpoint = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 2);

        Map<String, Object> run = runMrp(UtilMisc.toMap());

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        // The uncovered demand's requirement is measured against that demand's date. The undated order is still
        // planned against the run's moment, so its requirement reads "now", well before the dated order's due.
        assertTrue(pegOf(uncoveredRequirement()).getTimestamp("idealRequiredByDate").before(midpoint),
                "the dated order must take the stock, leaving the undated one to a requirement dated now");
        assertTrue(datedDue.after(midpoint));
    }

    /** With the setting at N, the undated sales order is served first and the dated one is left uncovered. */
    @Test
    @Order(46)
    public void testUndatedFirstServesTheUndatedSalesOrderFirst() throws Exception {
        removeFixture();
        createRule("MRPRULE_UNDATED");
        makeDefault("MRPRULE_UNDATED");
        delegator.create("MrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_UNDATED",
                "mrpRuleSettingSeqId", "00001", "settingEnumId", "MRS_DATED_DMD_FIRST", "settingValue", "N"));
        givenStockForOneOfTwoSalesOrders();
        Timestamp midpoint = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 2);

        Map<String, Object> run = runMrp(UtilMisc.toMap());

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        assertTrue(pegOf(uncoveredRequirement()).getTimestamp("idealRequiredByDate").after(midpoint),
                "the undated order must take the stock, leaving the dated one to a requirement five days out");
    }

    /**
     * A dated demand due after the planning horizon is left to a later run.
     *
     * <p>Inside the window it could only be made early or reported short, and neither is what the horizon was set
     * for. With no stock, an order due in three days and one due in forty, and a ten-day horizon, only the first
     * is planned.</p>
     */
    @Test
    @Order(47)
    public void testADemandDueAfterTheHorizonIsLeftForALaterRun() throws Exception {
        removeFixture();
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp horizonEnd = UtilDateTime.addDaysToTimestamp(now, 10);
        untracked().create("Product", UtilMisc.toMap("productId", PRODUCT, "productTypeId", "FINISHED_GOOD",
                "internalName", "MRP rule test widget", "isVirtual", "N", "isVariant", "N"));
        untracked().create("ProductFacility", UtilMisc.toMap("productId", PRODUCT, "facilityId", FACILITY));
        salesOrder("MRPRULE_SO_SOON", UtilDateTime.addDaysToTimestamp(now, 3), now);
        salesOrder("MRPRULE_SO_LATER", UtilDateTime.addDaysToTimestamp(now, 40), now);

        Map<String, Object> run = runMrp(UtilMisc.toMap("planningHorizonDays", 10));

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        List<GenericValue> requirements = EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", FACILITY, "productId", PRODUCT, "mrpModeEnumId", "MRP_CONSTRAINED").queryList();
        assertEquals(1, requirements.size(), "only the order inside the horizon is planned");
        assertTrue(pegOf(requirements.get(0)).getTimestamp("idealRequiredByDate").before(horizonEnd),
                "and it is the order due in three days");
    }

    /**
     * Undated demand is never left out by the horizon, and the rule still decides where it stands.
     *
     * <p>An undated demand has no due date to compare with the horizon, so it is planned whatever the horizon, and
     * the rule's dated-first setting orders it against the dated demand exactly as before.</p>
     */
    @Test
    @Order(48)
    public void testUndatedDemandIsPlannedAndOrderedByTheRuleWhateverTheHorizon() throws Exception {
        removeFixture();
        createRule("MRPRULE_UNDATED");
        makeDefault("MRPRULE_UNDATED");
        delegator.create("MrpRuleSetting", UtilMisc.toMap("mrpRuleId", "MRPRULE_UNDATED",
                "mrpRuleSettingSeqId", "00001", "settingEnumId", "MRS_DATED_DMD_FIRST", "settingValue", "N"));
        givenStockForOneOfTwoSalesOrders();
        Timestamp midpoint = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 2);

        Map<String, Object> run = runMrp(UtilMisc.toMap("planningHorizonDays", 10));

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        assertTrue(pegOf(uncoveredRequirement()).getTimestamp("idealRequiredByDate").after(midpoint),
                "the undated order must still take the stock, leaving the dated one to a requirement");
    }

    /**
     * Every requirement a run creates already carries its first status when the run returns.
     *
     * <p>The status was written by an asynchronous job, in a transaction of its own, so it could land at any moment
     * after the requirement - including between a later run's wipe clearing the requirement's statuses and deleting
     * the requirement itself. That delete then failed on the status's foreign key and took the whole run down, a run
     * started seconds after another failing at random. Written in the requirement's own transaction, it is there by
     * the time anything can delete the requirement.</p>
     */
    @Test
    @Order(49)
    public void testEveryRequirementCarriesItsStatusWhenTheRunReturns() throws Exception {
        removeFixture();
        givenStockForOneOfTwoSalesOrders();

        Map<String, Object> run = runMrp(UtilMisc.toMap());

        assertFalse(ServiceUtil.isError(run), ServiceUtil.getErrorMessage(run));
        List<GenericValue> requirements = EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", FACILITY, "mrpModeEnumId", "MRP_CONSTRAINED").queryList();
        assertFalse(requirements.isEmpty(), "the run must have created a requirement to check");
        for (GenericValue requirement : requirements) {
            assertTrue(EntityQuery.use(delegator).from("RequirementStatus")
                            .where("requirementId", requirement.getString("requirementId")).queryCount() > 0,
                    "requirement " + requirement.getString("requirementId") + " has no status yet");
        }
    }

    /**
     * The first status of a requirement is written in line with its creation, never by a background job.
     *
     * <p>The race above depends on timing, so a run can pass with the status written late; what closes it is how the
     * status is written. The plugin writes its requirements through createMrpRequirement, which writes the first
     * status in the caller's transaction: it is there before that transaction even commits, so nothing can delete
     * the requirement first. Nothing of this check is kept: its transaction is rolled back.</p>
     */
    @Test
    @Order(50)
    public void testTheFirstStatusIsWrittenInLineNotByABackgroundJob() throws Exception {
        boolean began = TransactionUtil.begin();
        try {
            Map<String, Object> created = getDispatcher().runSync("createMrpRequirement", UtilMisc.toMap(
                    "requirementTypeId", "INTERNAL_REQUIREMENT", "facilityId", FACILITY, "statusId", "REQ_PROPOSED",
                    "userLogin", getUserLogin()));
            assertFalse(ServiceUtil.isError(created), ServiceUtil.getErrorMessage(created));
            assertEquals(1L,
                    EntityQuery.use(delegator).from("RequirementStatus")
                            .where("requirementId", created.get("requirementId"), "statusId", "REQ_PROPOSED")
                            .queryCount(),
                    "the first status is there before the requirement's transaction commits");
        } finally {
            TransactionUtil.rollback(began, "Nothing of the in-line status check is kept", null);
        }
    }

    /**
     * A run given both a facility and a facility group is refused.
     *
     * <p>Before, the facility was used and the group silently ignored. Scheduled jobs never see the screen that
     * keeps the two apart, so the service must refuse the pair itself.</p>
     */
    @Test
    @Order(51)
    public void testAFacilityAndAFacilityGroupTogetherAreRefused() throws Exception {
        removeFixture();
        ensureGroup(GROUP_ONE);

        Map<String, Object> run = runMrp(UtilMisc.toMap("facilityGroupId", GROUP_ONE));

        assertTrue(ServiceUtil.isError(run));
        assertTrue(ServiceUtil.getErrorMessage(run).contains(GROUP_ONE), "the refusal must name the group");
    }

    /** MRPRULE_OWN, the fixture facility's default rule, and MRPRULE_OTHER, which is no facility's default. */
    private void givenADefaultAndAnotherRule() throws Exception {
        removeFixture();
        createRule("MRPRULE_OWN");
        makeDefault("MRPRULE_OWN");
        createRule("MRPRULE_OTHER");
    }
}
