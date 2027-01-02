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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilGenerics;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.entity.util.EntityUtil;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * The plan a facility-group run writes while its members are planned: a draft, until every member is planned.
 *
 * <p>A group run commits each member as it goes, so that what one transaction holds is bounded by one member rather
 * than by the whole network. Each member therefore writes its requirements as {@code REQ_DRAFT}, and its run header
 * open (no end date) under the run's batch, next to the plan of record it is about to replace, which stays exactly as
 * it was. Only when every member is planned is the previous plan removed and the drafts proposed, or simulated for a
 * simulation (Scenario Planning), in one transaction
 * ({@link #publishMrpGroupRun}). A run that fails removes its drafts instead, and so does the next run of the same
 * facilities when a run never got that far because the server stopped ({@link #removeUnfinishedPlans}).</p>
 *
 * <p>A draft can only become proposed, or simulated, and only by its run: nobody may approve part of a plan the rest
 * of the network was not planned against, and the status has no change in {@code StatusValidChange}.</p>
 */
public final class MrpDraftPlan {

    /** A requirement a facility-group run has proposed for a member while the rest of the group is being planned. */
    public static final String STATUS_DRAFT = "REQ_DRAFT";
    public static final String STATUS_PROPOSED = "REQ_PROPOSED";
    /** A requirement of a simulated run (Scenario Planning): never proposed, only approved or rejected. */
    public static final String STATUS_SIMULATED = "REQ_SIMULATED";
    private static final String MODULE = MrpDraftPlan.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";
    /** How many requirements one statement names, to keep each IN list short. */
    private static final int REQUIREMENT_BATCH = 500;
    /**
     * The facility group runs at work on this server, by batch. Their open member runs, and the drafts pegged under
     * them, are another run's plan in the making, never the leftovers of a run stopped with the server.
     */
    private static final Set<String> BATCHES_AT_WORK = ConcurrentHashMap.newKeySet();

    private MrpDraftPlan() {
    }

    /**
     * A facility group run starts its batch: until {@link #batchEnded}, no other run takes what it writes for a
     * leftover.
     *
     * @param mrpBatchId the batch of the group run
     */
    public static void batchStarted(String mrpBatchId) {
        BATCHES_AT_WORK.add(mrpBatchId);
    }

    /**
     * A facility group run is done with its batch, published or removed; should anything of it be left, the next run
     * of its facilities removes it.
     *
     * @param mrpBatchId the batch of the group run
     */
    public static void batchEnded(String mrpBatchId) {
        BATCHES_AT_WORK.remove(mrpBatchId);
    }

    /**
     * The status row a requirement is written with: the status it is created in, except that a draft gets the row of
     * the status it takes when its run publishes - proposed, or simulated for a simulation - dated when it was written,
     * by whom it was written.
     *
     * <p>A draft is never part of a plan anyone reads: it is published or removed with its run, row and all. Writing
     * its row as it will stand means publishing changes the requirement's own status and nothing else, which is the
     * whole difference between a published plan and one written outright. Changing the status of the row instead
     * would change its key, which Derby does in deferred mode, comparing each row it changes with every other: for a
     * large network that one step took longer than planning every member.</p>
     *
     * @param simulation whether the run writing it is a simulation (Scenario Planning)
     */
    public static String historyStatus(String statusId, boolean simulation) {
        return STATUS_DRAFT.equals(statusId) ? publishedStatus(simulation) : statusId;
    }

    /**
     * The status a run gives the requirements it writes: a draft in a facility-group run, which only the run itself
     * publishes once every member is planned; otherwise proposed, or simulated for a simulation.
     *
     * @param facilityGroupId the group of the run the requirement is written in, or null for a run of one facility
     * @param simulation whether the run is a simulation (Scenario Planning)
     */
    public static String proposalStatus(String facilityGroupId, boolean simulation) {
        return UtilValidate.isEmpty(facilityGroupId) ? publishedStatus(simulation) : STATUS_DRAFT;
    }

    /**
     * The status a requirement of a finished run stands in: simulated for a simulation, proposed otherwise.
     *
     * @param simulation whether the run is a simulation (Scenario Planning)
     */
    public static String publishedStatus(boolean simulation) {
        return simulation ? STATUS_SIMULATED : STATUS_PROPOSED;
    }

    /**
     * Service {@code removeUnfinishedMrpPlans}: remove what an unfinished facility-group run wrote for these
     * facilities, in its own transaction.
     */
    public static Map<String, Object> removeUnfinishedMrpPlans(DispatchContext ctx, Map<String, ? extends Object> context) {
        List<String> facilityIds = UtilGenerics.cast(context.get("facilityIds"));
        List<String> mrpIds = UtilGenerics.cast(context.get("mrpIds"));
        try {
            removeUnfinishedPlans(ctx.getDelegator(), facilityIds, mrpIds);
            return ServiceUtil.returnSuccess();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not remove the unfinished group run plans of " + facilityIds, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        }
    }

    /**
     * Remove what an unfinished facility-group run wrote for these facilities: their draft requirements with their
     * pegging, status and role rows, and the events and headers of every member run left open.
     *
     * <p>Called by a group run that failed, for its own members, and at the start of every run, for the facilities it
     * is about to plan: a run stopped with the server never reached either its publication or its own clean-up. A
     * draft carries no run id, so the drafts of a group run still at work on this server are told apart by their
     * pegging, which names that run's member runs, and are left alone with those runs: every other draft of a facility
     * about to be planned is a leftover. The headers are the member runs that never finished: in a batch, with no end
     * date, and not of a batch at work. Whether a run is at work is known only to the server running it, so a facility
     * is planned by one server. Nothing of a plan of record is touched - its requirements are proposed or later, its
     * headers finished.</p>
     *
     * @param mrpIds further runs to remove, for a member whose header could not be found in its batch; may be null
     */
    public static void removeUnfinishedPlans(Delegator delegator, Collection<String> facilityIds,
            Collection<String> mrpIds) throws GenericEntityException {
        if (UtilValidate.isEmpty(facilityIds)) {
            return;
        }
        EntityCondition ofFacilities = EntityCondition.makeCondition("facilityId", EntityOperator.IN, facilityIds);
        // The member runs of a group run still at work stay, with the drafts pegged under them; the runs the caller
        // names go whatever their batch, as a group run that fails removes its own.
        List<String> batchesAtWork = new ArrayList<>(BATCHES_AT_WORK);
        Set<String> runsAtWork = new HashSet<>(batchesAtWork.isEmpty() ? new ArrayList<>()
                : EntityQuery.use(delegator).from("MrpRun").where(EntityCondition.makeCondition("mrpBatchId",
                        EntityOperator.IN, batchesAtWork)).getFieldList("mrpId"));
        if (mrpIds != null) {
            runsAtWork.removeAll(mrpIds);
        }
        Set<String> openRuns = new HashSet<>(EntityQuery.use(delegator).from("MrpRun").where(ofFacilities,
                EntityCondition.makeCondition("mrpBatchId", EntityOperator.NOT_EQUAL, null),
                EntityCondition.makeCondition("endDatetime", null)).getFieldList("mrpId"));
        openRuns.removeAll(runsAtWork);
        if (mrpIds != null) {
            openRuns.addAll(mrpIds);
        }
        List<GenericValue> drafts = EntityQuery.use(delegator).from("Requirement").where(ofFacilities,
                EntityCondition.makeCondition("statusId", STATUS_DRAFT)).queryList();
        if (!runsAtWork.isEmpty() && !drafts.isEmpty()) {
            List<String> atWork = peggedTo(delegator, EntityUtil.getFieldListFromEntityList(drafts, "requirementId",
                    true), runsAtWork);
            if (!atWork.isEmpty()) {
                drafts = EntityUtil.filterByCondition(drafts, EntityCondition.makeCondition("requirementId",
                        EntityOperator.NOT_IN, atWork));
            }
        }
        if (UtilValidate.isNotEmpty(drafts)) {
            // The pegging first: a draft's rows name other drafts as their parents.
            MrpConstrainedService.removePegging(delegator, drafts);
            List<String> draftIds = EntityUtil.getFieldListFromEntityList(drafts, "requirementId", true);
            for (int from = 0; from < draftIds.size(); from += REQUIREMENT_BATCH) {
                EntityCondition ofBatch = EntityCondition.makeCondition("requirementId", EntityOperator.IN,
                        draftIds.subList(from, Math.min(from + REQUIREMENT_BATCH, draftIds.size())));
                delegator.removeByCondition("RequirementStatus", ofBatch);
                delegator.removeByCondition("RequirementRole", ofBatch);
                delegator.removeByCondition("Requirement", ofBatch);
            }
        }
        if (!openRuns.isEmpty()) {
            EntityCondition ofRuns = EntityCondition.makeCondition("mrpId", EntityOperator.IN, openRuns);
            delegator.removeByCondition("MrpEvent", ofRuns);
            delegator.removeByCondition("MrpRun", ofRuns);
        }
        if (Debug.infoOn() && (!drafts.isEmpty() || !openRuns.isEmpty())) {
            Debug.logInfo("Removed " + drafts.size() + " draft requirement(s) and run(s) " + openRuns
                    + " of an unfinished facility group run for " + facilityIds, MODULE);
        }
    }

    /**
     * Service {@code publishMrpGroupRun}: once every member of a facility-group run is planned, make its plan the plan
     * of record, in one transaction.
     *
     * <p>First each member's previous plan is removed, exactly as a run used to clear it before planning - the
     * members the Constrained engine planned one by one, by their own keys, then the classic ones together - leaving this run's
     * events and headers out. Then the drafts become proposed, and every member's header replaces the previous one
     * and is stamped finished. Plain statements throughout, as one service call per requirement would make the
     * publication as slow as the run that wrote them.</p>
     *
     * <p>A requirement of a facility outside the run that loses the transfer requirement it was raised for is said in
     * the result's {@code msgResult}; one of a member needs no word, since the run has planned it again.</p>
     *
     * <p>The gaps the run's sources found on approved transfer requirements are written last: they belong to the plan
     * of record, so the run leaves them for now, and they are written against the plans as they stand once the
     * previous ones are gone, which is how a source used to find them.</p>
     *
     * <p>A draft already carries the one status row a requirement written outright has - {@code REQ_PROPOSED}, or
     * {@code REQ_SIMULATED} for a simulation - dated and signed when it was written ({@link #historyStatus}), so only
     * the requirement's own status changes here and the requirement then reads exactly as one written outright.</p>
     */
    public static Map<String, Object> publishMrpGroupRun(DispatchContext ctx, Map<String, ? extends Object> context) {
        Delegator delegator = ctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String mrpBatchId = (String) context.get("mrpBatchId");
        List<String> members = UtilGenerics.cast(context.get("facilityIds"));
        List<Map<String, Object>> approvedTransferGaps = UtilGenerics.cast(context.get("approvedTransferGaps"));
        List<Object> msgResult = new LinkedList<>();
        // Where the publication spends its time, phase by phase: reported only, so a slow one says what was slow.
        Map<String, Long> timing = new LinkedHashMap<>();
        long mark = System.nanoTime();
        try {
            List<GenericValue> headers = MrpRunHeader.ofBatch(delegator, mrpBatchId);
            Set<String> runIds = new HashSet<>(EntityUtil.getFieldListFromEntityList(headers, "mrpId", true));
            // A group run is a simulation as a whole (Scenario Planning): every member's header says the same.
            boolean simulation = headers.stream().anyMatch(header -> "Y".equals(header.getString("isSimulation")));
            // Each Constrained member replaces its plan of the rule it planned under, which may be its own pick, the
            // group's or its default (Scenario Planning).
            Map<String, MrpPlanKey> constrained = new HashMap<>();
            for (GenericValue header : headers) {
                // Every member the Constrained engine planned, an Unconstrained one with planning rules included,
                // replaces the plan of its own key; only the classic members are cleared together below.
                if (!MrpPlanKey.of(header).isClassic()) {
                    constrained.put(header.getString("facilityId"), MrpPlanKey.of(header));
                }
            }
            List<String> classicMembers = new ArrayList<>();
            Set<String> replanned = new HashSet<>(members);
            for (String facilityId : members) {
                if (constrained.containsKey(facilityId)) {
                    Map<String, Object> cleared = MrpConstrainedService.reInitializeConstrainedPlan(delegator,
                            constrained.get(facilityId), simulation, replanned, runIds, locale);
                    if (ServiceUtil.isError(cleared)) {
                        return cleared;
                    }
                    if (cleared.get("msgResult") instanceof List) {
                        msgResult.addAll(UtilGenerics.cast(cleared.get("msgResult")));
                    }
                } else {
                    classicMembers.add(facilityId);
                }
            }
            mark = lap(timing, "constrainedPlans", mark);
            Map<String, Object> cleared = MrpServices.clearUnconstrainedPlans(delegator, classicMembers, simulation,
                    runIds);
            if (ServiceUtil.isError(cleared)) {
                return cleared;
            }
            mark = lap(timing, "unconstrainedPlans", mark);
            // After the previous plans are gone, as each source wrote them while those plans were already cleared.
            if (approvedTransferGaps != null) {
                for (Map<String, Object> gap : approvedTransferGaps) {
                    MrpConstrainedService.recordOutboundGap(delegator, (String) gap.get("facilityId"),
                            (String) gap.get("requirementId"), (String) gap.get("productId"), (BigDecimal) gap.get("gap"));
                }
            }
            mark = lap(timing, "transferGaps", mark);
            proposeDrafts(delegator, members, runIds, publishedStatus(simulation), timing, mark);
            mark = System.nanoTime();
            MrpRunHeader.closeBatch(delegator, mrpBatchId);
            lap(timing, "headers", mark);
            Debug.logInfo("publishMrpGroupRun: batch " + mrpBatchId + " of " + members.size()
                    + " member(s) published; per phase (ms) " + timing, MODULE);
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not publish the plans of facility group run " + mrpBatchId, MODULE);
            return ServiceUtil.returnError(e.getMessage());
        } catch (MrpRunFailure e) {
            Debug.logError(e, "Could not publish the plans of facility group run " + mrpBatchId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, e.getLabel(), e.getParams(), locale));
        }
        Map<String, Object> result = ServiceUtil.returnSuccess();
        result.put("msgResult", msgResult);
        return result;
    }

    /**
     * The gap a member of a group run found on an approved transfer requirement it is the source of, kept for the run
     * to write when it publishes ({@link MrpConstrainedService#recordOutboundGap}).
     */
    static Map<String, Object> transferGap(String facilityId, String requirementId, String productId, BigDecimal gap) {
        return UtilMisc.toMap("facilityId", facilityId, "requirementId", requirementId, "productId", productId,
                "gap", gap);
    }

    /**
     * The transfer requirements on a source that the members of a facility-group run planned so far have proposed in
     * that run: drafts, pegged under one of the run's member runs. A draft carries no run id, so its pegging names the
     * run; a draft of any other run, and a member's previous plan, still on file until the run publishes, are never
     * among them.
     */
    static List<GenericValue> transferDraftsOfRun(Delegator delegator, String mrpBatchId, String sourceFacilityId)
            throws GenericEntityException {
        List<String> runs = EntityUtil.getFieldListFromEntityList(MrpRunHeader.ofBatch(delegator, mrpBatchId), "mrpId",
                true);
        List<GenericValue> drafts = EntityQuery.use(delegator).from("Requirement").where("requirementTypeId",
                "TRANSFER_REQUIREMENT", "facilityIdFrom", sourceFacilityId, "statusId", STATUS_DRAFT).queryList();
        if (runs.isEmpty() || drafts.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> draftIds = EntityUtil.getFieldListFromEntityList(drafts, "requirementId", true);
        Set<String> ofRun = new HashSet<>();
        for (int from = 0; from < draftIds.size(); from += REQUIREMENT_BATCH) {
            ofRun.addAll(EntityQuery.use(delegator).from(MrpPegging.ENTITY).where(
                    EntityCondition.makeCondition("requirementId", EntityOperator.IN,
                            draftIds.subList(from, Math.min(from + REQUIREMENT_BATCH, draftIds.size()))),
                    EntityCondition.makeCondition("mrpId", EntityOperator.IN, runs)).getFieldList("requirementId"));
        }
        return EntityUtil.filterByCondition(drafts, EntityCondition.makeCondition("requirementId", EntityOperator.IN,
                ofRun));
    }

    /**
     * Every draft requirement this run's members proposed for these facilities gets the status the run publishes it in: proposed, or simulated for
     * a simulation (Scenario Planning). The drafts are read once and changed by their ids alone, a few hundred per
     * statement: a statement that found its rows by the status it changes would make Derby compare each row with every
     * other, as one statement for a whole network did for many minutes.
     *
     * @param statusId the status the drafts are published in ({@link #publishedStatus})
     */
    private static void proposeDrafts(Delegator delegator, List<String> facilityIds, Set<String> runIds, String statusId,
            Map<String, Long> timing, long start) throws GenericEntityException {
        long mark = start;
        List<String> draftIds = EntityQuery.use(delegator).from("Requirement").where(
                EntityCondition.makeCondition("facilityId", EntityOperator.IN, facilityIds),
                EntityCondition.makeCondition("statusId", STATUS_DRAFT)).getFieldList("requirementId");
        // Only this run's: another group run planning the same facilities at the same time has drafts there too.
        draftIds = peggedTo(delegator, draftIds, runIds);
        mark = lap(timing, "findDrafts", mark);
        for (int from = 0; from < draftIds.size(); from += REQUIREMENT_BATCH) {
            delegator.storeByCondition("Requirement", UtilMisc.toMap("statusId", statusId),
                    EntityCondition.makeCondition("requirementId", EntityOperator.IN,
                            draftIds.subList(from, Math.min(from + REQUIREMENT_BATCH, draftIds.size()))));
        }
        lap(timing, "requirements", mark);
        timing.put("drafts", (long) draftIds.size());
    }

    /**
     * Those of these requirements that a pegging row names under one of these runs, read a few hundred at a time. A
     * draft carries no run id, and every requirement a run proposes is pegged under that run.
     */
    private static List<String> peggedTo(Delegator delegator, List<String> requirementIds, Collection<String> runIds)
            throws GenericEntityException {
        Set<String> pegged = new HashSet<>();
        if (!runIds.isEmpty()) {
            List<String> runs = new ArrayList<>(runIds);
            for (int from = 0; from < requirementIds.size(); from += REQUIREMENT_BATCH) {
                pegged.addAll(EntityQuery.use(delegator).from(MrpPegging.ENTITY).where(
                        EntityCondition.makeCondition("requirementId", EntityOperator.IN,
                                requirementIds.subList(from, Math.min(from + REQUIREMENT_BATCH, requirementIds.size()))),
                        EntityCondition.makeCondition("mrpId", EntityOperator.IN, runs)).getFieldList("requirementId"));
            }
        }
        List<String> kept = new ArrayList<>(requirementIds);
        kept.retainAll(pegged);
        return kept;
    }

    /** Charge the milliseconds since {@code mark} to a phase, and return the new mark. */
    private static long lap(Map<String, Long> timing, String phase, long mark) {
        long now = System.nanoTime();
        timing.merge(phase, (now - mark) / 1_000_000L, Long::sum);
        return now;
    }
}
