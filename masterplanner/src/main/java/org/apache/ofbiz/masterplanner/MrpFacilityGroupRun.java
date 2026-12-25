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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilGenerics;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.entity.util.EntityUtil;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.LocalDispatcher;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * One MRP cycle over a facility group: every member planned, one after another, each exactly as it would be alone.
 *
 * <p>Each member runs under its own mrpId, which is what keeps {@code MrpEvent} a per-facility ledger - its primary
 * key has no facility in it, so two facilities under one mrpId would merge their rows.</p>
 *
 * <p>Each member is planned in a transaction of its own, committed before the next member starts: one transaction
 * for the whole cycle holds every connection it used until the end, so its memory grows with the size of the network
 * and a large network does not fit. A member's requirements are drafts ({@link MrpDraftPlan}) and the previous plans
 * stay in place, untouched and unread, until every member is planned; only then, in one more transaction, does the
 * cycle remove the previous plans and propose the drafts. A failure anywhere removes what the cycle wrote and leaves
 * every previous plan as it was, rather than a network planned to the point of failure with nothing to say which
 * half is which. The cycle itself writes nothing in the caller's transaction, so nothing a member needs is held
 * locked while it runs.</p>
 */
public final class MrpFacilityGroupRun {

    private static final String MODULE = MrpFacilityGroupRun.class.getName();
    private static final String RESOURCE = "ManufacturingUiLabels";
    private static final String MRP_RESOURCE = "MasterPlannerUiLabels";
    /** Seconds each step of the cycle may take in its own transaction: as long as {@code runMrp} allows one run. */
    private static final int STEP_TRANSACTION_TIMEOUT = 7200;

    private MrpFacilityGroupRun() {
    }

    /**
     * The facilities a cycle over this group plans, in the order it plans them: by {@code sequenceNum}, then by
     * {@code facilityId}.
     *
     * <p>The second key is what makes the order reproducible, since {@code sequenceNum} may be empty. A facility
     * that is a member twice over is planned once. Shared with the Run MRP screen, so the review lists the members
     * in the order they will run.</p>
     */
    public static List<String> membersOf(Delegator delegator, String facilityGroupId, Timestamp moment)
            throws GenericEntityException {
        return EntityUtil.getFieldListFromEntityList(EntityQuery.use(delegator).from("FacilityGroupMember")
                .where("facilityGroupId", facilityGroupId).filterByDate(moment)
                .orderBy("sequenceNum", "facilityId").queryList(), "facilityId", true);
    }

    /**
     * Plan every member of a facility group: plan each in turn under its own mrpId, as a draft under the cycle's
     * batch, then make the drafts the plan of record. On an error naming the member that failed, no plan in the
     * group has changed.
     */
    public static Map<String, Object> executeMrpForFacilityGroup(DispatchContext ctx, Map<String, ? extends Object> context) {
        // At work from here until its drafts are published or removed, so that a run planning the same facilities
        // meanwhile takes nothing of it for a leftover (MrpDraftPlan.removeUnfinishedPlans).
        String mrpBatchId = ctx.getDelegator().getNextSeqId("MrpRun");
        MrpDraftPlan.batchStarted(mrpBatchId);
        try {
            return planFacilityGroup(ctx, context, mrpBatchId);
        } finally {
            MrpDraftPlan.batchEnded(mrpBatchId);
        }
    }

    /** The group run itself, under a batch {@link #executeMrpForFacilityGroup} has marked at work. */
    private static Map<String, Object> planFacilityGroup(DispatchContext ctx, Map<String, ? extends Object> context,
            String mrpBatchId) {
        Delegator delegator = ctx.getDelegator();
        LocalDispatcher dispatcher = ctx.getDispatcher();
        Locale locale = (Locale) context.get("locale");
        String facilityGroupId = (String) context.get("facilityGroupId");
        String requestedMode = (String) context.get("mrpMode");
        String groupPickRuleId = (String) context.get("groupMrpRuleId");
        // Apply planning rules reaches only the members planned Unconstrained; with the Constrained mode asked for,
        // every member reads its rules already, and the box would say it does not.
        boolean applyRules = "Y".equals(context.get("applyRules"));
        if (applyRules && MrpServices.MODE_CONSTRAINED.equals(requestedMode)) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE,
                    "ManufacturingMrpApplyRulesOnlyUnconstrained", UtilMisc.toMap("mrpModeEnumId", requestedMode),
                    locale));
        }
        // A rule for the whole run, in a mode every member then plans in and none reads, could only be ignored.
        if (UtilValidate.isNotEmpty(groupPickRuleId) && UtilValidate.isNotEmpty(requestedMode)
                && !MrpRuleInForce.modeTakesRules(requestedMode, applyRules)) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpRuleModeTakesNoRules",
                    UtilMisc.toMap("mrpModeEnumId", requestedMode), locale));
        }
        // One moment for the whole cycle: the members, their lanes and their levels are all read as of it.
        Timestamp now = UtilDateTime.nowTimestamp();

        List<String> members;
        try {
            if (EntityQuery.use(delegator).from("FacilityGroup").where("facilityGroupId", facilityGroupId)
                    .queryOne() == null) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                        "ManufacturingMrpFacilityGroupIsNotValid", UtilMisc.toMap("facilityGroupId", facilityGroupId),
                        locale));
            }
            members = membersOf(delegator, facilityGroupId, now);
        } catch (GenericEntityException e) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpFacilityGroupCannotBeLoad",
                    UtilMisc.toMap("errorString", e.getMessage()), locale));
        }
        // A cycle that plans nothing and reports success is the worst outcome available: the planner believes the
        // network is planned.
        if (members.isEmpty()) {
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE,
                    "ManufacturingMrpFacilityGroupIsNotAssociatedToFacility",
                    UtilMisc.toMap("facilityGroupId", facilityGroupId), locale));
        }
        Map<String, String> memberRuleIds = new LinkedHashMap<>();
        Map<?, ?> requestedRules = (Map<?, ?>) context.get("memberRuleIds");
        if (requestedRules != null) {
            for (Map.Entry<?, ?> entry : requestedRules.entrySet()) {
                if (UtilValidate.isNotEmpty((String) entry.getValue())) {
                    memberRuleIds.put((String) entry.getKey(), (String) entry.getValue());
                }
            }
        }
        // A rule for a facility the cycle does not plan would otherwise be dropped without a word.
        for (String facilityId : memberRuleIds.keySet()) {
            if (!members.contains(facilityId)) {
                return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpMemberRuleNotAMember",
                        UtilMisc.toMap("facilityId", facilityId, "facilityGroupId", facilityGroupId), locale));
            }
        }
        // Transfer planning (OFBIZ-7356): plan by level, highest first, so every in-run source is planned after
        // the destinations drawing on it; a facility with two levels stops the run here, before anything is written.
        // Transfers are planned by the Constrained engine only, which also plans every member of a run with Apply
        // planning rules; a classic Unconstrained cycle must not change: a cycle whose members all plan classic
        // resolves no network and keeps the membership order, with no new reason to refuse.
        MrpTransferNetwork network = null;
        List<Object> msgResult = new LinkedList<>();
        if (applyRules || anyMemberPlansConstrained(delegator, members, requestedMode)) {
            try {
                network = MrpTransferNetwork.forGroupRun(delegator, now, members);
            } catch (MrpRunFailure e) {
                return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, e.getLabel(), e.getParams(),
                        locale));
            } catch (GenericEntityException e) {
                // The label names whatever could not be planned; here that is the whole group.
                Debug.logError(e, "Facility group MRP: could not read the transfer lanes for " + facilityGroupId,
                        MODULE);
                return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE,
                        "ManufacturingMrpTransferNetworkNotReadable",
                        UtilMisc.toMap("facilityId", facilityGroupId, "errorString", e.getMessage()), locale));
            }
            members = network.runOrder();
            for (MrpTransferNetwork.Report report : network.reports()) {
                msgResult.add(UtilProperties.getMessage(MRP_RESOURCE, report.label(), report.params(), locale));
            }
        }
        // The rule each member plans under in this run, settled exactly as the member settles its own, so a source in
        // the run is netted under that rule rather than its default. A pick a member cannot use is left out here; the
        // member refuses it on its turn, and that fails the cycle.
        Map<String, String> runRuleIds = new HashMap<>();
        if (network != null) {
            for (String facilityId : members) {
                try {
                    MrpRuleInForce.SettledRule rule = MrpRuleInForce.settle(delegator,
                            MrpServices.resolveMode(delegator, facilityId, requestedMode),
                            appliesRules(delegator, facilityId, requestedMode, applyRules), facilityId,
                            facilityGroupId, memberRuleIds.get(facilityId), groupPickRuleId);
                    if (rule != null) {
                        runRuleIds.put(facilityId, rule.getMrpRuleId());
                    }
                } catch (GenericEntityException e) {
                    Debug.logError(e, "Facility group MRP: could not read the planning rules for " + facilityId,
                            MODULE);
                    return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE,
                            "ManufacturingMrpGroupMemberFailed", UtilMisc.toMap("facilityId", facilityId,
                                    "facilityGroupId", facilityGroupId, "errorString", e.getMessage()), locale));
                }
            }
        }
        long cycleStart = System.nanoTime();
        // What a cycle that never finished left for these facilities - the server stopped mid-run - goes before
        // anything is planned, so the members see only the plans of record.
        Map<String, Object> cleared;
        try {
            cleared = runStep(dispatcher, "removeUnfinishedMrpPlans", UtilMisc.toMap("facilityIds", members,
                    "userLogin", context.get("userLogin"), "locale", locale));
        } catch (GenericServiceException e) {
            cleared = ServiceUtil.returnError(e.getMessage());
        }
        if (ServiceUtil.isError(cleared)) {
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpGroupPlanNotCleared",
                    UtilMisc.toMap("facilityGroupId", facilityGroupId,
                            "errorString", ServiceUtil.getErrorMessage(cleared)), locale));
        }
        long clearMillis = (System.nanoTime() - cycleStart) / 1_000_000L;

        // What replacing the previous plans has to say comes before the members' own messages, as it is about the
        // plans the members replace; it is known only once they are replaced, at the end.
        int replacedMessagesAt = msgResult.size();
        // Per member, its whole run and - for a Constrained member - the engine's own phases, so a slow cycle says
        // which member was slow and on what. Reported only; nothing the cycle plans depends on it.
        Map<String, Map<String, Long>> memberTimings = new LinkedHashMap<>();
        // The runs of the members planned so far, removed again should a later member fail.
        List<String> memberRuns = new ArrayList<>();
        // The gaps the sources found on approved transfer requirements, written when the cycle publishes its plan.
        List<Object> approvedTransferGaps = new ArrayList<>();
        for (String facilityId : members) {
            // A member names its facility and never the group, or it would start a cycle of its own. It carries the
            // batch, so its plan is a draft of this cycle and the classic engine leaves the earlier members alone.
            Map<String, Object> memberIn = UtilMisc.toMap("facilityId", facilityId, "mrpBatchId", mrpBatchId,
                    "userLogin", context.get("userLogin"), "locale", locale);
            if (UtilValidate.isNotEmpty(requestedMode)) {
                memberIn.put("mrpMode", requestedMode);
            }
            // The box reaches only a member planned Unconstrained; one planned Constrained reads its rules anyway.
            if (appliesRules(delegator, facilityId, requestedMode, applyRules)) {
                memberIn.put("applyRules", "Y");
            }
            // The group goes under another name: facilityGroupId on executeMrp would start a cycle of its own. Every
            // member gets it, whatever its mode, so each requirement it proposes can be found with the group's.
            memberIn.put("runFacilityGroupId", facilityGroupId);
            if (memberRuleIds.containsKey(facilityId)) {
                memberIn.put("mrpRuleId", memberRuleIds.get(facilityId));
            }
            // Every member gets the rule picked for the whole run; its own pick and its mode decide whether it is used.
            if (UtilValidate.isNotEmpty(groupPickRuleId)) {
                memberIn.put("groupMrpRuleId", groupPickRuleId);
            }
            // The network resolved once for the cycle, and the rules its members plan under, so a source in the run
            // is netted under the rule it plans under in this run.
            if (network != null) {
                memberIn.put("transferNetwork", network);
                memberIn.put("runMemberRuleIds", runRuleIds);
            }
            // Handed to every member exactly as a single-facility run would receive them.
            MrpServices.copyNonEmpty(context, memberIn, "planningHorizonDays", "mrpName", "defaultYearsOffset",
                    "isSimulation");
            try {
                long memberStart = System.nanoTime();
                Map<String, Object> memberResult = runStep(dispatcher, "runMrp", memberIn);
                if (ServiceUtil.isError(memberResult)) {
                    return memberFailed(dispatcher, context, members, memberRuns, facilityId, facilityGroupId,
                            ServiceUtil.getErrorMessage(memberResult), locale);
                }
                Map<String, Long> timing = new LinkedHashMap<>();
                if (memberResult.get("timingMillis") instanceof Map) {
                    for (Map.Entry<?, ?> phase : ((Map<?, ?>) memberResult.get("timingMillis")).entrySet()) {
                        timing.put((String) phase.getKey(), ((Number) phase.getValue()).longValue());
                    }
                }
                timing.put("member", (System.nanoTime() - memberStart) / 1_000_000L);
                memberTimings.put(facilityId, timing);
                String mrpId = (String) memberResult.get("mrpId");
                if (UtilValidate.isNotEmpty(mrpId)) {
                    memberRuns.add(mrpId);
                }
                if (UtilValidate.isEmpty(mrpId) || !MrpRunHeader.inBatch(delegator, mrpId, mrpBatchId)) {
                    return memberFailed(dispatcher, context, members, memberRuns, facilityId, facilityGroupId,
                            UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpGroupMemberNoHeader",
                                    UtilMisc.toMap("mrpId", mrpId), locale), locale);
                }
                msgResult.add(plannedMessage(delegator, facilityId, mrpId, locale));
                if (memberResult.get("msgResult") instanceof List) {
                    msgResult.addAll((List<?>) memberResult.get("msgResult"));
                }
                if (memberResult.get("approvedTransferGaps") instanceof List) {
                    approvedTransferGaps.addAll((List<?>) memberResult.get("approvedTransferGaps"));
                }
            } catch (GenericServiceException | GenericEntityException e) {
                Debug.logError(e, "executeMrpForFacilityGroup: member " + facilityId + " of " + facilityGroupId
                        + " failed", MODULE);
                return memberFailed(dispatcher, context, members, memberRuns, facilityId, facilityGroupId,
                        e.getMessage(), locale);
            }
        }
        long publishStart = System.nanoTime();
        Map<String, Object> published;
        try {
            published = runStep(dispatcher, "publishMrpGroupRun", UtilMisc.toMap("mrpBatchId", mrpBatchId,
                    "facilityIds", members, "approvedTransferGaps", approvedTransferGaps,
                    "userLogin", context.get("userLogin"), "locale", locale));
        } catch (GenericServiceException e) {
            published = ServiceUtil.returnError(e.getMessage());
        }
        if (ServiceUtil.isError(published)) {
            Debug.logError("executeMrpForFacilityGroup: the plans of " + facilityGroupId + " could not be published: "
                    + ServiceUtil.getErrorMessage(published), MODULE);
            removeCycle(dispatcher, context, members, memberRuns, locale);
            return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpGroupPlanNotPublished",
                    UtilMisc.toMap("facilityGroupId", facilityGroupId,
                            "errorString", ServiceUtil.getErrorMessage(published)), locale));
        }
        if (published.get("msgResult") instanceof List) {
            msgResult.addAll(replacedMessagesAt, UtilGenerics.cast(published.get("msgResult")));
        }
        long cycleMillis = (System.nanoTime() - cycleStart) / 1_000_000L;
        Debug.logInfo("executeMrpForFacilityGroup: " + facilityGroupId + " planned " + members.size()
                + " member(s) in " + cycleMillis + " ms (removing unfinished plans " + clearMillis
                + " ms, replacing the previous plans " + (System.nanoTime() - publishStart) / 1_000_000L
                + " ms); per member (ms) " + memberTimings, MODULE);
        Map<String, Object> result = ServiceUtil.returnSuccess();
        result.put("mrpBatchId", mrpBatchId);
        result.put("facilitiesPlanned", members);
        result.put("msgResult", msgResult);
        result.put("memberTimings", memberTimings);
        return result;
    }

    /**
     * Whether any member is about to plan in Constrained mode, its mode resolved exactly as its own run resolves it.
     * Only then does the cycle resolve the transfer network, since transfers are planned by the Constrained engine
     * alone and an all-Unconstrained cycle must plan exactly as it did before.
     */
    private static boolean anyMemberPlansConstrained(Delegator delegator, List<String> members, String requestedMode) {
        for (String facilityId : members) {
            if (MrpServices.MODE_CONSTRAINED.equals(MrpServices.resolveMode(delegator, facilityId, requestedMode))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether Apply planning rules reaches this member: ticked for the run, and the member plans Unconstrained, its
     * mode resolved exactly as its own run resolves it.
     */
    private static boolean appliesRules(Delegator delegator, String facilityId, String requestedMode,
            boolean applyRules) {
        return applyRules && !MrpServices.MODE_CONSTRAINED.equals(MrpServices.resolveMode(delegator, facilityId,
                requestedMode));
    }

    /**
     * Run one step of the cycle - a member, the clean-up, the publication - in a transaction of its own, committed
     * when it ends, whatever transaction the cycle was called in.
     */
    private static Map<String, Object> runStep(LocalDispatcher dispatcher, String serviceName, Map<String, Object> in)
            throws GenericServiceException {
        return dispatcher.runSync(serviceName, in, STEP_TRANSACTION_TIMEOUT, true);
    }

    /**
     * A member's failure fails the cycle. The failed member's own transaction is already rolled back; what the
     * members before it committed is removed here, so every previous plan stays the plan of record exactly as it was.
     */
    private static Map<String, Object> memberFailed(LocalDispatcher dispatcher, Map<String, ? extends Object> context,
            List<String> members, List<String> memberRuns, String facilityId, String facilityGroupId,
            String errorString, Locale locale) {
        removeCycle(dispatcher, context, members, memberRuns, locale);
        return ServiceUtil.returnError(UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpGroupMemberFailed",
                UtilMisc.toMap("facilityId", facilityId, "facilityGroupId", facilityGroupId,
                        "errorString", errorString), locale));
    }

    /**
     * Remove everything a cycle that cannot finish has written: its members' drafts and their pegging, and the
     * events and headers of its member runs. Should this fail too, the rows are left as an unfinished cycle's, which
     * the next run of these facilities removes before it plans.
     */
    private static void removeCycle(LocalDispatcher dispatcher, Map<String, ? extends Object> context,
            List<String> members, List<String> memberRuns, Locale locale) {
        try {
            Map<String, Object> removed = runStep(dispatcher, "removeUnfinishedMrpPlans", UtilMisc.toMap(
                    "facilityIds", members, "mrpIds", memberRuns, "userLogin", context.get("userLogin"),
                    "locale", locale));
            if (ServiceUtil.isError(removed)) {
                Debug.logError("executeMrpForFacilityGroup: the drafts of the failed cycle over " + members
                        + " could not be removed: " + ServiceUtil.getErrorMessage(removed), MODULE);
            }
        } catch (GenericServiceException e) {
            Debug.logError(e, "executeMrpForFacilityGroup: the drafts of the failed cycle over " + members
                    + " could not be removed", MODULE);
        }
    }

    /**
     * One line per member for the cycle summary, read back from the header the member wrote. Which rule a member
     * planned under, and where it came from, is the engine's own message about that member.
     */
    private static String plannedMessage(Delegator delegator, String facilityId, String mrpId, Locale locale)
            throws GenericEntityException {
        GenericValue header = EntityQuery.use(delegator).from("MrpRun").where("mrpId", mrpId).queryOne();
        return UtilProperties.getMessage(MRP_RESOURCE, "ManufacturingMrpGroupMemberPlanned", UtilMisc.toMap(
                "facilityId", facilityId, "mrpId", mrpId, "mrpModeEnumId", header.getString("mrpModeEnumId")), locale);
    }
}
