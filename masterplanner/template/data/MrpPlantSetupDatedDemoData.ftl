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
<#-- Days from the load day to the next Saturday: 1 on a Friday, 7 on a Saturday. -->
<#assign toSaturday = (13 - loaded?string("u")?number) % 7>
<#if toSaturday == 0><#assign toSaturday = 7></#if>
<entity-engine-xml>
    <!-- Overtime: ten hours on the transfer machines and the die over the coming weekend, when they do not work,
         and on the laminating machines on those days and on the Tuesday and Thursday after, when LAM does not
         work either. -->
<#list ["CAL_AMC", "CAL_AMC_ALT", "CAL_AMC_SIMULT", "CAL_LAM", "CAL_LAM_ALT"] as calendarId>
    <TechDataCalendarExcDay calendarId="${calendarId}" exceptionDateStartTime="${at(toSaturday, 8, 30)}"
            exceptionCapacity="36000000"/>
    <TechDataCalendarExcDay calendarId="${calendarId}" exceptionDateStartTime="${at(toSaturday + 1, 8, 30)}"
            exceptionCapacity="36000000"/>
</#list>
    <TechDataCalendarExcDay calendarId="CAL_LAM" exceptionDateStartTime="${at(toSaturday + 3, 8, 30)}"
            exceptionCapacity="36000000"/>
    <TechDataCalendarExcDay calendarId="CAL_LAM" exceptionDateStartTime="${at(toSaturday + 5, 8, 30)}"
            exceptionCapacity="36000000"/>

    <!-- Two open production runs at the plant. MFGX1000 makes 10 sub-assemblies, laminating at 90 good in 100, in
         three days' time; it is created and not started. MFGX1003 makes 10 decks from them at 95 good in 100 once
         they are made, but is already running: its operation has declared 3 good decks and 2 rejected. That is the
         work in progress MRP reads: of its 10 decks, 2 are lost and 8 are still expected. -->
    <WorkEffort workEffortId="MFGX1000" workEffortTypeId="PROD_ORDER_HEADER" currentStatusId="PRUN_CREATED"
            lastStatusUpdate="${loaded}" workEffortPurposeTypeId="WEPT_PRODUCTION_RUN"
            workEffortName="Skateboard Deck Sub Assembly" estimatedStartDate="${at(3, 8, 30)}"
            estimatedCompletionDate="${at(4, 9, 35)}" facilityId="MFG_PLANT" quantityToProduce="10"/>
    <WorkEffort workEffortId="MFGX1001" workEffortTypeId="PROD_ORDER_TASK" currentStatusId="PRUN_CREATED"
            lastStatusUpdate="${loaded}" workEffortPurposeTypeId="WEPT_PRODUCTION_RUN"
            workEffortParentId="MFGX1000" priority="10" workEffortName="LAM" description="LAM"
            estimatedStartDate="${at(3, 8, 30)}" estimatedCompletionDate="${at(4, 9, 35)}"
            estimatedMilliSeconds="300000" estimatedSetupMillis="900000" fixedAssetId="LAM" facilityId="MFG_PLANT"
            quantityToProduce="10"/>
    <WorkEffort workEffortId="MFGX1002" workEffortTypeId="PROD_ORDER_TASK" currentStatusId="PRUN_CREATED"
            lastStatusUpdate="${loaded}" workEffortPurposeTypeId="WEPT_PRODUCTION_RUN"
            workEffortParentId="MFGX1000" priority="20" workEffortName="Shape Deck" description="Shape Deck"
            estimatedStartDate="${at(4, 9, 35)}" estimatedCompletionDate="${at(4, 9, 35)}"
            facilityId="MFG_PLANT" quantityToProduce="10"/>
    <WorkEffort workEffortId="MFGX1003" workEffortTypeId="PROD_ORDER_HEADER" currentStatusId="PRUN_RUNNING"
            lastStatusUpdate="${loaded}" workEffortPurposeTypeId="WEPT_PRODUCTION_RUN"
            workEffortName="Skateboard Deck FG" estimatedStartDate="${at(4, 9, 35)}"
            estimatedCompletionDate="${at(4, 10, 40)}" actualStartDate="${loaded}"
            facilityId="MFG_PLANT" quantityToProduce="10"/>
    <WorkEffort workEffortId="MFGX1004" workEffortTypeId="PROD_ORDER_TASK" currentStatusId="PRUN_RUNNING"
            lastStatusUpdate="${loaded}" workEffortPurposeTypeId="WEPT_PRODUCTION_RUN"
            workEffortParentId="MFGX1003" priority="10" workEffortName="Apply Transfer to deck"
            description="Apply Transfer to deck" estimatedStartDate="${at(4, 9, 35)}"
            estimatedCompletionDate="${at(4, 10, 40)}" actualStartDate="${loaded}"
            estimatedMilliSeconds="300000" estimatedSetupMillis="900000" fixedAssetId="AMC" facilityId="MFG_PLANT"
            quantityToProduce="10" quantityProduced="3" quantityRejected="2"/>

<#list ["MFGX1000", "MFGX1001", "MFGX1002"] as workEffortId>
    <WorkEffortStatus workEffortId="${workEffortId}" statusId="PRUN_CREATED" statusDatetime="${loaded}"
            setByUserLogin="admin"/>
</#list>
<#list ["MFGX1003", "MFGX1004"] as workEffortId>
<#list ["PRUN_CREATED", "PRUN_DOC_PRINTED", "PRUN_RUNNING"] as statusId>
    <WorkEffortStatus workEffortId="${workEffortId}" statusId="${statusId}" statusDatetime="${loaded}"
            setByUserLogin="admin"/>
</#list>
</#list>

    <WorkEffortAssoc workEffortIdFrom="MFGX1000" workEffortIdTo="MFGX1003" workEffortAssocTypeId="WORK_EFF_PRECEDENCY"
            fromDate="${loaded}"/>
    <WorkEffortAssoc workEffortIdFrom="MANUF20169" workEffortIdTo="MFGX1001" workEffortAssocTypeId="WORK_EFF_TEMPLATE"
            fromDate="${loaded}" sequenceNum="0"/>
    <WorkEffortAssoc workEffortIdFrom="MANUF10170" workEffortIdTo="MFGX1002" workEffortAssocTypeId="WORK_EFF_TEMPLATE"
            fromDate="${loaded}" sequenceNum="0"/>
    <WorkEffortAssoc workEffortIdFrom="MANUF10171" workEffortIdTo="MFGX1004" workEffortAssocTypeId="WORK_EFF_TEMPLATE"
            fromDate="${loaded}" sequenceNum="0"/>

    <WorkEffortGoodStandard workEffortId="MFGX1000" productId="DSK15144-00" workEffortGoodStdTypeId="PRUN_PROD_DELIV"
            fromDate="${at(3, 8, 30)}" statusId="WEGS_CREATED" estimatedQuantity="10"/>
    <WorkEffortGoodStandard workEffortId="MFGX1001" productId="DRGAMBSK8II" workEffortGoodStdTypeId="PRUNT_PROD_NEEDED"
            fromDate="${loaded}" statusId="WEGS_CREATED" estimatedQuantity="8.3"/>
    <WorkEffortGoodStandard workEffortId="MFGX1001" productId="DRVM52105036FAS" workEffortGoodStdTypeId="PRUNT_PROD_NEEDED"
            fromDate="${loaded}" statusId="WEGS_CREATED" estimatedQuantity="20"/>
    <WorkEffortGoodStandard workEffortId="MFGX1001" productId="DRVM60361050XA" workEffortGoodStdTypeId="PRUNT_PROD_NEEDED"
            fromDate="${loaded}" statusId="WEGS_CREATED" estimatedQuantity="20"/>
    <WorkEffortGoodStandard workEffortId="MFGX1001" productId="DRVM62105036CA" workEffortGoodStdTypeId="PRUNT_PROD_NEEDED"
            fromDate="${loaded}" statusId="WEGS_CREATED" estimatedQuantity="30"/>
    <WorkEffortGoodStandard workEffortId="MFGX1001" productId="DSK15144-00" workEffortGoodStdTypeId="PROD_YIELD"
            fromDate="${loaded}" estimatedQuantity="0.9"/>
    <WorkEffortGoodStandard workEffortId="MFGX1003" productId="DCGAPSOSR12" workEffortGoodStdTypeId="PRUN_PROD_DELIV"
            fromDate="${at(4, 9, 35)}" statusId="WEGS_CREATED" estimatedQuantity="10"/>
    <WorkEffortGoodStandard workEffortId="MFGX1003" productId="DCGAPSOSR12" workEffortGoodStdTypeId="PROD_YIELD"
            fromDate="${loaded}" estimatedQuantity="0.95"/>
<#list ["DCSPPUSA", "DRSASOCWC2", "DRTGPSOSR12", "DSK15144-00"] as productId>
    <WorkEffortGoodStandard workEffortId="MFGX1004" productId="${productId}" workEffortGoodStdTypeId="PRUNT_PROD_NEEDED"
            fromDate="${loaded}" statusId="WEGS_CREATED" estimatedQuantity="10"/>
</#list>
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
