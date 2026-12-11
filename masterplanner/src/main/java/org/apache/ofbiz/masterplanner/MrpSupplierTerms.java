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
import java.util.List;

/**
 * Purchasing terms a constrained plan must respect, derived from {@code SupplierProduct} rows.
 *
 * <p>Kept free of the entity engine so the decision is arithmetic that can be read and tested on its own: the
 * planner reads the rows and hands them over as {@link Term}s.</p>
 */
public final class MrpSupplierTerms {

    private MrpSupplierTerms() {
    }

    /**
     * One {@code SupplierProduct} row reduced to what choosing a supplier, its minimum and the multiple it sells in
     * depend on.
     */
    public static final class Term {
        private final String partyId;
        private final String supplierPrefOrderId;
        private final BigDecimal minimumOrderQuantity;
        private final BigDecimal orderQtyIncrements;

        public Term(String partyId, String supplierPrefOrderId, BigDecimal minimumOrderQuantity) {
            this(partyId, supplierPrefOrderId, minimumOrderQuantity, null);
        }

        public Term(String partyId, String supplierPrefOrderId, BigDecimal minimumOrderQuantity,
                BigDecimal orderQtyIncrements) {
            this.partyId = partyId;
            this.supplierPrefOrderId = supplierPrefOrderId;
            this.minimumOrderQuantity = minimumOrderQuantity;
            this.orderQtyIncrements = orderQtyIncrements;
        }
    }

    /**
     * The minimum order quantity of the supplier we would actually buy from, or null when that supplier will sell
     * any quantity. Mirrors how the lead time picks a supplier, so quantity and date come from the same place.
     *
     * <p>Two traps this avoids. A supplier normally has several rows for one product because OFBiz uses
     * {@code minimumOrderQuantity} as the lower bound of each price break, so the tiers of a supplier who will
     * sell anything read 0/10/20 — its real minimum is the lowest of them, and a higher tier must never be
     * mistaken for one. And a minimum on a row belonging to a supplier we are not buying from is not ours to
     * honour: taking it would inflate the requisition to a quantity nobody asked for, while the lead time still
     * came from our own supplier.</p>
     *
     * @param terms the product's rows, in the order the planner reads them (earliest available first)
     * @param mainSupplierPrefOrderId the preference id marking the main supplier
     * @return the minimum to raise a requisition to, or null when there is none to honour
     */
    public static BigDecimal minimumOrderQuantity(List<Term> terms, String mainSupplierPrefOrderId) {
        Term lowestTier = lowestTier(terms, mainSupplierPrefOrderId);
        BigDecimal minimum = lowestTier == null ? null : lowestTier.minimumOrderQuantity;
        return minimum != null && minimum.compareTo(BigDecimal.ZERO) > 0 ? minimum : null;
    }

    /**
     * The multiple the supplier we would buy from sells in, or null when it sells any quantity. Read from the same
     * row the minimum is, the supplier's lowest price break, so the minimum and the multiple are one set of terms.
     *
     * @param terms the product's rows, in the order the planner reads them (earliest available first)
     * @param mainSupplierPrefOrderId the preference id marking the main supplier
     * @return the multiple to round a requisition up to, or null when there is none to honour
     */
    public static BigDecimal orderQtyIncrements(List<Term> terms, String mainSupplierPrefOrderId) {
        Term lowestTier = lowestTier(terms, mainSupplierPrefOrderId);
        BigDecimal increments = lowestTier == null ? null : lowestTier.orderQtyIncrements;
        return increments != null && increments.compareTo(BigDecimal.ZERO) > 0 ? increments : null;
    }

    /**
     * The row of the supplier we would buy from - the main supplier when one is flagged, otherwise the first on
     * file - with the lowest price break, or null when no supplier is on file. An empty minimum is the lowest break
     * there is.
     */
    private static Term lowestTier(List<Term> terms, String mainSupplierPrefOrderId) {
        String supplierPartyId = null;
        for (Term term : terms) {
            if (mainSupplierPrefOrderId != null && mainSupplierPrefOrderId.equals(term.supplierPrefOrderId)) {
                supplierPartyId = term.partyId;
                break;
            }
            if (supplierPartyId == null) {
                supplierPartyId = term.partyId;
            }
        }
        if (supplierPartyId == null) {
            return null;
        }
        Term lowest = null;
        BigDecimal lowestMinimum = null;
        for (Term term : terms) {
            if (!supplierPartyId.equals(term.partyId)) {
                continue;
            }
            BigDecimal tier = term.minimumOrderQuantity != null ? term.minimumOrderQuantity : BigDecimal.ZERO;
            if (lowestMinimum == null || tier.compareTo(lowestMinimum) < 0) {
                lowestMinimum = tier;
                lowest = term;
            }
        }
        return lowest;
    }
}
