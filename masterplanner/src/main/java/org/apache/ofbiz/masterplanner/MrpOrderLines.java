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
     * @param item the order line as read ({@code OrderHeaderAndItems}), with the item's ship-before, ship-after and
     *        estimated delivery dates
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

    /**
     * The open lines planned at {@code facilityId}, or, when it is null, the open lines planned nowhere.
     *
     * <p>One query reads every approved line of every open sales order. The lines come order by order, and each
     * order's own records are read once, with its first line: an order planned elsewhere costs two queries (its
     * header and its ship groups), and one planned here two more (its ship group lines and its issuances).</p>
     */
    private static List<SalesLine> readSalesLines(Delegator delegator, String facilityId)
            throws GenericEntityException {
        List<SalesLine> lines = new ArrayList<>();
        Map<String, String> storeFacilities = new HashMap<>();
        OrderParts order = null;
        for (GenericValue row : EntityQuery.use(delegator).from("OrderHeaderAndItems")
                .where(EntityCondition.makeCondition("orderTypeId", "SALES_ORDER"),
                        EntityCondition.makeCondition("itemStatusId", "ITEM_APPROVED"),
                        EntityCondition.makeCondition("orderStatusId", EntityOperator.NOT_IN,
                                FINISHED_ORDER_STATUSES))
                .orderBy("orderId", "orderItemSeqId").queryList()) {
            if (UtilValidate.isEmpty(row.getString("productId"))) {
                continue;
            }
            String orderId = row.getString("orderId");
            if (order == null || !order.orderId.equals(orderId)) {
                order = OrderParts.read(delegator, orderId, facilityId, storeFacilities);
            }
            String orderItemSeqId = row.getString("orderItemSeqId");
            for (GenericValue assoc : order.assocsOf(orderItemSeqId)) {
                String shipGroupSeqId = assoc.getString("shipGroupSeqId");
                BigDecimal open = openQuantity(assoc.getBigDecimal("quantity"), assoc.getBigDecimal("cancelQuantity"),
                        order.shipped(orderItemSeqId, shipGroupSeqId));
                if (open.signum() > 0) {
                    lines.add(new SalesLine(orderId, shipGroupSeqId, orderItemSeqId, row.getString("productId"), open,
                            order.shipGroups.get(shipGroupSeqId), row));
                }
            }
        }
        return lines;
    }

    /**
     * What one order brings to a read: its ship groups planned where the read wants them, the lines of those ship
     * groups, and what was issued for shipment on each.
     */
    private static final class OrderParts {
        private final String orderId;
        private final Map<String, GenericValue> shipGroups = new HashMap<>();
        private final Map<String, List<GenericValue>> assocsByItem = new HashMap<>();
        private final Map<String, BigDecimal> shippedByLine = new HashMap<>();

        private OrderParts(String orderId) {
            this.orderId = orderId;
        }

        /** Reads an order's parts, the ship groups first, so an order planned elsewhere reads nothing more. */
        private static OrderParts read(Delegator delegator, String orderId, String facilityId,
                Map<String, String> storeFacilities) throws GenericEntityException {
            OrderParts order = new OrderParts(orderId);
            GenericValue header = EntityQuery.use(delegator).from("OrderHeader").where("orderId", orderId).queryOne();
            String storeFacility = null;
            String productStoreId = header.getString("productStoreId");
            if (UtilValidate.isNotEmpty(productStoreId)) {
                storeFacility = storeFacilities.computeIfAbsent(productStoreId,
                        id -> inventoryFacilityOf(delegator, id));
            }
            for (GenericValue shipGroup : EntityQuery.use(delegator).from("OrderItemShipGroup")
                    .where("orderId", orderId).queryList()) {
                String plannedAt = planningFacility(shipGroup.getString("facilityId"),
                        header.getString("originFacilityId"), storeFacility);
                if (facilityId == null ? plannedAt == null : facilityId.equals(plannedAt)) {
                    order.shipGroups.put(shipGroup.getString("shipGroupSeqId"), shipGroup);
                }
            }
            if (order.shipGroups.isEmpty()) {
                return order;
            }
            for (GenericValue assoc : EntityQuery.use(delegator).from("OrderItemShipGroupAssoc")
                    .where(EntityCondition.makeCondition("orderId", orderId),
                            EntityCondition.makeCondition("shipGroupSeqId", EntityOperator.IN,
                                    new ArrayList<>(order.shipGroups.keySet())))
                    .orderBy("orderItemSeqId", "shipGroupSeqId").queryList()) {
                order.assocsByItem.computeIfAbsent(assoc.getString("orderItemSeqId"), id -> new ArrayList<>()).add(assoc);
            }
            for (GenericValue issuance : EntityQuery.use(delegator).from("ItemIssuance")
                    .where("orderId", orderId).queryList()) {
                order.shippedByLine.merge(lineKey(issuance.getString("orderItemSeqId"), issuance.getString("shipGroupSeqId")),
                        zeroIfNull(issuance.getBigDecimal("quantity")).subtract(zeroIfNull(issuance.getBigDecimal("cancelQuantity"))),
                        BigDecimal::add);
            }
            return order;
        }

        /** The ship group lines of an item in the ship groups read, in ship group order. */
        private List<GenericValue> assocsOf(String orderItemSeqId) {
            return assocsByItem.getOrDefault(orderItemSeqId, List.of());
        }

        /** What has been issued for shipment on a ship group line, less what was cancelled of those issuances. */
        private BigDecimal shipped(String orderItemSeqId, String shipGroupSeqId) {
            return shippedByLine.getOrDefault(lineKey(orderItemSeqId, shipGroupSeqId), BigDecimal.ZERO);
        }

        private static String lineKey(String orderItemSeqId, String shipGroupSeqId) {
            return orderItemSeqId + "|" + shipGroupSeqId;
        }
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
