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
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.masterplanner.MrpConstrainedService.Demand;

/**
 * Which demand classes are planned, and the order they are served in, taken from the planning rule in force where
 * there is one.
 *
 * <p>The engine's own constants remain the <em>identity</em> of each class; this supplies the <em>order</em>, so
 * demands are collected with the constant that says what kind they are and only the sort consults the rule.
 * A rule that ranks demand types plans only those types. With no rule, or a rule that ranks nothing, every class
 * is planned in the engine's default order.</p>
 */
public final class MrpDemandPriority {

    private static final String MODULE = MrpDemandPriority.class.getName();

    /**
     * The demand types this engine plans, each with the engine's class for it, in default order.
     *
     * <p>A demand type is the {@code MrpEventType} a demand is recorded as - the same id its {@code MrpEvent} and
     * its {@code RequirementPegging} rows carry - so a rule ranks the ids the planner sees on the plan, and nothing
     * translates between two vocabularies. Each id here is seeded with class {@code MRP_EVTC_DEMAND}.</p>
     */
    private static final Map<String, Integer> DEFAULTS = UtilMisc.toMap(
            "SALES_ORDER_SHIP", Demand.PRIORITY_SALES_ORDER,
            "MANUF_ORDER_REQ", Demand.PRIORITY_PRODUCTION_RUN,
            "INTERNAL_REQ_REQ", Demand.PRIORITY_INTERNAL_REQUIREMENT,
            "INV_XFER_REQ", Demand.PRIORITY_TRANSFER_OUT,
            "TRANSFER_REQ_REQ", Demand.PRIORITY_TRANSFER_REQ,
            "REQUIRED_MRP", Demand.PRIORITY_SAFETY_STOCK,
            "SALES_FORECAST", Demand.PRIORITY_FORECAST);
    /** The class of the MRP event types a rule may rank. */
    public static final String DEMAND_CLASS = "MRP_EVTC_DEMAND";

    /**
     * The engine's own class value -> the rank it is served at, for the classes the rule's ladder names; empty when
     * the rule has no ladder, which plans every class at its own constant.
     */
    private final Map<Integer, Integer> rankByClass;
    /** Whether dated demand is served before undated inside a class; absent means yes. */
    private final boolean datedFirst;

    MrpDemandPriority(Map<Integer, Integer> rankByClass, boolean datedFirst) {
        this.rankByClass = rankByClass;
        this.datedFirst = datedFirst;
    }

    /**
     * Resolve the ladder of the rule in force, which {@link MrpRuleInForce} decides.
     *
     * <p>A rule ranks demand types by {@code sequenceNum}; see {@link #rankLadder} for how numbers become ranks,
     * including what a shared number means. A rule that ranks any type plans only the types it ranks: leaving a
     * type out of the ladder is how a planner keeps that kind of demand away from the facilities the rule plans,
     * and the run reports what each type left out left unplanned. A rule without ladder rows says nothing about
     * demand types, so it plans every type in the engine's own order, as no rule does.</p>
     *
     * @param asOf the moment whose ladder applies - a run's own start, so a plan is sorted by the rule as it
     *     stood then, even if a planner corrects the rule while the run is in progress
     */
    public static MrpDemandPriority forRule(Delegator delegator, String mrpRuleId, Timestamp asOf) {
        // Absent means Y, which is what the engine already does - undated demands sort last inside their
        // class - so a rule that says nothing about this changes nothing.
        boolean datedFirst = MrpRuleInForce.flagIsSet(delegator, mrpRuleId,
                MrpRuleInForce.SETTING_DATED_DEMAND_FIRST, true, asOf);
        Map<String, Long> ladder = new LinkedHashMap<>();
        for (GenericValue row : ladderRows(delegator, mrpRuleId, asOf)) {
            String demandType = row.getString("settingValue");
            if (!DEFAULTS.containsKey(demandType)) {
                Debug.logWarning("Constrained MRP: planning rule ranks unknown demand type " + demandType
                        + ", ignoring it", MODULE);
                continue;
            }
            ladder.put(demandType, row.getLong("sequenceNum"));
        }
        // No rule, or one that ranks nothing, leaves the ranks empty: every class is then planned at its own
        // constant, which is the engine's own order.
        return new MrpDemandPriority(rankLadder(ladder), datedFirst);
    }

    /**
     * Turn a ladder's sequence numbers into ranks, lowest number first.
     *
     * <p>The position in that order is the rank, not the number itself, so a planner may number rows 1, 2, 3 or
     * 10, 20, 30 and get the same plan. Types given the <b>same</b> number share one rank: the sort then serves
     * their demands together, by date, instead of exhausting one class before the next - which is how a planner
     * says two kinds of demand are equally urgent. A row with no number has no place to share and ranks after
     * every numbered row, on its own, in the order given.</p>
     *
     * @param sequenceByDemandType each ranked demand type and its sequence number, in a deterministic order
     * @return the engine's class value to the rank it is served at, for the types given
     */
    static Map<Integer, Integer> rankLadder(Map<String, Long> sequenceByDemandType) {
        List<Map.Entry<String, Long>> rows = new ArrayList<>(sequenceByDemandType.entrySet());
        // Stable, so tied and unnumbered rows keep the order given - which the query makes deterministic.
        rows.sort(Map.Entry.comparingByValue(Comparator.nullsLast(Comparator.naturalOrder())));
        Map<Integer, Integer> ranks = new LinkedHashMap<>();
        int position = 0;
        Long previous = null;
        for (Map.Entry<String, Long> row : rows) {
            if (position == 0 || row.getValue() == null || !row.getValue().equals(previous)) {
                position++;
            }
            previous = row.getValue();
            ranks.put(DEFAULTS.get(row.getKey()), position);
        }
        return ranks;
    }

    /** The ladder rows in force at a moment, in the planner's order, ties in the order they were entered. */
    private static List<GenericValue> ladderRows(Delegator delegator, String mrpRuleId, Timestamp asOf) {
        if (UtilValidate.isEmpty(mrpRuleId)) {
            return new ArrayList<>();
        }
        try {
            return EntityQuery.use(delegator).from("MrpRuleSetting")
                    .where("mrpRuleId", mrpRuleId, "settingEnumId", MrpRuleInForce.SETTING_DEMAND_PRIORITY)
                    .filterByDate(asOf)
                    .orderBy("sequenceNum", "mrpRuleSettingSeqId").queryList();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Constrained MRP: could not read the demand priority ladder of rule "
                    + mrpRuleId + "; the default order applies", MODULE);
            return new ArrayList<>();
        }
    }

    /**
     * Where a demand of this class is served, lower first.
     *
     * <p>Without a ladder, the class's own constant. A class the ladder does not name is not planned at all (see
     * {@link #plans}) and is taken out before the sort; it answers its own constant only so the order stays total.</p>
     */
    public int rankOf(int priorityClass) {
        Integer rank = rankByClass.get(priorityClass);
        return rank == null ? priorityClass : rank;
    }

    /**
     * Whether demand of this class is planned under the rule: always without a ladder, otherwise only when the
     * ladder names its type.
     */
    public boolean plans(int priorityClass) {
        return rankByClass.isEmpty() || rankByClass.containsKey(priorityClass);
    }

    /**
     * Whether dated demand is served ahead of undated <b>within</b> a rank - one class, or the classes a rule
     * gives the same sequence number.
     *
     * <p>Never across ranks: the rank is decided before this is consulted, so no demand of a lower rank overtakes
     * one of a higher rank whatever their dates.</p>
     */
    public boolean isDatedFirst() {
        return datedFirst;
    }

    /**
     * The demand types the rule in force does not plan, in the engine's default order; empty when it has no ladder,
     * or ranks every type.
     */
    public List<String> getUnplannedDemandTypes() {
        List<Map.Entry<String, Integer>> types = new ArrayList<>(DEFAULTS.entrySet());
        types.sort(Map.Entry.comparingByValue());
        List<String> unplanned = new ArrayList<>();
        for (Map.Entry<String, Integer> type : types) {
            if (!plans(type.getValue())) {
                unplanned.add(type.getKey());
            }
        }
        return unplanned;
    }

    /**
     * Take out of {@code demands} every demand whose class the rule does not plan.
     *
     * <p>Done before planning, so a demand the rule does not plan writes no event and raises no requirement. The
     * count is kept per type, and every type the rule does not plan is listed even when it left nothing out, so the
     * planner sees a type missing from the ladder before it matters.</p>
     *
     * @param demands the demands collected for the facility; changed in place
     * @return each demand type the rule does not plan, in the engine's default order, to how many demands of it were
     *     taken out; empty when the rule plans every type
     */
    public Map<String, Integer> removeUnplanned(List<Demand> demands) {
        Map<String, Integer> removed = new LinkedHashMap<>();
        for (String demandType : getUnplannedDemandTypes()) {
            removed.put(demandType, 0);
        }
        if (removed.isEmpty()) {
            return removed;
        }
        for (Iterator<Demand> it = demands.iterator(); it.hasNext();) {
            Demand demand = it.next();
            if (!plans(demand.getPriorityClass())) {
                it.remove();
                removed.merge(typeOf(demand.getPriorityClass()), 1, Integer::sum);
            }
        }
        return removed;
    }

    /**
     * Rank each transfer requirement as the demand it serves at its destination, its origin (ruling 17), and take out
     * those this ladder plans none of the origins of.
     *
     * <p>A transfer requirement with several origins, an aggregated one serving an order and a replenishment, is
     * planned whole, so it ranks as the origin this ladder serves first, as its date is already the earliest need
     * among them. One with no origin of a type the engine plans, made by hand, keeps the transfer requirement's own
     * class. One whose origins the ladder leaves out is not planned here: the planner of this facility has chosen not
     * to plan that kind of demand at it, and a transfer is no way around that.</p>
     *
     * @param demands the demands collected for the facility; changed in place
     * @return the transfer requirements taken out, in the order they were collected
     */
    public List<Demand> rankTransfersByOrigin(List<Demand> demands) {
        List<Demand> removed = new ArrayList<>();
        for (Iterator<Demand> it = demands.iterator(); it.hasNext();) {
            Demand demand = it.next();
            List<Integer> classes = demand.getOriginTypes().stream().map(DEFAULTS::get).filter(Objects::nonNull)
                    .toList();
            if (classes.isEmpty()) {
                continue;
            }
            Integer first = classes.stream().filter(this::plans).min(Comparator.comparingInt(this::rankOf))
                    .orElse(null);
            if (first == null) {
                it.remove();
                removed.add(demand);
            } else {
                demand.rankAs(first);
            }
        }
        return removed;
    }

    /** The engine's class of a demand type; null for a type the engine does not plan. */
    public static Integer classOf(String demandType) {
        return DEFAULTS.get(demandType);
    }

    /** The demand type id of an engine class, or the class itself, as text, for a class no type maps to. */
    public static String typeOfClass(int priorityClass) {
        return typeOf(priorityClass);
    }

    /** The demand type id of an engine class, or the class itself, as text, for a class no type maps to. */
    private static String typeOf(int priorityClass) {
        for (Map.Entry<String, Integer> type : DEFAULTS.entrySet()) {
            if (type.getValue() == priorityClass) {
                return type.getKey();
            }
        }
        return String.valueOf(priorityClass);
    }

    /**
     * The demand types this engine can serve, for validation of a rule being saved.
     *
     * <p>A rule may only rank a type the engine knows. Ranking one it does not - a type belonging to a
     * feature that is not built yet - would rank nothing at all, silently.</p>
     */
    public static Set<String> knownDemandTypes() {
        return Collections.unmodifiableSet(DEFAULTS.keySet());
    }

    /**
     * The name a planner knows a demand type by, in the planner's language: its {@code eventTypeName}, else its
     * description, else the id itself, so a message still names the type when the seed data lacks a name for it.
     */
    public static String nameOf(Delegator delegator, String mrpEventTypeId, Locale locale) {
        try {
            GenericValue type = EntityQuery.use(delegator).from("MrpEventType")
                    .where("mrpEventTypeId", mrpEventTypeId).cache(true).queryOne();
            if (type != null && UtilValidate.isNotEmpty(type.getString("eventTypeName"))) {
                return (String) type.get("eventTypeName", locale);
            }
            if (type != null && UtilValidate.isNotEmpty(type.getString("description"))) {
                return (String) type.get("description", locale);
            }
        } catch (GenericEntityException e) {
            Debug.logWarning(e, "Constrained MRP: could not read MRP event type " + mrpEventTypeId, MODULE);
        }
        return mrpEventTypeId;
    }
}
