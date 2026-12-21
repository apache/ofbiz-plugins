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
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.masterplanner.MrpOrderLines;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.apache.ofbiz.testtools.JupiterTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Integration tests for how both MRP engines read order lines without inventory reservations, against the demo
 * plant: which lines count, where each sales order line is planned, and how much of it is open. Every order, address
 * and receipt they write has an id starting with MRPORDTEST, and is removed again.
 */
@JunitJupiterTest
public final class MrpOrderReadingTests implements JupiterTestHelper {

    private static final String ORDER = "MRPORDTEST1";
    private static final String PURCHASE = "MRPORDTEST2";
    private static final String ADDRESS = "MRPORDTEST";
    private static final String PRODUCT = "DCGAPSOSR12";
    private static final String COMPONENT = "DRVM62105036CA";
    private static final String PLANT = "MFG_PLANT";
    /** A facility of the stock demo data, so the tests need no data beyond the demo plant. */
    private static final String WAREHOUSE = "WebStoreWarehouse";

    private Delegator delegator;

    @BeforeEach
    protected void setUp() throws Exception {
        delegator = getDelegator();
        removeOrder(ORDER);
        removePurchaseOrder(PURCHASE);
    }

    /** An approved order with no reservation is read at the facility its ship group names, and only there. */
    @Test
    public void anUnreservedOrderIsReadAtItsShipGroupsFacility() throws Exception {
        try {
            order("ORDER_APPROVED", "ITEM_APPROVED", WAREHOUSE, null, null, "100");
            assertEquals(0, new BigDecimal("100").compareTo(
                    quantityOf(MrpOrderLines.openSalesOrderLines(delegator, WAREHOUSE))));
            assertTrue(MrpOrderLines.openSalesOrderLines(delegator, PLANT).stream()
                    .noneMatch(line -> ORDER.equals(line.orderId())), "a line is planned at one facility only");
        } finally {
            removeOrder(ORDER);
        }
    }

    /** A ship group naming no facility is read at the order's origin facility. */
    @Test
    public void aShipGroupNamingNoFacilityIsReadAtTheOriginFacility() throws Exception {
        try {
            order("ORDER_APPROVED", "ITEM_APPROVED", null, PLANT, null, "40");
            assertEquals(0, new BigDecimal("40").compareTo(
                    quantityOf(MrpOrderLines.openSalesOrderLines(delegator, PLANT))));
        } finally {
            removeOrder(ORDER);
        }
    }

    /** With no origin facility either, the line is read at its product store's inventory facility. */
    @Test
    public void withNoOriginFacilityTheStoresInventoryFacilityPlansIt() throws Exception {
        GenericValue store = EntityQuery.use(delegator).from("ProductStore").where("productStoreId", "9000")
                .queryOne();
        String storeFacility = store.getString("inventoryFacilityId");
        assertFalse(storeFacility == null || storeFacility.isEmpty(), "the demo store names an inventory facility");
        try {
            order("ORDER_APPROVED", "ITEM_APPROVED", null, null, "9000", "25");
            assertEquals(0, new BigDecimal("25").compareTo(
                    quantityOf(MrpOrderLines.openSalesOrderLines(delegator, storeFacility))));
        } finally {
            removeOrder(ORDER);
        }
    }

    /** An order naming no facility at all is read nowhere, and is listed as unplaced. */
    @Test
    public void anOrderNamingNoFacilityIsUnplaced() throws Exception {
        try {
            order("ORDER_APPROVED", "ITEM_APPROVED", null, null, null, "10");
            assertTrue(MrpOrderLines.openSalesOrderLines(delegator, PLANT).stream()
                    .noneMatch(line -> ORDER.equals(line.orderId())));
            assertTrue(MrpOrderLines.unplacedSalesOrderLines(delegator).stream()
                    .anyMatch(line -> ORDER.equals(line.orderId())));
        } finally {
            removeOrder(ORDER);
        }
    }

    /** What has shipped is no longer open. */
    @Test
    public void aPartlyShippedLineCountsOnlyWhatIsLeft() throws Exception {
        try {
            order("ORDER_APPROVED", "ITEM_APPROVED", WAREHOUSE, null, null, "100");
            delegator.create("ItemIssuance", UtilMisc.toMap("itemIssuanceId", ORDER, "orderId", ORDER,
                    "orderItemSeqId", "00001", "shipGroupSeqId", "00001", "quantity", new BigDecimal("30"),
                    "issuedDateTime", UtilDateTime.nowTimestamp()));
            assertEquals(0, new BigDecimal("70").compareTo(
                    quantityOf(MrpOrderLines.openSalesOrderLines(delegator, WAREHOUSE))));
        } finally {
            removeOrder(ORDER);
        }
    }

    /** A held order's approved line counts; a completed, cancelled or rejected order's does not. */
    @Test
    public void aHeldOrderCountsAndAFinishedOneDoesNot() throws Exception {
        for (String status : new String[] {"ORDER_HOLD", "ORDER_COMPLETED", "ORDER_CANCELLED", "ORDER_REJECTED"}) {
            try {
                order(status, "ITEM_APPROVED", WAREHOUSE, null, null, "5");
                boolean read = MrpOrderLines.openSalesOrderLines(delegator, WAREHOUSE).stream()
                        .anyMatch(line -> ORDER.equals(line.orderId()));
                assertEquals("ORDER_HOLD".equals(status), read, status);
            } finally {
                removeOrder(ORDER);
            }
        }
    }

    /** The Unconstrained run records an approved, unreserved sales order as demand. */
    @Test
    public void theUnconstrainedRunPlansAnUnreservedOrder() throws Exception {
        try {
            order("ORDER_APPROVED", "ITEM_APPROVED", PLANT, null, null, "35");
            runMrp("MRP_UNCONSTRAINED");
            List<GenericValue> events = salesEvents("MRP_UNCONSTRAINED");
            assertEquals(1, events.size(), "one demand event for the order line");
            assertEquals(0, new BigDecimal("-35").compareTo(events.get(0).getBigDecimal("quantity")));
        } finally {
            removeOrder(ORDER);
        }
    }

    /** More received than ordered adds no demand to the Unconstrained run. */
    @Test
    public void anOverReceivedPurchaseAddsNothing() throws Exception {
        try {
            purchaseOrder("ORDER_APPROVED", "20", "25");
            runMrp("MRP_UNCONSTRAINED");
            assertEquals(0, purchaseEventCount());
        } finally {
            removePurchaseOrder(PURCHASE);
        }
    }

    /** A line left approved on a completed purchase order adds no supply. */
    @Test
    public void aFinishedPurchaseOrderAddsNothing() throws Exception {
        try {
            purchaseOrder("ORDER_COMPLETED", "20", "0");
            runMrp("MRP_UNCONSTRAINED");
            assertEquals(0, purchaseEventCount());
        } finally {
            removePurchaseOrder(PURCHASE);
        }
    }

    /** An approved purchase order still to arrive is supply, so the two cases above test the order, not the address. */
    @Test
    public void anOpenPurchaseOrderIsSupply() throws Exception {
        try {
            purchaseOrder("ORDER_APPROVED", "20", "5");
            runMrp("MRP_UNCONSTRAINED");
            List<GenericValue> events = EntityQuery.use(delegator).from("MrpEvent")
                    .where("facilityId", PLANT, "eventName", PURCHASE + "-00001").queryList();
            assertEquals(1, events.size());
            assertEquals(0, new BigDecimal("15").compareTo(events.get(0).getBigDecimal("quantity")));
        } finally {
            removePurchaseOrder(PURCHASE);
        }
    }

    /** The Constrained run records an approved, unreserved order whose ship group names no facility as demand. */
    @Test
    public void theConstrainedRunPlansAnUnreservedOrderAtItsOriginFacility() throws Exception {
        try {
            order("ORDER_APPROVED", "ITEM_APPROVED", null, PLANT, null, "15");
            runMrp("MRP_CONSTRAINED");
            List<GenericValue> events = salesEvents("MRP_CONSTRAINED");
            assertEquals(1, events.size(), "one demand event for the order line");
            assertEquals(0, new BigDecimal("-15").compareTo(events.get(0).getBigDecimal("quantity")));
        } finally {
            removeOrder(ORDER);
        }
    }

    private void runMrp(String mode) throws Exception {
        Map<String, Object> result = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityId", PLANT,
                "mrpMode", mode, "userLogin", getUserLogin()));
        assertFalse(ServiceUtil.isError(result), mode + ": " + ServiceUtil.getErrorMessage(result));
    }

    private List<GenericValue> salesEvents(String mode) throws Exception {
        return EntityQuery.use(delegator).from("MrpEvent")
                .where("facilityId", PLANT, "mrpEventTypeId", "SALES_ORDER_SHIP", "mrpModeEnumId", mode,
                        "eventName", ORDER + "-00001").queryList();
    }

    private long purchaseEventCount() throws Exception {
        return EntityQuery.use(delegator).from("MrpEvent").where("facilityId", PLANT, "eventName", PURCHASE + "-00001")
                .queryCount();
    }

    private void order(String orderStatusId, String itemStatusId, String shipGroupFacilityId,
            String originFacilityId, String productStoreId, String quantity) throws Exception {
        BigDecimal qty = new BigDecimal(quantity);
        delegator.create("OrderHeader", UtilMisc.toMap("orderId", ORDER, "orderTypeId", "SALES_ORDER",
                "statusId", orderStatusId, "orderDate", UtilDateTime.nowTimestamp(),
                "entryDate", UtilDateTime.nowTimestamp(), "originFacilityId", originFacilityId,
                "productStoreId", productStoreId));
        delegator.create("OrderItem", UtilMisc.toMap("orderId", ORDER, "orderItemSeqId", "00001",
                "orderItemTypeId", "PRODUCT_ORDER_ITEM", "productId", PRODUCT, "quantity", qty,
                "statusId", itemStatusId));
        delegator.create("OrderItemShipGroup", UtilMisc.toMap("orderId", ORDER, "shipGroupSeqId", "00001",
                "facilityId", shipGroupFacilityId,
                "shipByDate", UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), 10)));
        delegator.create("OrderItemShipGroupAssoc", UtilMisc.toMap("orderId", ORDER, "orderItemSeqId", "00001",
                "shipGroupSeqId", "00001", "quantity", qty));
    }

    /** A purchase order delivered to the plant, with an accepted receipt when something has been received. */
    private void purchaseOrder(String orderStatusId, String ordered, String received) throws Exception {
        // The demo plant has no address of its own, and both engines find a purchase by its delivery address.
        if (EntityQuery.use(delegator).from("ContactMech").where("contactMechId", ADDRESS).queryOne() == null) {
            delegator.create("ContactMech", UtilMisc.toMap("contactMechId", ADDRESS,
                    "contactMechTypeId", "POSTAL_ADDRESS"));
            delegator.create("PostalAddress", UtilMisc.toMap("contactMechId", ADDRESS, "address1", "MRP order tests",
                    "city", "MRP order tests"));
            delegator.create("FacilityContactMech", UtilMisc.toMap("facilityId", PLANT, "contactMechId", ADDRESS,
                    "fromDate", UtilDateTime.nowTimestamp()));
        }
        delegator.create("OrderHeader", UtilMisc.toMap("orderId", PURCHASE, "orderTypeId", "PURCHASE_ORDER",
                "statusId", orderStatusId, "orderDate", UtilDateTime.nowTimestamp(),
                "entryDate", UtilDateTime.nowTimestamp()));
        delegator.create("OrderItem", UtilMisc.toMap("orderId", PURCHASE, "orderItemSeqId", "00001",
                "orderItemTypeId", "PRODUCT_ORDER_ITEM", "productId", COMPONENT, "quantity", new BigDecimal(ordered),
                "statusId", "ITEM_APPROVED"));
        delegator.create("OrderItemShipGroup", UtilMisc.toMap("orderId", PURCHASE, "shipGroupSeqId", "00001",
                "contactMechId", ADDRESS));
        delegator.create("OrderItemShipGroupAssoc", UtilMisc.toMap("orderId", PURCHASE, "orderItemSeqId", "00001",
                "shipGroupSeqId", "00001", "quantity", new BigDecimal(ordered)));
        if (new BigDecimal(received).signum() > 0) {
            delegator.create("ShipmentReceipt", UtilMisc.toMap("receiptId", PURCHASE, "orderId", PURCHASE,
                    "orderItemSeqId", "00001", "productId", COMPONENT, "quantityAccepted", new BigDecimal(received),
                    "quantityRejected", BigDecimal.ZERO, "datetimeReceived", UtilDateTime.nowTimestamp()));
        }
    }

    private static BigDecimal quantityOf(List<MrpOrderLines.SalesLine> lines) {
        return lines.stream().filter(line -> ORDER.equals(line.orderId())).map(MrpOrderLines.SalesLine::openQuantity)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private void removeOrder(String orderId) throws Exception {
        // A run pegs what it proposes to the order line it serves; those pegs go first, or the order cannot be removed.
        for (GenericValue peg : EntityQuery.use(delegator).from("RequirementPegging").where("orderId", orderId)
                .queryList()) {
            delegator.removeByAnd("RequirementPeggingConstraint", Map.of("requirementId",
                    peg.getString("requirementId"), "peggingSeqId", peg.getString("peggingSeqId")));
            peg.remove();
        }
        for (String entity : new String[] {"ItemIssuance", "OrderItemShipGroupAssoc", "OrderItemShipGroup",
                "OrderItem", "OrderHeader"}) {
            delegator.removeByAnd(entity, Map.of("orderId", orderId));
        }
    }

    private void removePurchaseOrder(String orderId) throws Exception {
        delegator.removeByAnd("ShipmentReceipt", Map.of("orderId", orderId));
        removeOrder(orderId);
        delegator.removeByAnd("FacilityContactMech", Map.of("contactMechId", ADDRESS));
        delegator.removeByAnd("PostalAddress", Map.of("contactMechId", ADDRESS));
        delegator.removeByAnd("ContactMech", Map.of("contactMechId", ADDRESS));
    }
}
