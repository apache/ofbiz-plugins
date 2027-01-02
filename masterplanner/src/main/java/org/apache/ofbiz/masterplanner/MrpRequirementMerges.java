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
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilMisc;

/**
 * Requirement aggregation (OFBIZ-13832): the purchase and transfer requirements one facility's run proposes, merged
 * while it plans, by requirement type, product and the bucket of their required-by date, a transfer also by its
 * source and by whether it is a residual. A production run requirement is never merged: each one already has its own
 * place on the machines.
 *
 * <p>A merged requirement is built up as the demands are planned and written once, when the facility is planned, so
 * the requirements it replaces are never written. Until then it is known by a placeholder id, which the pegging rows
 * of its parts carry. Only the run's own proposals merge, so firm supply is never added to. Kept free of the entity
 * engine, so the rules can be read and tested on their own.</p>
 */
public final class MrpRequirementMerges {

    /** The requirement type of a purchase. */
    public static final String PURCHASE = "PRODUCT_REQUIREMENT";
    /** The requirement type of a transfer from another facility. */
    public static final String TRANSFER = "TRANSFER_REQUIREMENT";
    /** Starts every placeholder id, which no requirement id the run writes can share. */
    private static final String PLACEHOLDER_PREFIX = "~";

    private final MrpBatchBuckets buckets;
    private final Map<List<Object>, Merged> byKey = new LinkedHashMap<>();

    /**
     * The merges of one facility's run.
     *
     * @param buckets the buckets of the facility's rule, counted on its calendar as demand aggregation counts them
     */
    public MrpRequirementMerges(MrpBatchBuckets buckets) {
        this.buckets = buckets;
    }

    /**
     * The merged requirement a part with this key joins, opened when the run has proposed none yet.
     *
     * @param requirementTypeId {@link #PURCHASE} or {@link #TRANSFER}
     * @param requiredBy the date the part's requirement would carry on its own, as stored; its bucket is the key's
     * @param facilityIdFrom the source of a transfer; null for a purchase
     * @param residual whether a transfer is a residual
     * @param open whether to open one when the run has proposed none, rather than answer null
     */
    public Merged find(String requirementTypeId, String productId, Timestamp requiredBy, String facilityIdFrom,
            boolean residual, boolean open) {
        List<Object> key = Arrays.asList(requirementTypeId, productId, buckets.bucketOf(requiredBy), facilityIdFrom,
                residual);
        Merged merged = byKey.get(key);
        if (merged == null && open) {
            merged = new Merged(PLACEHOLDER_PREFIX + (byKey.size() + 1), requirementTypeId, productId, facilityIdFrom,
                    residual);
            byKey.put(key, merged);
        }
        return merged;
    }

    /** The merged requirements in the order they were opened. */
    public Collection<Merged> requirements() {
        return Collections.unmodifiableCollection(new ArrayList<>(byKey.values()));
    }

    /**
     * One merged requirement as its parts build it up: its quantity, what its lot added that no demand has taken
     * yet, and the earliest of its parts' dates.
     */
    public static final class Merged {
        private final String placeholderId;
        private final String requirementTypeId;
        private final String productId;
        private final String facilityIdFrom;
        private final boolean residual;
        private BigDecimal quantity = BigDecimal.ZERO;
        private BigDecimal spare = BigDecimal.ZERO;
        private Timestamp requiredByDate;
        private Timestamp startDate;
        private boolean late;

        private Merged(String placeholderId, String requirementTypeId, String productId, String facilityIdFrom,
                boolean residual) {
            this.placeholderId = placeholderId;
            this.requirementTypeId = requirementTypeId;
            this.productId = productId;
            this.facilityIdFrom = facilityIdFrom;
            this.residual = residual;
        }

        /**
         * What a later demand takes of this requirement's spare before anything is added for it. The spare is there for
         * every demand of the bucket, whatever its hour, as the requirement is dated by its earliest part; but only as
         * far as stock on hand still holds it, since another demand may have drawn it as stock.
         *
         * @param drawnFromOnHand what the demand drew from stock on hand at the level
         * @return the part of it that was this requirement's spare, now taken
         */
        public BigDecimal takeSpare(BigDecimal drawnFromOnHand) {
            BigDecimal taken = spare.min(drawnFromOnHand).max(BigDecimal.ZERO);
            spare = spare.subtract(taken);
            return taken;
        }

        /**
         * Adds a part: the first one in its own lot, every later one by its shortfall alone, the total then rounded up
         * to the supplier's multiple, since the minimums are met by the first part. What the lot adds over the
         * shortfall is spare, stock for later demands, on no demand's peg. The requirement is dated by its earliest
         * part.
         *
         * @param shortfall what the demand still needs once stock and the spare are taken; zero for a part covered by
         *        the spare alone
         * @param ownLot what the part would be proposed for as a requirement of its own; read only for the first part
         * @param multiple the multiple a merged total is rounded up to; null for none
         * @param start the part's own start date
         * @param requiredBy the part's own required-by date
         * @param partLate whether the part's own proposed receipt would be late
         * @return what the part adds to the requirement's quantity
         */
        public BigDecimal add(BigDecimal shortfall, BigDecimal ownLot, BigDecimal multiple, Timestamp start,
                Timestamp requiredBy, boolean partLate) {
            BigDecimal total = quantity.signum() == 0 ? ownLot
                    : MrpLotSize.bought(quantity.add(shortfall), null, null, multiple);
            BigDecimal added = total.subtract(quantity);
            spare = spare.add(added).subtract(shortfall);
            quantity = total;
            startDate = earlier(startDate, start);
            requiredByDate = earlier(requiredByDate, requiredBy);
            late = late || partLate;
            return added;
        }

        /** The id the pegging rows of its parts carry until it is written. */
        public String getPlaceholderId() {
            return placeholderId;
        }

        public String getProductId() {
            return productId;
        }

        public BigDecimal getQuantity() {
            return quantity;
        }

        /** What its lot added that no demand has taken. */
        public BigDecimal getSpare() {
            return spare;
        }

        public Timestamp getRequiredByDate() {
            return requiredByDate;
        }

        public Timestamp getStartDate() {
            return startDate;
        }

        /** Whether a transfer, rather than a purchase. */
        public boolean isTransfer() {
            return TRANSFER.equals(requirementTypeId);
        }

        /** The source of a transfer; null for a purchase. */
        public String getFacilityIdFrom() {
            return facilityIdFrom;
        }

        /** Whether its proposed receipt is late: the receipt of any of its parts would have been. */
        public boolean isLate() {
            return late;
        }

        /** The requirement's own fields as the run writes them, the ones every requirement of the run shares aside. */
        public Map<String, Object> fields() {
            Map<String, Object> fields = UtilMisc.toMap("productId", productId, "requirementTypeId", requirementTypeId,
                    "quantity", quantity, "requiredByDate", requiredByDate, "requirementStartDate", startDate);
            if (isTransfer()) {
                fields.put("facilityIdFrom", facilityIdFrom);
                fields.put("isXferResidual", residual ? "Y" : "N");
            }
            return fields;
        }

        private static Timestamp earlier(Timestamp a, Timestamp b) {
            return a == null || b != null && b.before(a) ? b : a;
        }
    }
}
