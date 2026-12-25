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
package org.apache.ofbiz.masterplanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.apache.ofbiz.base.util.UtilMisc;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for which settings the engine planning in a mode reads, and for which rule a run plans under.
 *
 * <p>Pure JUnit: the capability is a fact about the engine, held in code, and settling is handed the facility's
 * default rather than reading it, so neither needs a database.</p>
 */
public class MrpRuleInForceTests {

    private static final String UNKNOWN_MODE = "MRP_NOT_A_MODE";
    /** The facility group a run is for, in the group-run cases. */
    private static final String RUN_GROUP = "RUN_GROUP";

    /** The constrained engine reads every setting it knows, and a rule may carry only those. */
    @Test
    public void constrainedRunsReadEverySettingTheEngineKnows() {
        assertEquals(MrpRuleInForce.knownSettings(), MrpRuleInForce.settingsReadIn(MrpServices.MODE_CONSTRAINED));
    }

    /** OFBIZ-13832: requirement aggregation is a setting the engine reads, so a rule can carry it. */
    @Test
    public void constrainedRunsReadRequirementAggregation() {
        assertTrue(MrpRuleInForce.settingsReadIn(MrpServices.MODE_CONSTRAINED)
                .contains(MrpRuleInForce.SETTING_REQUIREMENT_AGGREGATION));
        assertEquals("MRS_REQ_AGGR_ENUM", MrpRuleInForce.SETTING_REQUIREMENT_AGGREGATION);
    }

    /** Splitting a task among its resources is a setting the Constrained run reads, so a rule can carry it. */
    @Test
    public void constrainedRunsReadSplittingAmongAlternates() {
        assertEquals("MRS_SPLIT_ALT_RES", MrpRuleInForce.SETTING_SPLIT_ALT_RES);
        assertTrue(MrpRuleInForce.settingsReadIn(MrpServices.MODE_CONSTRAINED)
                .contains(MrpRuleInForce.SETTING_SPLIT_ALT_RES));
    }

    /** Planning time fences: honouring them is a setting the engine reads, so a rule can carry it. */
    @Test
    public void constrainedRunsReadHonourPlanningTimeFences() {
        assertTrue(MrpRuleInForce.settingsReadIn(MrpServices.MODE_CONSTRAINED)
                .contains(MrpRuleInForce.SETTING_HONOR_PLAN_FENCE));
        assertEquals("MRS_HONOR_PLAN_FENCE", MrpRuleInForce.SETTING_HONOR_PLAN_FENCE);
        assertFalse(MrpRuleInForce.settingsReadIn(MrpServices.MODE_UNCONSTRAINED)
                        .contains(MrpRuleInForce.SETTING_HONOR_PLAN_FENCE),
                "the Unconstrained mode reads no rule, so never a fence");
    }

    /** Transfer's three settings are read by the Constrained mode, so a rule carrying them can be saved. */
    @Test
    public void constrainedRunsReadTheTransferSettings() {
        Set<String> read = MrpRuleInForce.settingsReadIn(MrpServices.MODE_CONSTRAINED);
        assertTrue(read.contains(MrpRuleInForce.SETTING_GENERATE_TRANSFERS));
        assertTrue(read.contains(MrpRuleInForce.SETTING_TRANSFER_KEEPS_MINIMUM));
        assertTrue(read.contains(MrpRuleInForce.SETTING_TRANSFER_RESIDUAL));
        assertEquals("MRS_GEN_XFER_REQ", MrpRuleInForce.SETTING_GENERATE_TRANSFERS);
        assertEquals("MRS_XFER_KEEP_MINSTK", MrpRuleInForce.SETTING_TRANSFER_KEEPS_MINIMUM);
        assertEquals("MRS_XFER_RESID_ENUM", MrpRuleInForce.SETTING_TRANSFER_RESIDUAL);
    }

    /**
     * The three substitution settings are read by the Constrained engine and by no other (OFBIZ-13794), so a rule
     * used in another mode cannot carry them, and every one of them fits an id field.
     */
    @Test
    public void theSubstitutionSettingsAreReadInTheConstrainedModeOnly() {
        for (String setting : List.of(MrpRuleInForce.SETTING_ALLOW_SUBSTITUTES,
                MrpRuleInForce.SETTING_SUBSTITUTE_KEEPS_MINIMUM, MrpRuleInForce.SETTING_SUBSTITUTE_WHOLE_ONLY)) {
            assertTrue(MrpRuleInForce.settingsReadIn(MrpServices.MODE_CONSTRAINED).contains(setting), setting);
            assertFalse(MrpRuleInForce.settingsReadIn(MrpServices.MODE_UNCONSTRAINED).contains(setting), setting);
            assertTrue(setting.length() <= 20, setting + " fits an id field");
        }
    }

    /** The withdrawn MRS_XFER_BEFORE_BUY is not read, and not seeded, so a rule cannot carry it (TCASE-65). */
    @Test
    public void theWithdrawnBeforeBuySettingIsNotRead() {
        assertFalse(MrpRuleInForce.settingsReadIn(MrpServices.MODE_CONSTRAINED).contains("MRS_XFER_BEFORE_BUY"));
    }

    /** The classic engine reads no setting today, so an unconstrained run takes no rule. */
    @Test
    public void unconstrainedRunsReadNoSetting() {
        assertTrue(MrpRuleInForce.settingsReadIn(MrpServices.MODE_UNCONSTRAINED).isEmpty());
    }

    /** A mode that is missing or not recognised reads nothing, rather than borrowing another mode's settings. */
    @Test
    public void aMissingOrUnknownModeReadsNoSetting() {
        assertTrue(MrpRuleInForce.settingsReadIn(null).isEmpty());
        assertTrue(MrpRuleInForce.settingsReadIn(UNKNOWN_MODE).isEmpty());
    }

    /**
     * Taking rules is exactly reading a setting, for every mode.
     *
     * <p>This is what makes opening a second mode a registration: every gate asks {@code modeTakesRules}, and
     * this pins that it can never disagree with {@code settingsReadIn}.</p>
     */
    @Test
    public void aModeTakesRulesExactlyWhenItReadsASetting() {
        for (String mode : UtilMisc.toList(MrpServices.MODE_CONSTRAINED, MrpServices.MODE_UNCONSTRAINED,
                UNKNOWN_MODE)) {
            assertEquals(!MrpRuleInForce.settingsReadIn(mode).isEmpty(), MrpRuleInForce.modeTakesRules(mode), mode);
        }
        assertEquals(!MrpRuleInForce.settingsReadIn(null).isEmpty(), MrpRuleInForce.modeTakesRules(null));
    }

    /** A rule picked for the run is used, and differs from the facility's default. */
    @Test
    public void aPickedRuleIsUsed() throws Exception {
        MrpRuleInForce.SettledRule rule = settle(MrpServices.MODE_CONSTRAINED, "PICKED", "DEFAULT");

        assertEquals("PICKED", rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.PICKED, rule.getSource());
        assertEquals("Y", rule.overriddenIndicator());
    }

    /** With nothing picked, the facility's own default is used and nothing is overridden. */
    @Test
    public void withNothingPickedTheFacilityDefaultIsUsed() throws Exception {
        MrpRuleInForce.SettledRule rule = settle(MrpServices.MODE_CONSTRAINED, null, "DEFAULT");

        assertEquals("DEFAULT", rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.FACILITY_DEFAULT, rule.getSource());
        assertEquals("N", rule.overriddenIndicator());
    }

    /** An empty pick is no pick: a form posts an empty field when nobody chose. */
    @Test
    public void anEmptyPickIsNoPick() throws Exception {
        assertEquals(MrpRuleInForce.RuleSource.FACILITY_DEFAULT,
                settle(MrpServices.MODE_CONSTRAINED, "", "DEFAULT").getSource());
    }

    /** With nothing picked and no default, the run uses no rule, and has nothing to have overridden. */
    @Test
    public void noPickAndNoDefaultIsNone() throws Exception {
        MrpRuleInForce.SettledRule rule = settle(MrpServices.MODE_CONSTRAINED, null, null);

        assertNull(rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.NONE, rule.getSource());
        assertNull(rule.overriddenIndicator());
    }

    /** A rule picked where the facility has no default still differs from the default, which is none. */
    @Test
    public void aPickWhereThereIsNoDefaultIsOverridden() throws Exception {
        MrpRuleInForce.SettledRule rule = settle(MrpServices.MODE_CONSTRAINED, "PICKED", null);

        assertEquals(MrpRuleInForce.RuleSource.PICKED, rule.getSource());
        assertEquals("Y", rule.overriddenIndicator());
    }

    /** Picking the rule the facility would use anyway is no choice: Run MRP preselects the default. */
    @Test
    public void pickingTheDefaultIsTheDefault() throws Exception {
        MrpRuleInForce.SettledRule rule = settle(MrpServices.MODE_CONSTRAINED, "DEFAULT", "DEFAULT");

        assertEquals("DEFAULT", rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.FACILITY_DEFAULT, rule.getSource());
        assertEquals("N", rule.overriddenIndicator());
    }

    /** A mode that reads no rule plans under none, whatever the defaults, which are not even read. */
    @Test
    public void aModeTakingNoRulesIgnoresTheDefaults() throws Exception {
        MrpRuleInForce.SettledRule rule = MrpRuleInForce.settle(MrpServices.MODE_UNCONSTRAINED, "FAC", RUN_GROUP,
                null, null, new NoDefaultMayBeRead());

        assertEquals(MrpRuleInForce.RuleSource.NONE, rule.getSource());
    }

    /** Nor does a rule picked for the whole group run reach a member planned in such a mode. */
    @Test
    public void aModeTakingNoRulesIgnoresTheGroupPick() throws Exception {
        MrpRuleInForce.SettledRule rule = MrpRuleInForce.settle(MrpServices.MODE_UNCONSTRAINED, "FAC", RUN_GROUP,
                null, "GROUP_PICK", new NoDefaultMayBeRead());

        assertEquals(MrpRuleInForce.RuleSource.NONE, rule.getSource());
    }

    /** A rule picked for a mode that reads none is refused rather than recorded on a plan it cannot change. */
    @Test
    public void aPickForAModeTakingNoRulesIsRefused() throws Exception {
        assertNull(settle(MrpServices.MODE_UNCONSTRAINED, "PICKED", "DEFAULT"));
    }

    /** The default read is the facility's own, by its id. */
    @Test
    public void theDefaultReadIsTheFacilitys() throws Exception {
        assertEquals("FAC_DEFAULT", MrpRuleInForce.settle(MrpServices.MODE_CONSTRAINED, "FAC", null, null, null,
                new Defaults("FAC_DEFAULT", null)).getMrpRuleId());
    }

    /** In a group run, a rule picked for the whole run is used by a member nothing was picked for. */
    @Test
    public void aGroupPickIsUsedByAMemberWithNoPick() throws Exception {
        MrpRuleInForce.SettledRule rule = settleInGroup(null, "GROUP_PICK", "FAC_DEFAULT", "GROUP_DEFAULT");

        assertEquals("GROUP_PICK", rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.GROUP_PICK, rule.getSource());
        assertEquals("Y", rule.overriddenIndicator(), "it overrides the member's default");
    }

    /** A rule picked for a member outranks the one picked for the whole run. */
    @Test
    public void aMemberPickOutranksTheGroupPick() throws Exception {
        MrpRuleInForce.SettledRule rule = settleInGroup("PICKED", "GROUP_PICK", "FAC_DEFAULT", "GROUP_DEFAULT");

        assertEquals("PICKED", rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.PICKED, rule.getSource());
        assertEquals("Y", rule.overriddenIndicator());
    }

    /** With nothing picked, the member's own default outranks the group's: a facility's setting is its own. */
    @Test
    public void theFacilityDefaultOutranksTheGroupDefault() throws Exception {
        MrpRuleInForce.SettledRule rule = settleInGroup(null, null, "FAC_DEFAULT", "GROUP_DEFAULT");

        assertEquals("FAC_DEFAULT", rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.FACILITY_DEFAULT, rule.getSource());
        assertEquals("N", rule.overriddenIndicator());
    }

    /** A member with no default of its own plans under the default of the group being run, not overridden. */
    @Test
    public void aMemberWithoutADefaultUsesTheGroupDefault() throws Exception {
        MrpRuleInForce.SettledRule rule = settleInGroup(null, null, null, "GROUP_DEFAULT");

        assertEquals("GROUP_DEFAULT", rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.GROUP_DEFAULT, rule.getSource());
        assertEquals("N", rule.overriddenIndicator());
    }

    /** With nothing picked and no default anywhere, a member plans under none. */
    @Test
    public void aMemberWithNoRuleAnywhereUsesNone() throws Exception {
        MrpRuleInForce.SettledRule rule = settleInGroup(null, null, null, null);

        assertEquals(MrpRuleInForce.RuleSource.NONE, rule.getSource());
        assertNull(rule.overriddenIndicator());
    }

    /** Where the member has no default, a pick is measured against the group's default. */
    @Test
    public void aPickIsMeasuredAgainstTheGroupDefaultWhenTheMemberHasNone() throws Exception {
        assertEquals("Y", settleInGroup("PICKED", null, null, "GROUP_DEFAULT").overriddenIndicator());
        MrpRuleInForce.SettledRule same = settleInGroup("GROUP_DEFAULT", null, null, "GROUP_DEFAULT");
        assertEquals(MrpRuleInForce.RuleSource.GROUP_DEFAULT,
                same.getSource(),
                "picking the rule that applies anyway is no choice");
        assertEquals("N", same.overriddenIndicator());
    }

    /** A group pick that is the member's own default is that default, not an override. */
    @Test
    public void aGroupPickThatIsTheMembersDefaultIsTheDefault() throws Exception {
        MrpRuleInForce.SettledRule rule = settleInGroup(null, "FAC_DEFAULT", "FAC_DEFAULT", "GROUP_DEFAULT");

        assertEquals(MrpRuleInForce.RuleSource.FACILITY_DEFAULT, rule.getSource());
        assertEquals("N", rule.overriddenIndicator());
    }

    /** Outside a group run no group default is read, so a facility without a default plans under none. */
    @Test
    public void noGroupDefaultIsReadOutsideAGroupRun() throws Exception {
        MrpRuleInForce.SettledRule rule = MrpRuleInForce.settle(MrpServices.MODE_CONSTRAINED, "FAC", null, null,
                null, new Defaults(null, "GROUP_DEFAULT") {
                    @Override
                    public String ofGroup(String facilityGroupId) {
                        throw new AssertionError("the default of group " + facilityGroupId + " was read");
                    }
                });

        assertEquals(MrpRuleInForce.RuleSource.NONE, rule.getSource());
    }

    /** The group default read is the one of the group being run, by its id. */
    @Test
    public void theGroupDefaultReadIsTheRunGroups() throws Exception {
        assertEquals("GROUP_DEFAULT", MrpRuleInForce.settle(MrpServices.MODE_CONSTRAINED, "FAC", RUN_GROUP, null,
                null, new Defaults(null, "GROUP_DEFAULT")).getMrpRuleId());
        assertNull(MrpRuleInForce.settle(
                MrpServices.MODE_CONSTRAINED, "FAC", "OTHER_GROUP", null, null,
                new Defaults(null, "GROUP_DEFAULT")).getMrpRuleId(),
                "another group's default is no default of this run");
    }

    /**
     * The demand aggregation setting is read by the Constrained engine and by no other (OFBIZ-13788), so a rule used in
     * another mode cannot carry it, and it fits an id field.
     */
    @Test
    public void theAggregationSettingIsReadInTheConstrainedModeOnly() {
        String setting = MrpRuleInForce.SETTING_DEMAND_AGGREGATION;
        assertTrue(MrpRuleInForce.settingsReadIn(MrpServices.MODE_CONSTRAINED).contains(setting));
        assertFalse(MrpRuleInForce.settingsReadIn(MrpServices.MODE_UNCONSTRAINED).contains(setting));
        assertTrue(setting.length() <= 20);
    }

    /**
     * The aggregation's number of periods, its qualifier, is a whole number of 1 or more; anything else is refused,
     * never read as 1.
     */
    @Test
    public void aggregationPeriodsAreAWholeNumberOfOneOrMore() {
        assertEquals(Integer.valueOf(1), MrpRuleInForce.aggregationPeriodsOf("1"));
        assertEquals(Integer.valueOf(2), MrpRuleInForce.aggregationPeriodsOf("2"));
        for (String refused : List.of("0", "1.5", "-2", "x", "")) {
            assertNull(MrpRuleInForce.aggregationPeriodsOf(refused), refused);
        }
        assertNull(MrpRuleInForce.aggregationPeriodsOf(null));
    }

    /** A checked Unconstrained run reads every setting but the three about capacity. */
    @Test
    public void aCheckedUnconstrainedRunReadsEverySettingButCapacity() {
        Set<String> expected = new LinkedHashSet<>(MrpRuleInForce.knownSettings());
        expected.removeAll(UtilMisc.toList(MrpRuleInForce.SETTING_USE_ALT_RES, MrpRuleInForce.SETTING_SPLIT_ALT_RES,
                MrpRuleInForce.SETTING_IDLE_CAPACITY_USE));
        assertEquals(expected, MrpRuleInForce.settingsReadIn(MrpServices.MODE_UNCONSTRAINED, true));
        assertEquals(MrpRuleInForce.knownSettings(), MrpRuleInForce.settingsReadIn(MrpServices.MODE_CONSTRAINED, true),
                "the box changes nothing for a Constrained run");
        assertTrue(MrpRuleInForce.settingsReadIn(MrpServices.MODE_UNCONSTRAINED, false).isEmpty(), "unchecked");
    }

    /** Only the box lets an Unconstrained run take a rule; a run with no mode at all is Unconstrained. */
    @Test
    public void theBoxLetsAnUnconstrainedRunTakeRules() {
        assertTrue(MrpRuleInForce.modeTakesRules(MrpServices.MODE_UNCONSTRAINED, true));
        assertTrue(MrpRuleInForce.modeTakesRules(null, true));
        assertFalse(MrpRuleInForce.modeTakesRules(MrpServices.MODE_UNCONSTRAINED, false));
    }

    /** A checked run with nothing picked and no default records the engine default, with nothing overridden. */
    @Test
    public void aCheckedRunWithNoRuleRecordsTheEngineDefault() throws Exception {
        MrpRuleInForce.SettledRule rule = settleChecked(null, null);

        assertEquals(MrpRuleInForce.ENGINE_DEFAULT_RULE_ID, rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.ENGINE_DEFAULT, rule.getSource());
        assertNull(rule.overriddenIndicator());
    }

    /** A checked run settles its rule exactly as a Constrained run: the facility's default first. */
    @Test
    public void aCheckedRunUsesTheFacilityDefault() throws Exception {
        MrpRuleInForce.SettledRule rule = settleChecked(null, "DEFAULT");

        assertEquals("DEFAULT", rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.FACILITY_DEFAULT, rule.getSource());
        assertEquals("N", rule.overriddenIndicator());
    }

    /** The engine default picked by name is an ordinary rule: picked, and different from the default. */
    @Test
    public void theEngineDefaultPickedIsAnOrdinaryPick() throws Exception {
        MrpRuleInForce.SettledRule rule = settleChecked(MrpRuleInForce.ENGINE_DEFAULT_RULE_ID, "DEFAULT");

        assertEquals(MrpRuleInForce.RuleSource.PICKED, rule.getSource());
        assertEquals("Y", rule.overriddenIndicator());
    }

    /** A Constrained run with no rule keeps recording none, box or not. */
    @Test
    public void aConstrainedRunWithNoRuleStillRecordsNone() throws Exception {
        MrpRuleInForce.SettledRule rule = MrpRuleInForce.settle(MrpServices.MODE_CONSTRAINED, true, "FAC", null, null,
                null, new Defaults(null, null));

        assertNull(rule.getMrpRuleId());
        assertEquals(MrpRuleInForce.RuleSource.NONE, rule.getSource());
    }

    /** A rule picked for an Unconstrained run without the box is still refused. */
    @Test
    public void aRuleWithoutTheBoxIsRefused() throws Exception {
        assertNull(MrpRuleInForce.settle(MrpServices.MODE_UNCONSTRAINED, false, "FAC", null, "PICKED", null,
                new NoDefaultMayBeRead()));
    }

    /** Only the classic run reads the Default Years Offset. */
    @Test
    public void onlyTheClassicRunReadsTheYearsOffset() {
        assertTrue(MrpServices.readsYearsOffset(MrpServices.MODE_UNCONSTRAINED, false));
        assertFalse(MrpServices.readsYearsOffset(MrpServices.MODE_UNCONSTRAINED, true));
        assertFalse(MrpServices.readsYearsOffset(MrpServices.MODE_CONSTRAINED, false));
    }

    private static MrpRuleInForce.SettledRule settleChecked(String picked, String facilityDefault) throws Exception {
        return MrpRuleInForce.settle(MrpServices.MODE_UNCONSTRAINED, true, "FAC", null, picked, null,
                new Defaults(facilityDefault, null));
    }

    private static MrpRuleInForce.SettledRule settle(String mode, String picked, String facilityDefault)
            throws Exception {
        return MrpRuleInForce.settle(mode, "FAC", null, picked, null, new Defaults(facilityDefault, null));
    }

    private static MrpRuleInForce.SettledRule settleInGroup(String picked, String groupPick, String facilityDefault,
            String groupDefault) throws Exception {
        return MrpRuleInForce.settle(MrpServices.MODE_CONSTRAINED, "FAC", RUN_GROUP, picked, groupPick,
                new Defaults(facilityDefault, groupDefault));
    }

    /** The default rules of facility FAC and of group RUN_GROUP; nothing else has one. */
    private static class Defaults implements MrpRuleInForce.DefaultRules {
        private final String facilityDefault;
        private final String groupDefault;

        Defaults(String facilityDefault, String groupDefault) {
            this.facilityDefault = facilityDefault;
            this.groupDefault = groupDefault;
        }

        @Override
        public String ofFacility(String facilityId) {
            return "FAC".equals(facilityId) ? facilityDefault : null;
        }

        @Override
        public String ofGroup(String facilityGroupId) {
            return RUN_GROUP.equals(facilityGroupId) ? groupDefault : null;
        }
    }

    /** Defaults no case may read. */
    private static final class NoDefaultMayBeRead implements MrpRuleInForce.DefaultRules {
        @Override
        public String ofFacility(String facilityId) {
            throw new AssertionError("the default of " + facilityId + " was read");
        }

        @Override
        public String ofGroup(String facilityGroupId) {
            throw new AssertionError("the default of group " + facilityGroupId + " was read");
        }
    }
}
