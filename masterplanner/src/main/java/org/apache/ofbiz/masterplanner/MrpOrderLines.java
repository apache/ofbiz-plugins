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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;

/**
 * How both MRP engines read order lines: which lines count, at which facility a sales order line is planned, and how
 * much of it is still open. Neither engine looks at inventory reservations: an approved line is demand whether or not
 * stock has been reserved for it.
 */
public final class MrpOrderLines {

    private static final String MODULE = MrpOrderLines.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";

    /**
     * Order statuses whose lines no longer count. Every stock reader of open orders leaves out these three, while
     * stock MRP looks only at the line's status: a held order keeps its lines approved, and keeps counting.
     */
    public static final List<String> FINISHED_ORDER_STATUSES =
            List.of("ORDER_COMPLETED", "ORDER_CANCELLED", "ORDER_REJECTED");

    private MrpOrderLines() { }

    /**
     * An open sales order line: one item in one ship group, with what is still to ship. The ship group and the item
     * are kept so each engine can date the line its own way.
     * @param orderId the order
     * @param shipGroupSeqId the ship group
     * @param orderItemSeqId the item
     * @param productId the product ordered
     * @param openQuantity what is still to ship, more than zero
     * @param shipGroup the ship group
     * @param item the order item
     */
    public record SalesLine(String orderId, String shipGroupSeqId, String orderItemSeqId, String productId,
            BigDecimal openQuantity, GenericValue shipGroup, GenericValue item) { }

    /**
     * The open sales order lines planned at a facility.
     * @param delegator the delegator
     * @param facilityId the facility being planned
     * @return the lines, in order and line order
     * @throws GenericEntityException when the orders cannot be read
     */
    public static List<SalesLine> openSalesOrderLines(Delegator delegator, String facilityId)
            throws GenericEntityException {
        return readSalesLines(delegator, facilityId);
    }

    /**
     * The open sales order lines whose order names no facility at all, so that no run can plan them.
     * @param delegator the delegator
     * @return the lines, in order and line order
     * @throws GenericEntityException when the orders cannot be read
     */
    public static List<SalesLine> unplacedSalesOrderLines(Delegator delegator) throws GenericEntityException {
        return readSalesLines(delegator, null);
    }

    /**
     * The MRP log text for a line that no run can plan.
     * @param line the line
     * @param locale the locale to write it in
     * @return the text
     */
    public static String unplacedMessage(SalesLine line, Locale locale) {
        return UtilProperties.getMessage(RESOURCE, "ManufacturingMrpSalesOrderNoFacility",
                UtilMisc.toMap("orderId", line.orderId(), "orderItemSeqId", line.orderItemSeqId()), locale);
    }

    /** The open lines planned at {@code facilityId}, or, when it is null, the open lines planned nowhere. */
    private static List<SalesLine> readSalesLines(Delegator delegator, String facilityId)
            throws GenericEntityException {
        List<SalesLine> lines = new ArrayList<>();
        Map<String, String> storeFacilities = new HashMap<>();
        for (GenericValue row : EntityQuery.use(delegator).from("OrderHeaderAndItems")
                .where(EntityCondition.makeCondition("orderTypeId", "SALES_ORDER"),
                        EntityCondition.makeCondition("itemStatusId", "ITEM_APPROVED"),
                        EntityCondition.makeCondition("orderStatusId", EntityOperator.NOT_IN,
                                FINISHED_ORDER_STATUSES))
                .orderBy("orderId", "orderItemSeqId").queryList()) {
            String orderId = row.getString("orderId");
            String orderItemSeqId = row.getString("orderItemSeqId");
            GenericValue header = EntityQuery.use(delegator).from("OrderHeader").where("orderId", orderId).queryOne();
            String storeFacility = null;
            String productStoreId = header.getString("productStoreId");
            if (UtilValidate.isNotEmpty(productStoreId)) {
                storeFacility = storeFacilities.computeIfAbsent(productStoreId,
                        id -> inventoryFacilityOf(delegator, id));
            }
            GenericValue item = EntityQuery.use(delegator).from("OrderItem")
                    .where("orderId", orderId, "orderItemSeqId", orderItemSeqId).queryOne();
            if (UtilValidate.isEmpty(item.getString("productId"))) {
                continue;
            }
            for (GenericValue assoc : EntityQuery.use(delegator).from("OrderItemShipGroupAssoc")
                    .where("orderId", orderId, "orderItemSeqId", orderItemSeqId)
                    .orderBy("shipGroupSeqId").queryList()) {
                GenericValue shipGroup = EntityQuery.use(delegator).from("OrderItemShipGroup")
                        .where("orderId", orderId, "shipGroupSeqId", assoc.getString("shipGroupSeqId")).queryOne();
                String plannedAt = planningFacility(shipGroup.getString("facilityId"),
                        header.getString("originFacilityId"), storeFacility);
                boolean wanted = facilityId == null ? plannedAt == null : facilityId.equals(plannedAt);
                if (!wanted) {
                    continue;
                }
                BigDecimal open = openQuantity(assoc.getBigDecimal("quantity"), assoc.getBigDecimal("cancelQuantity"),
                        shipped(delegator, assoc));
                if (open.signum() > 0) {
                    lines.add(new SalesLine(orderId, assoc.getString("shipGroupSeqId"), orderItemSeqId,
                            item.getString("productId"), open, shipGroup, item));
                }
            }
        }
        return lines;
    }

    /** What has been issued for shipment on a ship group line, less what was cancelled of those issuances. */
    private static BigDecimal shipped(Delegator delegator, GenericValue assoc) throws GenericEntityException {
        BigDecimal shipped = BigDecimal.ZERO;
        for (GenericValue issuance : EntityQuery.use(delegator).from("ItemIssuance")
                .where("orderId", assoc.getString("orderId"), "orderItemSeqId", assoc.getString("orderItemSeqId"),
                        "shipGroupSeqId", assoc.getString("shipGroupSeqId")).queryList()) {
            shipped = shipped.add(zeroIfNull(issuance.getBigDecimal("quantity")))
                    .subtract(zeroIfNull(issuance.getBigDecimal("cancelQuantity")));
        }
        return shipped;
    }

    /** A product store's inventory facility, or null when it names none or cannot be read. */
    private static String inventoryFacilityOf(Delegator delegator, String productStoreId) {
        try {
            GenericValue store = EntityQuery.use(delegator).from("ProductStore")
                    .where("productStoreId", productStoreId).cache().queryOne();
            return store == null ? null : store.getString("inventoryFacilityId");
        } catch (GenericEntityException e) {
            Debug.logWarning(e, "Could not read the inventory facility of product store " + productStoreId, MODULE);
            return null;
        }
    }

    /**
     * Whether an order line counts for planning: the line approved, on an order that is not finished.
     * @param orderStatusId the order's status
     * @param itemStatusId the line's status
     * @return true when the line counts
     */
    public static boolean countsForPlanning(String orderStatusId, String itemStatusId) {
        return "ITEM_APPROVED".equals(itemStatusId) && !FINISHED_ORDER_STATUSES.contains(orderStatusId);
    }

    /**
     * The facility a sales order line is planned at: the first its order names, in this order.
     * @param shipGroupFacilityId the ship group's facility
     * @param originFacilityId the order's origin facility
     * @param storeInventoryFacilityId the inventory facility of the order's product store
     * @return the facility, or null when the order names none
     */
    public static String planningFacility(String shipGroupFacilityId, String originFacilityId,
            String storeInventoryFacilityId) {
        if (UtilValidate.isNotEmpty(shipGroupFacilityId)) {
            return shipGroupFacilityId;
        }
        if (UtilValidate.isNotEmpty(originFacilityId)) {
            return originFacilityId;
        }
        return UtilValidate.isNotEmpty(storeInventoryFacilityId) ? storeInventoryFacilityId : null;
    }

    /**
     * What is still open on a ship group line.
     * @param shipGroupQuantity the quantity of the line in the ship group
     * @param cancelled the quantity cancelled in the ship group
     * @param shipped the quantity issued for shipment and not cancelled
     * @return the open quantity, which may be zero or less
     */
    public static BigDecimal openQuantity(BigDecimal shipGroupQuantity, BigDecimal cancelled, BigDecimal shipped) {
        return zeroIfNull(shipGroupQuantity).subtract(zeroIfNull(cancelled)).subtract(zeroIfNull(shipped));
    }

    private static BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
