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
package org.apache.ofbiz.masterplanner.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.masterplanner.InventoryEventPlannedServices;
import org.apache.ofbiz.masterplanner.MrpRunFailure;
import org.apache.ofbiz.masterplanner.MrpSourcePosition;
import org.apache.ofbiz.masterplanner.MrpSourceProfile;
import org.apache.ofbiz.masterplanner.MrpTransferNetwork;
import org.apache.ofbiz.masterplanner.MrpTransferSettings;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * Transfer planning (OFBIZ-7356), one test per case of the transfer cases document (OFBIZ-7356-transfer-mrp-cases)
 * that can be verified from a run's output. Each test names its case; the figures are the cases' own, dated
 * relative to the run.
 *
 * <p>Where an expectation differs from the cases document, the test says so and names the rule that changed it:
 * the decisions of 2026-10-09 and 2026-10-10 on transfer dates, demand classes, residuals and the authoritative
 * demand priority ladder came after the cases were written.</p>
 */
@JunitJupiterTest
public final class MrpTransferTests extends MrpTransferFixture {

    // ---- vocabulary and lanes -----------------------------------------------------------------------------------

    /**
     * The vocabulary is seeded and the three lane levels can be written and read back.
     *
     * <p>Differs from the plan: the old lane type BACKUP_WAREHOUSE is not asserted gone. Its replacement is a seed
     * file change, and a data load adds rows but never deletes one, so a database loaded before it keeps the old
     * row unused; what matters to the engine is that BACKUP_FACILITY is there.</p>
     */
    @Test
    @Order(1)
    public void testTheTransferVocabularyAndLaneEntitiesExist() throws Exception {
        for (String enumId : List.of("MRS_GEN_XFER_REQ", "MRS_XFER_KEEP_MINSTK", "MRS_XFER_RESID_ENUM",
                "MRP_RESID_DEST", "MRP_RESID_SOURCE")) {
            assertNotNull(EntityQuery.use(delegator()).from("Enumeration").where("enumId", enumId).queryOne(),
                    enumId + " should be seeded");
        }
        // The outbound types are the transfer demand types a rule ranks, so they are of class Demand.
        Map<String, String> classes = Map.of("TRANSFER_REQ_RECP", "MRP_EVTC_SUPPLY", "TRANSFER_REQ_REQ", "MRP_EVTC_DEMAND",
                "INV_XFER_RECP", "MRP_EVTC_SUPPLY", "INV_XFER_REQ", "MRP_EVTC_DEMAND");
        for (Map.Entry<String, String> type : classes.entrySet()) {
            GenericValue seeded = EntityQuery.use(delegator()).from("MrpEventType")
                    .where("mrpEventTypeId", type.getKey()).queryOne();
            assertNotNull(seeded, type.getKey() + " should be seeded");
            assertEquals(type.getValue(), seeded.getString("mrpEventClassEnumId"), type.getKey() + " class");
        }
        assertNotNull(EntityQuery.use(delegator()).from("FacilityAssocType")
                .where("facilityAssocTypeId", LANE).queryOne());
        assertNotNull(EntityQuery.use(delegator()).from("FacilityGroupAssocType")
                .where("facilityGroupAssocTypeId", LANE).queryOne());
        assertEquals(4, EntityQuery.use(delegator()).from("FacilityGroupAssoc")
                .where(EntityCondition.makeCondition("facilityGroupId", EntityOperator.LIKE, PREFIX + "%"))
                .queryCount());
        GenericValue stores = EntityQuery.use(delegator()).from("FacilityGroup").where("facilityGroupId", STORES)
                .queryOne();
        assertEquals(2L, stores.getLong("facilityGroupLevel").longValue());
        assertEquals(8L, EntityQuery.use(delegator()).from("FacilityAssoc")
                .where("facilityId", S2, "facilityIdTo", S1, "facilityAssocTypeId", LANE).queryFirst()
                .getLong("transitTime").longValue());
    }

    /** TCASE-3: a lane read as of the run; once thru-dated it is gone, and the stores keep their other lanes. */
    @Test
    @Order(2)
    public void testAnExpiredGroupLaneIsNotALane() throws Exception {
        assertEquals("MRPXF_S2,MRPXF_S3,MRPXF_DC,MRPXF_PLANT", sources(S1));
        expireGroupLane(DCS, STORES);
        assertEquals("MRPXF_S2,MRPXF_S3,MRPXF_PLANT", sources(S1));
    }

    /** TCASE-4: a group association of another type is not a replenishment lane. */
    @Test
    @Order(3)
    public void testAGroupAssociationOfAnotherTypeIsNotALane() throws Exception {
        expireGroupLane(DCS, STORES);
        create("FacilityGroupAssocType", "facilityGroupAssocTypeId", PREFIX + "OTHER", "description", "test");
        create("FacilityGroupAssoc", "facilityGroupId", DCS, "facilityGroupIdTo", STORES,
                "facilityGroupAssocTypeId", PREFIX + "OTHER", "fromDate", days(-1), "sequenceNum", 20L);
        assertEquals("MRPXF_S2,MRPXF_S3,MRPXF_PLANT", sources(S1));
    }

    /**
     * Design 7.13: what the centre can spare is read from its documents, each on its own date. The centre's own
     * order, due tomorrow and ranked ahead of transfer requirements, comes first: 200 - 120 - 50 = 30 until the
     * approved purchase lands on day 5, then 230.
     */
    @Test
    @Order(4)
    public void testWhatASourceCanSpareIsReadFromItsDocuments() throws Exception {
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(DC, SKATE, 120, 1);
        requirement("PRODUCT_REQUIREMENT", "REQ_APPROVED", DC, SKATE, 200, 5);
        MrpSourcePosition position = new MrpSourcePosition(delegator(), now(), days(30),
                new MrpTransferSettings(delegator(), now(), null), MrpTransferNetwork.forFacility(delegator(), now(), S1));
        MrpSourceProfile dc = position.profile(DC, SKATE);
        assertQuantity("spare now", 30, dc.spareOn(now()));
        assertQuantity("spare on day 2", 30, dc.spareOn(days(2)));
        assertQuantity("spare once the purchase has landed", 230, dc.spareOn(days(6)));
        assertNull(position.profile(S2, SKATE), "a facility not stocking the product is no source");
    }

    private String sources(String destination) throws Exception {
        return MrpTransferNetwork.forFacility(delegator(), now(), destination).candidates(destination, SKATE)
                .stream().map(MrpTransferNetwork.Candidate::sourceFacilityId).collect(Collectors.joining(","));
    }

    // ---- events and the run order ---------------------------------------------------------------------------

    /** TCASE-42: an event for another facility on the same key fails rather than merging into it. */
    @Test
    @Order(5)
    public void testAnEventForAnotherFacilityIsRefusedRatherThanMerged() throws Exception {
        Map<String, Object> key = UtilMisc.toMap("mrpId", PREFIX + "RUN", "productId", SKATE, "eventDate", now(),
                "mrpEventTypeId", "INITIAL_QOH");
        InventoryEventPlannedServices.createOrUpdateMrpEvent(new HashMap<>(key), BigDecimal.TEN, S1, null, null,
                false, CONSTRAINED, untrackedDelegator());
        InventoryEventPlannedServices.createOrUpdateMrpEvent(new HashMap<>(key), BigDecimal.ONE, S1, null, null,
                false, CONSTRAINED, untrackedDelegator());
        try {
            InventoryEventPlannedServices.createOrUpdateMrpEvent(new HashMap<>(key), new BigDecimal("200"), DC, null,
                    null, false, CONSTRAINED, untrackedDelegator());
            fail("an event for another facility on the same key must be refused");
        } catch (MrpRunFailure e) {
            assertEquals("ManufacturingMrpEventFacilityCollision", e.getLabel());
        }
        GenericValue row = EntityQuery.use(delegator()).from("MrpEvent").where(key).queryOne();
        assertQuantity("the two same-facility writes merged, the third did not", 11, row.getBigDecimal("quantity"));
        assertEquals(S1, row.getString("facilityId"));
    }

    /** TCASE-47: Store 4 (no level) first, then the stores in the run group's order, the centre, the plant. */
    @Test
    @Order(6)
    public void testAGroupRunPlansByLevelThenTheRunGroupsOrder() throws Exception {
        Map<String, Object> result = runGroup(NET);
        assertEquals(List.of(S4, S1, S2, S3, DC, PLANT), result.get("facilitiesPlanned"));
    }

    /** TCASE-47: the levels decide, not the run group's sequence: listed plant first, the plant is still last. */
    @Test
    @Order(7)
    public void testTheLevelsOutrankTheRunGroupsSequence() throws Exception {
        for (GenericValue m : untracked().from("FacilityGroupMember").where("facilityGroupId", NET).queryList()) {
            m.set("sequenceNum", 7L - m.getLong("sequenceNum"));
            m.store();
        }
        assertEquals(List.of(S4, S3, S2, S1, DC, PLANT), runGroup(NET).get("facilitiesPlanned"));
    }

    /** TCASE-58: a facility two groups give two levels fails the run, naming it, before anything is planned. */
    @Test
    @Order(8)
    public void testAFacilityWithTwoLevelsFailsTheRunBeforeAnythingIsPlanned() throws Exception {
        group(PREFIX + "ALSO_DCS", 1L, S2);
        Map<String, Object> result = runGroupExpectingError(NET);
        assertTrue(ServiceUtil.getErrorMessage(result).contains(S2), ServiceUtil.getErrorMessage(result));
        assertEquals(0, EntityQuery.use(delegator()).from("MrpRun")
                .where(EntityCondition.makeCondition("facilityId", EntityOperator.LIKE, PREFIX + "%")).queryCount(),
                "nothing is planned");
    }

    /** TCASE-48 (run half): a lane loaded against the levels is ignored by the run and reported. */
    @Test
    @Order(9)
    public void testALaneAgainstTheLevelsIsIgnoredAndReported() throws Exception {
        groupLane(STORES, DCS, 5);
        Map<String, Object> result = runGroup(NET);
        assertTrue(messages(result).contains(STORES) && messages(result).contains("ignored"), messages(result));
    }

    // ---- proposing transfers ----------------------------------------------------------------------------------

    private void transfersOn() throws Exception {
        ruleXfer(PREFIX + "R_XFER", NET, 50);
    }

    private GenericValue onlyTransferInto(String destination) throws Exception {
        List<GenericValue> rows = proposedRows(destination, "TRANSFER_REQUIREMENT");
        assertEquals(1, rows.size(), transfersInto(destination));
        return rows.get(0);
    }

    private GenericValue onlyTransferInto(String destination, String productId) throws Exception {
        List<GenericValue> rows = proposedRows(destination, "TRANSFER_REQUIREMENT").stream()
                .filter(row -> productId.equals(row.getString("productId"))).collect(Collectors.toList());
        assertEquals(1, rows.size(), transfersInto(destination, productId));
        return rows.get(0);
    }

    /**
     * TCASE-1: Store 1's shortfall is sourced from the centre, and nothing is made or bought for it. The centre's
     * legs are three days against a need two days out, so the transfer is Late. The requirement names the group
     * whose run proposed it.
     */
    @Test
    @Order(10)
    public void testAShortfallIsSourcedFromTheCentre() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 40, 2);
        runGroup(NET);
        assertEquals("MRPXF_DC|40|Y|N|N", transfersInto(S1));
        assertEquals("", proposed(S1, "INTERNAL_REQUIREMENT"));
        assertEquals(NET, onlyTransferInto(S1).getString("facilityGroupId"));
    }

    /** TCASE-5: a source that does not stock the product is skipped; the shortfall is made at Store 1. */
    @Test
    @Order(11)
    public void testASourceNotStockingTheProductIsSkipped() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        salesOrder(S1, SKATE, 40, 2);
        runGroup(NET);
        assertEquals("", transfersInto(S1, SKATE));
        assertEquals("MRPXF_SKATE|40|N", proposed(S1, "INTERNAL_REQUIREMENT"));
    }

    /**
     * TCASE-6: with no transit recorded the pair is used at zero carriage, dated by days-to-ship alone, and
     * reported. Required by the arrival, the ship date walked forward by the one day to ship (decision 2026-10-09,
     * item 1). The day to ship is a working day, so both dates are walked through the calendar from the run's start.
     */
    @Test
    @Order(12)
    public void testAPairWithNoTransitIsUsedAtZeroAndReported() throws Exception {
        transfersOn();
        untrackedDelegator().removeByAnd("FacilityAssoc", "facilityId", DC, "facilityIdTo", S1);
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 40, 10);
        Map<String, Object> result = runAlone(S1);
        GenericValue transfer = onlyTransferInto(S1);
        assertEquals(DC, transfer.getString("facilityIdFrom"));
        Timestamp ship = idealShipDate(S1, DC, SKATE, days(10));
        assertAt("ship date", ship, transfer.getTimestamp("requirementStartDate"));
        assertAt("arrival", arrivalOf(S1, DC, SKATE, ship), transfer.getTimestamp("requiredByDate"));
        assertTrue(messages(result).contains(DC) && messages(result).contains("zero carriage"), messages(result));
    }

    /** TCASE-7: the centre can spare 150, which does not cover 180; nothing is claimed, all 180 is made. */
    @Test
    @Order(13)
    public void testNoTransferWhenTheCentreCannotCoverTheWhole() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 180, 4);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("MRPXF_SKATE|180|N", proposed(S1, "INTERNAL_REQUIREMENT"));
    }

    /** TCASE-8: a centre at its minimum has nothing to give. */
    @Test
    @Order(14)
    public void testACentreAtItsMinimumGivesNothing() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 50, 50, 1);
        salesOrder(S1, SKATE, 10, 10);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("MRPXF_SKATE|10|N", proposed(S1, "INTERNAL_REQUIREMENT"));
    }

    /**
     * TCASE-19: a lane landing beyond the horizon is no candidate and reserves nothing at Store 2. The order is due
     * four days out rather than the case's five: the five-day horizon ends before the fifth day's moment, so an
     * order due then would be left for a later run rather than planned, and the case is about the lane. For the same
     * reason the proposal made at Store 1 is checked for its product and quantity only: whether it is Late depends on
     * the weekday the run starts, as the wheels' lead time and the work are counted in working days, and four days
     * out holds a weekend on some days and none on others.
     */
    @Test
    @Order(15)
    public void testALaneBeyondTheHorizonIsNoCandidate() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(S2, SKATE, 110, 10, 0);
        salesOrder(S1, SKATE, 100, 4);
        runGroup(NET, 5);
        assertEquals("", transfersInto(S1));
        String proposal = proposed(S1, "INTERNAL_REQUIREMENT");
        assertTrue(proposal.startsWith("MRPXF_SKATE|100|"), "made at Store 1: " + proposal);
        assertTrue(events(S2, "TRANSFER_REQ_REQ").isEmpty(), "nothing is drawn at Store 2");
    }

    /** TCASE-20: Store 2 is asked first and passed over; the centre sends all 100. */
    @Test
    @Order(16)
    public void testTheFirstCandidateAbleToCoverTheWholeSuppliesIt() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(S2, SKATE, 60, 40, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 100, 10);
        runGroup(NET);
        assertEquals("MRPXF_DC|100|N|N|N", transfersInto(S1));
    }

    /**
     * TCASE-21: a slow peer listed first is passed for a centre in time. The order is due when the centre can meet
     * it ({@link #dueInTimeFrom}), never before four days out; Store 2's eight days in transit miss it all the same.
     */
    @Test
    @Order(17)
    public void testACandidateInTimeBeatsASlowPeerListedFirst() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(S2, SKATE, 110, 10, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 100, dueInTimeFrom(S1, DC, SKATE, 4));
        runGroup(NET);
        assertEquals("MRPXF_DC|100|N|N|N", transfersInto(S1));
    }

    /**
     * TCASE-22: none in time, so the earliest arrival supplies it, Late, keeping the need date as the ideal date.
     *
     * <p>Differs from the plan, which asserted requiredByDate equal to the need date: requiredByDate is the
     * achievable arrival, the ship date walked forward by the legs, and the need date is its pegging's
     * idealRequiredByDate (decision 2026-10-09, item 1; decision 2026-10-28, A'). The centre ships now and arrives
     * after its day to ship, a working day, and two days in transit.</p>
     */
    @Test
    @Order(18)
    public void testWhenNoneIsInTimeTheEarliestArrivalSuppliesIt() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(S2, SKATE, 110, 10, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 100, 1);
        runGroup(NET);
        assertEquals("MRPXF_DC|100|Y|N|N", transfersInto(S1));
        GenericValue transfer = onlyTransferInto(S1);
        Timestamp ship = idealShipDate(S1, DC, SKATE, days(1));
        assertAt("ships now", now(), transfer.getTimestamp("requirementStartDate"));
        assertAt("required by the arrival", arrivalOf(S1, DC, SKATE, ship), transfer.getTimestamp("requiredByDate"));
        assertAt("ideally by the need date", days(1), pegOf(transfer).getTimestamp("idealRequiredByDate"));
    }

    /**
     * TCASE-23 and TCASE-41: the two legs are added; one receipt at the destination names the source, and the
     * destination's run writes nothing for the centre.
     *
     * <p>Differs from the plan's "no transfer event at the source": in a group run the centre, planned after Store 1,
     * plans the proposal as demand of its own and records it as TRANSFER_REQ_REQ (decision 2026-10-09, item 2).
     * What still holds is that every event at the centre belongs to the centre's own run.</p>
     */
    @Test
    @Order(19)
    public void testTheTransferIsDatedByBothLegsAndRecordedAtTheDestinationOnly() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 40, 10);
        runGroup(NET);
        GenericValue transfer = onlyTransferInto(S1);
        // Two days in transit and a working day to ship, walked back from the need and forward again.
        Timestamp ship = idealShipDate(S1, DC, SKATE, days(10));
        Timestamp arrival = arrivalOf(S1, DC, SKATE, ship);
        assertAt("ship date", ship, transfer.getTimestamp("requirementStartDate"));
        assertAt("arrival", arrival, transfer.getTimestamp("requiredByDate"));
        List<GenericValue> receipts = events(S1, "PROP_TRANSFER_RECP");
        assertEquals(1, receipts.size());
        assertEquals(DC, receipts.get(0).getString("facilityIdFrom"));
        assertAt("receipt", arrival, receipts.get(0).getTimestamp("eventDate"));
        assertTrue(events(DC, "PROP_TRANSFER_RECP").isEmpty(), "no transfer receipt at the source");
        String centresRun = header(DC).getString("mrpId");
        assertEquals(0, EntityQuery.use(delegator())
                .from("MrpEvent").where(EntityCondition.makeCondition("facilityId", DC),
                        EntityCondition.makeCondition("mrpId", EntityOperator.NOT_EQUAL, centresRun)).queryCount(),
                "every event at the centre is the centre's own run's");
    }

    /** TCASE-25: no candidate is in time, so it is Late, keeps the wanted date, and is received at the arrival. */
    @Test
    @Order(20)
    public void testALateTransferIsReceivedWhenItCanArrive() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 40, 2);
        runGroup(NET);
        GenericValue transfer = onlyTransferInto(S1);
        assertEquals("Y", pegOf(transfer).getString("isLate"));
        assertAt("ideal", days(2), pegOf(transfer).getTimestamp("idealRequiredByDate"));
        Timestamp arrival = arrivalOf(S1, DC, SKATE, idealShipDate(S1, DC, SKATE, days(2)));
        assertAt("required by the arrival", arrival, transfer.getTimestamp("requiredByDate"));
        assertAt("receipt", arrival, events(S1, "PROP_TRANSFER_RECP").get(0).getTimestamp("eventDate"));
    }

    /** TCASE-26: a ship-by date before the run is held at the run; the requirement is Late. */
    @Test
    @Order(21)
    public void testAShipDateIsNeverBeforeTheRun() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 40, 1);
        runGroup(NET);
        GenericValue transfer = onlyTransferInto(S1);
        assertEquals("Y", pegOf(transfer).getString("isLate"));
        assertFalse(transfer.getTimestamp("requirementStartDate").before(now()));
        assertAt("ideal", days(1), pegOf(transfer).getTimestamp("idealRequiredByDate"));
    }

    /**
     * TCASE-27: a minimum-stock top-up is never in time, so it is topped up by the earliest late transfer. The
     * top-up is undated, so its ideal date is the run's moment (decision 2026-10-09, item 1).
     */
    @Test
    @Order(22)
    public void testAMinimumIsToppedUpByTheEarliestLateTransfer() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 100, 0);
        stock(DC, SKATE, 200, 50, 1);
        runGroup(NET);
        assertEquals("MRPXF_DC|100|Y|N|N", transfersInto(S1));
        assertAt("ideal is the run's moment", now(), pegOf(onlyTransferInto(S1)).getTimestamp("idealRequiredByDate"));
    }

    /** TCASE-28: 60 spread across candidates never becomes a part transfer; the 100 is Short where it is. */
    @Test
    @Order(23)
    public void testSpareStockSpreadThinIsNotTransferredInPart() throws Exception {
        transfersOn();
        stock(S1, NOSUP, 0, 0, 0);
        stock(S2, NOSUP, 60, 30, 0);
        stock(DC, NOSUP, 40, 10, 1);
        salesOrder(S1, NOSUP, 100, 10);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("MRPXF_NOSUP|100|Y", proposed(S1, "PRODUCT_REQUIREMENT"));
        assertQuantity("unmet", 100, pegOf(proposedRows(S1, "PRODUCT_REQUIREMENT").get(0)).getBigDecimal("unmetQuantity"));
    }

    /** TCASE-29 and TCASE-31: decks covered by a transfer explode nothing and book nothing at the centre. */
    @Test
    @Order(24)
    public void testATransferExplodesNothing() throws Exception {
        transfersOn();
        stock(DC, DECK, 0, 0, 0);
        stock(DC, VENEER, 0, 0, 0);
        stock(PLANT, DECK, 200, 0, 0);
        salesOrder(DC, DECK, 100, 10);
        runGroup(NET);
        assertEquals("MRPXF_PLANT|100|N|N|N", transfersInto(DC));
        assertEquals("", proposed(DC, "PRODUCT_REQUIREMENT"));
        assertEquals("", proposed(DC, "INTERNAL_REQUIREMENT"));
        assertTrue(events(DC, "MRP_REQUIREMENT").isEmpty(), "no component demand");
    }

    /** TCASE-30: a source that cannot cover it all subtracts nothing from what is made: 100 decks, 200 veneers. */
    @Test
    @Order(25)
    public void testWhatIsMadeIsNeverReducedByAPartialSource() throws Exception {
        transfersOn();
        stock(DC, DECK, 0, 0, 0);
        stock(DC, VENEER, 0, 0, 0);
        stock(PLANT, DECK, 60, 0, 0);
        salesOrder(DC, DECK, 100, 20);
        runGroup(NET);
        assertEquals("", transfersInto(DC));
        assertEquals("MRPXF_DECK|100|N", proposed(DC, "INTERNAL_REQUIREMENT"));
        assertEquals("MRPXF_VENEER|200|N", proposed(DC, "PRODUCT_REQUIREMENT"));
    }

    /** TCASE-44: lanes and stock alone change nothing; without a rule nothing is proposed. */
    @Test
    @Order(26)
    public void testWithoutARuleNothingIsProposed() throws Exception {
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 40, 2);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("MRPXF_SKATE|40|N", proposed(S1, "INTERNAL_REQUIREMENT"));
    }

    /** TCASE-51: the centre's 30 cannot cover 100; all 100 is bought at Store 1. */
    @Test
    @Order(27)
    public void testWhatTheLanesCannotCoverIsBoughtWhole() throws Exception {
        transfersOn();
        stock(S1, BUY01, 0, 100, 0);
        stock(DC, BUY01, 40, 10, 1);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("MRPXF_BUY01|100|N", proposed(S1, "PRODUCT_REQUIREMENT"));
    }

    /** TCASE-54: a slow lane with stock is used, Late, although the supplier is faster; nothing is bought. */
    @Test
    @Order(28)
    public void testASlowLaneIsUsedRatherThanBuying() throws Exception {
        transfersOn();
        stock(S1, BUY02, 0, 100, 0);
        stock(S2, BUY02, 110, 10, 0);
        runGroup(NET);
        assertEquals("MRPXF_S2|100|Y|N|N", transfersInto(S1));
        assertEquals("", proposed(S1, "PRODUCT_REQUIREMENT"));
    }

    // ---- approved and in-flight transfers ---------------------------------------------------------------------

    /** The seven demand types in the engine's own order: a ladder that names every type, transfers included. */
    private static String[] fullLadder() {
        return new String[] {"MRS_DMD_EVT_TYPE", "SALES_ORDER_SHIP:10",
            "MRS_DMD_EVT_TYPE", "MANUF_ORDER_REQ:20", "MRS_DMD_EVT_TYPE", "INTERNAL_REQ_REQ:30",
            "MRS_DMD_EVT_TYPE", "INV_XFER_REQ:40", "MRS_DMD_EVT_TYPE", "TRANSFER_REQ_REQ:50",
            "MRS_DMD_EVT_TYPE", "REQUIRED_MRP:60", "MRS_DMD_EVT_TYPE", "SALES_FORECAST:70"};
    }

    /**
     * TCASE-32: the centre's own order first, then the approved transfer in full; its minimum rebuilds the 30 it
     * lost, and the forecast, served last, is made whole - it absorbs the shortfall.
     */
    @Test
    @Order(29)
    public void testAnApprovedTransferIsServedAfterTheSourcesOwnOrders() throws Exception {
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(DC, SKATE, 100, 2);
        String transfer = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 80, 2, 4, false);
        forecast(DC, SKATE, 80, 7);
        runAlone(DC);
        assertEquals("N", pegOf(transfer).getString("isShort"));
        assertEquals("MRPXF_SKATE|30|N\nMRPXF_SKATE|80|N", proposed(DC, "INTERNAL_REQUIREMENT"));
        assertEquals(1, events(DC, "TRANSFER_REQ_REQ").size());
    }

    /** TCASE-33: a transfer sized to the surplus leaves the centre at its minimum, which then raises nothing. */
    @Test
    @Order(30)
    public void testATransferSizedToTheSurplusLeavesTheMinimumWhole() throws Exception {
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(DC, SKATE, 100, 2);
        transferRequirement("REQ_APPROVED", S1, DC, SKATE, 50, 2, 4, false);
        runAlone(DC);
        assertEquals("", proposed(DC, "INTERNAL_REQUIREMENT"));
    }

    /**
     * TCASE-34: two outbound transfers share one class and are served earliest-wanted first, each its own row. The
     * class is TRANSFER_REQ_REQ, ordered by need date (decision 2026-10-09, item 2).
     */
    @Test
    @Order(31)
    public void testOutboundTransfersAreServedEarliestFirst() throws Exception {
        stock(DC, SKATE, 200, 0, 1);
        String later = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 150, 5, 8, false);
        String sooner = transferRequirement("REQ_APPROVED", S2, DC, SKATE, 150, 2, 5, false);
        runAlone(DC);
        assertEquals("N", pegOf(sooner).getString("isShort"));
        GenericValue second = pegOf(later);
        assertEquals("Y", second.getString("isShort"));
        assertQuantity("unmet", 100, second.getBigDecimal("unmetQuantity"));
    }

    /** TCASE-35: a transfer larger than the surplus is recorded short; the source makes nothing for it. */
    @Test
    @Order(32)
    public void testASourceNeverBuysForAnOutboundTransfer() throws Exception {
        stock(DC, SKATE, 200, 0, 1);
        String transfer = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 300, 2, 5, false);
        Map<String, Object> result = runAlone(DC);
        assertEquals("", proposed(DC, "INTERNAL_REQUIREMENT"));
        assertTrue(messages(result).contains(transfer), messages(result));
        assertQuantity("unmet", 100, pegOf(transfer).getBigDecimal("unmetQuantity"));
    }

    /** TCASE-36: approved, it is supply at Store 1 and demand at the centre; neither run deletes it. */
    @Test
    @Order(33)
    public void testAnApprovedTransferIsSupplyAtOneEndAndDemandAtTheOther() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 100, 6);
        String transfer = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 100, 2, 5, false);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("", proposed(S1, "INTERNAL_REQUIREMENT"));
        List<GenericValue> receipts = events(S1, "TRANSFER_REQ_RECP");
        assertEquals(1, receipts.size());
        assertAt("received on its required-by date", days(5), receipts.get(0).getTimestamp("eventDate"));
        assertEquals(1, events(DC, "TRANSFER_REQ_REQ").size());
        assertEquals("REQ_APPROVED", requirementRow(transfer).getString("statusId"));
    }

    /** TCASE-37: a re-run regenerates its own proposals; they are never counted as supply. */
    @Test
    @Order(34)
    public void testAReRunRegeneratesItsProposals() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 40, 2);
        runGroup(NET);
        runGroup(NET);
        assertEquals("MRPXF_DC|40|Y|N|N", transfersInto(S1));
    }

    /** TCASE-38: once ordered, the requirement is ignored and the stock in flight is counted, once. */
    @Test
    @Order(35)
    public void testAnOrderedTransferIsCountedThroughItsMovementOnly() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 100, 0, 1);
        salesOrder(S1, SKATE, 100, 6);
        transferRequirement("REQ_ORDERED", S1, DC, SKATE, 100, 1, 3, false);
        inFlight(DC, S1, SKATE, 100, "NON_SERIAL_INV_ITEM", 1, 3);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("", proposed(S1, "INTERNAL_REQUIREMENT"));
        assertTrue(events(S1, "TRANSFER_REQ_RECP").isEmpty());
        assertEquals(1, events(S1, "INV_XFER_RECP").size());
    }

    /** TCASE-39: three moving items sum to one quantity, deducted at the centre and credited at Store 1. */
    @Test
    @Order(36)
    public void testStockInFlightIsSummedAcrossItsItems() throws Exception {
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 80, 50, 1);
        inFlight(DC, S1, SKATE, 40, "NON_SERIAL_INV_ITEM", 1, 3);
        inFlight(DC, S1, SKATE, 50, "NON_SERIAL_INV_ITEM", 1, 3);
        inFlight(DC, S1, SKATE, 30, "NON_SERIAL_INV_ITEM", 1, 3);
        runGroup(NET);
        List<GenericValue> in = events(S1, "INV_XFER_RECP");
        assertEquals(1, in.size());
        assertQuantity("received", 120, in.get(0).getBigDecimal("quantity"));
        assertAt("received", days(3), in.get(0).getTimestamp("eventDate"));
        List<GenericValue> out = events(DC, "INV_XFER_REQ");
        assertEquals(1, out.size());
        assertQuantity("sent", -120, out.get(0).getBigDecimal("quantity"));
    }

    /** TCASE-40: a completed transfer is only on hand where it arrived; no movement is counted. */
    @Test
    @Order(37)
    public void testACompletedTransferIsCountedOnceThroughOnHand() throws Exception {
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        String arrived = item(S1, SKATE, 100, "NON_SERIAL_INV_ITEM", null);
        create("InventoryTransfer", "inventoryTransferId", PREFIX + "DONE", "statusId", "IXF_COMPLETE",
                "inventoryItemId", arrived, "facilityId", DC, "facilityIdTo", S1, "sendDate", days(-3),
                "receiveDate", days(-1));
        runGroup(NET);
        assertTrue(events(S1, "INV_XFER_RECP").isEmpty());
        assertTrue(events(DC, "INV_XFER_REQ").isEmpty());
        assertQuantity("on hand", 100, events(S1, "INITIAL_QOH").get(0).getBigDecimal("quantity"));
    }

    /** TCASE-45: with proposals off, approved and moving transfers are still counted at both ends. */
    @Test
    @Order(38)
    public void testWithProposalsOffCommitmentsAreStillCounted() throws Exception {
        rule(PREFIX + "R_NOXFER", NET, 50, "MRS_GEN_XFER_REQ", "N");
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 100, 6);
        transferRequirement("REQ_APPROVED", S1, DC, SKATE, 60, 2, 5, false);
        inFlight(DC, S1, SKATE, 40, "NON_SERIAL_INV_ITEM", 1, 3);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("", proposed(S1, "INTERNAL_REQUIREMENT"));
        assertEquals(1, events(S1, "TRANSFER_REQ_RECP").size());
        assertEquals(1, events(S1, "INV_XFER_RECP").size());
        assertEquals(1, events(DC, "TRANSFER_REQ_REQ").size());
        assertEquals(1, events(DC, "INV_XFER_REQ").size());
    }

    /**
     * TCASE-69: a rule with a ladder and no transfer setting proposes none, and still counts the approved one.
     *
     * <p>Differs from the plan, whose rule ranked sales orders alone: the rule's ladder is authoritative, so such a
     * rule would leave the centre's transfer requirement unplanned (decision 2026-10-10, item 9). The rule here
     * carries the whole seven-type ladder, as the case's "carries the demand ladder" intends; a ladder that leaves
     * transfer requirements out is TCASE-46.</p>
     */
    @Test
    @Order(39)
    public void testARuleWithoutTheSwitchProposesNothingButCountsWhatIsApproved() throws Exception {
        rule(PREFIX + "R_LADDER", NET, 50, fullLadder());
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 80, 10);
        transferRequirement("REQ_APPROVED", S1, DC, SKATE, 40, 2, 5, false);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("MRPXF_SKATE|40|N", proposed(S1, "INTERNAL_REQUIREMENT"));
        assertEquals(1, events(S1, "TRANSFER_REQ_RECP").size());
        assertEquals(1, events(DC, "TRANSFER_REQ_REQ").size());
    }

    /** TCASE-71: proposing is the destination's decision; a source with transfers off still gives. */
    @Test
    @Order(40)
    public void testASourceWithTransfersOffStillGives() throws Exception {
        ruleXfer(PREFIX + "R_STORES", STORES, 10);
        rule(PREFIX + "R_DC_NOXFER", DCS, 10, "MRS_GEN_XFER_REQ", "N");
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 40, 2);
        runGroup(NET);
        assertEquals("MRPXF_DC|40|Y|N|N", transfersInto(S1));
    }

    // ---- netting the source, term by term -----------------------------------------------------------------------

    /** TCASE-9: a bare reservation does not reduce what the centre can be asked to send. */
    @Test
    @Order(41)
    public void testABareReservationDoesNotReduceWhatCanBeSent() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        for (GenericValue i : untracked().from("InventoryItem").where("facilityId", DC, "productId", SKATE)
                .queryList()) {
            i.set("availableToPromiseTotal", new BigDecimal("80"));
            i.store();
        }
        salesOrder(S1, SKATE, 100, 10);
        runAlone(S1);
        assertEquals("MRPXF_DC|100|N|N|N", transfersInto(S1));
    }

    /** TCASE-11: a receipt landing after the ideal ship date delays the transfer to it, Late. */
    @Test
    @Order(42)
    public void testAReceiptCountsFromTheDayItLands() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 40, 10, 1);
        requirement("PRODUCT_REQUIREMENT", "REQ_APPROVED", DC, SKATE, 200, 3);
        salesOrder(S1, SKATE, 100, 4);
        runAlone(S1);
        assertEquals("MRPXF_DC|100|Y|N|N", transfersInto(S1));
        GenericValue transfer = onlyTransferInto(S1);
        assertAt("ships when the receipt lands", days(3), transfer.getTimestamp("requirementStartDate"));
        assertAt("arrives a working day and two days later", arrivalOf(S1, DC, SKATE, days(3)),
                transfer.getTimestamp("requiredByDate"));
        assertAt("ideal", days(4), pegOf(transfer).getTimestamp("idealRequiredByDate"));
    }

    /** TCASE-11, second half: a receipt already landed lets it ship on its ideal date, in time. */
    @Test
    @Order(43)
    public void testAReceiptAlreadyLandedLetsItShipInTime() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 40, 10, 1);
        requirement("PRODUCT_REQUIREMENT", "REQ_APPROVED", DC, SKATE, 200, 0);
        Timestamp due = dueInTimeFrom(S1, DC, SKATE, 4);
        salesOrder(S1, SKATE, 100, due);
        runAlone(S1);
        assertEquals("MRPXF_DC|100|N|N|N", transfersInto(S1));
        assertAt("ship date", idealShipDate(S1, DC, SKATE, due),
                onlyTransferInto(S1).getTimestamp("requirementStartDate"));
    }

    /** TCASE-12: an approved production run requirement's output counts from its required-by date. */
    @Test
    @Order(44)
    public void testAnApprovedProductionRunCountsFromItsRequiredByDate() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(PLANT, SKATE, 0, 0, 0);
        requirement("INTERNAL_REQUIREMENT", "REQ_APPROVED", PLANT, SKATE, 100, 2);
        salesOrder(S1, SKATE, 60, 11);
        runAlone(S1);
        assertEquals("MRPXF_PLANT|60|N|N|N", transfersInto(S1));
    }

    /** TCASE-12, second half: output landing too late makes the plant the earliest late candidate. */
    @Test
    @Order(45)
    public void testLateProductionRunOutputMakesTheTransferLate() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(PLANT, SKATE, 0, 0, 0);
        requirement("INTERNAL_REQUIREMENT", "REQ_APPROVED", PLANT, SKATE, 100, 9);
        salesOrder(S1, SKATE, 60, 11);
        runAlone(S1);
        assertEquals("MRPXF_PLANT|60|Y|N|N", transfersInto(S1));
        assertAt("ship date", days(9), onlyTransferInto(S1).getTimestamp("requirementStartDate"));
    }

    /** TCASE-13: the centre's own order due before the ship date nets: it can spare 30, too little for 100. */
    @Test
    @Order(46)
    public void testTheCentresOwnOrderNetsWhenDueBeforeTheShipDate() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(DC, SKATE, 120, 1);
        salesOrder(S1, SKATE, 100, 10);
        runAlone(S1);
        assertEquals("", transfersInto(S1));
    }

    /**
     * TCASE-13, the order due after the ship date but inside the horizon: it still comes first, so the centre can
     * spare 30 and is passed over.
     *
     * <p>Differs from the cases document, which has the centre spare 150 here: what a source can spare is decided in
     * its own priority order, where its sales orders (class 10) rank ahead of transfer requirements (class 50) and
     * net against a transfer whatever their date inside the horizon (decision 2026-10-09, items 2 and 6). An order
     * beyond the horizon belongs to a later plan, which the next test shows.</p>
     */
    @Test
    @Order(47)
    public void testTheCentresLaterOrderInTheHorizonStillComesFirst() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(DC, SKATE, 120, 20);
        salesOrder(S1, SKATE, 100, 10);
        runAlone(S1);
        assertEquals("", transfersInto(S1));
    }

    /** TCASE-13: an order of the centre's beyond the horizon belongs to a later plan, and does not stop it shipping. */
    @Test
    @Order(48)
    public void testTheCentresOrderBeyondTheHorizonDoesNotStopItShipping() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(DC, SKATE, 120, 40);
        salesOrder(S1, SKATE, 100, 10);
        runAlone(S1);
        assertEquals("MRPXF_DC|100|N|N|N", transfersInto(S1));
    }

    /** TCASE-14: a run's output is added and its components net less what was issued: 100 + 100 - 40. */
    @Test
    @Order(49)
    public void testProductionRunsNetThemselvesOut() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 100, 0, 1);
        create("WorkEffort", "workEffortId", PREFIX + "RUN", "workEffortTypeId", "PROD_ORDER_HEADER",
                "currentStatusId", "PRUN_RUNNING", "facilityId", DC, "quantityToProduce", new BigDecimal("100"),
                "quantityProduced", BigDecimal.ZERO, "estimatedCompletionDate", days(2));
        create("WorkEffortGoodStandard", "workEffortId", PREFIX + "RUN", "productId", SKATE,
                "workEffortGoodStdTypeId", "PRUN_PROD_DELIV", "statusId", "WEGS_CREATED", "fromDate", days(-1),
                "estimatedQuantity", 100.0);
        create("WorkEffort", "workEffortId", PREFIX + "TASK", "workEffortTypeId", "PROD_ORDER_TASK",
                "workEffortParentId", PREFIX + "RUN", "currentStatusId", "PRUN_RUNNING", "facilityId", DC,
                "estimatedStartDate", days(1));
        create("WorkEffortGoodStandard", "workEffortId", PREFIX + "TASK", "productId", SKATE,
                "workEffortGoodStdTypeId", "PRUNT_PROD_NEEDED", "statusId", "WEGS_CREATED", "fromDate", days(-1),
                "estimatedQuantity", 60.0);
        String issuedFrom = item(DC, SKATE, 0, "NON_SERIAL_INV_ITEM", null);
        create("WorkEffortInventoryAssign", "workEffortId", PREFIX + "TASK", "inventoryItemId", issuedFrom,
                "quantity", 20.0);
        salesOrder(S1, SKATE, 160, 10);
        runAlone(S1);
        assertEquals("MRPXF_DC|160|N|N|N", transfersInto(S1));
    }

    /** TCASE-15 (internal-requirement half): an approved but unreleased requirement withholds nothing. */
    @Test
    @Order(50)
    public void testAnUnreleasedProductionRunRequirementWithholdsNothing() throws Exception {
        transfersOn();
        product(PREFIX + "KIT", "FINISHED_GOOD", 0L);
        create("ProductAssoc", "productId", PREFIX + "KIT", "productIdTo", SKATE, "productAssocTypeId",
                "MANUF_COMPONENT", "fromDate", days(-1), "quantity", BigDecimal.ONE);
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        requirement("INTERNAL_REQUIREMENT", "REQ_APPROVED", DC, PREFIX + "KIT", 100, 3);
        salesOrder(S1, SKATE, 100, 10);
        runAlone(S1);
        assertEquals("MRPXF_DC|100|N|N|N", transfersInto(S1));
    }

    /** TCASE-16: serialised stock counts one per item, and only while available: 90 can go. */
    @Test
    @Order(51)
    public void testSerialisedStockCountsOnlyWhileItCanMove() throws Exception {
        assertEquals("MRPXF_DC|90|N|N|N", serialisedTransferFor(90));
    }

    /** TCASE-16: of the 100 items, the defective and the already-moving ones are not offered, so 91 cannot go. */
    @Test
    @Order(52)
    public void testSerialisedStockNotAvailableIsNotOffered() throws Exception {
        assertEquals("", serialisedTransferFor(91));
    }

    private String serialisedTransferFor(long wanted) throws Exception {
        transfersOn();
        String serial = PREFIX + "SERIAL";
        product(serial, "FINISHED_GOOD", null);
        stock(S1, serial, 0, 0, 0);
        stock(DC, serial, 0, 0, 1);
        for (int i = 0; i < 100; i++) {
            item(DC, serial, 1, "SERIALIZED_INV_ITEM", i < 90 ? "INV_AVAILABLE"
                    : i < 95 ? "INV_DEFECTIVE" : "INV_BEING_TRANSFERED");
        }
        salesOrder(S1, serial, wanted, 10);
        runAlone(S1);
        return transfersInto(S1, serial);
    }

    /**
     * TCASE-17: non-serialised stock moving out comes off what the centre can spare. The moving item adds 60 to the
     * centre's 200 and the 60 leaving comes off again, less the minimum of 50: 150 can go, 151 cannot.
     */
    @Test
    @Order(53)
    public void testNonSerialisedStockInFlightComesOff() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        inFlight(DC, S2, SKATE, 60, "NON_SERIAL_INV_ITEM", 1, 3);
        salesOrder(S1, SKATE, 151, 10);
        runAlone(S1);
        assertEquals("", transfersInto(S1));
    }

    /** TCASE-17: a serialised item in flight is already off the count by its status; it is not taken twice. */
    @Test
    @Order(54)
    public void testSerialisedStockInFlightIsNotSubtractedTwice() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        inFlight(DC, S2, SKATE, 1, "SERIALIZED_INV_ITEM", 1, 3);
        salesOrder(S1, SKATE, 150, 10);
        runAlone(S1);
        assertEquals("MRPXF_DC|150|N|N|N", transfersInto(S1));
    }

    // ---- claims within a run, and who may draw on whom -----------------------------------------------------------

    /**
     * TCASE-10 and TCASE-53: Store 1, planned first, takes 100 of the centre's 150; Store 3 finds 50 and makes its
     * 100 itself, not Short.
     *
     * <p>Differs from the cases document's "a proposal is never demand at its source": a transfer proposed earlier in
     * the group run is demand at its source when the source is planned later in the same run, consuming only, so the
     * centre's plan shows it as TRANSFER_REQ_REQ (decision 2026-10-09, item 2). What holds is that the centre raises
     * nothing for it and that it is not Short when the centre covers it.</p>
     */
    @Test
    @Order(55)
    public void testAClaimInTheRunReducesWhatTheNextStoreFinds() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(S3, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 100, 10);
        salesOrder(S3, SKATE, 100, 10);
        runGroup(NET);
        assertEquals("MRPXF_DC|100|N|N|N", transfersInto(S1));
        assertEquals("", transfersInto(S3, SKATE));
        assertEquals("MRPXF_SKATE|100|N", proposed(S3, "INTERNAL_REQUIREMENT"));
        assertEquals("", proposed(DC, "INTERNAL_REQUIREMENT"), "the centre raises nothing for the proposal");
        assertEquals("", proposed(DC, "PRODUCT_REQUIREMENT"));
        assertEquals(1, events(DC, "TRANSFER_REQ_REQ").size(), "the centre plans it as consuming-only demand");
    }

    /**
     * TCASE-18: a proposal left by an earlier run is wiped up front and never read as a claim. The earlier run planned
     * under the store's own rule: a run replaces only the plan of its rule (Scenario Planning).
     */
    @Test
    @Order(56)
    public void testAnEarlierRunsProposalIsNeverAClaim() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(S3, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        String earlier = transferRequirement("REQ_PROPOSED", S3, DC, SKATE, 150, 5, 8, false);
        untrackedDelegator().storeByCondition("Requirement", UtilMisc.toMap("mrpRuleId", PREFIX + "R_XFER"),
                EntityCondition.makeCondition("requirementId", earlier));
        salesOrder(S1, SKATE, 100, 10);
        salesOrder(S3, SKATE, 100, 10);
        runGroup(NET);
        assertEquals("MRPXF_DC|100|N|N|N", transfersInto(S1));
        assertEquals("", transfersInto(S3, SKATE));
    }

    /** TCASE-52: the centre's own rule releases its floor: it can spare 200 and covers both stores. */
    @Test
    @Order(57)
    public void testTheSourcesRuleDecidesItsFloor() throws Exception {
        ruleXfer(PREFIX + "R_STORES", STORES, 10);
        rule(PREFIX + "R_DC", DCS, 10, "MRS_GEN_XFER_REQ", "Y", "MRS_XFER_KEEP_MINSTK", "N");
        stock(S1, SKATE, 0, 0, 0);
        stock(S3, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 100, 10);
        salesOrder(S3, SKATE, 100, 10);
        runGroup(NET);
        assertEquals("MRPXF_DC|100|N|N|N", transfersInto(S1));
        assertEquals("MRPXF_DC|100|N|N|N", transfersInto(S3));
    }

    /** TCASE-55: Store 2 draws on Store 3, planned after it. */
    @Test
    @Order(58)
    public void testAStoreDrawsOnlyOnPeersPlannedAfterIt() throws Exception {
        transfersOn();
        stock(S2, SKATE, 0, 0, 0);
        stock(S3, SKATE, 60, 20, 0);
        salesOrder(S2, SKATE, 30, 10);
        runGroup(NET);
        assertEquals("MRPXF_S3|30|N|N|N", transfersInto(S2));
    }

    /** TCASE-55: Store 3 never draws on Store 2, planned before it; its shortfall is made at Store 3. */
    @Test
    @Order(59)
    public void testAStoreNeverDrawsOnAPeerPlannedBeforeIt() throws Exception {
        transfersOn();
        stock(S2, SKATE, 100, 40, 0);
        stock(S3, SKATE, 0, 0, 0);
        salesOrder(S3, SKATE, 30, 10);
        runGroup(NET);
        assertEquals("", transfersInto(S3, SKATE));
        assertEquals("MRPXF_SKATE|30|N", proposed(S3, "INTERNAL_REQUIREMENT"));
    }

    /** TCASE-56: a stores-only run draws on the centre, which it does not plan. */
    @Test
    @Order(60)
    public void testASourceOutsideTheRunIsAlwaysAllowed() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 40, 2);
        runGroup(STORES);
        assertEquals("MRPXF_DC|40|Y|N|N", transfersInto(S1));
        assertNull(header(DC), "the centre is not planned");
    }

    /** TCASE-57: Store 4, reached by no group lane, uses its own facility lane. */
    @Test
    @Order(61)
    public void testAFacilityNoGroupLaneReachesUsesItsOwnLane() throws Exception {
        transfersOn();
        stock(S4, SKATE, 0, 20, 0);
        stock(DC, SKATE, 200, 50, 1);
        runGroup(NET);
        assertEquals("MRPXF_DC|20|Y|N|N", transfersInto(S4));
    }

    /** TCASE-57: a reporting group no lane uses does not switch a facility's own lanes off. */
    @Test
    @Order(62)
    public void testAReportingGroupDoesNotSwitchAFacilitysLanesOff() throws Exception {
        transfersOn();
        group(PREFIX + "REPORTING", null, S4);
        stock(S4, SKATE, 0, 20, 0);
        stock(DC, SKATE, 200, 50, 1);
        runGroup(NET);
        assertEquals("MRPXF_DC|20|Y|N|N", transfersInto(S4));
    }

    /**
     * TCASE-57: joining a group a lane reaches takes that group's lanes instead. Store 4 joins the stores and is
     * planned first of them; Store 3, a peer planned after it, can spare 40, reachable only through the stores' own
     * lane, with no transit recorded and no days to ship, so even the undated top-up arrives in time.
     */
    @Test
    @Order(63)
    public void testJoiningALanedGroupTakesItsLanesInstead() throws Exception {
        transfersOn();
        member(STORES, S4, 4);
        stock(S4, SKATE, 0, 20, 0);
        stock(S3, SKATE, 60, 20, 0);
        stock(DC, SKATE, 200, 50, 1);
        runGroup(NET);
        assertEquals("MRPXF_S3|20|N|N|N", transfersInto(S4));
    }

    // ---- the remainder sent to a source ---------------------------------------------------------------------------

    private void storesSendTheRemainderUp() throws Exception {
        ruleXferUp(PREFIX + "R_STORES_UP", STORES, 10);
        ruleXfer(PREFIX + "R_NET", NET, 50);
    }

    /** NET-60 of the cases: Store 1 short 60 (an order due Friday, +4), Store 2, Store 3 and the centre 10 each. */
    private void net60(long plantOnHand, long dcOnHand) throws Exception {
        net60(plantOnHand, dcOnHand, false);
    }

    /**
     * NET-60, Store 1's order due four days out or, with inTimeFromTheCentre, when the centre can meet it ({@link
     * #dueInTimeFrom}), dated once the centre's days to ship are on file.
     */
    private void net60(long plantOnHand, long dcOnHand, boolean inTimeFromTheCentre) throws Exception {
        stock(S1, SKATE, 0, 0, 0);
        stock(S2, SKATE, 50, 40, 0);
        stock(S3, SKATE, 30, 20, 0);
        stock(DC, SKATE, dcOnHand, 50, 1);
        if (plantOnHand >= 0) {
            stock(PLANT, SKATE, plantOnHand, 0, 0);
        }
        salesOrder(S1, SKATE, 60, inTimeFromTheCentre ? dueInTimeFrom(S1, DC, SKATE, 4) : days(4));
    }

    /**
     * The one residual into a destination, checked as its source has re-dated it (decision 2026-10-09, item 3):
     * from that source, required by its ship date walked forward by the legs - the source's days to ship through its
     * working calendar, then the transit - and Late exactly when that arrival falls after its ideal date. The
     * destination's receipt has moved to the arrival. Every caller's source covers the residual whole within the
     * horizon, so it is not Short: late before short (decision 2026-10-28, ruling 9).
     */
    private GenericValue assertResidual(String destination, String source, long quantity) throws Exception {
        GenericValue residual = onlyTransferInto(destination);
        assertEquals(source, residual.getString("facilityIdFrom"));
        assertEquals("Y", residual.getString("isXferResidual"));
        GenericValue peg = pegOf(residual);
        assertEquals("N", peg.getString("isShort"));
        assertQuantity("quantity", quantity, residual.getBigDecimal("quantity"));
        assertNull(peg.getBigDecimal("unmetQuantity"), "its source covers it");
        assertFalse(residual.getTimestamp("requirementStartDate").before(now()), "never ships before the run");
        assertAt("required by the arrival", arrivalOf(destination, source, residual.getString("productId"),
                residual.getTimestamp("requirementStartDate")), residual.getTimestamp("requiredByDate"));
        boolean late = residual.getTimestamp("requiredByDate").after(peg.getTimestamp("idealRequiredByDate"));
        assertEquals(late ? "Y" : "N",
                peg.getString("isLate"),
                "late exactly when it arrives after it is wanted");
        List<GenericValue> receipts = events(destination, "PROP_TRANSFER_RECP");
        assertEquals(1, receipts.size());
        assertAt("the receipt follows the arrival", residual.getTimestamp("requiredByDate"),
                receipts.get(0).getTimestamp("eventDate"));
        return residual;
    }

    /**
     * TCASE-60: the centre is last; it takes the whole 100 as a residual, serves 30 and buys 70 in the same run.
     * Every requirement the group run proposes names the group. The part is bought, not made, so no source can make
     * it from its spare and the residual still goes to the last candidate (decision 2026-10-09, item 11).
     */
    @Test
    @Order(64)
    public void testTheRemainderGoesWholeToTheLastSourceWhichPlansIt() throws Exception {
        storesSendTheRemainderUp();
        stock(S1, BUY01, 0, 100, 0);
        stock(DC, BUY01, 40, 10, 1);
        runGroup(NET);
        assertEquals("MRPXF_DC|100|Y|Y|N", transfersInto(S1));
        GenericValue residual = assertResidual(S1, DC, 100);
        assertEquals("", proposed(S1, "PRODUCT_REQUIREMENT"));
        assertEquals("MRPXF_BUY01|70|N", proposed(DC, "PRODUCT_REQUIREMENT"));
        assertEquals(NET, residual.getString("facilityGroupId"));
        assertEquals(NET, proposedRows(DC, "PRODUCT_REQUIREMENT").get(0).getString("facilityGroupId"));
    }

    /**
     * TCASE-61: none can spare 60; the plant, last, takes it, serves 55 and makes 5. No candidate has a wheel to spare,
     * so none can make the boards it lacks from its spare and the residual falls back to the last candidate
     * (decision 2026-10-09, item 11).
     */
    @Test
    @Order(65)
    public void testTheLastSourceServesWhatItCanAndSourcesTheRest() throws Exception {
        storesSendTheRemainderUp();
        net60(55, 60);
        runGroup(NET);
        assertEquals("MRPXF_PLANT|60|Y|Y|N", transfersInto(S1));
        assertResidual(S1, PLANT, 60);
        assertEquals("MRPXF_SKATE|5|N", proposed(PLANT, "INTERNAL_REQUIREMENT"));
    }

    /** TCASE-62: the plant can spare 100: an ordinary transfer, however far down the list. */
    @Test
    @Order(66)
    public void testACandidateFarDownTheListThatCoversItIsAnOrdinaryTransfer() throws Exception {
        storesSendTheRemainderUp();
        net60(100, 60);
        runGroup(NET);
        assertEquals("MRPXF_PLANT|60|Y|N|N", transfersInto(S1));
        assertEquals("", proposed(PLANT, "INTERNAL_REQUIREMENT"));
    }

    /**
     * TCASE-63: outside the run the residual waits; approved, the centre's own run buys for it. A single-facility
     * run names no group on what it proposes.
     */
    @Test
    @Order(67)
    public void testOutsideTheRunOnlyAnApprovedResidualIsDemand() throws Exception {
        storesSendTheRemainderUp();
        stock(S1, BUY01, 0, 100, 0);
        stock(DC, BUY01, 40, 10, 1);
        runGroup(STORES);
        GenericValue residual = onlyTransferInto(S1);
        assertEquals("Y", residual.getString("isXferResidual"));
        assertNull(header(DC), "the centre is not planned");
        GenericValue approved = untracked().from("Requirement").where("requirementId",
                residual.getString("requirementId")).queryOne();
        approved.set("statusId", "REQ_APPROVED");
        approved.store();
        runAlone(DC);
        assertEquals("MRPXF_BUY01|70|N", proposed(DC, "PRODUCT_REQUIREMENT"));
        assertNull(proposedRows(DC, "PRODUCT_REQUIREMENT").get(0).getString("facilityGroupId"));
    }

    /** TCASE-64: a second run replaces the residual and the centre's purchase; neither doubles. */
    @Test
    @Order(68)
    public void testARerunReplacesTheResidualAndItsPurchase() throws Exception {
        storesSendTheRemainderUp();
        stock(S1, BUY01, 0, 100, 0);
        stock(DC, BUY01, 40, 10, 1);
        runGroup(NET);
        runGroup(NET);
        assertEquals("MRPXF_DC|100|Y|Y|N", transfersInto(S1));
        assertEquals("MRPXF_BUY01|70|N", proposed(DC, "PRODUCT_REQUIREMENT"));
    }

    /**
     * TCASE-66: the centre can spare 70; it covers the 60 and the plant is never asked. The order is due when the
     * centre can meet it ({@link #dueInTimeFrom}), never before four days out, so the centre is in time on any day.
     */
    @Test
    @Order(69)
    public void testTheSearchStopsAtTheFirstThatCovers() throws Exception {
        storesSendTheRemainderUp();
        net60(55, 120, true);
        runGroup(NET);
        assertEquals("MRPXF_DC|60|N|N|N", transfersInto(S1));
        assertEquals("", proposed(PLANT, "INTERNAL_REQUIREMENT"));
    }

    /**
     * TCASE-67: Store 3, last of the stores, has no candidate for the board; it is made there and the run says why.
     * With no candidate at all there is none to make it from its spare either (decision 2026-10-09, item 11).
     */
    @Test
    @Order(70)
    public void testWithNoCandidateTheRemainderStaysAndTheRunSaysSo() throws Exception {
        storesSendTheRemainderUp();
        stock(S1, SKATE, 30, 0, 0);
        stock(S2, SKATE, 30, 0, 0);
        stock(S3, SKATE, 0, 0, 0);
        salesOrder(S3, SKATE, 40, 2);
        Map<String, Object> result = runGroup(NET);
        assertEquals("", transfersInto(S3, SKATE));
        assertEquals("MRPXF_SKATE|40|N", proposed(S3, "INTERNAL_REQUIREMENT"));
        assertTrue(messages(result).contains("No facility on the lanes into MRPXF_S3"), messages(result));
    }

    /**
     * TCASE-68: without the plant on the stores' lanes the centre is last and receives the 60 as a residual. It
     * serves its 10 and makes the other 50 itself.
     *
     * <p>Differs from the cases document, where the centre sources its 50 through its own lane to the plant: a
     * facility that receives a residual serves what it can spare and makes or buys the rest itself, never searching
     * its own lanes for the residual's product, so a residual is always one hop (decision 2026-10-09, item 7). The
     * wheels for those 50 boards are searched on that lane like any other component (item 10), but the plant has
     * none to spare and the centre's rule keeps a remainder where it is, so nothing comes into the centre.</p>
     *
     * <p>No candidate on Store 1's lanes has a wheel to spare, so none can make the boards from its spare and the
     * residual falls back to the last candidate, the centre (decision 2026-10-09, item 11).</p>
     */
    @Test
    @Order(71)
    public void testTheLastSourceMakesWhatItCannotSpareOfAResidual() throws Exception {
        storesSendTheRemainderUp();
        expireGroupLane(PLANTS, STORES);
        net60(100, 60);
        runGroup(NET);
        assertResidual(S1, DC, 60);
        assertEquals("", transfersInto(DC), "the centre never passes the residual on");
        assertEquals("MRPXF_SKATE|50|N", proposed(DC, "INTERNAL_REQUIREMENT"));
    }

    /** TCASE-70: proposals off stops the residual too; the 100 is bought at Store 1. */
    @Test
    @Order(72)
    public void testWithProposalsOffThereIsNoResidual() throws Exception {
        rule(PREFIX + "R_STORES_OFF", STORES, 10, "MRS_GEN_XFER_REQ", "N", "MRS_XFER_RESID_ENUM",
                "MRP_RESID_SOURCE");
        stock(S1, BUY01, 0, 100, 0);
        stock(DC, BUY01, 40, 10, 1);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("MRPXF_BUY01|100|N", proposed(S1, "PRODUCT_REQUIREMENT"));
        assertEquals("", proposed(DC, "PRODUCT_REQUIREMENT"));
    }

    /** TCASE-73: released, the centre spends its buffer on the residual and its own minimum rebuys it. */
    @Test
    @Order(73)
    public void testAReleasedFloorIsSpentOnTheResidualAndRebuilt() throws Exception {
        ruleXferUp(PREFIX + "R_STORES_UP", STORES, 10);
        rule(PREFIX + "R_DC_RELEASED", DCS, 10, "MRS_GEN_XFER_REQ", "Y", "MRS_XFER_KEEP_MINSTK", "N");
        stock(S1, BUY01, 0, 100, 0);
        stock(DC, BUY01, 40, 10, 1);
        runGroup(NET);
        assertEquals("MRPXF_BUY01|10|N\nMRPXF_BUY01|60|N", proposed(DC, "PRODUCT_REQUIREMENT"));
    }

    /** TCASE-74: a rule that leaves the residual setting out keeps the remainder at the destination. */
    @Test
    @Order(74)
    public void testAnAbsentResidualSettingKeepsTheRemainderWhereItIs() throws Exception {
        rule(PREFIX + "R_STORES", STORES, 10, "MRS_GEN_XFER_REQ", "Y");
        stock(S1, BUY01, 0, 100, 0);
        stock(DC, BUY01, 40, 10, 1);
        runGroup(NET);
        assertEquals("", transfersInto(S1));
        assertEquals("MRPXF_BUY01|100|N", proposed(S1, "PRODUCT_REQUIREMENT"));
    }

    /**
     * TCASE-75: the store's remainder follows the store's rule to the centre. The centre serves its 10 and makes
     * the other 50 boards itself, although its own rule would send a remainder of its own to the plant. The 200
     * wheels those 50 boards need are a component like any other: searched on the centre's own lane, which leads to
     * the plant; the plant has none to spare, so the centre's rule sends them to it as a residual of wheels and the
     * plant buys them.
     *
     * <p>Differs from the cases document, where the centre's 50 boards go on to the plant as a second residual: a
     * residual received is never passed on, so it never becomes a chain (decision 2026-10-09, item 7). The centre's
     * MRP_RESID_SOURCE governs shortfalls of its own demand and of the components it makes a residual from, never
     * the residual's own product (decision 2026-10-09, item 10).</p>
     *
     * <p>No candidate on Store 1's lanes has a wheel to spare, so the residual falls back to the last candidate, the
     * centre, which buys or transfers what it lacks (decision 2026-10-09, item 11).</p>
     */
    @Test
    @Order(75)
    public void testAResidualReceivedIsNeverPassedOn() throws Exception {
        ruleXferUp(PREFIX + "R_STORES_UP", STORES, 10);
        ruleXferUp(PREFIX + "R_DC_UP", DCS, 10);
        ruleXfer(PREFIX + "R_NET", NET, 50);
        expireGroupLane(PLANTS, STORES);
        net60(40, 60);
        runGroup(NET);
        assertResidual(S1, DC, 60);
        assertEquals("", transfersInto(DC, SKATE), "the boards are never sent on");
        assertEquals("MRPXF_SKATE|50|N", proposed(DC, "INTERNAL_REQUIREMENT"));
        assertEquals("", proposed(PLANT, "INTERNAL_REQUIREMENT"));
        GenericValue wheels = onlyTransferInto(DC, WHEEL);
        assertEquals(PLANT, wheels.getString("facilityIdFrom"));
        assertEquals("Y", wheels.getString("isXferResidual"));
        assertQuantity("four wheels a board", 200, wheels.getBigDecimal("quantity"));
        assertEquals("", proposed(DC, "PRODUCT_REQUIREMENT", WHEEL));
        assertEquals("MRPXF_WHEEL|200|N", proposed(PLANT, "PRODUCT_REQUIREMENT", WHEEL));
    }

    /**
     * The centre receives Store 1's remainder as a residual and makes the 50 boards it cannot spare; the 200 wheels
     * they need come by transfer from the plant, which has wheels to spare on the centre's own lane, so nothing is
     * bought for them. The plant could spare boards too, but is not asked: a residual's own product is never sent on,
     * while the components it is made from are searched like any other component (decision 2026-10-09, item 10).
     * The centre receives the residual by the fallback: the plant's wheels are not on Store 1's lanes, and no
     * candidate that is - Store 2, Store 3, the centre - has a wheel to spare (item 11).
     */
    @Test
    @Order(76)
    public void testAResidualsComponentsAreTransferredFromTheReceiversOwnLane() throws Exception {
        storesSendTheRemainderUp();
        expireGroupLane(PLANTS, STORES);
        net60(100, 60);
        item(PLANT, WHEEL, 300, "NON_SERIAL_INV_ITEM", null);
        runGroup(NET);
        assertResidual(S1, DC, 60);
        assertEquals("", transfersInto(DC, SKATE), "the boards are never sent on");
        assertEquals("MRPXF_SKATE|50|N", proposed(DC, "INTERNAL_REQUIREMENT"));
        GenericValue wheels = onlyTransferInto(DC, WHEEL);
        assertEquals(PLANT, wheels.getString("facilityIdFrom"));
        assertEquals("N", wheels.getString("isXferResidual"));
        assertEquals("N", pegOf(wheels).getString("isShort"));
        assertQuantity("four wheels a board", 200, wheels.getBigDecimal("quantity"));
        assertEquals("", proposed(DC, "PRODUCT_REQUIREMENT", WHEEL), "nothing bought for the wheels");
        assertEquals("", proposed(PLANT, "PRODUCT_REQUIREMENT", WHEEL));
        assertEquals("", proposed(PLANT, "INTERNAL_REQUIREMENT"));
    }

    /**
     * Decision 2026-10-09, item 11's network: the skateboard made of a deck and four wheels, the deck of two veneers.
     * Store 1 wants 60 boards on day 10 and no candidate holds a board. Its candidates in lane order are Store 2,
     * which has 200 veneers but no wheel, the centre, and the plant, last; Store 3 does not stock the board. The
     * centre has the veneers given and 240 wheels on hand.
     */
    private void boardsMadeOfDecksAndWheels(long centreVeneers) throws Exception {
        storesSendTheRemainderUp();
        create("ProductAssoc", "productId", SKATE, "productIdTo", DECK, "productAssocTypeId", "MANUF_COMPONENT",
                "fromDate", days(-1), "quantity", BigDecimal.ONE);
        stock(S1, SKATE, 0, 0, 0);
        stock(S2, SKATE, 0, 0, 0);
        stock(S2, VENEER, 200, 0, 0);
        stock(DC, SKATE, 0, 0, 1);
        stock(DC, DECK, 0, 0, 0);
        stock(DC, VENEER, centreVeneers, 0, 0);
        item(DC, WHEEL, 240, "NON_SERIAL_INV_ITEM", null);
        stock(PLANT, SKATE, 0, 0, 0);
        stock(PLANT, DECK, 0, 0, 0);
        stock(PLANT, VENEER, 0, 0, 0);
        salesOrder(S1, SKATE, 60, 10);
    }

    /**
     * Decision 2026-10-09, item 11: a residual goes to the first candidate that can make it from its own spare
     * components. Store 2, first on Store 1's lanes, has veneers but no wheel and is skipped; the centre has the 240
     * wheels and the 120 veneers 60 boards need, so it takes the residual rather than the plant, the last candidate.
     * The centre makes the 60 decks and the 60 boards and buys nothing; the plant is not asked.
     */
    @Test
    @Order(77)
    public void testAResidualGoesToTheFirstSourceThatCanMakeItFromItsSpare() throws Exception {
        boardsMadeOfDecksAndWheels(120);
        runGroup(NET);
        assertResidual(S1, DC, 60);
        assertEquals("MRPXF_DECK|60|N\nMRPXF_SKATE|60|N", proposed(DC, "INTERNAL_REQUIREMENT"));
        assertEquals("", proposed(DC, "PRODUCT_REQUIREMENT"), "nothing bought for the wheels or the veneers");
        assertEquals("", transfersInto(DC), "nothing comes into the centre");
        assertEquals("", proposed(PLANT, "INTERNAL_REQUIREMENT"));
        assertEquals("", proposed(S2, "INTERNAL_REQUIREMENT"));
    }

    /**
     * Decision 2026-10-09, item 11: when no candidate can make the residual from its spare it falls back to the last
     * candidate, as before. Store 2 has no wheel and the centre only 100 of the 120 veneers, so the plant receives
     * the 60 boards, makes them and their decks, and buys the wheels and the veneers; the centre gives nothing.
     */
    @Test
    @Order(78)
    public void testAResidualNoSourceCanMakeFromItsSpareFallsBackToTheLastSource() throws Exception {
        boardsMadeOfDecksAndWheels(100);
        runGroup(NET);
        assertResidual(S1, PLANT, 60);
        assertEquals("", proposed(DC, "INTERNAL_REQUIREMENT"));
        assertEquals("MRPXF_DECK|60|N\nMRPXF_SKATE|60|N", proposed(PLANT, "INTERNAL_REQUIREMENT"));
        assertEquals("MRPXF_WHEEL|240|N", proposed(PLANT, "PRODUCT_REQUIREMENT", WHEEL), "four wheels a board");
        List<GenericValue> veneers = proposedRows(PLANT, "PRODUCT_REQUIREMENT").stream()
                .filter(row -> VENEER.equals(row.getString("productId"))).collect(Collectors.toList());
        assertEquals(1, veneers.size());
        assertQuantity("two veneers a deck", 120, veneers.get(0).getBigDecimal("quantity"));
    }

    /**
     * Decision 2026-10-09, item 11, agreed refinement: a residual a source already holds claims its parts as well as
     * its product. The centre holds a residual of 60 boards for Store 3, approved in an earlier run, which takes its
     * 240 wheels and 120 veneers. Store 1's new residual therefore finds no candidate that can make it from its spare -
     * Store 2 has no wheel, the centre's parts are spoken for - and falls back to the plant, the last candidate. The
     * centre makes the approved residual from its own parts and buys nothing.
     */
    @Test
    @Order(79)
    public void testAResidualASourceHoldsClaimsItsParts() throws Exception {
        boardsMadeOfDecksAndWheels(120);
        transferRequirement("REQ_APPROVED", S3, DC, SKATE, 60, 2, 5, true);
        runGroup(NET);
        assertResidual(S1, PLANT, 60);
        assertEquals("", proposed(DC, "PRODUCT_REQUIREMENT"), "the centre buys nothing for the residual it holds");
        assertEquals("", transfersInto(DC), "nothing comes into the centre");
    }

    /**
     * A destination drawing on its own facility lanes never sends a residual, whatever its rule says: Store 4,
     * reached by no group lane, buys what its lane cannot cover whole (decision 2026-10-09, item 7).
     */
    @Test
    @Order(80)
    public void testAFacilityLaneDestinationNeverSendsAResidual() throws Exception {
        ruleXferUp(PREFIX + "R_S4_UP", STORE4, 10);
        stock(S4, BUY01, 0, 100, 0);
        stock(DC, BUY01, 40, 10, 1);
        runGroup(NET);
        assertEquals("", transfersInto(S4));
        assertEquals("MRPXF_BUY01|100|N", proposed(S4, "PRODUCT_REQUIREMENT"));
    }

    // ---- settings, priority, product lists and the remaining cases ---------------------------------------------

    /** TCASE-2: a product's own list replaces every other lane for that product, and only for it. */
    @Test
    @Order(81)
    public void testAProductListReplacesTheLanesForThatProductOnly() throws Exception {
        transfersOn();
        create("ProductFacilityAssoc", "productId", SKATE, "facilityId", S2, "facilityIdTo", S1,
                "facilityAssocTypeId", LANE, "fromDate", days(-1), "sequenceNum", 1L);
        stock(S1, SKATE, 0, 0, 0);
        stock(S2, SKATE, 60, 40, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 100, 10);
        stock(S1, DECK, 0, 0, 0);
        stock(DC, DECK, 50, 0, 1);
        salesOrder(S1, DECK, 10, 10);
        runGroup(NET);
        assertEquals("MRPXF_DC|10|N|N|N", transfersInto(S1));
        assertEquals("MRPXF_SKATE|100|N", proposed(S1, "INTERNAL_REQUIREMENT"));
    }

    /**
     * TCASE-43: two receipts on one day from two sources merge on the event; the two requirements stay apart.
     *
     * <p>The centre ships at once rather than in the case's three days: a day to ship is working time while a transit
     * is plain days, so the centre's three days to ship and two in transit land on the plant's five days in transit
     * only for a run started in working hours, and on other days the receipts fall at two moments. With no days to
     * ship both transfers arrive on the need's own moment, whatever the day.</p>
     */
    @Test
    @Order(82)
    public void testTwoReceiptsOnOneDayMergeOnTheEventOnly() throws Exception {
        transfersOn();
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 150, 50, 0);
        stock(PLANT, SKATE, 100, 0, 0);
        salesOrder(S1, SKATE, 100, 10);
        salesOrder(S1, SKATE, 100, 10);
        runGroup(NET);
        assertEquals("MRPXF_DC|100|N|N|N\nMRPXF_PLANT|100|N|N|N", transfersInto(S1));
        List<GenericValue> receipts = events(S1, "PROP_TRANSFER_RECP");
        assertEquals(1, receipts.size());
        assertQuantity("merged", 200, receipts.get(0).getBigDecimal("quantity"));
        for (GenericValue transfer : proposedRows(S1, "TRANSFER_REQUIREMENT")) {
            assertTrue(receipts.get(0).getString("eventName")
                    .contains(transfer.getString("requirementId")),
                    "the event names both requirements");
        }
    }

    /**
     * TCASE-46: a ladder written before transfer, ranking only the original five demand types, does not plan the
     * approved transfer requirement on the centre, and the run says so with the count.
     *
     * <p>Differs from the cases document, where such a demand is still planned at its default position and the
     * rule reported as incomplete: the rule's ladder is authoritative, so a type it leaves out is not planned at
     * that facility and the run reports each such type and how many of its demands were left unplanned
     * (decision 2026-10-10, item 9). The next test shows the other half: such a source is no transfer candidate.</p>
     */
    @Test
    @Order(83)
    public void testALadderWithoutTransferLeavesTransferRequirementsUnplanned() throws Exception {
        oldLadderAtTheCentre();
        stock(DC, SKATE, 200, 50, 1);
        transferRequirement("REQ_APPROVED", S1, DC, SKATE, 50, 2, 5, false);
        Map<String, Object> result = runAlone(DC);
        assertTrue(events(DC, "TRANSFER_REQ_REQ").isEmpty(), "not planned at the centre");
        assertTrue(messages(result).contains(
                "demand type Transfer Requirement (TRANSFER_REQ_REQ), so that type is not planned at " + DC + ": 1 demand(s)"),
                messages(result));
        assertTrue(messages(result).contains("demand type Inventory Transfer Out (INV_XFER_REQ)"), messages(result));
    }

    /**
     * TCASE-46, the source side: a centre whose ladder leaves transfer requirements out is not asked to supply
     * Store 1, which makes its own, and the run says why (decision 2026-10-10, item 9).
     */
    @Test
    @Order(84)
    public void testASourceWhoseLadderLeavesTransfersOutIsNoCandidate() throws Exception {
        oldLadderAtTheCentre();
        ruleXfer(PREFIX + "R_STORES", STORES, 10);
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 40, 2);
        Map<String, Object> result = runGroup(NET);
        assertEquals("", transfersInto(S1, SKATE));
        assertEquals("MRPXF_SKATE|40|N", proposed(S1, "INTERNAL_REQUIREMENT"));
        assertTrue(messages(result).contains(DC + " is not asked to supply " + S1), messages(result));
    }

    private void oldLadderAtTheCentre() throws Exception {
        rule(PREFIX + "R_OLD", DCS, 10, "MRS_DMD_EVT_TYPE", "SALES_ORDER_SHIP:10",
                "MRS_DMD_EVT_TYPE", "MANUF_ORDER_REQ:20", "MRS_DMD_EVT_TYPE", "INTERNAL_REQ_REQ:30",
                "MRS_DMD_EVT_TYPE", "REQUIRED_MRP:60", "MRS_DMD_EVT_TYPE", "SALES_FORECAST:70");
    }

    /** TCASE-49: a facility in no group with a rule is governed by none, and proposes nothing. */
    @Test
    @Order(85)
    public void testAFacilityOutsideTheRulesGroupsProposesNothing() throws Exception {
        transfersOn();
        String outside = PREFIX + "OUT";
        facility(outside, "RETAIL_STORE");
        create("FacilityAssoc", "facilityId", DC, "facilityIdTo", outside, "facilityAssocTypeId", LANE,
                "fromDate", days(-1), "sequenceNum", 1L, "transitTime", 1L);
        stock(outside, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(outside, SKATE, 40, 10);
        runAlone(outside);
        assertEquals("", transfersInto(outside));
        assertNull(header(outside).getString("mrpRuleId"),
                "the network's rule must not reach a facility outside its groups");
    }

    /** TCASE-65: transfer's three settings save with valid values; invalid values and a withdrawn one do not. */
    @Test
    @Order(86)
    public void testTheTransferSettingsAreValidatedOnSave() throws Exception {
        create("MrpRule", "mrpRuleId", PREFIX + "R_SAVE", "ruleName", "save");
        defaultFor(PREFIX + "R_SAVE", STORES, 10);
        assertSaved("MRS_GEN_XFER_REQ", "Y");
        assertSaved("MRS_XFER_KEEP_MINSTK", "N");
        assertSaved("MRS_XFER_RESID_ENUM", "MRP_RESID_SOURCE");
        assertRefused("MRS_GEN_XFER_REQ", "Maybe");
        assertRefused("MRS_XFER_KEEP_MINSTK", "X");
        assertRefused("MRS_XFER_RESID_ENUM", "MRP_RESID_X");
        assertRefused("MRS_XFER_BEFORE_BUY", "Y");
    }

    private void assertSaved(String setting, String value) throws Exception {
        Map<String, Object> result = saveSetting(setting, value);
        assertFalse(ServiceUtil.isError(result), setting + "=" + value + ": " + ServiceUtil.getErrorMessage(result));
    }

    private void assertRefused(String setting, String value) throws Exception {
        assertTrue(ServiceUtil.isError(saveSetting(setting, value)), setting + "=" + value + " should be refused");
    }

    private Map<String, Object> saveSetting(String setting, String value) throws Exception {
        return getDispatcher().runSync("createMrpRuleSetting", UtilMisc.toMap("mrpRuleId", PREFIX + "R_SAVE",
                "settingEnumId", setting, "settingValue", value, "userLogin", userLogin()));
    }

    /** TCASE-72: a rule silent on the floor keeps it: 150 cannot cover 160. */
    @Test
    @Order(87)
    public void testAnAbsentFloorSettingKeepsTheFloor() throws Exception {
        ruleXfer(PREFIX + "R_STORES", STORES, 10);
        rule(PREFIX + "R_DC", DCS, 10, "MRS_GEN_XFER_REQ", "Y");
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 160, 10);
        runGroup(NET);
        assertEquals("", transfersInto(S1, SKATE));
    }

    /** TCASE-72: with the floor released in the same rule, the centre can spare 200 and covers 160. */
    @Test
    @Order(88)
    public void testAReleasedFloorLetsTheSourceSpareEverything() throws Exception {
        ruleXfer(PREFIX + "R_STORES", STORES, 10);
        rule(PREFIX + "R_DC", DCS, 10, "MRS_GEN_XFER_REQ", "Y", "MRS_XFER_KEEP_MINSTK", "N");
        stock(S1, SKATE, 0, 0, 0);
        stock(DC, SKATE, 200, 50, 1);
        salesOrder(S1, SKATE, 160, 10);
        runGroup(NET);
        assertEquals("MRPXF_DC|160|N|N|N", transfersInto(S1));
    }

    /**
     * TCASE-76: ranked ahead of sales orders, the transfer is served in full and the order replenished. The ladder
     * names every type so nothing is left unplanned. The transfer is made by hand, with no pegging: a transfer serving
     * a known demand at its destination ranks as that demand (ruling 17), so only one serving none ranks where the
     * ladder puts TRANSFER_REQ_REQ (decision 2026-10-09, items 2 and 6).
     */
    @Test
    @Order(89)
    public void testALadderRankingTransfersFirstServesThemFirst() throws Exception {
        transfersFirstAtTheCentre();
        stock(DC, SKATE, 200, 0, 1);
        salesOrder(DC, SKATE, 100, 2);
        String transfer = madeByHand(transferRequirement("REQ_APPROVED", S1, DC, SKATE, 150, 2, 5, false));
        Map<String, Object> result = runAlone(DC);
        assertFalse(messages(result).contains(transfer), "served in full: " + messages(result));
        assertEquals("MRPXF_SKATE|50|N", proposed(DC, "INTERNAL_REQUIREMENT"));
    }

    /** TCASE-76, default ladder: the order first, the transfer short 50, nothing made for the transfer. */
    @Test
    @Order(90)
    public void testTheDefaultLadderServesTheSourcesOrderFirst() throws Exception {
        stock(DC, SKATE, 200, 0, 1);
        salesOrder(DC, SKATE, 100, 2);
        String transfer = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 150, 2, 5, false);
        runAlone(DC);
        GenericValue approved = pegOf(transfer);
        assertEquals("Y", approved.getString("isShort"));
        assertQuantity("unmet", 50, approved.getBigDecimal("unmetQuantity"));
        assertEquals("", proposed(DC, "INTERNAL_REQUIREMENT"));
    }

    /**
     * TCASE-77: sharing a rank, transfer and order are served by date: the transfer, leaving now, before the order
     * due in three days. A transfer is ordered by when it must leave the source (ruling 17, decision D3), and made by
     * hand, with no pegging, so it ranks where the ladder puts TRANSFER_REQ_REQ.
     */
    @Test
    @Order(91)
    public void testASharedRankIsServedByDate() throws Exception {
        assertEquals("N", sharedRankTransferShortWhenTheOrderIsDue(3));
    }

    /** TCASE-77: sharing a rank, the order due now is served first and the transfer is short. */
    @Test
    @Order(92)
    public void testASharedRankServesTheEarlierOrderFirst() throws Exception {
        assertEquals("Y", sharedRankTransferShortWhenTheOrderIsDue(0));
    }

    private String sharedRankTransferShortWhenTheOrderIsDue(int orderDueInDays) throws Exception {
        rule(PREFIX + "R_DC", DCS, 10, "MRS_DMD_EVT_TYPE", "TRANSFER_REQ_REQ:10",
                "MRS_DMD_EVT_TYPE", "SALES_ORDER_SHIP:10", "MRS_DMD_EVT_TYPE", "MANUF_ORDER_REQ:20",
                "MRS_DMD_EVT_TYPE", "INTERNAL_REQ_REQ:30", "MRS_DMD_EVT_TYPE", "INV_XFER_REQ:40",
                "MRS_DMD_EVT_TYPE", "REQUIRED_MRP:60", "MRS_DMD_EVT_TYPE", "SALES_FORECAST:70");
        stock(DC, SKATE, 200, 0, 1);
        salesOrder(DC, SKATE, 100, orderDueInDays);
        String transfer = madeByHand(transferRequirement("REQ_APPROVED", S1, DC, SKATE, 150, 0, 1, false));
        // A transfer with no pegging has no peg to mark Short: the run names it in its messages instead.
        return messages(runAlone(DC)).contains(transfer) ? "Y" : "N";
    }

    /** A transfer made by hand: the fixture pegs every transfer to its destination's minimum stock, so drop that. */
    private String madeByHand(String requirementId) throws Exception {
        delegator().removeByAnd("RequirementPegging", UtilMisc.toMap("requirementId", requirementId));
        return requirementId;
    }

    /** TCASE-78: the residual setting in force at the run's start is the one the run uses. */
    @Test
    @Order(93)
    public void testTheSettingInForceAtTheStartOfTheRunDecides() throws Exception {
        datedResidualRule(-1);
        assertEquals("MRPXF_DC|100|Y|Y|N", transfersInto(S1));
    }

    /** TCASE-78: a setting not yet in force is not used; the remainder is bought at Store 1. */
    @Test
    @Order(94)
    public void testASettingNotYetInForceIsNotUsed() throws Exception {
        datedResidualRule(60);
        assertEquals("", transfersInto(S1));
        assertEquals("MRPXF_BUY01|100|N", proposed(S1, "PRODUCT_REQUIREMENT"));
    }

    /** RESID_DEST until, and RESID_SOURCE from, a moment the given minutes from now; then a run. */
    private void datedResidualRule(int switchInMinutes) throws Exception {
        String ruleId = PREFIX + "R_DATED";
        Timestamp switchAt = new Timestamp(now().getTime() + switchInMinutes * 60000L);
        create("MrpRule", "mrpRuleId", ruleId, "ruleName", ruleId);
        create("MrpRuleSetting", "mrpRuleId", ruleId, "mrpRuleSettingSeqId", "01", "settingEnumId",
                "MRS_GEN_XFER_REQ", "settingValue", "Y", "fromDate", days(-1));
        create("MrpRuleSetting", "mrpRuleId", ruleId, "mrpRuleSettingSeqId", "02", "settingEnumId",
                "MRS_XFER_RESID_ENUM", "settingValue", "MRP_RESID_DEST", "fromDate", days(-1), "thruDate", switchAt);
        create("MrpRuleSetting", "mrpRuleId", ruleId, "mrpRuleSettingSeqId", "03", "settingEnumId",
                "MRS_XFER_RESID_ENUM", "settingValue", "MRP_RESID_SOURCE", "fromDate", switchAt);
        defaultFor(ruleId, STORES, 10);
        ruleXfer(PREFIX + "R_NET", NET, 50);
        stock(S1, BUY01, 0, 100, 0);
        stock(DC, BUY01, 40, 10, 1);
        runGroup(NET);
    }

    /**
     * Spec section 3: loading the demo network gives no existing facility a rule. The demo's rules are the default
     * rules of the demo's own stores and centre only, no group carries one, and the plant keeps whatever default it
     * had. Only the demo's own MFGX_ rules are read; on a database without the demo there is nothing to check.
     */
    @Test
    @Order(95)
    public void testTheDemoNetworkGivesNoExistingFacilityARule() throws Exception {
        List<String> demoFacilities = List.of("MFG_STORE1", "MFG_STORE2", "MFG_STORE3", "MFG_STORE4", "MFG_DC");
        EntityCondition demoRule = EntityCondition.makeCondition("defaultMrpRuleId", EntityOperator.LIKE, "MFGX_%");
        for (GenericValue facility : EntityQuery.use(delegator()).from("Facility").where(demoRule).queryList()) {
            assertTrue(demoFacilities.contains(facility.getString("facilityId")), facility.getString("facilityId"));
        }
        assertEquals(0,
                EntityQuery.use(delegator()).from("FacilityGroup").where(demoRule).queryCount(),
                "no group carries a demo rule");
    }

    /**
     * Ruling 17: at the source a transfer ranks as the demand it serves at its destination. Store 1's order, though it
     * leaves three days after Store 2's replenishment, is a sales order at the centre and is served first; the
     * replenishment ranks as minimum stock and is short.
     */
    @Test
    @Order(96)
    public void testAStoreOrderGoesAheadOfAnotherStoresReplenishmentAtTheSource() throws Exception {
        stock(DC, SKATE, 100, 0, 1);
        String replenishment = transferRequirement("REQ_APPROVED", S2, DC, SKATE, 100, 0, 2, false);
        String order = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 100, 3, 5, false);
        servedAs(order, "SALES_ORDER_SHIP");
        runAlone(DC);
        assertEquals("N", pegOf(order).getString("isShort"));
        assertEquals("Y", pegOf(replenishment).getString("isShort"));
    }

    /**
     * Ruling 17, decision D3: a store's order through a transfer shares the rank of the centre's own orders, and
     * inside the rank the one that must leave first goes first. The transfer leaves tomorrow though the store needs
     * it only in five days, so it goes ahead of the centre's order due in three.
     */
    @Test
    @Order(97)
    public void testAStoreOrderAndTheSourcesOwnOrderAreServedByWhenTheyMustLeave() throws Exception {
        assertEquals("N", storeOrderShortWhenTheSourcesOrderIsDue(3));
    }

    /** Ruling 17, decision D3: the centre's own order due now leaves first, and the store's order is short. */
    @Test
    @Order(98)
    public void testTheSourcesOrderLeavingFirstIsServedFirst() throws Exception {
        assertEquals("Y", storeOrderShortWhenTheSourcesOrderIsDue(0));
    }

    private String storeOrderShortWhenTheSourcesOrderIsDue(int orderDueInDays) throws Exception {
        stock(DC, SKATE, 100, 0, 1);
        salesOrder(DC, SKATE, 100, orderDueInDays);
        String order = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 100, 1, 5, false);
        servedAs(order, "SALES_ORDER_SHIP");
        runAlone(DC);
        return pegOf(order).getString("isShort");
    }

    /**
     * Ruling 17, decision D2: the centre's ladder plans transfers but not minimum stock, so a transfer serving a
     * store's minimum stock is not planned there, and the run names it.
     */
    @Test
    @Order(99)
    public void testATransferServingATypeTheSourceDoesNotPlanIsNotPlannedThere() throws Exception {
        rule(PREFIX + "R_DC", DCS, 10, "MRS_DMD_EVT_TYPE", "SALES_ORDER_SHIP:10",
                "MRS_DMD_EVT_TYPE", "MANUF_ORDER_REQ:20", "MRS_DMD_EVT_TYPE", "INTERNAL_REQ_REQ:30",
                "MRS_DMD_EVT_TYPE", "INV_XFER_REQ:40", "MRS_DMD_EVT_TYPE", "TRANSFER_REQ_REQ:50",
                "MRS_DMD_EVT_TYPE", "SALES_FORECAST:70");
        stock(DC, SKATE, 200, 0, 1);
        String replenishment = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 50, 2, 5, false);
        Map<String, Object> result = runAlone(DC);
        assertTrue(events(DC, "TRANSFER_REQ_REQ").isEmpty(), "not planned at the centre");
        assertTrue(messages(result).contains("Transfer requirement " + replenishment + " to " + S1
                + " serves Minimum Stock (REQUIRED_MRP) there"),
                messages(result));
    }

    /**
     * Ruling 17, under the same ladder: a transfer serving Store 1's minimum stock ranks as minimum stock, behind
     * the centre's order, so it is short 50 and nothing is made for it.
     */
    @Test
    @Order(100)
    public void testATransferServingAReplenishmentRanksAsMinimumStock() throws Exception {
        transfersFirstAtTheCentre();
        stock(DC, SKATE, 200, 0, 1);
        salesOrder(DC, SKATE, 100, 2);
        String transfer = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 150, 2, 5, false);
        runAlone(DC);
        assertEquals("Y", pegOf(transfer).getString("isShort"));
        assertEquals("", proposed(DC, "INTERNAL_REQUIREMENT"));
    }

    private void transfersFirstAtTheCentre() throws Exception {
        rule(PREFIX + "R_DC", DCS, 10, "MRS_DMD_EVT_TYPE", "TRANSFER_REQ_REQ:5",
                "MRS_DMD_EVT_TYPE", "SALES_ORDER_SHIP:10", "MRS_DMD_EVT_TYPE", "MANUF_ORDER_REQ:20",
                "MRS_DMD_EVT_TYPE", "INTERNAL_REQ_REQ:30", "MRS_DMD_EVT_TYPE", "INV_XFER_REQ:40",
                "MRS_DMD_EVT_TYPE", "REQUIRED_MRP:60", "MRS_DMD_EVT_TYPE", "SALES_FORECAST:70");
    }

    /**
     * Ruling 17, Store 1 to the centre to the plant: the plant's transfer to the centre was passed on from the
     * centre's transfer for Store 1's order, so at the plant it ranks as a sales order, ahead of the centre's own
     * replenishment leaving a day earlier.
     */
    @Test
    @Order(101)
    public void testAChainOfTransfersRanksAsTheOrderAtItsEnd() throws Exception {
        stock(PLANT, SKATE, 100, 0, 1);
        String storeOrder = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 100, 4, 6, false);
        servedAs(storeOrder, "SALES_ORDER_SHIP");
        String replenishment = transferRequirement("REQ_APPROVED", DC, PLANT, SKATE, 100, 0, 3, false);
        String passedOn = transferRequirement("REQ_APPROVED", DC, PLANT, SKATE, 100, 1, 4, false);
        GenericValue peg = pegOf(passedOn);
        peg.set("mrpEventTypeId", "TRANSFER_REQ_REQ");
        peg.set("fromRequirementId", storeOrder);
        peg.store();
        runAlone(PLANT);
        assertEquals("N", pegOf(passedOn).getString("isShort"));
        assertEquals("Y", pegOf(replenishment).getString("isShort"));
    }

    /**
     * Ruling 17, decision D1: a transfer aggregated for Store 1's order and its replenishment ranks as the order,
     * the most urgent of the two, ahead of Store 2's replenishment leaving two days earlier.
     */
    @Test
    @Order(102)
    public void testAnAggregatedTransferRanksAsItsMostUrgentDemand() throws Exception {
        stock(DC, SKATE, 100, 0, 1);
        String replenishment = transferRequirement("REQ_APPROVED", S2, DC, SKATE, 100, 0, 2, false);
        String mixed = transferRequirement("REQ_APPROVED", S1, DC, SKATE, 100, 2, 4, false);
        servedAs(mixed, "REQUIRED_MRP", "SALES_ORDER_SHIP");
        runAlone(DC);
        assertEquals("N", anyPeg(requirementRow(mixed), "isShort"));
        assertEquals("Y", pegOf(replenishment).getString("isShort"));
    }

    /**
     * Point a transfer's pegging at the demands it serves at its destination, one row each, its quantity split
     * evenly; the fixture pegs every transfer to the destination's minimum stock.
     */
    private void servedAs(String requirementId, String... demandTypes) throws Exception {
        GenericValue first = pegOf(requirementId);
        BigDecimal share = first.getBigDecimal("quantity").divide(BigDecimal.valueOf(demandTypes.length));
        first.set("mrpEventTypeId", demandTypes[0]);
        first.set("quantity", share);
        first.store();
        for (int i = 1; i < demandTypes.length; i++) {
            create("RequirementPegging", "requirementId", requirementId, "peggingSeqId", String.format("%05d", i + 1),
                    "mrpEventTypeId", demandTypes[i], "quantity", share,
                    "idealRequiredByDate", first.getTimestamp("idealRequiredByDate"), "isLate", "N", "isShort", "N");
        }
    }
}
