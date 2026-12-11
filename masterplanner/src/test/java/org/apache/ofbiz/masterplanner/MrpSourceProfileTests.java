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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Calendar;

import org.junit.jupiter.api.Test;

/** What a source can spare for a transfer, served in the source's own priority order (design §7.13–7.14, as revised). */
public class MrpSourceProfileTests {

    private static final Timestamp NOW = Timestamp.valueOf("2026-03-02 08:00:00");
    private static final Timestamp HORIZON = day(30);
    private static final int SALES_ORDER = 10;
    private static final int PRODUCTION_RUN = 20;
    private static final int TRANSFER = 50;
    private static final int MINIMUM_STOCK = 60;

    private static Timestamp day(int n) {
        Calendar c = Calendar.getInstance();
        c.setTime(NOW);
        c.add(Calendar.DAY_OF_MONTH, n);
        return new Timestamp(c.getTimeInMillis());
    }

    private static BigDecimal q(long n) {
        return BigDecimal.valueOf(n);
    }

    private static MrpSourceProfile source(long onHand, long floor) {
        return new MrpSourceProfile(q(onHand), q(floor), TRANSFER, HORIZON);
    }

    private static void assertSpare(long expected, BigDecimal actual) {
        assertEquals(0, q(expected).compareTo(actual), "spare " + actual);
    }

    /** TCASE-7: 200 held, a minimum of 50, nothing else: 150 to spare. */
    @Test
    public void onHandLessTheFloorIsWhatCanBeSpared() {
        assertSpare(150, source(200, 50).spareOn(NOW));
    }

    /** TCASE-11: a receipt counts from the date it lands, so the ship date waits for it. */
    @Test
    public void aReceiptCountsFromTheDateItLands() {
        MrpSourceProfile p = source(40, 10);
        p.addReceipt(day(3), q(200));
        assertSpare(30, p.spareOn(day(1)));
        assertSpare(230, p.spareOn(day(3)));
        assertEquals(day(3), p.firstDateToSpare(q(100), day(1), HORIZON));
    }

    /** TCASE-11, second half: a receipt already landed lets it ship on the ideal date. */
    @Test
    public void aReceiptAlreadyLandedDoesNotDelayTheShipDate() {
        MrpSourceProfile p = source(40, 10);
        p.addReceipt(day(0), q(200));
        assertEquals(day(1), p.firstDateToSpare(q(100), day(1), HORIZON));
    }

    /** TCASE-13 as decided: the source's own order, ranked ahead of transfers, nets whenever in the horizon it is due. */
    @Test
    public void aHigherClassDemandInTheHorizonNetsWhateverItsDate() {
        MrpSourceProfile due = source(200, 50);
        due.addDemand(SALES_ORDER, day(1), q(120));
        assertSpare(30, due.spareOn(day(2)));
        MrpSourceProfile later = source(200, 50);
        later.addDemand(SALES_ORDER, day(20), q(120));
        assertSpare(30, later.spareOn(day(2)));
        assertNull(later.firstDateToSpare(q(100), day(2), HORIZON));
    }

    /** Beyond the horizon nothing nets: that demand belongs to a later plan. */
    @Test
    public void aDemandBeyondTheHorizonDoesNotNet() {
        MrpSourceProfile p = source(200, 50);
        p.addDemand(SALES_ORDER, day(40), q(120));
        assertSpare(150, p.spareOn(day(2)));
    }

    /** A receipt landing before a later order can serve it, so stock on hand today can still go. */
    @Test
    public void aLaterOrderCanBeServedByALaterReceipt() {
        MrpSourceProfile p = source(100, 0);
        p.addDemand(SALES_ORDER, day(10), q(120));
        p.addReceipt(day(5), q(100));
        assertSpare(80, p.spareOn(day(2)));
    }

    /** TCASE-14: production run components rank ahead of transfers; output counts on its date. */
    @Test
    public void productionRunsNetOnTheirDates() {
        MrpSourceProfile p = source(100, 0);
        p.addReceipt(day(2), q(100));
        p.addDemand(PRODUCTION_RUN, day(1), q(40));
        assertSpare(160, p.spareOn(day(7)));
    }

    /** A claim shipping no later than the request comes first. */
    @Test
    public void anEarlierClaimComesFirst() {
        MrpSourceProfile p = source(200, 50);
        p.claim(day(5), q(100));
        assertSpare(50, p.spareOn(day(7)));
        assertSpare(50, p.spareOn(day(5)));
    }

    /**
     * Nothing already claimed is promised again, so the same stock is never promised twice in one run: a claim
     * shipping LATER than a new request still counts against it. A store's sales-order transfer claimed 100 shipping on day 5; its minimum
     * stock, shipping now, must not be offered the same 100.
     */
    @Test
    public void aClaimShippingLaterStillCountsAgainstAnEarlierRequest() {
        MrpSourceProfile p = source(150, 50);
        p.claim(day(5), q(100));
        assertSpare(0, p.spareOn(NOW));
        assertNull(p.firstDateToSpare(q(100), NOW, HORIZON));
    }

    /**
     * An approved transfer from an earlier cycle is a claim like any other, so it too counts
     * against an earlier request however late it ships. An approval is the planner's decision; the engine never
     * quietly takes its stock for a newer need.
     */
    @Test
    public void anApprovedClaimShippingLaterAlsoCounts() {
        MrpSourceProfile p = source(200, 50);
        p.claim(day(20), q(120));
        assertSpare(30, p.spareOn(day(2)));
        assertNull(p.firstDateToSpare(q(100), day(2), HORIZON));
    }

    /** Stock landing before a later claim ships serves it, so what is on hand today can still go. */
    @Test
    public void aLaterClaimCanBeServedByAReceiptLandingBeforeIt() {
        MrpSourceProfile p = source(150, 50);
        p.claim(day(10), q(100));
        p.addReceipt(day(5), q(100));
        assertSpare(100, p.spareOn(NOW));
    }

    /**
     * A claim counts when its ship date is inside the planning horizon: one
     * shipping after the horizon's end belongs to a later plan, as a demand due after it does.
     */
    @Test
    public void aClaimBeyondTheHorizonIsNotHonoured() {
        MrpSourceProfile p = source(200, 50);
        p.claim(day(40), q(100));
        assertSpare(150, p.spareOn(day(35)));
        assertSpare(150, p.spareOn(day(2)));
    }

    /** Classes ranked after transfers — minimum stock, forecast — never reduce what a transfer gets. */
    @Test
    public void aLowerClassDoesNotNet() {
        MrpSourceProfile p = source(200, 50);
        p.addDemand(MINIMUM_STOCK, day(1), q(100));
        assertSpare(150, p.spareOn(day(2)));
    }

    /** TCASE-8: at or below the floor there is nothing to give, and never a negative transfer. */
    @Test
    public void aSourceAtOrBelowItsFloorSparesNothing() {
        assertNull(source(50, 50).firstDateToSpare(q(1), NOW, HORIZON));
        assertNull(source(40, 50).firstDateToSpare(q(1), NOW, HORIZON));
    }

    /** The whole quantity, exactly, is enough. */
    @Test
    public void exactlyTheShortfallIsEnough() {
        assertEquals(NOW, source(150, 50).firstDateToSpare(q(100), NOW, HORIZON));
    }

    /** No date past the latest one is ever offered (design §8.5: the horizon gates the lane). */
    @Test
    public void noDateBeyondTheLatestIsOffered() {
        MrpSourceProfile p = source(0, 0);
        p.addReceipt(day(40), q(500));
        assertNull(p.firstDateToSpare(q(100), NOW, HORIZON));
        assertNull(p.firstDateToSpare(q(1), day(31), HORIZON));
    }
}
