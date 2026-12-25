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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * Maintenance of MRP planning rules, and the validation that keeps their free-text values meaningful.
 *
 * <p>{@code MrpRuleSetting.settingValue} is a generic value column, so referential integrity cannot come from
 * the database: a setting naming a vocabulary it does not belong to, or a value the engine cannot honour,
 * would be stored happily and then quietly do nothing. Every rule below exists so a planner learns at save
 * time rather than by comparing two plans.</p>
 */
public final class MrpRuleServices {

    private static final String MODULE = MrpRuleServices.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";
    /** Setting keys whose value is an Enumeration id, and the vocabulary each draws from. The demand priority ladder
     *  is not one: its value is an MrpEventType id, checked on its own. */
    private static final Map<String, String> VOCABULARY = UtilMisc.toMap(
            MrpRuleInForce.SETTING_IDLE_CAPACITY_USE, "MRP_IDLE_CAPC_USE",
            MrpRuleInForce.SETTING_TRANSFER_RESIDUAL, "MRP_XFER_RESIDUAL",
            MrpRuleInForce.SETTING_DEMAND_AGGREGATION, "MRP_AGGR_PERIOD",
            MrpRuleInForce.SETTING_REQUIREMENT_AGGREGATION, "MRP_AGGR_PERIOD");
    /** Settings taking a plain Y or N. */
    private static final List<String> FLAG_SETTINGS = UtilMisc.toList(MrpRuleInForce.SETTING_DATED_DEMAND_FIRST,
            MrpRuleInForce.SETTING_GENERATE_TRANSFERS, MrpRuleInForce.SETTING_TRANSFER_KEEPS_MINIMUM,
            MrpRuleInForce.SETTING_ALLOW_SUBSTITUTES, MrpRuleInForce.SETTING_SUBSTITUTE_KEEPS_MINIMUM,
            MrpRuleInForce.SETTING_SUBSTITUTE_WHOLE_ONLY, MrpRuleInForce.SETTING_HONOR_PLAN_FENCE,
            MrpRuleInForce.SETTING_USE_ALT_RES, MrpRuleInForce.SETTING_SPLIT_ALT_RES);
    /** The aggregation settings, demands (OFBIZ-13788) and requirements (OFBIZ-13832): the only ones taking a qualifier. */
    private static final List<String> AGGREGATION_SETTINGS = UtilMisc.toList(MrpRuleInForce.SETTING_DEMAND_AGGREGATION,
            MrpRuleInForce.SETTING_REQUIREMENT_AGGREGATION);
    /** The aggregation values that make buckets, and so the only ones taking a number of periods. */
    private static final List<String> BUCKETED = UtilMisc.toList(MrpRuleInForce.AGGREGATION_DAY,
            MrpRuleInForce.AGGREGATION_WEEK);

    private MrpRuleServices() {
    }

    /**
     * The refusal of any change to the engine default, or null for any other rule. A plan recorded under the engine
     * default must always mean the engine's own order, so the rule is never changed; a planner copies it instead.
     */
    private static Map<String, Object> refuseEngineDefault(String mrpRuleId, Locale locale) {
        if (!MrpRuleInForce.isEngineDefault(mrpRuleId)) {
            return null;
        }
        return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleEngineDefaultLocked",
                locale));
    }

    /** Change a rule's name or description, refused for the engine default. */
    public static Map<String, Object> updateMrpRule(DispatchContext ctx, Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String mrpRuleId = (String) context.get("mrpRuleId");
        Map<String, Object> refused = refuseEngineDefault(mrpRuleId, locale);
        if (refused != null) {
            return refused;
        }
        try {
            GenericValue rule = EntityQuery.use(delegator).from("MrpRule").where("mrpRuleId", mrpRuleId).queryOne();
            if (rule == null) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleNotFound",
                        UtilMisc.toMap("mrpRuleId", mrpRuleId), locale));
            }
            rule.setNonPKFields(context);
            rule.store();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not update planning rule " + mrpRuleId, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
        return ServiceUtil.returnSuccess();
    }

    /**
     * Add one setting to a rule, from a moment, refusing a value the engine would not honour.
     *
     * <p>A rule holds at most one row in force per non-ladder setting, so setting one again ends the value in
     * force rather than leaving two rows whose winner would depend on which the reader saw first. It is ended,
     * not deleted: a plan already made under it read that value, and the row is what says so.</p>
     *
     * @return the created row's sequence id, or an error naming what was wrong with the value
     */
    public static Map<String, Object> createMrpRuleSetting(DispatchContext ctx,
            Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String mrpRuleId = (String) context.get("mrpRuleId");
        Map<String, Object> refused = refuseEngineDefault(mrpRuleId, locale);
        if (refused != null) {
            return refused;
        }
        String settingEnumId = (String) context.get("settingEnumId");
        String settingValue = (String) context.get("settingValue");
        // Empty means the setting's own default, so it is stored as no qualifier at all.
        String qualifierValue = UtilValidate.isEmpty((String) context.get("qualifierValue")) ? null
                : (String) context.get("qualifierValue");
        Long sequenceNum = (Long) context.get("sequenceNum");
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp effectiveFrom = effectiveFrom(context, now);
        if (effectiveFrom.before(now)) {
            return changeInThePast(effectiveFrom, locale);
        }
        String rejection = rejectionFor(delegator, locale, mrpRuleId, settingEnumId, settingValue, qualifierValue,
                sequenceNum, null, effectiveFrom);
        if (rejection != null) {
            return ServiceUtil.returnError(rejection);
        }
        try {
            if (!MrpRuleInForce.SETTING_DEMAND_PRIORITY.equals(settingEnumId)) {
                for (GenericValue previous : EntityQuery.use(delegator).from("MrpRuleSetting")
                        .where(EntityCondition.makeCondition("mrpRuleId", mrpRuleId),
                                EntityCondition.makeCondition("settingEnumId", settingEnumId),
                                notEndedBy(effectiveFrom))
                        .queryList()) {
                    endOrWithdraw(previous, effectiveFrom, now);
                }
            }
            String seqId = delegator.getNextSeqId("MrpRuleSetting");
            delegator.create("MrpRuleSetting", UtilMisc.toMap(
                    "mrpRuleId", mrpRuleId,
                    "mrpRuleSettingSeqId", seqId,
                    "settingEnumId", settingEnumId,
                    "settingValue", settingValue,
                    "qualifierValue", qualifierValue,
                    "sequenceNum", sequenceNum,
                    "fromDate", effectiveFrom));
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("mrpRuleSettingSeqId", seqId);
            return result;
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not create the setting " + settingEnumId + " on rule " + mrpRuleId,
                    MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /**
     * Change one setting of a rule, from a moment, applying the same checks as creating it.
     *
     * <p>A value in force is never rewritten: it is ended at the moment the change takes effect and a new row
     * starts there, so a plan made before still reads what it was made under - which is what makes correcting a
     * rule in use safe, with no clone. A row that has not taken effect yet is corrected in place, keeping its own
     * start unless another is given: no plan can have read it.</p>
     *
     * @return the id of the row now carrying the value
     */
    public static Map<String, Object> updateMrpRuleSetting(DispatchContext ctx,
            Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String mrpRuleId = (String) context.get("mrpRuleId");
        String seqId = (String) context.get("mrpRuleSettingSeqId");
        Map<String, Object> refused = refuseEngineDefault(mrpRuleId, locale);
        if (refused != null) {
            return refused;
        }
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp effectiveFrom = effectiveFrom(context, now);
        if (effectiveFrom.before(now)) {
            return changeInThePast(effectiveFrom, locale);
        }
        try {
            GenericValue setting = EntityQuery.use(delegator).from("MrpRuleSetting")
                    .where("mrpRuleId", mrpRuleId, "mrpRuleSettingSeqId", seqId).queryOne();
            if (setting == null) {
                return ServiceUtil.returnError(unknownSetting(seqId, locale));
            }
            if (!isNotEndedBy(setting, now)) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleSettingEnded",
                        UtilMisc.toMap("settingEnumId", setting.getString("settingEnumId"),
                                "thruDate", setting.getTimestamp("thruDate")), locale));
            }
            // A row already due to end before the change would take effect cannot carry it: the new row would end
            // before it started.
            if (!isNotEndedBy(setting, effectiveFrom)) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                        "ManufacturingMrpRuleSettingEndsFirst", UtilMisc.toMap("settingEnumId",
                                setting.getString("settingEnumId"), "thruDate", setting.getTimestamp("thruDate"),
                                "effectiveFromDate", effectiveFrom), locale));
            }
            String settingValue = context.get("settingValue") == null
                    ? setting.getString("settingValue") : (String) context.get("settingValue");
            Long sequenceNum = context.get("sequenceNum") == null
                    ? setting.getLong("sequenceNum") : (Long) context.get("sequenceNum");
            boolean pending = isPending(setting, now);
            Timestamp startsAt = pending && context.get("effectiveFromDate") == null
                    ? setting.getTimestamp("fromDate") : effectiveFrom;
            // The row keeps its qualifier, which has to fit the value it now carries.
            String rejection = rejectionFor(delegator, locale, mrpRuleId, setting.getString("settingEnumId"),
                    settingValue, setting.getString("qualifierValue"), sequenceNum, seqId, startsAt);
            if (rejection != null) {
                return ServiceUtil.returnError(rejection);
            }
            Map<String, Object> result = ServiceUtil.returnSuccess();
            result.put("mrpRuleSettingSeqId", seqId);
            if (pending) {
                setting.set("settingValue", settingValue);
                setting.set("sequenceNum", sequenceNum);
                setting.set("fromDate", startsAt);
                setting.store();
                return result;
            }
            if (settingValue.equals(setting.getString("settingValue"))
                    && Objects.equals(sequenceNum, setting.getLong("sequenceNum"))) {
                return result;
            }
            // The successor keeps every other field of the row, its end included.
            GenericValue successor = delegator.makeValue("MrpRuleSetting", setting);
            setting.set("thruDate", effectiveFrom);
            setting.store();
            String newSeqId = delegator.getNextSeqId("MrpRuleSetting");
            successor.setFields(UtilMisc.toMap("mrpRuleSettingSeqId", newSeqId, "settingValue", settingValue,
                    "sequenceNum", sequenceNum, "fromDate", effectiveFrom));
            successor.create();
            result.put("mrpRuleSettingSeqId", newSeqId);
            return result;
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not update setting " + seqId + " on rule " + mrpRuleId, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /**
     * Stop one setting applying, from a moment.
     *
     * <p>Ended rather than deleted, so the rows a past plan read remain. A row that has not taken effect yet is
     * withdrawn outright: nothing has read it.</p>
     */
    public static Map<String, Object> expireMrpRuleSetting(DispatchContext ctx,
            Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String mrpRuleId = (String) context.get("mrpRuleId");
        String seqId = (String) context.get("mrpRuleSettingSeqId");
        Map<String, Object> refused = refuseEngineDefault(mrpRuleId, locale);
        if (refused != null) {
            return refused;
        }
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp effectiveFrom = effectiveFrom(context, now);
        if (effectiveFrom.before(now)) {
            return changeInThePast(effectiveFrom, locale);
        }
        try {
            GenericValue setting = EntityQuery.use(delegator).from("MrpRuleSetting")
                    .where("mrpRuleId", mrpRuleId, "mrpRuleSettingSeqId", seqId).queryOne();
            if (setting == null) {
                return ServiceUtil.returnError(unknownSetting(seqId, locale));
            }
            if (isNotEndedBy(setting, effectiveFrom)) {
                endOrWithdraw(setting, effectiveFrom, now);
            }
            return ServiceUtil.returnSuccess();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not expire setting " + seqId + " on rule " + mrpRuleId, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /**
     * Delete one setting outright, which is allowed only while nothing can have read it.
     *
     * <p>That is a row not yet in force, or any row of a rule no plan on record was made under - no run header and
     * no requirement names the rule. Once one does, the setting is part of what that plan was made under and can
     * only be expired, so the plan stays readable against its settings.</p>
     */
    public static Map<String, Object> deleteMrpRuleSetting(DispatchContext ctx,
            Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String mrpRuleId = (String) context.get("mrpRuleId");
        String seqId = (String) context.get("mrpRuleSettingSeqId");
        Map<String, Object> refused = refuseEngineDefault(mrpRuleId, locale);
        if (refused != null) {
            return refused;
        }
        try {
            GenericValue setting = EntityQuery.use(delegator).from("MrpRuleSetting")
                    .where("mrpRuleId", mrpRuleId, "mrpRuleSettingSeqId", seqId).queryOne();
            if (setting == null) {
                return ServiceUtil.returnError(unknownSetting(seqId, locale));
            }
            if (!isPending(setting, UtilDateTime.nowTimestamp()) && hasPlanOnRecord(delegator, mrpRuleId)) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleSettingInUse",
                        UtilMisc.toMap("mrpRuleId", mrpRuleId, "settingEnumId", setting.getString("settingEnumId")),
                        locale));
            }
            setting.remove();
            return ServiceUtil.returnSuccess();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not delete setting " + seqId + " on rule " + mrpRuleId, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /** Whether any plan still on record - a run header, or a requirement it proposed - was made under this rule. */
    private static boolean hasPlanOnRecord(Delegator delegator, String mrpRuleId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpRun").where("mrpRuleId", mrpRuleId).queryCount() > 0
                || EntityQuery.use(delegator).from("Requirement").where("mrpRuleId", mrpRuleId).queryCount() > 0;
    }

    /** The error for a setting the rule does not have, named by its setting id or its row's sequence id. */
    private static String unknownSetting(String settingEnumId, Locale locale) {
        return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleSettingUnknown",
                UtilMisc.toMap("settingEnumId", settingEnumId), locale);
    }

    /** When a change takes effect: the moment given, or now. */
    private static Timestamp effectiveFrom(Map<String, ? extends Object> context, Timestamp now) {
        Timestamp given = (Timestamp) context.get("effectiveFromDate");
        return given != null ? given : now;
    }

    /** A change dated in the past would rewrite what a plan already made there read, so it is refused. */
    private static Map<String, Object> changeInThePast(Timestamp effectiveFrom, Locale locale) {
        return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleChangeInThePast",
                UtilMisc.toMap("effectiveFromDate", effectiveFrom), locale));
    }

    /** Rows still applying at, or starting after, a moment. */
    private static EntityCondition notEndedBy(Timestamp moment) {
        return EntityCondition.makeCondition(EntityCondition.makeCondition("thruDate", null), EntityOperator.OR,
                EntityCondition.makeCondition("thruDate", EntityOperator.GREATER_THAN, moment));
    }

    private static boolean isNotEndedBy(GenericValue setting, Timestamp moment) {
        Timestamp thruDate = setting.getTimestamp("thruDate");
        return thruDate == null || thruDate.after(moment);
    }

    /** Whether a row has yet to take effect, so that no plan can have read it. */
    private static boolean isPending(GenericValue setting, Timestamp now) {
        Timestamp fromDate = setting.getTimestamp("fromDate");
        return fromDate != null && fromDate.after(now);
    }

    /** End a row at a moment, or withdraw it if it has not taken effect: nothing has read it. */
    private static void endOrWithdraw(GenericValue setting, Timestamp endsAt, Timestamp now)
            throws GenericEntityException {
        if (isPending(setting, now)) {
            setting.remove();
        } else {
            setting.set("thruDate", endsAt);
            setting.store();
        }
    }

    /**
     * Why this value may not be saved, or null when it may.
     *
     * @param qualifierValue the value qualifying it, null for none; only DAY or WEEK aggregation takes one, its number
     *        of periods
     * @param sequenceNum the row's sequence number, which a ladder row must carry - it is the row's rank
     * @param ignoreSeqId a row to disregard when checking for a duplicate rank, being the row under edit
     * @param effectiveFrom when the value would take effect; only rows still applying then can conflict with it
     */
    private static String rejectionFor(Delegator delegator, Locale locale, String mrpRuleId,
            String settingEnumId, String settingValue, String qualifierValue, Long sequenceNum, String ignoreSeqId,
            Timestamp effectiveFrom) {
        try {
            if (!isEnumerationOfType(delegator, settingEnumId, "MRP_RULE_SETTING")) {
                return unknownSetting(settingEnumId, locale);
            }
            if (FLAG_SETTINGS.contains(settingEnumId) && !"Y".equals(settingValue)
                    && !"N".equals(settingValue)) {
                return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleFlagValueInvalid",
                        UtilMisc.toMap("settingEnumId", settingEnumId, "settingValue", settingValue), locale);
            }
            String vocabulary = VOCABULARY.get(settingEnumId);
            if (vocabulary != null && !isEnumerationOfType(delegator, settingValue, vocabulary)) {
                return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleValueUnknown",
                        UtilMisc.toMap("settingEnumId", settingEnumId, "settingValue", settingValue), locale);
            }
            if (qualifierValue != null) {
                // Stored beside a value that reads none, a qualifier would never be read.
                if (!AGGREGATION_SETTINGS.contains(settingEnumId) || !BUCKETED.contains(settingValue)) {
                    return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleQualifierNotTaken",
                            UtilMisc.toMap("settingEnumId", settingEnumId, "settingValue", settingValue,
                                    "qualifierValue", qualifierValue), locale);
                }
                if (MrpRuleInForce.aggregationPeriodsOf(qualifierValue) == null) {
                    return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleAggregationPeriodsInvalid",
                            UtilMisc.toMap("settingEnumId", settingEnumId, "qualifierValue", qualifierValue), locale);
                }
            }
            if (MrpRuleInForce.IDLE_CAPACITY_PARTIAL.equals(settingValue)) {
                return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleValueNotHonoured",
                        UtilMisc.toMap("settingValue", settingValue), locale);
            }
            if (MrpRuleInForce.SETTING_DEMAND_PRIORITY.equals(settingEnumId)) {
                // The ladder ranks demand: an MRP event type of class Demand, not a receipt or a proposal.
                if (EntityQuery.use(delegator).from("MrpEventType").where("mrpEventTypeId", settingValue,
                        "mrpEventClassEnumId", MrpDemandPriority.DEMAND_CLASS).queryCount() == 0) {
                    return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleValueUnknown",
                            UtilMisc.toMap("settingEnumId", settingEnumId, "settingValue", settingValue), locale);
                }
                // Ranking a demand type this engine does not plan would rank nothing at all, silently.
                if (!MrpDemandPriority.knownDemandTypes().contains(settingValue)) {
                    return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleDemandTypeUnknown",
                            UtilMisc.toMap("settingValue", settingValue), locale);
                }
                // The number is the rank. Two types may share one - they are then served together by date -
                // but a row with none has no rank at all, and would sort wherever the database put it.
                if (sequenceNum == null) {
                    return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleLadderRankMissing",
                            UtilMisc.toMap("settingValue", settingValue), locale);
                }
                // A type whose earlier rank has ended may be ranked again: only a rank still applying conflicts.
                for (GenericValue existing : EntityQuery.use(delegator).from("MrpRuleSetting")
                        .where(EntityCondition.makeCondition("mrpRuleId", mrpRuleId),
                                EntityCondition.makeCondition("settingEnumId", MrpRuleInForce.SETTING_DEMAND_PRIORITY),
                                notEndedBy(effectiveFrom))
                        .queryList()) {
                    if (settingValue.equals(existing.getString("settingValue"))
                            && !existing.getString("mrpRuleSettingSeqId").equals(ignoreSeqId)) {
                        return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRuleDemandTypeRanked",
                                UtilMisc.toMap("settingValue", settingValue), locale);
                    }
                }
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not validate " + settingEnumId + " on rule " + mrpRuleId, MODULE);
            return e.getMessage();
        }
        return null;
    }

    /**
     * Copy a rule and its current settings under a new id, leaving the original and its history untouched.
     *
     * <p>This makes a different rule - a variant to offer alongside the original. Correcting a rule does not need
     * it: settings are dated, so a change ends the value in force rather than rewriting it. No facility takes
     * the copy as its default rule: making it one is a separate, deliberate act.</p>
     */
    public static Map<String, Object> cloneMrpRule(DispatchContext ctx,
            Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        String mrpRuleId = (String) context.get("mrpRuleId");
        String newMrpRuleId = (String) context.get("newMrpRuleId");
        try {
            GenericValue source = EntityQuery.use(delegator).from("MrpRule")
                    .where("mrpRuleId", mrpRuleId).queryOne();
            if (source == null) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                        "ManufacturingMrpRuleNotFound", UtilMisc.toMap("mrpRuleId", mrpRuleId),
                        (Locale) context.get("locale")));
            }
            delegator.create("MrpRule", UtilMisc.toMap(
                    "mrpRuleId", newMrpRuleId,
                    "ruleName", source.getString("ruleName"),
                    "description", source.getString("description")));
            // What the rule says now and has scheduled, not its history: the copy is a new rule, and the rows the
            // original's plans read stay with the original.
            for (GenericValue setting : EntityQuery.use(delegator).from("MrpRuleSetting")
                    .where(EntityCondition.makeCondition("mrpRuleId", mrpRuleId),
                            notEndedBy(UtilDateTime.nowTimestamp()))
                    .queryList()) {
                GenericValue copy = delegator.makeValue("MrpRuleSetting", setting);
                copy.setFields(UtilMisc.toMap("mrpRuleId", newMrpRuleId,
                        "mrpRuleSettingSeqId", delegator.getNextSeqId("MrpRuleSetting")));
                copy.create();
            }
            return ServiceUtil.returnSuccess();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not clone rule " + mrpRuleId + " as " + newMrpRuleId, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /** Whether an enumeration id exists and belongs to the expected vocabulary. */
    private static boolean isEnumerationOfType(Delegator delegator, String enumId, String enumTypeId)
            throws GenericEntityException {
        if (UtilValidate.isEmpty(enumId)) {
            return false;
        }
        return EntityQuery.use(delegator).from("Enumeration")
                .where("enumId", enumId, "enumTypeId", enumTypeId).cache(true).queryOne() != null;
    }
}
