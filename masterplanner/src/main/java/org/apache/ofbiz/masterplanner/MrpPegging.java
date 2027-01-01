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

import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ofbiz.base.util.UtilFormatOut;
import org.apache.ofbiz.base.util.UtilMisc;

/**
 * The {@code RequirementPegging} rows an MRP run writes, and what its re-initialization does to the rows of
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

    /** A sales forecast line. */
    public static Map<String, Object> salesForecastLine(String salesForecastId, String salesForecastDetailId) {
        return UtilMisc.toMap("salesForecastId", salesForecastId, "salesForecastDetailId", salesForecastDetailId);
    }

    /**
     * One {@code RequirementPegging} row and its {@code RequirementPeggingConstraint} rows, the primary one first.
     *
     * @param fields the pegging row's fields
     * @param constraints the constraint rows' fields, numbered from 1 within the pegging row
     */
    public record PegRow(Map<String, Object> fields, List<Map<String, Object>> constraints) {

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
