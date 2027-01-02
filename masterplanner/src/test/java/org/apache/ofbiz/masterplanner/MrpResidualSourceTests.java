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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Where a residual goes (decision 2026-10-09, item 11): to the first of the destination's candidates, in lane order,
 * that can make it from its own spare components; otherwise to the last candidate, as before. On in-memory sources,
 * plain-day legs and a skateboard made of a deck and four wheels, the deck made of two veneers.
 */
public class MrpResidualSourceTests {

    /** Monday 2 March 2026, 08:00 — the reference run date of the cases. */
    private static final Timestamp NOW = Timestamp.valueOf("2026-03-02 08:00:00");
    private static final Timestamp HORIZON = day(30);
    private static final String SKATE = "SKATE";
    private static final String DECK = "DECK";
    private static final String WHEEL = "WHEEL";
    private static final String VENEER = "VENEER";
    /** Bought only: no bill of materials. */
    private static final String BUY = "BUY";

    private final Map<String, MrpSourceProfile> profiles = new HashMap<>();
    private final Map<String, Integer> daysToShip = new HashMap<>();
    private final Map<String, Integer> makingDays = new HashMap<>();

    private static Timestamp day(int n) {
        Calendar c = Calendar.getInstance();
        c.setTime(NOW);
        c.add(Calendar.DAY_OF_MONTH, n);
        return new Timestamp(c.getTimeInMillis());
    }

    private static BigDecimal q(long n) {
        return BigDecimal.valueOf(n);
    }

    /** What the source holds of one product: on hand and no floor, the source's rule ranking transfers at 50. */
    private MrpSourceProfile stock(String facility, String productId, long onHand) {
        MrpSourceProfile profile = new MrpSourceProfile(q(onHand), BigDecimal.ZERO, 50, HORIZON);
        profiles.put(facility + "|" + productId, profile);
        daysToShip.putIfAbsent(facility, 0);
        return profile;
    }

    /** A source that stocks the skateboard but has none of it, nor any part, to spare. */
    private void bare(String facility) {
        stock(facility, SKATE, 0);
    }

    /** A source with everything 60 skateboards need: 240 wheels and 120 veneers, no boards and no decks. */
    private void equipped(String facility) {
        stock(facility, SKATE, 0);
        stock(facility, WHEEL, 240);
        stock(facility, VENEER, 120);
    }

    private BigDecimal spare(String facility, String productId) {
        return profiles.get(facility + "|" + productId).spareOn(HORIZON);
    }

    private final MrpTransferSearch.Sources sources = (s, p) -> profiles.get(s + "|" + p);

    private final MrpTransferSearch.Legs plainDays = new MrpTransferSearch.Legs() {
        @Override
        public int daysToShip(String source, String productId) {
            return daysToShip.getOrDefault(source, 0);
        }

        @Override
        public Timestamp back(String source, String productId, Timestamp from, int shipDays, int transitDays) {
            return shift(from, -(shipDays + transitDays));
        }

        @Override
        public Timestamp forward(String source, String productId, Timestamp from, int shipDays, int transitDays) {
            return shift(from, shipDays + transitDays);
        }
    };

    private static Timestamp shift(Timestamp from, int days) {
        Calendar c = Calendar.getInstance();
        c.setTime(from);
        c.add(Calendar.DAY_OF_MONTH, days);
        return new Timestamp(c.getTimeInMillis());
    }

    /** The skateboard's bill of materials, at one board; making a level takes its makingDays whatever the quantity. */
    private final MrpTransferSearch.Making making = new MrpTransferSearch.Making() {
        @Override
        public List<MrpTransferSearch.Part> parts(String productId) {
            if (SKATE.equals(productId)) {
                return List.of(new MrpTransferSearch.Part(SKATE, null, 0, q(1), true),
                        new MrpTransferSearch.Part(DECK, SKATE, 1, q(1), true),
                        new MrpTransferSearch.Part(WHEEL, SKATE, 1, q(4), false),
                        new MrpTransferSearch.Part(VENEER, DECK, 2, q(2), false));
            }
            return List.of(new MrpTransferSearch.Part(productId, null, 0, q(1), false));
        }

        @Override
        public Timestamp madeBy(String productId, BigDecimal quantity, Timestamp start) {
            return shift(start, makingDays.getOrDefault(productId, 0));
        }
    };

    /** The candidates reach S1 through group lanes, in the order given, each with the transit given. */
    private MrpTransferNetwork lanes(Object... sourceAndTransit) {
        MrpTransferNetwork.Rows rows = new MrpTransferNetwork.Rows();
        rows.memberships.add(new MrpTransferNetwork.Membership("DEST", "S1", 1));
        long seq = 1;
        for (int i = 0; i < sourceAndTransit.length; i += 2) {
            String source = (String) sourceAndTransit[i];
            rows.memberships.add(new MrpTransferNetwork.Membership("G_" + source, source, 1));
            rows.groupLanes.add(new MrpTransferNetwork.GroupLane("G_" + source, "DEST", seq));
            rows.facilityLanes.add(new MrpTransferNetwork.FacilityLane(source, "S1", seq++,
                    BigDecimal.valueOf((Integer) sourceAndTransit[i + 1]), null));
        }
        return MrpTransferNetwork.of(rows, Collections.emptyList());
    }

    private MrpTransferSearch search(MrpTransferNetwork network) {
        return new MrpTransferSearch("S1", network, sources, plainDays, NOW, HORIZON, true, making);
    }

    /** The first candidate in lane order with every component spare takes the residual, not the last one. */
    @Test
    public void theFirstCandidateWithEveryComponentSpareTakesTheResidual() {
        bare("A");
        equipped("B");
        equipped("C");
        MrpTransferSearch.Decision d = search(lanes("A", 2, "B", 2, "C", 2)).decide(SKATE, q(60), day(10));
        assertEquals(MrpTransferSearch.Kind.RESIDUAL, d.getKind());
        assertEquals("B", d.getSourceFacilityId());
        assertEquals(0, q(60).compareTo(d.getQuantity()));
        assertFalse(d.isLate());
        assertEquals(day(8), d.getShipDate(), "ships when it must leave to arrive by the need date");
        assertEquals(day(10), d.getArrivalDate());
        assertEquals(0, BigDecimal.ZERO.compareTo(spare("B", WHEEL)), "the wheels are claimed");
        assertEquals(0, BigDecimal.ZERO.compareTo(spare("B", VENEER)), "the veneers are claimed");
        assertEquals(0, q(240).compareTo(spare("C", WHEEL)), "nothing claimed on the candidate after it");
    }

    /** A candidate short of one component at a lower level - veneer, under the deck - is skipped. */
    @Test
    public void aCandidateShortOfAComponentAtALowerLevelIsSkipped() {
        equipped("A");
        stock("A", VENEER, 119);
        equipped("B");
        bare("C");
        MrpTransferSearch.Decision d = search(lanes("A", 2, "B", 2, "C", 2)).decide(SKATE, q(60), day(10));
        assertEquals("B", d.getSourceFacilityId());
        assertEquals(0, q(240).compareTo(spare("A", WHEEL)), "nothing claimed on the candidate skipped");
    }

    /**
     * A sub-assembly is netted first and only what is still missing is made from its own components: 20 decks spare
     * and veneers for the other 40 qualify, with no veneer to spare beyond that.
     */
    @Test
    public void aSubAssemblyCoveredByItsOwnComponentsQualifies() {
        stock("A", SKATE, 0);
        stock("A", WHEEL, 240);
        stock("A", DECK, 20);
        stock("A", VENEER, 80);
        bare("B");
        MrpTransferSearch.Decision d = search(lanes("A", 2, "B", 2)).decide(SKATE, q(60), day(10));
        assertEquals("A", d.getSourceFacilityId());
        assertEquals(0, BigDecimal.ZERO.compareTo(spare("A", DECK)));
        assertEquals(0, BigDecimal.ZERO.compareTo(spare("A", VENEER)));
        assertEquals(0, BigDecimal.ZERO.compareTo(spare("A", WHEEL)));
    }

    /**
     * Timing as in the stock search: components ready, then making, then the legs. A, listed first, has its wheels
     * only on day 7 and would be late; B, whose wheels land on day 2, makes in a day, ships on day 3 and is in time.
     */
    @Test
    public void aCandidateInTimeBeatsALateOneListedFirst() {
        lateWheelsAtAEarlyWheelsAtB();
        MrpTransferSearch.Decision d = search(lanes("A", 1, "B", 2, "C", 2)).decide(SKATE, q(60), day(5));
        assertEquals("B", d.getSourceFacilityId());
        assertFalse(d.isLate());
        assertEquals(day(3), d.getShipDate());
        assertEquals(day(5), d.getArrivalDate());
        assertEquals(0, q(240).compareTo(spare("A", WHEEL)), "nothing claimed on the late candidate");
    }

    /** When none can deliver in time, the earliest delivery takes the residual, Late, keeping the need date. */
    @Test
    public void whenNoneIsInTimeTheEarliestDeliveryTakesItLate() {
        lateWheelsAtAEarlyWheelsAtB();
        MrpTransferSearch.Decision d = search(lanes("A", 1, "B", 2, "C", 2)).decide(SKATE, q(60), day(1));
        assertEquals("B", d.getSourceFacilityId());
        assertTrue(d.isLate());
        assertEquals(day(3), d.getShipDate(), "wheels on day 2, made by day 3");
        assertEquals(day(5), d.getArrivalDate());
        assertEquals(day(1), d.getNeededBy());
    }

    /** A's wheels land on day 7 (it ships on day 8, arriving on day 9), B's on day 2; a board takes a day to make. */
    private void lateWheelsAtAEarlyWheelsAtB() {
        stock("A", SKATE, 0);
        stock("A", WHEEL, 0).addReceipt(day(7), q(240));
        stock("A", VENEER, 120);
        stock("B", SKATE, 0);
        stock("B", WHEEL, 0).addReceipt(day(2), q(240));
        stock("B", VENEER, 120);
        bare("C");
        makingDays.put(SKATE, 1);
    }

    /**
     * Components counted for a residual are claimed: a second store's residual in the same run finds A's wheels
     * already spoken for and goes to B.
     */
    @Test
    public void componentsClaimedByAnEarlierResidualAreNotCountedAgain() {
        stock("A", SKATE, 0);
        stock("A", WHEEL, 300);
        stock("A", VENEER, 240);
        equipped("B");
        bare("C");
        MrpTransferNetwork network = lanes("A", 2, "B", 2, "C", 2);
        assertEquals("A", search(network).decide(SKATE, q(60), day(10)).getSourceFacilityId());
        assertEquals(0, q(60).compareTo(spare("A", WHEEL)));
        MrpTransferSearch.Decision second = search(network).decide(SKATE, q(60), day(10));
        assertEquals("B", second.getSourceFacilityId());
        assertEquals(0, q(60).compareTo(spare("A", WHEEL)), "A's remaining wheels are not claimed again");
    }

    /** When no candidate qualifies, the residual goes whole to the last candidate, dated as before. */
    @Test
    public void whenNoneQualifiesTheLastCandidateTakesTheResidual() {
        stock("A", SKATE, 0);
        stock("A", WHEEL, 240);
        stock("B", SKATE, 0);
        stock("B", VENEER, 120);
        bare("C");
        MrpTransferSearch.Decision d = search(lanes("A", 2, "B", 2, "C", 5)).decide(SKATE, q(60), day(10));
        assertEquals(MrpTransferSearch.Kind.RESIDUAL, d.getKind());
        assertEquals("C", d.getSourceFacilityId());
        assertEquals(day(5), d.getShipDate());
        assertEquals(0, q(240).compareTo(spare("A", WHEEL)), "nothing claimed on a candidate that does not qualify");
    }

    /**
     * Agreed refinement of item 11: a residual a source already holds - here one approved in an earlier run, read as
     * a claim of 60 boards - claims its parts as well. A has 20 boards of its own, used first, so the parts of the
     * other 40 are claimed: 160 of its 300 wheels and 80 of its 200 veneers.
     */
    @Test
    public void anApprovedResidualAtASourceClaimsItsParts() {
        stock("A", SKATE, 20).claim(day(3), q(60));
        stock("A", WHEEL, 300);
        stock("A", VENEER, 200);
        MrpTransferSearch.claimHeldResidualParts(p -> profiles.get("A|" + p), making, SKATE, q(60), NOW, HORIZON);
        assertEquals(0, q(140).compareTo(spare("A", WHEEL)));
        assertEquals(0, q(120).compareTo(spare("A", VENEER)));
    }

    /**
     * A later residual then skips that source: A's held residual takes 240 of its 300 wheels, so the 60 wheels left
     * cannot make 60 more boards and B, which can, takes the new residual.
     */
    @Test
    public void aLaterResidualSkipsASourceWhosePartsAHeldResidualTakes() {
        stock("A", SKATE, 0).claim(day(3), q(60));
        stock("A", WHEEL, 300);
        stock("A", VENEER, 240);
        equipped("B");
        bare("C");
        MrpTransferSearch.claimHeldResidualParts(p -> profiles.get("A|" + p), making, SKATE, q(60), NOW, HORIZON);
        MrpTransferSearch.Decision d = search(lanes("A", 2, "B", 2, "C", 2)).decide(SKATE, q(60), day(10));
        assertEquals("B", d.getSourceFacilityId());
    }

    /**
     * A residual that falls back to the last candidate claims what it counts of that candidate's parts too: B has
     * every wheel but only 100 of the 120 veneers, so it receives the residual and its 240 wheels and 100 veneers are
     * claimed. A later residual of 10 boards, which B could otherwise make, skips it for C.
     */
    @Test
    public void aFallbackResidualClaimsTheLastCandidatesParts() {
        bare("A");
        stock("B", SKATE, 0);
        stock("B", WHEEL, 300);
        stock("B", VENEER, 100);
        bare("C");
        MrpTransferSearch.Decision first = search(lanes("A", 2, "B", 2)).decide(SKATE, q(60), day(10));
        assertEquals("B", first.getSourceFacilityId());
        assertEquals(0, q(60).compareTo(spare("B", WHEEL)));
        assertEquals(0, BigDecimal.ZERO.compareTo(spare("B", VENEER)));
        MrpTransferSearch.Decision later = search(lanes("B", 2, "C", 2)).decide(SKATE, q(10), day(10));
        assertEquals("C", later.getSourceFacilityId());
    }

    /** A product no candidate makes - bought only - goes to the last candidate, which buys it. */
    @Test
    public void aBoughtOnlyProductGoesToTheLastCandidate() {
        stock("A", BUY, 40);
        stock("B", BUY, 0);
        stock("C", BUY, 0);
        MrpTransferSearch.Decision d = search(lanes("A", 2, "B", 2, "C", 5)).decide(BUY, q(60), day(10));
        assertEquals(MrpTransferSearch.Kind.RESIDUAL, d.getKind());
        assertEquals("C", d.getSourceFacilityId());
    }
}
