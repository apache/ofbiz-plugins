<#--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
-->

<#-- Writes the dated part of the demo plant's setup, with every date counted from the moment it is loaded. -->
<#assign dateTime = Static["org.apache.ofbiz.base.util.UtilDateTime"]>
<#assign loaded = dateTime.nowTimestamp()>
<#-- The moment the given number of days after the load day, at the given hour and minute. -->
<#function at days hour minute>
    <#return dateTime.getTimestamp(dateTime.getDayStart(loaded, days).getTime() + (hour * 60 + minute) * 60000)>
</#function>
<entity-engine-xml>
    <!-- Two approved sales orders for decks at store 1, due one and two weeks after the load, as a customer would
         place them through the web store. Each is reserved at the store with nothing available, which is how OFBiz
         reserves an order the store cannot yet fill, and how both MRP engines find a sales order to plan. -->
    <InventoryItem inventoryItemId="MFGX9010" inventoryItemTypeId="NON_SERIAL_INV_ITEM" productId="DCGAPSOSR12"
            facilityId="MFG_STORE1" ownerPartyId="Company" currencyUomId="USD" datetimeReceived="${loaded}"/>
<#list [{"orderId": "MFGXSO1001", "quantity": 150, "days": 7}, {"orderId": "MFGXSO1002", "quantity": 250, "days": 14}] as order>
    <#assign due = at(order.days, 0, 0)>
    <#assign total = order.quantity * 100>
    <OrderHeader orderId="${order.orderId}" orderTypeId="SALES_ORDER" salesChannelEnumId="WEB_SALES_CHANNEL"
            orderDate="${loaded}" entryDate="${loaded}" priority="2" statusId="ORDER_APPROVED" createdBy="admin"
            currencyUom="USD" originFacilityId="MFG_STORE1" productStoreId="9000" invoicePerShipment="Y"
            remainingSubTotal="${total?c}" grandTotal="${total?c}"/>
    <OrderItem orderId="${order.orderId}" orderItemSeqId="00001" orderItemTypeId="PRODUCT_ORDER_ITEM"
            productId="DCGAPSOSR12" isPromo="N" quantity="${order.quantity?c}" unitPrice="100" unitListPrice="100"
            isModifiedPrice="N" itemDescription="Skateboard Deck FG" statusId="ITEM_APPROVED"
            estimatedDeliveryDate="${due}"/>
    <OrderItemShipGroup orderId="${order.orderId}" shipGroupSeqId="00001" shipmentMethodTypeId="STANDARD"
            carrierPartyId="_NA_" carrierRoleTypeId="CARRIER" facilityId="MFG_STORE1" contactMechId="9010"
            maySplit="N" isGift="N" estimatedDeliveryDate="${due}"/>
    <OrderItemShipGroupAssoc orderId="${order.orderId}" orderItemSeqId="00001" shipGroupSeqId="00001"
            quantity="${order.quantity?c}"/>
    <OrderItemShipGrpInvRes orderId="${order.orderId}" shipGroupSeqId="00001" orderItemSeqId="00001"
            inventoryItemId="MFGX9010" reserveOrderEnumId="INVRO_FIFO_REC" quantity="${order.quantity?c}"
            quantityNotAvailable="${order.quantity?c}" reservedDatetime="${loaded}" createdDatetime="${loaded}"
            priority="2"/>
    <InventoryItemDetail inventoryItemId="MFGX9010" inventoryItemDetailSeqId="000${order?counter}"
            effectiveDate="${loaded}" availableToPromiseDiff="-${order.quantity?c}" quantityOnHandDiff="0"
            orderId="${order.orderId}" orderItemSeqId="00001" shipGroupSeqId="00001"/>
    <#list ["ORDER_CREATED", "ORDER_APPROVED", "ITEM_CREATED", "ITEM_APPROVED"] as statusId>
    <OrderStatus orderStatusId="${order.orderId}-${statusId?index + 1}" orderId="${order.orderId}"
            <#if statusId?starts_with("ITEM")>orderItemSeqId="00001" </#if>statusId="${statusId}"
            statusDatetime="${loaded}" statusUserLogin="admin"/>
    </#list>
    <OrderRole orderId="${order.orderId}" partyId="Company" roleTypeId="BILL_FROM_VENDOR"/>
    <#list ["BILL_TO_CUSTOMER", "SHIP_TO_CUSTOMER", "PLACING_CUSTOMER", "END_USER_CUSTOMER"] as roleTypeId>
    <OrderRole orderId="${order.orderId}" partyId="DemoCustCompany" roleTypeId="${roleTypeId}"/>
    </#list>
    <OrderContactMech orderId="${order.orderId}" contactMechPurposeTypeId="SHIPPING_LOCATION" contactMechId="9010"/>
</#list>
</entity-engine-xml>
