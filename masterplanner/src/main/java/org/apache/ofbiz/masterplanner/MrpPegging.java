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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

import org.apache.ofbiz.base.util.UtilFormatOut;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.DemandPlan;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.PegShare;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.SupplyOrder;
import org.apache.ofbiz.masterplanner.MrpConstrainedService.Demand;

/**
 * The {@code RequirementPegging} rows a Constrained run writes, and what its re-initialization does to the rows of
 * requirements it deletes. Kept apart from the driver, which owns the database, so the rules can be read and tested
 * on their own.
 *
 * <p>A row names a requirement this run proposed and one demand it serves - one row per level of the demand's plan
 * that raised a requirement here - with that demand's share, its outcome at the level and what held it back.</p>
 */
public final class MrpPegging {

    /** The entity the rows are written to. */
    public static final String ENTITY = "RequirementPegging";
    /** The entity each row's constraints are written to. */
    public static final String CONSTRAINT_ENTITY = "RequirementPeggingConstraint";
    /** The fields that point at another requirement, which a run deleting that requirement clears. */
    static final List<String> REQUIREMENT_REFERENCES = UtilMisc.toList("parentRequirementId", "fromRequirementId");
    /** The demand type of a transfer requirement, which a pegging row of a chain of transfers carries. */
    static final String TRANSFER_REQUIREMENT_TYPE = "TRANSFER_REQ_REQ";
    private static final int SEQ_ID_DIGITS = 5;

    private MrpPegging() {
    }

    /** A sales order demand: an order item is planned per ship group, so the ship group is part of it. */
    public static Map<String, Object> salesOrderLine(String orderId, String shipGroupSeqId, String orderItemSeqId) {
        return UtilMisc.toMap("orderId", orderId, "shipGroupSeqId", shipGroupSeqId, "orderItemSeqId", orderItemSeqId);
    }

    /** The components an open production run will consume. */
    public static Map<String, Object> productionRun(String workEffortId) {
        return UtilMisc.toMap("workEffortId", workEffortId);
    }

    /** The components of an approved requirement, or a transfer requirement at its source. */
    public static Map<String, Object> fromRequirement(String requirementId) {
        return UtilMisc.toMap("fromRequirementId", requirementId);
    }

    /** A sales forecast line. */
    public static Map<String, Object> salesForecastLine(String salesForecastId, String salesForecastDetailId) {
        return UtilMisc.toMap("salesForecastId", salesForecastId, "salesForecastDetailId", salesForecastDetailId);
    }

    /**
     * The pegging rows of one plan: one per share of each level that raised a requirement here, keyed on that
     * requirement and numbered from 1 within it, each with a constraint row for every constraint met at its level.
     *
     * <p>A level's constraints are on its own row. A level not stocked here raises no requirement and has no row, so
     * its constraints go on the row of the nearest level above that did - else on the demand's first row - still
     * naming the level's product (decision 2026-10-28, ruling 8). Each demand's main constraint is marked primary on
     * exactly one row, first among that row's constraints.</p>
     *
     * @param plan the plan the requirements were raised from
     * @param members the demands the plan was made for, in the order its shares count them
     * @param requirementIdByProduct the requirement raised for each product of the plan; a level that raised none -
     *        not stocked here - has no rows, and the levels below it are pegged to the nearest one above that did
     * @param mrpId the run
     * @param planningSequenceNum the place of the plan in the order the run planned its demands
     * @return the rows, ready to be made into {@code RequirementPegging} and {@code RequirementPeggingConstraint}
     *         values
     */
    public static List<PegRow> rowsFor(DemandPlan plan, List<Demand> members, Map<String, String> requirementIdByProduct,
            String mrpId, long planningSequenceNum) {
        List<PegRow> rows = new LinkedList<>();
        Map<String, Integer> lastSeqByRequirement = new HashMap<>();
        // Each member's row at each requirement, and its first row, so a main constraint met at a level that raised
        // nothing can be put on the row of the level above.
        Map<String, PegRow> rowByMemberAndRequirement = new HashMap<>();
        Map<Integer, PegRow> firstRowByMember = new HashMap<>();
        Map<PegShare, String> unplaced = new LinkedHashMap<>();
        for (SupplyOrder so : plan.getSupplyOrders()) {
            String requirementId = requirementIdByProduct.get(so.getProductId());
            String parentRequirementId = parentRequirementId(so.getProductId(), plan.getParentProductIds(),
                    requirementIdByProduct);
            for (PegShare share : so.getPegShares()) {
                if (requirementId == null) {
                    if (UtilValidate.isNotEmpty(share.getConstraints()) || share.getPrimaryConstraint() != null) {
                        unplaced.put(share, parentRequirementId);
                    }
                    continue;
                }
                Demand member = members.get(share.getMemberIndex());
                int seq = lastSeqByRequirement.merge(requirementId, 1, Integer::sum);
                Map<String, Object> fields = new LinkedHashMap<>();
                fields.put("requirementId", requirementId);
                fields.put("peggingSeqId", UtilFormatOut.formatPaddedNumber(seq, SEQ_ID_DIGITS));
                fields.put("mrpId", mrpId);
                fields.put("mrpEventTypeId", member.getMrpEventTypeId());
                fields.putAll(member.getPeggingIdentity());
                fields.put("parentRequirementId", parentRequirementId);
                fields.put("quantity", share.getQuantity());
                fields.put("idealRequiredByDate", share.getIdealRequiredByDate());
                fields.put("isLate", share.isLate() ? "Y" : "N");
                BigDecimal unmet = share.getUnmetQuantity();
                boolean shorted = unmet != null && unmet.signum() > 0;
                fields.put("isShort", shorted ? "Y" : "N");
                fields.put("unmetQuantity", shorted ? unmet : null);
                fields.put("planningSequenceNum", planningSequenceNum);
                PegRow row = new PegRow(fields, new LinkedList<>());
                if (share.getPrimaryConstraint() != null) {
                    row.addConstraint(share.getPrimaryConstraint(), true);
                }
                for (MrpConstraint constraint : share.getConstraints()) {
                    if (!constraint.equals(share.getPrimaryConstraint())) {
                        row.addConstraint(constraint, false);
                    }
                }
                rows.add(row);
                rowByMemberAndRequirement.put(share.getMemberIndex() + "|" + requirementId, row);
                firstRowByMember.putIfAbsent(share.getMemberIndex(), row);
            }
        }
        unplaced.forEach((share, parentRequirementId) -> {
            PegRow above = rowByMemberAndRequirement.get(share.getMemberIndex() + "|" + parentRequirementId);
            if (above == null) {
                above = firstRowByMember.get(share.getMemberIndex());
            }
            if (above == null) {
                return;
            }
            for (MrpConstraint constraint : share.getConstraints()) {
                if (!constraint.equals(share.getPrimaryConstraint()) && above.find(constraint) == null) {
                    above.addConstraint(constraint, false);
                }
            }
            if (share.getPrimaryConstraint() != null) {
                above.placePrimary(share.getPrimaryConstraint());
            }
        });
        return rows;
    }

    /**
     * Puts the pegging rows of requirements merged across demands (OFBIZ-13832), made with each merged requirement's
     * placeholder id while it was built up, on the requirement written for it. Each plan numbered its own rows from 1,
     * so a merged requirement's rows are numbered again from 1, in the order they were made, which is the order its
     * demands were planned; each constraint row follows its pegging row. The rows of a merged requirement that could
     * not be written are dropped, as a level whose requirement could not be written has none.
     *
     * @param rows the run's pegging and constraint rows, each constraint row right after its pegging row
     * @param requirementIdByPlaceholder the requirement written for each placeholder; null for one not written
     */
    public static void placeOnRequirements(List<? extends Map<String, Object>> rows,
            Map<String, String> requirementIdByPlaceholder) {
        Map<String, Integer> lastSeqByRequirement = new HashMap<>();
        Iterator<? extends Map<String, Object>> iterator = rows.iterator();
        while (iterator.hasNext()) {
            Map<String, Object> row = iterator.next();
            Object placeholder = row.get("requirementId");
            if (!requirementIdByPlaceholder.containsKey(placeholder)) {
                continue;
            }
            String requirementId = requirementIdByPlaceholder.get(placeholder);
            if (requirementId == null) {
                iterator.remove();
                continue;
            }
            int seq = row.containsKey("constraintSeqId") ? lastSeqByRequirement.get(requirementId)
                    : lastSeqByRequirement.merge(requirementId, 1, Integer::sum);
            row.put("requirementId", requirementId);
            row.put("peggingSeqId", UtilFormatOut.formatPaddedNumber(seq, SEQ_ID_DIGITS));
        }
    }

    /**
     * One {@code RequirementPegging} row and its {@code RequirementPeggingConstraint} rows, the primary one first.
     *
     * @param fields the pegging row's fields
     * @param constraints the constraint rows' fields, numbered from 1 within the pegging row
     */
    public record PegRow(Map<String, Object> fields, List<Map<String, Object>> constraints) {

        /** The constraint row recording this constraint, or null when the row has none. */
        Map<String, Object> find(MrpConstraint constraint) {
            return constraints.stream().filter(row -> records(row, constraint)).findFirst().orElse(null);
        }

        /** Adds a constraint row after the ones already there. */
        void addConstraint(MrpConstraint constraint, boolean primary) {
            constraints.add(constraintRow(fields, constraints.size() + 1L, constraint, primary));
        }

        /**
         * Puts a demand's main constraint first on this row, met at a level below that raised nothing here. A row
         * with that constraint already on it has it marked primary instead of recorded twice.
         */
        void placePrimary(MrpConstraint constraint) {
            Map<String, Object> existing = find(constraint);
            if (existing == null) {
                addConstraint(constraint, true);
                existing = constraints.remove(constraints.size() - 1);
            } else {
                constraints.remove(existing);
                existing.put("isPrimary", "Y");
            }
            constraints.add(0, existing);
            int seq = 0;
            for (Map<String, Object> row : constraints) {
                row.put("constraintSeqId", UtilFormatOut.formatPaddedNumber(++seq, SEQ_ID_DIGITS));
            }
        }
    }

    /**
     * The requirement one level up for the same demand: the parent's own when it raised one here, otherwise the
     * nearest level above it that did, since a level not stocked here raises none.
     *
     * @return the requirement, or null at the demand's own product or when no level above raised one
     */
    static String parentRequirementId(String productId, Map<String, String> parentProductIds,
            Map<String, String> requirementIdByProduct) {
        Set<String> visited = new HashSet<>();
        String cursor = parentProductIds.get(productId);
        while (cursor != null && visited.add(cursor)) {
            String requirementId = requirementIdByProduct.get(cursor);
            if (requirementId != null) {
                return requirementId;
            }
            cursor = parentProductIds.get(cursor);
        }
        return null;
    }

    /**
     * A {@code RequirementPeggingConstraint} row of a pegging row.
     *
     * @param peg the pegging row's fields, whose key the constraint row takes
     * @param seq the constraint row's number within the pegging row, from 1
     * @param constraint what held the demand back
     * @param primary whether it is the demand's main constraint
     */
    static Map<String, Object> constraintRow(Map<String, ? extends Object> peg, long seq, MrpConstraint constraint,
            boolean primary) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("requirementId", peg.get("requirementId"));
        row.put("peggingSeqId", peg.get("peggingSeqId"));
        row.put("constraintSeqId", UtilFormatOut.formatPaddedNumber(seq, SEQ_ID_DIGITS));
        row.put("constraintReasonEnumId", constraint.reasonEnumId());
        row.put("constraintProductId", constraint.productId());
        row.put("constraintFixedAssetId", constraint.fixedAssetId());
        row.put("constraintCalendarId", constraint.calendarId());
        row.put("isPrimary", primary ? "Y" : "N");
        return row;
    }

    /** Whether a constraint row records this constraint: the same reason, product, work center and calendar. */
    static boolean records(Map<String, ? extends Object> row, MrpConstraint constraint) {
        return constraint.reasonEnumId().equals(row.get("constraintReasonEnumId"))
                && Objects.equals(constraint.productId(), row.get("constraintProductId"))
                && Objects.equals(constraint.fixedAssetId(), row.get("constraintFixedAssetId"))
                && Objects.equals(constraint.calendarId(), row.get("constraintCalendarId"));
    }

    /** The number the next constraint row of a pegging row takes: one past the highest already there. */
    static long nextConstraintSeq(List<? extends Map<String, ? extends Object>> rows) {
        return rows.stream().mapToLong(row -> Long.parseLong((String) row.get("constraintSeqId"))).max().orElse(0L)
                + 1L;
    }

    /** Whether two constraint rows are the same row: the same requirement, pegging row and number. */
    static boolean sameConstraintRow(Map<String, ? extends Object> a, Map<String, ? extends Object> b) {
        return Objects.equals(a.get("requirementId"), b.get("requirementId"))
                && Objects.equals(a.get("peggingSeqId"), b.get("peggingSeqId"))
                && Objects.equals(a.get("constraintSeqId"), b.get("constraintSeqId"));
    }

    /**
     * The earliest ideal date among each requirement's pegging rows: when the first demand it serves needs it. A
     * transfer requirement's source plans it by this date (decision 2026-10-28, A'). A requirement none of whose rows
     * carries a date - one made by hand has no rows at all - is not in the map.
     *
     * @param rows pegging rows, each with at least {@code requirementId} and {@code idealRequiredByDate}
     */
    public static Map<String, Timestamp> earliestNeedByRequirement(List<? extends Map<String, ? extends Object>> rows) {
        Map<String, Timestamp> earliest = new HashMap<>();
        for (Map<String, ? extends Object> row : rows) {
            Timestamp need = (Timestamp) row.get("idealRequiredByDate");
            if (need != null) {
                earliest.merge((String) row.get("requirementId"), need, (a, b) -> b.before(a) ? b : a);
            }
        }
        return earliest;
    }

    /**
     * The demand types each transfer requirement serves at its destination, its <b>origins</b> (ruling 17): the type
     * of each of its pegging rows that is not itself a transfer requirement. A {@code TRANSFER_REQ_REQ} row naming the
     * requirement it was raised for, as a residual passed from a store to a DC and on to a plant is, is followed to
     * that requirement's pegging, as far as the chain goes. A requirement reached twice ends that branch, with no
     * origin from it.
     *
     * @param rows the pegging rows of the transfer requirements asked about, each with {@code requirementId},
     *        {@code mrpEventTypeId} and {@code fromRequirementId}
     * @param readMore reads the pegging rows of further requirements, called once per hop with every requirement
     *        that hop reaches
     * @return each requirement's origin types, in the order they were found; a requirement with none is absent
     */
    public static Map<String, Set<String>> originTypesByRequirement(List<? extends Map<String, ? extends Object>> rows,
            Function<Set<String>, List<? extends Map<String, ? extends Object>>> readMore) {
        Map<String, List<Map<String, ? extends Object>>> rowsOf = new HashMap<>();
        for (Map<String, ? extends Object> row : rows) {
            rowsOf.computeIfAbsent((String) row.get("requirementId"), id -> new LinkedList<>()).add(row);
        }
        Map<String, Set<String>> seenOf = new LinkedHashMap<>();
        Map<String, Set<String>> frontierOf = new LinkedHashMap<>();
        for (String requirementId : new TreeSet<>(rowsOf.keySet())) {
            seenOf.put(requirementId, new HashSet<>(Set.of(requirementId)));
            frontierOf.put(requirementId, Set.of(requirementId));
        }
        Map<String, Set<String>> origins = new LinkedHashMap<>();
        while (!frontierOf.isEmpty()) {
            Set<String> unread = new TreeSet<>();
            frontierOf.values().forEach(unread::addAll);
            unread.removeAll(rowsOf.keySet());
            if (!unread.isEmpty()) {
                for (Map<String, ? extends Object> row : readMore.apply(unread)) {
                    rowsOf.computeIfAbsent((String) row.get("requirementId"), id -> new LinkedList<>()).add(row);
                }
                unread.forEach(id -> rowsOf.putIfAbsent(id, List.of()));
            }
            Map<String, Set<String>> next = new LinkedHashMap<>();
            for (Map.Entry<String, Set<String>> walk : frontierOf.entrySet()) {
                String root = walk.getKey();
                Set<String> further = new TreeSet<>();
                for (String requirementId : walk.getValue()) {
                    for (Map<String, ? extends Object> row : rowsOf.get(requirementId)) {
                        String type = (String) row.get("mrpEventTypeId");
                        String from = (String) row.get("fromRequirementId");
                        if (TRANSFER_REQUIREMENT_TYPE.equals(type)) {
                            if (from != null && seenOf.get(root).add(from)) {
                                further.add(from);
                            }
                        } else if (type != null) {
                            origins.computeIfAbsent(root, id -> new LinkedHashSet<>()).add(type);
                        }
                    }
                }
                if (!further.isEmpty()) {
                    next.put(root, further);
                }
            }
            frontierOf = next;
        }
        return origins;
    }

    /**
     * A source's shortfall on a transfer requirement, split across the demands the requirement serves (decision
     * 2026-10-28, A'): the demand needing it latest is short first, each up to its own share, so the demand needing
     * it first keeps what could be sent. Between two needing it at the same moment, the one planned later at the
     * destination is short first.
     *
     * @param rows the requirement's pegging rows
     * @param gap what the source could not send; zero or less leaves every row whole
     * @return each row's unmet quantity by {@code peggingSeqId}, zero for a row the shortfall does not reach. What
     *         exceeds every share - a quantity raised by hand above the demands - is on no row.
     */
    public static Map<String, BigDecimal> splitShortfall(List<? extends Map<String, ? extends Object>> rows,
            BigDecimal gap) {
        List<Map<String, ? extends Object>> latestFirst = new LinkedList<>(rows);
        latestFirst.sort(Comparator.<Map<String, ? extends Object>, Timestamp>comparing(
                row -> (Timestamp) row.get("idealRequiredByDate"), Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(row -> (String) row.get("peggingSeqId"), Comparator.reverseOrder()));
        Map<String, BigDecimal> unmet = new LinkedHashMap<>();
        BigDecimal left = gap == null ? BigDecimal.ZERO : gap.max(BigDecimal.ZERO);
        for (Map<String, ? extends Object> row : latestFirst) {
            BigDecimal share = row.get("quantity") == null ? BigDecimal.ZERO : (BigDecimal) row.get("quantity");
            BigDecimal taken = left.min(share.max(BigDecimal.ZERO));
            unmet.put((String) row.get("peggingSeqId"), taken);
            left = left.subtract(taken);
        }
        return unmet;
    }

    /**
     * Whether a level arriving at {@code arrival} is late for the demand of a pegging row, measured against that
     * demand's own ideal date: {@code Y} or {@code N}, as the row stores it. A row with no ideal date is never late.
     */
    public static String lateFlag(Map<String, ? extends Object> row, Timestamp arrival) {
        Timestamp ideal = (Timestamp) row.get("idealRequiredByDate");
        return ideal != null && arrival != null && arrival.after(ideal) ? "Y" : "N";
    }

    /**
     * How each demand a residual serves fares once its source has planned it: late before short (decision
     * 2026-10-28, ruling 9). What the source covers within the horizon is not short; only what it cannot cover by the
     * horizon's end stays short, split across the demands the way a surplus transfer's gap is, the one needing it
     * latest short first ({@link #splitShortfall}). Every demand is late when the residual's arrival falls after its
     * own ideal date ({@link #lateFlag}), short or not (ruling 14): the source dates even what it cannot cover within
     * the horizon, and its own requirement for the same demand reads late, so the residual must not read on time.
     *
     * @param rows the residual's pegging rows
     * @param arrival the residual's arrival at the destination, as its source's plan dates it
     * @param uncovered what the source cannot cover within the horizon; zero or less when it covers it all
     * @return each row's outcome by {@code peggingSeqId}
     */
    public static Map<String, PegOutcome> residualOutcome(List<? extends Map<String, ? extends Object>> rows,
            Timestamp arrival, BigDecimal uncovered) {
        Map<String, BigDecimal> unmetBySeq = splitShortfall(rows, uncovered);
        Map<String, PegOutcome> outcomes = new LinkedHashMap<>();
        for (Map<String, ? extends Object> row : rows) {
            String seq = (String) row.get("peggingSeqId");
            outcomes.put(seq, new PegOutcome("Y".equals(lateFlag(row, arrival)), unmetBySeq.get(seq)));
        }
        return outcomes;
    }

    /**
     * What a pegging row records of how its demand fared at the level: late, and how much is unmet.
     *
     * @param late whether what arrives arrives after the demand's own ideal date
     * @param unmet what the demand goes without; zero when it is not short
     */
    public record PegOutcome(boolean late, BigDecimal unmet) {

        /** {@code isLate} as the row stores it. */
        String isLate() {
            return late ? "Y" : "N";
        }

        /** {@code isShort} as the row stores it. */
        String isShort() {
            return unmet.signum() > 0 ? "Y" : "N";
        }

        /** {@code unmetQuantity} as the row stores it: null when the demand is not short. */
        BigDecimal unmetQuantity() {
            return unmet.signum() > 0 ? unmet : null;
        }

        /** Whether the row already records this outcome, so it need not be written again. */
        boolean recordedOn(Map<String, ? extends Object> row) {
            BigDecimal stored = (BigDecimal) row.get("unmetQuantity");
            boolean unmetSame = unmetQuantity() == null ? stored == null
                    : stored != null && stored.compareTo(unmet) == 0;
            return isLate().equals(row.get("isLate")) && isShort().equals(row.get("isShort")) && unmetSame;
        }

        /** Sets the outcome's fields on the row. */
        void applyTo(Map<String, Object> row) {
            row.put("isLate", isLate());
            row.put("isShort", isShort());
            row.put("unmetQuantity", unmetQuantity());
        }
    }

    /**
     * How many levels below the demand's own product a pegging row is, counted along its parent requirements among
     * the demand's rows in the same run: 0 at the demand's own product.
     *
     * @param row the pegging row
     * @param demandRows every pegging row of the same demand in the same run
     */
    static int depthOf(Map<String, ? extends Object> row, List<? extends Map<String, ? extends Object>> demandRows) {
        Map<Object, Map<String, ? extends Object>> byRequirement = new HashMap<>();
        demandRows.forEach(demandRow -> byRequirement.put(demandRow.get("requirementId"), demandRow));
        Set<Object> visited = new HashSet<>();
        int depth = 0;
        Map<String, ? extends Object> cursor = byRequirement.get(row.get("parentRequirementId"));
        while (cursor != null && visited.add(cursor.get("requirementId"))) {
            depth++;
            cursor = byRequirement.get(cursor.get("parentRequirementId"));
        }
        return depth;
    }

    /**
     * Whether a transfer constraint a source meets after the demand was planned becomes the demand's main constraint:
     * when the demand has none, or when the transfer cut its quantity and the main one only made it late (decision
     * 2026-10-28, ruling 8.1).
     *
     * @param cut whether the transfer left the demand short, rather than only late
     * @param mainPeg the pegging row carrying the demand's main constraint; null when it has none
     */
    static boolean transferTakesMain(boolean cut, Map<String, ? extends Object> mainPeg) {
        return mainPeg == null || (cut && !"Y".equals(mainPeg.get("isShort")));
    }

    /**
     * The constraint to mark main again once a demand's main one is taken off - a transfer its source no longer
     * leaves short or late - chosen as ruling 8 orders them, from what the pegging records: one on a short row before
     * one on a late row, then the row nearer the demand's own product, then the one recorded first on its row. The
     * units and days the planner compared are not stored, so they do not take part.
     *
     * @param candidates the demand's remaining constraint rows in the run that planned it
     * @return the constraint to mark main; null when none is on a short or late row
     */
    static PeggedConstraint chooseMainAgain(List<PeggedConstraint> candidates) {
        return candidates.stream().filter(candidate -> candidate.isShort() || candidate.isLate())
                .min(Comparator.comparing((PeggedConstraint candidate) -> !candidate.isShort())
                        .thenComparingInt(PeggedConstraint::depth)
                        .thenComparing(candidate -> (String) candidate.constraint().get("constraintSeqId")))
                .orElse(null);
    }

    /**
     * The constraint to be the demand's main one after its source changes how a transfer's demand fares, while the
     * transfer still holds it back - it stays short or late, so its transfer constraint stays. A transfer that cut
     * the quantity and now only makes it late no longer outranks a cut elsewhere, so the main one is chosen again,
     * the transfer among the candidates ({@link #chooseMainAgain}). A transfer that now cuts the quantity takes the
     * main one as a newly met transfer would ({@link #transferTakesMain}). Otherwise the main one stays.
     *
     * @param transfer the transfer constraint row, with its pegging row as now stored
     * @param wasShort whether that pegging row was short before the change
     * @param demandRows every constraint row of the demand, the transfer's included
     * @return the constraint to mark main; null when the demand has none
     */
    static PeggedConstraint mainAfterTransferChange(PeggedConstraint transfer, boolean wasShort,
            List<PeggedConstraint> demandRows) {
        PeggedConstraint main = demandRows.stream().filter(PeggedConstraint::isMain).findFirst().orElse(null);
        if (wasShort && !transfer.isShort() && transfer.isMain()) {
            return chooseMainAgain(demandRows);
        }
        if (!wasShort && transfer.isShort() && !transfer.isMain()
                && transferTakesMain(true, main == null ? null : main.peg())) {
            return transfer;
        }
        return main;
    }

    /**
     * One constraint row of a demand with the pegging row it is on.
     *
     * @param peg the pegging row
     * @param constraint the constraint row
     * @param depth how many levels below the demand's own product the pegging row is
     */
    public record PeggedConstraint(Map<String, Object> peg, Map<String, Object> constraint, int depth) {

        /** Whether this is the demand's main constraint. */
        boolean isMain() {
            return "Y".equals(constraint.get("isPrimary"));
        }

        boolean isShort() {
            return "Y".equals(peg.get("isShort"));
        }

        boolean isLate() {
            return "Y".equals(peg.get("isLate"));
        }
    }

    /**
     * Which of a surviving row's references a re-initialization must clear: those pointing at a requirement it
     * deletes. A row of a deleted requirement goes with it, so nothing on it is cleared.
     *
     * @param row the row's fields
     * @param deletedRequirementIds the requirements being deleted
     * @return the fields to set to null; empty when the row is deleted or points at nothing deleted
     */
    public static List<String> referencesToClear(Map<String, ? extends Object> row, Set<String> deletedRequirementIds) {
        List<String> fields = new LinkedList<>();
        if (deletedRequirementIds.contains(row.get("requirementId"))) {
            return fields;
        }
        for (String field : REQUIREMENT_REFERENCES) {
            Object referenced = row.get(field);
            if (referenced != null && deletedRequirementIds.contains(referenced)) {
                fields.add(field);
            }
        }
        return fields;
    }

    /**
     * Notes the deleted requirements a surviving row loses its references to, under the row's own requirement, before
     * they are cleared.
     *
     * @param removedByRequirement the deleted requirements each surviving requirement's rows named, added to here
     * @param row the surviving row's fields, still naming them
     * @param cleared the fields about to be cleared ({@link #referencesToClear})
     */
    static void noteRemoved(Map<String, Set<String>> removedByRequirement, Map<String, ? extends Object> row,
            List<String> cleared) {
        for (String field : cleared) {
            removedByRequirement.computeIfAbsent((String) row.get("requirementId"), k -> new TreeSet<>())
                    .add((String) row.get(field));
        }
    }

    /**
     * The requirements of other facilities that a re-initialization leaves without the requirement they were raised
     * for - a source's requirement planned from a destination's transfer requirement that the destination's run
     * deletes. They are left as they are: one facility's run never changes another's plan, so the run says which
     * facility to plan again (decision 2026-10-28, ruling 9).
     *
     * @param removedByRequirement each surviving requirement with the deleted requirements its rows named
     * @param facilityByRequirement the facility of each surviving requirement
     * @param replanned the facilities this run plans again itself - the one wiped, or every member of a group run -
     *        whose requirements need no word
     * @return one per requirement, in requirement order
     */
    public static List<Orphan> orphansElsewhere(Map<String, Set<String>> removedByRequirement,
            Map<String, String> facilityByRequirement, Set<String> replanned) {
        List<Orphan> orphans = new LinkedList<>();
        new TreeMap<>(removedByRequirement).forEach((requirementId, removed) -> {
            String facilityId = facilityByRequirement.get(requirementId);
            if (facilityId != null && !replanned.contains(facilityId)) {
                orphans.add(new Orphan(requirementId, facilityId, removed));
            }
        });
        return orphans;
    }

    /**
     * A requirement at another facility left without the requirement it was raised for.
     *
     * @param requirementId the requirement left
     * @param facilityId its facility
     * @param removedRequirementIds the deleted requirements it was raised for
     */
    public record Orphan(String requirementId, String facilityId, Set<String> removedRequirementIds) {
    }
}
