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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** One shortfall's decision (design §7.7, §7.8, §7.20–7.21, §8.4–8.5), on in-memory sources and plain-day legs. */
public class MrpTransferSearchTests {

    /** Monday 2 March 2026, 08:00 — the reference run date of the cases. */
    private static final Timestamp NOW = Timestamp.valueOf("2026-03-02 08:00:00");
    private static final Timestamp HORIZON = day(30);
    private static final String P = "P";

    private final Map<String, MrpSourceProfile> profiles = new HashMap<>();
    private final Map<String, Integer> daysToShip = new HashMap<>();

    private static Timestamp day(int n) {
        return addDays(NOW, n);
    }

    /** Calendar days, not 24-hour blocks, so a daylight-saving change between two dates moves neither. */
    private static Timestamp addDays(Timestamp from, int n) {
        Calendar c = Calendar.getInstance();
        c.setTime(from);
        c.add(Calendar.DAY_OF_MONTH, n);
        return new Timestamp(c.getTimeInMillis());
    }

    private static BigDecimal q(long n) {
        return BigDecimal.valueOf(n);
    }

    private void source(String facility, long onHand, long floor, int shipDays) {
        profiles.put(facility, new MrpSourceProfile(q(onHand), q(floor), 50, HORIZON));
        daysToShip.put(facility, shipDays);
    }

    /**
     * Plain days: a source with no calendar to walk. Since decision 2026-10-14 (A) a source without a SHIPPING
     * calendar walks the calendar the product's days to ship are counted in, so plain days are left only where there
     * is no calendar at all; the search itself only adds the legs and walks them, whatever the calendar.
     */
    private final MrpTransferSearch.Legs plainDays = new MrpTransferSearch.Legs() {
        @Override
        public int daysToShip(String source, String productId) {
            return daysToShip.getOrDefault(source, 0);
        }

        @Override
        public Timestamp back(String source, String productId, Timestamp from, int shipDays, int transitDays) {
            return addDays(from, -(shipDays + transitDays));
        }

        @Override
        public Timestamp forward(String source, String productId, Timestamp from, int shipDays, int transitDays) {
            return addDays(from, shipDays + transitDays);
        }
    };

    /** Working days Monday to Friday, standing in for a SHIPPING calendar (TCASE-24, TCASE-25). */
    private final MrpTransferSearch.Legs weekdays = new MrpTransferSearch.Legs() {
        @Override
        public int daysToShip(String source, String productId) {
            return daysToShip.getOrDefault(source, 0);
        }

        @Override
        public Timestamp back(String source, String productId, Timestamp from, int shipDays, int transitDays) {
            return walk(from, shipDays + transitDays, -1);
        }

        @Override
        public Timestamp forward(String source, String productId, Timestamp from, int shipDays, int transitDays) {
            return walk(from, shipDays + transitDays, 1);
        }

        private Timestamp walk(Timestamp from, int days, int step) {
            Calendar c = Calendar.getInstance();
            c.setTime(from);
            int left = days;
            while (left > 0) {
                c.add(Calendar.DAY_OF_MONTH, step);
                int dow = c.get(Calendar.DAY_OF_WEEK);
                if (dow != Calendar.SATURDAY && dow != Calendar.SUNDAY) {
                    left--;
                }
            }
            return new Timestamp(c.getTimeInMillis());
        }
    };

    private MrpTransferNetwork network(List<String[]> lanes) {
        MrpTransferNetwork.Rows rows = new MrpTransferNetwork.Rows();
        long seq = 1;
        for (String[] lane : lanes) {
            rows.facilityLanes.add(new MrpTransferNetwork.FacilityLane(lane[0], "S1", seq++,
                    lane[1] == null ? null : new BigDecimal(lane[1]), null));
        }
        return MrpTransferNetwork.of(rows, Collections.emptyList());
    }

    /**
     * The same lanes, but reaching S1 through group lanes: S1 in its own group, each source in a group of its own,
     * one group lane per source in the order given. The facility lanes still carry the transit.
     */
    private MrpTransferNetwork groupNetwork(List<String[]> lanes) {
        MrpTransferNetwork.Rows rows = new MrpTransferNetwork.Rows();
        rows.memberships.add(new MrpTransferNetwork.Membership("DEST", "S1", 1));
        long seq = 1;
        for (String[] lane : lanes) {
            rows.memberships.add(new MrpTransferNetwork.Membership("G_" + lane[0], lane[0], 1));
            rows.groupLanes.add(new MrpTransferNetwork.GroupLane("G_" + lane[0], "DEST", seq));
            rows.facilityLanes.add(new MrpTransferNetwork.FacilityLane(lane[0], "S1", seq++,
                    lane[1] == null ? null : new BigDecimal(lane[1]), null));
        }
        return MrpTransferNetwork.of(rows, Collections.emptyList());
    }

    private MrpTransferSearch search(MrpTransferNetwork network, MrpTransferSearch.Legs legs, boolean residual) {
        return new MrpTransferSearch("S1", network, (s, p) -> profiles.get(s), legs, NOW, HORIZON, residual);
    }

    /** TCASE-20: the first candidate that can cover all of it supplies it; one short of it is passed over. */
    @Test
    public void theFirstCandidateThatCoversTheWholeShortfallSuppliesIt() {
        source("S2", 60, 40, 0);
        source("DC", 200, 50, 1);
        MrpTransferSearch.Decision d = search(network(List.of(new String[] {"S2", "8"}, new String[] {"DC", "2"})),
                plainDays, false).decide(P, q(100), day(10));
        assertEquals(MrpTransferSearch.Kind.TRANSFER, d.getKind());
        assertEquals("DC", d.getSourceFacilityId());
        assertFalse(d.isLate());
        assertEquals(0, q(20).compareTo(profiles.get("S2").spareOn(NOW)));
        assertEquals(0,
                q(50).compareTo(profiles.get("DC").spareOn(day(7))),
                "the claim ships on day 7 and is honoured from then");
    }

    /** TCASE-21: a slow first candidate is remembered, and a later one in time is used. */
    @Test
    public void aCandidateInTimeBeatsASlowerOneListedFirst() {
        source("S2", 110, 10, 0);
        source("DC", 200, 50, 1);
        MrpTransferSearch.Decision d = search(network(List.of(new String[] {"S2", "8"}, new String[] {"DC", "2"})),
                plainDays, false).decide(P, q(100), day(4));
        assertEquals("DC", d.getSourceFacilityId());
        assertFalse(d.isLate());
        assertEquals(0, q(100).compareTo(profiles.get("S2").spareOn(NOW)));
    }

    /** TCASE-22: when none is in time, the earliest arrival wins, Late, keeping the need date. */
    @Test
    public void whenNoneIsInTimeTheEarliestArrivalWins() {
        source("S2", 110, 10, 0);
        source("DC", 200, 50, 1);
        MrpTransferSearch.Decision d = search(network(List.of(new String[] {"S2", "8"}, new String[] {"DC", "2"})),
                plainDays, false).decide(P, q(100), day(1));
        assertEquals("DC", d.getSourceFacilityId());
        assertTrue(d.isLate());
        assertEquals(day(3), d.getArrivalDate());
        assertEquals(day(1), d.getNeededBy());
    }

    /** Equal late arrivals go to the candidate listed first. */
    @Test
    public void equalLateArrivalsGoToTheOneListedFirst() {
        source("A", 200, 0, 1);
        source("B", 200, 0, 1);
        MrpTransferSearch.Decision d = search(network(List.of(new String[] {"A", "2"}, new String[] {"B", "2"})),
                plainDays, false).decide(P, q(100), NOW);
        assertEquals("A", d.getSourceFacilityId());
    }

    /** TCASE-19: arriving beyond the horizon is no candidate, and reserves nothing. */
    @Test
    public void anArrivalBeyondTheHorizonIsNoCandidate() {
        source("S2", 110, 10, 0);
        MrpTransferSearch.Sources stocked = (f, p) -> profiles.get(f);
        MrpTransferSearch s = new MrpTransferSearch("S1", network(List.<String[]>of(new String[] {"S2", "8"})),
                stocked, plainDays, NOW, day(5), false);
        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, s.decide(P, q(100), day(5)).getKind());
        assertEquals(0, q(100).compareTo(profiles.get("S2").spareOn(NOW)));
    }

    /** TCASE-11: the ship date is the first date the whole quantity can leave, and the arrival follows it. */
    @Test
    public void theShipDateWaitsForTheReceiptThatMakesItPossible() {
        source("DC", 40, 10, 1);
        profiles.get("DC").addReceipt(day(3), q(200));
        MrpTransferSearch.Decision d = search(network(List.<String[]>of(new String[] {"DC", "2"})), plainDays, false)
                .decide(P, q(100), day(4));
        assertEquals(day(3), d.getShipDate());
        assertEquals(day(6), d.getArrivalDate());
        assertTrue(d.isLate());
    }

    /** TCASE-23: days-to-ship and transit add up; neither replaces the other. */
    @Test
    public void theTwoLegsAreAdded() {
        source("DC", 200, 50, 1);
        MrpTransferSearch.Decision d = search(network(List.<String[]>of(new String[] {"DC", "2"})), plainDays, false)
                .decide(P, q(100), day(10));
        assertEquals(day(7), d.getShipDate());
        assertEquals(day(10), d.getArrivalDate());
    }

    /** TCASE-26: a ship-by date before the run is held at the run, and the transfer is Late. */
    @Test
    public void aShipDateIsNeverBeforeTheRun() {
        source("DC", 200, 50, 1);
        MrpTransferSearch.Decision d = search(network(List.<String[]>of(new String[] {"DC", "2"})), plainDays, false)
                .decide(P, q(40), day(1));
        assertEquals(NOW, d.getShipDate());
        assertTrue(d.isLate());
        assertEquals(day(1), d.getNeededBy());
    }

    /**
     * An overdue demand is needed now, not on its past date, and so is an undated one
     * (minimum stock). The need date is the transfer's ideal date and what its lateness is measured against.
     */
    @Test
    public void anOverdueOrUndatedNeedIsNeededNow() {
        source("DC", 200, 50, 1);
        MrpTransferSearch s = search(network(List.<String[]>of(new String[] {"DC", "2"})), plainDays, false);
        MrpTransferSearch.Decision overdue = s.decide(P, q(40), day(-5));
        assertEquals(NOW, overdue.getNeededBy());
        assertEquals(NOW, overdue.getShipDate());
        assertEquals(day(3), overdue.getArrivalDate());
        assertTrue(overdue.isLate());
        MrpTransferSearch.Decision undated = s.decide(P, q(40), null);
        assertEquals(NOW, undated.getNeededBy());
        assertTrue(undated.isLate());
    }

    /** With no legs at all, a need already past arrives now, which is when it is needed: not late. */
    @Test
    public void anOverdueNeedWithNoLegsIsNotLate() {
        source("DC", 200, 50, 0);
        MrpTransferSearch.Decision d = search(network(List.<String[]>of(new String[] {"DC", "0"})), plainDays, false)
                .decide(P, q(40), day(-5));
        assertEquals(NOW, d.getArrivalDate());
        assertFalse(d.isLate());
    }

    /** TCASE-24/25: through a working calendar the legs skip the weekend. */
    @Test
    public void theLegsWalkTheSourcesWorkingDays() {
        source("DC", 200, 50, 1);
        MrpTransferSearch.Decision d = search(network(List.<String[]>of(new String[] {"DC", "2"})), weekdays, false)
                .decide(P, q(40), day(2));
        assertEquals(NOW, d.getShipDate());
        assertEquals(day(3), d.getArrivalDate());
        assertTrue(d.isLate());
        MrpTransferSearch.Decision friday = search(network(List.<String[]>of(new String[] {"DC", "2"})), weekdays,
                false).decide(P, q(40), day(9));
        assertEquals(day(4), friday.getShipDate());
        assertEquals(day(9), friday.getArrivalDate());
    }

    /**
     * The legs are walked for the product shipped: without a SHIPPING calendar a source counts a product's days in
     * that product's own calendar (decision 2026-10-14, A), so one source can walk weekdays for one product and plain
     * days for another.
     */
    @Test
    public void theLegsAreWalkedForTheProductShipped() {
        source("DC", 200, 50, 1);
        MrpTransferSearch.Legs byProduct = new MrpTransferSearch.Legs() {
            @Override
            public int daysToShip(String source, String productId) {
                return daysToShip.getOrDefault(source, 0);
            }

            @Override
            public Timestamp back(String source, String productId, Timestamp from, int shipDays, int transitDays) {
                return P.equals(productId) ? weekdays.back(source, productId, from, shipDays, transitDays)
                        : addDays(from, -(shipDays + transitDays));
            }

            @Override
            public Timestamp forward(String source, String productId, Timestamp from, int shipDays, int transitDays) {
                return P.equals(productId) ? weekdays.forward(source, productId, from, shipDays, transitDays)
                        : addDays(from, shipDays + transitDays);
            }
        };
        // Three days of legs before Wednesday day 9: the Friday before through weekdays, the Sunday in plain days.
        MrpTransferSearch.Decision weekdaysFor = search(network(List.<String[]>of(new String[] {"DC", "2"})),
                byProduct, false).decide(P, q(40), day(9));
        assertEquals(day(4), weekdaysFor.getShipDate());
        assertEquals(day(9), weekdaysFor.getArrivalDate());
        MrpTransferSearch.Decision plainFor = search(network(List.<String[]>of(new String[] {"DC", "2"})),
                byProduct, false).decide("Q", q(40), day(9));
        assertEquals(day(6), plainFor.getShipDate());
        assertEquals(day(9), plainFor.getArrivalDate());
    }

    /** TCASE-28/51: no candidate covers it whole, and nothing is claimed. */
    @Test
    public void noPartTransferWhenNoCandidateCoversTheWhole() {
        source("S2", 60, 40, 0);
        source("DC", 40, 10, 1);
        MrpTransferSearch.Decision d = search(network(List.of(new String[] {"S2", "8"}, new String[] {"DC", "2"})),
                plainDays, false).decide(P, q(100), day(10));
        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, d.getKind());
        assertEquals(0, q(30).compareTo(profiles.get("DC").spareOn(NOW)));
    }

    /** TCASE-60/61: with the remainder sent to a source, the last candidate takes the whole shortfall. */
    @Test
    public void theRemainderGoesWholeToTheLastCandidate() {
        source("S2", 50, 40, 0);
        source("DC", 60, 50, 1);
        source("PLANT", 55, 0, 0);
        MrpTransferSearch.Decision d = search(groupNetwork(List.of(new String[] {"S2", "8"},
                new String[] {"DC", "2"}, new String[] {"PLANT", "5"})), plainDays, true).decide(P, q(60), day(10));
        assertEquals(MrpTransferSearch.Kind.RESIDUAL, d.getKind());
        assertEquals("PLANT", d.getSourceFacilityId());
        assertEquals(0, q(60).compareTo(d.getQuantity()));
        assertEquals(day(5), d.getShipDate());
    }

    /** §7.21: a candidate that does not stock the product is no last source. */
    @Test
    public void theLastSourceMustStockTheProduct() {
        source("DC", 40, 10, 1);
        MrpTransferSearch.Decision d = search(groupNetwork(List.of(new String[] {"DC", "2"},
                new String[] {"PLANT", "5"})), plainDays, true).decide(P, q(100), day(10));
        assertEquals(MrpTransferSearch.Kind.RESIDUAL, d.getKind());
        assertEquals("DC", d.getSourceFacilityId());
    }

    /** TCASE-67: with no candidate at all, the shortfall stays at the destination and the run says why. */
    @Test
    public void withNoCandidateTheShortfallStaysAndIsReported() {
        MrpTransferSearch s = search(groupNetwork(List.<String[]>of(new String[] {"DC", "2"})), plainDays, true);
        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, s.decide(P, q(100), day(10)).getKind());
        assertTrue(s.reports().stream().anyMatch(r -> "ManufacturingMrpTransferNoCandidate".equals(r.label())));
    }

    /**
     * No chains: a destination on its own facility lanes never sends a residual, even under a rule
     * sending the remainder to a source. What no lane covers whole is made or bought there, nothing is claimed, and
     * nothing is reported - it is the behaviour of MRP_RESID_DEST.
     */
    @Test
    public void aFacilityLaneDestinationNeverSendsAResidual() {
        source("DC", 40, 10, 1);
        source("PLANT", 55, 0, 0);
        MrpTransferSearch s = search(network(List.of(new String[] {"DC", "2"}, new String[] {"PLANT", "5"})),
                plainDays, true);
        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, s.decide(P, q(100), day(10)).getKind());
        assertEquals(0, q(55).compareTo(profiles.get("PLANT").spareOn(NOW)), "nothing claimed at the last candidate");
        assertTrue(s.reports().isEmpty());
        assertEquals(MrpTransferSearch.Kind.TRANSFER,
                s.decide(P, q(30), day(10)).getKind(),
                "a whole transfer is still taken from its own lanes");
    }

    /** The same lanes reached through group lanes still send the remainder, whole, to the last candidate. */
    @Test
    public void aGroupLaneDestinationStillSendsAResidual() {
        source("DC", 40, 10, 1);
        source("PLANT", 55, 0, 0);
        MrpTransferSearch.Decision d = search(groupNetwork(List.of(new String[] {"DC", "2"},
                new String[] {"PLANT", "5"})), plainDays, true).decide(P, q(100), day(10));
        assertEquals(MrpTransferSearch.Kind.RESIDUAL, d.getKind());
        assertEquals("PLANT", d.getSourceFacilityId());
    }

    /** TCASE-53: a transfer claims what it takes, so the next shortfall sees less. */
    @Test
    public void aTransferClaimsWhatItTakes() {
        source("DC", 200, 50, 1);
        MrpTransferSearch s = search(network(List.<String[]>of(new String[] {"DC", "2"})), plainDays, false);
        assertEquals(MrpTransferSearch.Kind.TRANSFER, s.decide(P, q(100), day(10)).getKind());
        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, s.decide(P, q(100), day(10)).getKind());
    }

    /**
     * Nothing already claimed is promised again: two shortfalls at one destination in one run. The first, a sales order needed
     * on day 10, claims the DC's spare 100 shipping on day 7; the second, the minimum stock needed now, asks to ship
     * now - earlier than the claim - and still cannot have the stock the first one claimed.
     */
    @Test
    public void aLaterShortfallNeedingEarlierCannotTakeWhatTheFirstClaimed() {
        source("DC", 150, 50, 1);
        MrpTransferSearch s = search(network(List.<String[]>of(new String[] {"DC", "2"})), plainDays, false);
        MrpTransferSearch.Decision salesOrder = s.decide(P, q(100), day(10));
        assertEquals(MrpTransferSearch.Kind.TRANSFER, salesOrder.getKind());
        assertEquals(day(7), salesOrder.getShipDate());
        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, s.decide(P, q(100), null).getKind());
        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, s.decide(P, q(1), null).getKind());
    }

    /** In-memory sources where the facilities named do not plan transfer requirements under their own rule. */
    private MrpTransferSearch.Sources notPlanningTransfers(Set<String> notPlanning) {
        return new MrpTransferSearch.Sources() {
            @Override
            public MrpSourceProfile profile(String source, String productId) {
                return profiles.get(source);
            }

            @Override
            public boolean plansTransferRequirements(String source) {
                return !notPlanning.contains(source);
            }
        };
    }

    /**
     * Decision 9: a source whose ladder leaves out transfer requirements is no transfer candidate, however much it can
     * spare. The next candidate supplies the shortfall, nothing is claimed on the one passed over, and the run says
     * once why that lane was not used.
     */
    @Test
    public void aSourceThatDoesNotPlanTransferRequirementsIsNoTransferCandidate() {
        source("S2", 500, 0, 0);
        source("DC", 200, 50, 1);
        MrpTransferSearch s = new MrpTransferSearch("S1", network(List.of(new String[] {"S2", "1"},
                new String[] {"DC", "2"})), notPlanningTransfers(Set.of("S2")), plainDays, NOW, HORIZON, false);

        MrpTransferSearch.Decision d = s.decide(P, q(100), day(10));
        s.decide(P, q(10), day(10));

        assertEquals(MrpTransferSearch.Kind.TRANSFER, d.getKind());
        assertEquals("DC", d.getSourceFacilityId());
        assertEquals(0, q(500).compareTo(profiles.get("S2").spareOn(NOW)), "nothing claimed on the source passed over");
        assertEquals(1, s.reports().stream().filter(r -> "ManufacturingMrpTransferSourceNotPlanning".equals(r.label())
                && "S2".equals(r.params().get("facilityId"))).count());
    }

    /** Nor is it a residual candidate: the remainder goes whole to the last candidate that plans transfer requirements. */
    @Test
    public void aSourceThatDoesNotPlanTransferRequirementsIsNoResidualCandidate() {
        source("DC", 40, 10, 1);
        source("PLANT", 55, 0, 0);
        MrpTransferSearch s = new MrpTransferSearch("S1", groupNetwork(List.of(new String[] {"DC", "2"},
                new String[] {"PLANT", "5"})), notPlanningTransfers(Set.of("PLANT")), plainDays, NOW, HORIZON, true);

        MrpTransferSearch.Decision d = s.decide(P, q(100), day(10));

        assertEquals(MrpTransferSearch.Kind.RESIDUAL, d.getKind());
        assertEquals("DC", d.getSourceFacilityId());
        assertEquals(0, q(55).compareTo(profiles.get("PLANT").spareOn(NOW)));
    }

    /** With the only candidate passed over, the shortfall is made or bought at the destination, as with none. */
    @Test
    public void withEveryCandidatePassedOverTheShortfallStaysAtTheDestination() {
        source("PLANT", 500, 0, 0);
        MrpTransferSearch s = new MrpTransferSearch("S1", groupNetwork(List.<String[]>of(new String[] {"PLANT", "5"})),
                notPlanningTransfers(Set.of("PLANT")), plainDays, NOW, HORIZON, true);

        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, s.decide(P, q(100), day(10)).getKind());
        assertEquals(0, q(500).compareTo(profiles.get("PLANT").spareOn(NOW)));
        assertTrue(s.reports().stream().anyMatch(r -> "ManufacturingMrpTransferNoCandidate".equals(r.label())));
    }

    /** TCASE-6, T15: a pair with no transit is used at zero carriage, and reported once. */
    @Test
    public void aPairWithNoTransitIsUsedAtZeroAndReported() {
        source("DC", 200, 50, 1);
        MrpTransferSearch s = search(network(List.<String[]>of(new String[] {"DC", null})), plainDays, false);
        MrpTransferSearch.Decision d = s.decide(P, q(10), day(10));
        assertEquals(day(9), d.getShipDate());
        s.decide(P, q(10), day(10));
        assertEquals(1, s.reports().stream().filter(r -> "ManufacturingMrpTransferNoTransit".equals(r.label()))
                .count());
    }

    // ---- what the pegging records as a transfer constraint (decision 2026-10-28, ruling 7) ---------------------

    /** A transfer in time held nothing back. */
    @Test
    public void aTransferInTimeIsNoConstraint() {
        source("DC", 200, 50, 1);
        MrpTransferSearch.Decision d = search(network(List.<String[]>of(new String[] {"DC", "2"})), plainDays, false)
                .decide(P, q(100), day(10));
        assertEquals(MrpTransferSearch.Kind.TRANSFER, d.getKind());
        assertFalse(d.heldBack());
    }

    /** The transit making it arrive after the need is a transfer constraint. */
    @Test
    public void aTransferArrivingLateIsAConstraint() {
        source("DC", 200, 50, 1);
        MrpTransferSearch.Decision d = search(network(List.<String[]>of(new String[] {"DC", "2"})), plainDays, false)
                .decide(P, q(100), day(1));
        assertTrue(d.isLate());
        assertTrue(d.heldBack());
    }

    /** Lanes whose sources could not spare it whole: the residual sent to the last of them is a constraint. */
    @Test
    public void aResidualNoSourceCouldSpareIsAConstraint() {
        source("S2", 50, 40, 0);
        source("PLANT", 55, 0, 0);
        MrpTransferSearch.Decision d = search(groupNetwork(List.of(new String[] {"S2", "8"},
                new String[] {"PLANT", "5"})), plainDays, true).decide(P, q(60), day(10));
        assertEquals(MrpTransferSearch.Kind.RESIDUAL, d.getKind());
        assertTrue(d.heldBack());
    }

    /**
     * Lanes whose sources cannot spare it whole, and the remainder kept at the destination (MRP_RESID_DEST, or the
     * destination's own facility lanes): it is made or bought here, which is no transfer constraint (ruling 9).
     */
    @Test
    public void aShortfallKeptAtTheDestinationThoughLanesExistIsNoTransferConstraint() {
        source("DC", 40, 10, 1);
        source("PLANT", 55, 0, 0);
        MrpTransferSearch.Decision residDest = search(groupNetwork(List.of(new String[] {"DC", "2"},
                new String[] {"PLANT", "5"})), plainDays, false).decide(P, q(100), day(10));
        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, residDest.getKind());
        assertFalse(residDest.heldBack());
        MrpTransferSearch.Decision ownLanes = search(network(List.of(new String[] {"DC", "2"},
                new String[] {"PLANT", "5"})), plainDays, true).decide(P, q(100), day(10));
        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, ownLanes.getKind());
        assertFalse(ownLanes.heldBack());
    }

    /** Until its source plans it, a residual is short at the destination for its whole quantity. */
    @Test
    public void aResidualIsShortAtTheDestinationUntilItsSourcePlansIt() {
        source("DC", 40, 10, 1);
        source("PLANT", 55, 0, 0);
        MrpTransferSearch.Decision d = search(groupNetwork(List.of(new String[] {"DC", "2"},
                new String[] {"PLANT", "5"})), plainDays, true).decide(P, q(100), day(10));
        MrpConstrainedPlanner.SupplyOrder residual = MrpConstrainedPlanner.SupplyOrder.transfer(P, d);
        assertTrue(residual.isResidual());
        assertEquals(0, q(100).compareTo(residual.getUnmetQuantity()));
    }

    /** With no lane, nothing is transferred: the product is made or bought here, which is no transfer constraint. */
    @Test
    public void noLaneIsNoTransferConstraint() {
        MrpTransferSearch.Decision d = search(network(List.of()), plainDays, true).decide(P, q(100), day(10));
        assertEquals(MrpTransferSearch.Kind.MAKE_OR_BUY, d.getKind());
        assertFalse(d.heldBack());
    }

    /** A destination honouring the planning time fences, with the lane's fence ending on the day given. */
    private MrpTransferSearch fenced(MrpTransferSearch search, String source, int fenceEndDay) {
        MrpTimeFence.Fence fence = new MrpTimeFence.Fence(day(fenceEndDay), null);
        search.honourTransferFences(facility -> source.equals(facility) ? fence : null);
        return search;
    }

    /**
     * Time fences, CASE-7: a transfer that would ship at once ships at the end of its lane's fence instead, arrives
     * that much later, Late, and names the fence; without the fence it would have been on time.
     */
    @Test
    public void aTransferShipsNoEarlierThanItsSourcesFence() {
        source("DC", 200, 50, 0);
        MrpTransferSearch.Decision d = fenced(search(network(List.<String[]>of(new String[] {"DC", "1"})), plainDays,
                false), "DC", 2).decide(P, q(100), day(1));
        assertEquals(MrpTransferSearch.Kind.TRANSFER, d.getKind());
        assertEquals(day(2), d.getShipDate());
        assertEquals(day(3), d.getArrivalDate());
        assertTrue(d.isLate());
        assertEquals(day(2), d.getTimeFence().end());
        assertTrue(d.heldBack());
        assertFalse(d.heldBackWithoutFence(), "on time without the fence");
    }

    /** Time fences, CASE-3: a transfer shipping after the fence ends anyway is not held back by it. */
    @Test
    public void aTransferShippingAfterTheFenceIsNotTouched() {
        source("DC", 200, 50, 0);
        MrpTransferSearch.Decision d = fenced(search(network(List.<String[]>of(new String[] {"DC", "1"})), plainDays,
                false), "DC", 2).decide(P, q(100), day(10));
        assertEquals(day(9), d.getShipDate());
        assertFalse(d.isLate());
        assertNull(d.getTimeFence());
    }

    /** Time fences, CASE-11: a destination not honouring them ships as before, and so does a source with none. */
    @Test
    public void withoutTheFencesATransferShipsAsBefore() {
        source("DC", 200, 50, 0);
        MrpTransferSearch.Decision d = search(network(List.<String[]>of(new String[] {"DC", "1"})), plainDays, false)
                .decide(P, q(40), day(1));
        assertEquals(NOW, d.getShipDate());
        assertFalse(d.isLate());
        assertNull(d.getTimeFence());
        MrpTransferSearch.Decision other = fenced(search(network(List.<String[]>of(new String[] {"DC", "1"})),
                plainDays, false), "PLANT", 2).decide(P, q(40), day(1));
        assertEquals(NOW, other.getShipDate());
        assertNull(other.getTimeFence());
    }

    /** Time fences: a transfer late without the fence too is held back by both its legs and the fence. */
    @Test
    public void aTransferLateAnywayIsHeldBackByBoth() {
        source("DC", 200, 50, 0);
        MrpTransferSearch.Decision d = fenced(search(network(List.<String[]>of(new String[] {"DC", "1"})), plainDays,
                false), "DC", 2).decide(P, q(100), NOW);
        assertEquals(day(2), d.getShipDate());
        assertTrue(d.isLate());
        assertEquals(day(2), d.getTimeFence().end());
        assertTrue(d.heldBackWithoutFence());
    }

    /** Time fences: a residual sent to a source ships no earlier than the fence of its lane either. */
    @Test
    public void aResidualShipsNoEarlierThanItsSourcesFence() {
        source("S2", 50, 40, 0);
        source("PLANT", 55, 0, 0);
        MrpTransferSearch.Decision d = fenced(search(groupNetwork(List.of(new String[] {"S2", "8"},
                new String[] {"PLANT", "5"})), plainDays, true), "PLANT", 7).decide(P, q(60), day(10));
        assertEquals(MrpTransferSearch.Kind.RESIDUAL, d.getKind());
        assertEquals("PLANT", d.getSourceFacilityId());
        assertEquals(day(7), d.getShipDate());
        assertEquals(day(12), d.getArrivalDate());
        assertTrue(d.isLate());
        assertEquals(day(7), d.getTimeFence().end());
        assertTrue(d.heldBackWithoutFence(), "a residual is held back by its transfer whatever the fence");
    }
}
