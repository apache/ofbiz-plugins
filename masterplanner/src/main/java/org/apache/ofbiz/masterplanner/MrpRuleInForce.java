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

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;

/**
 * Which planning rule a run uses - answered only here, so no two callers can disagree about which rule a plan was
 * made under. The rule picked for the run, else the facility's own default ({@code Facility.defaultMrpRuleId}),
 * else none, which plans in the engine's own order. In a Facility Group run a rule picked for the whole run comes
 * after the member's own pick, and the group's default ({@code FacilityGroup.defaultMrpRuleId}) after the member's
 * own default. Any rule may be picked for any facility.
 */
public final class MrpRuleInForce {

    private static final String MODULE = MrpRuleInForce.class.getName();

    /** The demand priority ladder: one row per demand type (an MrpEventType id of class Demand), ranked by sequenceNum. */
    public static final String SETTING_DEMAND_PRIORITY = "MRS_DMD_EVT_TYPE";
    /** Dated demand ahead of undated, within a priority class. */
    public static final String SETTING_DATED_DEMAND_FIRST = "MRS_DATED_DMD_FIRST";
    /** Which demand may use machine time held idle in front of an order waiting for its parts. */
    public static final String SETTING_IDLE_CAPACITY_USE = "MRS_IDL_CAP_USE_ENUM";
    /**
     * Whether a facility proposes transfers for its shortfalls. Read from the destination's rule; absent means N,
     * so no facility draws on another until its planner says so.
     */
    public static final String SETTING_GENERATE_TRANSFERS = "MRS_GEN_XFER_REQ";
    /**
     * Whether a transfer leaves the source's minimum stock in place. Read from the source's rule, because the
     * buffer is the source's; absent means Y.
     */
    public static final String SETTING_TRANSFER_KEEPS_MINIMUM = "MRS_XFER_KEEP_MINSTK";
    /**
     * Where the remainder no source can cover is planned: {@link #RESIDUAL_AT_DESTINATION} or
     * {@link #RESIDUAL_AT_SOURCE}. Read from the destination's rule; absent means {@code MRP_RESID_DEST}.
     */
    public static final String SETTING_TRANSFER_RESIDUAL = "MRS_XFER_RESID_ENUM";
    /**
     * Whether a component short at the facility may be covered from the spare stock of its substitutes
     * (ProductAssoc PRODUCT_SUBSTITUTE) before its lanes are searched (OFBIZ-13794). Absent means N.
     */
    public static final String SETTING_ALLOW_SUBSTITUTES = "MRS_ALLOW_PROD_SUBST";
    /** Whether a substitution leaves the substitute's minimum stock in place. Absent means Y. */
    public static final String SETTING_SUBSTITUTE_KEEPS_MINIMUM = "MRS_SUBST_KEEP_MIN";
    /**
     * Whether a short level is supplied wholly by one substitute or not substituted at all, rather than from several
     * substitutes together. Absent means N.
     */
    public static final String SETTING_SUBSTITUTE_WHOLE_ONLY = "MRS_SUBST_WHOLE_ONLY";
    /**
     * Whether the demands of one product due in the same bucket, whatever their rank, are planned as one batch, and
     * whether a bucket is a working day or a calendar week (OFBIZ-13788): {@link #AGGREGATION_NONE},
     * {@link #AGGREGATION_DAY} or {@link #AGGREGATION_WEEK}. Absent means none. With DAY or WEEK, the row's
     * {@code qualifierValue} says how many working days, or calendar weeks, one bucket covers: a whole number of 1 or
     * more, and empty means 1.
     */
    public static final String SETTING_DEMAND_AGGREGATION = "MRS_DMD_AGGR_ENUM";
    /**
     * Whether the purchase and transfer requirements a run proposes for one product in the same bucket of their
     * required-by date are merged into one, and whether a bucket is a working day or a calendar week (OFBIZ-13832),
     * with the values and the {@code qualifierValue} of {@link #SETTING_DEMAND_AGGREGATION}, and independent of it.
     * Read from the rule of the facility the requirement is for, the destination of a transfer.
     */
    public static final String SETTING_REQUIREMENT_AGGREGATION = "MRS_REQ_AGGR_ENUM";
    /**
     * Whether a run honours the planning time fences set on SupplierProduct, Facility and FacilityAssoc ({@link
     * MrpTimeFence}). Read from the rule of the facility proposing the requirement: the buying facility for a purchase,
     * the making facility for a production run, the destination for a transfer, whose fence days still come from its
     * lane. Absent means N, so no fence is honoured until a planner says so.
     */
    public static final String SETTING_HONOR_PLAN_FENCE = "MRS_HONOR_PLAN_FENCE";

    /**
     * Whether a Constrained run may book a routing task on its alternate resources (WorkEffortFixedAssetAssoc of
     * type FA_ASSOC_ALTERNATE) when its primary cannot make the date. Absent means N: only the primary is used, as
     * before. The resources a task needs together with its machine (FA_ASSOC_SIMULT) are held either way.
     */
    public static final String SETTING_USE_ALT_RES = "MRS_USE_ALT_RES";
    /**
     * Whether a routing task may be shared between its primary resource and its alternates when no single one of them
     * can make the date, each machine making part of the quantity. Absent means N: the whole task runs on one
     * resource. Read only when {@link #SETTING_USE_ALT_RES} is Y.
     */
    public static final String SETTING_SPLIT_ALT_RES = "MRS_SPLIT_ALT_RES";

    /**
     * The rule an Unconstrained run with planning rules records when no rule settles for a facility. It carries no
     * setting, so it plans exactly as the engine does under no rule, and the row and the engine cannot drift apart.
     * Seeded, and refused any change by {@link MrpRuleServices}.
     */
    public static final String ENGINE_DEFAULT_RULE_ID = "MRP_ENGINE_DEFAULT";
    /**
     * The settings about capacity, which an Unconstrained run with planning rules leaves unread: a capacity decision
     * needs the true load on each primary resource, and alternates with unlimited capacity would hide it.
     */
    private static final Set<String> CAPACITY_SETTINGS = Collections.unmodifiableSet(new LinkedHashSet<>(
            UtilMisc.toList(SETTING_USE_ALT_RES, SETTING_SPLIT_ALT_RES, SETTING_IDLE_CAPACITY_USE)));

    /** The remainder no source can cover is made or bought at the destination. */
    public static final String RESIDUAL_AT_DESTINATION = "MRP_RESID_DEST";
    /**
     * The remainder goes, whole, to a source on the destination's list: the first that can make it from its spare
     * components, else the last (decision 2026-10-09, item 11).
     */
    public static final String RESIDUAL_AT_SOURCE = "MRP_RESID_SOURCE";

    /** One requirement per demand, as without the setting; a value of its own so a rule can switch it off from a date. */
    public static final String AGGREGATION_NONE = "MRP_AGGR_NONE";
    /** The demands due in the same N working days share a batch. */
    public static final String AGGREGATION_DAY = "MRP_AGGR_DAY";
    /** The demands due in the same N calendar weeks share a batch. */
    public static final String AGGREGATION_WEEK = "MRP_AGGR_WEEK";

    /** Idle capacity may be taken by lower-priority work that completes entirely inside the window. */
    public static final String IDLE_CAPACITY_FULL = "MRP_CAPC_FULL";
    /** Idle capacity may not be used at all, keeping strict demand priority. */
    public static final String IDLE_CAPACITY_NONE = "MRP_CAPC_NONE";
    /** Split the demand holding the priority claim into the window — seeded, but not placeable yet. */
    public static final String IDLE_CAPACITY_PARTIAL = "MRP_CAPC_PARTIAL";

    private MrpRuleInForce() {
    }

    /**
     * The settings this engine reads.
     *
     * <p>A rule may carry only these: a seeded setting outside this set would be configured by a planner and
     * quietly ignored.</p>
     */
    public static Set<String> knownSettings() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(UtilMisc.toList(
                SETTING_DEMAND_PRIORITY, SETTING_DATED_DEMAND_FIRST, SETTING_IDLE_CAPACITY_USE,
                SETTING_GENERATE_TRANSFERS, SETTING_TRANSFER_KEEPS_MINIMUM, SETTING_TRANSFER_RESIDUAL,
                SETTING_ALLOW_SUBSTITUTES, SETTING_SUBSTITUTE_KEEPS_MINIMUM, SETTING_SUBSTITUTE_WHOLE_ONLY,
                SETTING_DEMAND_AGGREGATION, SETTING_REQUIREMENT_AGGREGATION, SETTING_HONOR_PLAN_FENCE,
                SETTING_USE_ALT_RES, SETTING_SPLIT_ALT_RES)));
    }

    /** As {@link #settingsReadIn(String, boolean)}, for a run without Apply planning rules. */
    public static Set<String> settingsReadIn(String mrpModeEnumId) {
        return settingsReadIn(mrpModeEnumId, false);
    }

    /**
     * The settings the engine planning in this mode reads, and so the only ones a rule used in that mode may
     * carry.
     *
     * <p>Whether a mode takes planning rules at all is this set being non-empty. Every gate - the Run MRP screen,
     * {@code executeMrp} and {@link #settle} - asks here instead of testing for a mode itself. It is code rather
     * than data because which settings an engine reads is a fact about the engine, exactly as
     * {@link #knownSettings()} is.</p>
     *
     * @param applyRules whether the run has Apply planning rules ticked, which matters only for an Unconstrained run:
     *        it then plans through the Constrained engine with capacity off, and reads every setting but the three
     *        about capacity
     * @return an unmodifiable set, empty for a mode that reads no setting or is not recognised
     */
    public static Set<String> settingsReadIn(String mrpModeEnumId, boolean applyRules) {
        if (MrpServices.MODE_CONSTRAINED.equals(mrpModeEnumId)) {
            return knownSettings();
        }
        if (applyRules) {
            Set<String> read = new LinkedHashSet<>(knownSettings());
            read.removeAll(CAPACITY_SETTINGS);
            return Collections.unmodifiableSet(read);
        }
        return Collections.emptySet();
    }

    /** Whether a run in this mode can use a planning rule: whether its engine reads any setting at all. */
    public static boolean modeTakesRules(String mrpModeEnumId) {
        return modeTakesRules(mrpModeEnumId, false);
    }

    /** As {@link #modeTakesRules(String)}, for a run with or without Apply planning rules. */
    public static boolean modeTakesRules(String mrpModeEnumId, boolean applyRules) {
        return !settingsReadIn(mrpModeEnumId, applyRules).isEmpty();
    }

    /** The settings about capacity, which an Unconstrained run with planning rules does not read. */
    public static Set<String> capacitySettings() {
        return CAPACITY_SETTINGS;
    }

    /** Whether this is the seeded engine default rule, which no one may change. */
    public static boolean isEngineDefault(String mrpRuleId) {
        return ENGINE_DEFAULT_RULE_ID.equals(mrpRuleId);
    }

    /**
     * The settings a rule carries as of a moment that a run will not read, so the run can say so rather than leave a
     * planner believing they were applied.
     *
     * @param read the settings the run reads, as {@link #settingsReadIn(String, boolean)} gives them
     * @param asOf the moment whose settings apply - the run's own start
     * @return the setting ids, sorted, each once; empty for no rule
     */
    public static List<String> settingsSetButNotRead(Delegator delegator, String mrpRuleId, Set<String> read,
            Timestamp asOf) throws GenericEntityException {
        if (UtilValidate.isEmpty(mrpRuleId)) {
            return Collections.emptyList();
        }
        Set<String> unread = new TreeSet<>(EntityQuery.use(delegator).from("MrpRuleSetting").select("settingEnumId")
                .where("mrpRuleId", mrpRuleId).filterByDate(asOf).distinct().getFieldList("settingEnumId"));
        unread.removeAll(read);
        unread.retainAll(knownSettings());
        return new ArrayList<>(unread);
    }

    /**
     * The number of periods an aggregation setting's qualifier asks for, or null when it is not a
     * whole number of 1 or more. Such a value is refused, on save and when a run starts, never read as another number.
     */
    public static Integer aggregationPeriodsOf(String value) {
        try {
            int periods = Integer.parseInt(value);
            return periods >= 1 ? periods : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Where the rule a run plans under came from. The run reports it per facility, so a planner can see why a plan
     * used a rule - or none.
     */
    public enum RuleSource {
        /** Picked on Run MRP, or passed by the caller, for this run - in a group run, for this member. */
        PICKED("ManufacturingMrpRuleFromPick"),
        /** Picked for the whole Facility Group run. */
        GROUP_PICK("ManufacturingMrpRuleFromGroupPick"),
        /** The facility's own default rule. */
        FACILITY_DEFAULT("ManufacturingMrpRuleFromFacilityDefault"),
        /** The default rule of the Facility Group being run, for a member with no default of its own. */
        GROUP_DEFAULT("ManufacturingMrpRuleFromGroupDefault"),
        /**
         * No rule was picked and no default is set, in an Unconstrained run with planning rules: it records the seeded
         * {@link #ENGINE_DEFAULT_RULE_ID}, which plans in the engine's own order.
         */
        ENGINE_DEFAULT("ManufacturingMrpRuleFromEngineDefault"),
        /** No rule: nothing was picked and no default is set, so the engine's own order applies. */
        NONE("ManufacturingMrpRuleFromNone");

        private final String messageKey;

        RuleSource(String messageKey) {
            this.messageKey = messageKey;
        }

        /** The label of the run message saying which rule a facility planned under and where it came from. */
        public String getMessageKey() {
            return messageKey;
        }
    }

    /** The default rules settling reads, kept apart from the database so the order can be exercised without one. */
    public interface DefaultRules {
        /** The facility's own default rule, or null when it has none. */
        String ofFacility(String facilityId) throws GenericEntityException;

        /** The facility group's default rule, or null when it has none. */
        String ofGroup(String facilityGroupId) throws GenericEntityException;
    }

    /** As {@link #settle(Delegator, String, boolean, String, String, String, String)}, without Apply planning rules. */
    public static SettledRule settle(Delegator delegator, String mrpModeEnumId, String facilityId,
            String runFacilityGroupId, String pickedRuleId, String groupPickRuleId) throws GenericEntityException {
        return settle(delegator, mrpModeEnumId, false, facilityId, runFacilityGroupId, pickedRuleId, groupPickRuleId);
    }

    /**
     * Decide which rule a run of this facility uses, reading the defaults from the database.
     *
     * <p>A picked rule must exist: an unattended run pinned to a rule that has since been removed must fail where it
     * can be seen rather than plan under something else.</p>
     *
     * @param applyRules whether the run has Apply planning rules ticked
     * @param runFacilityGroupId the Facility Group whose run this facility is planned in, or empty for a run of its
     *        own
     * @param pickedRuleId the rule picked on Run MRP or passed by the caller for this facility, or empty for none
     * @param groupPickRuleId the rule picked for the whole Facility Group run, or empty for none
     * @return the settled rule; {@link SettledRule#NONE} when no rule applies; or null when a pick is refused, the
     *         caller telling the refusals apart with {@link #modeTakesRules} and {@link #unknownRule}
     */
    public static SettledRule settle(Delegator delegator, String mrpModeEnumId, boolean applyRules, String facilityId,
            String runFacilityGroupId, String pickedRuleId, String groupPickRuleId) throws GenericEntityException {
        if (modeTakesRules(mrpModeEnumId, applyRules) && unknownRule(delegator, pickedRuleId, groupPickRuleId) != null) {
            return null;
        }
        return settle(mrpModeEnumId, applyRules, facilityId, runFacilityGroupId, pickedRuleId, groupPickRuleId,
                new DefaultRules() {
                    @Override
                    public String ofFacility(String defaultFacilityId) throws GenericEntityException {
                        return defaultRuleOf(delegator, defaultFacilityId);
                    }

                    @Override
                    public String ofGroup(String facilityGroupId) throws GenericEntityException {
                        return defaultRuleOfGroup(delegator, facilityGroupId);
                    }
                });
    }

    /**
     * Decide which rule a run uses, the first that is set: the rule picked for this facility; in a Facility Group
     * run, the rule picked for the whole run; the facility's own default; in a Facility Group run, the default of the
     * group being run; else none.
     *
     * <p>The group's default is read only in a run of that group, and only from that group - never from another group
     * the facility belongs to, nor from a group above it - so a facility never inherits a rule it was not run under.
     * A facility's default is measured against its own default, or in a group run the group's default when it has
     * none, and that is what {@code isRuleOverridden} records.</p>
     *
     * <p>Idempotent, which is what lets {@code executeMrp} and {@code executeConstrainedMrp} both settle the same
     * request without disagreeing. Picking the rule that would apply anyway is no choice - Run MRP preselects the
     * default - so it is reported as that rule's own source.</p>
     *
     * <p>A mode that reads no rule plans under none: a rule picked for the facility is refused rather than recorded
     * on a plan it cannot change, while a rule picked for the whole group run simply does not reach such a member.
     * An Unconstrained run with Apply planning rules settles exactly as a Constrained one, and records
     * {@link #ENGINE_DEFAULT_RULE_ID} when nothing settles.</p>
     *
     * @param applyRules whether the run has Apply planning rules ticked
     * @return the settled rule; {@link SettledRule#NONE} when no rule applies; or null when the pick is refused
     */
    public static SettledRule settle(String mrpModeEnumId, boolean applyRules, String facilityId,
            String runFacilityGroupId, String pickedRuleId, String groupPickRuleId, DefaultRules defaults)
            throws GenericEntityException {
        if (!modeTakesRules(mrpModeEnumId, applyRules)) {
            return UtilValidate.isEmpty(pickedRuleId) ? SettledRule.NONE : null;
        }
        String facilityDefault = defaults.ofFacility(facilityId);
        String groupDefault = UtilValidate.isEmpty(runFacilityGroupId) ? null : defaults.ofGroup(runFacilityGroupId);
        String resolvedDefault = UtilValidate.isNotEmpty(facilityDefault) ? facilityDefault : groupDefault;
        SettledRule settled = SettledRule.NONE;
        if (UtilValidate.isNotEmpty(facilityDefault)) {
            settled = new SettledRule(facilityDefault, RuleSource.FACILITY_DEFAULT, resolvedDefault);
        } else if (UtilValidate.isNotEmpty(groupDefault)) {
            settled = new SettledRule(groupDefault, RuleSource.GROUP_DEFAULT, resolvedDefault);
        }
        settled = pickedOver(settled, groupPickRuleId, RuleSource.GROUP_PICK, resolvedDefault);
        settled = pickedOver(settled, pickedRuleId, RuleSource.PICKED, resolvedDefault);
        // An Unconstrained run with planning rules always records a rule, so its plan's key can never be mistaken for
        // the classic plan's, whose rule is empty.
        if (settled.getMrpRuleId() == null && applyRules && !MrpServices.MODE_CONSTRAINED.equals(mrpModeEnumId)) {
            return SettledRule.ENGINE_DEFAULT;
        }
        return settled;
    }

    /** As {@link #settle(String, boolean, String, String, String, String, DefaultRules)}, without Apply planning rules. */
    public static SettledRule settle(String mrpModeEnumId, String facilityId, String runFacilityGroupId,
            String pickedRuleId, String groupPickRuleId, DefaultRules defaults) throws GenericEntityException {
        return settle(mrpModeEnumId, false, facilityId, runFacilityGroupId, pickedRuleId, groupPickRuleId, defaults);
    }

    /** The pick in place of the rule that would apply without it, unless nothing was picked or it is that rule. */
    private static SettledRule pickedOver(SettledRule withoutPick, String pickedRuleId, RuleSource source,
            String resolvedDefault) {
        if (UtilValidate.isEmpty(pickedRuleId) || pickedRuleId.equals(withoutPick.getMrpRuleId())) {
            return withoutPick;
        }
        return new SettledRule(pickedRuleId, source, resolvedDefault);
    }

    /** The first of these rule ids naming no rule, or null when each is empty or names one. */
    public static String unknownRule(Delegator delegator, String... mrpRuleIds) throws GenericEntityException {
        for (String mrpRuleId : mrpRuleIds) {
            if (UtilValidate.isNotEmpty(mrpRuleId)
                    && EntityQuery.use(delegator).from("MrpRule").where("mrpRuleId", mrpRuleId).queryOne() == null) {
                return mrpRuleId;
            }
        }
        return null;
    }

    /** A facility's own default rule, or null when it has none. */
    public static String defaultRuleOf(Delegator delegator, String facilityId) throws GenericEntityException {
        if (UtilValidate.isEmpty(facilityId)) {
            return null;
        }
        GenericValue facility = EntityQuery.use(delegator).from("Facility").where("facilityId", facilityId).queryOne();
        return facility == null ? null : facility.getString("defaultMrpRuleId");
    }

    /** A facility group's own default rule, or null when it has none. */
    public static String defaultRuleOfGroup(Delegator delegator, String facilityGroupId)
            throws GenericEntityException {
        if (UtilValidate.isEmpty(facilityGroupId)) {
            return null;
        }
        GenericValue facilityGroup = EntityQuery.use(delegator).from("FacilityGroup")
                .where("facilityGroupId", facilityGroupId).queryOne();
        return facilityGroup == null ? null : facilityGroup.getString("defaultMrpRuleId");
    }

    /**
     * The rule a run will use, where it came from, and the default it is measured against - the outcome of
     * {@link #settle}.
     */
    public static final class SettledRule {

        /** No rule: nothing was picked and no default is set, or the mode takes none, so the engine's order applies. */
        public static final SettledRule NONE = new SettledRule(null, RuleSource.NONE, null);
        /** The seeded engine default, recorded by an Unconstrained run with planning rules when nothing settles. */
        public static final SettledRule ENGINE_DEFAULT = new SettledRule(ENGINE_DEFAULT_RULE_ID,
                RuleSource.ENGINE_DEFAULT, null);

        private final String mrpRuleId;
        private final RuleSource source;
        private final String defaultRuleId;

        private SettledRule(String mrpRuleId, RuleSource source, String defaultRuleId) {
            this.mrpRuleId = mrpRuleId;
            this.source = source;
            this.defaultRuleId = defaultRuleId;
        }

        /** The rule to plan under, or null for the engine's own order. */
        public String getMrpRuleId() {
            return mrpRuleId;
        }

        /** Where the rule came from. */
        public RuleSource getSource() {
            return source;
        }

        /**
         * What {@code MrpRun.isRuleOverridden} records: Y when the rule used differs from the facility's default - in
         * a Facility Group run, the group's default when the facility has none - N when it is that default, null
         * when no rule is used or the engine default stands in for none.
         *
         * <p>"Nobody overrode the default" and "there was no rule to override" are different facts, and a plan's
         * history should not merge them.</p>
         */
        public String overriddenIndicator() {
            if (mrpRuleId == null || source == RuleSource.ENGINE_DEFAULT) {
                return null;
            }
            return mrpRuleId.equals(defaultRuleId) ? "N" : "Y";
        }
    }

    /**
     * Whether this rule lets lower-priority work use machine time held idle in front of a waiting order.
     *
     * <p>An absent setting means {@code FULL}. {@code PARTIAL}, refused when a rule is saved, plans as
     * {@code FULL} here rather than costing a facility its whole plan. Any other unrecognised value is reported
     * and also plans as {@code FULL}, so it cannot pick a behaviour by accident.</p>
     *
     * @param asOf the moment whose settings apply - a run's own start, so a plan reads the rule as it stood then
     */
    public static boolean idleWindowFillingAllowed(Delegator delegator, String mrpRuleId, Timestamp asOf) {
        String value = valueOf(delegator, mrpRuleId, SETTING_IDLE_CAPACITY_USE, IDLE_CAPACITY_FULL, asOf);
        if (IDLE_CAPACITY_NONE.equals(value)) {
            return false;
        }
        if (IDLE_CAPACITY_FULL.equals(value)) {
            return true;
        }
        if (IDLE_CAPACITY_PARTIAL.equals(value)) {
            Debug.logWarning("Constrained MRP: planning rule " + mrpRuleId + " asks for "
                    + IDLE_CAPACITY_PARTIAL + ", which this engine cannot place; planning as "
                    + IDLE_CAPACITY_FULL, MODULE);
            return true;
        }
        Debug.logWarning("Constrained MRP: planning rule " + mrpRuleId + " sets "
                + SETTING_IDLE_CAPACITY_USE + " to [" + value + "], which this engine does not recognise;"
                + " planning as " + IDLE_CAPACITY_FULL, MODULE);
        return true;
    }

    /**
     * Whether the rule in force asks for something, where the setting is a plain Y or N.
     *
     * <p>Absent has to mean something, and which something differs by setting, so the caller states it. A
     * rule that does not mention a setting, no rule at all, and a read that fails are the same case - a run
     * that refused to plan would be a worse answer than one that plans and says what it assumed.</p>
     *
     * @param whenAbsent the value to use when the rule does not carry this setting
     * @param asOf       the moment whose settings apply
     */
    public static boolean flagIsSet(Delegator delegator, String mrpRuleId, String settingEnumId,
            boolean whenAbsent, Timestamp asOf) {
        String value = valueOf(delegator, mrpRuleId, settingEnumId, whenAbsent ? "Y" : "N", asOf);
        if ("Y".equals(value)) {
            return true;
        }
        if ("N".equals(value)) {
            return false;
        }
        // Neither Y nor N. Saving such a value is refused, so this is data that arrived another way - and
        // reading it as N would silently pick a behaviour nobody chose. Say so, and keep the default.
        Debug.logWarning("Constrained MRP: planning rule " + mrpRuleId + " sets " + settingEnumId + " to ["
                + value + "], which is neither Y nor N; using the default of "
                + (whenAbsent ? "Y" : "N"), MODULE);
        return whenAbsent;
    }

    /**
     * The value of a setting as it stood at a moment, or {@code whenAbsent} when the rule did not carry it then.
     *
     * <p>Used for the settings whose value comes from a controlled vocabulary rather than being a flag. Fails
     * in the same direction as {@link #flagIsSet}, and for the same reason.</p>
     *
     * <p>Settings are dated, and a change ends one row and starts another, so reading as of a moment is what
     * lets a rule be corrected while it is in use without rewriting what an earlier plan read.</p>
     */
    public static String valueOf(Delegator delegator, String mrpRuleId, String settingEnumId,
            String whenAbsent, Timestamp asOf) {
        return fieldInForce(delegator, mrpRuleId, settingEnumId, "settingValue", whenAbsent, asOf);
    }

    /**
     * The {@code qualifierValue} of a setting as it stood at a moment, or null when the rule did not carry the setting
     * then or its row has none. Read as {@link #valueOf} reads the value.
     */
    public static String qualifierOf(Delegator delegator, String mrpRuleId, String settingEnumId, Timestamp asOf) {
        return fieldInForce(delegator, mrpRuleId, settingEnumId, "qualifierValue", null, asOf);
    }

    private static String fieldInForce(Delegator delegator, String mrpRuleId, String settingEnumId, String field,
            String whenAbsent, Timestamp asOf) {
        if (UtilValidate.isEmpty(mrpRuleId)) {
            return whenAbsent;
        }
        try {
            GenericValue setting = EntityQuery.use(delegator).from("MrpRuleSetting")
                    .where("mrpRuleId", mrpRuleId, "settingEnumId", settingEnumId).filterByDate(asOf).queryFirst();
            if (setting == null || UtilValidate.isEmpty(setting.getString(field))) {
                return whenAbsent;
            }
            return setting.getString(field);
        } catch (GenericEntityException e) {
            Debug.logError(e, "Constrained MRP: could not read " + settingEnumId + " from rule " + mrpRuleId
                    + "; falling back to " + whenAbsent, MODULE);
            return whenAbsent;
        }
    }
}
