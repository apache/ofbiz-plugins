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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;

import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.DemandPlan;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.SupplyOrder;
import org.junit.jupiter.api.Test;

/**
 * When a source's plan lets a residual leave: the date it was planned for, or later
 * when the plan has the goods later.
 */
public class MrpResidualShipDateTests {

    private static final Timestamp NOW = Timestamp.valueOf("2026-03-02 08:00:00");
    private static final String P = "P";

    private static Timestamp day(int n) {
        Calendar c = Calendar.getInstance();
        c.setTime(NOW);
        c.add(Calendar.DAY_OF_MONTH, n);
        return new Timestamp(c.getTimeInMillis());
    }

    private static DemandPlan plan(List<SupplyOrder> supply, Timestamp firmSupplyArrival) {
        return new DemandPlan(P, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, false, false,
                new MrpConstrainedPlanner.Binding(null, null), supply, Collections.emptyList(), Collections.emptyMap(),
                firmSupplyArrival);
    }

    /** A product the source can serve from stock on hand leaves on the date it was planned for. */
    @Test
    public void servedFromStockLeavesWhenPlanned() {
        assertEquals(day(2), MrpConstrainedService.readyToShip(plan(Collections.emptyList(), null), day(2)));
    }

    /** Netted against firm supply landing later, it leaves when that supply lands. */
    @Test
    public void firmSupplyLandingLaterHoldsItBack() {
        assertEquals(day(6), MrpConstrainedService.readyToShip(plan(Collections.emptyList(), day(6)), day(2)));
        assertEquals(day(2),
                MrpConstrainedService.readyToShip(plan(Collections.emptyList(), day(1)), day(2)),
                "supply already there by then changes nothing");
    }

    /**
     * The horizon judges a transfer requirement at its source by when it must leave, not by when its
     * destination needs it; any other demand by its own date.
     */
    @Test
    public void theHorizonJudgesATransferByItsShipDate() {
        MrpConstrainedService.Demand transfer = MrpConstrainedService.Demand.transferRequirement(P, BigDecimal.TEN,
                day(40), day(25), "R1", "STORE", false, true);
        assertEquals(day(25), MrpConstrainedService.horizonDate(transfer));
        MrpConstrainedService.Demand salesOrder = new MrpConstrainedService.Demand(P, BigDecimal.TEN, day(40),
                "SALES_ORDER_SHIP", "SO-1", MrpConstrainedService.Demand.PRIORITY_SALES_ORDER);
        assertEquals(day(40), MrpConstrainedService.horizonDate(salesOrder));
    }

    /**
     * An undated residual proposed earlier in the run was clamped to the destination's moment; the
     * source, running a little later, plans it from that stored start rather than its own moment, so a residual
     * served from stock keeps its dates. An approved one, or one with no start, is clamped to the source's moment.
     */
    @Test
    public void aResidualProposedInTheRunIsFlooredAtItsStoredStart() {
        Timestamp destinationNow = NOW;
        Timestamp sourceNow = new Timestamp(NOW.getTime() + 5_000L);
        Timestamp walkedBack = day(-3);
        assertEquals(destinationNow, MrpConstrainedService.residualShipBy(walkedBack, destinationNow, true,
                sourceNow));
        assertEquals(day(4), MrpConstrainedService.residualShipBy(day(4),
                destinationNow, true, sourceNow),
                "a later need is still met on time");
        assertEquals(sourceNow, MrpConstrainedService.residualShipBy(walkedBack, destinationNow, false, sourceNow));
        assertEquals(sourceNow, MrpConstrainedService.residualShipBy(walkedBack, null, true, sourceNow));
    }

    /**
     * No chains: the product of a residual received from a destination - approved or proposed in the run - is not
     * searched for transfer; a surplus transfer and every demand of the facility's own search their product.
     *
     * <p>Narrowed from "a received residual is planned without the transfer search": only the residual's own product
     * is left out, and the components its plan explodes are searched (decision 2026-10-09, item 10).</p>
     */
    @Test
    public void onlyAReceivedResidualsOwnProductIsNotSearched() {
        assertFalse(MrpConstrainedService.searchesOwnProduct(residual("R1", true)));
        assertFalse(MrpConstrainedService.searchesOwnProduct(residual("R2", false)), "an approved residual too");
        assertTrue(MrpConstrainedService.searchesOwnProduct(MrpConstrainedService.Demand.transferRequirement(P,
                BigDecimal.TEN, day(5), NOW, "R3", "STORE", true, false)));
        assertTrue(MrpConstrainedService.searchesOwnProduct(salesOrder()));
        assertTrue(MrpConstrainedService.searchesOwnProduct(
                new MrpConstrainedService.Demand(P, BigDecimal.TEN, null)),
                "minimum stock");
    }

    /** A facility that receives a residual never sends the residual's own product on (decision 2026-10-09, item 7). */
    @Test
    public void aReceivedResidualsOwnProductIsNeverSearched() {
        for (boolean proposedInRun : new boolean[] {true, false}) {
            assertFalse(MrpConstrainedPlanner.searchesLevel(0,
                    MrpConstrainedService.searchesOwnProduct(residual("R1", proposedInRun))));
        }
    }

    /**
     * The components a received residual's plan explodes are searched from this facility's own lanes like any other
     * component (decision 2026-10-09, item 10).
     */
    @Test
    public void aReceivedResidualsExplodedComponentsAreSearched() {
        boolean ownProduct = MrpConstrainedService.searchesOwnProduct(residual("R1", true));
        assertTrue(MrpConstrainedPlanner.searchesLevel(1, ownProduct), "a component");
        assertTrue(MrpConstrainedPlanner.searchesLevel(2, ownProduct), "a component's component");
    }

    /** Any other demand searches every level of its plan, its own product included. */
    @Test
    public void anyOtherDemandSearchesEveryLevel() {
        boolean ownProduct = MrpConstrainedService.searchesOwnProduct(salesOrder());
        assertTrue(MrpConstrainedPlanner.searchesLevel(0, ownProduct));
        assertTrue(MrpConstrainedPlanner.searchesLevel(1, ownProduct));
    }

    private static MrpConstrainedService.Demand residual(String requirementId, boolean proposedInRun) {
        return MrpConstrainedService.Demand.transferRequirement(P, BigDecimal.TEN, day(5), NOW, requirementId,
                "STORE", false, proposedInRun);
    }

    private static MrpConstrainedService.Demand salesOrder() {
        return new MrpConstrainedService.Demand(P, BigDecimal.TEN, day(5), "SALES_ORDER_SHIP", "SO-1",
                MrpConstrainedService.Demand.PRIORITY_SALES_ORDER);
    }

    /** Brought in itself from another facility, it leaves when that transfer arrives. */
    @Test
    public void itsOwnSupplyArrivingLaterHoldsItBack() {
        MrpSourceProfile dc = new MrpSourceProfile(BigDecimal.valueOf(100), BigDecimal.ZERO, 50, day(30));
        MrpTransferNetwork.Rows rows = new MrpTransferNetwork.Rows();
        rows.facilityLanes.add(new MrpTransferNetwork.FacilityLane("DC", "PLANT", 1L, BigDecimal.valueOf(5), null));
        MrpTransferSearch.Legs plainDays = new MrpTransferSearch.Legs() {
            @Override
            public int daysToShip(String source, String productId) {
                return 0;
            }

            @Override
            public Timestamp back(String source, String productId, Timestamp from, int shipDays, int transitDays) {
                return new Timestamp(from.getTime() - (shipDays + transitDays) * 86_400_000L);
            }

            @Override
            public Timestamp forward(String source, String productId, Timestamp from, int shipDays, int transitDays) {
                return new Timestamp(from.getTime() + (shipDays + transitDays) * 86_400_000L);
            }
        };
        MrpTransferSearch.Decision inbound = new MrpTransferSearch("PLANT", MrpTransferNetwork.of(rows,
                Collections.emptyList()), (s, p) -> dc, plainDays, NOW, day(30), false).decide(P, BigDecimal.TEN, NOW);
        SupplyOrder transfer = SupplyOrder.transfer(P, inbound);
        SupplyOrder otherProduct = SupplyOrder.transfer("OTHER", inbound);

        assertEquals(inbound.getArrivalDate(), MrpConstrainedService.readyToShip(
                plan(List.of(transfer), null), NOW));
        assertEquals(NOW, MrpConstrainedService.readyToShip(
                plan(List.of(otherProduct), null), NOW),
                "another product's supply does not hold it");
    }
}
