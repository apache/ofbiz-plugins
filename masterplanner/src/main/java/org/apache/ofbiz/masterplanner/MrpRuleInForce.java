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
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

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
 * else none, which plans in the engine's own order. Any rule may be picked for any facility.
 */
public final class MrpRuleInForce {

    private static final String MODULE = MrpRuleInForce.class.getName();

    /** The demand priority ladder: one row per demand type (an MrpEventType id of class Demand), ranked by sequenceNum. */
    public static final String SETTING_DEMAND_PRIORITY = "MRS_DMD_EVT_TYPE";
    /** Dated demand ahead of undated, within a priority class. */
    public static final String SETTING_DATED_DEMAND_FIRST = "MRS_DATED_DMD_FIRST";
    /** Which demand may use machine time held idle in front of an order waiting for its parts. */
    public static final String SETTING_IDLE_CAPACITY_USE = "MRS_IDL_CAP_USE_ENUM";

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
                SETTING_DEMAND_PRIORITY, SETTING_DATED_DEMAND_FIRST, SETTING_IDLE_CAPACITY_USE)));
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
     * @return an unmodifiable set, empty for a mode that reads no setting or is not recognised
     */
    public static Set<String> settingsReadIn(String mrpModeEnumId) {
        if (MrpServices.MODE_CONSTRAINED.equals(mrpModeEnumId)) {
            return knownSettings();
        }
        return Collections.emptySet();
    }

    /** Whether a run in this mode can use a planning rule: whether its engine reads any setting at all. */
    public static boolean modeTakesRules(String mrpModeEnumId) {
        return !settingsReadIn(mrpModeEnumId).isEmpty();
    }

    /**
     * Where the rule a run plans under came from. The run reports it per facility, so a planner can see why a plan
     * used a rule - or none.
     */
    public enum RuleSource {
        /** Picked on Run MRP, or passed by the caller, for this run. */
        PICKED("ManufacturingMrpRuleFromPick"),
        /** The facility's own default rule. */
        FACILITY_DEFAULT("ManufacturingMrpRuleFromFacilityDefault"),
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
    @FunctionalInterface
    public interface DefaultRules {
        /** The facility's own default rule, or null when it has none. */
        String ofFacility(String facilityId) throws GenericEntityException;
    }

    /**
     * Decide which rule a run of this facility uses, reading the facility's default from the database.
     *
     * <p>A picked rule must exist: an unattended run pinned to a rule that has since been removed must fail where it
     * can be seen rather than plan under something else.</p>
     *
     * @param pickedRuleId the rule picked on Run MRP or passed by the caller, or empty for none
     * @return the settled rule; {@link SettledRule#NONE} when no rule applies; or null when the pick is refused,
     *         the caller telling the two refusals apart with {@link #modeTakesRules}
     */
    public static SettledRule settle(Delegator delegator, String mrpModeEnumId, String facilityId,
            String pickedRuleId) throws GenericEntityException {
        if (UtilValidate.isNotEmpty(pickedRuleId) && modeTakesRules(mrpModeEnumId)
                && EntityQuery.use(delegator).from("MrpRule").where("mrpRuleId", pickedRuleId).queryOne() == null) {
            return null;
        }
        return settle(mrpModeEnumId, facilityId, pickedRuleId,
                defaultFacilityId -> defaultRuleOf(delegator, defaultFacilityId));
    }

    /**
     * Decide which rule a run uses: the one picked for it, else the facility's own default, else none.
     *
     * <p>Idempotent, which is what lets {@code executeMrp} and {@code executeConstrainedMrp} both settle the same
     * request without disagreeing. Picking the rule the facility would use anyway is no choice - Run MRP preselects
     * the default - so it is reported as the default and is not overridden.</p>
     *
     * <p>A mode that reads no rule plans under none, and a rule picked for it is refused rather than recorded on a
     * plan it cannot change.</p>
     *
     * @return the settled rule; {@link SettledRule#NONE} when no rule applies; or null when the pick is refused
     */
    public static SettledRule settle(String mrpModeEnumId, String facilityId, String pickedRuleId,
            DefaultRules defaults) throws GenericEntityException {
        if (!modeTakesRules(mrpModeEnumId)) {
            return UtilValidate.isEmpty(pickedRuleId) ? SettledRule.NONE : null;
        }
        String facilityDefault = defaults.ofFacility(facilityId);
        SettledRule unpicked = UtilValidate.isEmpty(facilityDefault) ? SettledRule.NONE
                : new SettledRule(facilityDefault, RuleSource.FACILITY_DEFAULT, facilityDefault);
        if (UtilValidate.isEmpty(pickedRuleId) || pickedRuleId.equals(unpicked.getMrpRuleId())) {
            return unpicked;
        }
        return new SettledRule(pickedRuleId, RuleSource.PICKED, facilityDefault);
    }

    /** A facility's own default rule, or null when it has none. */
    public static String defaultRuleOf(Delegator delegator, String facilityId) throws GenericEntityException {
        if (UtilValidate.isEmpty(facilityId)) {
            return null;
        }
        GenericValue facility = EntityQuery.use(delegator).from("Facility").where("facilityId", facilityId).queryOne();
        return facility == null ? null : facility.getString("defaultMrpRuleId");
    }

    /**
     * The rule a run will use, where it came from, and the default it is measured against - the outcome of
     * {@link #settle}.
     */
    public static final class SettledRule {

        /** No rule: nothing was picked and no default is set, or the mode takes none, so the engine's order applies. */
        public static final SettledRule NONE = new SettledRule(null, RuleSource.NONE, null);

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
         * What {@code MrpRun.isRuleOverridden} records: Y when the rule used differs from the facility's default, N
         * when it is that default, null when no rule is used.
         *
         * <p>"Nobody overrode the default" and "there was no rule to override" are different facts, and a plan's
         * history should not merge them.</p>
         */
        public String overriddenIndicator() {
            if (mrpRuleId == null) {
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
        if (UtilValidate.isEmpty(mrpRuleId)) {
            return whenAbsent;
        }
        try {
            GenericValue setting = EntityQuery.use(delegator).from("MrpRuleSetting")
                    .where("mrpRuleId", mrpRuleId, "settingEnumId", settingEnumId).filterByDate(asOf).queryFirst();
            if (setting == null || UtilValidate.isEmpty(setting.getString("settingValue"))) {
                return whenAbsent;
            }
            return setting.getString("settingValue");
        } catch (GenericEntityException e) {
            Debug.logError(e, "Constrained MRP: could not read " + settingEnumId + " from rule " + mrpRuleId
                    + "; falling back to " + whenAbsent, MODULE);
            return whenAbsent;
        }
    }
}
