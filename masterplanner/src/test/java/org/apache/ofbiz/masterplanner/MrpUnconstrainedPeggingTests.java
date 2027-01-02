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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ofbiz.masterplanner.MrpPegging.PegRow;
import org.apache.ofbiz.masterplanner.MrpUnconstrainedPegging.Allocation;
import org.apache.ofbiz.masterplanner.MrpUnconstrainedPegging.ComponentDemand;
import org.apache.ofbiz.masterplanner.MrpUnconstrainedPegging.Ledger;
import org.apache.ofbiz.masterplanner.MrpUnconstrainedPegging.Netting;
import org.apache.ofbiz.masterplanner.MrpUnconstrainedPegging.OrderPegs;
import org.apache.ofbiz.masterplanner.MrpUnconstrainedPegging.Slice;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the pegging of an Unconstrained run: which demands each requirement the classic engine proposes
 * serves, followed demand by demand alongside its netting.
 *
 * <p>Pure JUnit: the netting is fed the events the classic engine would read, and each test checks the stock it holds
 * against the classic engine's running stock, so the pegging is seen to follow the plan rather than change it.</p>
 */
public class MrpUnconstrainedPeggingTests {

    private static final String PRODUCT = "WIDGET";
    private static final Timestamp NOW = Timestamp.valueOf("2026-06-01 08:00:00");
    private static final Timestamp DAY1 = Timestamp.valueOf("2026-06-02 10:00:00");
    private static final Timestamp DAY2 = Timestamp.valueOf("2026-06-03 10:00:00");
    private static final Timestamp DAY3 = Timestamp.valueOf("2026-06-04 10:00:00");

    private static BigDecimal qty(long value) {
        return BigDecimal.valueOf(value);
    }

    private static Map<String, Object> order(String orderId) {
        return MrpPegging.salesOrderLine(orderId, "00001", "00001");
    }

    /** A sales order demand of the run's own, taken as the classic engine nets its event. */
    private static List<Slice> salesOrder(Ledger ledger, String orderId, Timestamp date, long quantity) {
        ledger.addDemand(PRODUCT, date, "SALES_ORDER_SHIP", qty(quantity), order(orderId));
        return ledger.take(PRODUCT, date, "SALES_ORDER_SHIP", qty(quantity));
    }

    /** The order's shares, as "orderId or type:quantity", in the order they took it. */
    private static String shares(OrderPegs pegs) {
        StringBuilder text = new StringBuilder();
        for (Allocation allocation : pegs.getAllocations()) {
            Object orderId = allocation.slice().getMrpEventTypeId().equals(MrpUnconstrainedPegging.MIN_STOCK)
                    ? MrpUnconstrainedPegging.MIN_STOCK : allocation.slice().identityValue("orderId");
            text.append(text.length() == 0 ? "" : ", ").append(orderId).append(':')
                    .append(allocation.quantity().stripTrailingZeros().toPlainString());
        }
        return text.toString();
    }

    /** What stock on hand covers is pegged to nothing; the order serves only what stock could not. */
    @Test
    public void anOrderServesOnlyWhatStockCouldNot() {
        Ledger ledger = new Ledger();
        Netting netting = new Netting(PRODUCT, qty(10), BigDecimal.ZERO, NOW, ledger);
        BigDecimal classicStock = qty(10);

        netting.demand(salesOrder(ledger, "SO_A", DAY1, 6));
        classicStock = classicStock.subtract(qty(6));
        netting.demand(salesOrder(ledger, "SO_B", DAY2, 10));
        classicStock = classicStock.subtract(qty(10));
        OrderPegs pegs = netting.order(qty(6));
        classicStock = classicStock.add(qty(6));

        assertEquals("SO_B:6", shares(pegs));
        assertEquals(0, classicStock.compareTo(netting.stock()));
    }

    /**
     * An order raised to the reorder quantity serves the later demands with its surplus, first come, until the next
     * order is raised, which serves only what the surplus could not.
     */
    @Test
    public void theReorderSurplusServesTheLaterDemands() {
        Ledger ledger = new Ledger();
        Netting netting = new Netting(PRODUCT, BigDecimal.ZERO, BigDecimal.ZERO, NOW, ledger);

        netting.demand(salesOrder(ledger, "SO_A", DAY1, 5));
        OrderPegs first = netting.order(qty(20));
        netting.demand(salesOrder(ledger, "SO_B", DAY2, 8));
        netting.demand(salesOrder(ledger, "SO_C", DAY3, 10));
        OrderPegs second = netting.order(qty(20));

        assertEquals("SO_A:5, SO_B:8, SO_C:7", shares(first));
        assertEquals("SO_C:3", shares(second));
        // The classic engine's stock: 0 - 5 + 20 - 8 - 10 + 20.
        assertEquals(0, qty(17).compareTo(netting.stock()));
    }

    /** Stock below the minimum at the start: the order serves the demand, then restores the minimum, pegged as such. */
    @Test
    public void anOrderRestoresTheMinimumAfterServingTheDemand() {
        Ledger ledger = new Ledger();
        Netting netting = new Netting(PRODUCT, qty(2), qty(5), NOW, ledger);

        netting.demand(salesOrder(ledger, "SO_A", DAY1, 4));
        // The classic engine orders minimumStock - stockTmp: 5 - (2 - 4).
        OrderPegs pegs = netting.order(qty(7));

        assertEquals("SO_A:4, REQUIRED_MRP:3", shares(pegs));
        assertEquals(0, qty(5).compareTo(netting.stock()));
    }

    /** A receipt while stock is below the minimum restores the minimum before it is held for demand. */
    @Test
    public void aReceiptRestoresTheMinimumFirst() {
        Ledger ledger = new Ledger();
        Netting netting = new Netting(PRODUCT, BigDecimal.ZERO, qty(5), NOW, ledger);

        netting.supply(qty(3));
        netting.demand(salesOrder(ledger, "SO_A", DAY1, 4));
        // 5 - (0 + 3 - 4).
        OrderPegs pegs = netting.order(qty(6));

        assertEquals("SO_A:4, REQUIRED_MRP:2", shares(pegs));
    }

    /** A minimum stock marker with nothing behind it: the order restores the minimum and serves no named demand. */
    @Test
    public void anOrderForTheMinimumAlonePegsTheMinimumStock() {
        Ledger ledger = new Ledger();
        Netting netting = new Netting(PRODUCT, qty(1), qty(4), NOW, ledger);

        netting.demand(ledger.take(PRODUCT, NOW, MrpUnconstrainedPegging.MIN_STOCK, BigDecimal.ZERO));
        OrderPegs pegs = netting.order(qty(10));

        assertEquals("REQUIRED_MRP:3", shares(pegs));
    }

    /**
     * An event holding less than the demands written for its key takes them in order, splitting the last; quantity no
     * demand was written for pegs nothing.
     */
    @Test
    public void anEventTakesItsDemandsInOrderAndSplitsTheLast() {
        Ledger ledger = new Ledger();
        ledger.addDemand(PRODUCT, DAY1, "SALES_ORDER_SHIP", qty(5), order("SO_A"));

        List<Slice> first = ledger.take(PRODUCT, DAY1, "SALES_ORDER_SHIP", qty(3));
        List<Slice> second = ledger.take(PRODUCT, DAY1, "SALES_ORDER_SHIP", qty(4));

        assertEquals(1, first.size());
        assertEquals(0, qty(3).compareTo(first.get(0).getOpen()));
        assertEquals(2, second.size());
        assertEquals(0, qty(2).compareTo(second.get(0).getOpen()));
        assertTrue(first.get(0).getPlanningSequenceNum() == second.get(0).getPlanningSequenceNum(),
                "both parts are the same demand, planned once");
        assertNull(second.get(1).identityValue("orderId"), "the rest pegs nothing");
    }

    /**
     * A component's demand is shared among the demands its parent's order serves, in proportion, with the parent's
     * requirement as their parent; the order's surplus passes down as quantity that pegs nothing.
     */
    @Test
    public void aComponentCarriesTheDemandsOfItsParentsOrder() {
        Ledger ledger = new Ledger();
        Netting netting = new Netting(PRODUCT, qty(0), qty(2), NOW, ledger);
        netting.demand(salesOrder(ledger, "SO_A", DAY1, 6));
        // 2 - (0 - 6) = 8, raised to a reorder quantity of 10: 6 for SO_A, 2 for the minimum, 2 of surplus.
        OrderPegs pegs = netting.order(qty(10));

        pegs.addComponentShares(ledger, new ComponentDemand("PART", DAY1, qty(20)), "REQ_PARENT");
        List<Slice> shares = ledger.take("PART", DAY1, MrpUnconstrainedPegging.COMPONENT_DEMAND, qty(20));

        assertEquals(3, shares.size());
        assertEquals("SO_A", shares.get(0).identityValue("orderId"));
        assertEquals(0, qty(12).compareTo(shares.get(0).getOpen()));
        assertEquals("REQ_PARENT", shares.get(0).getParentRequirementId());
        assertEquals(MrpUnconstrainedPegging.MIN_STOCK, shares.get(1).getMrpEventTypeId());
        assertEquals(0, qty(4).compareTo(shares.get(1).getOpen()));
        assertNull(shares.get(2).identityValue("orderId"), "the surplus pegs nothing");
        assertEquals(0, qty(4).compareTo(shares.get(2).getOpen()));
    }

    /**
     * A requirement that has to start before the run is late for the demands it serves after their date, with the
     * lead time as the constraint, primary on the demand's first late row only; the minimum stock is never late, and
     * two shares of one demand make one row.
     */
    @Test
    public void lateRowsCarryTheLeadTimeAndOnePrimaryPerDemand() {
        Ledger ledger = new Ledger();
        Netting netting = new Netting(PRODUCT, qty(0), qty(1), NOW, ledger);
        ledger.addDemand(PRODUCT, DAY1, "SALES_ORDER_SHIP", qty(2), order("SO_A"));
        ledger.addDemand(PRODUCT, DAY1, "SALES_ORDER_SHIP", qty(3), order("SO_A"));
        netting.demand(ledger.take(PRODUCT, DAY1, "SALES_ORDER_SHIP", qty(5)));
        OrderPegs pegs = netting.order(qty(6));
        // Needed by DAY1, but it should have started two days before the run: it is available two days after DAY1.
        Timestamp start = new Timestamp(NOW.getTime() - 2L * 24 * 60 * 60 * 1000);
        Set<String> primaryTaken = new HashSet<>();

        List<PegRow> rows = MrpUnconstrainedPegging.rowsFor("REQ_1", pegs, "MRP_1", DAY1, start, NOW, primaryTaken);
        List<PegRow> again = MrpUnconstrainedPegging.rowsFor("REQ_2", pegs, "MRP_1", DAY1, start, NOW, primaryTaken);

        assertEquals(2, rows.size(), "one row for SO_A and one for the minimum");
        assertEquals(0, qty(5).compareTo((BigDecimal) rows.get(0).fields().get("quantity")));
        assertEquals("Y", rows.get(0).fields().get("isLate"));
        assertEquals("N", rows.get(0).fields().get("isShort"));
        assertEquals("MRP_CNST_LEAD_TIME", rows.get(0).constraints().get(0).get("constraintReasonEnumId"));
        assertEquals("Y", rows.get(0).constraints().get(0).get("isPrimary"));
        assertEquals("N", rows.get(1).fields().get("isLate"));
        assertTrue(rows.get(1).constraints().isEmpty());
        assertEquals("N",
                again.get(0).constraints().get(0).get("isPrimary"),
                "the same demand late again is not primary twice");
    }

    /**
     * A late requirement records what held it back by how it is supplied: a made one its production lead time, a
     * bought one its supplier's lead time, naming the calendar the lead time is walked through.
     */
    @Test
    public void aLateRequirementIsHeldBackByHowItIsSupplied() {
        Timestamp start = new Timestamp(NOW.getTime() - 2L * 24 * 60 * 60 * 1000);
        Ledger madeLedger = new Ledger();
        Netting made = new Netting(PRODUCT, qty(0), BigDecimal.ZERO, NOW, madeLedger);
        made.demand(salesOrder(madeLedger, "SO_A", DAY1, 4));
        Ledger boughtLedger = new Ledger();
        Netting bought = new Netting(PRODUCT, qty(0), BigDecimal.ZERO, NOW, boughtLedger);
        bought.demand(salesOrder(boughtLedger, "SO_B", DAY1, 4));

        Map<String, Object> madeConstraint = MrpUnconstrainedPegging.rowsFor("REQ_1",
                made.order(qty(4)).suppliedBy(true, null), "MRP_1", DAY1, start, NOW, new HashSet<>())
                .get(0).constraints().get(0);
        Map<String, Object> boughtConstraint = MrpUnconstrainedPegging.rowsFor("REQ_2",
                bought.order(qty(4)).suppliedBy(false, "SUPPLIER"), "MRP_1", DAY1, start, NOW, new HashSet<>())
                .get(0).constraints().get(0);

        assertEquals("MRP_CNST_MFG_LT", madeConstraint.get("constraintReasonEnumId"));
        assertNull(madeConstraint.get("constraintCalendarId"));
        assertEquals("MRP_CNST_LEAD_TIME", boughtConstraint.get("constraintReasonEnumId"));
        assertEquals("SUPPLIER", boughtConstraint.get("constraintCalendarId"));
    }

    /** A requirement that can start in time is late for none of its demands. */
    @Test
    public void aRequirementStartingInTimeIsLateForNone() {
        Ledger ledger = new Ledger();
        Netting netting = new Netting(PRODUCT, qty(0), BigDecimal.ZERO, NOW, ledger);
        netting.demand(salesOrder(ledger, "SO_A", DAY2, 4));
        OrderPegs pegs = netting.order(qty(4));

        List<PegRow> rows = MrpUnconstrainedPegging.rowsFor("REQ_1", pegs, "MRP_1",
                new Timestamp(DAY2.getTime() - 1), DAY1, NOW, new HashSet<>());

        assertEquals("N", rows.get(0).fields().get("isLate"));
        assertTrue(rows.get(0).constraints().isEmpty());
        assertNull(rows.get(0).fields().get("parentRequirementId"));
    }
}
