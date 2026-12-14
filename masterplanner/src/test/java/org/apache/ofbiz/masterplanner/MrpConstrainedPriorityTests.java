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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.apache.ofbiz.masterplanner.MrpConstrainedService.Demand;
import org.junit.jupiter.api.Test;

/**
 * Unit test for the order-based driver's demand priority ({@link MrpConstrainedService#byPriority}) — the
 * rule that decides which demand gets contended material and capacity: committed demand first, then rebuilding
 * the buffer, then forecast, with the earliest due date leading inside each class and productId breaking exact
 * ties. Pure JUnit, no container.
 */
public class MrpConstrainedPriorityTests {

    private static final long DAY = 24L * 60L * 60L * 1000L;
    private static final long BASE = 1767225600000L; // 2026-01-01T00:00:00Z

    private static Demand demand(String productId, long dayOffset) {
        return new Demand(productId, BigDecimal.TEN, new Timestamp(BASE + dayOffset * DAY));
    }

    private static Demand demand(String productId, long dayOffset, int priorityClass) {
        return new Demand(productId, BigDecimal.TEN, new Timestamp(BASE + dayOffset * DAY),
                "TEST_DEMAND", null, priorityClass);
    }

    @Test
    public void earliestRequiredByDateSortsFirst() {
        List<Demand> demands = new ArrayList<>(Arrays.asList(
                demand("P-LATE", 20),
                demand("P-EARLY", 3),
                demand("P-MID", 10)));
        demands.sort(MrpConstrainedService.byPriority(null));
        assertEquals("P-EARLY", demands.get(0).getProductId());
        assertEquals("P-MID", demands.get(1).getProductId());
        assertEquals("P-LATE", demands.get(2).getProductId());
    }

    @Test
    public void tiesBrokenByProductIdForDeterminism() {
        List<Demand> demands = new ArrayList<>(Arrays.asList(
                demand("PB", 5),
                demand("PA", 5),
                demand("PC", 5)));
        demands.sort(MrpConstrainedService.byPriority(null));
        assertEquals("PA", demands.get(0).getProductId());
        assertEquals("PB", demands.get(1).getProductId());
        assertEquals("PC", demands.get(2).getProductId());
    }

    /**
     * The class outranks the date outright. Ordering on date alone made the policy accidental: safety stock,
     * dated at the run moment, fell behind an overdue order book but jumped ahead of a future-dated one, so the
     * same code produced opposite policies depending only on the data in front of it.
     */
    @Test
    public void firmDemandOutranksSafetyStockWhichOutranksForecast() {
        List<Demand> demands = new ArrayList<>(Arrays.asList(
                demand("FORECAST-DUE-FIRST", 1, Demand.PRIORITY_FORECAST),
                demand("SAFETY-DUE-SECOND", 2, Demand.PRIORITY_SAFETY_STOCK),
                demand("FIRM-DUE-LAST", 90, Demand.PRIORITY_SALES_ORDER)));
        demands.sort(MrpConstrainedService.byPriority(null));
        assertEquals("FIRM-DUE-LAST", demands.get(0).getProductId());
        assertEquals("SAFETY-DUE-SECOND", demands.get(1).getProductId());
        assertEquals("FORECAST-DUE-FIRST", demands.get(2).getProductId());
    }

    /** Inside a class the date still rules, so forecast runs in period order, earliest period first. */
    @Test
    public void forecastDemandRunsInPeriodOrder() {
        List<Demand> demands = new ArrayList<>(Arrays.asList(
                demand("Q3", 60, Demand.PRIORITY_FORECAST),
                demand("Q1", 1, Demand.PRIORITY_FORECAST),
                demand("Q2", 30, Demand.PRIORITY_FORECAST)));
        demands.sort(MrpConstrainedService.byPriority(null));
        assertEquals("Q1", demands.get(0).getProductId());
        assertEquals("Q2", demands.get(1).getProductId());
        assertEquals("Q3", demands.get(2).getProductId());
    }

    /** Below-minimum replenishment defaults to the safety-stock class, ahead of any forecast. */
    @Test
    public void safetyStockDemandDefaultsToItsOwnClass() {
        assertEquals(Demand.PRIORITY_SAFETY_STOCK, demand("P", 5).getPriorityClass());
    }

    /**
     * Inside a rank a transfer requirement is dated by when it must leave the source, not by when its destination
     * needs it: on a longer lane it leaves earlier, so it goes first.
     */
    @Test
    public void aTransferIsOrderedByWhenItMustLeave() {
        Demand farStore = Demand.transferRequirement("P-FAR", BigDecimal.TEN, new Timestamp(BASE + 10 * DAY),
                new Timestamp(BASE + 2 * DAY), "REQ_FAR", "FAR", true, false, Set.of());
        Demand nearStore = Demand.transferRequirement("P-NEAR", BigDecimal.TEN, new Timestamp(BASE + 5 * DAY),
                new Timestamp(BASE + 4 * DAY), "REQ_NEAR", "NEAR", true, false, Set.of());
        List<Demand> demands = new ArrayList<>(Arrays.asList(nearStore, farStore));

        demands.sort(MrpConstrainedService.byPriority(null));

        assertEquals("P-FAR", demands.get(0).getProductId());
    }
}
