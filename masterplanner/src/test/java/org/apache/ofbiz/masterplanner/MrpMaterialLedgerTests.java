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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Timestamp;

import org.apache.ofbiz.masterplanner.MrpMaterialLedger.Allocation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpMaterialLedger}. Pure JUnit — no OFBiz container. Locks down the per-product
 * availability arithmetic the order-based engine relies on: allocate (full and short), release, credit,
 * and non-negative availability.
 */
public final class MrpMaterialLedgerTests {

    private MrpMaterialLedger ledger;

    private static boolean eq(BigDecimal a, String b) {
        return a.compareTo(new BigDecimal(b)) == 0;
    }

    @BeforeEach
    public void setUp() {
        ledger = new MrpMaterialLedger();
        ledger.register("RAW-A", new BigDecimal("100"));
    }

    @Test
    public void untrackedProductHasZeroAvailableAndGrantsNothing() {
        assertTrue(eq(ledger.available("NO-SUCH"), "0"));
        Allocation a = ledger.allocate("NO-SUCH", new BigDecimal("10"));
        assertTrue(eq(a.getGrantedQuantity(), "0"), "nothing granted for untracked product");
    }

    @Test
    public void registerNegativeOrNullClampsToZero() {
        ledger.register("RAW-B", new BigDecimal("-5"));
        assertTrue(eq(ledger.available("RAW-B"), "0"));
        ledger.register("RAW-C", null);
        assertTrue(eq(ledger.available("RAW-C"), "0"));
    }

    @Test
    public void allocateWithinAvailabilityGrantsFullAndDecrements() {
        Allocation a = ledger.allocate("RAW-A", new BigDecimal("30"));
        assertTrue(eq(a.getGrantedQuantity(), "30"), "full grant");
        assertTrue(eq(ledger.available("RAW-A"), "70"), "availability decremented");
    }

    @Test
    public void allocateBeyondAvailabilityGrantsOnlyWhatsThere() {
        Allocation a = ledger.allocate("RAW-A", new BigDecimal("150"));
        assertTrue(eq(a.getGrantedQuantity(), "100"), "granted capped at available");
        assertTrue(eq(ledger.available("RAW-A"), "0"), "availability drained to zero");
        // A second allocation now gets nothing.
        Allocation b = ledger.allocate("RAW-A", new BigDecimal("10"));
        assertTrue(eq(b.getGrantedQuantity(), "0"));
    }

    @Test
    public void successiveAllocationsConsumeInOrder() {
        assertTrue(eq(ledger.allocate("RAW-A", new BigDecimal("60")).getGrantedQuantity(), "60"));
        // Only 40 remain; a 60 request now gets 40 (priority-order contention).
        assertTrue(eq(ledger.allocate("RAW-A", new BigDecimal("60")).getGrantedQuantity(), "40"));
        assertTrue(eq(ledger.available("RAW-A"), "0"));
    }

    @Test
    public void allocateNonPositiveIsNoOp() {
        assertTrue(eq(ledger.allocate("RAW-A", BigDecimal.ZERO).getGrantedQuantity(), "0"));
        assertTrue(eq(ledger.allocate("RAW-A", new BigDecimal("-5")).getGrantedQuantity(), "0"));
        assertTrue(eq(ledger.allocate("RAW-A", null).getGrantedQuantity(), "0"));
        assertTrue(eq(ledger.available("RAW-A"), "100"), "availability untouched");
    }

    @Test
    public void releaseRestoresAvailability() {
        Allocation a = ledger.allocate("RAW-A", new BigDecimal("100"));
        assertTrue(eq(ledger.available("RAW-A"), "0"));
        ledger.release(a);
        assertTrue(eq(ledger.available("RAW-A"), "100"));
    }

    @Test
    public void releaseNullOrZeroIsNoOp() {
        ledger.release(null);
        ledger.release(ledger.allocate("RAW-A", BigDecimal.ZERO));
        assertTrue(eq(ledger.available("RAW-A"), "100"));
    }

    @Test
    public void creditAddsSupply() {
        ledger.credit("RAW-A", new BigDecimal("25"));
        assertTrue(eq(ledger.available("RAW-A"), "125"));
        // credit to a new product creates availability
        ledger.credit("SUB-1", new BigDecimal("10"));
        assertTrue(eq(ledger.available("SUB-1"), "10"));
    }

    @Test
    public void creditNonPositiveIsNoOp() {
        ledger.credit("RAW-A", BigDecimal.ZERO);
        ledger.credit("RAW-A", new BigDecimal("-5"));
        ledger.credit("RAW-A", null);
        assertTrue(eq(ledger.available("RAW-A"), "100"));
    }

    @Test
    public void availableByCountsOnlyTheReceiptsLandingByTheMoment() {
        Timestamp monday = Timestamp.valueOf("2026-03-02 08:00:00");
        ledger.scheduleReceipt("RAW-A", new BigDecimal("50"), monday);
        ledger.scheduleReceipt("RAW-A", new BigDecimal("30"), Timestamp.valueOf("2026-03-05 08:00:00"));
        assertTrue(eq(ledger.availableBy("RAW-A", Timestamp.valueOf("2026-03-01 08:00:00")), "100"));
        assertTrue(eq(ledger.availableBy("RAW-A", monday), "150"), "a receipt landing at the moment counts");
        assertTrue(eq(ledger.availableBy("RAW-A", Timestamp.valueOf("2026-03-06 08:00:00")), "180"));
        assertTrue(eq(ledger.availableBy("RAW-A", null), "180"));
        assertTrue(eq(ledger.availableBy("RAW-UNKNOWN", monday), "0"), "an untracked product has nothing");
    }
}
