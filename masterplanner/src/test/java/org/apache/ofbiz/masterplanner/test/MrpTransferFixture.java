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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilGenerics;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.DelegatorFactory;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.manufacturing.techdata.TechDataServices;
import org.apache.ofbiz.masterplanner.MrpDaysToShip;
import org.apache.ofbiz.masterplanner.MrpShippingLegs;
import org.apache.ofbiz.masterplanner.MrpTransferNetwork;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JupiterTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/**
 * The supply network every transfer case runs against, built and removed by each case under the MRPXF_ prefix.
 *
 * <p>It is the network of the cases document, section 1, on facilities of its own: a plant, a distribution centre
 * and four stores, the levelled groups, the four group lanes, transit per pair, and Store 4's own facility lane.
 * Nothing is attached to an existing facility, so the suite is inert on a database someone is using and runs the
 * same on a clean one. Dates are relative to the run, since the engine plans from the clock. No fixture facility
 * has a SHIPPING calendar, so a transit is plain days, but a day to ship is eight working hours of the calendar the
 * product's days to ship are counted in (Monday to Friday, 08:30 to 16:30, in the seed): a date a transfer's legs
 * give is computed through that walk from the run's own start ({@link #idealShipDate}, {@link #arrivalOf}), so it
 * holds whatever the hour or weekday the suite runs.</p>
 *
 * <p>Master data goes through the untracked delegator: the test runner undoes a suite by replaying a journal, and
 * rows it did not journal are exactly the ones this class removes itself.</p>
 */
public abstract class MrpTransferFixture implements JupiterTestHelper {

    protected static final String PREFIX = "MRPXF_";
    protected static final String PLANT = PREFIX + "PLANT";
    protected static final String DC = PREFIX + "DC";
    protected static final String S1 = PREFIX + "S1";
    protected static final String S2 = PREFIX + "S2";
    protected static final String S3 = PREFIX + "S3";
    protected static final String S4 = PREFIX + "S4";
    protected static final String PLANTS = PREFIX + "PLANTS";
    protected static final String DCS = PREFIX + "DCS";
    protected static final String STORES = PREFIX + "STORES";
    protected static final String NET = PREFIX + "NET";
    protected static final String STORE4 = PREFIX + "STORE4";
    /** The skateboard of the cases: made (here from four wheels, with no routing), never bought. */
    protected static final String SKATE = PREFIX + "SKATE";
    /** The skateboard's one component, bought in three days and stocked everywhere, so making a board is feasible. */
    protected static final String WHEEL = PREFIX + "WHEEL";
    /** BUY-01 of the cases: a bought part, three days from the supplier. */
    protected static final String BUY01 = PREFIX + "BUY01";
    /** BUY-SLOW-LANE of the cases: a bought part, three days from the supplier. */
    protected static final String BUY02 = PREFIX + "BUY02";
    protected static final String ORG = PREFIX + "ORG";
    /** No supplier and no bill of material: transfer is its only supply (TCASE-28). */
    protected static final String NOSUP = PREFIX + "NOSUP";
    /** Made from two veneers, for the cases about explosion (TCASE-29, TCASE-30). */
    protected static final String DECK = PREFIX + "DECK";
    protected static final String VENEER = PREFIX + "VENEER";
    protected static final String SUPPLIER = PREFIX + "SUPPLIER";
    protected static final String CONSTRAINED = "MRP_CONSTRAINED";
    protected static final String LANE = "BACKUP_FACILITY";
    protected static final int HORIZON_DAYS = 30;
    /** How far a date the engine computed from its own clock may lie from the test's, which read the clock first. */
    private static final long CLOCK_TOLERANCE_MILLIS = 10L * 60L * 1000L;

    private Delegator delegator;
    private Timestamp now;
    /** The precedence each fixture facility's default rule was given, for {@link #defaultFor}. */
    private final Map<String, Long> defaultPrecedence = new HashMap<>();

    @BeforeEach
    protected final void setUp() throws Exception {
        delegator = getDelegator();
        now = UtilDateTime.nowTimestamp();
        defaultPrecedence.clear();
        removeFixture();
        network();
    }

    @AfterEach
    protected final void tearDown() throws Exception {
        removeFixture();
    }

    /** The test's delegator, journalled by the runner; fixture rows go through {@link #untrackedDelegator()}. */
    protected final Delegator delegator() {
        return delegator;
    }

    /** The moment the case started; every fixture date is relative to it. */
    protected final Timestamp now() {
        return now;
    }

    // ---- the network of the cases document, section 1 -------------------------------------------------------

    private void network() throws GenericEntityException {
        create("Party", "partyId", SUPPLIER, "partyTypeId", "PARTY_GROUP");
        // A purchase requirement names its supplier in the SUPPLIER role, which the party must hold.
        create("PartyRole", "partyId", SUPPLIER, "roleTypeId", "SUPPLIER");
        facility(PLANT, "WAREHOUSE");
        facility(DC, "WAREHOUSE");
        for (String store : UtilMisc.toList(S1, S2, S3, S4)) {
            facility(store, "RETAIL_STORE");
        }
        product(SKATE, "FINISHED_GOOD", 0L);
        product(WHEEL, "RAW_MATERIAL", 1L);
        supplier(WHEEL, 3);
        create("ProductAssoc", "productId", SKATE, "productIdTo", WHEEL, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-1), "quantity", new BigDecimal("4"));
        product(BUY01, "RAW_MATERIAL", null);
        supplier(BUY01, 3);
        product(BUY02, "RAW_MATERIAL", null);
        supplier(BUY02, 3);
        product(NOSUP, "FINISHED_GOOD", null);
        product(DECK, "FINISHED_GOOD", 0L);
        product(VENEER, "RAW_MATERIAL", 1L);
        supplier(VENEER, 7);
        create("ProductAssoc", "productId", DECK, "productIdTo", VENEER, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-1), "quantity", new BigDecimal("2"));
        group(PLANTS, 0L, PLANT);
        group(DCS, 1L, DC);
        group(STORES, 2L, S1, S2, S3);
        group(STORE4, null, S4);
        group(NET, null, S4, S1, S2, S3, DC, PLANT);
        groupLane(STORES, STORES, 10);
        groupLane(DCS, STORES, 20);
        groupLane(PLANTS, STORES, 30);
        groupLane(PLANTS, DCS, 10);
        transit(DC, S1, 2);
        transit(DC, S2, 2);
        transit(DC, S3, 2);
        transit(S2, S1, 8);
        transit(PLANT, DC, 3);
        transit(PLANT, S1, 5);
        transit(PLANT, S2, 5);
        transit(PLANT, S3, 5);
        create("FacilityAssoc", "facilityId", DC, "facilityIdTo", S4, "facilityAssocTypeId", LANE,
                "fromDate", days(-1), "sequenceNum", 1L, "transitTime", 2L);
        for (String facility : UtilMisc.toList(PLANT, DC, S1, S2, S3, S4)) {
            stock(facility, WHEEL, 0, 0, 0);
        }
    }

    protected final void facility(String facilityId, String typeId) throws GenericEntityException {
        create("Facility", "facilityId", facilityId, "facilityTypeId", typeId,
                "facilityName", "MRP transfer test " + facilityId);
    }

    protected final void product(String productId, String typeId, Long bomLevel) throws GenericEntityException {
        create("Product", "productId", productId, "productTypeId", typeId, "internalName", productId,
                "isVirtual", "N", "isVariant", "N", "billOfMaterialLevel", bomLevel);
    }

    protected final void supplier(String productId, int leadDays) throws GenericEntityException {
        create("SupplierProduct", "productId", productId, "partyId", SUPPLIER, "currencyUomId", "USD",
                "minimumOrderQuantity", BigDecimal.ZERO, "availableFromDate", days(-30),
                "supplierPrefOrderId", "10_MAIN_SUPPL", "standardLeadTimeDays", BigDecimal.valueOf(leadDays),
                "lastPrice", BigDecimal.ONE);
    }

    /** A facility group with an optional level and its members in sequence 1, 2, 3 and so on. */
    protected final void group(String groupId, Long level, String... members) throws GenericEntityException {
        create("FacilityGroup", "facilityGroupId", groupId, "facilityGroupName", groupId,
                "facilityGroupLevel", level);
        long sequence = 1;
        for (String member : members) {
            member(groupId, member, sequence++);
        }
    }

    protected final void member(String groupId, String facilityId, long sequenceNum) throws GenericEntityException {
        create("FacilityGroupMember", "facilityGroupId", groupId, "facilityId", facilityId,
                "fromDate", days(-1), "sequenceNum", sequenceNum);
    }

    protected final void groupLane(String sourceGroupId, String destinationGroupId, long sequenceNum)
            throws GenericEntityException {
        create("FacilityGroupAssoc", "facilityGroupId", sourceGroupId, "facilityGroupIdTo", destinationGroupId,
                "facilityGroupAssocTypeId", LANE, "fromDate", days(-1), "sequenceNum", sequenceNum);
    }

    /** The carriage days of one direction of a pair; transitTime is a numeric field, so it is written as a Long. */
    protected final void transit(String source, String destination, int transitDays) throws GenericEntityException {
        create("FacilityAssoc", "facilityId", source, "facilityIdTo", destination, "facilityAssocTypeId", LANE,
                "fromDate", days(-1), "transitTime", (long) transitDays);
    }

    /** Thru-dates a group lane so it has expired before the run (TCASE-3, TCASE-68). */
    protected final void expireGroupLane(String sourceGroupId, String destinationGroupId) throws GenericEntityException {
        for (GenericValue lane : untracked().from("FacilityGroupAssoc").where("facilityGroupId", sourceGroupId,
                "facilityGroupIdTo", destinationGroupId).queryList()) {
            lane.set("thruDate", days(-1));
            lane.store();
        }
    }

    // ---- stock, demand and documents ---------------------------------------------------------------------------

    /** A ProductFacility row and, when onHand is positive, one non-serialised item holding it. */
    protected final void stock(String facilityId, String productId, long onHand, long minimum, long daysToShip)
            throws GenericEntityException {
        create("ProductFacility", "productId", productId, "facilityId", facilityId,
                "minimumStock", BigDecimal.valueOf(minimum), "daysToShip", daysToShip);
        if (onHand > 0) {
            item(facilityId, productId, onHand, "NON_SERIAL_INV_ITEM", null);
        }
    }

    protected final String item(String facilityId, String productId, long quantity, String itemTypeId, String statusId)
            throws GenericEntityException {
        String itemId = PREFIX + delegator.getNextSeqId("InventoryItem");
        create("InventoryItem", "inventoryItemId", itemId, "inventoryItemTypeId", itemTypeId, "productId", productId,
                "facilityId", facilityId, "statusId", statusId, "quantityOnHandTotal", BigDecimal.valueOf(quantity),
                "availableToPromiseTotal", BigDecimal.valueOf(quantity), "datetimeReceived", days(-10));
        return itemId;
    }

    /** An approved sales order shipping from the facility, due dueInDays from now. */
    protected final String salesOrder(String facilityId, String productId, long quantity, int dueInDays)
            throws GenericEntityException {
        return salesOrder(facilityId, productId, quantity, days(dueInDays));
    }

    /** An approved sales order shipping from the facility, due at the moment given. */
    protected final String salesOrder(String facilityId, String productId, long quantity, Timestamp due)
            throws GenericEntityException {
        String orderId = PREFIX + delegator.getNextSeqId("OrderHeader");
        create("OrderHeader", "orderId", orderId, "orderTypeId", "SALES_ORDER", "statusId", "ORDER_APPROVED",
                "orderDate", now, "entryDate", now);
        create("OrderItemShipGroup", "orderId", orderId, "shipGroupSeqId", "00001", "facilityId", facilityId,
                "shipByDate", due);
        create("OrderItem", "orderId", orderId, "orderItemSeqId", "00001", "productId", productId,
                "statusId", "ITEM_APPROVED", "quantity", BigDecimal.valueOf(quantity), "orderItemTypeId",
                "PRODUCT_ORDER_ITEM", "unitPrice", BigDecimal.ONE);
        create("OrderItemShipGroupAssoc", "orderId", orderId, "orderItemSeqId", "00001", "shipGroupSeqId", "00001",
                "quantity", BigDecimal.valueOf(quantity));
        return orderId;
    }

    /** A requirement written as data, with its status row, as a planner's approval leaves it. */
    protected final String requirement(String typeId, String statusId, String facilityId, String productId,
            long quantity, Integer requiredInDays) throws GenericEntityException {
        String requirementId = PREFIX + delegator.getNextSeqId("Requirement");
        create("Requirement", "requirementId", requirementId, "requirementTypeId", typeId, "statusId", statusId,
                "facilityId", facilityId, "productId", productId, "quantity", BigDecimal.valueOf(quantity),
                "requiredByDate", requiredInDays == null ? null : days(requiredInDays),
                "mrpModeEnumId", CONSTRAINED);
        create("RequirementStatus", "requirementId", requirementId, "statusId", statusId, "statusDate", now);
        return requirementId;
    }

    /**
     * A transfer requirement from source to destination: shipping in shipInDays and needed in needInDays, which is
     * written as its required-by date and as the ideal date of the one demand it is pegged to, as the run that
     * proposed it would have left it. The engine writes the arrival as required-by, so a case whose destination counts
     * the receipt gives a need date equal to the ship date plus the legs.
     */
    protected final String transferRequirement(String statusId, String destination, String source, String productId,
            long quantity, int shipInDays, int needInDays, boolean residual) throws GenericEntityException {
        String requirementId = requirement("TRANSFER_REQUIREMENT", statusId, destination, productId, quantity,
                needInDays);
        GenericValue requirement = untracked().from("Requirement").where("requirementId", requirementId).queryOne();
        requirement.set("facilityIdFrom", source);
        requirement.set("requirementStartDate", days(shipInDays));
        requirement.set("isXferResidual", residual ? "Y" : "N");
        requirement.store();
        // The demand a transfer is proposed for is on its pegging, which is where its source reads the need date and
        // records a gap; the destination's minimum stock needs no order to name.
        create("RequirementPegging", "requirementId", requirementId, "peggingSeqId", "00001",
                "mrpEventTypeId", "REQUIRED_MRP", "quantity", BigDecimal.valueOf(quantity),
                "idealRequiredByDate", days(needInDays), "isLate", "N", "isShort", "N");
        return requirementId;
    }

    /** Stock already moving: one item at the source, and the InventoryTransfer that carries it. */
    protected final String inFlight(String source, String destination, String productId, long quantity, String itemTypeId,
            int sendInDays, Integer receiveInDays) throws GenericEntityException {
        String itemId = item(source, productId, quantity, itemTypeId,
                "SERIALIZED_INV_ITEM".equals(itemTypeId) ? "INV_BEING_TRANSFERED" : null);
        String transferId = PREFIX + delegator.getNextSeqId("InventoryTransfer");
        create("InventoryTransfer", "inventoryTransferId", transferId, "statusId", "IXF_EN_ROUTE",
                "inventoryItemId", itemId, "facilityId", source, "facilityIdTo", destination,
                "sendDate", days(sendInDays), "receiveDate", receiveInDays == null ? null : days(receiveInDays));
        return transferId;
    }

    /**
     * A sales forecast line at the facility given, of the fixture's own organisation, for the period starting
     * fromInDays (FC-DC-80). The facility is given that organisation too, so it owns the forecast as a real
     * facility's organisation would.
     */
    protected final void forecast(String facilityId, String productId, long quantity, int fromInDays)
            throws GenericEntityException {
        if (untracked().from("Party").where("partyId", ORG).queryOne() == null) {
            create("Party", "partyId", ORG, "partyTypeId", "PARTY_GROUP");
        }
        GenericValue facility = untracked().from("Facility").where("facilityId", facilityId).queryOne();
        facility.set("ownerPartyId", ORG);
        facility.store();
        String periodId = PREFIX + delegator.getNextSeqId("CustomTimePeriod");
        create("CustomTimePeriod", "customTimePeriodId", periodId, "periodTypeId", "FISCAL_MONTH",
                "organizationPartyId", ORG, "fromDate", days(fromInDays), "thruDate", days(fromInDays + 30));
        String forecastId = PREFIX + delegator.getNextSeqId("SalesForecast");
        create("SalesForecast", "salesForecastId", forecastId, "organizationPartyId", ORG,
                "customTimePeriodId", periodId);
        create("SalesForecastDetail", "salesForecastId", forecastId, "salesForecastDetailId", "00001",
                "productId", productId, "quantity", BigDecimal.valueOf(quantity), "facilityId", facilityId);
    }

    // ---- rules -------------------------------------------------------------------------------------------------

    /**
     * A rule carrying the given setting/value pairs, made the default rule of the group's members as
     * {@link #defaultFor} does. A pair whose setting is MRS_DMD_EVT_TYPE may be repeated; its value is "TYPE:rank".
     */
    protected final void rule(String ruleId, String groupId, long sequenceNum, String... settingsAndValues)
            throws GenericEntityException {
        create("MrpRule", "mrpRuleId", ruleId, "ruleName", ruleId);
        for (int i = 0; i < settingsAndValues.length; i += 2) {
            String setting = settingsAndValues[i];
            String value = settingsAndValues[i + 1];
            Long rank = null;
            if ("MRS_DMD_EVT_TYPE".equals(setting)) {
                rank = Long.valueOf(value.substring(value.indexOf(':') + 1));
                value = value.substring(0, value.indexOf(':'));
            }
            create("MrpRuleSetting", "mrpRuleId", ruleId, "mrpRuleSettingSeqId", String.format("%02d", i / 2 + 1),
                    "settingEnumId", setting, "settingValue", value, "sequenceNum", rank, "fromDate", days(-1));
        }
        defaultFor(ruleId, groupId, sequenceNum);
    }

    /**
     * Make a rule the default rule of every member of a group that has none of a lower precedence yet.
     *
     * <p>The cases were written when a rule was made eligible per group with a precedence, the lowest number winning
     * at a facility in several groups. The fixture keeps that shorthand and turns it into what a planner now sets:
     * each member facility's own default rule.</p>
     */
    protected final void defaultFor(String ruleId, String groupId, long precedence) throws GenericEntityException {
        for (GenericValue member : untracked().from("FacilityGroupMember").where("facilityGroupId", groupId)
                .queryList()) {
            String facilityId = member.getString("facilityId");
            Long current = defaultPrecedence.get(facilityId);
            if (current == null || precedence < current) {
                defaultPrecedence.put(facilityId, precedence);
                untrackedDelegator().storeByCondition("Facility", UtilMisc.toMap("defaultMrpRuleId", ruleId),
                        EntityCondition.makeCondition("facilityId", facilityId));
            }
        }
    }

    /**
     * RULE-XFER of the cases: transfers on, the minimum kept, the remainder at the destination. It carries no
     * ladder, so every demand type is planned in the engine's order (the rule's ladder is authoritative, and a rule
     * without one plans every type).
     */
    protected final void ruleXfer(String ruleId, String groupId, long sequenceNum) throws GenericEntityException {
        rule(ruleId, groupId, sequenceNum, "MRS_GEN_XFER_REQ", "Y", "MRS_XFER_KEEP_MINSTK", "Y",
                "MRS_XFER_RESID_ENUM", "MRP_RESID_DEST");
    }

    /** RULE-XFER-UP of the cases: as RULE-XFER, the remainder sent to the last source. */
    protected final void ruleXferUp(String ruleId, String groupId, long sequenceNum) throws GenericEntityException {
        rule(ruleId, groupId, sequenceNum, "MRS_GEN_XFER_REQ", "Y", "MRS_XFER_KEEP_MINSTK", "Y",
                "MRS_XFER_RESID_ENUM", "MRP_RESID_SOURCE");
    }

    // ---- running -------------------------------------------------------------------------------------------------

    protected final Map<String, Object> runGroup(String groupId) throws Exception {
        return runGroup(groupId, HORIZON_DAYS);
    }

    protected final Map<String, Object> runGroup(String groupId, int horizonDays) throws Exception {
        Map<String, Object> result = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityGroupId", groupId,
                "mrpMode", CONSTRAINED, "planningHorizonDays", horizonDays, "userLogin", userLogin()));
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
        return result;
    }

    /**
     * A Facility Group run in the mode given. An Unconstrained group run clears only its members' events, so the
     * suite may use it; a single-facility Unconstrained run clears every facility's.
     */
    protected final Map<String, Object> runGroup(String groupId, String mode) throws Exception {
        Map<String, Object> result = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityGroupId", groupId,
                "mrpMode", mode, "planningHorizonDays", HORIZON_DAYS, "userLogin", userLogin()));
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
        return result;
    }

    protected final Map<String, Object> runGroupExpectingError(String groupId) throws Exception {
        Map<String, Object> result = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityGroupId", groupId,
                "mrpMode", CONSTRAINED, "planningHorizonDays", HORIZON_DAYS, "userLogin", userLogin()));
        assertTrue(ServiceUtil.isError(result), "the run should fail");
        return result;
    }

    /** A Constrained single-facility run: its wipe is scoped to its own facility, so the suite may use it. */
    protected final Map<String, Object> runAlone(String facilityId) throws Exception {
        Map<String, Object> result = getDispatcher().runSync("runMrp", UtilMisc.toMap("facilityId", facilityId,
                "mrpMode", CONSTRAINED, "planningHorizonDays", HORIZON_DAYS, "userLogin", userLogin()));
        assertFalse(ServiceUtil.isError(result), ServiceUtil.getErrorMessage(result));
        return result;
    }

    protected final GenericValue userLogin() throws GenericEntityException {
        return EntityQuery.use(delegator).from("UserLogin").where("userLoginId", "system").cache().queryOne();
    }

    // ---- reading the plan --------------------------------------------------------------------------------------

    /** Proposed transfers into a facility, one line each: source|quantity|late|residual|short, sorted. */
    protected final String transfersInto(String destination) throws GenericEntityException {
        return transfersInto(destination, null);
    }

    /** As {@link #transfersInto(String)}, for one product only; a null product means every product. */
    protected final String transfersInto(String destination, String productId) throws GenericEntityException {
        List<String> lines = new ArrayList<>();
        for (GenericValue r : proposedRows(destination, "TRANSFER_REQUIREMENT")) {
            if (productId != null && !productId.equals(r.getString("productId"))) {
                continue;
            }
            lines.add(r.getString("facilityIdFrom") + "|" + r.getBigDecimal("quantity").stripTrailingZeros()
                    .toPlainString() + "|" + anyPeg(r, "isLate") + "|" + r.getString("isXferResidual") + "|"
                    + anyPeg(r, "isShort"));
        }
        lines.sort(null);
        return String.join("\n", lines);
    }

    /** Proposed requirements of one type at a facility: product|quantity|short, sorted. */
    protected final String proposed(String facilityId, String typeId) throws GenericEntityException {
        List<String> lines = new ArrayList<>();
        for (GenericValue r : proposedRows(facilityId, typeId)) {
            lines.add(r.getString("productId") + "|" + r.getBigDecimal("quantity").stripTrailingZeros()
                    .toPlainString() + "|" + anyPeg(r, "isShort"));
        }
        lines.sort(null);
        return String.join("\n", lines);
    }

    /** As {@link #proposed(String, String)}, for one product only. */
    protected final String proposed(String facilityId, String typeId, String productId) throws GenericEntityException {
        List<String> lines = new ArrayList<>();
        for (GenericValue r : proposedRows(facilityId, typeId)) {
            if (productId.equals(r.getString("productId"))) {
                lines.add(r.getString("productId") + "|" + r.getBigDecimal("quantity").stripTrailingZeros()
                        .toPlainString() + "|" + anyPeg(r, "isShort"));
            }
        }
        lines.sort(null);
        return String.join("\n", lines);
    }

    protected final List<GenericValue> proposedRows(String facilityId, String typeId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("Requirement").where("facilityId", facilityId,
                "requirementTypeId", typeId, "statusId", "REQ_PROPOSED", "mrpModeEnumId", CONSTRAINED)
                .orderBy("requirementId").queryList();
    }

    /**
     * The first pegging row of a requirement - how the demand it was raised for fared at its level, which the
     * requirement no longer carries; null when it has none.
     */
    protected final GenericValue pegOf(GenericValue requirement) throws GenericEntityException {
        return pegOf(requirement.getString("requirementId"));
    }

    /** As {@link #pegOf(GenericValue)}, by the requirement's id. */
    protected final GenericValue pegOf(String requirementId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("RequirementPegging").where("requirementId", requirementId)
                .orderBy("peggingSeqId").queryFirst();
    }

    /**
     * A late or short flag of a requirement as the requirement screens summarise its pegging: Y when any demand it
     * serves is, N when none is, null when it has no pegging.
     */
    protected final String anyPeg(GenericValue requirement, String flag) throws GenericEntityException {
        List<GenericValue> pegs = EntityQuery.use(delegator).from("RequirementPegging")
                .where("requirementId", requirement.getString("requirementId")).queryList();
        if (pegs.isEmpty()) {
            return null;
        }
        return pegs.stream().anyMatch(peg -> "Y".equals(peg.getString(flag))) ? "Y" : "N";
    }

    protected final GenericValue requirementRow(String requirementId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("Requirement").where("requirementId", requirementId).queryOne();
    }

    protected final List<GenericValue> events(String facilityId, String typeId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpEvent").where("facilityId", facilityId, "mrpEventTypeId", typeId)
                .orderBy("eventDate").queryList();
    }

    protected final GenericValue header(String facilityId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("MrpRun").where("facilityId", facilityId, "mrpModeEnumId", CONSTRAINED)
                .queryFirst();
    }

    @SuppressWarnings("unchecked")
    protected final String messages(Map<String, Object> result) {
        Object messages = result.get("msgResult");
        if (messages == null) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (Object message : (List<Object>) messages) {
            lines.add(String.valueOf(message));
        }
        return String.join("\n", lines);
    }

    protected final Timestamp days(int n) {
        return UtilDateTime.addDaysToTimestamp(now, n);
    }

    /**
     * Asserts a date the engine wrote. The engine reads the clock a moment after the case does, so a date it holds
     * at its own run moment, or walks from it, can differ from the case's by that moment; whole days cannot.
     */
    protected final void assertAt(String what, Timestamp expected, Timestamp actual) {
        assertNotNull(actual, what + ": no date");
        assertTrue(Math.abs(expected.getTime() - actual.getTime()) <= CLOCK_TOLERANCE_MILLIS,
                what + ": expected about " + expected + " but was " + actual);
    }

    // ---- dates the engine walks through working calendars --------------------------------------------------------

    /**
     * The moment a facility's last Constrained run started, as its header records it: every date the run walked is
     * measured from this moment, not from the case's own, which the clock read a little earlier.
     */
    protected final Timestamp runStart(String facilityId) throws GenericEntityException {
        GenericValue header = header(facilityId);
        assertNotNull(header, "no Constrained run header for " + facilityId);
        return header.getTimestamp("startDatetime");
    }

    /**
     * The ship date the destination's run gives a transfer from a source that can spare the whole of it at once, as
     * {@code MrpTransferSearch.decide} dates it: the need, never before the run, walked back by the source's legs,
     * and never before the run. A day to ship is working time on a calendar, so the date depends on the hour and the
     * weekday the run started; it is computed here through the same walk rather than as whole days from now.
     */
    protected final Timestamp idealShipDate(String destination, String source, String productId, Timestamp neededBy)
            throws GenericEntityException {
        Timestamp start = runStart(destination);
        Timestamp need = neededBy.before(start) ? start : neededBy;
        MrpShippingLegs legs = legs(start);
        Timestamp ship = legs.back(source, productId, need, legs.daysToShip(source, productId),
                transitDays(start, source, destination));
        return ship.before(start) ? start : ship;
    }

    /**
     * When a transfer leaving the source on the ship date reaches the destination, as the engine dates it: the ship
     * date walked forward by the source's days to ship and the pair's transit ({@link MrpShippingLegs#forward}).
     */
    protected final Timestamp arrivalOf(String destination, String source, String productId, Timestamp shipDate)
            throws GenericEntityException {
        Timestamp start = runStart(destination);
        MrpShippingLegs legs = legs(start);
        return legs.forward(source, productId, shipDate, legs.daysToShip(source, productId),
                transitDays(start, source, destination));
    }

    /**
     * A due date the source can meet by shipping at once: the later of dueInDays from now and the moment a transfer
     * leaving the source now reaches the destination, with an hour to spare for the run starting a moment after the
     * case. A day to ship is working time, so a fixed number of days out is met on some weekdays and missed on
     * others, when a weekend falls between; the later date keeps a case meant to be in time in time on any day.
     */
    protected final Timestamp dueInTimeFrom(String destination, String source, String productId, int dueInDays)
            throws GenericEntityException {
        MrpShippingLegs legs = legs(now);
        Timestamp arrival = legs.forward(source, productId, now, legs.daysToShip(source, productId),
                transitDays(now, source, destination));
        Timestamp inTime = new Timestamp(arrival.getTime() + 3_600_000L);
        return inTime.after(days(dueInDays)) ? inTime : days(dueInDays);
    }

    /** The legs of a run started at the given moment, each product's days to ship counted as the engine counts them. */
    private MrpShippingLegs legs(Timestamp runStart) {
        return new MrpShippingLegs(delegator, runStart, this::daysToShipCalendar);
    }

    private int transitDays(Timestamp runStart, String source, String destination) throws GenericEntityException {
        return MrpTransferNetwork.forFacility(delegator, runStart, destination).transitDays(source, destination);
    }

    /**
     * The calendar a product's days to ship are counted in at a source with no SHIPPING calendar, chosen as the
     * engine's planner chooses it ({@code MrpConstrainedPlanner.daysToShipCalendar}): for a made product the calendar
     * of the first task of its routing, OFBiz's default routing when it has none; for a bought one the SUPPLIER
     * calendar; the DEFAULT calendar when that gives none.
     */
    private GenericValue daysToShipCalendar(String productId) {
        try {
            boolean made = !untracked().from("ProductAssoc").where("productId", productId,
                    "productAssocTypeId", "MANUF_COMPONENT").filterByDate().queryList().isEmpty();
            GenericValue task = made ? firstRoutingTask(productId) : null;
            return MrpDaysToShip.calendar(null, made, () -> task == null ? null
                    : TechDataServices.getTechDataCalendar(task),
                    calendarId -> MrpDaysToShip.techDataCalendar(delegator, calendarId));
        } catch (GenericEntityException | GenericServiceException e) {
            throw new IllegalStateException("cannot read the days-to-ship calendar of " + productId, e);
        }
    }

    private GenericValue firstRoutingTask(String productId) throws GenericEntityException, GenericServiceException {
        Map<String, Object> routing = getDispatcher().runSync("getProductRouting",
                UtilMisc.toMap("productId", productId, "userLogin", userLogin()));
        List<GenericValue> tasks = UtilGenerics.cast(routing.get("tasks"));
        return ServiceUtil.isError(routing) || tasks == null || tasks.isEmpty() ? null
                : tasks.get(0).getRelatedOne("ToWorkEffort", true);
    }

    protected static void assertQuantity(String what, long expected, BigDecimal actual) {
        assertNotNull(actual, what + ": no quantity");
        assertEquals(0, BigDecimal.valueOf(expected).compareTo(actual), what + ": " + actual);
    }

    // ---- writing and removing fixture rows -----------------------------------------------------------------------

    protected final Delegator untrackedDelegator() {
        return DelegatorFactory.getDelegator(delegator.getOriginalDelegatorName());
    }

    protected final EntityQuery untracked() {
        return EntityQuery.use(untrackedDelegator());
    }

    protected final GenericValue create(String entityName, Object... fieldsAndValues) throws GenericEntityException {
        Map<String, Object> fields = UtilMisc.toMap(fieldsAndValues);
        fields.values().removeIf(v -> v == null);
        return untrackedDelegator().create(entityName, fields);
    }

    /** Removes every MRPXF_ row, children before parents; safe to call when nothing is there. */
    protected final void removeFixture() throws GenericEntityException {
        Delegator d = untrackedDelegator();
        EntityCondition fixtureRequirement = EntityCondition.makeCondition(EntityOperator.OR,
                EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%"),
                EntityCondition.makeCondition("facilityIdFrom", EntityOperator.LIKE, PREFIX + "%"),
                EntityCondition.makeCondition("productId", EntityOperator.LIKE, PREFIX + "%"));
        List<GenericValue> fixtureRequirements = EntityQuery.use(d).from("Requirement").where(fixtureRequirement)
                .queryList();
        // Their pegging first, all of it before any requirement: a row names its parent requirement and the
        // requirement it was planned from, which may be another fixture requirement.
        for (GenericValue r : fixtureRequirements) {
            d.removeByAnd("RequirementFixedAsset", "requirementId", r.getString("requirementId"));
            d.removeByAnd("RequirementPeggingConstraint", "requirementId", r.getString("requirementId"));
            d.removeByAnd("RequirementPegging", "requirementId", r.getString("requirementId"));
        }
        for (GenericValue r : fixtureRequirements) {
            d.removeByAnd("RequirementStatus", "requirementId", r.getString("requirementId"));
            d.removeByAnd("RequirementRole", "requirementId", r.getString("requirementId"));
            r.remove();
        }
        like(d, "MrpEvent", "productId");
        like(d, "MrpEvent", "facilityId");
        like(d, "MrpRun", "facilityId");
        like(d, "OrderItemShipGroupAssoc", "orderId");
        like(d, "OrderItem", "orderId");
        like(d, "OrderItemShipGroup", "orderId");
        like(d, "OrderStatus", "orderId");
        like(d, "OrderHeader", "orderId");
        like(d, "SalesForecastDetail", "salesForecastId");
        like(d, "SalesForecast", "salesForecastId");
        like(d, "CustomTimePeriod", "customTimePeriodId");
        // The fixture facilities' default rules are fixture rules, so they are cleared before the rules go.
        d.storeByCondition("Facility", UtilMisc.toMap("defaultMrpRuleId", null),
                EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%"));
        like(d, "MrpRuleSetting", "mrpRuleId");
        like(d, "MrpRule", "mrpRuleId");
        like(d, "FacilityGroupAssoc", "facilityGroupId");
        like(d, "FacilityGroupAssoc", "facilityGroupIdTo");
        like(d, "FacilityGroupAssocType", "facilityGroupAssocTypeId");
        like(d, "FacilityAssoc", "facilityId");
        like(d, "FacilityAssoc", "facilityIdTo");
        like(d, "ProductFacilityAssoc", "productId");
        like(d, "FacilityGroupMember", "facilityGroupId");
        like(d, "FacilityGroupMember", "facilityId");
        like(d, "FacilityGroup", "facilityGroupId");
        like(d, "InventoryTransfer", "inventoryTransferId");
        like(d, "WorkEffortInventoryAssign", "workEffortId");
        // A BoM line may name the routing operation consuming it, so it lets go of the operation before it goes.
        d.storeByCondition("ProductAssoc", UtilMisc.toMap("routingWorkEffortId", null),
                EntityCondition.makeCondition("productId", EntityOperator.LIKE, PREFIX + "%"));
        // A routing task's resources and a run task's assigned resources, before the work efforts and assets.
        like(d, "WorkEffortFixedAssetAssign", "workEffortId");
        like(d, "WorkEffortFixedAssetAssoc", "workEffortId");
        like(d, "WorkEffortAssoc", "workEffortIdFrom");
        like(d, "WorkEffortAssoc", "workEffortIdTo");
        like(d, "WorkEffortGoodStandard", "workEffortId");
        // Written by the work effort keyword ECA when a work effort is created.
        like(d, "WorkEffortKeyword", "workEffortId");
        // A production run task before the run it belongs to.
        like(d, "WorkEffort", "workEffortParentId");
        like(d, "WorkEffort", "workEffortId");
        // The machines of the cases, then their calendars.
        like(d, "FixedAsset", "fixedAssetId");
        like(d, "TechDataCalendar", "calendarId");
        like(d, "TechDataCalendarWeek", "calendarWeekId");
        like(d, "InventoryItemDetail", "inventoryItemId");
        // Written by the inventory status ECA when an item is created with a status.
        like(d, "InventoryItemStatus", "inventoryItemId");
        like(d, "InventoryItem", "inventoryItemId");
        like(d, "ProductFacility", "productId");
        like(d, "SupplierProduct", "productId");
        like(d, "ProductAssoc", "productId");
        // Written by the product keyword ECA when a product is created.
        like(d, "ProductKeyword", "productId");
        like(d, "Product", "productId");
        like(d, "Facility", "facilityId");
        // The organisation and the supplier go last: the facilities and supplier rows naming them are gone by now.
        like(d, "PartyRole", "partyId");
        like(d, "Party", "partyId");
    }

    /**
     * Removes a Production Run a case made from a fixture requirement, which the stock service numbers without the
     * fixture's prefix, with what was written with it.
     */
    protected final void removeProductionRun(String productionRunId) throws GenericEntityException {
        Delegator d = untrackedDelegator();
        List<String> children = UtilMisc.toList("WorkEffortFixedAssetAssign", "WorkEffortGoodStandard",
                "WorkEffortStatus", "WorkEffortKeyword", "WorkEffortPartyAssignment", "WorkEffortCostCalc");
        for (GenericValue task : EntityQuery.use(d).from("WorkEffort").where("workEffortParentId", productionRunId)
                .queryList()) {
            String taskId = task.getString("workEffortId");
            for (String entity : children) {
                d.removeByAnd(entity, "workEffortId", taskId);
            }
            d.removeByAnd("WorkEffortAssoc", "workEffortIdTo", taskId);
            d.removeByAnd("WorkEffortAssoc", "workEffortIdFrom", taskId);
            task.remove();
        }
        for (String entity : children) {
            d.removeByAnd(entity, "workEffortId", productionRunId);
        }
        d.removeByAnd("WorkEffort", "workEffortId", productionRunId);
    }

    private static void like(Delegator d, String entityName, String field) throws GenericEntityException {
        d.removeByCondition(entityName, EntityCondition.makeCondition(field, EntityOperator.LIKE, PREFIX + "%"));
    }
}
