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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpRequirementMerges}: which proposed requirements merge, how the lot applies to the merged
 * quantity once, what a later demand takes of the spare, and how a merged requirement is dated (OFBIZ-13832). Pure
 * JUnit, on the ticket's dates: the run on Monday 2 March 2026 at 08:00, on a weekday calendar.
 */
public class MrpRequirementMergesTests {

    private static final Timestamp RUN = at("2026-03-02 08:00:00");
    private static final Timestamp TUESDAY = at("2026-03-10 08:30:00");
    private static final Timestamp TUESDAY_LATER = at("2026-03-10 14:00:00");
    private static final Timestamp WEDNESDAY = at("2026-03-11 08:30:00");
    private static final Timestamp START = at("2026-03-03 08:30:00");
    private static final Timestamp EARLIER_START = at("2026-03-02 08:30:00");

    private static Timestamp at(String moment) {
        return Timestamp.valueOf(moment);
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    private static MrpRequirementMerges days(int periods) {
        return new MrpRequirementMerges(new MrpBatchBuckets(false, periods, RUN, midnight -> {
            DayOfWeek day = midnight.toLocalDateTime().getDayOfWeek();
            return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY;
        }, Locale.UK));
    }

    private static MrpRequirementMerges.Merged purchase(MrpRequirementMerges merges, Timestamp requiredBy) {
        return merges.find(MrpRequirementMerges.PURCHASE, "WHEEL", requiredBy, null, false, true);
    }

    private static MrpRequirementMerges.Merged transfer(MrpRequirementMerges merges, String source, boolean residual) {
        return merges.find(MrpRequirementMerges.TRANSFER, "WHEEL", WEDNESDAY, source, residual, true);
    }

    /** CASE-2, CASE-3: two purchases of one product on one working day share a requirement, another day does not. */
    @Test
    public void oneWorkingDayMakesOneRequirement() {
        MrpRequirementMerges merges = days(1);
        MrpRequirementMerges.Merged tuesday = purchase(merges, TUESDAY);
        assertSame(tuesday, purchase(merges, TUESDAY_LATER));
        assertNotSame(tuesday, purchase(merges, WEDNESDAY));
        assertSame(tuesday, merges.find(MrpRequirementMerges.PURCHASE, "WHEEL", TUESDAY, null, false, false));
        assertEquals(2, merges.requirements().size());
    }

    /** CASE-4: two working days make one bucket, so Tuesday 10 and Wednesday 11 March merge. */
    @Test
    public void nWorkingDaysMakeOneBucket() {
        MrpRequirementMerges merges = days(2);
        assertSame(purchase(merges, TUESDAY), purchase(merges, WEDNESDAY));
    }

    /**
     * R1, CASE-9, CASE-10: a purchase never merges with a transfer, and a transfer only with transfers from the same
     * source and of the same kind.
     */
    @Test
    public void theKeyCarriesTheTypeTheSourceAndTheKind() {
        MrpRequirementMerges merges = days(1);
        MrpRequirementMerges.Merged fromDc = transfer(merges, "DC", true);
        assertSame(fromDc, transfer(merges, "DC", true));
        assertNotSame(fromDc, transfer(merges, "DC", false));
        assertNotSame(fromDc, transfer(merges, "PLANT", true));
        assertNotSame(fromDc, purchase(merges, WEDNESDAY));
        assertNull(merges.find(MrpRequirementMerges.PURCHASE, "DECK", WEDNESDAY, null, false, false));
    }

    /**
     * CASE-6: with a supplier minimum of 50, a need of 20 makes 50, and a need of 32 in the same bucket takes the 30
     * spare and adds 2, making 52 rather than two requirements of 50.
     */
    @Test
    public void theMinimumAppliesToTheMergedQuantityOnce() {
        MrpRequirementMerges.Merged merged = purchase(days(1), TUESDAY);
        assertEquals(0, bd("50").compareTo(merged.add(bd("20"), bd("50"), null, START, TUESDAY, false)));
        assertEquals(0, bd("30").compareTo(merged.getSpare()));
        assertEquals(0, bd("30").compareTo(merged.takeSpare(bd("32"))));
        assertEquals(0, bd("2").compareTo(merged.add(bd("2"), null, null, START, TUESDAY, false)));
        assertEquals(0, bd("52").compareTo(merged.getQuantity()));
        assertEquals(0, merged.getSpare().signum());
    }

    /** CASE-6: where an order of another bucket drew the 30 as stock first, they are no longer spare: 82. */
    @Test
    public void aSpareDrawnElsewhereIsNoLongerThere() {
        MrpRequirementMerges.Merged merged = purchase(days(1), TUESDAY);
        merged.add(bd("20"), bd("50"), null, START, TUESDAY, false);
        assertEquals(0, merged.takeSpare(BigDecimal.ZERO).signum());
        merged.add(bd("32"), null, null, START, TUESDAY, false);
        assertEquals(0, bd("82").compareTo(merged.getQuantity()));
    }

    /** R4: the rounding multiple is applied to the new total, and what it adds is spare for the next demand. */
    @Test
    public void theMultipleIsAppliedToTheNewTotal() {
        MrpRequirementMerges.Merged merged = purchase(days(1), TUESDAY);
        merged.add(bd("20"), bd("50"), bd("10"), START, TUESDAY, false);
        merged.takeSpare(bd("30"));
        assertEquals(0, bd("10").compareTo(merged.add(bd("2"), null, bd("10"), START, TUESDAY, false)));
        assertEquals(0, bd("60").compareTo(merged.getQuantity()));
        assertEquals(0, bd("8").compareTo(merged.getSpare()));
    }

    /** R5, CASE-5: a merged requirement is dated by its earliest part, start and required-by date each. */
    @Test
    public void aMergedRequirementIsDatedByItsEarliestPart() {
        MrpRequirementMerges.Merged merged = purchase(days(2), WEDNESDAY);
        merged.add(bd("60"), bd("60"), null, START, WEDNESDAY, false);
        merged.add(bd("40"), null, null, EARLIER_START, TUESDAY, false);
        assertEquals(TUESDAY, merged.getRequiredByDate());
        assertEquals(EARLIER_START, merged.getStartDate());
        assertEquals(0, bd("100").compareTo(merged.getQuantity()));
        assertFalse(merged.isLate());
    }

    /** R7: the one receipt of a merged requirement is late when any part's own receipt would have been. */
    @Test
    public void itsReceiptIsLateWhenAPartsWouldBe() {
        MrpRequirementMerges.Merged merged = transfer(days(1), "DC", false);
        merged.add(bd("40"), bd("40"), null, START, WEDNESDAY, false);
        merged.add(bd("40"), null, null, START, WEDNESDAY, true);
        assertTrue(merged.isLate());
        assertEquals(0, bd("80").compareTo(merged.getQuantity()));
    }

    /** A merged transfer is written with its source and its kind; a merged purchase with neither. */
    @Test
    public void aMergedTransferIsWrittenWithItsSourceAndKind() {
        MrpRequirementMerges merges = days(1);
        MrpRequirementMerges.Merged moved = transfer(merges, "DC", true);
        moved.add(bd("80"), bd("80"), null, START, WEDNESDAY, false);
        Map<String, Object> fields = moved.fields();
        assertEquals("TRANSFER_REQUIREMENT", fields.get("requirementTypeId"));
        assertEquals("DC", fields.get("facilityIdFrom"));
        assertEquals("Y", fields.get("isXferResidual"));
        assertEquals(WEDNESDAY, fields.get("requiredByDate"));
        assertEquals(START, fields.get("requirementStartDate"));
        Map<String, Object> bought = purchase(merges, TUESDAY).fields();
        assertEquals("PRODUCT_REQUIREMENT", bought.get("requirementTypeId"));
        assertFalse(bought.containsKey("facilityIdFrom"));
        assertFalse(moved.getPlaceholderId().equals(purchase(merges, TUESDAY).getPlaceholderId()));
    }
}
