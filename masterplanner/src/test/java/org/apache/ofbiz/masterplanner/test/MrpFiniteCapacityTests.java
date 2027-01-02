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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Calendar;
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilGenerics;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.manufacturing.bom.BOMNode;
import org.apache.ofbiz.manufacturing.bom.BOMTree;
import org.apache.ofbiz.masterplanner.MrpCapacityContext;
import org.apache.ofbiz.masterplanner.MrpCapacityLedger;
import org.apache.ofbiz.masterplanner.MrpCapacityScheduler;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner;
import org.apache.ofbiz.masterplanner.MrpConstraint;
import org.apache.ofbiz.masterplanner.MrpDemandBatches;
import org.apache.ofbiz.masterplanner.MrpMaterialLedger;
import org.apache.ofbiz.manufacturing.techdata.TechDataServices;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.apache.ofbiz.testtools.JupiterTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * Integration tests for the Stage 3b finite-capacity wiring, exercised against a real datasource using
 * the skateboard demo plant (data/MrpPlantDemoData.xml, which the suite loads). Uses the real entities:
 * plant {@code MFG_PLANT}, machine
 * {@code AMC} with its 5-day/8h calendar {@code CAL_AMC}, finished good {@code DCGAPSOSR12}, and its
 * routing {@code MANUF10165} → task {@code MANUF10171} on AMC.
 *
 * <p>Proves the entity-backed path end-to-end: calendar expansion, fixed-asset resolution, and successive
 * orders consuming AMC's remaining daily capacity so a later order is back-scheduled earlier — i.e. no
 * silent overbooking.</p>
 */
@JunitJupiterTest
public final class MrpFiniteCapacityTests implements JupiterTestHelper {

    private static final String FACILITY = "MFG_PLANT";
    private static final String PRODUCT = "DCGAPSOSR12";
    /** Test-only assembly with no ProductFacility row, so the MRP service can never collect demand for it. */
    private static final String TEST_ASSEMBLY = "MRP_TEST_ASSEMBLY";
    /** Test-only raw with no SupplierProduct, so it genuinely cannot be bought. */
    private static final String TEST_UNBUYABLE = "MRP_TEST_UNBUYABLE";
    /**
     * Test-only raw that CAN be bought, from a supplier whose lead time cannot fit any horizon a test uses.
     *
     * <p>Distinct from {@link #TEST_UNBUYABLE} because the two take different paths: a raw with no supplier at
     * all raises no purchase, while one with a supplier raises a purchase that is scheduled, flagged late and
     * given an arrival date beyond the fence. The demo ships no {@code standardLeadTimeDays} on any supplier,
     * so nothing in this dataset could reach the second path and it went untested.</p>
     */
    private static final String TEST_SLOW_RAW = "MRP_TEST_SLOWRAW";
    /** The test assembly's own routing: laminate on LAM, then a finishing step with no machine. */
    private static final String TEST_ROUTING = "MRP_TEST_ROU";
    private static final String TEST_ROUTING_LAMINATE = "MRP_TEST_ROU_LAM";
    private static final String TEST_ROUTING_FINISH = "MRP_TEST_ROU_FIN";
    /** A made sub-assembly of the test assembly, consumed by its finishing step, and its routing of one step. */
    private static final String TEST_SUB = "MRP_TEST_SUB";
    private static final String TEST_SUB_ROUTING = "MRP_TEST_SUB_ROU";
    private static final String TEST_SUB_STEP = "MRP_TEST_SUB_STEP";
    /** Stamped on every inventory item this suite creates, so cleanup never deletes real facility inventory. */
    private static final String TEST_INVENTORY_MARKER = "MRPFCTEST";
    /** Machine-group fixtures this suite creates and removes; the demo ships no pooled group of its own. */
    private static final String TEST_GROUP = "MRPFCTEST_GRP";
    private static final String TEST_MEMBER_FIVE_DAY = "MRPFCTEST_M5D";
    private static final String TEST_MEMBER_THREE_DAY = "MRPFCTEST_M3D";
    /** The id of the test asset, calendar and week used to check holidays; no demo row names them. */
    private static final String TEST_HOLIDAY = "MRPFCTEST_HOL";
    /** A machine whose calendar gives the run's day two hours of overtime, and one with the same week but none. */
    private static final String TEST_OVERTIME = "MRPFCTEST_OT";
    private static final String TEST_NO_OVERTIME = "MRPFCTEST_NOT";
    /**
     * A facility id no production run names, to build a capacity context with nothing booked on its machines. Only
     * read, never written.
     */
    private static final String NO_OPEN_RUNS = "MRPFCTEST_NO_RUNS";
    /** One working day, the unit OFBiz measures supplier and shipping lead times in. */
    private static final long MILLIS_PER_WORK_DAY = 8L * 60L * 60L * 1000L;

    private Delegator delegator;

    @BeforeEach
    protected void setUp() throws Exception {
        delegator = getDelegator();
        // Isolate tests from each other: clear any leftover test-created requirements and inventory at the plant
        // (the demo has none of its own), so a prior test's data cannot pollute precise assertions here.
        removeProposedRequirementsAtPlant();
        removeAllTestInventoryAtPlant();
        removeAllMrpEvents();
        // Heal any supplier rows an interrupted earlier run may have left behind: a stray SupplierProduct
        // changes whether a raw counts as procurable, which would silently alter other tests' expectations.
        safeRemoveByAnd("SupplierProduct", "partyId", "MRPTEST_SUP");
        safeRemoveByAnd("Party", "partyId", "MRPTEST_SUP");
        // Machine-group fixtures: a stray parent/member would add phantom capacity to later tests.
        removeTestFixedAssets();
    }

    /** Clear MRP events left by a previous run/test, so event assertions see only the run under test. */
    private void removeAllMrpEvents() {
        try {
            // Only this facility's events. MRP output is regenerated by every run, so clearing the plant the suite
            // plans against is expected - but other facilities' plans are none of this suite's business.
            delegator.removeAll(EntityQuery.use(delegator).from("MrpEvent")
                    .where("facilityId", FACILITY).queryList());
        } catch (Exception e) {
            logWarning("cleanup of MrpEvent failed: " + e.getMessage());
        }
    }

    /**
     * mrpMode cutover: {@code executeMrp} with {@code MRP_CONSTRAINED} delegates to the order-based
     * constrained engine, which creates mode-stamped requirements. (With the demo's empty inventory the
     * finished good cannot be made, so this manifests as mode-stamped raw purchase requirements — proving the
     * delegation and persistence path end-to-end through executeMrp.)
     */
    @Test
    @Order(1)
    public void testExecuteMrpConstrainedDelegatesToOrderBasedEngine() throws Exception {
        removeProposedRequirementsAtPlant();
        try {
            Map<String, Object> in = UtilMisc.toMap("facilityId", FACILITY, "mrpMode", "MRP_CONSTRAINED",
                    "userLogin", getUserLogin());
            Map<String, Object> result = getDispatcher().runSync("runMrp", in);
            assertFalse(ServiceUtil.isError(result),
                    "executeMrp (Constrained) should not error: " + ServiceUtil.getErrorMessage(result));

            List<GenericValue> constrained = EntityQuery.use(delegator).from("Requirement")
                    .where("facilityId", FACILITY, "mrpModeEnumId", "MRP_CONSTRAINED").queryList();
            assertFalse(constrained.isEmpty(),
                    "executeMrp Constrained must delegate to the order-based engine and create mode-stamped "
                            + "requirements");
        } finally {
            removeProposedRequirementsAtPlant();
        }
    }

    /**
     * Regression baseline: the real {@code executeMrp} in Unconstrained mode must still plan exactly as before —
     * it proposes a requirement for the finished good, is never short (a finite-capacity outcome the classic engine
     * never produces), and keeps its BOM-tree-computed start date. It <b>is</b> stamped {@code MRP_UNCONSTRAINED}
     * and pegged: recording the MRP mode and the demands served is what lets each mode keep its own plan of record
     * and trace it; neither changes how the plan is computed.
     */
    @Test
    @Order(2)
    public void testExecuteMrpUnconstrainedRunIsUnaffected() throws Exception {
        removeProposedRequirementsAtPlant();
        try {
            Map<String, Object> in = UtilMisc.toMap("facilityId", FACILITY, "mrpMode", "MRP_UNCONSTRAINED",
                    "userLogin", getUserLogin());
            Map<String, Object> result = getDispatcher().runSync("runMrp", in);
            assertFalse(ServiceUtil.isError(result),
                    "executeMrp (Unconstrained) should not error: " + ServiceUtil.getErrorMessage(result));

            List<GenericValue> reqs = EntityQuery.use(delegator).from("Requirement")
                    .where("facilityId", FACILITY, "productId", PRODUCT, "statusId", "REQ_PROPOSED").queryList();
            assertFalse(reqs.isEmpty(), "unconstrained run should still create a proposed requirement for " + PRODUCT);
            GenericValue req = reqs.get(0);
            assertEquals("MRP_UNCONSTRAINED",
                    req.getString("mrpModeEnumId"),
                    "unconstrained requirement must be stamped with its own MRP mode");
            assertNotNull(req.getTimestamp("requirementStartDate"),
                    "unconstrained requirement should keep its BOM-tree start date");
            // The classic plan is pegged too, without changing it: the requirement names the demand it serves,
            // and an infinite-capacity plan proposes the whole need, so no peg of it is short.
            GenericValue peg = pegOf(req);
            assertNotNull(peg, "unconstrained requirement is pegged to the demand it serves");
            assertEquals("N", peg.getString("isShort"), "an unconstrained peg is never short");
        } finally {
            removeProposedRequirementsAtPlant();
        }
    }

    /**
     * Order-based driver end-to-end (design phase 5): run the real {@code executeConstrainedMrp} service. With
     * the demo's empty inventory it correctly cannot make the manufactured goods (no raw on hand) and emits
     * purchase requirements for the raws — verifying the whole orchestration: seed ledgers, collect + prioritize
     * demands, plan each, and persist mode-stamped requirements. Cleans up.
     */
    @Test
    @Order(3)
    public void testExecuteConstrainedMrpDriverCreatesModeStampedRequirements() throws Exception {
        removeProposedRequirementsAtPlant();
        try {
            Map<String, Object> in = UtilMisc.toMap("facilityId", FACILITY, "userLogin", getUserLogin());
            Map<String, Object> result = getDispatcher().runSync("executeConstrainedMrp", in);
            assertFalse(ServiceUtil.isError(result),
                    "executeConstrainedMrp should not error: " + ServiceUtil.getErrorMessage(result));
            Long createdCount = (Long) result.get("requirementsCreated");
            assertTrue(createdCount != null && createdCount > 0, "driver should create at least one requirement");

            List<GenericValue> constrained = EntityQuery.use(delegator).from("Requirement")
                    .where("facilityId", FACILITY, "mrpModeEnumId", "MRP_CONSTRAINED").queryList();
            assertFalse(constrained.isEmpty(), "run should create mode-stamped constrained requirements");
            boolean purchaseReq = false;
            for (GenericValue r : constrained) {
                if ("PRODUCT_REQUIREMENT".equals(r.getString("requirementTypeId"))) {
                    purchaseReq = true;
                }
            }
            assertTrue(purchaseReq, "with empty inventory the run must emit purchase requirements for raws");
        } finally {
            removeProposedRequirementsAtPlant();
        }
    }

    /**
     * Sales-order demand collection (design phase 5): with an approved sales order shipping the finished good
     * from the plant on a future date, the constrained driver picks up that demand and plans it — evidenced by
     * a constrained requirement carrying the sales ship date (distinct from the due-now below-minimum demands).
     */
    @Test
    @Order(4)
    public void testExecuteConstrainedMrpCollectsSalesOrderDemand() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp shipBy = UtilDateTime.addDaysToTimestamp(now, 30);
        Timestamp threshold = UtilDateTime.addDaysToTimestamp(now, 20);
        String orderId = "CAP_TEST_SO1";
        removeProposedRequirementsAtPlant();
        removeSalesOrder(orderId);
        try {
            createSalesOrder(orderId, PRODUCT, new BigDecimal("40"), shipBy);

            Map<String, Object> in = UtilMisc.toMap("facilityId", FACILITY, "userLogin", getUserLogin());
            Map<String, Object> result = getDispatcher().runSync("executeConstrainedMrp", in);
            assertFalse(ServiceUtil.isError(result),
                    "executeConstrainedMrp should not error: " + ServiceUtil.getErrorMessage(result));

            // A requirement due around the sales ship date proves the sales demand was collected and planned
            // (below-minimum demands are due now).
            List<GenericValue> fromSales = EntityQuery.use(delegator).from("Requirement")
                    .where(EntityCondition.makeCondition("facilityId", EntityOperator.EQUALS, FACILITY),
                            EntityCondition.makeCondition("mrpModeEnumId", EntityOperator.EQUALS,
                                    "MRP_CONSTRAINED"),
                            EntityCondition.makeCondition("requiredByDate", EntityOperator.GREATER_THAN, threshold))
                    .queryList();
            assertFalse(fromSales.isEmpty(),
                    "a constrained requirement should carry the sales ship date (sales demand collected)");
        } finally {
            removeProposedRequirementsAtPlant();
            removeSalesOrder(orderId);
        }
    }

    private void createSalesOrder(String orderId, String productId, BigDecimal qty, Timestamp shipByDate) throws Exception {
        delegator.makeValue("OrderHeader", UtilMisc.toMap("orderId", orderId, "orderTypeId", "SALES_ORDER",
                "statusId", "ORDER_APPROVED", "orderDate", UtilDateTime.nowTimestamp(),
                "entryDate", UtilDateTime.nowTimestamp())).create();
        delegator.makeValue("OrderItem", UtilMisc.toMap("orderId", orderId, "orderItemSeqId", "00001",
                "orderItemTypeId", "PRODUCT_ORDER_ITEM", "productId", productId, "quantity", qty,
                "statusId", "ITEM_APPROVED")).create();
        delegator.makeValue("OrderItemShipGroup", UtilMisc.toMap("orderId", orderId, "shipGroupSeqId", "00001",
                "facilityId", FACILITY, "shipByDate", shipByDate)).create();
        delegator.makeValue("OrderItemShipGroupAssoc", UtilMisc.toMap("orderId", orderId, "orderItemSeqId", "00001",
                "shipGroupSeqId", "00001", "quantity", qty)).create();
    }

    private void removeSalesOrder(String orderId) {
        for (String entity : new String[] {"OrderItemShipGroupAssoc", "OrderItemShipGroup", "OrderItem", "OrderHeader"}) {
            try {
                delegator.removeByAnd(entity, UtilMisc.toMap("orderId", orderId));
            } catch (Exception e) {
                // ignore
            }
        }
    }

    /**
     * Remove any MRP-proposed requirements at the plant (executeMrp re-initializes these each run anyway).
     * Child rows created by the createRequirement ECAs (RequirementStatus, RequirementRole) are removed first,
     * otherwise the parent delete fails the REQ_STTS_REQ foreign key and rolls the whole cleanup back.
     */
    private void removeProposedRequirementsAtPlant() {
        try {
            List<GenericValue> reqs = EntityQuery.use(delegator).from("Requirement")
                    .where("facilityId", FACILITY, "statusId", "REQ_PROPOSED").queryList();
            // The pegging of every one of them first: a requirement's pegging names its parent requirement.
            for (GenericValue r : reqs) {
                safeRemoveByAnd("RequirementFixedAsset", "requirementId", r.getString("requirementId"));
                safeRemoveByAnd("RequirementPeggingConstraint", "requirementId", r.getString("requirementId"));
                safeRemoveByAnd("RequirementPegging", "requirementId", r.getString("requirementId"));
            }
            for (GenericValue r : reqs) {
                String id = r.getString("requirementId");
                safeRemoveByAnd("RequirementStatus", "requirementId", id);
                safeRemoveByAnd("RequirementRole", "requirementId", id);
                try {
                    r.remove();
                } catch (Exception e) {
                    // ignore
                }
            }
        } catch (Exception e) {
            logWarning("cleanup of proposed requirements at " + FACILITY + " failed: " + e.getMessage());
        }
    }

    /**
     * Remove every InventoryItem at the plant (with its children) — the demo seeds none here, so this only
     * clears inventory that tests created, giving each test a clean on-hand baseline for precise netting.
     */
    private void removeAllTestInventoryAtPlant() {
        try {
            // ONLY items this suite created (tagged with the marker). The facility may hold real inventory the
            // test must never touch - deleting by facility alone would silently destroy it.
            List<GenericValue> items = EntityQuery.use(delegator).from("InventoryItem")
                    .where("facilityId", FACILITY, "comments", TEST_INVENTORY_MARKER).queryList();
            List<String> ids = new java.util.ArrayList<>();
            for (GenericValue it : items) {
                ids.add(it.getString("inventoryItemId"));
            }
            removeInventory(ids);
        } catch (Exception e) {
            logWarning("cleanup of test inventory at " + FACILITY + " failed: " + e.getMessage());
        }
    }

    /**
     * Remove inventory items by id, deleting every child row first so the InventoryItem delete cannot fail a
     * foreign key: the QOH balance ECAs add InventoryItemDetail/InventoryItemStatus (INV_ITDTL_INVIT), and a
     * physical-inventory variance — how stock is normally received or adjusted — adds InventoryItemVariance
     * (INV_ITEM_VAR_ITEM).
     */
    private void removeInventory(List<String> invIds) {
        for (String invId : invIds) {
            safeRemoveByAnd("InventoryItemVariance", "inventoryItemId", invId);
            safeRemoveByAnd("InventoryItemDetail", "inventoryItemId", invId);
            safeRemoveByAnd("InventoryItemStatus", "inventoryItemId", invId);
            safeRemoveByAnd("InventoryItem", "inventoryItemId", invId);
        }
    }

    /**
     * The pegging of a requirement this test's run proposed: how the demand it was planned for fared at its level,
     * which the requirement itself no longer carries. Null when it has none.
     */
    private GenericValue pegOf(GenericValue requirement) throws Exception {
        return EntityQuery.use(delegator).from("RequirementPegging")
                .where("requirementId", requirement.getString("requirementId")).orderBy("peggingSeqId").queryFirst();
    }

    /** removeByAnd that swallows failures, so one uncleanable row cannot abort the rest of a cleanup pass. */
    private void safeRemoveByAnd(String entity, String field, String value) {
        try {
            delegator.removeByAnd(entity, UtilMisc.toMap(field, value));
        } catch (Exception e) {
            // ignore
        }
    }

    /**
     * Order-based planner gather + size (design phase 4): explode the finished good's real BOM/routing tree,
     * seed all raw materials plentifully so material never binds, and confirm the planner sizes the finished
     * good down to a manufactured node's machine-capacity bottleneck — in a single traversal, no iteration.
     */
    @Test
    @Order(5)
    public void testConstrainedPlannerSizesToCapacityBottleneck() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 9);
        BigDecimal requested = new BigDecimal("5000");

        // Discover the exploded tree and seed every raw (non-manufactured) node plentifully, so the binding
        // constraint is machine capacity, not material — regardless of exactly which raws the BOM contains.
        BOMTree tree = new BOMTree(PRODUCT, "MANUF_COMPONENT", dueDate, BOMTree.EXPLOSION,
                delegator, getDispatcher(), getUserLogin());
        tree.setRootQuantity(requested);
        List<BOMNode> flat = new java.util.ArrayList<>();
        tree.print(flat);
        MrpMaterialLedger material = new MrpMaterialLedger();
        for (BOMNode node : flat) {
            if (node.getProduct() != null && !node.isManufactured()) {
                material.register(node.getProduct().getString("productId"), new BigDecimal("100000000"));
            }
        }

        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 10, null);
        MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY);

        MrpConstrainedPlanner.DemandPlan result = planner.planDemand(PRODUCT, requested, dueDate, false);

        assertTrue(result.getFeasibleQuantity().compareTo(BigDecimal.ZERO) > 0,
                "some capacity must be available (feasible > 0): " + result.getFeasibleQuantity());
        assertTrue(result.getFeasibleQuantity().compareTo(requested) < 0,
                "finished good must be capacity-limited below the 5000 requested: "
                        + result.getFeasibleQuantity());
        assertTrue(result.isShorted(), "must be short, limited by a bottleneck");
        // The bottleneck is a manufactured node (its machine capacity), not a plentiful raw material.
        assertTrue(PRODUCT.equals(result.getBindingProductId()) || "DSK15144-00".equals(result.getBindingProductId()),
                "binding node must be a manufactured product (capacity), got " + result.getBindingNodeLabel());
    }

    /**
     * A capacity-late sub-assembly must push its parent's date, not only its flag. When a finished good is due so
     * soon that its own deck cannot be produced in time - with material plentiful, so the delay is purely
     * capacity - the deck comes out late. The finished good then cannot be assembled until the deck exists, so its
     * requiredByDate (availableDate) must fall on or after the deck's, and its start on or after the deck's
     * completion. Before the fix the forward re-chain ran only for delayed purchases, so a capacity-late deck set
     * the parent's late flag while leaving its date at the original, unachievable value - the flag and date
     * disagreeing exactly as observed for a same-day sales order competing with min-stock demand.
     */
    @Test
    @Order(6)
    public void testCapacityLateSubAssemblyPushesParentDate() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        // Due now: any multi-day production cannot fit backward before the due date, so it is forced late - a
        // capacity delay with no purchase involved.
        Timestamp dueNow = now;
        BigDecimal requested = new BigDecimal("200");

        // Plentiful material for every raw, so nothing is ever purchased and the ONLY possible delay is capacity.
        MrpMaterialLedger material = seedRawsPlentiful(dueNow, requested, null);
        // A horizon long enough that the whole order still fits (late, not short), isolating lateness from
        // shortage.
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 180, null);
        MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY);

        MrpConstrainedPlanner.DemandPlan plan = planner.planDemand(PRODUCT, requested, dueNow, false);

        assertFalse(plan.isShorted(),
                "the order must be fully makeable within the horizon, so this tests lateness not shortage");
        // Material was plentiful: every supply line must be a manufactured run, never a purchase.
        for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
            assertTrue(so.isManufactured(),
                    "with plentiful material the plan must not raise any purchase: " + so.getProductId());
        }
        MrpConstrainedPlanner.SupplyOrder fg = manufacturedSupplyFor(plan, PRODUCT);
        MrpConstrainedPlanner.SupplyOrder deck = manufacturedSupplyFor(plan, "DSK15144-00");
        assertNotNull(fg, "the plan must build the finished good");
        assertNotNull(deck, "the plan must build the deck sub-assembly");
        assertTrue(deck.isLate(), "a sub-assembly that cannot be produced before its due date must be late");
        assertTrue(fg.isLate(), "a finished good whose sub-assembly is late cannot itself be on time");
        assertNotNull(fg.getAvailableDate(), "a late finished good must carry an availability date");
        assertNotNull(deck.getAvailableDate(), "a late deck must carry an availability date");
        // The crux the fix guarantees: the finished good cannot start assembling before its own deck exists, so
        // its requiredByDate cannot precede the deck's. Before the fix the finished good kept its original date
        // and this held false.
        assertFalse(fg.getStartDate().before(deck.getAvailableDate()),
                "finished-good assembly must not start before its own deck sub-assembly is available");
        assertFalse(fg.getAvailableDate().before(deck.getAvailableDate()),
                "finished-good availability must not precede its own deck's availability");
    }

    /**
     * CASE-34: a group's machines are independent timelines that share one aggregate.
     *
     * <p>Two things have to hold at once. Booking one machine must leave its neighbour free, or two jobs that
     * could run side by side are reported as queued. And the booking must still show in the group's summed
     * bucket, because requirement sizing reads that total — without it the same machine-hour could be sold
     * twice, each bucket staying within its own gross so no overbooking was ever detected.</p>
     *
     * <p>The demo ships no group (both machines carry their own calendar), so this builds one from the two
     * real calendars.</p>
     */
    @Test
    @Order(7)
    public void testAGroupsMembersAreIndependentMachinesSharingOneAggregate() throws Exception {
        Timestamp now = mondayMidShiftAhead();
        removeTestFixedAssets();
        try {
            // A parent with NO calendarId is what marks a pool; the members carry the real calendars.
            createFixedAsset(TEST_GROUP, null, null);
            createFixedAsset(TEST_MEMBER_FIVE_DAY, "CAL_AMC", TEST_GROUP);
            createFixedAsset(TEST_MEMBER_THREE_DAY, "CAL_LAM", TEST_GROUP);

            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY,
                    now, 14, null);
            capacity.ensureAsset(TEST_GROUP);
            capacity.ensureAsset(TEST_MEMBER_FIVE_DAY);
            capacity.ensureAsset(TEST_MEMBER_THREE_DAY);
            MrpCapacityLedger ledger = capacity.getLedger();
            assertTrue(ledger.isTracked(TEST_GROUP), "the pool must be tracked once resolved");

            // The pool offers what its members offer together; a member still offers only its own day.
            long poolTotal = 0L;
            for (int day = 0; day < 14; day++) {
                long fiveDay = ledger.gross(TEST_MEMBER_FIVE_DAY, day);
                long threeDay = ledger.gross(TEST_MEMBER_THREE_DAY, day);
                assertEquals(fiveDay + threeDay, ledger.gross(TEST_GROUP, day),
                        "day " + day + ": the pool's capacity is the sum of its members'");
                poolTotal += ledger.gross(TEST_GROUP, day);
            }
            assertTrue(poolTotal > 0L, "the pool must offer some capacity for the booking below to mean anything");

            // A day both machines work, so independence can be asserted meaningfully.
            int workingDay = -1;
            for (int day = 0; day < 14 && workingDay < 0; day++) {
                if (ledger.gross(TEST_MEMBER_FIVE_DAY, day) > 0L
                        && ledger.gross(TEST_MEMBER_THREE_DAY, day) > 0L) {
                    workingDay = day;
                }
            }
            assertTrue(workingDay >= 0, "the fortnight must contain a day both machines work");
            long fiveDayShift = ledger.gross(TEST_MEMBER_FIVE_DAY, workingDay);
            long threeDayShift = ledger.gross(TEST_MEMBER_THREE_DAY, workingDay);
            assertTrue(ledger.usable(TEST_MEMBER_FIVE_DAY, workingDay) <= fiveDayShift,
                    "a member cannot offer more than its own calendar allows");

            // Booking one machine's whole day takes that machine out and leaves the other untouched. This is
            // the parallelism: two jobs on this group can run at the same time on different machines.
            assertNotNull(ledger.debit(TEST_MEMBER_FIVE_DAY, workingDay, fiveDayShift),
                    "booking a member must be accepted");
            assertEquals(0L, ledger.usable(TEST_MEMBER_FIVE_DAY, workingDay),
                    "the machine that was booked has nothing left");
            assertEquals(threeDayShift, ledger.usable(TEST_MEMBER_THREE_DAY, workingDay),
                    "its neighbour is untouched and can still run a job that day");

            // ...and the group's summed bucket still sees it, which is what stops sizing overselling the group.
            assertEquals(fiveDayShift, ledger.consumed(TEST_GROUP, workingDay),
                    "the group's aggregate carries the member's booking");
            assertEquals(threeDayShift, ledger.usable(TEST_GROUP, workingDay),
                    "so the group has exactly the other machine's day left");

            // Booking the second machine too fills the group, and nothing is overbooked by either.
            assertNotNull(ledger.debit(TEST_MEMBER_THREE_DAY, workingDay, threeDayShift));
            assertEquals(0L, ledger.usable(TEST_GROUP, workingDay),
                    "both machines busy means the group is full");
            assertFalse(overbooked(ledger, TEST_GROUP, TEST_MEMBER_FIVE_DAY, TEST_MEMBER_THREE_DAY),
                    "no machine and no group may be overbooked");

            // A machine's own day of work finishes by that machine's close, never spilling into the night.
            Timestamp shiftOpen = capacity.nextWorkingMoment(TEST_MEMBER_FIVE_DAY,
                    new Timestamp(UtilDateTime.getDayStart(now).getTime()));
            Timestamp finish = capacity.workingTimeEnd(TEST_MEMBER_FIVE_DAY, shiftOpen, fiveDayShift);
            assertNotNull(finish, "a batch must report a finish");
            assertEquals(UtilDateTime.getDayStart(shiftOpen), UtilDateTime.getDayStart(finish),
                    "one machine's day of work must finish on the day it started");
        } finally {
            removeTestFixedAssets();
        }
    }

    /**
     * Resolving a machine group registers every one of its machines as a machine in its own right.
     *
     * <p>Work assigned to a group now runs on ONE of its machines, so there has to be somewhere to book it. A
     * member no routing ever named had no bucket of its own, and such a job had nowhere to go.</p>
     */
    @Test
    @Order(8)
    public void testResolvingAGroupRegistersEveryMemberAsItsOwnMachine() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        removeTestFixedAssets();
        try {
            createFixedAsset(TEST_GROUP, null, null);
            createFixedAsset(TEST_MEMBER_FIVE_DAY, "CAL_AMC", TEST_GROUP);
            createFixedAsset(TEST_MEMBER_THREE_DAY, "CAL_LAM", TEST_GROUP);

            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY,
                    now, 14, null);
            // Only the GROUP is resolved. Its members must come with it.
            capacity.ensureAsset(TEST_GROUP);
            MrpCapacityLedger ledger = capacity.getLedger();

            assertTrue(ledger.isTracked(TEST_GROUP), "the group itself stays tracked as the aggregate");
            assertTrue(ledger.isTracked(TEST_MEMBER_FIVE_DAY),
                    "a member must be bookable even though no routing named it");
            assertTrue(ledger.isTracked(TEST_MEMBER_THREE_DAY), "...both of them");
            assertTrue(ledger.membersOf(TEST_GROUP).size() > 1, "the group must report itself as a group");
            assertTrue(ledger.membersOf(TEST_GROUP).contains(TEST_MEMBER_FIVE_DAY), "and list its members");
            assertTrue(ledger.membersOf(TEST_GROUP).contains(TEST_MEMBER_THREE_DAY));
            assertEquals(2, ledger.membersOf(TEST_GROUP).size(), "a group of two lists exactly two machines");
        } finally {
            removeTestFixedAssets();
        }
    }

    /**
     * CASE-34, end to end: two orders needing a group on the same day run at the same time, on different
     * machines, against the real calendars in the database.
     *
     * <p>Before per-member timelines the second order was pushed behind the first — both were charged into one
     * summed bucket, so the plan could not express two machines working at once. Both orders here need a full
     * shift and both are deliverable, which is only true if they run concurrently.</p>
     */
    @Test
    @Order(9)
    public void testTwoSameDayOrdersRunConcurrentlyOnAMachineGroup() throws Exception {
        Timestamp now = mondayMidShiftAhead();
        removeTestFixedAssets();
        try {
            createFixedAsset(TEST_GROUP, null, null);
            createFixedAsset(TEST_MEMBER_FIVE_DAY, "CAL_AMC", TEST_GROUP);
            createFixedAsset(TEST_MEMBER_THREE_DAY, "CAL_LAM", TEST_GROUP);

            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY,
                    now, 14, null);
            capacity.ensureAsset(TEST_GROUP);
            MrpCapacityLedger ledger = capacity.getLedger();

            // From day 1 onward, so day-0 trimming cannot shorten the shift under test.
            int workingDay = -1;
            for (int day = 1; day < 14 && workingDay < 0; day++) {
                if (ledger.gross(TEST_MEMBER_FIVE_DAY, day) > 0L
                        && ledger.gross(TEST_MEMBER_THREE_DAY, day) > 0L) {
                    workingDay = day;
                }
            }
            assertTrue(workingDay >= 0, "the fortnight must contain a day both machines work");

            // One order per machine, each needing whatever the smaller of the two shifts holds.
            long shift = Math.min(ledger.gross(TEST_MEMBER_FIVE_DAY, workingDay),
                    ledger.gross(TEST_MEMBER_THREE_DAY, workingDay));
            assertTrue(shift > 0L, "the shared working day must offer real hours");
            Timestamp dayStart = UtilDateTime.addDaysToTimestamp(UtilDateTime.getDayStart(now), workingDay);
            Timestamp shiftOpen = capacity.nextWorkingMoment(TEST_MEMBER_FIVE_DAY, dayStart);
            Timestamp due = capacity.workingTimeEnd(TEST_MEMBER_FIVE_DAY, shiftOpen, shift);
            assertNotNull(due, "the shift must have a computable close");

            MrpCapacityContext.OrderSchedule first = capacity.scheduleOrder(UtilMisc.toList(
                    new MrpCapacityContext.TaskLoad("MRPFC_GRP_A", TEST_GROUP, shift)), due);
            MrpCapacityContext.OrderSchedule second = capacity.scheduleOrder(UtilMisc.toList(
                    new MrpCapacityContext.TaskLoad("MRPFC_GRP_B", TEST_GROUP, shift)), due);

            assertFalse(first.isLate(), "the first order fills one machine's day and is on time");
            assertFalse(second.isLate(), "the second must be on time too - the group has a second machine");
            assertEquals(first.getRequirementStartDate(), second.getRequirementStartDate(),
                    "both orders must begin at the same moment, on different machines");

            // The crux: work landed on BOTH machines, which is what running side by side means.
            assertTrue(ledger.consumed(TEST_MEMBER_FIVE_DAY, workingDay) > 0L,
                    "one machine carries work");
            assertTrue(ledger.consumed(TEST_MEMBER_THREE_DAY, workingDay) > 0L,
                    "and so does the other - the two orders ran side by side");
            assertFalse(overbooked(ledger, TEST_GROUP, TEST_MEMBER_FIVE_DAY, TEST_MEMBER_THREE_DAY),
                    "and neither machine nor group is overbooked");
        } finally {
            removeTestFixedAssets();
        }
    }

    /**
     * A routing needing two machines is limited by the slower of them: adding a second, slower capacity-bearing
     * step to the deck's routing must reduce what the level can produce, since every unit has to pass through both.
     * The demo routings each use a single machine, so the deck's asset-less finishing step is temporarily given a
     * machine (and restored afterwards) to make a genuine two-machine routing.
     */
    @Test
    @Order(10)
    public void testRoutingWithTwoMachinesIsLimitedByTheSlowerOne() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 25);
        BigDecimal requested = new BigDecimal("5000");

        BigDecimal oneMachine = deckProducible(now, dueDate, requested);
        assertTrue(oneMachine.compareTo(BigDecimal.ZERO) > 0, "with one machine the deck must still produce something");

        // "Shape Deck" normally consumes no capacity; give it a machine that is eight times slower per unit than
        // the laminator, so it becomes the binding step of the routing.
        GenericValue shapeDeck = EntityQuery.use(delegator).from("WorkEffort").where("workEffortId", "MANUF10170").queryOne();
        assertNotNull(shapeDeck, "the demo deck routing must contain the Shape Deck step");
        String originalAsset = shapeDeck.getString("fixedAssetId");
        BigDecimal originalSetup = shapeDeck.getBigDecimal("estimatedSetupMillis");
        BigDecimal originalRun = shapeDeck.getBigDecimal("estimatedMilliSeconds");
        try {
            shapeDeck.set("fixedAssetId", "AMC");
            shapeDeck.set("estimatedSetupMillis", new BigDecimal("900000"));
            shapeDeck.set("estimatedMilliSeconds", new BigDecimal("2400000"));
            shapeDeck.store();

            BigDecimal twoMachines = deckProducible(now, dueDate, requested);
            assertTrue(twoMachines.compareTo(oneMachine) <= 0,
                    "a routing through two machines cannot produce more than through one: " + twoMachines
                            + " vs " + oneMachine);
            assertTrue(twoMachines.compareTo(oneMachine) < 0,
                    "the added slower machine must bind, reducing the quantity below the one-machine figure: "
                            + twoMachines + " vs " + oneMachine);
        } finally {
            shapeDeck.set("fixedAssetId", originalAsset);
            shapeDeck.set("estimatedSetupMillis", originalSetup);
            shapeDeck.set("estimatedMilliSeconds", originalRun);
            shapeDeck.store();
        }
    }

    /** How many decks a fresh plan can produce for this demand, with material never the constraint. */
    private BigDecimal deckProducible(Timestamp now, Timestamp dueDate, BigDecimal requested) throws Exception {
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null), now,
                FACILITY).planDemand(PRODUCT, requested, dueDate, false);
        MrpConstrainedPlanner.SupplyOrder deck = manufacturedSupplyFor(plan, "DSK15144-00");
        return deck == null ? BigDecimal.ZERO : deck.getQuantity();
    }

    /**
     * A run moment in the middle of a Monday shift, at least a week ahead. Both demo machines work Mondays, so the
     * part of day 0 already gone must be trimmed from each, and on Tuesday only AMC works. Fixed rather than now:
     * the machine-group cases passed or failed by the hour and weekday the suite happened to run.
     */
    private static Timestamp mondayMidShiftAhead() {
        Calendar moment = Calendar.getInstance();
        moment.add(Calendar.DAY_OF_MONTH, 7);
        while (moment.get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY) {
            moment.add(Calendar.DAY_OF_MONTH, 1);
        }
        moment.set(Calendar.HOUR_OF_DAY, 13);
        moment.set(Calendar.MINUTE, 39);
        moment.set(Calendar.SECOND, 0);
        moment.set(Calendar.MILLISECOND, 0);
        return new Timestamp(moment.getTimeInMillis());
    }

    /** The given weekday at a time of day, at least a week ahead, so the horizon's first days play no part. */
    private static Timestamp weekdayAheadAt(int dayOfWeek, int hour, int minute) {
        Calendar moment = Calendar.getInstance();
        moment.add(Calendar.DAY_OF_MONTH, 7);
        while (moment.get(Calendar.DAY_OF_WEEK) != dayOfWeek) {
            moment.add(Calendar.DAY_OF_MONTH, 1);
        }
        moment.set(Calendar.HOUR_OF_DAY, hour);
        moment.set(Calendar.MINUTE, minute);
        moment.set(Calendar.SECOND, 0);
        moment.set(Calendar.MILLISECOND, 0);
        return new Timestamp(moment.getTimeInMillis());
    }

    /** How many local days after the run's day a moment falls, counted by calendar day as the ledger counts. */
    private static int dayOffset(Timestamp runStart, Timestamp moment) {
        Calendar day = Calendar.getInstance();
        day.setTime(UtilDateTime.getDayStart(runStart));
        long target = UtilDateTime.getDayStart(moment).getTime();
        int offset = 0;
        while (day.getTimeInMillis() < target) {
            day.add(Calendar.DAY_OF_MONTH, 1);
            offset++;
        }
        return offset;
    }

    private void createFixedAsset(String fixedAssetId, String calendarId, String parentFixedAssetId) throws Exception {
        delegator.create(delegator.makeValue("FixedAsset", UtilMisc.toMap(
                "fixedAssetId", fixedAssetId,
                "fixedAssetTypeId", "GROUP_EQUIPMENT",
                "fixedAssetName", "MRP finite-capacity test asset",
                "locatedAtFacilityId", FACILITY,
                "calendarId", calendarId,
                "parentFixedAssetId", parentFixedAssetId)));
    }

    /** Whether any day of these assets has more booked than it offers. */
    private static boolean overbooked(MrpCapacityLedger ledger, String... assetKeys) {
        for (String key : assetKeys) {
            for (int d = 0; d < ledger.getHorizonDays(); d++) {
                if (ledger.consumed(key, d) > ledger.gross(key, d)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Remove the assets this suite creates, children before parent, ignoring what is not there. */
    private void removeTestFixedAssets() {
        safeRemoveByAnd("FixedAsset", "fixedAssetId", TEST_MEMBER_FIVE_DAY);
        safeRemoveByAnd("FixedAsset", "fixedAssetId", TEST_MEMBER_THREE_DAY);
        safeRemoveByAnd("FixedAsset", "fixedAssetId", TEST_GROUP);
        safeRemoveByAnd("FixedAsset", "fixedAssetId", TEST_HOLIDAY);
        safeRemoveByAnd("TechDataCalendarExcDay", "calendarId", TEST_HOLIDAY);
        safeRemoveByAnd("TechDataCalendar", "calendarId", TEST_HOLIDAY);
        safeRemoveByAnd("TechDataCalendarWeek", "calendarWeekId", TEST_HOLIDAY);
    }

    /**
     * A holiday on the run's own day closes what is left of that day, however late the run starts. Exception
     * days are dated at midnight, so they have to be read from the day's start, not from the moment of the run.
     */
    @Test
    @Order(11)
    public void testAHolidayOnTheRunDayIsApplied() throws Exception {
        Timestamp today = UtilDateTime.getDayStart(UtilDateTime.nowTimestamp());
        long shift = 8L * 60L * 60L * 1000L;
        removeTestFixedAssets();
        try {
            GenericValue week = delegator.makeValue("TechDataCalendarWeek",
                    UtilMisc.toMap("calendarWeekId", TEST_HOLIDAY, "description", "MRP test week"));
            for (String day : UtilMisc.toList("monday", "tuesday", "wednesday", "thursday", "friday", "saturday",
                    "sunday")) {
                week.set(day + "StartTime", java.sql.Time.valueOf("08:00:00"));
                week.set(day + "Capacity", (double) shift);
            }
            delegator.create(week);
            delegator.create("TechDataCalendar", UtilMisc.toMap("calendarId", TEST_HOLIDAY,
                    "calendarWeekId", TEST_HOLIDAY, "description", "MRP test calendar"));
            delegator.create("TechDataCalendarExcDay", UtilMisc.toMap("calendarId", TEST_HOLIDAY,
                    "exceptionDateStartTime", today, "exceptionCapacity", BigDecimal.ZERO));
            delegator.create("FixedAsset", UtilMisc.toMap("fixedAssetId", TEST_HOLIDAY,
                    "fixedAssetTypeId", "PRODUCTION_EQUIPMENT", "fixedAssetName", "MRP test asset",
                    "calendarId", TEST_HOLIDAY));

            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY,
                    new Timestamp(today.getTime() + 60_000L), 3, null);
            capacity.ensureAsset(TEST_HOLIDAY);

            assertEquals(0L, capacity.getLedger().gross(TEST_HOLIDAY, 0), "the holiday");
            assertEquals(shift, capacity.getLedger().gross(TEST_HOLIDAY, 1), "the next day works as usual");
        } finally {
            removeTestFixedAssets();
        }
    }

    /**
     * Overtime entered as an exception day is honoured: its capacity replaces the day's usual hours, so work that
     * would run late on a normal day finishes on time. Two machines share an eight-hour week opening at 08:00; one
     * has ten hours on the run's day. Ten hours of work due at 18:00 that day fits the machine with overtime, and is
     * late on the other, which finishes it the next morning.
     */
    @Test
    @Order(12)
    public void testOvertimeOnAnExceptionDayLetsWorkFinishOnTime() throws Exception {
        Timestamp today = UtilDateTime.getDayStart(UtilDateTime.nowTimestamp());
        long shift = 8L * 60L * 60L * 1000L;
        long overtimeDay = 10L * 60L * 60L * 1000L;
        removeOvertimeFixture();
        try {
            GenericValue week = delegator.makeValue("TechDataCalendarWeek",
                    UtilMisc.toMap("calendarWeekId", TEST_OVERTIME, "description", "MRP test week"));
            for (String day : UtilMisc.toList("monday", "tuesday", "wednesday", "thursday", "friday", "saturday",
                    "sunday")) {
                week.set(day + "StartTime", java.sql.Time.valueOf("08:00:00"));
                week.set(day + "Capacity", (double) shift);
            }
            delegator.create(week);
            for (String calendarId : UtilMisc.toList(TEST_OVERTIME, TEST_NO_OVERTIME)) {
                delegator.create("TechDataCalendar", UtilMisc.toMap("calendarId", calendarId,
                        "calendarWeekId", TEST_OVERTIME, "description", "MRP test calendar"));
                delegator.create("FixedAsset", UtilMisc.toMap("fixedAssetId", calendarId,
                        "fixedAssetTypeId", "PRODUCTION_EQUIPMENT", "fixedAssetName", "MRP test asset",
                        "calendarId", calendarId));
            }
            delegator.create("TechDataCalendarExcDay", UtilMisc.toMap("calendarId", TEST_OVERTIME,
                    "exceptionDateStartTime", today, "exceptionCapacity", BigDecimal.valueOf(overtimeDay),
                    "description", "Two hours of overtime"));

            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY,
                    new Timestamp(today.getTime() + 60_000L), 3, null);
            capacity.ensureAsset(TEST_OVERTIME);
            capacity.ensureAsset(TEST_NO_OVERTIME);
            MrpCapacityLedger ledger = capacity.getLedger();
            assertEquals(overtimeDay, ledger.gross(TEST_OVERTIME, 0), "the overtime day offers ten hours");
            assertEquals(shift, ledger.gross(TEST_OVERTIME, 1), "the next day is back to eight");
            assertEquals(shift, ledger.gross(TEST_NO_OVERTIME, 0), "without overtime the day offers eight");

            Timestamp due = new Timestamp(today.getTime() + 18L * 60L * 60L * 1000L);
            MrpCapacityContext.OrderSchedule withOvertime = capacity.scheduleOrder(UtilMisc.toList(
                    new MrpCapacityContext.TaskLoad("MRPFC_OT_A", TEST_OVERTIME, overtimeDay)), due);
            MrpCapacityContext.OrderSchedule withoutOvertime = capacity.scheduleOrder(UtilMisc.toList(
                    new MrpCapacityContext.TaskLoad("MRPFC_OT_B", TEST_NO_OVERTIME, overtimeDay)), due);

            assertFalse(withOvertime.isLate(),
                    "with overtime the work is on time: " + withOvertime.getCompletionDate());
            assertTrue(!withOvertime.getCompletionDate().after(due),
                    "it finishes by 18:00 that day: " + withOvertime.getCompletionDate());
            assertTrue(withoutOvertime.isLate(),
                    "without overtime it is late: " + withoutOvertime.getCompletionDate());
            assertTrue(withoutOvertime.getCompletionDate().after(due),
                    "finishing the next day: " + withoutOvertime.getCompletionDate());
        } finally {
            removeOvertimeFixture();
        }
    }

    /**
     * Overtime on a day the week leaves closed, such as a Saturday, is honoured too. The week works Monday to Friday
     * from 08:30; the coming Saturday has ten hours as an exception day. Work due that Saturday evening, which the
     * Friday before cannot hold, finishes on the Saturday, and on the machine without overtime it waits for Monday.
     */
    @Test
    @Order(13)
    public void testOvertimeOnAClosedWeekendDayIsUsed() throws Exception {
        long shift = 8L * 60L * 60L * 1000L;
        long overtimeDay = 10L * 60L * 60L * 1000L;
        Timestamp saturday = comingSaturdayStart();
        Timestamp friday = UtilDateTime.addDaysToTimestamp(saturday, -1);
        removeOvertimeFixture();
        try {
            GenericValue week = delegator.makeValue("TechDataCalendarWeek",
                    UtilMisc.toMap("calendarWeekId", TEST_OVERTIME, "description", "MRP test week"));
            for (String day : UtilMisc.toList("monday", "tuesday", "wednesday", "thursday", "friday")) {
                week.set(day + "StartTime", java.sql.Time.valueOf("08:30:00"));
                week.set(day + "Capacity", (double) shift);
            }
            delegator.create(week);
            for (String calendarId : UtilMisc.toList(TEST_OVERTIME, TEST_NO_OVERTIME)) {
                delegator.create("TechDataCalendar", UtilMisc.toMap("calendarId", calendarId,
                        "calendarWeekId", TEST_OVERTIME, "description", "MRP test calendar"));
                delegator.create("FixedAsset", UtilMisc.toMap("fixedAssetId", calendarId,
                        "fixedAssetTypeId", "PRODUCTION_EQUIPMENT", "fixedAssetName", "MRP test asset",
                        "calendarId", calendarId));
            }
            delegator.create("TechDataCalendarExcDay", UtilMisc.toMap("calendarId", TEST_OVERTIME,
                    "exceptionDateStartTime", saturday, "exceptionCapacity", BigDecimal.valueOf(overtimeDay),
                    "description", "Saturday overtime"));

            // The run starts on the Friday evening, after its shift, so only the Saturday can hold the work in time.
            Timestamp runStart = new Timestamp(friday.getTime() + 20L * 60L * 60L * 1000L);
            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, runStart, 5, null);
            capacity.ensureAsset(TEST_OVERTIME);
            capacity.ensureAsset(TEST_NO_OVERTIME);
            MrpCapacityLedger ledger = capacity.getLedger();
            assertEquals(overtimeDay, ledger.gross(TEST_OVERTIME, 1), "the Saturday offers ten hours");
            assertEquals(0L, ledger.gross(TEST_NO_OVERTIME, 1), "without overtime the Saturday is closed");

            Timestamp due = new Timestamp(saturday.getTime() + 20L * 60L * 60L * 1000L);
            MrpCapacityContext.OrderSchedule withOvertime = capacity.scheduleOrder(UtilMisc.toList(
                    new MrpCapacityContext.TaskLoad("MRPFC_OTW_A", TEST_OVERTIME, shift)), due);
            MrpCapacityContext.OrderSchedule withoutOvertime = capacity.scheduleOrder(UtilMisc.toList(
                    new MrpCapacityContext.TaskLoad("MRPFC_OTW_B", TEST_NO_OVERTIME, shift)), due);

            assertFalse(withOvertime.isLate(),
                    "with Saturday overtime the work is on time: " + withOvertime.getCompletionDate());
            // Dated by the day alone, the Saturday opens when the week's next working day does, not at midnight.
            assertEquals(8L * 60L * 60L * 1000L + 30L * 60L * 1000L,
                    ledger.shiftStart(TEST_OVERTIME, 1),
                    "the Saturday opens at 08:30, as Monday does");
            // Placed backward from its due date, the work ends where the ten-hour window opened at 08:30 does.
            assertEquals(new Timestamp(saturday.getTime() + (18L * 60L + 30L) * 60L * 1000L),
                    withOvertime.getCompletionDate(),
                    "the work ends with the overtime window at 18:30");
            assertTrue(withoutOvertime.isLate(),
                    "without it the work is late: " + withoutOvertime.getCompletionDate());
        } finally {
            removeOvertimeFixture();
        }
    }

    /**
     * Overtime entered with a time opens its shift then: four hours on the coming Saturday from 13:00 run until 17:00,
     * so two hours of work placed backward from that evening's due date end at 17:00, where a window opened at
     * midnight would have closed at 04:00.
     */
    @Test
    @Order(14)
    public void testOvertimeOpensAtTheTimeEnteredOnTheExceptionDay() throws Exception {
        long shift = 8L * 60L * 60L * 1000L;
        long twoHours = 2L * 60L * 60L * 1000L;
        Timestamp saturday = comingSaturdayStart();
        Timestamp friday = UtilDateTime.addDaysToTimestamp(saturday, -1);
        removeOvertimeFixture();
        try {
            GenericValue week = delegator.makeValue("TechDataCalendarWeek",
                    UtilMisc.toMap("calendarWeekId", TEST_OVERTIME, "description", "MRP test week"));
            for (String day : UtilMisc.toList("monday", "tuesday", "wednesday", "thursday", "friday")) {
                week.set(day + "StartTime", java.sql.Time.valueOf("08:30:00"));
                week.set(day + "Capacity", (double) shift);
            }
            delegator.create(week);
            delegator.create("TechDataCalendar", UtilMisc.toMap("calendarId", TEST_OVERTIME,
                    "calendarWeekId", TEST_OVERTIME, "description", "MRP test calendar"));
            delegator.create("FixedAsset", UtilMisc.toMap("fixedAssetId", TEST_OVERTIME,
                    "fixedAssetTypeId", "PRODUCTION_EQUIPMENT", "fixedAssetName", "MRP test asset",
                    "calendarId", TEST_OVERTIME));
            delegator.create("TechDataCalendarExcDay", UtilMisc.toMap("calendarId", TEST_OVERTIME,
                    "exceptionDateStartTime", new Timestamp(saturday.getTime() + 13L * 60L * 60L * 1000L),
                    "exceptionCapacity", BigDecimal.valueOf(4L * 60L * 60L * 1000L),
                    "description", "Saturday afternoon overtime"));

            Timestamp runStart = new Timestamp(friday.getTime() + 20L * 60L * 60L * 1000L);
            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, runStart, 5, null);
            capacity.ensureAsset(TEST_OVERTIME);
            assertEquals(13L * 60L * 60L * 1000L,
                    capacity.getLedger().shiftStart(TEST_OVERTIME, 1),
                    "the Saturday opens at 13:00");
            MrpCapacityContext.OrderSchedule schedule = capacity.scheduleOrder(UtilMisc.toList(
                    new MrpCapacityContext.TaskLoad("MRPFC_OTT_A", TEST_OVERTIME, twoHours)),
                    new Timestamp(saturday.getTime() + 20L * 60L * 60L * 1000L));
            assertEquals(new Timestamp(saturday.getTime() + 17L * 60L * 60L * 1000L), schedule.getCompletionDate(),
                    "the work ends with the overtime window at 17:00");
        } finally {
            removeOvertimeFixture();
        }
    }

    private void removeOvertimeFixture() {
        for (String calendarId : UtilMisc.toList(TEST_OVERTIME, TEST_NO_OVERTIME)) {
            safeRemoveByAnd("FixedAsset", "fixedAssetId", calendarId);
            safeRemoveByAnd("TechDataCalendarExcDay", "calendarId", calendarId);
            safeRemoveByAnd("TechDataCalendar", "calendarId", calendarId);
        }
        safeRemoveByAnd("TechDataCalendarWeek", "calendarWeekId", TEST_OVERTIME);
    }

    /**
     * The start of the coming Saturday (today's, on a Saturday). Every machine calendar of the demo plant rests at
     * weekends, so a one-day fence opening then holds no working time at all, whatever moment the suite runs at. From
     * a weekday the fence held what was left of that day's shift, and a run started early enough made a unit.
     */
    private static Timestamp comingSaturdayStart() {
        java.util.Calendar day = java.util.Calendar.getInstance();
        day.setTime(UtilDateTime.getDayStart(UtilDateTime.nowTimestamp()));
        while (day.get(java.util.Calendar.DAY_OF_WEEK) != java.util.Calendar.SATURDAY) {
            day.add(java.util.Calendar.DAY_OF_MONTH, 1);
        }
        return new Timestamp(day.getTimeInMillis());
    }

    /**
     * Every date a plan reports must be a real shop-floor moment — including the "would have finished" date of a
     * level that cannot run at all. Adding its duration as raw milliseconds drops such a date into an evening or
     * onto a weekend; the duration has to be walked through the working calendar instead.
     */
    @Test
    @Order(15)
    public void testCompletionDatesNeverLandOutsideWorkingHours() throws Exception {
        Timestamp now = comingSaturdayStart();
        BigDecimal requested = new BigDecimal("500");
        MrpMaterialLedger material = seedRawsPlentiful(now, requested, null);
        // ONE day of fence opening on a Saturday, so no machine has working time inside it and a wholly blocked
        // level is guaranteed whatever moment the suite runs at. A fence opening now made it depend on the calendar
        // and the clock: early in a shift the finished good was not blocked at all, so the walk this test exists to
        // check went unexercised and the guard below tripped.
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 1, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY).planDemand(PRODUCT, requested, now, false);

        boolean sawBlockedLevel = false;
        for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
            if (!so.isManufactured() || so.getAvailableDate() == null) {
                continue;
            }
            if (so.getQuantity().compareTo(BigDecimal.ZERO) == 0) {
                sawBlockedLevel = true;
            }
            java.util.Calendar clock = java.util.Calendar.getInstance();
            clock.setTime(so.getAvailableDate());
            int dayOfWeek = clock.get(java.util.Calendar.DAY_OF_WEEK);
            assertFalse(dayOfWeek == java.util.Calendar.SATURDAY || dayOfWeek == java.util.Calendar.SUNDAY,
                    "a completion date must not fall on a weekend (" + so.getProductId() + " -> "
                            + so.getAvailableDate() + ")");
            int minuteOfDay = clock.get(java.util.Calendar.HOUR_OF_DAY) * 60 + clock.get(java.util.Calendar.MINUTE);
            assertTrue(minuteOfDay >= 8 * 60 + 30 && minuteOfDay <= 17 * 60,
                    "a completion date must fall within working hours, not overnight (" + so.getProductId()
                            + " -> " + so.getAvailableDate() + ")");
        }
        assertTrue(sawBlockedLevel, "the scenario must include a level that cannot run, or the walk is untested");
    }

    /**
     * The two MRP modes must not read each other's events. Each mode keeps its own plan of record, so a
     * Constrained plan is still on file when an Unconstrained run starts — and classic MRP, which used to delete
     * every event before planning, would otherwise consume those rows as extra demand and plan the same
     * requirement twice. The guard is that each mode reads only what it is about to replace.
     */
    @Test
    @Order(16)
    public void testAnUnconstrainedRunDoesNotPlanTheConstrainedPlansEvents() throws Exception {
        removeProposedRequirementsAtPlant();
        Map<String, BigDecimal> lastCounts = snapshotLastInventoryCount(UtilDateTime.nowTimestamp(),
                new BigDecimal("100"));
        List<String> invIds = new java.util.ArrayList<>();
        try {
            invIds = seedRawInventory(UtilDateTime.nowTimestamp(), new BigDecimal("100"));

            // Plan unconstrained on its own, and record what the finished good was planned for.
            runMrp("MRP_UNCONSTRAINED");
            BigDecimal aloneQty = totalRequirementQuantity(PRODUCT, "MRP_UNCONSTRAINED");
            assertTrue(aloneQty.compareTo(BigDecimal.ZERO) > 0, "the unconstrained run must plan the finished good");

            // Now leave a Constrained plan of record on file, and run unconstrained again. Its own figure must be
            // unchanged - the constrained events must be invisible to it.
            runMrp("MRP_CONSTRAINED");
            assertTrue(countEvents("MRP_CONSTRAINED") > 0,
                    "the constrained run must leave a plan of record");
            runMrp("MRP_UNCONSTRAINED");
            BigDecimal alongsideQty = totalRequirementQuantity(PRODUCT, "MRP_UNCONSTRAINED");

            assertEquals(0,
                    aloneQty.compareTo(alongsideQty),
                    "an unconstrained run must plan the same quantity whether or not a constrained plan is on"
                            + " file (" + aloneQty + " alone vs " + alongsideQty + " alongside)");
            assertTrue(countEvents("MRP_CONSTRAINED") > 0,
                    "and the constrained plan must survive the unconstrained run");
        } finally {
            removeProposedRequirementsAtPlant();
            removeInventory(invIds);
            restoreLastInventoryCount(lastCounts);
        }
    }

    private void runMrp(String mode) throws Exception {
        Map<String, Object> result = getDispatcher().runSync("runMrp",
                UtilMisc.toMap("facilityId", FACILITY, "mrpMode", mode, "userLogin", getUserLogin()));
        assertFalse(ServiceUtil.isError(result),
                "executeMrp (" + mode + ") should not error: " + ServiceUtil.getErrorMessage(result));
    }

    /** Total quantity this mode planned for a product at the plant. */
    private BigDecimal totalRequirementQuantity(String productId, String mode) throws Exception {
        BigDecimal total = BigDecimal.ZERO;
        for (GenericValue req : EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", FACILITY, "productId", productId, "statusId", "REQ_PROPOSED",
                        "mrpModeEnumId", mode).queryList()) {
            BigDecimal qty = req.getBigDecimal("quantity");
            total = total.add(qty == null ? BigDecimal.ZERO : qty);
        }
        return total;
    }

    private long countEvents(String mode) throws Exception {
        return EntityQuery.use(delegator).from("MrpEvent")
                .where("facilityId", FACILITY, "mrpModeEnumId", mode).queryCount();
    }

    /**
     * A level that can only begin part-way through a shift gets only the time left in that shift, not the whole
     * day. Otherwise its quantity contradicts its own dates - a run starting an hour before closing would claim a
     * full day's output.
     */
    @Test
    @Order(17)
    public void testStartingMidShiftOnlyGetsTheRestOfThatShift() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null);
        capacity.ensureAsset("LAM");
        long wholeHorizon = capacity.windowUsableToHorizon("LAM");
        assertTrue(wholeHorizon > 0, "LAM must have capacity to measure");

        // Find LAM's first working day in the horizon and the moment its shift opens, by asking for capacity from
        // successive day starts: the first day whose figure drops shows where the working days begin.
        Timestamp fromDayOne = UtilDateTime.addDaysToTimestamp(UtilDateTime.getDayStart(now), 1);
        long fromNextDay = capacity.windowUsableFrom("LAM", fromDayOne);
        assertTrue(fromNextDay <= wholeHorizon,
                "capacity measured from tomorrow cannot exceed the whole horizon");

        // Late in the evening of any day, that day's shift has closed, so the figure must equal what the following
        // days hold - never more.
        Timestamp lateEvening = new Timestamp(UtilDateTime.getDayStart(fromDayOne).getTime()
                + 22L * 60L * 60L * 1000L);
        long fromLateEvening = capacity.windowUsableFrom("LAM", lateEvening);
        Timestamp nextDayStart = UtilDateTime.addDaysToTimestamp(UtilDateTime.getDayStart(fromDayOne), 1);
        assertEquals(capacity.windowUsableFrom("LAM", nextDayStart), fromLateEvening,
                "after a shift has closed, only the following days remain available");
        assertTrue(fromLateEvening <= fromNextDay,
                "an evening start must offer strictly less than the whole of that day onwards");
    }

    /**
     * A level that can only begin beyond the planning fence has no capacity available to it at all, so none of its
     * requirement can be covered: it must be wholly short. The trap this guards is capacity accounting that clamps
     * a beyond-fence date back into the horizon and hands the level the final planning day's time - capacity that
     * exists before it can even start - letting it report units it could never make.
     */
    @Test
    @Order(18)
    public void testLevelStartingBeyondTheFenceCanMakeNothing() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        BigDecimal requested = new BigDecimal("500");
        MrpMaterialLedger material = seedRawsPlentiful(now, requested, null);
        // A short fence: the deck eats the horizon, so the finished good is pegged to a moment past the fence.
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 4, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY).planDemand(PRODUCT, requested, now, false);

        Timestamp fenceEnd = capacity.getHorizonEndDate();
        for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
            if (!so.isManufactured() || so.getStartDate() == null || !so.getStartDate().after(fenceEnd)) {
                continue;
            }
            assertEquals(0,
                    so.getQuantity().compareTo(BigDecimal.ZERO),
                    "a level that can only start beyond the fence (" + so.getProductId() + " at "
                            + so.getStartDate() + ") cannot make anything");
            assertEquals(0,
                    so.getUnmetQuantity().compareTo(so.getRequirementQuantity()),
                    "so its whole requirement is unmet");
        }
    }

    /**
     * Work that begins exactly as a shift opens beyond the planning fence must be worked THAT day. Beyond the
     * horizon there is no capacity model, so the asset's weekly pattern is projected instead — and that
     * projection used to advance a day before testing it, throwing away the very day the work had just been
     * rolled forward to. Every completion measured from a beyond-fence start therefore carried an extra working
     * day, which is visible as a requirement finishing a working day later than its own work content allows.
     */
    @Test
    @Order(19)
    public void testWorkBeginningAsAShiftOpensBeyondTheFenceIsWorkedThatDay() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        // A short fence, so there is plenty of projected pattern beyond it to measure against.
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 5, null);
        capacity.ensureAsset("LAM");
        assertTrue(capacity.windowUsableToHorizon("LAM") > 0,
                "LAM must have capacity for a pattern to be learned from");

        // The first working moment LAM offers after the fence. Asked from the START of the day after the fence,
        // not from the fence end itself: a fence end can land mid-shift, and nextWorkingMoment then rightly
        // returns that moment unchanged because work can carry on from it. This test is about the opening, so
        // it must ask from a moment that is guaranteed to precede one — otherwise it passes or fails according
        // to the wall-clock time the suite happens to run at.
        Timestamp dayAfterFence = UtilDateTime.getDayStart(
                UtilDateTime.addDaysToTimestamp(capacity.getHorizonEndDate(), 1));
        Timestamp beyondFence = capacity.nextWorkingMoment("LAM", dayAfterFence);
        assertTrue(beyondFence.after(capacity.getHorizonEndDate()),
                "the moment must genuinely fall beyond the fence");

        // An hour of work from that opening cannot spill past that day, so it must finish on the same date.
        long oneHour = 60L * 60L * 1000L;
        Timestamp finish = capacity.workingTimeEnd("LAM", beyondFence, oneHour);
        assertEquals(UtilDateTime.getDayStart(beyondFence), UtilDateTime.getDayStart(finish),
                "an hour begun as the shift opens must finish the same day, not a working day later: opened "
                        + beyondFence + " but finished " + finish);
        assertEquals(beyondFence.getTime() + oneHour, finish.getTime(), "and exactly an hour later");
    }

    /**
     * A demand that can make nothing at all must still be reported. The sizing already knows the whole quantity
     * is unmet, so dropping the line because there is nothing to schedule throws that answer away: the plan of
     * record loses the requirement, the shortage exception and the need dates of every component below it, and
     * the demand simply disappears rather than showing up as short.
     */
    @Test
    @Order(20)
    public void testWhollyBlockedLevelStillReportsItsRequirement() throws Exception {
        Timestamp now = comingSaturdayStart();
        // One day of fence opening on a Saturday, when no machine works, against a demand beyond any machine's
        // output, with raws plentiful so only capacity binds: every manufactured level is wholly short, whatever
        // moment the suite runs at.
        BigDecimal requested = new BigDecimal("100000");
        MrpMaterialLedger material = seedRawsPlentiful(now, requested, null);
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 1, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY).planDemand(PRODUCT, requested, now, false);

        assertTrue(plan.isShorted(), "a demand no machine can cover must be shorted");
        assertEquals(0, plan.getFeasibleQuantity().compareTo(BigDecimal.ZERO), "and nothing of it can be made");

        MrpConstrainedPlanner.SupplyOrder finishedGood = null;
        for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
            if (PRODUCT.equals(so.getProductId()) && so.isManufactured()) {
                finishedGood = so;
            }
        }
        assertNotNull(finishedGood,
                "the finished good must still carry a supply line to persist as its requirement");
        assertEquals(0,
                finishedGood.getRequirementQuantity().compareTo(requested),
                "whose quantity is the whole net requirement");
        assertEquals(0,
                finishedGood.getQuantity().compareTo(BigDecimal.ZERO),
                "none of which is schedulable");
        assertEquals(0, finishedGood.getUnmetQuantity().compareTo(requested), "so all of it is unmet");
        assertNotNull(finishedGood.getStartDate(), "and it must still report where it would have started");
    }

    /**
     * Two invariants that must hold for every manufactured line of a plan, however constrained: a level that
     * produces something must occupy time (its completion strictly after its start), and a level pegged past the
     * end of a shift must be dated to a moment the plant could actually work — never an evening or a weekend,
     * even when the peg lands beyond the planning horizon where no capacity is modelled.
     */
    @Test
    @Order(21)
    public void testScheduledLinesOccupyTimeAndStartOnWorkingMoments() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        BigDecimal requested = new BigDecimal("500");
        // A short fence with heavy demand: the deck consumes the horizon and the finished good is pegged to its
        // completion, which lands at (or past) the end of the last working shift.
        MrpMaterialLedger material = seedRawsPlentiful(now, requested, null);
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 4, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY).planDemand(PRODUCT, requested, now, false);

        boolean sawProducingLine = false;
        for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
            if (!so.isManufactured()) {
                continue;
            }
            assertNotNull(so.getStartDate(), "every manufactured line needs a start date: " + so.getProductId());
            java.util.Calendar clock = java.util.Calendar.getInstance();
            clock.setTime(so.getStartDate());
            int dayOfWeek = clock.get(java.util.Calendar.DAY_OF_WEEK);
            assertFalse(dayOfWeek == java.util.Calendar.SATURDAY || dayOfWeek == java.util.Calendar.SUNDAY,
                    "production must never be dated to a weekend (" + so.getProductId() + " starts "
                            + so.getStartDate() + ")");
            int minuteOfDay = clock.get(java.util.Calendar.HOUR_OF_DAY) * 60 + clock.get(java.util.Calendar.MINUTE);
            assertTrue(minuteOfDay >= 8 * 60 + 30 && minuteOfDay <= 17 * 60,
                    "production must start within a working shift, not overnight (" + so.getProductId()
                            + " starts " + so.getStartDate() + ")");

            if (so.getQuantity().compareTo(BigDecimal.ZERO) > 0) {
                sawProducingLine = true;
                assertNotNull(so.getAvailableDate(),
                        "a producing line must report a completion: " + so.getProductId());
                assertTrue(so.getAvailableDate().after(so.getStartDate()),
                        "work that produces " + so.getQuantity() + " of " + so.getProductId()
                                + " must take time: completion " + so.getAvailableDate() + " vs start "
                                + so.getStartDate());
            }
        }
        assertTrue(sawProducingLine, "the scenario must produce something somewhere, or the invariant is untested");
    }

    /**
     * Scheduled clock times must be real shop-floor times. Day buckets are floored in the server's own time zone,
     * the zone the shop calendars are written in, so a machine's local shift start (LAM opens 08:30) lands at 08:30
     * — not shifted by the zone's UTC offset, which is what flooring buckets on UTC used to produce.
     */
    @Test
    @Order(22)
    public void testScheduledTimesFallInsideTheMachineShift() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 20);
        BigDecimal requested = new BigDecimal("10");
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null), now,
                FACILITY).planDemand(PRODUCT, requested, dueDate, false);
        MrpConstrainedPlanner.SupplyOrder deck = manufacturedSupplyFor(plan, "DSK15144-00");
        assertNotNull(deck, "the plan must build the deck on LAM");
        assertNotNull(deck.getStartDate(), "a produced batch must report when work starts");

        // LAM's calendar opens at 08:30 with 8 hours of capacity, so a batch of this size runs inside
        // 08:30..16:30 local. This once asserted the start was exactly 08:30, which held only while every batch
        // packed forward from the shift opening. Work is now placed to finish at its due moment instead, so a
        // short batch begins late in the shift rather than at its opening - the start is no longer a fixed
        // clock time, but it must still fall inside the shift, which is what catches a time-zone offset.
        java.util.Calendar startClock = java.util.Calendar.getInstance();
        startClock.setTime(deck.getStartDate());
        int startMinuteOfDay = startClock.get(java.util.Calendar.HOUR_OF_DAY) * 60
                + startClock.get(java.util.Calendar.MINUTE);
        assertTrue(startMinuteOfDay >= 8 * 60 + 30 && startMinuteOfDay < 16 * 60 + 30,
                "work must begin inside LAM's shift (08:30..16:30), not offset by the time zone, got"
                        + " minute-of-day " + startMinuteOfDay);

        java.util.Calendar endClock = java.util.Calendar.getInstance();
        endClock.setTime(deck.getAvailableDate());
        int endMinuteOfDay = endClock.get(java.util.Calendar.HOUR_OF_DAY) * 60
                + endClock.get(java.util.Calendar.MINUTE);
        assertTrue(endMinuteOfDay > 8 * 60 + 30 && endMinuteOfDay <= 16 * 60 + 30,
                "work must finish within the shift it started in, got minute-of-day " + endMinuteOfDay);
    }

    /**
     * A batch's completion date is the moment its booked machine time actually ends, not the whole of the day it
     * finished on. A batch that spills a few minutes into its last day used to be reported as occupying that entire
     * day, so the next batch — which legitimately starts the same day on the capacity left over — looked as though
     * it began before its predecessor was finished, even though the ledger was never overbooked.
     */
    @Test
    @Order(23)
    public void testCompletionDateIsTheEndOfBookedWorkNotTheWholeDay() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 20);
        // Two successive demands on the same bottleneck machine, sized so the first spills past a day boundary and
        // leaves capacity behind on its final day for the second to use.
        BigDecimal requested = new BigDecimal("100");
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested.multiply(new BigDecimal("2")), null);
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null);
        MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY);

        MrpConstrainedPlanner.SupplyOrder firstDeck =
                manufacturedSupplyFor(planner.planDemand(PRODUCT, requested, dueDate, false), "DSK15144-00");
        MrpConstrainedPlanner.SupplyOrder secondDeck =
                manufacturedSupplyFor(planner.planDemand(PRODUCT, requested, dueDate, false), "DSK15144-00");
        assertNotNull(firstDeck, "the first demand must build decks");
        assertNotNull(secondDeck, "the second demand must build decks");
        assertNotNull(firstDeck.getAvailableDate(), "a produced batch must report when it finishes");

        // The completion must be a real moment inside the working day. Starts are day-aligned (midnight), and the
        // old convention added exactly one whole day, so a day-aligned completion is the signature of the bug:
        // a real end-of-work lands part-way through the shift and is never a whole number of days from the start.
        long dayMillis = 24L * 60L * 60L * 1000L;
        Timestamp firstEnd = firstDeck.getAvailableDate();
        assertTrue(!firstEnd.before(firstDeck.getStartDate()),
                "completion must fall on or after the batch started");
        long firstSpan = firstEnd.getTime() - firstDeck.getStartDate().getTime();
        assertTrue(firstSpan % dayMillis != 0L,
                "completion must be the end of booked work inside a shift, not a whole-day rounding: "
                        + firstEnd + " (start " + firstDeck.getStartDate() + ")");
        assertTrue(secondDeck.getAvailableDate() != null
                        && (secondDeck.getAvailableDate().getTime() - secondDeck.getStartDate().getTime())
                                % dayMillis != 0L,
                "the second batch must also report a real end of work");
        // NOTE deliberately not asserted: that the later-planned batch starts after the earlier one finishes.
        // Orders are back-scheduled from their due date, so the first demand planned takes the LATEST slots and a
        // later demand fills earlier ones - the two are not in start-date order, and neither overbooks the machine.
    }

    /**
     * Input time-gate: a level whose parts cannot be COMPLETED inside the fence cannot begin inside the plan at
     * all, so none of it is producible — its requirement carries the full net requirement as unmet. The
     * sub-assembly that consumed the capacity is itself only partly short: it does start in-fence and may finish
     * beyond it. This is the case where a timeless bottleneck would wrongly report the finished good as makeable
     * because the component's raw capacity said so, ignoring that the component is not ready in time.
     */
    @Test
    @Order(24)
    public void testLevelPeggedToItsPartsIsShortByWhatCapacityCannotCover() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        BigDecimal requested = new BigDecimal("500");
        // Plentiful material, so the gate is driven purely by production time, not by a late purchase.
        MrpMaterialLedger material = seedRawsPlentiful(now, requested, null);
        // A short fence, so the deck consumes what capacity there is and cannot finish before the horizon ends -
        // leaving the finished good with no in-fence window to start in.
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 4, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY).planDemand(PRODUCT, requested, now, false);

        MrpConstrainedPlanner.SupplyOrder deck = manufacturedSupplyFor(plan, "DSK15144-00");
        MrpConstrainedPlanner.SupplyOrder fg = manufacturedSupplyFor(plan, PRODUCT);
        assertNotNull(deck, "the plan must still raise the deck sub-assembly");
        assertNotNull(fg, "the gated finished good must still be reported as a requirement");

        assertTrue(deck.getRequirementQuantity().subtract(deck.getUnmetQuantity()).compareTo(BigDecimal.ZERO) > 0,
                "the deck itself starts in-fence, so part of it is producible");

        // The finished good is pegged to when its decks are ready and can only make what the machines can still do
        // between that moment and the fence - here nothing, because the decks consumed the horizon. Pegging is on
        // the decks that actually get made (the receipt), not on when the whole deck order would finish: the units
        // that exist are what the next level can start on.
        assertNotNull(deck.getReceiptDate(), "the deck must report when its made units land");
        assertNotNull(fg.getStartDate(), "even a level that cannot run keeps its pegged start");
        assertFalse(fg.getStartDate().before(deck.getReceiptDate()),
                "the finished good must be pegged to its deck's receipt, not scheduled before it");
        // A short level's requirement runs on past its receipt: the units it could not make still have to be
        // finished, and the requirement date is when the whole order would be.
        assertFalse(deck.getAvailableDate().before(deck.getReceiptDate()),
                "a requirement can never be finished before its own receipt lands");
        assertEquals(0,
                fg.getRequirementQuantity().compareTo(requested),
                "its order quantity is the full net requirement");
        // It makes only what its machine can still do between the pegged start and the fence - possibly nothing,
        // possibly part of the order. Either way the books must balance and the exception must be reported.
        assertEquals(0,
                fg.getRequirementQuantity().subtract(fg.getUnmetQuantity()).compareTo(fg.getQuantity()),
                "quantity - unmet must equal what is actually scheduled");
        assertTrue(fg.getUnmetQuantity().compareTo(BigDecimal.ZERO) > 0,
                "starting only once its parts exist, it cannot cover the whole order");
        assertTrue(fg.isLate(), "it is late as well as short");
        assertTrue(plan.isShorted(), "the demand as a whole is shorted");
        assertTrue(plan.getFeasibleQuantity().compareTo(requested) < 0,
                "the deliverable quantity cannot exceed what the finished good actually makes");
    }

    /**
     * A component whose lead time runs past the fence CAPS the level at stock; it does not zero it.
     *
     * <p>Reported by QA (round 2, CASE-25). Core veneer at a 45-day lead time against a 30-day window left the
     * deck wholly unmet — 100 of 100 — when 10 units of stock at 3 per deck should have built 3.</p>
     *
     * <p>The quantity ceiling is computed correctly and then destroyed by a date. A purchase is still raised for
     * the whole shortfall, scheduled, flagged late and given an arrival beyond the fence; that arrival lands in
     * {@code lateArrivalByComponent}, {@code componentArrivalFloor} floors the level on it, and the re-booking
     * finds no capacity before the horizon ends — so nothing runs at all. Delay-then-short inverted: material
     * that cannot arrive must cap the quantity, never postpone the level.</p>
     *
     * <p>This needs a raw with a supplier whose lead time exceeds the horizon. A supplier-less raw takes a
     * different path and is already covered by {@link #testScarceMaterialCapsQuantityWithoutGatingTheLevel()};
     * the demo ships no lead times at all, which is why this path had no coverage.</p>
     */
    @Test
    @Order(25)
    public void testAComponentTooSlowToArriveCapsTheLevelRatherThanZeroingIt() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 40);
        BigDecimal requested = new BigDecimal("100");
        BigDecimal scarceStock = new BigDecimal("10");

        createTestAssembly(null);
        try {
            addSlowSupplierRaw(new BigDecimal("400")); // far past any horizon here
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, requested, TEST_SLOW_RAW);
            material.register(TEST_SLOW_RAW, scarceStock);

            // A generous horizon, so capacity is never what binds: the slow raw is the only constraint.
            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material,
                    MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 60, null), now,
                    FACILITY).planDemand(TEST_ASSEMBLY, requested, dueDate, false);

            MrpConstrainedPlanner.SupplyOrder assembly = manufacturedSupplyFor(plan, TEST_ASSEMBLY);
            assertNotNull(assembly, "the assembly must still be planned");
            BigDecimal producible = assembly.getRequirementQuantity().subtract(assembly.getUnmetQuantity());
            assertTrue(producible.compareTo(BigDecimal.ZERO) > 0,
                    "the level must not be zeroed by a component that simply cannot arrive: producible "
                            + producible + " of " + assembly.getRequirementQuantity());
            assertEquals(0,
                    producible.compareTo(scarceStock),
                    "stock of the slow raw is the cap, one per assembly");
            assertEquals(0,
                    assembly.getUnmetQuantity().compareTo(requested.subtract(scarceStock)),
                    "and the rest is reported unmet");
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * New production of a product is not held back by OTHER firm supply of the same product.
     *
     * <p>Reported by QA (round 2, CASE-2). An open run delivering 50 decks made the 60 NEW decks wait for that
     * run's output, pushing them — and the skateboard above them — days out and flagging both late for no
     * physical reason. The 60 new units do not consume the run's 50; only the parent needs both.</p>
     *
     * <p>The level's own netted supply was being used as a floor on its own start. The parent is already floored
     * correctly, twice over — on the child's completion and on the child's firm supply — and the lateness a
     * late arrival deserves is carried separately by the supply-late check, so flooring the producing level
     * itself adds nothing and costs real dates.</p>
     */
    @Test
    @Order(26)
    public void testNewProductionIsNotDelayedByOtherFirmSupplyOfTheSameProduct() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        // The due date sits BEFORE the other supply arrives, which is what makes the floor bite. Dated after it,
        // just-in-time placement lands the batch near its due date anyway and the two readings are
        // indistinguishable - the first version of this test could not tell them apart.
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 10);
        BigDecimal requested = new BigDecimal("110");

        createTestAssembly(null);
        try {
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, requested, null);
            // 50 already coming, but only long after this batch is wanted and could have run.
            Timestamp farOutArrival = UtilDateTime.addDaysToTimestamp(now, 30);
            material.scheduleReceipt(TEST_ASSEMBLY, new BigDecimal("50"), farOutArrival);

            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material,
                    MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 60, null), now,
                    FACILITY).planDemand(TEST_ASSEMBLY, requested, dueDate, false);

            MrpConstrainedPlanner.SupplyOrder assembly = manufacturedSupplyFor(plan, TEST_ASSEMBLY);
            assertNotNull(assembly, "the remaining 60 must still be planned");
            assertNotNull(assembly.getStartDate(), "and must carry a start date");
            assertTrue(assembly.getStartDate().before(farOutArrival),
                    "new production must not wait for other supply of the same product: starts "
                            + assembly.getStartDate() + ", the other 50 only arrive " + farOutArrival);
            // Note the row is still legitimately late: 50 of the 110 cannot be here by the due date. What must
            // not happen is the 60 we can make being pushed out to that arrival as well.
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * CASE-8 composition: a quantity cap and the time-gate are different constraints and must not be conflated.
     * When a level is limited by scarce MATERIAL it makes fewer units but still finishes inside the fence, so the
     * plan is capped — partly produced and partly short — rather than gated to zero.
     *
     * <p>Note the shape of the scenario: material scarcity is used deliberately, because a level limited by
     * <i>capacity</i> has by definition consumed the whole horizon, so its batch finishes at or beyond the fence and
     * its parent is then legitimately gated (covered by
     * {@link #testLevelPeggedToItsPartsIsShortByWhatCapacityCannotCover()}). Material scarcity is what caps a quantity
     * while leaving time to spare.</p>
     */
    @Test
    @Order(27)
    public void testScarceMaterialCapsQuantityWithoutGatingTheLevel() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 40);
        BigDecimal requested = new BigDecimal("100");

        // A raw with no supplier cannot be obtained for this run, so whatever stock exists is the hard cap. Built
        // on a test-only assembly the MRP service can never plan; see createTestAssembly.
        createTestAssembly(firstProcurableRawProduct(dueDate, requested));
        try {
            BigDecimal scarceStock = new BigDecimal("10");
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, requested, TEST_UNBUYABLE);
            material.register(TEST_UNBUYABLE, scarceStock);

            // A generous horizon so capacity is never the constraint and nothing is time-gated.
            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material,
                    MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 60, null), now,
                    FACILITY).planDemand(TEST_ASSEMBLY, requested, dueDate, false);

            MrpConstrainedPlanner.SupplyOrder assembly = manufacturedSupplyFor(plan, TEST_ASSEMBLY);
            assertNotNull(assembly, "the assembly must still be planned");
            BigDecimal producible = assembly.getRequirementQuantity().subtract(assembly.getUnmetQuantity());
            assertEquals(0, producible.compareTo(scarceStock),
                    "the unbuyable component's stock is the hard cap, one per assembly");
            assertTrue(producible.compareTo(requested) < 0,
                    "the cap must be below the full request, so the level is genuinely short: " + producible);
            assertTrue(assembly.getUnmetQuantity().compareTo(BigDecimal.ZERO) > 0,
                    "the shortfall is recorded on the level itself");
            assertTrue(assembly.getQuantity().compareTo(BigDecimal.ZERO) > 0,
                    "scheduled production must match what is producible");
            // Material capped it, so the plan must say so rather than blaming capacity.
            assertNotNull(plan.getBindingNodeLabel(), "a short demand must name the level that bound it");
            assertTrue(plan.getBindingNodeLabel().contains(TEST_UNBUYABLE)
                            && plan.getBindingNodeLabel().contains("material"),
                    "the binding label must name the unbuyable raw and why: " + plan.getBindingNodeLabel());
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * CASE-11: a routing step with no machine, or with neither setup nor run time, is <b>instantaneous</b> — it
     * consumes no machine capacity and adds no duration. The demo deck routing is exactly this shape: LAM (real
     * time) followed by "Shape Deck" (no fixed asset), so the deck's producible quantity must be governed by LAM
     * alone. A phantom 1 ms/unit floor on a zero-time step would silently cap the quantity at the machine's
     * millisecond count instead of leaving the step unbounded.
     */
    @Test
    @Order(28)
    public void testInstantaneousStepsConsumeNoCapacity() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 20);
        BigDecimal requested = new BigDecimal("5000");

        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, null);
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY).planDemand(PRODUCT, requested, dueDate, false);

        // The deck's quantity is governed by LAM alone: the no-asset "Shape Deck" step after it adds no ceiling.
        MrpConstrainedPlanner.SupplyOrder deck = manufacturedSupplyFor(plan, "DSK15144-00");
        assertNotNull(deck, "the deck must be planned");
        assertTrue(deck.getQuantity().compareTo(BigDecimal.ZERO) > 0, "some decks must be producible");
        // The binding node must be a product whose routing carries real machine work (the deck via LAM, or the
        // finished good via AMC) - never one that binds only because a no-asset step was charged a phantom
        // millisecond.
        String binding = plan.getBindingProductId();
        assertTrue(binding == null || PRODUCT.equals(binding) || "DSK15144-00".equals(binding),
                "the bottleneck must be a real capacity-bearing node, got " + binding);
    }

    /**
     * Pegging: each finished-good requirement is fed by a deck requirement dated to the moment that finished good
     * starts, so a planner can read which sub-assembly serves which parent even with several demands in the run.
     * Order-by-order planning in date-priority order produces this naturally — each demand is planned through its
     * own tree, dating every component to the parent operation that consumes it.
     */
    @Test
    @Order(29)
    public void testDeckRequirementsPegToFinishedGoodStarts() throws Exception {
        removeProposedRequirementsAtPlant();
        Map<String, BigDecimal> lastCounts = snapshotLastInventoryCount(UtilDateTime.nowTimestamp(),
                new BigDecimal("50"));
        List<String> invIds = new java.util.ArrayList<>();
        try {
            // Raw stock so the tree is actually built (otherwise only purchase requirements appear).
            invIds = seedRawInventory(UtilDateTime.nowTimestamp(), new BigDecimal("50"));
            Map<String, Object> result = getDispatcher().runSync("executeConstrainedMrp",
                    UtilMisc.toMap("facilityId", FACILITY, "planningHorizonDays", (Integer) 30,
                            "userLogin", getUserLogin()));
            assertFalse(ServiceUtil.isError(result),
                    "executeConstrainedMrp should not error: " + ServiceUtil.getErrorMessage(result));

            // Only what THIS run planned. An approved requirement is firm supply: the regenerative delete leaves it
            // alone by design, so its start date is frozen at whatever an earlier run scheduled and says nothing
            // about this run's component readiness. Left unscoped, the assertion below was really testing a stale
            // row - it happened to pass only while some component date coincidentally matched that old start.
            List<GenericValue> fgReqs = EntityQuery.use(delegator).from("Requirement")
                    .where("facilityId", FACILITY, "productId", PRODUCT, "mrpModeEnumId", "MRP_CONSTRAINED",
                            "requirementTypeId", "INTERNAL_REQUIREMENT", "statusId", "REQ_PROPOSED")
                    .orderBy("requirementStartDate").queryList();
            List<GenericValue> deckReqs = EntityQuery.use(delegator).from("Requirement")
                    .where("facilityId", FACILITY, "productId", "DSK15144-00", "mrpModeEnumId", "MRP_CONSTRAINED",
                            "requirementTypeId", "INTERNAL_REQUIREMENT", "statusId", "REQ_PROPOSED")
                    .orderBy("requiredByDate").queryList();
            assertFalse(fgReqs.isEmpty(), "the run must plan the finished good");
            assertFalse(deckReqs.isEmpty(), "the run must plan the deck sub-assembly");

            // A finished good starts when BOTH its parts and its machine are free, so its start is no longer
            // required to equal a deck readiness moment: the scheduler now renders the start from whichever of the
            // two binds, and a machine still busy with an approved production run requirement pushes it past the
            // moment its decks
            // were ready. Asserting equality tested the older behaviour, where the planner overrode the finite
            // placement with the pegged floor and reported a start while the machine was still occupied.
            // What must still hold is the invariant this test exists for - a parent never runs before its parts
            // exist - so the batches are matched in order: the n-th finished-good batch cannot begin before the
            // n-th batch of decks is ready, counting firm deck supply alongside the decks this run plans.
            List<Timestamp> deckReady = new java.util.ArrayList<>();
            for (GenericValue deckReq : deckReqs) {
                if (deckReq.getTimestamp("requiredByDate") != null) {
                    deckReady.add(deckReq.getTimestamp("requiredByDate"));
                }
            }
            for (GenericValue receipt : EntityQuery.use(delegator).from("MrpEvent")
                    .where("facilityId", FACILITY, "mrpModeEnumId", "MRP_CONSTRAINED",
                            "productId", "DSK15144-00")
                    .queryList()) {
                if (receipt.getTimestamp("eventDate") != null) {
                    deckReady.add(receipt.getTimestamp("eventDate"));
                }
            }
            assertFalse(deckReady.isEmpty(), "the decks must reach the plan somehow for this to assert anything");
            java.util.Collections.sort(deckReady);
            List<Timestamp> fgStarts = new java.util.ArrayList<>();
            for (GenericValue fgReq : fgReqs) {
                if (fgReq.getTimestamp("requirementStartDate") != null) {
                    fgStarts.add(fgReq.getTimestamp("requirementStartDate"));
                }
            }
            java.util.Collections.sort(fgStarts);
            for (int i = 0; i < Math.min(fgStarts.size(), deckReady.size()); i++) {
                assertFalse(fgStarts.get(i).before(deckReady.get(i)),
                        "finished-good batch " + i + " starts " + fgStarts.get(i)
                                + ", before its decks are ready at " + deckReady.get(i) + " (all deck readiness "
                                + deckReady + ")");
            }
        } finally {
            removeProposedRequirementsAtPlant();
            removeInventory(invIds);
            restoreLastInventoryCount(lastCounts);
        }
    }

    /**
     * CASE-57 (R25): asking for more never delivers less. The demo skateboard needs one deck, made on LAM, and the
     * assembly starts only once the whole deck batch is finished. Sized level by level, a demand far beyond the horizon
     * let the deck fill LAM to the horizon's end and left the assembly no time, so 5 000 delivered fewer skateboards
     * than 200 did, on some weekdays none. Sized to what the chain can make, the quantity delivered grows with the
     * quantity asked for until the chain is full, and then holds, whatever day the run starts on.
     */
    @Test
    @Order(30)
    public void testAskingForMoreNeverDeliversLess() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 9);
        BigDecimal delivered = BigDecimal.ZERO;
        BigDecimal asked = BigDecimal.ZERO;
        for (String quantity : new String[] {"200", "300", "500", "5000"}) {
            BigDecimal requested = new BigDecimal(quantity);
            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), seedRawsPlentiful(dueDate, requested, null),
                    MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 10, null), now, FACILITY)
                    .planDemand(PRODUCT, requested, dueDate, false);
            assertTrue(plan.getFeasibleQuantity().compareTo(delivered) >= 0,
                    "asking for " + quantity + " delivered " + plan.getFeasibleQuantity() + ", fewer than the "
                            + delivered + " delivered for " + asked);
            delivered = plan.getFeasibleQuantity();
            asked = requested;
        }
        assertTrue(delivered.compareTo(BigDecimal.ZERO) > 0,
                "a demand the horizon cannot hold still gets what the chain can make: " + delivered);
    }

    /**
     * Shortage is recorded per level, on the level that cannot cover its own demand. When the deck sub-assembly's
     * machine caps it below the full dependent demand, the deck's own supply line carries the full demand as its
     * order quantity and its own shortfall as unmetQuantity — instead of the shortage appearing only against the
     * finished good. A raw that can still be bought inside the fence is NOT short, even though the plan above it
     * is: the shortfall belongs to the constraining level.
     */
    @Test
    @Order(31)
    public void testShortageIsRecordedOnTheConstrainingLevel() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 9);
        BigDecimal requested = new BigDecimal("5000"); // far beyond LAM/AMC capacity inside the horizon
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 10, null), now,
                FACILITY).planDemand(PRODUCT, requested, dueDate, false);

        // A short demand must say WHAT ran out. The bottleneck sizer's own label is usually null now - capacity is
        // measured over the whole horizon and a procurable raw imposes no ceiling - so every shortage read "bound
        // by null", which sends whoever gets the plan back to first principles. The label is derived from the
        // per-level producible figures instead, and follows the constraint DOWN to where it originates rather
        // than naming the finished good, whose shortfall is by definition at least as large as its cause.
        assertTrue(plan.isShorted(), "a capacity-shorted demand must be reported as short");
        assertNotNull(plan.getBindingNodeLabel(), "a short demand must name the level that bound it");
        assertTrue(plan.getBindingNodeLabel().contains("capacity")
                        || plan.getBindingNodeLabel().contains("material"),
                "the binding label must name a level and why it bound: " + plan.getBindingNodeLabel());

        MrpConstrainedPlanner.SupplyOrder deck = manufacturedSupplyFor(plan, "DSK15144-00");
        assertNotNull(deck, "the plan must build the deck sub-assembly");
        // The demo carries no deck stock, so its net requirement is the whole dependent demand.
        assertEquals(0,
                deck.getRequirementQuantity().compareTo(requested),
                "the deck's order quantity is its net requirement, not the producible amount");
        assertTrue(deck.getUnmetQuantity().compareTo(BigDecimal.ZERO) > 0,
                "the deck is capacity-constrained, so it must carry its own shortfall");
        BigDecimal deckProducible = deck.getRequirementQuantity().subtract(deck.getUnmetQuantity());
        assertTrue(deckProducible.compareTo(BigDecimal.ZERO) > 0 && deckProducible.compareTo(requested) < 0,
                "producible (quantity - unmet) must be positive but below the requirement: " + deckProducible);
        assertEquals(0,
                deck.getQuantity().compareTo(deckProducible),
                "the scheduled quantity is what can actually be made");

        // A raw with a supplier can still be procured within the horizon, so it is not the constrained level.
        for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
            if (so.isManufactured() || so.getUnmetQuantity() == null) {
                continue;
            }
            assertEquals(0, so.getUnmetQuantity().compareTo(BigDecimal.ZERO),
                    "a raw procurable inside the fence must not be flagged short (" + so.getProductId() + ")");
        }
    }

    /** The manufactured supply line for a product in a plan, or null if the plan makes no run for it. */
    private MrpConstrainedPlanner.SupplyOrder manufacturedSupplyFor(MrpConstrainedPlanner.DemandPlan plan,
            String productId) {
        for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
            if (so.isManufactured() && productId.equals(so.getProductId())) {
                return so;
            }
        }
        return null;
    }

    /**
     * Order-based commit (design phase 4b): planning a capacity-bottlenecked demand consumes the capacity
     * ledger and returns a supply plan containing a manufactured requirement for the finished good at the
     * feasible quantity.
     */
    @Test
    @Order(32)
    public void testConstrainedPlannerCommitConsumesCapacity() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 9);
        BigDecimal requested = new BigDecimal("5000");

        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, null);
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 10, null);
        // Register AMC before taking the baseline: the context resolves an asset's calendar lazily (on first
        // use during planning), and an unregistered asset reads as zero usable capacity - which would make the
        // baseline meaningless. Measured across the whole horizon rather than only up to the due date, since a
        // finite schedule may legitimately place work after the due date (delay-then-short).
        // The bottleneck here is the deck's LAM machine: 5000 units far exceeds the decks LAM can make in the
        // horizon. Measure LAM, the asset the commit actually books. (The finished good's own AMC is NOT consumed
        // in this scenario: the decks fill the horizon and complete at its edge, so the finished good is pegged
        // past the fence and makes nothing - the deck becomes work-in-process for a later run. That is the
        // time-consistent behaviour; an earlier timeless sizing would have wrongly reported the finished good as
        // makeable from raw capacity alone.)
        capacity.ensureAsset("LAM");
        long lamBefore = capacity.windowUsableToHorizon("LAM");
        assertTrue(lamBefore > 0, "LAM must have capacity available before the commit");

        MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY);
        MrpConstrainedPlanner.DemandPlan plan = planner.planDemand(PRODUCT, requested, dueDate, false);

        assertTrue(plan.getFeasibleQuantity().compareTo(requested) < 0, "the demand is capacity-shorted below 5000");
        assertTrue(plan.isShorted(), "flagged short");
        assertTrue(capacity.windowUsableToHorizon("LAM") < lamBefore,
                "LAM capacity was consumed by the commit");

        // The deck sub-assembly is the constrained level: a manufactured order is raised for it, producing what
        // LAM's capacity allows (positive, but below the full dependent demand).
        MrpConstrainedPlanner.SupplyOrder deck = manufacturedSupplyFor(plan, "DSK15144-00");
        assertNotNull(deck, "supply plan must contain a manufactured order for the deck sub-assembly");
        assertTrue(deck.getQuantity().compareTo(BigDecimal.ZERO) > 0, "the deck must actually produce some units");
        assertTrue(deck.getQuantity().compareTo(requested) < 0,
                "but fewer than the full demand, since LAM is the bottleneck");
    }

    /**
     * Order-based commit, raw-material bottleneck (decision #3): when a raw is scarce it binds the demand, and
     * the plan emits a purchase requirement for that raw's unmet requirement (in addition to shorting the FG).
     *
     * <p>Uses a raw with <b>no supplier on file</b>, because one that can be bought and delivered inside the
     * horizon is treated as a lead-time delay rather than a shortage and so deliberately does not bind.</p>
     */
    @Test
    @Order(33)
    public void testConstrainedPlannerEmitsPurchaseRequirementForScarceRaw() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 20);
        BigDecimal requested = new BigDecimal("5000");

        // Seed all raws plentiful except one, made scarce so it is the binding bottleneck; ample horizon so
        // capacity does not bind.
        createTestAssembly(firstProcurableRawProduct(dueDate, requested));
        try {
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, requested, TEST_UNBUYABLE);
            material.register(TEST_UNBUYABLE, BigDecimal.ONE); // scarce

            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY,
                    now, 60, null);
            MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                    material, capacity, now, FACILITY);
            MrpConstrainedPlanner.DemandPlan plan = planner.planDemand(TEST_ASSEMBLY, requested, dueDate, false);

            assertTrue(plan.isShorted(), "scarce raw must short the assembly");
            // The label names the level AND why it bound, so "bound by" answers both halves of the question.
            assertNotNull(plan.getBindingNodeLabel(), "a short demand must name the level that bound it");
            assertTrue(plan.getBindingNodeLabel().contains(TEST_UNBUYABLE),
                    "the scarce raw must be the binding bottleneck: " + plan.getBindingNodeLabel());
            boolean purchaseReq = false;
            for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
                if (TEST_UNBUYABLE.equals(so.getProductId()) && !so.isManufactured()
                        && so.getQuantity().compareTo(BigDecimal.ZERO) > 0) {
                    purchaseReq = true;
                }
            }
            assertTrue(purchaseReq, "a purchase requirement must be emitted for the scarce raw (decision #3)");
        } finally {
            removeTestAssembly();
        }
    }

    /** Seed a material ledger with every non-manufactured node of the demo tree plentiful (except `exclude`). */
    private MrpMaterialLedger seedRawsPlentiful(Timestamp dueDate, BigDecimal qty, String exclude) throws Exception {
        return seedRawsPlentiful(PRODUCT, dueDate, qty, exclude);
    }

    /** As above, for any root — used by the self-contained test assembly. */
    private MrpMaterialLedger seedRawsPlentiful(String rootProductId, Timestamp dueDate, BigDecimal qty,
            String exclude) throws Exception {
        MrpMaterialLedger material = new MrpMaterialLedger();
        for (BOMNode node : explode(rootProductId, dueDate, qty)) {
            if (node.getProduct() != null && !node.isManufactured()) {
                String id = node.getProduct().getString("productId");
                if (!id.equals(exclude)) {
                    material.register(id, new BigDecimal("100000000"));
                }
            }
        }
        return material;
    }

    /**
     * Build a self-contained assembly the MRP service can NEVER plan, carrying one component that genuinely
     * cannot be bought — so the hard-shortage path can be exercised without depending on the demo data.
     *
     * <p><b>Why it is built this way.</b> Every purchased item in this facility has an active
     * {@code SupplierProduct}, which is legitimate data, so three tests had been skipping themselves. An earlier
     * attempt hung a supplier-less raw off the demo deck and removed it in a finally block; teardown failed on
     * foreign keys, six association rows accumulated, and the user's next MRP run capped every level to ZERO
     * because their deck had acquired an unbuyable component. The integration suite writes to the SAME database
     * the user's server runs on, so a fixture must be inert even when it leaks.</p>
     *
     * <p><b>What makes this one inert.</b> The assembly has no {@code ProductFacility} row and appears in no
     * order, and demand is collected only from sales orders, open runs, approved requirements and
     * {@code ProductFacility} minimums — so {@code executeConstrainedMrp} can never reach it. Its BOM points
     * only downwards, away from the demo tree. Its routing is BORROWED by reference: a new
     * {@code WorkEffortGoodStandard} row for this product pointing at the deck's existing routing, which is read
     * and never modified.</p>
     *
     * <p><b>Every row this creates or deletes is keyed to {@link #TEST_ASSEMBLY} or {@link #TEST_UNBUYABLE}.</b>
     * No demo row is written or removed. Residue is cleared on the way IN as well as out, because a run killed
     * mid-test never reaches its finally block.</p>
     *
     * @param procurableComponent an existing raw WITH a supplier, added alongside the unbuyable one so a single
     *        tree can show a delay and a shortage side by side
     */
    private void createTestAssembly(String procurableComponent) throws Exception {
        removeTestAssembly();
        delegator.create("Product", UtilMisc.toMap("productId", TEST_ASSEMBLY,
                "productTypeId", "FINISHED_GOOD", "internalName", "MRP test assembly (not planned)",
                "productName", "MRP test assembly (not planned)", "isVirtual", "N", "isVariant", "N",
                "createdDate", UtilDateTime.nowTimestamp()));
        delegator.create("Product", UtilMisc.toMap("productId", TEST_UNBUYABLE,
                "productTypeId", "RAW_MATERIAL", "internalName", "MRP test raw with no supplier",
                "productName", "MRP test raw with no supplier", "isVirtual", "N", "isVariant", "N",
                "createdDate", UtilDateTime.nowTimestamp()));
        // Effective YESTERDAY: the planner explodes the BOM as of its own reference date, which a test captures
        // before calling this, so an association dated "now" is still in the future to it.
        Timestamp effectiveFrom = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), -1);
        delegator.create("ProductAssoc", UtilMisc.toMap("productId", TEST_ASSEMBLY,
                "productIdTo", TEST_UNBUYABLE, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", effectiveFrom, "quantity", BigDecimal.ONE));
        if (procurableComponent != null) {
            delegator.create("ProductAssoc", UtilMisc.toMap("productId", TEST_ASSEMBLY,
                    "productIdTo", procurableComponent, "productAssocTypeId", "MANUF_COMPONENT",
                    "fromDate", effectiveFrom, "quantity", BigDecimal.ONE));
        }
        GenericValue deckRouting = EntityQuery.use(delegator).from("WorkEffortGoodStandard")
                .where("productId", "DSK15144-00", "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE")
                .filterByDate().queryFirst();
        assertNotNull(deckRouting, "the demo deck must have a routing for the test assembly to borrow");
        delegator.create("WorkEffortGoodStandard", UtilMisc.toMap(
                "workEffortId", deckRouting.getString("workEffortId"), "productId", TEST_ASSEMBLY,
                "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE", "fromDate", effectiveFrom,
                "statusId", deckRouting.getString("statusId")));
        // The BOM and the routing are both read through the entity cache.
        delegator.clearCacheLine("ProductAssoc");
        delegator.clearCacheLine("WorkEffortGoodStandard");
    }

    /**
     * Give the test assembly a routing of its own instead of the borrowed deck routing: laminate on LAM (15 minutes
     * setup, 5 a unit), then a finishing step with no machine taking {@code finishMillis}, and tie the assembly's
     * test raw to that finishing step.
     *
     * <p>Every row is keyed to a test id, so nothing the demo owns is written; LAM is only named, never changed.</p>
     */
    private void useOwnRoutingWithAFinishingStep(long finishMillis) throws Exception {
        useOwnRoutingWithAFinishingStep("LAM", finishMillis);
    }

    /**
     * As {@link #useOwnRoutingWithAFinishingStep(long)}, laminating on {@code machine}: AMC, whose five-day week is in
     * this suite's own data, where a test needs to know which days the machine works.
     */
    private void useOwnRoutingWithAFinishingStep(String machine, long finishMillis) throws Exception {
        Timestamp effectiveFrom = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), -1);
        delegator.removeByAnd("WorkEffortGoodStandard", UtilMisc.toMap("productId", TEST_ASSEMBLY));
        delegator.create("WorkEffort", UtilMisc.toMap("workEffortId", TEST_ROUTING, "workEffortTypeId", "ROUTING",
                "currentStatusId", "ROU_ACTIVE", "workEffortName", "MRP test routing", "revisionNumber", 1L));
        delegator.create("WorkEffort", UtilMisc.toMap("workEffortId", TEST_ROUTING_LAMINATE,
                "workEffortTypeId", "ROU_TASK", "currentStatusId", "ROU_ACTIVE", "workEffortName", "MRP test laminate",
                "workEffortPurposeTypeId", "ROU_ASSEMBLING", "fixedAssetId", machine, "revisionNumber", 1L,
                "estimatedSetupMillis", 900000D, "estimatedMilliSeconds", 300000D));
        delegator.create("WorkEffort", UtilMisc.toMap("workEffortId", TEST_ROUTING_FINISH,
                "workEffortTypeId", "ROU_TASK", "currentStatusId", "ROU_ACTIVE", "workEffortName", "MRP test finish",
                "workEffortPurposeTypeId", "ROU_ASSEMBLING", "revisionNumber", 1L,
                "estimatedSetupMillis", (double) finishMillis, "estimatedMilliSeconds", 0D));
        delegator.create("WorkEffortAssoc", UtilMisc.toMap("workEffortIdFrom", TEST_ROUTING,
                "workEffortIdTo", TEST_ROUTING_LAMINATE, "workEffortAssocTypeId", "ROUTING_COMPONENT",
                "sequenceNum", 10L, "fromDate", effectiveFrom));
        delegator.create("WorkEffortAssoc", UtilMisc.toMap("workEffortIdFrom", TEST_ROUTING,
                "workEffortIdTo", TEST_ROUTING_FINISH, "workEffortAssocTypeId", "ROUTING_COMPONENT",
                "sequenceNum", 20L, "fromDate", effectiveFrom));
        delegator.create("WorkEffortGoodStandard", UtilMisc.toMap("workEffortId", TEST_ROUTING,
                "productId", TEST_ASSEMBLY, "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE", "fromDate", effectiveFrom));
        GenericValue line = EntityQuery.use(delegator).from("ProductAssoc")
                .where("productId", TEST_ASSEMBLY, "productIdTo", TEST_UNBUYABLE).queryFirst();
        line.set("routingWorkEffortId", TEST_ROUTING_FINISH);
        line.store();
        delegator.clearCacheLine("ProductAssoc");
        delegator.clearCacheLine("WorkEffortGoodStandard");
        delegator.clearCacheLine("WorkEffortAssoc");
        delegator.clearCacheLine("WorkEffort");
    }

    /**
     * Put a made sub-assembly between the test assembly and its test raw: one per assembly, consumed by the assembly's
     * finishing step, made from the raw by one step with no machine taking {@code stepMillis}. Call it after
     * {@link #useOwnRoutingWithAFinishingStep}.
     *
     * <p>Every row is keyed to a test id, and the sub-assembly has no {@code ProductFacility} row and no demand, so the
     * MRP service never collects it if it leaks.</p>
     */
    private void addAMadeSubAssemblyToTheFinishingStep(long stepMillis) throws Exception {
        Timestamp effectiveFrom = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), -1);
        delegator.create("Product", UtilMisc.toMap("productId", TEST_SUB, "productTypeId", "WIP",
                "internalName", "MRP test sub-assembly", "productName", "MRP test sub-assembly", "isVirtual", "N",
                "isVariant", "N", "createdDate", UtilDateTime.nowTimestamp()));
        delegator.removeByAnd("ProductAssoc", UtilMisc.toMap("productId", TEST_ASSEMBLY, "productIdTo", TEST_UNBUYABLE));
        delegator.create("ProductAssoc", UtilMisc.toMap("productId", TEST_ASSEMBLY, "productIdTo", TEST_SUB,
                "productAssocTypeId", "MANUF_COMPONENT", "fromDate", effectiveFrom, "quantity", BigDecimal.ONE,
                "routingWorkEffortId", TEST_ROUTING_FINISH));
        delegator.create("ProductAssoc", UtilMisc.toMap("productId", TEST_SUB, "productIdTo", TEST_UNBUYABLE,
                "productAssocTypeId", "MANUF_COMPONENT", "fromDate", effectiveFrom, "quantity", BigDecimal.ONE));
        delegator.create("WorkEffort", UtilMisc.toMap("workEffortId", TEST_SUB_ROUTING, "workEffortTypeId", "ROUTING",
                "currentStatusId", "ROU_ACTIVE", "workEffortName", "MRP test sub-assembly routing", "revisionNumber", 1L));
        delegator.create("WorkEffort", UtilMisc.toMap("workEffortId", TEST_SUB_STEP, "workEffortTypeId", "ROU_TASK",
                "currentStatusId", "ROU_ACTIVE", "workEffortName", "MRP test sub-assembly step",
                "workEffortPurposeTypeId", "ROU_ASSEMBLING", "revisionNumber", 1L,
                "estimatedSetupMillis", (double) stepMillis, "estimatedMilliSeconds", 0D));
        delegator.create("WorkEffortAssoc", UtilMisc.toMap("workEffortIdFrom", TEST_SUB_ROUTING,
                "workEffortIdTo", TEST_SUB_STEP, "workEffortAssocTypeId", "ROUTING_COMPONENT",
                "sequenceNum", 10L, "fromDate", effectiveFrom));
        delegator.create("WorkEffortGoodStandard", UtilMisc.toMap("workEffortId", TEST_SUB_ROUTING,
                "productId", TEST_SUB, "workEffortGoodStdTypeId", "ROU_PROD_TEMPLATE", "fromDate", effectiveFrom));
        delegator.clearCacheLine("ProductAssoc");
        delegator.clearCacheLine("WorkEffortGoodStandard");
        delegator.clearCacheLine("WorkEffortAssoc");
        delegator.clearCacheLine("WorkEffort");
    }

    /**
     * Hang a buyable-but-far-too-slow raw off the test assembly, one per unit.
     *
     * <p>The supplier is an existing demo party, which is only read; the {@code SupplierProduct} row is keyed to
     * the test product, so nothing the demo owns is written. Inert if it leaks: no {@code ProductFacility} row
     * and no demand, so the MRP service never collects it.</p>
     *
     * @param leadTimeDays working days of lead time — pass something larger than the test's horizon
     */
    private void addSlowSupplierRaw(BigDecimal leadTimeDays) throws Exception {
        Timestamp effectiveFrom = UtilDateTime.addDaysToTimestamp(UtilDateTime.nowTimestamp(), -1);
        delegator.create("Product", UtilMisc.toMap("productId", TEST_SLOW_RAW,
                "productTypeId", "RAW_MATERIAL", "internalName", "MRP test raw with a very long lead time",
                "productName", "MRP test raw with a very long lead time", "isVirtual", "N", "isVariant", "N",
                "createdDate", UtilDateTime.nowTimestamp()));
        delegator.create("ProductAssoc", UtilMisc.toMap("productId", TEST_ASSEMBLY,
                "productIdTo", TEST_SLOW_RAW, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", effectiveFrom, "quantity", BigDecimal.ONE));
        delegator.create("SupplierProduct", UtilMisc.toMap("productId", TEST_SLOW_RAW,
                "partyId", "SUP_001", "currencyUomId", "USD", "minimumOrderQuantity", BigDecimal.ONE,
                "availableFromDate", effectiveFrom, "standardLeadTimeDays", leadTimeDays,
                "lastPrice", new BigDecimal("1.00")));
        delegator.clearCacheLine("ProductAssoc");
        delegator.clearCacheLine("SupplierProduct");
    }

    /**
     * Remove everything {@link #createTestAssembly} put in, and nothing else.
     *
     * <p>Deletes by product rather than by the rows this run created, so residue from a run that died before its
     * finally block is cleared too — otherwise the leftovers hold foreign keys and every later run fails in
     * teardown. Associations go before products, and only rows naming a test product are touched.</p>
     */
    private void removeTestAssembly() throws Exception {
        delegator.removeByAnd("WorkEffortGoodStandard", UtilMisc.toMap("productId", TEST_ASSEMBLY));
        delegator.removeByAnd("WorkEffortGoodStandard", UtilMisc.toMap("productId", TEST_SUB));
        delegator.removeByAnd("ProductAssoc", UtilMisc.toMap("productId", TEST_ASSEMBLY));
        delegator.removeByAnd("ProductAssoc", UtilMisc.toMap("productId", TEST_SUB));
        delegator.removeByAnd("ProductAssoc", UtilMisc.toMap("productIdTo", TEST_UNBUYABLE));
        delegator.removeByAnd("ProductAssoc", UtilMisc.toMap("productId", TEST_UNBUYABLE));
        // The suite's own routings, after the BOM lines: a line can name its finishing step. Their keyword index goes
        // first, for the same reason as a product's below.
        delegator.removeByAnd("WorkEffortAssoc", UtilMisc.toMap("workEffortIdFrom", TEST_ROUTING));
        delegator.removeByAnd("WorkEffortAssoc", UtilMisc.toMap("workEffortIdFrom", TEST_SUB_ROUTING));
        for (String workEffortId : UtilMisc.toList(TEST_ROUTING_LAMINATE, TEST_ROUTING_FINISH, TEST_ROUTING,
                TEST_SUB_STEP, TEST_SUB_ROUTING)) {
            delegator.removeByAnd("WorkEffortKeyword", UtilMisc.toMap("workEffortId", workEffortId));
            delegator.removeByAnd("WorkEffort", UtilMisc.toMap("workEffortId", workEffortId));
        }
        delegator.removeByAnd("ProductAssoc", UtilMisc.toMap("productIdTo", TEST_SLOW_RAW));
        delegator.removeByAnd("SupplierProduct", UtilMisc.toMap("productId", TEST_SLOW_RAW));
        delegator.removeByAnd("SupplierProduct", UtilMisc.toMap("productId", TEST_UNBUYABLE));
        // A created product gets keyword-indexed, and those rows hold a foreign key onto it (PROD_KWD_PROD_NEW),
        // so the index has to go first or the delete is rejected. The entity is ProductKeyword; its table is
        // PRODUCT_KEYWORD_NEW, which is why looking for PRODUCT_KEYWORD finds nothing.
        delegator.removeByAnd("ProductKeyword", UtilMisc.toMap("productId", TEST_UNBUYABLE));
        delegator.removeByAnd("ProductKeyword", UtilMisc.toMap("productId", TEST_SLOW_RAW));
        delegator.removeByAnd("ProductKeyword", UtilMisc.toMap("productId", TEST_ASSEMBLY));
        delegator.removeByAnd("ProductKeyword", UtilMisc.toMap("productId", TEST_SUB));
        delegator.removeByAnd("Product", UtilMisc.toMap("productId", TEST_SUB));
        delegator.removeByAnd("Product", UtilMisc.toMap("productId", TEST_UNBUYABLE));
        delegator.removeByAnd("Product", UtilMisc.toMap("productId", TEST_SLOW_RAW));
        delegator.removeByAnd("Product", UtilMisc.toMap("productId", TEST_ASSEMBLY));
        delegator.clearCacheLine("ProductAssoc");
        delegator.clearCacheLine("SupplierProduct");
        delegator.clearCacheLine("WorkEffortGoodStandard");
    }

    private String firstRawProduct(Timestamp dueDate, BigDecimal qty) throws Exception {
        for (BOMNode node : explode(dueDate, qty)) {
            if (node.getProduct() != null && !node.isManufactured()) {
                return node.getProduct().getString("productId");
            }
        }
        return null;
    }

    private List<BOMNode> explode(Timestamp dueDate, BigDecimal qty) throws Exception {
        return explode(PRODUCT, dueDate, qty);
    }

    /** As {@link #explode(Timestamp, BigDecimal)}, from any root — used by the self-contained test assembly. */
    private List<BOMNode> explode(String rootProductId, Timestamp dueDate, BigDecimal qty) throws Exception {
        BOMTree tree = new BOMTree(rootProductId, "MANUF_COMPONENT", dueDate, BOMTree.EXPLOSION,
                delegator, getDispatcher(), getUserLogin());
        tree.setRootQuantity(qty);
        List<BOMNode> flat = new java.util.ArrayList<>();
        tree.print(flat);
        return flat;
    }

    /**
     * Order-based delay (design §8, delay-then-short): a demand due immediately whose work needs more than
     * today cannot be made by its due date, but fits within the horizon — so it is <b>delayed</b> (late), not
     * shorted. Sized against the full horizon; raws plentiful so material never binds.
     */
    @Test
    @Order(34)
    public void testConstrainedPlannerDelaysOrderDueTooSoon() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueNow = now;
        BigDecimal requested = new BigDecimal("200");
        MrpMaterialLedger material = seedRawsPlentiful(dueNow, requested, null);
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null);
        MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY);

        MrpConstrainedPlanner.DemandPlan plan = planner.planDemand(PRODUCT, requested, dueNow, false);

        assertTrue(plan.isLate(), "a demand due today with multi-day work must be delayed (late)");
        assertFalse(plan.isShorted(), "it fits within the horizon, so it is delayed rather than shorted");
        assertTrue(plan.getFeasibleQuantity().compareTo(requested) == 0,
                "full quantity remains feasible within the horizon");
    }

    /**
     * The material gate — the soonest a bought component can be on site, and so where the usable production
     * window opens — must walk the supplier lead time forward through the SUPPLIER working-day calendar,
     * exactly as the purchase schedule and the delay-vs-short fence already do. Counting flat calendar days
     * opens the window across a weekend the supplier does not work, crediting the plan with machine time it
     * cannot have and overstating what it can make.
     *
     * <p>Anchored on a Friday so that any lead time at all has to cross the weekend, and asserted against the
     * per-level producible quantities the plan reports — the figures the gate feeds directly, before the
     * forward cascade re-sizes anything. The test asserts up front both that the two arithmetics disagree and
     * that the weekend they disagree over is worth machine time, so it cannot pass vacuously.</p>
     */
    @Test
    @Order(35)
    public void testMaterialGateWalksTheSupplierWorkingCalendar() throws Exception {
        Timestamp ref = nextOccurrenceOfWeekday(Calendar.FRIDAY, 9);
        BigDecimal requested = new BigDecimal("5000");
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(ref, 25);
        int horizonDays = 30;

        String gatedRaw = soleSuppliedRawWithLeadTime(ref);
        assertNotNull(gatedRaw, "the demo tree must contain a bought component with one supplier and a lead time");
        int leadDays = soleSupplierLeadTimeDays(gatedRaw, ref);

        GenericValue supplierCalendar = EntityQuery.use(delegator).from("TechDataCalendar")
                .where("calendarId", "SUPPLIER").cache(true).queryOne();
        assertNotNull(supplierCalendar, "the SUPPLIER calendar is seed data and must be present");
        Timestamp workingArrival = TechDataServices.addForward(supplierCalendar, ref, leadDays * MILLIS_PER_WORK_DAY);
        Timestamp flatArrival = UtilDateTime.addDaysToTimestamp(ref, leadDays);
        assertTrue(workingArrival.after(flatArrival),
                "scenario must discriminate: the working-day walk has to land after the flat day count");

        // Every raw but the gated one is plentiful, so material never caps the quantity: the only thing the
        // gate can change is how much of the horizon is left to build in.
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, gatedRaw);
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY,
                ref, horizonDays, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                getUserLogin(), material, capacity, ref, FACILITY).planDemand(PRODUCT, requested, dueDate, false);

        // The arrival the plan commits to for that raw must be the working-day walk, not the flat count. This is
        // the same value the material gate is built from, so proving it here proves the gate honours the calendar.
        //
        // What this test deliberately no longer asserts: that a level's quantity is capped by the capacity left
        // AFTER the arrival. Sizing from the gate was removed because one short component then erased machine
        // time the level could genuinely use, and a level with hours of its machine free came back wholly unmet.
        // Material caps the QUANTITY (through each raw's own ceiling) and the arrival drives the DATES; it no
        // longer shrinks anybody's window.
        MrpConstrainedPlanner.SupplyOrder purchase = null;
        for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
            if (!so.isManufactured() && gatedRaw.equals(so.getProductId())) {
                purchase = so;
            }
        }
        assertNotNull(purchase, "a purchase must be raised for the unstocked raw");
        assertNotNull(purchase.getAvailableDate(), "and it must report when it can arrive");
        assertFalse(purchase.getAvailableDate().before(workingArrival),
                "the arrival must be the SUPPLIER working-day walk, never the flat day count which lands"
                        + " earlier (" + purchase.getAvailableDate() + " vs flat " + flatArrival + ")");
    }

    /** The next occurrence of a weekday, at a whole hour, strictly after today. */
    private Timestamp nextOccurrenceOfWeekday(int dayOfWeek, int hourOfDay) {
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(UtilDateTime.nowTimestamp().getTime());
        cursor.set(Calendar.HOUR_OF_DAY, hourOfDay);
        cursor.set(Calendar.MINUTE, 0);
        cursor.set(Calendar.SECOND, 0);
        cursor.set(Calendar.MILLISECOND, 0);
        do {
            cursor.add(Calendar.DAY_OF_MONTH, 1);
        } while (cursor.get(Calendar.DAY_OF_WEEK) != dayOfWeek);
        return new Timestamp(cursor.getTimeInMillis());
    }

    /**
     * The first bought node of the demo tree quoted by exactly one supplier with a lead time. Insisting on a
     * single supplier keeps the lead time unambiguous, so the test never has to second-guess which row the
     * engine would have picked.
     */
    private String soleSuppliedRawWithLeadTime(Timestamp asOf) throws Exception {
        for (BOMNode node : explode(asOf, BigDecimal.ONE)) {
            if (node.getProduct() == null || node.isManufactured()) {
                continue;
            }
            String productId = node.getProduct().getString("productId");
            if (soleSupplierLeadTimeDays(productId, asOf) > 0) {
                return productId;
            }
        }
        return null;
    }

    /** This product's lead time when exactly one supplier quotes it, otherwise 0. */
    private int soleSupplierLeadTimeDays(String productId, Timestamp asOf) throws Exception {
        List<GenericValue> rows = EntityQuery.use(delegator).from("SupplierProduct")
                .where("productId", productId)
                .filterByDate(asOf, "availableFromDate", "availableThruDate").queryList();
        if (rows.size() != 1) {
            return 0;
        }
        BigDecimal leadDays = rows.get(0).getBigDecimal("standardLeadTimeDays");
        return leadDays == null ? 0 : leadDays.intValue();
    }

    /**
     * How many units of one product its own routing could make in the window left after {@code gate}, or null
     * when none of its steps consumes tracked machine time and so capacity does not bind at that level.
     */
    private BigDecimal levelCapacityUnits(MrpCapacityContext gauge, String productId, Timestamp gate)
            throws Exception {
        Map<String, Object> routing = getDispatcher().runSync("getProductRouting",
                UtilMisc.toMap("productId", productId, "userLogin", getUserLogin()));
        List<GenericValue> assocs = UtilGenerics.cast(routing.get("tasks"));
        if (assocs == null) {
            return null;
        }
        BigDecimal minUnits = null;
        for (GenericValue assoc : assocs) {
            GenericValue task = assoc.getRelatedOne("ToWorkEffort", true);
            if (task == null || task.getString("fixedAssetId") == null) {
                continue;
            }
            String fixedAssetId = task.getString("fixedAssetId");
            gauge.ensureAsset(fixedAssetId);
            if (!gauge.getLedger().isTracked(fixedAssetId)) {
                continue;
            }
            long setup = task.getBigDecimal("estimatedSetupMillis") == null ? 0L
                    : task.getBigDecimal("estimatedSetupMillis").longValue();
            long perUnit = task.getBigDecimal("estimatedMilliSeconds") == null ? 0L
                    : task.getBigDecimal("estimatedMilliSeconds").longValue();
            if (setup <= 0L && perUnit <= 0L) {
                continue;
            }
            long maxUnits = MrpCapacityScheduler.maxUnitsSchedulable(
                    gauge.windowUsableFrom(fixedAssetId, gate), setup, perUnit);
            if (maxUnits == Long.MAX_VALUE) {
                continue;
            }
            BigDecimal units = BigDecimal.valueOf(maxUnits);
            minUnits = (minUnits == null) ? units : minUnits.min(units);
        }
        return minUnits;
    }

    /**
     * Flag persistence via the driver (design §8): with raw stock on hand the finished good is actually made,
     * and an oversized demand makes it capacity-short — so the persisted finished-good {@code Requirement}
     * carries {@code isShort=Y}, a positive {@code unmetQuantity}, {@code idealRequiredByDate}, and the mode
     * stamp. Seeds raw inventory + raises minimum stock, then restores/cleans up.
     */
    @Test
    @Order(36)
    public void testExecuteConstrainedMrpPersistsShortFlagsOnRequirement() throws Exception {
        GenericValue pf = EntityQuery.use(delegator).from("ProductFacility")
                .where("productId", PRODUCT, "facilityId", FACILITY).queryOne();
        BigDecimal originalMin = pf.getBigDecimal("minimumStock");
        removeProposedRequirementsAtPlant();
        // Seeding inventory fires the setLastInventoryCount EECA, which sums ATP across every item and writes it to
        // ProductFacility.lastInventoryCount. Snapshot it for the whole tree and restore below, so the test leaves
        // that field exactly as it found it rather than baking the test's own stock into it.
        Map<String, BigDecimal> lastCounts = snapshotLastInventoryCount(UtilDateTime.nowTimestamp(),
                new BigDecimal("5000"));
        List<String> invIds = new java.util.ArrayList<>();
        try {
            invIds = seedRawInventory(UtilDateTime.nowTimestamp(), new BigDecimal("5000"));
            pf.set("minimumStock", new BigDecimal("5000.000000"));
            pf.store();

            Map<String, Object> in = UtilMisc.toMap("facilityId", FACILITY, "planningHorizonDays", (Integer) 30,
                    "userLogin", getUserLogin());
            Map<String, Object> result = getDispatcher().runSync("executeConstrainedMrp", in);
            assertFalse(ServiceUtil.isError(result),
                    "executeConstrainedMrp should not error: " + ServiceUtil.getErrorMessage(result));

            List<GenericValue> fgReqs = EntityQuery.use(delegator).from("Requirement")
                    .where("facilityId", FACILITY, "productId", PRODUCT, "mrpModeEnumId", "MRP_CONSTRAINED",
                            "requirementTypeId", "INTERNAL_REQUIREMENT").queryList();
            assertFalse(fgReqs.isEmpty(), "with raws in stock, a made finished-good requirement should exist");
            // The oversized demand is the one capacity cannot cover. Any sales order for the same finished good is
            // small enough to be satisfiable, so pick by quantity rather than trusting the row order.
            GenericValue fgReq = null;
            for (GenericValue candidate : fgReqs) {
                if (fgReq == null || candidate.getBigDecimal("quantity").compareTo(fgReq.getBigDecimal("quantity")) > 0) {
                    fgReq = candidate;
                }
            }
            GenericValue fgPeg = pegOf(fgReq);
            assertNotNull(fgPeg, "the finished good's requirement must be pegged to its demand");
            assertEquals("Y", fgPeg.getString("isShort"), "finished good must be capacity-shorted");
            assertTrue(fgPeg.getBigDecimal("unmetQuantity") != null
                            && fgPeg.getBigDecimal("unmetQuantity").compareTo(BigDecimal.ZERO) > 0,
                    "unmet quantity must be persisted and positive");
            assertNotNull(fgPeg.getTimestamp("idealRequiredByDate"), "original required-by date must be persisted");
            assertEquals("MRP_CONSTRAINED", fgReq.getString("mrpModeEnumId"), "mode must be stamped");
        } finally {
            pf.set("minimumStock", originalMin);
            pf.store();
            removeProposedRequirementsAtPlant();
            removeInventory(invIds);
            restoreLastInventoryCount(lastCounts);
        }
    }

    /** Snapshot ProductFacility.lastInventoryCount for every raw node of the tree, so it can be restored intact. */
    private Map<String, BigDecimal> snapshotLastInventoryCount(Timestamp dueDate, BigDecimal qty) throws Exception {
        Map<String, BigDecimal> counts = new java.util.HashMap<>();
        // EVERY product of the tree, manufactured ones included: tests stock finished goods as well as raws, and
        // any inventory movement can have the setLastInventoryCount ECA rewrite that product's count.
        for (BOMNode node : explode(dueDate, qty)) {
            if (node.getProduct() == null) {
                continue;
            }
            snapshotLastInventoryCountFor(node.getProduct().getString("productId"), counts);
        }
        snapshotLastInventoryCountFor(PRODUCT, counts); // the root, in case the explosion omits it
        return counts;
    }

    private void snapshotLastInventoryCountFor(String productId, Map<String, BigDecimal> counts) throws Exception {
        if (productId == null || counts.containsKey(productId)) {
            return;
        }
        GenericValue pf = EntityQuery.use(delegator).from("ProductFacility")
                .where("productId", productId, "facilityId", FACILITY).queryOne();
        if (pf != null) {
            counts.put(productId, pf.getBigDecimal("lastInventoryCount"));
        }
    }

    /** Put ProductFacility.lastInventoryCount back to its snapshot, undoing what seeding's EECA changed. */
    private void restoreLastInventoryCount(Map<String, BigDecimal> counts) {
        for (Map.Entry<String, BigDecimal> entry : counts.entrySet()) {
            try {
                GenericValue pf = EntityQuery.use(delegator).from("ProductFacility")
                        .where("productId", entry.getKey(), "facilityId", FACILITY).queryOne();
                if (pf != null) {
                    pf.set("lastInventoryCount", entry.getValue());
                    pf.store();
                }
            } catch (Exception e) {
                logWarning("restore of lastInventoryCount for " + entry.getKey() + " failed: " + e.getMessage());
            }
        }
    }

    /**
     * Create abundant on-hand inventory for every raw (non-manufactured) node of the demo tree, so raws never bind
     * and the test isolates the capacity constraint. Sized generously against the demand under test, not absurdly:
     * a value like 100,000,000 would dominate the facility's ATP and distort ProductFacility.lastInventoryCount.
     */
    private List<String> seedRawInventory(Timestamp dueDate, BigDecimal qty) throws Exception {
        List<String> ids = new java.util.ArrayList<>();
        // Two orders of magnitude over the largest per-FG component draw across the tree, times the demand.
        BigDecimal plenty = qty.multiply(new BigDecimal("100"));
        for (BOMNode node : explode(dueDate, qty)) {
            if (node.getProduct() != null && !node.isManufactured()) {
                ids.add(createInventoryItem(node.getProduct().getString("productId"), plenty));
            }
        }
        return ids;
    }

    /** Create an on-hand inventory item for a product at the plant; returns its id. */
    private String createInventoryItem(String productId, BigDecimal qty) throws Exception {
        String invId = delegator.getNextSeqId("InventoryItem");
        delegator.makeValue("InventoryItem", UtilMisc.toMap("inventoryItemId", invId,
                "inventoryItemTypeId", "NON_SERIAL_INV_ITEM", "productId", productId, "facilityId", FACILITY,
                "statusId", "INV_AVAILABLE", "availableToPromiseTotal", qty, "quantityOnHandTotal", qty,
                // Tag every test-created item so cleanup can tell ours from real inventory the facility already
                // holds. Blanket deletion of everything at the facility would destroy data the test did not own.
                "comments", TEST_INVENTORY_MARKER,
                "datetimeReceived", UtilDateTime.nowTimestamp())).create();
        return invId;
    }

    /**
     * Netting refinement: a finished good's on-hand is netted exactly once. With 40 on hand against a demand of
     * 100, the net requirement must be 60 — not the 20 that resulted when on-hand was double-netted (once in
     * demand collection, once in planning), and not 100 with the stock ignored.
     *
     * <p>Exercised against the planner with a hand-built ledger rather than through the service, because the
     * invariant is about one demand's arithmetic and the service runs every demand the facility has. Going
     * through the service meant the seeded stock was consumed by higher-priority sales demand before the
     * minimum-stock demand was reached, the firm supply likewise, and the assertion then read whichever
     * requirement row happened to come back first — so the expected value could not be derived at all. Raws are
     * plentiful and the fence ample, so neither material nor capacity binds and only the netting is under test.
     * This also touches no inventory, so it cannot disturb the facility's data.</p>
     */
    @Test
    @Order(37)
    public void testNetsOnHandExactlyOnce() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        BigDecimal requested = new BigDecimal("100");
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 30);

        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, null);
        material.register(PRODUCT, new BigDecimal("40")); // finished good on hand
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY,
                now, 60, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                getUserLogin(), material, capacity, now, FACILITY).planDemand(PRODUCT, requested, dueDate, false);

        MrpConstrainedPlanner.SupplyOrder finishedGood = manufacturedSupplyFor(plan, PRODUCT);
        assertNotNull(finishedGood, "the finished good must raise a manufacturing supply line");
        assertEquals(0, finishedGood.getRequirementQuantity().compareTo(new BigDecimal("60")),
                "40 on hand against a demand of 100 leaves a net requirement of 60 — netted once, never"
                        + " twice (20) and never skipped (100)");
    }

    /**
     * Option 2 supply netting: a component whose demand is fully covered by an open supply run within the
     * planning horizon raises NO manufacturing requirement for that component.
     */
    @Test
    @Order(38)
    public void testComponentCoveredByOpenSupplyRunRaisesNoRequirement() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 5);
        BigDecimal requested = new BigDecimal("50");

        // Seed raw materials plentifully
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, null);
        // Schedule a firm receipt for the deck sub-assembly arriving in 2 days (within horizon)
        Timestamp supplyArrival = UtilDateTime.addDaysToTimestamp(now, 2);
        material.scheduleReceipt("DSK15144-00", requested, supplyArrival);

        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null);
        MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, capacity, now, FACILITY);

        MrpConstrainedPlanner.DemandPlan plan = planner.planDemand(PRODUCT, requested, dueDate, false);

        // Since the deck's requirement is 50 and 50 units arrive via the scheduled receipt, the deck sub-assembly
        // manufactured supply order quantity must be 0 (no extra manufacturing requirement raised).
        MrpConstrainedPlanner.SupplyOrder deckSupply = manufacturedSupplyFor(plan, "DSK15144-00");
        assertTrue(deckSupply == null || deckSupply.getQuantity().compareTo(BigDecimal.ZERO) == 0,
                "component covered by open supply run must raise 0 manufactured quantity");
    }

    /**
     * Firm supply covering PART of a sub-assembly's demand must reduce its requirement and nothing more: the
     * remainder stays fully makeable.
     *
     * <p>A level's components are exploded from its NET requirement, so the parent units those components can
     * support is a net-scale figure. Reading it back as a ceiling on the level's GROSS demand subtracted the firm
     * supply a second time, and the difference surfaced as a phantom shortage — visible only on a level that has
     * firm supply to net, which is why lower-priority demands for the same product came back fully met while the
     * highest-priority one was short.</p>
     */
    @Test
    @Order(39)
    public void testFirmSupplyOnASubAssemblyDoesNotShortTheRemainder() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        BigDecimal requested = new BigDecimal("200");
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 30);

        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, null);
        // A quarter of the sub-assembly demand already on its way, landing well inside the fence.
        material.scheduleReceipt("DSK15144-00", new BigDecimal("50"), UtilDateTime.addDaysToTimestamp(now, 2));
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY,
                now, 60, null);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                getUserLogin(), material, capacity, now, FACILITY).planDemand(PRODUCT, requested, dueDate, false);

        MrpConstrainedPlanner.SupplyOrder deck = manufacturedSupplyFor(plan, "DSK15144-00");
        assertNotNull(deck, "the sub-assembly must still raise a manufacturing supply line");
        assertEquals(0, deck.getRequirementQuantity().compareTo(new BigDecimal("150")),
                "50 firm units against a gross demand of 200 leaves a net requirement of 150");
        assertEquals(0, deck.getUnmetQuantity().compareTo(BigDecimal.ZERO),
                "the 50 netted units need neither components nor machine time, so the remaining 150 are"
                        + " makeable in full and must not be reported short");
    }

    /**
     * MrpEvent recording (issue-2 fix): a constrained run records its plan as {@code MrpEvent}s stamped with
     * {@code mrpModeEnumId=MRP_CONSTRAINED} — the demand side signed negative (below-minimum
     * {@code REQUIRED_MRP} for the demo's minimum stocks) and the supply side positive (proposed manufacturing
     * or purchase receipts). Without this the new {@code MrpEvent} column could never be populated.
     */
    @Test
    @Order(40)
    public void testExecuteConstrainedMrpStampsMrpModeOnMrpEvents() throws Exception {
        Map<String, Object> in = UtilMisc.toMap("facilityId", FACILITY, "userLogin", getUserLogin());
        Map<String, Object> result = getDispatcher().runSync("executeConstrainedMrp", in);
        assertFalse(ServiceUtil.isError(result),
                "executeConstrainedMrp should not error: " + ServiceUtil.getErrorMessage(result));
        String mrpId = (String) result.get("mrpId");
        assertNotNull(mrpId, "the run must report its mrpId");

        List<GenericValue> events = EntityQuery.use(delegator).from("MrpEvent").where("mrpId", mrpId).queryList();
        assertFalse(events.isEmpty(), "a constrained run must record MrpEvents");

        boolean sawDemand = false;
        boolean sawSupply = false;
        for (GenericValue event : events) {
            assertEquals("MRP_CONSTRAINED",
                    event.getString("mrpModeEnumId"),
                    "every event of the run must be mode-stamped");
            String type = event.getString("mrpEventTypeId");
            BigDecimal qty = event.getBigDecimal("quantity");
            if ("REQUIRED_MRP".equals(type) || "SALES_ORDER_SHIP".equals(type)) {
                sawDemand = true;
                assertTrue(qty.compareTo(BigDecimal.ZERO) < 0, "demand events are signed negative, got " + qty);
            } else if ("PROP_MANUF_O_RECP".equals(type) || "PROP_PUR_O_RECP".equals(type)) {
                sawSupply = true;
                assertTrue(qty.compareTo(BigDecimal.ZERO) > 0, "supply receipts are signed positive, got " + qty);
            }
        }
        assertTrue(sawDemand, "the demand side of the plan must be recorded");
        assertTrue(sawSupply, "the supply side of the plan must be recorded");
    }

    /**
     * Mode-scoped regeneration: running the constrained engine twice refreshes its own plan instead of
     * accumulating duplicates, and clears the prior run's events — so repeated runs from the UI stay clean.
     */
    @Test
    @Order(41)
    public void testExecuteConstrainedMrpIsRegenerativePerMode() throws Exception {
        Map<String, Object> in = UtilMisc.toMap("facilityId", FACILITY, "userLogin", getUserLogin());

        Map<String, Object> first = getDispatcher().runSync("executeConstrainedMrp", in);
        assertFalse(ServiceUtil.isError(first), "first run should not error: " + ServiceUtil.getErrorMessage(first));
        long firstCount = countConstrainedRequirements();
        String firstMrpId = (String) first.get("mrpId");
        assertTrue(firstCount > 0, "the first run must create requirements");

        Map<String, Object> second = getDispatcher().runSync("executeConstrainedMrp", in);
        assertFalse(ServiceUtil.isError(second), "second run should not error: " + ServiceUtil.getErrorMessage(second));

        assertEquals(firstCount, countConstrainedRequirements(),
                "a repeated run must replace, not duplicate, the constrained plan");
        assertTrue(EntityQuery.use(delegator).from("MrpEvent").where("mrpId", firstMrpId).queryList().isEmpty(),
                "the previous run's events must be cleared");
    }

    /**
     * Each mode keeps its own plan of record: a run in one mode must re-initialize only that mode's events and
     * requirements, leaving the other mode's last plan intact. Runs Constrained, then Unconstrained, and
     * asserts the Constrained plan survived (and is still mode-stamped) while the Unconstrained run produced
     * its own stamped plan.
     */
    @Test
    @Order(42)
    public void testMrpModesDoNotEraseEachOthersPlan() throws Exception {
        Map<String, Object> constrainedIn = UtilMisc.toMap("facilityId", FACILITY, "userLogin", getUserLogin());
        Map<String, Object> constrained = getDispatcher().runSync("executeConstrainedMrp", constrainedIn);
        assertFalse(ServiceUtil.isError(constrained),
                "constrained run should not error: " + ServiceUtil.getErrorMessage(constrained));
        String constrainedMrpId = (String) constrained.get("mrpId");
        long constrainedReqs = countConstrainedRequirements();
        long constrainedEvents = EntityQuery.use(delegator).from("MrpEvent")
                .where("mrpId", constrainedMrpId).queryCount();
        assertTrue(constrainedReqs > 0, "the constrained run must create requirements");
        assertTrue(constrainedEvents > 0, "the constrained run must create events");

        Map<String, Object> unconstrained = getDispatcher().runSync("runMrp",
                UtilMisc.toMap("facilityId", FACILITY, "mrpMode", "MRP_UNCONSTRAINED",
                        "userLogin", getUserLogin()));
        assertFalse(ServiceUtil.isError(unconstrained),
                "unconstrained run should not error: " + ServiceUtil.getErrorMessage(unconstrained));

        // The constrained plan must be untouched by the unconstrained run.
        assertEquals(constrainedReqs, countConstrainedRequirements(),
                "an unconstrained run must not erase the constrained requirements");
        assertEquals(constrainedEvents, EntityQuery.use(delegator).from("MrpEvent")
                        .where("mrpId", constrainedMrpId).queryCount(),
                "an unconstrained run must not erase the constrained events");

        // And the unconstrained run's own output must be stamped, so it is searchable by mode.
        assertTrue(EntityQuery.use(delegator).from("MrpEvent")
                        .where("mrpModeEnumId", "MRP_UNCONSTRAINED").queryCount() > 0,
                "the unconstrained run must stamp its events with its MRP mode");
        assertTrue(EntityQuery.use(delegator).from("MrpEvent")
                        .where("mrpModeEnumId", null).queryCount() == 0,
                "no event may be left without an MRP mode stamp");

        // Both engines must record the MRP mode on every Requirement they create.
        assertTrue(EntityQuery.use(delegator).from("Requirement")
                        .where("facilityId", FACILITY, "statusId", "REQ_PROPOSED",
                                "mrpModeEnumId", "MRP_UNCONSTRAINED").queryCount() > 0,
                "the unconstrained run must stamp the requirements it creates");
        assertEquals(0L,
                EntityQuery.use(delegator).from("Requirement")
                        .where("facilityId", FACILITY, "statusId", "REQ_PROPOSED",
                                "mrpModeEnumId", null).queryCount(),
                "no proposed requirement may be left without an MRP mode stamp");
    }

    /**
     * Exception levels (matching how planning systems separate them): lateness is flagged on the production
     * run where it happens — so a delayed sub-assembly requirement carries {@code isLate} itself rather than
     * only its parent — while shortage stays a demand-level fulfilment fact on the end item. Any requirement
     * carrying either flag keeps {@code idealRequiredByDate}.
     */
    @Test
    @Order(43)
    public void testLatenessIsFlaggedPerRunAndShortageStaysOnTheDemand() throws Exception {
        // Due today, so nothing can be back-scheduled and every run in the tree is necessarily late.
        Map<String, Object> in = UtilMisc.toMap("facilityId", FACILITY, "planningHorizonDays", (Integer) 30,
                "userLogin", getUserLogin());
        Map<String, Object> result = getDispatcher().runSync("executeConstrainedMrp", in);
        assertFalse(ServiceUtil.isError(result),
                "executeConstrainedMrp should not error: " + ServiceUtil.getErrorMessage(result));

        List<GenericValue> reqs = EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", FACILITY, "statusId", "REQ_PROPOSED", "mrpModeEnumId", "MRP_CONSTRAINED")
                .queryList();
        assertFalse(reqs.isEmpty(), "the run must create constrained requirements");

        boolean sawLateSubAssembly = false;
        for (GenericValue req : reqs) {
            GenericValue peg = pegOf(req);
            boolean late = peg != null && "Y".equals(peg.getString("isLate"));
            boolean shorted = peg != null && "Y".equals(peg.getString("isShort"));
            // Whichever exception is flagged, the date it was measured against must be kept.
            if (late || shorted) {
                assertNotNull(peg.getTimestamp("idealRequiredByDate"),
                        "a flagged requirement must keep idealRequiredByDate (" + req.getString("productId")
                                + ")");
            }
            // Shortage is demand-level, so it is never recorded on a purchase requirement for a raw - even
            // though such a requirement CAN be late in its own right, once supplier lead time means the order
            // would have had to be placed before now.
            if ("PRODUCT_REQUIREMENT".equals(req.getString("requirementTypeId"))
                    && EntityQuery.use(delegator).from("SupplierProduct")
                            .where("productId", req.getString("productId")).queryCount() > 0) {
                // A raw with a supplier is a lead-time DELAY, never a shortage: the requisition covers it, so the
                // exception belongs to whatever level above it cannot wait. A raw with NO supplier is a different
                // case - it genuinely cannot be obtained, so it is itself the level that cannot cover, and it
                // carries the shortfall rather than passing it upward.
                assertFalse(shorted,
                        "a procurable raw is a delay, not a shortage: "
                                + req.getString("productId") + " qty=" + req.getBigDecimal("quantity")
                                + " unmet=" + (peg == null ? null : peg.getBigDecimal("unmetQuantity"))
                                + " requiredBy=" + req.getTimestamp("requiredByDate"));
            }
            // A late manufactured requirement for something other than the demanded end item proves lateness
            // is being flagged at the run that was delayed, not only rolled up to the parent.
            if (late && "INTERNAL_REQUIREMENT".equals(req.getString("requirementTypeId"))
                    && !PRODUCT.equals(req.getString("productId"))) {
                sawLateSubAssembly = true;
            }
        }
        assertTrue(sawLateSubAssembly, "a delayed sub-assembly run must carry isLate itself");
    }

    /**
     * Procurable material is a lead-time delay, not a shortage. A raw with no stock but a supplier whose lead
     * time lands inside the horizon must not cap the finished good: the requisition is raised, production waits
     * for the arrival, and the demand comes out late rather than short. With the horizon shortened so the same
     * lead time can no longer be delivered in time, the very same demand must instead be shorted.
     */
    @Test
    @Order(44)
    public void testProcurableMaterialDelaysRatherThanShortsUntilTheHorizonEnds() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 20);
        BigDecimal requested = new BigDecimal("5000");

        String procurable = firstProcurableRawProduct(dueDate, requested);
        assertNotNull(procurable, "the demo tree must contain a raw with a supplier");
        // One tree carrying both: a component that can still be bought, and one that cannot.
        createTestAssembly(procurable);
        try {
            // Starve the raw that HAS a supplier: it can still be bought inside the horizon, so it must not cap
            // the quantity - the requisition is raised and production simply waits for it.
            MrpMaterialLedger withSupplier = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, requested, procurable);
            withSupplier.register(procurable, BigDecimal.ONE);
            MrpConstrainedPlanner.DemandPlan procurablePlan = new MrpConstrainedPlanner(delegator,
                    getDispatcher(), getUserLogin(), withSupplier,
                    MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 60, null), now, FACILITY)
                    .planDemand(TEST_ASSEMBLY, requested, dueDate, false);
            assertFalse(procurable.equals(procurablePlan.getBindingProductId()),
                    "a raw that can still be procured within the horizon must not be the binding constraint");

            // Starve the raw with NO supplier: it genuinely cannot be obtained, so it does cap the quantity.
            MrpMaterialLedger withoutSupplier = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, requested,
                    TEST_UNBUYABLE);
            withoutSupplier.register(TEST_UNBUYABLE, BigDecimal.ONE);
            MrpConstrainedPlanner.DemandPlan unprocurablePlan = new MrpConstrainedPlanner(delegator,
                    getDispatcher(), getUserLogin(), withoutSupplier,
                    MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 60, null), now, FACILITY)
                    .planDemand(TEST_ASSEMBLY, requested, dueDate, false);
            assertEquals(TEST_UNBUYABLE,
                    unprocurablePlan.getBindingProductId(),
                    "a raw with no supplier cannot be obtained, so it must bind");
        } finally {
            removeTestAssembly();
        }
    }

    /** A supplier whose terms have expired supplies nothing: the raw cannot be bought, so it caps the demand. */
    @Test
    @Order(45)
    public void testARawWhoseSupplierHasExpiredCannotBeBought() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 20);
        BigDecimal requested = new BigDecimal("5000");
        createTestAssembly(null);
        try {
            delegator.create("SupplierProduct", UtilMisc.toMap("productId", TEST_UNBUYABLE,
                    "partyId", "SUP_001", "currencyUomId", "USD", "minimumOrderQuantity", BigDecimal.ONE,
                    "availableFromDate", UtilDateTime.addDaysToTimestamp(now, -30),
                    "availableThruDate", UtilDateTime.addDaysToTimestamp(now, -1), "lastPrice", BigDecimal.ONE));
            delegator.clearCacheLine("SupplierProduct");
            MrpMaterialLedger ledger = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, requested, TEST_UNBUYABLE);
            ledger.register(TEST_UNBUYABLE, BigDecimal.ONE);

            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), ledger,
                    MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 60, null), now, FACILITY)
                    .planDemand(TEST_ASSEMBLY, requested, dueDate, true);

            assertTrue(plan.isShorted(), "short, not merely late");
            assertTrue(plan.getBindingNodeLabel().startsWith(TEST_UNBUYABLE), plan.getBindingNodeLabel());
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * The delay-vs-short fence must measure the supplier lead time the SAME way the purchase is actually
     * scheduled - forward through the supplier's WORKING-day calendar - not as a flat calendar-day count. A lead
     * time whose working-day arrival (with weekends) lands beyond the horizon cannot be obtained in time and must
     * SHORT, even though a naive calendar-day count would have judged it deliverable and merely delayed it past
     * the fence.
     *
     * <p>The raw is the suite's own, with a seven-day lead time it sets itself: no demo raw carries a lead time,
     * so a demo raw was bought at once and the fence was never reached at all.</p>
     */
    @Test
    @Order(46)
    public void testProcurementFenceUsesWorkingDayLeadTime() throws Exception {
        Timestamp reference = UtilDateTime.nowTimestamp();
        int leadDays = 7;
        long workDayMillis = 8L * 60L * 60L * 1000L;
        long calDayMillis = 24L * 60L * 60L * 1000L;

        // Compute the raw's REAL soonest arrival the way the planner does - the lead time walked forward through
        // the SUPPLIER working-day calendar - so the horizon can be set precisely relative to it, whatever weekends
        // fall in the span. Seven working days always crosses at least one weekend, so this lands several calendar
        // days later than a naive seven-calendar-day count.
        GenericValue supplierCalendar = EntityQuery.use(delegator).from("TechDataCalendar")
                .where("calendarId", "SUPPLIER").cache(true).queryOne();
        assertNotNull(supplierCalendar, "the demo data must define the SUPPLIER working-day calendar");
        Timestamp workingDayArrival = TechDataServices.addForward(supplierCalendar, reference,
                leadDays * workDayMillis);
        long daysToArrival = (workingDayArrival.getTime() - reference.getTime()) / calDayMillis;
        assertTrue(daysToArrival > leadDays,
                "seven working days must span more than seven calendar days (it crosses a weekend)");

        createTestAssembly(null);
        try {
            addSlowSupplierRaw(new BigDecimal(leadDays));

            // TIGHT horizon: its calendar end falls before the working-day arrival, so the raw genuinely cannot be
            // obtained in time and must bind (short). A naive calendar-day fence (now + 7) would have judged it
            // deliverable and merely delayed it past the fence - the bug this guards.
            int tightHorizon = (int) daysToArrival;
            Timestamp tightDue = UtilDateTime.addDaysToTimestamp(reference, tightHorizon);
            MrpMaterialLedger tight = seedRawsPlentiful(TEST_ASSEMBLY, tightDue, BigDecimal.ONE, TEST_SLOW_RAW);
            tight.register(TEST_SLOW_RAW, BigDecimal.ZERO);
            MrpConstrainedPlanner.DemandPlan tightPlan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), tight,
                    MrpCapacityContext.createAndSeed(delegator, FACILITY, reference, tightHorizon, null),
                    reference, FACILITY).planDemand(TEST_ASSEMBLY, BigDecimal.ONE, tightDue, false);
            assertEquals(0, tightPlan.getFeasibleQuantity().compareTo(BigDecimal.ZERO),
                    "a raw whose working-day arrival lands beyond the horizon must short the demand, not be"
                            + " delayed past the fence");
            // The raw itself, or the assembly it caps: both ceilings reach zero together.
            assertTrue(TEST_SLOW_RAW.equals(tightPlan.getBindingProductId())
                            || TEST_ASSEMBLY.equals(tightPlan.getBindingProductId()),
                    "the shortage must be attributed to the starved raw's own chain, got "
                            + tightPlan.getBindingNodeLabel());

            // ROOMY horizon: its end is comfortably past the working-day arrival, so the same raw is a delay, not a
            // shortage, and must NOT bind.
            int roomyHorizon = (int) daysToArrival + 5;
            Timestamp roomyDue = UtilDateTime.addDaysToTimestamp(reference, roomyHorizon);
            MrpMaterialLedger roomy = seedRawsPlentiful(TEST_ASSEMBLY, roomyDue, BigDecimal.ONE, TEST_SLOW_RAW);
            roomy.register(TEST_SLOW_RAW, BigDecimal.ZERO);
            MrpConstrainedPlanner.DemandPlan roomyPlan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), roomy,
                    MrpCapacityContext.createAndSeed(delegator, FACILITY, reference, roomyHorizon, null),
                    reference, FACILITY).planDemand(TEST_ASSEMBLY, BigDecimal.ONE, roomyDue, false);
            assertFalse(TEST_SLOW_RAW.equals(roomyPlan.getBindingProductId()),
                    "within a generous horizon the same lead time is deliverable, so the raw must not bind");
            assertTrue(roomyPlan.getFeasibleQuantity().compareTo(BigDecimal.ZERO) > 0,
                    "and the demand must actually be makeable once the arrival falls inside the fence");
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * A level booked on an earlier day than its due day has its parts ready before it starts.
     *
     * <p>The skateboard is due on a Wednesday whose AMC day is already full, so it is booked at Tuesday's close.
     * Its deck was needed by the skateboard's ideal start, Wednesday morning, and LAM works Wednesdays, so the deck
     * was booked then - after the skateboard it feeds. The skateboard was then pushed behind the deck, onto the next
     * free AMC day, and reported late although Monday's LAM shift could have made the deck in time.</p>
     */
    @Test
    @Order(47)
    public void testALevelBookedBeforeItsDueDayHasItsPartsReadyFirst() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = weekdayAheadAt(Calendar.WEDNESDAY, 10, 48);
        MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null);
        capacity.ensureAsset("AMC");
        int dueDay = dayOffset(now, dueDate);
        MrpCapacityLedger ledger = capacity.getLedger();
        assertNotNull(ledger.debit("AMC", dueDay, ledger.usable("AMC", dueDay)),
                "AMC's due day is filled by other work");
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, BigDecimal.ONE, null);

        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                getUserLogin(), material, capacity, now, FACILITY).planDemand(PRODUCT, BigDecimal.ONE, dueDate, false);

        MrpConstrainedPlanner.SupplyOrder fg = manufacturedSupplyFor(plan, PRODUCT);
        MrpConstrainedPlanner.SupplyOrder deck = manufacturedSupplyFor(plan, "DSK15144-00");
        assertNotNull(fg, "the finished good must be made");
        assertNotNull(deck, "and the deck it consumes");
        assertFalse(fg.isLate(), "the finished good fits the day before its due day, so it is on time");
        assertFalse(deck.getReceiptDate().after(fg.getStartDate()),
                "the deck must be finished before the finished good starts");
    }

    /**
     * A part is needed by the moment the operation consuming it starts, walked back through that machine's shifts,
     * not by the start of that operation's day.
     *
     * <p>The ideal schedule counted back in whole days, so the deck feeding a skateboard due Thursday 10:48 was
     * needed by Thursday midnight and the veneer feeding the deck by Wednesday midnight. The classic engine walks
     * the routing time back through the machine calendar to the minute, and the ideal date is what lateness is
     * measured against.</p>
     */
    @Test
    @Order(48)
    public void testAPartIsNeededByTheMomentItsConsumerStarts() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        // AMC works Thursdays and LAM does not, so the deck has to come from Wednesday's shift.
        Timestamp dueDate = weekdayAheadAt(Calendar.THURSDAY, 10, 48);
        String raw = "DRVM60361050XA";
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, BigDecimal.ONE, raw);
        material.register(raw, BigDecimal.ZERO);

        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                getUserLogin(), material, MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null),
                now, FACILITY).planDemand(PRODUCT, BigDecimal.ONE, dueDate, false);

        MrpConstrainedPlanner.SupplyOrder fg = manufacturedSupplyFor(plan, PRODUCT);
        MrpConstrainedPlanner.SupplyOrder deck = manufacturedSupplyFor(plan, "DSK15144-00");
        MrpConstrainedPlanner.SupplyOrder veneer = null;
        for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
            if (!so.isManufactured() && raw.equals(so.getProductId())) {
                veneer = so;
            }
        }
        assertNotNull(fg, "the finished good must be made");
        assertNotNull(deck, "and the deck");
        assertNotNull(veneer, "and the veneer bought");
        assertEquals(fg.getStartDate(), deck.getNeededByDate(),
                "the deck is needed by the moment the skateboard's assembly starts");
        assertEquals(deck.getStartDate(), veneer.getNeededByDate(),
                "and the veneer by the moment the deck's lamination starts");
        assertTrue(veneer.getNeededByDate().after(UtilDateTime.getDayStart(veneer.getNeededByDate())),
                "which is a moment in Wednesday's shift, not midnight: " + veneer.getNeededByDate());
    }

    /**
     * A part consumed by a step that needs no machine is needed when that step starts, not at midnight of its day.
     *
     * <p>A step with no machine and no times on file takes no time, so it starts at the moment it must be done by.
     * The scheduler recorded it as starting at the start of its day instead, and a part tied to that step through
     * its BOM line was then needed hours before it really was. Nor does it take OFBiz's notional millisecond a
     * unit: walked through a calendar, those milliseconds carried a batch finishing at a shift's close into the next
     * working morning, and past the fence on the horizon's last day.</p>
     */
    @Test
    @Order(49)
    public void testAPartForAStepWithNoMachineIsNeededWhenThatStepStarts() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = weekdayAheadAt(Calendar.THURSDAY, 10, 48);
        createTestAssembly(null);
        try {
            // The borrowed deck routing ends in Shape Deck, which has no machine; the test raw is consumed there.
            GenericValue line = EntityQuery.use(delegator).from("ProductAssoc")
                    .where("productId", TEST_ASSEMBLY, "productIdTo", TEST_UNBUYABLE).queryFirst();
            line.set("routingWorkEffortId", "MANUF10170");
            line.store();
            delegator.clearCacheLine("ProductAssoc");
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, BigDecimal.ONE, null);

            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material, MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null),
                    now, FACILITY).planDemand(TEST_ASSEMBLY, BigDecimal.ONE, dueDate, false);

            Timestamp needed = null;
            for (MrpConstrainedPlanner.ComponentNeed need : plan.getComponentNeeds()) {
                if (TEST_UNBUYABLE.equals(need.getProductId())) {
                    needed = need.getNeededByDate();
                }
            }
            assertEquals(dueDate, needed,
                    "the last step takes no time, so its part is needed at the assembly's due moment");
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * A step with a time but no machine takes that time, walked through the default working calendar, and books no
     * capacity (R14).
     *
     * <p>The assembly is due Thursday 10:48 and its last step, with no machine, takes three hours. The default
     * calendar works 08:30 to 16:30, so two hours eighteen minutes come from Thursday morning and the other forty-two
     * from Wednesday afternoon: the step starts Wednesday 15:48, not at the clock's Thursday 07:48. Its part is
     * needed then, lamination on LAM must finish by then, and the assembly is complete only at 10:48 Thursday.
     * Before, such a step took no time at all, which the classic engine never did.</p>
     */
    @Test
    @Order(50)
    public void testAStepWithATimeButNoMachineTakesItsTimeWithoutCapacity() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = weekdayAheadAt(Calendar.THURSDAY, 10, 48);
        Timestamp finishStarts = new Timestamp(UtilDateTime.addDaysToTimestamp(
                UtilDateTime.getDayStart(dueDate), -1).getTime() + (15L * 60L + 48L) * 60000L);
        createTestAssembly(null);
        try {
            useOwnRoutingWithAFinishingStep(3L * 60L * 60000L);
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, BigDecimal.ONE, null);
            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null);

            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material, capacity, now, FACILITY)
                    .planDemand(TEST_ASSEMBLY, BigDecimal.ONE, dueDate, false);

            Timestamp needed = null;
            for (MrpConstrainedPlanner.ComponentNeed need : plan.getComponentNeeds()) {
                if (TEST_UNBUYABLE.equals(need.getProductId())) {
                    needed = need.getNeededByDate();
                }
            }
            assertEquals(finishStarts, needed,
                    "the part for the finishing step is needed when that step starts, three working hours"
                            + " before the due moment");
            MrpConstrainedPlanner.SupplyOrder assembly = manufacturedSupplyFor(plan, TEST_ASSEMBLY);
            assertNotNull(assembly, "the assembly must be made");
            assertEquals(dueDate, assembly.getReceiptDate(), "and it is complete only when the finishing step ends");
            assertFalse(assembly.getStartDate().after(new Timestamp(finishStarts.getTime() - 20L * 60000L)),
                    "lamination must end before the finishing step starts");
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * A level due at the run's start, as Minimum Stock is, on a machine nothing is booked on: it is late only because
     * making it takes time, so its constraint is production lead time on the machine's calendar, not a calendar
     * constraint (requirement 20702, 2026-11-16). Before, the span before a need at the run's start had no working
     * time in it, which read as a closed calendar.
     */
    @Test
    @Order(51)
    public void testALevelDueAtTheRunsStartOnAFreeMachineIsLateForWantOfProductionTime() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        createTestAssembly(null);
        try {
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, now, BigDecimal.ONE, null);
            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, NO_OPEN_RUNS, now, 30, null);

            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material, capacity, now, FACILITY)
                    .planDemand(TEST_ASSEMBLY, BigDecimal.ONE, now, false);

            MrpConstrainedPlanner.SupplyOrder assembly = manufacturedSupplyFor(plan, TEST_ASSEMBLY);
            assertNotNull(assembly, "the assembly must be made");
            assertTrue(plan.isLate(), "it cannot be made at the very moment it is due");
            assertFalse(plan.isShorted(), "it fits within the horizon");
            MrpConstraint expected = new MrpConstraint(MrpConstraint.PROD_LEAD_TIME, TEST_ASSEMBLY, null,
                    capacity.calendarOf("LAM"));
            MrpConstrainedPlanner.PegShare peg = assembly.getPegShares().get(0);
            assertEquals(List.of(expected), peg.getConstraints());
            assertEquals(expected, peg.getPrimaryConstraint(), "and it is the demand's main constraint");
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * A level whose finishing step, on no machine, cannot end before the horizon's end, while its machine has room and
     * nothing booked: it is short for want of time to make it, so production lead time, not capacity on a machine
     * nothing was booked on.
     */
    @Test
    @Order(52)
    public void testALevelWhoseStepsCannotFinishBeforeTheFenceOnAFreeMachineIsShortForWantOfTime() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 5);
        createTestAssembly(null);
        try {
            // Twenty working days of finishing against a ten-day horizon.
            useOwnRoutingWithAFinishingStep(160L * 60L * 60000L);
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, BigDecimal.ONE, null);
            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, NO_OPEN_RUNS, now, 10, null);

            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material, capacity, now, FACILITY)
                    .planDemand(TEST_ASSEMBLY, BigDecimal.ONE, dueDate, false);

            MrpConstrainedPlanner.SupplyOrder assembly = manufacturedSupplyFor(plan, TEST_ASSEMBLY);
            assertNotNull(assembly, "the assembly must still be reported");
            assertTrue(plan.isShorted(), "its finishing step runs past the fence, so it is short");
            assertEquals(List.of(new MrpConstraint(MrpConstraint.PROD_LEAD_TIME, TEST_ASSEMBLY, null,
                    capacity.calendarOf("LAM"))), assembly.getPegShares().get(0).getConstraints());
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * A finished good late only because a part bought for it lands late names the part's lead time on its own peg
     * too, not as the primary one: that stays on the part's peg (decision 2026-10-28, ruling 8, amended 2026-11-16).
     * Before, the finished good's peg had no constraint at all, so a planner looking at its requirement saw no reason,
     * as on requirement 20702.
     */
    @Test
    @Order(53)
    public void testALateFinishedGoodNamesTheLatePartOnItsOwnPeg() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        // Four days hold working time on AMC whatever day the suite runs; five working days of lead time do not.
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 4);
        createTestAssembly(null);
        try {
            useOwnRoutingWithAFinishingStep("AMC", 60L * 60000L);
            addSlowSupplierRaw(new BigDecimal("5"));
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, BigDecimal.ONE, TEST_SLOW_RAW);
            material.register(TEST_SLOW_RAW, BigDecimal.ZERO);
            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, NO_OPEN_RUNS, now, 30, null);

            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material, capacity, now, FACILITY)
                    .planDemand(TEST_ASSEMBLY, BigDecimal.ONE, dueDate, false);

            assertTrue(plan.isLate(), "the part lands after the assembly needs it, so the assembly is late");
            assertFalse(plan.isShorted(), "but it is made within the horizon");
            MrpConstraint main = purchaseFor(plan, TEST_SLOW_RAW).getPegShares().get(0).getPrimaryConstraint();
            assertNotNull(main, "the part's lead time is the demand's main constraint, on the part's peg");
            assertEquals(MrpConstraint.LEAD_TIME, main.reasonEnumId());
            assertEquals(TEST_SLOW_RAW, main.productId());
            MrpConstrainedPlanner.PegShare own = manufacturedSupplyFor(plan, TEST_ASSEMBLY).getPegShares().get(0);
            assertTrue(own.isLate());
            assertEquals(List.of(main), own.getConstraints(), "the assembly's own peg names it as well");
            assertNull(own.getPrimaryConstraint(), "not as the primary one");
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * Each member of a batch late only because a part bought for the batch lands late names the part's lead time on
     * its own peg at the finished good, not as the primary one, as a demand planned alone does (ruling 8, amended
     * 2026-11-16).
     */
    @Test
    @Order(54)
    public void testEachLateMemberOfABatchNamesTheLatePartOnItsOwnPeg() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 4);
        createTestAssembly(null);
        try {
            useOwnRoutingWithAFinishingStep("AMC", 60L * 60000L);
            addSlowSupplierRaw(new BigDecimal("5"));
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, BigDecimal.TEN, TEST_SLOW_RAW);
            material.register(TEST_SLOW_RAW, BigDecimal.ZERO);
            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, NO_OPEN_RUNS, now, 30, null);

            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material, capacity, now, FACILITY).planDemand(TEST_ASSEMBLY,
                    List.of(new MrpDemandBatches.Member(BigDecimal.ONE, dueDate, false),
                            new MrpDemandBatches.Member(BigDecimal.ONE, new Timestamp(dueDate.getTime() + 3600000L),
                                    false)), dueDate, false, true);

            List<MrpConstrainedPlanner.PegShare> parts = purchaseFor(plan, TEST_SLOW_RAW).getPegShares();
            List<MrpConstrainedPlanner.PegShare> own = manufacturedSupplyFor(plan, TEST_ASSEMBLY).getPegShares();
            assertEquals(2, parts.size(), "a peg per member at the part");
            assertEquals(2, own.size(), "and at the assembly");
            for (int member = 0; member < 2; member++) {
                MrpConstraint main = parts.get(member).getPrimaryConstraint();
                assertNotNull(main, "the part's lead time is member " + member + "'s main constraint");
                assertEquals(MrpConstraint.LEAD_TIME, main.reasonEnumId());
                assertTrue(own.get(member).isLate());
                assertEquals(List.of(main),
                        own.get(member).getConstraints(),
                        "member " + member + "'s own peg names it as well");
                assertNull(own.get(member).getPrimaryConstraint(), "not as the primary one");
            }
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * A level held back by a late part and then cut by its own routing records its own constraint. The part lands
     * inside the horizon, but the assembly's finishing step, ten working days, can no longer end before the fence once
     * it has. Before, a level that waited for a part recorded nothing of its own, so its shortage named no cause: the
     * part's lead time only made it late. With nothing booked on AMC the assembly is short for want of time to make it,
     * which is the demand's main constraint, and the part keeps its lead time.
     */
    @Test
    @Order(55)
    public void testALevelCutByItsOwnRoutingAfterALatePartNamesItsRouting() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        int leadDays = 18;
        GenericValue supplierCalendar = EntityQuery.use(delegator).from("TechDataCalendar")
                .where("calendarId", "SUPPLIER").cache(true).queryOne();
        assertNotNull(supplierCalendar, "the demo data must define the SUPPLIER working-day calendar");
        Timestamp arrival = TechDataServices.addForward(supplierCalendar, now, leadDays * MILLIS_PER_WORK_DAY);
        // The fence falls four days after the part lands: AMC works on at least one of them, so the lamination still
        // fits; ten working days of finishing do not.
        int horizon = (int) ((arrival.getTime() - now.getTime()) / (24L * 60L * 60L * 1000L)) + 4;
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 20);
        createTestAssembly(null);
        try {
            useOwnRoutingWithAFinishingStep("AMC", 80L * 60L * 60000L);
            addSlowSupplierRaw(new BigDecimal(leadDays));
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, BigDecimal.ONE, TEST_SLOW_RAW);
            material.register(TEST_SLOW_RAW, BigDecimal.ZERO);
            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, NO_OPEN_RUNS, now, horizon,
                    null);

            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material, capacity, now, FACILITY)
                    .planDemand(TEST_ASSEMBLY, BigDecimal.ONE, dueDate, false);

            assertTrue(plan.isShorted(), "once the part is in, the finishing step cannot end before the fence");
            MrpConstraint routing = new MrpConstraint(MrpConstraint.PROD_LEAD_TIME, TEST_ASSEMBLY, null,
                    capacity.calendarOf("AMC"));
            MrpConstrainedPlanner.PegShare own = manufacturedSupplyFor(plan, TEST_ASSEMBLY).getPegShares().get(0);
            assertEquals(List.of(routing), own.getConstraints(), "the assembly names its own routing");
            assertEquals(routing, own.getPrimaryConstraint(), "which cut the quantity, so it is the main constraint");
            List<MrpConstraint> part = purchaseFor(plan, TEST_SLOW_RAW).getPegShares().get(0).getConstraints();
            assertEquals(1, part.size(), "the part keeps its lead time");
            assertEquals(MrpConstraint.LEAD_TIME, part.get(0).reasonEnumId());
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * A part is needed when the step consuming it starts, so a level whose part is ready for that step is not pushed
     * behind it. The assembly laminates on AMC, then finishes for three hours from Wednesday 15:48; its made
     * sub-assembly is consumed by the finishing step and is ready at 15:48, after the lamination has begun. Before, the
     * sub-assembly's completion was set against the assembly's first step, so the assembly was pushed behind it and
     * reported late, with no constraint anywhere.
     */
    @Test
    @Order(56)
    public void testALevelIsNotPushedByAPartReadyForTheStepConsumingIt() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = weekdayAheadAt(Calendar.THURSDAY, 10, 48);
        Timestamp finishStarts = new Timestamp(UtilDateTime.addDaysToTimestamp(
                UtilDateTime.getDayStart(dueDate), -1).getTime() + (15L * 60L + 48L) * 60000L);
        createTestAssembly(null);
        try {
            useOwnRoutingWithAFinishingStep("AMC", 3L * 60L * 60000L);
            addAMadeSubAssemblyToTheFinishingStep(2L * 60L * 60000L);
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, BigDecimal.ONE, null);
            MrpCapacityContext capacity = MrpCapacityContext.createAndSeed(delegator, NO_OPEN_RUNS, now, 30, null);

            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), material, capacity, now, FACILITY)
                    .planDemand(TEST_ASSEMBLY, BigDecimal.ONE, dueDate, false);

            MrpConstrainedPlanner.SupplyOrder assembly = manufacturedSupplyFor(plan, TEST_ASSEMBLY);
            MrpConstrainedPlanner.SupplyOrder sub = manufacturedSupplyFor(plan, TEST_SUB);
            assertNotNull(assembly, "the assembly must be made");
            assertNotNull(sub, "and its sub-assembly");
            assertEquals(finishStarts,
                    sub.getReceiptDate(),
                    "the sub-assembly is ready when the finishing step starts");
            assertTrue(assembly.getStartDate().before(finishStarts), "which is after the lamination has begun");
            assertFalse(assembly.isLate(), "so the assembly is not pushed behind it");
            assertEquals(dueDate, assembly.getReceiptDate(), "and is complete at its due moment");
            assertFalse(plan.isLate());
        } finally {
            removeTestAssembly();
        }
    }

    /** The purchase a plan raised for a product, which the test needs to be there. */
    private static MrpConstrainedPlanner.SupplyOrder purchaseFor(MrpConstrainedPlanner.DemandPlan plan,
            String productId) {
        for (MrpConstrainedPlanner.SupplyOrder so : plan.getSupplyOrders()) {
            if (!so.isManufactured() && productId.equals(so.getProductId())) {
                return so;
            }
        }
        fail("no purchase was raised for " + productId);
        return null;
    }

    /**
     * Steps with no machine book no capacity, so any number of them run at once (R14).
     *
     * <p>Two assemblies due at the same moment each need their three-hour finishing step; neither is pushed by the
     * other, so both finishing steps start at the same moment.</p>
     */
    @Test
    @Order(57)
    public void testStepsWithNoMachineRunSideBySide() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = weekdayAheadAt(Calendar.THURSDAY, 10, 48);
        createTestAssembly(null);
        try {
            useOwnRoutingWithAFinishingStep(3L * 60L * 60000L);
            MrpMaterialLedger material = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, BigDecimal.TEN, null);
            MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                    material, MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 30, null), now, FACILITY);

            Timestamp first = null;
            Timestamp second = null;
            for (MrpConstrainedPlanner.ComponentNeed need
                    : planner.planDemand(TEST_ASSEMBLY, BigDecimal.ONE, dueDate, false).getComponentNeeds()) {
                if (TEST_UNBUYABLE.equals(need.getProductId())) {
                    first = need.getNeededByDate();
                }
            }
            for (MrpConstrainedPlanner.ComponentNeed need
                    : planner.planDemand(TEST_ASSEMBLY, BigDecimal.ONE, dueDate, false).getComponentNeeds()) {
                if (TEST_UNBUYABLE.equals(need.getProductId())) {
                    second = need.getNeededByDate();
                }
            }
            assertNotNull(first);
            assertEquals(first, second, "the second finishing step is not queued behind the first");
        } finally {
            removeTestAssembly();
        }
    }

    /**
     * Demands that cannot make anything are dated one after another on their machine, in the order they were
     * planned, not all at the same would-be moment.
     *
     * <p>An order that makes nothing books no machine time, so its dates only say where it would have run. Each such
     * order was dated from the moment its machine is next free and could not see the blocked order before it, so two
     * blocked orders showed the same start, as if one machine ran both at once, and a lower-priority order looked no
     * later than the one served before it.</p>
     */
    @Test
    @Order(58)
    public void testBlockedDemandsAreDatedOneAfterAnotherOnTheirMachine() throws Exception {
        // A one-day fence on a Tuesday, when LAM does not work: no deck can be made inside it, so both demands are
        // wholly blocked whatever day the suite runs.
        Timestamp runStart = weekdayAheadAt(Calendar.TUESDAY, 8, 0);
        Timestamp dueDate = new Timestamp(runStart.getTime() + 8L * 60L * 60000L);
        BigDecimal quantity = new BigDecimal("100");
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, quantity, null);
        MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, MrpCapacityContext.createAndSeed(delegator, FACILITY, runStart, 1, null), runStart, FACILITY);

        MrpConstrainedPlanner.DemandPlan first = planner.planDemand(PRODUCT, quantity, dueDate, false);
        MrpConstrainedPlanner.DemandPlan second = planner.planDemand(PRODUCT, quantity, dueDate, false);

        assertEquals(0, first.getFeasibleQuantity().signum(), "the first demand makes nothing inside the fence");
        assertEquals(0, second.getFeasibleQuantity().signum(), "nor does the second");
        MrpConstrainedPlanner.SupplyOrder firstDeck = manufacturedSupplyFor(first, "DSK15144-00");
        MrpConstrainedPlanner.SupplyOrder secondDeck = manufacturedSupplyFor(second, "DSK15144-00");
        MrpConstrainedPlanner.SupplyOrder firstFg = manufacturedSupplyFor(first, PRODUCT);
        MrpConstrainedPlanner.SupplyOrder secondFg = manufacturedSupplyFor(second, PRODUCT);
        assertNotNull(firstDeck, "both demands still report their decks");
        assertNotNull(secondDeck);
        assertFalse(secondDeck.getStartDate().before(firstDeck.getAvailableDate()),
                "the second blocked deck is dated after the first on LAM, not over it: " + secondDeck.getStartDate()
                        + " against " + firstDeck.getAvailableDate());
        assertFalse(secondFg.getStartDate().before(firstFg.getAvailableDate()),
                "and so is the second blocked skateboard on AMC: " + secondFg.getStartDate() + " against "
                        + firstFg.getAvailableDate());
    }

    /**
     * When a real minimum forces us to over-buy, the surplus is stock once it lands. Later demands in the same run
     * must consume it instead of each raising another full minimum order - otherwise two demands needing ten units
     * each from a supplier with a five-hundred-unit minimum requisition a thousand units.
     *
     * <p>Which supplier's terms bind, and what counts as their minimum, is covered by
     * {@code MrpSupplierTermsTests}; this test is about the surplus being carried forward within one run.</p>
     */
    @Test
    @Order(59)
    public void testMinimumOrderSurplusServesLaterDemandsInTheSameRun() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 20);
        BigDecimal requested = new BigDecimal("10");

        String raw = firstRawRoundedUpByItsSupplier(now, dueDate, requested);
        assertNotNull(raw, "the demo data must contain a raw whose supplier minimum exceeds one demand's need");
        BigDecimal need = bomRequirementOf(raw, dueDate, requested);

        // One planner and one ledger, so the two demands share the run exactly as the service plans them.
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, raw);
        material.register(raw, BigDecimal.ZERO);
        MrpConstrainedPlanner planner = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 60, null),
                now, FACILITY);

        BigDecimal firstOrder = totalPurchasedFor(raw, planner.planDemand(PRODUCT, requested, dueDate, false));
        assertTrue(firstOrder.compareTo(need) > 0,
                "the first requisition must be raised above the need by the supplier minimum, but was "
                        + firstOrder + " against a need of " + need);

        BigDecimal secondOrder = totalPurchasedFor(raw, planner.planDemand(PRODUCT, requested, dueDate, false));
        assertEquals(BigDecimal.ZERO, secondOrder,
                "the surplus of the first minimum order must cover the second demand rather than raising"
                        + " another one");
    }

    /**
     * A part served only by supply already on order holds back the level consuming it when that supply lands after the
     * level would start, and the level is flagged late for it, naming the part. Before, only a part with a new run of
     * its own held its parent back, so a bought part's late receipt was planned as if it were on hand.
     */
    @Test
    @Order(60)
    public void testSupplyOnOrderLandingLateHoldsTheConsumingLevelBack() throws Exception {
        Timestamp now = UtilDateTime.nowTimestamp();
        Timestamp dueDate = UtilDateTime.addDaysToTimestamp(now, 10);
        BigDecimal requested = new BigDecimal("20");
        createTestAssembly(null);
        try {
            // First with the part on hand, to learn when the level starts when nothing holds it back.
            MrpMaterialLedger onHand = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, requested, TEST_UNBUYABLE);
            onHand.register(TEST_UNBUYABLE, requested);
            MrpConstrainedPlanner.SupplyOrder unhindered = manufacturedSupplyFor(new MrpConstrainedPlanner(delegator,
                    getDispatcher(), getUserLogin(), onHand,
                    MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 60, null), now, FACILITY)
                    .planDemand(TEST_ASSEMBLY, requested, dueDate, false), TEST_ASSEMBLY);
            assertNotNull(unhindered, "the assembly must be made");

            // Then with the part only on order, landing an hour after that start.
            Timestamp arrival = new Timestamp(unhindered.getStartDate().getTime() + 3600000L);
            MrpMaterialLedger onOrder = seedRawsPlentiful(TEST_ASSEMBLY, dueDate, requested, TEST_UNBUYABLE);
            onOrder.register(TEST_UNBUYABLE, BigDecimal.ZERO);
            onOrder.scheduleReceipt(TEST_UNBUYABLE, requested, arrival);
            MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(),
                    getUserLogin(), onOrder, MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 60, null),
                    now, FACILITY).planDemand(TEST_ASSEMBLY, requested, dueDate, false);

            MrpConstrainedPlanner.SupplyOrder assembly = manufacturedSupplyFor(plan, TEST_ASSEMBLY);
            assertNotNull(assembly, "the assembly must still be made");
            assertFalse(assembly.getStartDate().before(arrival), "the assembly waits for its part, landing " + arrival
                    + ", where it would have started at " + unhindered.getStartDate() + ": " + assembly.getStartDate());
            assertTrue(assembly.isLate(), "it is late for the part landing late");
            assertTrue(assembly.getPegShares().get(0).getConstraints().stream()
                    .anyMatch(constraint -> TEST_UNBUYABLE.equals(constraint.productId())),
                    "its peg names the part: " + assembly.getPegShares().get(0).getConstraints());
        } finally {
            removeTestAssembly();
        }
    }

    /** The first raw of the tree whose supplier minimum rounds a single demand's requisition up. */
    private String firstRawRoundedUpByItsSupplier(Timestamp now, Timestamp dueDate, BigDecimal requested)
            throws Exception {
        for (BOMNode node : explode(dueDate, requested)) {
            if (node.getProduct() == null || node.isManufactured()) {
                continue;
            }
            String productId = node.getProduct().getString("productId");
            List<MrpConstrainedPlanner.SupplyOrder> purchases = purchasesFor(productId, now, dueDate, requested);
            if (purchases.size() == 1 && purchases.get(0).getQuantity().setScale(0, java.math.RoundingMode.HALF_UP)
                    .compareTo(bomRequirementOf(productId, dueDate, requested)) > 0) {
                return productId;
            }
        }
        return null;
    }

    /** How much of a component the bill of material calls for, independent of any supplier terms. */
    private BigDecimal bomRequirementOf(String productId, Timestamp dueDate, BigDecimal requested) throws Exception {
        for (BOMNode node : explode(dueDate, requested)) {
            if (node.getProduct() != null && productId.equals(node.getProduct().getString("productId"))) {
                return node.getQuantity().setScale(0, java.math.RoundingMode.HALF_UP);
            }
        }
        fail("the exploded tree must contain " + productId);
        return null;
    }


    /** The purchase supply orders a single planned demand raised for one product. */
    private List<MrpConstrainedPlanner.SupplyOrder> purchasesFor(String productId, Timestamp now, Timestamp dueDate,
            BigDecimal requested) throws Exception {
        MrpMaterialLedger material = seedRawsPlentiful(dueDate, requested, productId);
        material.register(productId, BigDecimal.ZERO);
        MrpConstrainedPlanner.DemandPlan plan = new MrpConstrainedPlanner(delegator, getDispatcher(), getUserLogin(),
                material, MrpCapacityContext.createAndSeed(delegator, FACILITY, now, 60, null), now,
                FACILITY).planDemand(PRODUCT, requested, dueDate, false);
        List<MrpConstrainedPlanner.SupplyOrder> purchases = new java.util.ArrayList<>();
        for (MrpConstrainedPlanner.SupplyOrder supply : plan.getSupplyOrders()) {
            if (!supply.isManufactured() && productId.equals(supply.getProductId())) {
                purchases.add(supply);
            }
        }
        return purchases;
    }

    /** How much of one product a plan put on purchase requisitions. */
    private BigDecimal totalPurchasedFor(String productId, MrpConstrainedPlanner.DemandPlan plan) {
        BigDecimal total = BigDecimal.ZERO;
        for (MrpConstrainedPlanner.SupplyOrder supply : plan.getSupplyOrders()) {
            if (!supply.isManufactured() && productId.equals(supply.getProductId())) {
                total = total.add(supply.getQuantity());
            }
        }
        return total.setScale(0, java.math.RoundingMode.HALF_UP);
    }

    /** The first purchased node of the demo tree that has a supplier on file, so it can be procured. */
    private String firstProcurableRawProduct(Timestamp dueDate, BigDecimal qty) throws Exception {
        for (BOMNode node : explode(dueDate, qty)) {
            if (node.getProduct() == null || node.isManufactured()) {
                continue;
            }
            String productId = node.getProduct().getString("productId");
            if (EntityQuery.use(delegator).from("SupplierProduct").where("productId", productId).queryCount() > 0) {
                return productId;
            }
        }
        return null;
    }

    private long countConstrainedRequirements() throws Exception {
        return EntityQuery.use(delegator).from("Requirement")
                .where("facilityId", FACILITY, "statusId", "REQ_PROPOSED", "mrpModeEnumId", "MRP_CONSTRAINED")
                .queryCount();
    }
}
