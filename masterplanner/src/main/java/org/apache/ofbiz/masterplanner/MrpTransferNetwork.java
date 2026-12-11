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
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;

/**
 * Where each destination may draw from, and how long carriage takes (design §7.2–7.4d, §8.7, §11.1–11.3).
 *
 * <p>Three lane levels, never merged: a product's own list at the destination; otherwise the group lanes into any
 * group the destination belongs to, by lane priority and then the source group's member order; otherwise — only
 * when no group lane reaches the destination at all — its own facility lanes. Each source counts once, at its first
 * position, and the destination is never its own source. In a group run a destination may draw only on members
 * planned after it, or on facilities outside the run (§7.4a). Transit comes from the pair's facility lane in any
 * case; none recorded is zero, and the pair is flagged so the run can say so.</p>
 *
 * <p>Resolved once per run from rows read as of the run's start and held read-only; a candidate list is then a
 * lookup. The group lane entries are held once per destination group (§7.4d). Only the parts claimed for residuals
 * made from spare are added during the run (decision 2026-10-09, item 11).</p>
 */
public final class MrpTransferNetwork {

    /** A FacilityGroupAssoc lane: every member of the source group may supply every member of the destination's. */
    public record GroupLane(String sourceGroupId, String destinationGroupId, long sequenceNum) { }
    /** A FacilityGroupMember row in force, its sequenceNum ordering the sources a group lane offers. */
    public record Membership(String facilityGroupId, String facilityId, long sequenceNum) { }
    /**
     * A FacilityAssoc row: the pair's transit and transfer time fence (OFBIZ-13900), and a lane of its own for a
     * destination no group lane reaches.
     */
    public record FacilityLane(String sourceFacilityId, String destinationFacilityId, Long sequenceNum,
            BigDecimal transitTime, Long planFreezeFence) { }
    /** A ProductFacilityAssoc row: a product's own source list at a destination, replacing every other lane. */
    public record ProductLane(String productId, String sourceFacilityId, String destinationFacilityId,
            long sequenceNum) { }
    /** One source a destination may ask, with the carriage days the search walks and whether they were recorded. */
    public record Candidate(String sourceFacilityId, int transitDays, boolean transitRecorded) { }
    /** A message for the run's result, as a label and its parameters, so it is rendered in the caller's locale. */
    public record Report(String label, Map<String, Object> params) { }
    /** A part claimed at a source for a residual made from its spare, from the date the parts are ready. */
    public record PartClaim(Timestamp date, BigDecimal quantity) { }

    /**
     * Which of the three lane levels a destination's candidates for a product come from (design §7.2-7.4): its
     * product's own list, the group lanes into its groups, or - only when no group lane reaches it - its own
     * facility lanes. A destination on its own facility lanes never sends a residual, so the search asks which.
     */
    public enum LaneLevel { PRODUCT_LIST, GROUP_LANES, FACILITY_LANES }

    /** The lane rows a network is resolved from, already dated and typed by whoever read them. */
    public static final class Rows {
        // ALLOW PUBLIC FIELDS: the loader fills these lists in place, and the rows carry no behaviour of their own.
        public final List<GroupLane> groupLanes = new ArrayList<>();
        public final List<Membership> memberships = new ArrayList<>();
        public final List<FacilityLane> facilityLanes = new ArrayList<>();
        public final List<ProductLane> productLanes = new ArrayList<>();
        public final Map<String, Long> groupLevels = new HashMap<>();
        // FORBID PUBLIC FIELDS
    }

    static final String LANE_TYPE = "BACKUP_FACILITY";

    private record Entry(long laneSequence, long memberSequence, String facilityId) { }

    private final Rows rows;
    private final List<String> runOrder;
    private final List<GroupLane> usableGroupLanes = new ArrayList<>();
    private final Map<String, List<Entry>> entriesByDestinationGroup = new HashMap<>();
    private final Map<String, FacilityLane> transitByPair = new HashMap<>();
    private final List<Report> reports = new ArrayList<>();
    /**
     * The one thing the network holds that changes during the run: parts claimed for residuals made from spare,
     * by source and product. A claimed part has no document a later member could read, so it is kept here.
     */
    private final Map<String, List<PartClaim>> partClaims = new HashMap<>();

    private MrpTransferNetwork(Rows rows, List<String> runOrder) {
        this.rows = rows;
        this.runOrder = runOrder;
    }

    /** Resolves the rows for a run planning these facilities in this order; empty for a single facility. */
    public static MrpTransferNetwork of(Rows rows, List<String> runOrder) {
        MrpTransferNetwork network = new MrpTransferNetwork(rows, List.copyOf(runOrder));
        for (GroupLane lane : rows.groupLanes) {
            Long from = rows.groupLevels.get(lane.sourceGroupId());
            Long to = rows.groupLevels.get(lane.destinationGroupId());
            if (from != null && to != null && from > to) {
                network.reports.add(new Report("ManufacturingMrpTransferLaneAgainstLevels", UtilMisc.toMap(
                        "facilityGroupId", lane.sourceGroupId(), "facilityGroupIdTo", lane.destinationGroupId(),
                        "level", from, "levelTo", to)));
                continue;
            }
            network.usableGroupLanes.add(lane);
        }
        for (FacilityLane lane : rows.facilityLanes) {
            network.transitByPair.putIfAbsent(lane.sourceFacilityId() + "|" + lane.destinationFacilityId(), lane);
        }
        if (UtilValidate.isNotEmpty(runOrder)) {
            Map<String, Long> levels = facilityLevels(rows, runOrder);
            for (String member : runOrder) {
                if (levels.get(member) == null && network.isASource(member)) {
                    network.reports.add(new Report("ManufacturingMrpTransferSourceWithoutLevel",
                            UtilMisc.toMap("facilityId", member)));
                }
            }
        }
        return network;
    }

    /** Each facility's level from its levelled groups; a facility given two fails the run (§3.8). */
    public static Map<String, Long> facilityLevels(Rows rows, Collection<String> facilities) {
        Map<String, Set<Long>> found = new HashMap<>();
        for (Membership m : rows.memberships) {
            Long level = rows.groupLevels.get(m.facilityGroupId());
            if (level != null && facilities.contains(m.facilityId())) {
                found.computeIfAbsent(m.facilityId(), k -> new TreeSet<>()).add(level);
            }
        }
        Map<String, Long> levels = new HashMap<>();
        for (String facility : facilities) {
            Set<Long> of = found.getOrDefault(facility, Collections.emptySet());
            if (of.size() > 1) {
                throw new MrpRunFailure("ManufacturingMrpTransferTwoLevels",
                        UtilMisc.toMap("facilityId", facility, "levels", of.toString()));
            }
            levels.put(facility, UtilValidate.isEmpty(of) ? null : of.iterator().next());
        }
        return levels;
    }

    /**
     * The order a group run plans its members in (§11.1, §11.3): members with no level first, then the highest
     * level first, each keeping the run group's own order — the input order, which is its sequence then facility.
     */
    public static List<String> planningOrder(List<String> membersInGroupOrder, Map<String, Long> levels) {
        List<String> ordered = new ArrayList<>(membersInGroupOrder);
        ordered.sort(Comparator.comparingLong(f -> levels.get(f) == null ? Long.MIN_VALUE : -levels.get(f)));
        return ordered;
    }

    /** The network a single facility is planned against: its lanes as configured, with no planning order (T14). */
    public static MrpTransferNetwork forFacility(Delegator delegator, Timestamp asOf, String facilityId)
            throws GenericEntityException {
        return of(read(delegator, asOf, List.of(facilityId)), Collections.emptyList());
    }

    /**
     * The network of a group run, resolved once before any member is planned: the members put in planning order
     * by level, and a member given two levels refused before anything is planned (§3.8, §11.1).
     */
    public static MrpTransferNetwork forGroupRun(Delegator delegator, Timestamp asOf,
            List<String> membersInGroupOrder) throws GenericEntityException {
        Rows rows = read(delegator, asOf, membersInGroupOrder);
        return of(rows, planningOrder(membersInGroupOrder, facilityLevels(rows, membersInGroupOrder)));
    }

    /** Where the destination may draw this product from, in the order to ask (§7.2, §7.3, §7.4a). */
    public List<Candidate> candidates(String destination, String productId) {
        List<String> sources = productSources(destination, productId);
        if (UtilValidate.isEmpty(sources)) {
            sources = reachedByGroupLane(destination) ? groupSources(destination) : facilitySources(destination);
        }
        Set<String> once = new LinkedHashSet<>(sources);
        once.remove(destination);
        List<Candidate> candidates = new ArrayList<>();
        int destinationAt = runOrder.indexOf(destination);
        for (String source : once) {
            int sourceAt = runOrder.indexOf(source);
            if (destinationAt >= 0 && sourceAt >= 0 && sourceAt <= destinationAt) {
                continue;
            }
            FacilityLane pair = transitByPair.get(source + "|" + destination);
            boolean recorded = pair != null && pair.transitTime() != null;
            candidates.add(new Candidate(source, recorded ? pair.transitTime().intValue() : 0, recorded));
        }
        return candidates;
    }

    /**
     * The level {@link #candidates} draws the destination's list for this product from. A destination no level
     * reaches at all is on its facility lanes, which are then empty.
     */
    public LaneLevel laneLevel(String destination, String productId) {
        if (UtilValidate.isNotEmpty(productSources(destination, productId))) {
            return LaneLevel.PRODUCT_LIST;
        }
        return reachedByGroupLane(destination) ? LaneLevel.GROUP_LANES : LaneLevel.FACILITY_LANES;
    }

    /** Carriage days for the pair in this direction, whatever allowed it; zero when none is recorded (§3.2). */
    public int transitDays(String source, String destination) {
        FacilityLane pair = transitByPair.get(source + "|" + destination);
        return pair == null || pair.transitTime() == null ? 0 : pair.transitTime().intValue();
    }

    /**
     * The transfer time fence of the pair in this direction, in working days, whatever lane allowed the transfer, as
     * {@link #transitDays} is read; null when the pair has no FacilityAssoc row or no fence on it (OFBIZ-13900).
     */
    public Long planFreezeFence(String source, String destination) {
        FacilityLane pair = transitByPair.get(source + "|" + destination);
        return pair == null ? null : pair.planFreezeFence();
    }

    /** The members of a group run, in the order they are planned; empty for a single facility. */
    public List<String> runOrder() {
        return runOrder;
    }

    /**
     * Records a part a residual will be made from at its source (decision 2026-10-09, item 11). The network is the
     * one object a group run hands every member, so a member planned later finds the part claimed; the residual
     * itself is a requirement the later member reads, but the parts counted for it are not.
     */
    public void claimPart(String sourceFacilityId, String productId, Timestamp date, BigDecimal quantity) {
        partClaims.computeIfAbsent(sourceFacilityId + "|" + productId, k -> new ArrayList<>())
                .add(new PartClaim(date, quantity));
    }

    /** The parts of this product claimed at the source so far in this run, in the order they were claimed. */
    public List<PartClaim> partsClaimed(String sourceFacilityId, String productId) {
        return Collections.unmodifiableList(partClaims.getOrDefault(sourceFacilityId + "|" + productId,
                Collections.emptyList()));
    }

    /** What the run reports about the network: lanes against the levels, members with no level that are sources. */
    public List<Report> reports() {
        return Collections.unmodifiableList(reports);
    }

    private List<String> productSources(String destination, String productId) {
        List<ProductLane> lanes = new ArrayList<>();
        for (ProductLane lane : rows.productLanes) {
            if (lane.destinationFacilityId().equals(destination) && lane.productId().equals(productId)) {
                lanes.add(lane);
            }
        }
        lanes.sort(Comparator.comparingLong(ProductLane::sequenceNum).thenComparing(ProductLane::sourceFacilityId));
        List<String> sources = new ArrayList<>();
        lanes.forEach(l -> sources.add(l.sourceFacilityId()));
        return sources;
    }

    private Set<String> groupsOf(String facilityId) {
        Set<String> groups = new HashSet<>();
        for (Membership m : rows.memberships) {
            if (m.facilityId().equals(facilityId)) {
                groups.add(m.facilityGroupId());
            }
        }
        return groups;
    }

    private boolean reachedByGroupLane(String destination) {
        Set<String> groups = groupsOf(destination);
        return usableGroupLanes.stream().anyMatch(l -> groups.contains(l.destinationGroupId()));
    }

    private List<String> groupSources(String destination) {
        List<Entry> entries = new ArrayList<>();
        for (String group : groupsOf(destination)) {
            entries.addAll(entriesByDestinationGroup.computeIfAbsent(group, this::entriesInto));
        }
        entries.sort(Comparator.comparingLong(Entry::laneSequence).thenComparingLong(Entry::memberSequence)
                .thenComparing(Entry::facilityId));
        List<String> sources = new ArrayList<>();
        entries.forEach(e -> sources.add(e.facilityId()));
        return sources;
    }

    private List<Entry> entriesInto(String destinationGroupId) {
        List<Entry> entries = new ArrayList<>();
        for (GroupLane lane : usableGroupLanes) {
            if (!lane.destinationGroupId().equals(destinationGroupId)) {
                continue;
            }
            for (Membership m : rows.memberships) {
                if (m.facilityGroupId().equals(lane.sourceGroupId())) {
                    entries.add(new Entry(lane.sequenceNum(), m.sequenceNum(), m.facilityId()));
                }
            }
        }
        return entries;
    }

    private List<String> facilitySources(String destination) {
        List<FacilityLane> lanes = new ArrayList<>();
        for (FacilityLane lane : rows.facilityLanes) {
            if (lane.destinationFacilityId().equals(destination)) {
                lanes.add(lane);
            }
        }
        lanes.sort(Comparator.comparing((FacilityLane l) -> l.sequenceNum() == null ? Long.MAX_VALUE
                : l.sequenceNum()).thenComparing(FacilityLane::sourceFacilityId));
        List<String> sources = new ArrayList<>();
        lanes.forEach(l -> sources.add(l.sourceFacilityId()));
        return sources;
    }

    private boolean isASource(String facilityId) {
        for (FacilityLane lane : rows.facilityLanes) {
            if (lane.sourceFacilityId().equals(facilityId)) {
                return true;
            }
        }
        for (ProductLane lane : rows.productLanes) {
            if (lane.sourceFacilityId().equals(facilityId)) {
                return true;
            }
        }
        Set<String> groups = groupsOf(facilityId);
        return usableGroupLanes.stream().anyMatch(l -> groups.contains(l.sourceGroupId()));
    }

    /** Lane rows as of the run's start, typed BACKUP_FACILITY (§7.3); product lists only for these destinations. */
    static Rows read(Delegator delegator, Timestamp asOf, Collection<String> destinations)
            throws GenericEntityException {
        Rows rows = new Rows();
        for (GenericValue group : EntityQuery.use(delegator).from("FacilityGroup")
                .where(EntityCondition.makeCondition("facilityGroupLevel", EntityOperator.NOT_EQUAL, null))
                .queryList()) {
            rows.groupLevels.put(group.getString("facilityGroupId"), group.getLong("facilityGroupLevel"));
        }
        Set<String> groups = new HashSet<>(rows.groupLevels.keySet());
        for (GenericValue lane : EntityQuery.use(delegator).from("FacilityGroupAssoc")
                .where("facilityGroupAssocTypeId", LANE_TYPE).filterByDate(asOf).queryList()) {
            rows.groupLanes.add(new GroupLane(lane.getString("facilityGroupId"), lane.getString("facilityGroupIdTo"),
                    sequence(lane.getLong("sequenceNum"))));
            groups.add(lane.getString("facilityGroupId"));
            groups.add(lane.getString("facilityGroupIdTo"));
        }
        List<EntityCondition> whose = new ArrayList<>();
        if (UtilValidate.isNotEmpty(groups)) {
            whose.add(EntityCondition.makeCondition("facilityGroupId", EntityOperator.IN, groups));
        }
        if (UtilValidate.isNotEmpty(destinations)) {
            whose.add(EntityCondition.makeCondition("facilityId", EntityOperator.IN, destinations));
        }
        Set<String> seen = new HashSet<>();
        if (UtilValidate.isNotEmpty(whose)) {
            for (GenericValue m : EntityQuery.use(delegator).from("FacilityGroupMember")
                    .where(EntityCondition.makeCondition(whose, EntityOperator.OR)).filterByDate(asOf)
                    .orderBy("facilityGroupId", "sequenceNum", "facilityId").queryList()) {
                if (seen.add(m.getString("facilityGroupId") + "|" + m.getString("facilityId"))) {
                    rows.memberships.add(new Membership(m.getString("facilityGroupId"), m.getString("facilityId"),
                            sequence(m.getLong("sequenceNum"))));
                }
            }
        }
        for (GenericValue lane : EntityQuery.use(delegator).from("FacilityAssoc")
                .where("facilityAssocTypeId", LANE_TYPE).filterByDate(asOf).queryList()) {
            rows.facilityLanes.add(facilityLane(lane));
        }
        if (UtilValidate.isNotEmpty(destinations)) {
            for (GenericValue lane : EntityQuery.use(delegator).from("ProductFacilityAssoc")
                    .where(EntityCondition.makeCondition("facilityAssocTypeId", LANE_TYPE),
                            EntityCondition.makeCondition("facilityIdTo", EntityOperator.IN, destinations))
                    .filterByDate(asOf).queryList()) {
                rows.productLanes.add(new ProductLane(lane.getString("productId"), lane.getString("facilityId"),
                        lane.getString("facilityIdTo"), sequence(lane.getLong("sequenceNum"))));
            }
        }
        return rows;
    }

    /**
     * One FacilityAssoc row as a lane. transitTime is a {@code numeric} field, held as a Long, so it is read with
     * getLong: getBigDecimal would cast it and throw, failing every Constrained run once any lane carries a transit.
     * planFreezeFence is numeric too.
     */
    static FacilityLane facilityLane(GenericValue lane) {
        Long transitTime = lane.getLong("transitTime");
        return new FacilityLane(lane.getString("facilityId"), lane.getString("facilityIdTo"),
                lane.getLong("sequenceNum"), transitTime == null ? null : BigDecimal.valueOf(transitTime),
                lane.getLong("planFreezeFence"));
    }

    /** An unnumbered lane or member ranks after every numbered one. */
    private static long sequence(Long sequenceNum) {
        return sequenceNum == null ? Long.MAX_VALUE : sequenceNum;
    }
}
