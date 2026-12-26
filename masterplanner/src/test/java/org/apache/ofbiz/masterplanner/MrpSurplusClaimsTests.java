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
import java.util.List;

import org.apache.ofbiz.masterplanner.MrpConstrainedService.Demand;
import org.apache.ofbiz.masterplanner.MrpConstrainedService.SurplusClaims;
import org.junit.jupiter.api.Test;

/**
 * At a source, a residual planned ahead of a surplus transfer (sooner need date, same class 50) leaves the
 * surplus's claimed stock where it is, since nothing already claimed is promised again: the stock is held for the length of the
 * residual's planning, as the minimum-stock floor is.
 */
public class MrpSurplusClaimsTests {

    private static final Timestamp NOW = Timestamp.valueOf("2026-03-02 08:00:00");
    private static final String P = "P";

    private static BigDecimal q(long n) {
        return BigDecimal.valueOf(n);
    }

    private static Demand surplus(String productId, long quantity) {
        return Demand.transferRequirement(productId, q(quantity), NOW, NOW, "SURPLUS", "STORE", true, false);
    }

    private static Demand residual(String productId, long quantity) {
        return Demand.transferRequirement(productId, q(quantity), NOW, NOW, "RESIDUAL", "STORE", false, true);
    }

    private static MrpMaterialLedger ledger(long onHand) {
        MrpMaterialLedger material = new MrpMaterialLedger();
        material.register(P, q(onHand));
        material.register("OTHER", q(onHand));
        return material;
    }

    /** 100 on hand, a surplus claimed 60: a residual needed sooner sees only the 40 nobody has claimed. */
    @Test
    public void aResidualPlannedFirstDoesNotSeeTheSurplussStock() {
        MrpMaterialLedger material = ledger(100);
        SurplusClaims claims = new SurplusClaims(List.of(residual(P, 80), surplus(P, 60)));
        MrpMaterialLedger.Allocation held = claims.holdFor(material, P);
        assertEquals(0, q(40).compareTo(material.available(P)));
        material.release(held);
        assertEquals(0, q(100).compareTo(material.available(P)), "released once the residual is planned");
    }

    /** Once the surplus has had its turn, nothing more is held for it. */
    @Test
    public void aServedSurplusIsNoLongerHeld() {
        Demand surplus = surplus(P, 60);
        SurplusClaims claims = new SurplusClaims(List.of(surplus, residual(P, 80)));
        claims.served(surplus);
        assertEquals(0, BigDecimal.ZERO.compareTo(claims.outstanding(P)));
        assertNull(claims.holdFor(ledger(100), P));
    }

    /** Only stock on hand is held, never more than there is; other products and residuals hold nothing. */
    @Test
    public void onlyStockOnHandOfTheSameProductIsHeld() {
        MrpMaterialLedger material = ledger(30);
        SurplusClaims claims = new SurplusClaims(List.of(surplus(P, 60), surplus(P, 10), residual("OTHER", 5)));
        assertEquals(0, q(70).compareTo(claims.outstanding(P)), "two surpluses add up");
        claims.holdFor(material, P);
        assertEquals(0, BigDecimal.ZERO.compareTo(material.available(P)));
        assertNull(claims.holdFor(material, "OTHER"), "a residual claims nothing for itself");
        assertEquals(0, q(30).compareTo(material.available("OTHER")));
    }
}
