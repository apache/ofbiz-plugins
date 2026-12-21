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

import org.apache.ofbiz.masterplanner.MrpConstrainedService.ReceiptName;
import org.junit.jupiter.api.Test;

/**
 * Finding one residual's part of a proposed transfer receipt's name, so its event can be moved when the residual is
 * re-dated: alone, or merged with other receipts on the same date in any position.
 */
public class MrpReceiptNameTests {

    private static final String R1 = "*R1 (2026-03-05 08:00:00.0)*";
    private static final String R2 = "*R2 (2026-03-06 08:00:00.0)*";
    private static final String R3 = "*R3 (2026-03-07 08:00:00.0)*";

    @Test
    public void anEventNamingOnlyThisRequirementIsAlone() {
        ReceiptName name = ReceiptName.split(R1, "R1");
        assertEquals(R1, name.segment());
        assertTrue(name.isAlone());
    }

    @Test
    public void firstOfAMergedEventLeavesTheRest() {
        ReceiptName name = ReceiptName.split(R1 + ", " + R2, "R1");
        assertEquals(R1, name.segment());
        assertEquals(R2, name.rest());
        assertFalse(name.isAlone());
    }

    @Test
    public void lastOfAMergedEventLeavesTheRest() {
        ReceiptName name = ReceiptName.split(R1 + ", " + R2, "R2");
        assertEquals(R2, name.segment());
        assertEquals(R1, name.rest());
    }

    @Test
    public void middleOfAMergedEventKeepsOneSeparator() {
        assertEquals(R1 + ", " + R3, ReceiptName.split(R1 + ", " + R2 + ", " + R3, "R2").rest());
    }

    /** One id is never taken for a longer id that starts with it, nor for one that ends with it. */
    @Test
    public void anIdIsNotMatchedInsideAnother() {
        assertNull(ReceiptName.split("*R10 (2026-03-05 08:00:00.0)*", "R1"));
        assertNull(ReceiptName.split("*XR1 (2026-03-05 08:00:00.0)*", "R1"));
        assertEquals(R1, ReceiptName.split("*R10 (2026-03-05 08:00:00.0)*, " + R1, "R1").segment());
    }

    /**
     * An event stores its quantity as a double, so a fractional residual's receipt still matches the
     * requirement's decimal quantity, alone or summed in a merged event, and a real difference still shows.
     */
    @Test
    public void fractionalEventQuantitiesMatchTheirRequirement() {
        assertEquals(0, MrpConstrainedService.compareQuantities(MrpConstrainedService.eventQuantity(1.2),
                new BigDecimal("1.200000")));
        assertEquals(0, MrpConstrainedService.compareQuantities(MrpConstrainedService.eventQuantity(0.1 + 0.2),
                new BigDecimal("0.3")));
        assertEquals(1, MrpConstrainedService.compareQuantities(MrpConstrainedService.eventQuantity(1.5),
                new BigDecimal("1.2")));
        assertEquals(-1, MrpConstrainedService.compareQuantities(MrpConstrainedService.eventQuantity(0.3),
                new BigDecimal("1.2")));
        assertNull(MrpConstrainedService.eventQuantity(null));
    }

    @Test
    public void noNameOrAnUnclosedPartIsNoMatch() {
        assertNull(ReceiptName.split(null, "R1"));
        assertNull(ReceiptName.split("*R1 (2026-03-05", "R1"));
        assertNull(ReceiptName.split(R2, "R1"));
    }
}
