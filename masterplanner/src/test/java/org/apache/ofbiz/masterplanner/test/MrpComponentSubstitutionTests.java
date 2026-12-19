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
package org.apache.ofbiz.masterplanner.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * The cases of OFBIZ-13794, component substitution, end to end on the transfer cases' network: the plant makes the
 * skateboard from four wheels, and a second wheel, WHEELB, is the wheel's substitute.
 */
@JunitJupiterTest
public class MrpComponentSubstitutionTests extends MrpTransferFixture {

    private static final String WHEELB = PREFIX + "WHEELB";
    private static final String WHEELC = PREFIX + "WHEELC";
    private static final String BOARD = PREFIX + "BOARD";
    private static final String RULE = PREFIX + "R_SUBST";

    /** A bought wheel stocked at the plant with this much on hand and this minimum. */
    private void wheel(String productId, long onHand, long minimum) throws GenericEntityException {
        product(productId, "RAW_MATERIAL", 1L);
        supplier(productId, 3);
        stock(PLANT, productId, onHand, minimum, 0);
    }

    private void substitute(String component, String substitute, Long sequenceNum, String quantity)
            throws GenericEntityException {
        create("ProductAssoc", "productId", component, "productIdTo", substitute, "productAssocTypeId",
                "PRODUCT_SUBSTITUTE", "fromDate", days(-1), "sequenceNum", sequenceNum,
                "quantity", quantity == null ? null : new BigDecimal(quantity));
    }

    /** The plant planning skateboards, with a rule carrying the given settings. */
    private void plant(String... settingsAndValues) throws GenericEntityException {
        stock(PLANT, SKATE, 0, 0, 0);
        rule(RULE, PLANTS, 10, settingsAndValues);
    }

    /** The plant's events of one type as product|quantity; sorted, since events of one date come in no set order. */
    private String eventQuantities(String typeId) throws GenericEntityException {
        List<String> lines = new ArrayList<>();
        for (GenericValue event : events(PLANT, typeId)) {
            lines.add(event.getString("productId") + "|"
                    + event.getBigDecimal("quantity").stripTrailingZeros().toPlainString() + ";");
        }
        lines.sort(null);
        return String.join("", lines);
    }

    /** CASE-1: 40 WHEEL short, WHEELB spares 50: 40 WHEELB used, nothing bought, two events and a message. */
    @Test
    @Order(1)
    public void testAShortComponentIsCoveredFromItsSubstitutesStock() throws Exception {
        plant("MRS_ALLOW_PROD_SUBST", "Y");
        wheel(WHEELB, 50, 0);
        substitute(WHEEL, WHEELB, 1L, null);
        salesOrder(PLANT, SKATE, 10, 10);
        Map<String, Object> result = runAlone(PLANT);
        assertEquals("", proposed(PLANT, "PRODUCT_REQUIREMENT"));
        assertEquals(PREFIX + "SKATE|10|N", proposed(PLANT, "INTERNAL_REQUIREMENT"));
        assertEquals(WHEELB + "|-40;", eventQuantities("PROP_SUBST_ISSUE"));
        assertEquals(WHEEL + "|40;", eventQuantities("PROP_SUBST_RECP"));
        assertTrue(messages(result).contains("covered by 40 " + WHEELB + " (substitute"), messages(result));
    }

    /** CASE-2: two WHEELB per WHEEL, so 30 short draw 60. */
    @Test
    @Order(2)
    public void testTheQuantityOfTheRowConvertsTheShortfall() throws Exception {
        plant("MRS_ALLOW_PROD_SUBST", "Y");
        wheel(WHEELB, 100, 0);
        item(PLANT, WHEEL, 10, "NON_SERIAL_INV_ITEM", null);
        substitute(WHEEL, WHEELB, 1L, "2");
        salesOrder(PLANT, SKATE, 10, 10);
        runAlone(PLANT);
        assertEquals(WHEELB + "|-60;", eventQuantities("PROP_SUBST_ISSUE"));
        assertEquals("", proposed(PLANT, "PRODUCT_REQUIREMENT"));
    }

    /** CASE-3: SO-1 needs 40 WHEEL, SO-2 after it a board of 40 WHEELB; WHEELB 50: SO-1 gets 10, buys 30 WHEEL. */
    @Test
    @Order(3)
    public void testTheSubstitutesOwnNeedsComeFirst() throws Exception {
        plant("MRS_ALLOW_PROD_SUBST", "Y");
        wheel(WHEELB, 50, 0);
        substitute(WHEEL, WHEELB, 1L, null);
        product(BOARD, "FINISHED_GOOD", 0L);
        create("ProductAssoc", "productId", BOARD, "productIdTo", WHEELB, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-1), "quantity", new BigDecimal("4"));
        stock(PLANT, BOARD, 0, 0, 0);
        salesOrder(PLANT, SKATE, 10, 10);
        salesOrder(PLANT, BOARD, 10, 12);
        runAlone(PLANT);
        assertEquals(WHEELB + "|-10;", eventQuantities("PROP_SUBST_ISSUE"));
        assertEquals(WHEEL + "|30|N", proposed(PLANT, "PRODUCT_REQUIREMENT", WHEEL));
        assertEquals("", proposed(PLANT, "PRODUCT_REQUIREMENT", WHEELB), "nothing is raised for the substitute");
    }

    /** CASE-4: WHEELB 50 with a minimum of 20 gives 30, unless the rule lets the minimum go. */
    @Test
    @Order(4)
    public void testTheSubstitutesMinimumIsKeptUnlessTheRuleSaysOtherwise() throws Exception {
        plant("MRS_ALLOW_PROD_SUBST", "Y");
        wheel(WHEELB, 50, 20);
        substitute(WHEEL, WHEELB, 1L, null);
        salesOrder(PLANT, SKATE, 10, 10);
        runAlone(PLANT);
        assertEquals(WHEELB + "|-30;", eventQuantities("PROP_SUBST_ISSUE"));
        assertEquals(WHEEL + "|10|N", proposed(PLANT, "PRODUCT_REQUIREMENT", WHEEL));
    }

    /** CASE-4, the other way: MRS_SUBST_KEEP_MIN = N uses all 40 from WHEELB. */
    @Test
    @Order(5)
    public void testTheSubstitutesMinimumCanBeUsed() throws Exception {
        plant("MRS_ALLOW_PROD_SUBST", "Y", "MRS_SUBST_KEEP_MIN", "N");
        wheel(WHEELB, 50, 20);
        substitute(WHEEL, WHEELB, 1L, null);
        salesOrder(PLANT, SKATE, 10, 10);
        runAlone(PLANT);
        assertEquals(WHEELB + "|-40;", eventQuantities("PROP_SUBST_ISSUE"));
    }

    /** CASE-5: WHEELB only arrives after the wheels are needed, so nothing is substituted. */
    @Test
    @Order(6)
    public void testAReceiptLandingAfterTheNeedDoesNotCount() throws Exception {
        plant("MRS_ALLOW_PROD_SUBST", "Y");
        wheel(WHEELB, 0, 0);
        requirement("PRODUCT_REQUIREMENT", "REQ_APPROVED", PLANT, WHEELB, 50, 20);
        substitute(WHEEL, WHEELB, 1L, null);
        salesOrder(PLANT, SKATE, 10, 10);
        runAlone(PLANT);
        assertEquals("", eventQuantities("PROP_SUBST_ISSUE"));
        assertEquals(WHEEL + "|40|N", proposed(PLANT, "PRODUCT_REQUIREMENT", WHEEL));
    }

    /** CASE-6: WHEELB spares 25, then WHEELC 50: 25 and 15. */
    @Test
    @Order(7)
    public void testSubstitutesCombineInTheirSequence() throws Exception {
        plant("MRS_ALLOW_PROD_SUBST", "Y");
        wheel(WHEELB, 25, 0);
        wheel(WHEELC, 50, 0);
        substitute(WHEEL, WHEELB, 1L, null);
        substitute(WHEEL, WHEELC, 2L, null);
        salesOrder(PLANT, SKATE, 10, 10);
        runAlone(PLANT);
        assertEquals(WHEELB + "|-25;" + WHEELC + "|-15;", eventQuantities("PROP_SUBST_ISSUE"));
    }

    /**
     * CASE-7: need 100, own 60, WHEELB 70, WHEELC 120 landing in five days, whole only: all 100 from WHEELC, and the
     * 60 own wheels stay on hand. A forecast of 15 boards in two days, planned after the order, needs 60 WHEELD, which
     * has none and has WHEEL as its substitute: it finds the 60 own wheels on the shelf. Had the order taken them, the
     * wheels left would land only with WHEELC's receipt, after the forecast's need, and WHEELD would be bought.
     */
    @Test
    @Order(8)
    public void testWholeOnlyTakesTheWholeLevelFromOneSubstitute() throws Exception {
        plant("MRS_ALLOW_PROD_SUBST", "Y", "MRS_SUBST_WHOLE_ONLY", "Y");
        item(PLANT, WHEEL, 60, "NON_SERIAL_INV_ITEM", null);
        wheel(WHEELB, 70, 0);
        wheel(WHEELC, 0, 0);
        requirement("PRODUCT_REQUIREMENT", "REQ_APPROVED", PLANT, WHEELC, 120, 5);
        substitute(WHEEL, WHEELB, 1L, null);
        substitute(WHEEL, WHEELC, 2L, null);
        String wheelD = PREFIX + "WHEELD";
        wheel(wheelD, 0, 0);
        substitute(wheelD, WHEEL, 1L, null);
        product(BOARD, "FINISHED_GOOD", 0L);
        create("ProductAssoc", "productId", BOARD, "productIdTo", wheelD, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-1), "quantity", new BigDecimal("4"));
        stock(PLANT, BOARD, 0, 0, 0);
        salesOrder(PLANT, SKATE, 25, 10);
        forecast(PLANT, BOARD, 15, 2);
        runAlone(PLANT);
        assertEquals(WHEELC + "|-100;" + WHEEL + "|-60;", eventQuantities("PROP_SUBST_ISSUE"));
        assertEquals("", proposed(PLANT, "PRODUCT_REQUIREMENT"));
    }

    /** CASE-8: without MRS_ALLOW_PROD_SUBST the plan is today's: 40 WHEEL bought, no event. */
    @Test
    @Order(9)
    public void testSubstitutionIsOffUnlessTheRuleSaysSo() throws Exception {
        plant("MRS_GEN_XFER_REQ", "N");
        wheel(WHEELB, 50, 0);
        substitute(WHEEL, WHEELB, 1L, null);
        salesOrder(PLANT, SKATE, 10, 10);
        runAlone(PLANT);
        assertEquals("", eventQuantities("PROP_SUBST_ISSUE"));
        assertEquals(WHEEL + "|40|N", proposed(PLANT, "PRODUCT_REQUIREMENT", WHEEL));
    }

    /** CASE-9: an order for WHEEL itself is never covered by WHEELB. */
    @Test
    @Order(10)
    public void testTheOrderedProductIsNeverSubstituted() throws Exception {
        plant("MRS_ALLOW_PROD_SUBST", "Y");
        wheel(WHEELB, 50, 0);
        substitute(WHEEL, WHEELB, 1L, null);
        salesOrder(PLANT, WHEEL, 10, 10);
        runAlone(PLANT);
        assertEquals("", eventQuantities("PROP_SUBST_ISSUE"));
        assertEquals(WHEEL + "|10|N", proposed(PLANT, "PRODUCT_REQUIREMENT", WHEEL));
    }

    /** CASE-10: at the DC, WHEELB 25 is used before 15 WHEEL are transferred from the plant. */
    @Test
    @Order(11)
    public void testSubstitutesComeBeforeTransfers() throws Exception {
        stock(DC, SKATE, 0, 0, 0);
        product(WHEELB, "RAW_MATERIAL", 1L);
        supplier(WHEELB, 3);
        stock(DC, WHEELB, 25, 0, 0);
        substitute(WHEEL, WHEELB, 1L, null);
        item(PLANT, WHEEL, 100, "NON_SERIAL_INV_ITEM", null);
        rule(RULE, DCS, 10, "MRS_GEN_XFER_REQ", "Y", "MRS_ALLOW_PROD_SUBST", "Y");
        salesOrder(DC, SKATE, 10, 10);
        runGroup(NET);
        List<GenericValue> issued = events(DC, "PROP_SUBST_ISSUE");
        assertEquals(1, issued.size());
        assertEquals(0, new BigDecimal("-25").compareTo(issued.get(0).getBigDecimal("quantity")));
        assertTrue(transfersInto(DC, WHEEL).startsWith(PLANT + "|15|"), transfersInto(DC, WHEEL));
    }

    /**
     * CASE-11: an Unconstrained group run plans the classic way and never substitutes. The classic engine reads only
     * reserved sales orders, so its demand here is the skateboard's minimum stock.
     */
    @Test
    @Order(12)
    public void testTheUnconstrainedModeNeverSubstitutes() throws Exception {
        stock(PLANT, SKATE, 0, 10, 0);
        rule(RULE, PLANTS, 10, "MRS_ALLOW_PROD_SUBST", "Y");
        wheel(WHEELB, 50, 0);
        substitute(WHEEL, WHEELB, 1L, null);
        Map<String, Object> result = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityGroupId", PLANTS,
                "mrpMode", "MRP_UNCONSTRAINED", "userLogin", userLogin()));
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
        assertEquals("", eventQuantities("PROP_SUBST_ISSUE"));
        assertTrue(EntityQuery.use(delegator()).from("Requirement")
                .where("facilityId", PLANT, "productId", WHEEL, "mrpModeEnumId", "MRP_UNCONSTRAINED").queryCount() > 0,
                "the classic plan buys the wheels");
    }

    /** CASE-12: a row past its thruDate and a row of quantity 0 are skipped; the latter is reported. */
    @Test
    @Order(13)
    public void testRowsOutOfForceOrWithoutAUsableQuantityAreSkipped() throws Exception {
        plant("MRS_ALLOW_PROD_SUBST", "Y");
        wheel(WHEELB, 50, 0);
        wheel(WHEELC, 50, 0);
        String extra = PREFIX + "WHEELD";
        wheel(extra, 50, 0);
        create("ProductAssoc", "productId", WHEEL, "productIdTo", WHEELB, "productAssocTypeId", "PRODUCT_SUBSTITUTE",
                "fromDate", days(-10), "thruDate", days(-1), "sequenceNum", 1L);
        substitute(WHEEL, extra, 2L, "0");
        substitute(WHEEL, WHEELC, 3L, null);
        salesOrder(PLANT, SKATE, 10, 10);
        Map<String, Object> result = runAlone(PLANT);
        assertEquals(WHEELC + "|-40;", eventQuantities("PROP_SUBST_ISSUE"));
        assertTrue(messages(result).contains("Substitute " + extra + " of " + WHEEL
                + " is ignored"),
                messages(result));
    }
}
