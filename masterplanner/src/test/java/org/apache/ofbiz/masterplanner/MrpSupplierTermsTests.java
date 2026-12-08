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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.apache.ofbiz.masterplanner.MrpSupplierTerms.Term;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpSupplierTerms}. Pure JUnit — which supplier's terms a requisition must honour, and
 * what counts as that supplier's minimum order quantity.
 */
public class MrpSupplierTermsTests {

    private static final String MAIN = "10_MAIN_SUPPL";

    @Test
    public void noSupplierOnFileImposesNoMinimum() {
        assertNull(MrpSupplierTerms.minimumOrderQuantity(Collections.emptyList(), MAIN));
    }

    @Test
    public void theMainSupplierIsPreferredOverTheFirstOnFile() {
        List<Term> terms = Arrays.asList(
                new Term("FIRST_ON_FILE", null, new BigDecimal("500")),
                new Term("MAIN_SUPPLIER", MAIN, new BigDecimal("25")));
        assertEquals(new BigDecimal("25"), MrpSupplierTerms.minimumOrderQuantity(terms, MAIN),
                "the supplier we buy from is the main supplier, so its minimum is the one to honour");
    }

    @Test
    public void theFirstOnFileIsUsedWhenNoSupplierIsFlaggedAsMain() {
        List<Term> terms = Arrays.asList(
                new Term("FIRST_ON_FILE", null, new BigDecimal("40")),
                new Term("SECOND", null, new BigDecimal("90")));
        assertEquals(new BigDecimal("40"), MrpSupplierTerms.minimumOrderQuantity(terms, MAIN));
    }

    /**
     * OFBiz stores price breaks as extra rows whose minimumOrderQuantity is the lower bound of each tier. Only the
     * lowest is a minimum; the higher tiers are prices, not obligations.
     */
    @Test
    public void theLowestPriceBreakTierOfOurSupplierIsItsMinimum() {
        List<Term> terms = Arrays.asList(
                new Term("MAIN_SUPPLIER", MAIN, new BigDecimal("10")),
                new Term("MAIN_SUPPLIER", null, new BigDecimal("100")),
                new Term("MAIN_SUPPLIER", null, new BigDecimal("250")));
        assertEquals(new BigDecimal("10"), MrpSupplierTerms.minimumOrderQuantity(terms, MAIN),
                "a higher price break is not a minimum order quantity");
    }

    @Test
    public void aSupplierWillingToSellAnyQuantityImposesNoMinimum() {
        List<Term> terms = Arrays.asList(
                new Term("MAIN_SUPPLIER", MAIN, BigDecimal.ZERO),
                new Term("MAIN_SUPPLIER", null, new BigDecimal("10")),
                new Term("MAIN_SUPPLIER", null, new BigDecimal("20")));
        assertNull(MrpSupplierTerms.minimumOrderQuantity(terms, MAIN),
                "tiers of 0/10/20 are price breaks of a supplier that will sell anything");
    }

    /**
     * The defect this guards: our supplier will sell any quantity, but another supplier on file has a minimum. It
     * is not ours to honour — taking it inflates the requisition to a quantity nobody needs, from a supplier we
     * are not buying from, while the lead time still comes from ours.
     */
    @Test
    public void aMinimumOfASupplierWeAreNotBuyingFromIsIgnored() {
        List<Term> terms = Arrays.asList(
                new Term("MAIN_SUPPLIER", MAIN, BigDecimal.ZERO),
                new Term("OTHER_SUPPLIER", null, new BigDecimal("500")));
        assertNull(MrpSupplierTerms.minimumOrderQuantity(terms, MAIN),
                "only the terms of the supplier we buy from bind the requisition");
    }

    @Test
    public void aMissingMinimumCountsAsNone() {
        List<Term> terms = Arrays.asList(
                new Term("MAIN_SUPPLIER", MAIN, null),
                new Term("OTHER_SUPPLIER", null, new BigDecimal("500")));
        assertNull(MrpSupplierTerms.minimumOrderQuantity(terms, MAIN));
    }

    @Test
    public void theMultipleComesFromTheSameRowAsTheMinimum() {
        List<Term> terms = Arrays.asList(
                new Term("MAIN_SUPPLIER", MAIN, new BigDecimal("10"), new BigDecimal("6")),
                new Term("MAIN_SUPPLIER", null, new BigDecimal("100"), new BigDecimal("50")),
                new Term("OTHER_SUPPLIER", null, BigDecimal.ZERO, new BigDecimal("4")));
        assertEquals(new BigDecimal("6"),
                MrpSupplierTerms.orderQtyIncrements(terms, MAIN),
                "the lowest price break of the supplier we buy from sets both");
    }

    @Test
    public void aSupplierSellingAnyQuantityHasNoMultiple() {
        List<Term> terms = Arrays.asList(
                new Term("MAIN_SUPPLIER", MAIN, BigDecimal.ZERO, null),
                new Term("OTHER_SUPPLIER", null, BigDecimal.ZERO, new BigDecimal("4")));
        assertNull(MrpSupplierTerms.orderQtyIncrements(terms, MAIN));
        assertNull(MrpSupplierTerms.orderQtyIncrements(Arrays.asList(
                new Term("MAIN_SUPPLIER", MAIN, null, BigDecimal.ZERO)), MAIN),
                "a multiple that is not positive is none");
        assertNull(MrpSupplierTerms.orderQtyIncrements(Collections.emptyList(), MAIN));
    }
}
