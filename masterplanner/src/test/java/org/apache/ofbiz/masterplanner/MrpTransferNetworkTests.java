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
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.ofbiz.entity.GenericValue;
import org.junit.jupiter.api.Test;

/** Lane resolution of design §7.2–7.4d and the planning order of §11.1–11.3, on in-memory rows. */
public class MrpTransferNetworkTests {

    private static final String PLANT = "PLANT";
    private static final String DC = "DC";
    private static final String S1 = "S1";
    private static final String S2 = "S2";
    private static final String S3 = "S3";
    private static final String S4 = "S4";
    private static final List<String> GROUP_RUN = List.of(S4, S1, S2, S3, DC, PLANT);

    /** The demo network: levelled groups, four group lanes, transit, Store 4's own lane. */
    private static MrpTransferNetwork.Rows demo() {
        MrpTransferNetwork.Rows rows = new MrpTransferNetwork.Rows();
        rows.groupLevels.put("PLANTS", 0L);
        rows.groupLevels.put("DCS", 1L);
        rows.groupLevels.put("STORES", 2L);
        member(rows, "PLANTS", PLANT, 1);
        member(rows, "DCS", DC, 1);
        member(rows, "STORES", S1, 1);
        member(rows, "STORES", S2, 2);
        member(rows, "STORES", S3, 3);
        member(rows, "STORE4", S4, 1);
        rows.groupLanes.add(new MrpTransferNetwork.GroupLane("STORES", "STORES", 10));
        rows.groupLanes.add(new MrpTransferNetwork.GroupLane("DCS", "STORES", 20));
        rows.groupLanes.add(new MrpTransferNetwork.GroupLane("PLANTS", "STORES", 30));
        rows.groupLanes.add(new MrpTransferNetwork.GroupLane("PLANTS", "DCS", 10));
        transit(rows, DC, S1, 2);
        transit(rows, DC, S2, 2);
        transit(rows, DC, S3, 2);
        transit(rows, S2, S1, 8);
        transit(rows, PLANT, DC, 3);
        transit(rows, PLANT, S1, 5);
        rows.facilityLanes.add(new MrpTransferNetwork.FacilityLane(DC, S4, 1L, BigDecimal.valueOf(2), null));
        return rows;
    }

    private static void member(MrpTransferNetwork.Rows rows, String group, String facility, long seq) {
        rows.memberships.add(new MrpTransferNetwork.Membership(group, facility, seq));
    }

    private static void transit(MrpTransferNetwork.Rows rows, String from, String to, int days) {
        rows.facilityLanes.add(new MrpTransferNetwork.FacilityLane(from, to, null, BigDecimal.valueOf(days), null));
    }

    private static String sources(MrpTransferNetwork network, String destination, String product) {
        return network.candidates(destination, product).stream().map(MrpTransferNetwork.Candidate::sourceFacilityId)
                .collect(Collectors.joining(","));
    }

    /** Group lanes in lane priority, then the source group's member order; never the destination itself. */
    @Test
    public void groupLanesAreTriedInLanePriorityThenMemberOrder() {
        MrpTransferNetwork single = MrpTransferNetwork.of(demo(), Collections.emptyList());
        assertEquals("S2,S3,DC,PLANT", sources(single, S1, "P"));
        assertEquals("S1,S3,DC,PLANT", sources(single, S2, "P"));
        assertEquals("PLANT", sources(single, DC, "P"));
        assertEquals("", sources(single, PLANT, "P"));
    }

    /** TCASE-2: a product's own list replaces the group lanes for that product only. */
    @Test
    public void aProductListReplacesEverythingElseForThatProduct() {
        MrpTransferNetwork.Rows rows = demo();
        rows.productLanes.add(new MrpTransferNetwork.ProductLane("P", S2, S1, 1));
        MrpTransferNetwork network = MrpTransferNetwork.of(rows, Collections.emptyList());
        assertEquals("S2", sources(network, S1, "P"));
        assertEquals("S2,S3,DC,PLANT", sources(network, S1, "OTHER"));
    }

    /**
     * The network says which level a destination's list for a product came from - the product's
     * own list, the group lanes, or its own facility lanes - so the search can refuse a residual on the last.
     */
    @Test
    public void theLevelOfADestinationsListIsReported() {
        MrpTransferNetwork.Rows rows = demo();
        rows.productLanes.add(new MrpTransferNetwork.ProductLane("P", S2, S1, 1));
        MrpTransferNetwork network = MrpTransferNetwork.of(rows, Collections.emptyList());
        assertEquals(MrpTransferNetwork.LaneLevel.PRODUCT_LIST, network.laneLevel(S1, "P"));
        assertEquals(MrpTransferNetwork.LaneLevel.GROUP_LANES, network.laneLevel(S1, "OTHER"));
        assertEquals(MrpTransferNetwork.LaneLevel.GROUP_LANES, network.laneLevel(DC, "P"));
        assertEquals(MrpTransferNetwork.LaneLevel.FACILITY_LANES, network.laneLevel(S4, "P"));
        assertEquals(MrpTransferNetwork.LaneLevel.FACILITY_LANES, network.laneLevel(PLANT, "P"),
                "reached by nothing: its own facility lanes, which are empty");
        rows.productLanes.add(new MrpTransferNetwork.ProductLane("P", DC, S4, 1));
        assertEquals(MrpTransferNetwork.LaneLevel.PRODUCT_LIST,
                MrpTransferNetwork.of(rows, Collections.emptyList()).laneLevel(S4, "P"),
                "a product list wins at a facility-lane destination too");
    }

    /** TCASE-57: facility lanes apply only to a destination no group lane reaches, whatever groups it is in. */
    @Test
    public void facilityLanesApplyOnlyWhereNoGroupLaneReaches() {
        assertEquals("DC", sources(MrpTransferNetwork.of(demo(), Collections.emptyList()), S4, "P"));
        MrpTransferNetwork.Rows reporting = demo();
        member(reporting, "REPORTING", S4, 1);
        assertEquals("DC", sources(MrpTransferNetwork.of(reporting, Collections.emptyList()), S4, "P"));
        MrpTransferNetwork.Rows inStores = demo();
        member(inStores, "STORES", S4, 4);
        MrpTransferNetwork network = MrpTransferNetwork.of(inStores, Collections.emptyList());
        assertEquals("S1,S2,S3,DC,PLANT", sources(network, S4, "P"));
        assertEquals(2, network.candidates(S4, "P").stream().filter(c -> DC.equals(c.sourceFacilityId()))
                .findFirst().get().transitDays());
    }

    /** TCASE-55/56, T14: in a group run a facility draws only on facilities planned after it, or outside it. */
    @Test
    public void inAGroupRunOnlyFacilitiesPlannedAfterAreCandidates() {
        MrpTransferNetwork run = MrpTransferNetwork.of(demo(), GROUP_RUN);
        assertEquals("S2,S3,DC,PLANT", sources(run, S1, "P"));
        assertEquals("DC,PLANT", sources(run, S3, "P"));
        MrpTransferNetwork storesOnly = MrpTransferNetwork.of(demo(), List.of(S1, S2, S3));
        assertEquals("DC,PLANT", sources(storesOnly, S3, "P"));
    }

    /** T15: a pair with no transit recorded is planned at zero carriage, and flagged as not recorded. */
    @Test
    public void aPairWithNoTransitIsZeroAndNotRecorded() {
        MrpTransferNetwork network = MrpTransferNetwork.of(demo(), Collections.emptyList());
        MrpTransferNetwork.Candidate s3 = network.candidates(S1, "P").get(1);
        assertEquals(S3, s3.sourceFacilityId());
        assertEquals(0, s3.transitDays());
        assertFalse(s3.transitRecorded());
        MrpTransferNetwork.Candidate s2 = network.candidates(S1, "P").get(0);
        assertEquals(8, s2.transitDays());
        assertTrue(s2.transitRecorded());
    }

    /** TCASE-48: a group lane pointing against the levels is ignored and reported. */
    @Test
    public void aLaneAgainstTheLevelsIsIgnoredAndReported() {
        MrpTransferNetwork.Rows rows = demo();
        rows.groupLanes.add(new MrpTransferNetwork.GroupLane("STORES", "DCS", 5));
        MrpTransferNetwork network = MrpTransferNetwork.of(rows, Collections.emptyList());
        assertEquals("PLANT", sources(network, DC, "P"));
        assertTrue(network.reports().stream()
                .anyMatch(r -> "ManufacturingMrpTransferLaneAgainstLevels".equals(r.label())));
    }

    /** TCASE-58: a facility two groups give two levels fails the run, naming it. */
    @Test
    public void aFacilityWithTwoLevelsFailsNamingIt() {
        MrpTransferNetwork.Rows rows = demo();
        rows.groupLevels.put("ALSO_DCS", 1L);
        member(rows, "ALSO_DCS", S2, 1);
        try {
            MrpTransferNetwork.facilityLevels(rows, GROUP_RUN);
            fail("two levels must fail");
        } catch (MrpRunFailure e) {
            assertEquals("ManufacturingMrpTransferTwoLevels", e.getLabel());
            assertEquals(S2, e.getParams().get("facilityId"));
        }
    }

    /** TCASE-47: no level first, then highest level first, then the run group's own order. */
    @Test
    public void membersArePlannedByLevelThenTheRunGroupsOrder() {
        Map<String, Long> levels = MrpTransferNetwork.facilityLevels(demo(), GROUP_RUN);
        assertEquals(List.of(S4, S1, S2, S3, DC, PLANT), MrpTransferNetwork.planningOrder(GROUP_RUN, levels));
        // Within a level the run group's own order decides, whatever it is.
        assertEquals(List.of(S4, S3, S2, S1, DC, PLANT),
                MrpTransferNetwork.planningOrder(List.of(PLANT, DC, S3, S2, S1, S4), levels));
    }

    /** Transit is read for any pair whatever allowed it, and is zero where none is recorded. */
    @Test
    public void transitIsReadPerPairAndZeroWhenAbsent() {
        MrpTransferNetwork network = MrpTransferNetwork.of(demo(), Collections.emptyList());
        assertEquals(8, network.transitDays(S2, S1));
        assertEquals(0, network.transitDays(S1, S2));
        assertEquals(3, network.transitDays(PLANT, DC));
    }

    /**
     * transitTime is a numeric field, so the entity engine hands back a Long; reading it as a BigDecimal throws
     * ClassCastException. The row is mocked to behave as GenericEntity does: getBigDecimal on a Long throws.
     */
    @Test
    public void aLaneRowsTransitIsReadAsTheLongTheEngineHolds() {
        GenericValue row = mock(GenericValue.class);
        when(row.getString("facilityId")).thenReturn(DC);
        when(row.getString("facilityIdTo")).thenReturn(S1);
        when(row.getLong("sequenceNum")).thenReturn(4L);
        when(row.getLong("transitTime")).thenReturn(3L);
        when(row.getBigDecimal("transitTime")).thenThrow(new ClassCastException("java.lang.Long"));
        when(row.getLong("planFreezeFence")).thenReturn(2L);
        MrpTransferNetwork.FacilityLane lane = MrpTransferNetwork.facilityLane(row);
        assertEquals(DC, lane.sourceFacilityId());
        assertEquals(S1, lane.destinationFacilityId());
        assertEquals(Long.valueOf(4), lane.sequenceNum());
        assertEquals(0, BigDecimal.valueOf(3).compareTo(lane.transitTime()));
        assertEquals(Long.valueOf(2), lane.planFreezeFence(), "the lane's transfer time fence (OFBIZ-13900)");
        GenericValue none = mock(GenericValue.class);
        when(none.getString("facilityId")).thenReturn(DC);
        when(none.getString("facilityIdTo")).thenReturn(S1);
        when(none.getLong("transitTime")).thenReturn(null);
        when(none.getBigDecimal("transitTime")).thenThrow(new ClassCastException("java.lang.Long"));
        assertNull(MrpTransferNetwork.facilityLane(none).transitTime());
    }

    /** §11.3: a member with no level cannot be an in-run source, and the run says so. */
    @Test
    public void aMemberWithNoLevelThatIsASourceIsReported() {
        MrpTransferNetwork.Rows rows = demo();
        rows.facilityLanes.add(new MrpTransferNetwork.FacilityLane(S4, DC, 1L, BigDecimal.ONE, null));
        MrpTransferNetwork network = MrpTransferNetwork.of(rows, GROUP_RUN);
        assertTrue(network.reports().stream()
                .anyMatch(r -> "ManufacturingMrpTransferSourceWithoutLevel".equals(r.label())
                        && S4.equals(r.params().get("facilityId"))));
    }

    /**
     * Decision 2026-10-09, item 11: the parts a residual is made from are claimed on the network, the one object a
     * group run hands every member, so a member planned later finds them claimed; nothing else is.
     */
    @Test
    public void partsClaimedForAResidualAreKeptForTheRestOfTheRun() {
        MrpTransferNetwork network = MrpTransferNetwork.of(demo(), GROUP_RUN);
        Timestamp ready = Timestamp.valueOf("2026-03-02 08:00:00");
        network.claimPart(PLANT, "WHEEL", ready, BigDecimal.valueOf(240));
        network.claimPart(PLANT, "WHEEL", ready, BigDecimal.TEN);
        List<MrpTransferNetwork.PartClaim> wheels = network.partsClaimed(PLANT, "WHEEL");
        assertEquals(2, wheels.size());
        assertEquals(ready, wheels.get(0).date());
        assertEquals(0, BigDecimal.valueOf(240).compareTo(wheels.get(0).quantity()));
        assertTrue(network.partsClaimed(DC, "WHEEL").isEmpty());
        assertTrue(network.partsClaimed(PLANT, "VENEER").isEmpty());
    }
}
