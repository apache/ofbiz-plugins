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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
     * One {@code RequirementPegging} row and its {@code RequirementPeggingConstraint} rows, the primary one first.
     *
     * @param fields the pegging row's fields
     * @param constraints the constraint rows' fields, numbered from 1 within the pegging row
     */
    public record PegRow(Map<String, Object> fields, List<Map<String, Object>> constraints) {

        /** The constraint row recording this constraint, or null when the row has none. */
        Map<String, Object> find(MrpConstraint constraint) {
            return constraints.stream()
                    .filter(row -> constraint.reasonEnumId().equals(row.get("constraintReasonEnumId"))
                            && Objects.equals(constraint.productId(), row.get("constraintProductId"))
                            && Objects.equals(constraint.fixedAssetId(), row.get("constraintFixedAssetId"))
                            && Objects.equals(constraint.calendarId(), row.get("constraintCalendarId")))
                    .findFirst().orElse(null);
        }

        /** Adds a constraint row after the ones already there. */
        void addConstraint(MrpConstraint constraint, boolean primary) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("requirementId", fields.get("requirementId"));
            row.put("peggingSeqId", fields.get("peggingSeqId"));
            row.put("constraintSeqId", UtilFormatOut.formatPaddedNumber(constraints.size() + 1L, SEQ_ID_DIGITS));
            row.put("constraintReasonEnumId", constraint.reasonEnumId());
            row.put("constraintProductId", constraint.productId());
            row.put("constraintFixedAssetId", constraint.fixedAssetId());
            row.put("constraintCalendarId", constraint.calendarId());
            row.put("isPrimary", primary ? "Y" : "N");
            constraints.add(row);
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
}
