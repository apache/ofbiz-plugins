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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.Binding;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.DemandPlan;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.PegShare;
import org.apache.ofbiz.masterplanner.MrpConstrainedPlanner.SupplyOrder;
import org.apache.ofbiz.masterplanner.MrpConstrainedService.Demand;
import org.apache.ofbiz.masterplanner.MrpPegging.PegRow;
import org.apache.ofbiz.masterplanner.MrpPegging.PeggedConstraint;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for how transfers read and write the pegging (decision 2026-10-28, A'): a source's shortfall split across
 * a transfer's demands, the need date a source plans a transfer by, a residual's demands re-measured once its source
 * dates it, what a source raises for a residual pegged to it, what a deleted residual leaves on another facility's
 * pegging, and how a transfer constraint met at the source takes or gives back a demand's main constraint. Since
 * ruling 9: a residual late before short once its source plans it, the run saying which source requirement a
 * destination's run left, a gap that cannot be recorded stopping the run, and a shortfall made or bought at the
 * destination pegged to its own demand.
 */
public class MrpTransferPeggingTests {

    private static final Timestamp NOW = Timestamp.valueOf("2026-03-02 08:00:00");

    private static Timestamp day(int n) {
        return new Timestamp(NOW.getTime() + n * 24L * 60L * 60L * 1000L);
    }

    private static Map<String, Object> peg(String seq, long quantity, Timestamp need) {
        Map<String, Object> peg = new HashMap<>();
        peg.put("requirementId", "XFER1");
        peg.put("peggingSeqId", seq);
        peg.put("quantity", BigDecimal.valueOf(quantity));
        peg.put("idealRequiredByDate", need);
        return peg;
    }

    private static void assertQuantity(long expected, BigDecimal actual) {
        assertEquals(0, BigDecimal.valueOf(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }

    // ---- a source's shortfall split across the transfer's demands ----------------------------------------------

    @Test
    public void theDemandNeedingTheTransferLatestIsShortFirst() {
        Map<String, BigDecimal> unmet = MrpPegging.splitShortfall(List.of(peg("00001", 40, day(2)),
                peg("00002", 30, day(9)), peg("00003", 30, day(5))), BigDecimal.valueOf(50));
        assertQuantity(30, unmet.get("00002"));
        assertQuantity(20, unmet.get("00003"));
        assertQuantity(0, unmet.get("00001"));
    }

    @Test
    public void aShortfallBiggerThanEveryShareLeavesEachShortOnlyByItsShare() {
        Map<String, BigDecimal> unmet = MrpPegging.splitShortfall(List.of(peg("00001", 40, day(2)),
                peg("00002", 30, day(9))), BigDecimal.valueOf(100));
        assertQuantity(40, unmet.get("00001"));
        assertQuantity(30, unmet.get("00002"));
    }

    @Test
    public void noShortfallLeavesEveryDemandWhole() {
        Map<String, BigDecimal> unmet = MrpPegging.splitShortfall(List.of(peg("00001", 40, day(2))), BigDecimal.ZERO);
        assertQuantity(0, unmet.get("00001"));
    }

    @Test
    public void betweenTwoNeedingItTogetherTheOnePlannedLaterIsShortFirst() {
        Map<String, BigDecimal> unmet = MrpPegging.splitShortfall(List.of(peg("00001", 40, day(4)),
                peg("00002", 40, day(4))), BigDecimal.valueOf(10));
        assertQuantity(10, unmet.get("00002"));
        assertQuantity(0, unmet.get("00001"));
    }

    // ---- the need date a source plans a transfer by -------------------------------------------------------------

    @Test
    public void aTransferIsNeededByTheEarliestOfItsDemands() {
        Map<String, Object> other = peg("00001", 10, day(6));
        other.put("requirementId", "XFER2");
        Map<String, Timestamp> earliest = MrpPegging.earliestNeedByRequirement(List.of(peg("00001", 10, day(7)),
                peg("00002", 10, day(3)), other));
        assertEquals(day(3), earliest.get("XFER1"));
        assertEquals(day(6), earliest.get("XFER2"));
        assertEquals(day(3), MrpConstrainedService.transferNeedDate(earliest.get("XFER1"), day(8), day(1), NOW));
    }

    @Test
    public void aTransferMadeByHandIsNeededByItsRequiredByDate() {
        Map<String, Timestamp> earliest = MrpPegging.earliestNeedByRequirement(List.of());
        assertNull(earliest.get("XFER1"));
        assertEquals(day(8), MrpConstrainedService.transferNeedDate(earliest.get("XFER1"), day(8), day(1), NOW));
        assertEquals(day(1), MrpConstrainedService.transferNeedDate(null, null, day(1), NOW), "then its start");
        assertEquals(NOW, MrpConstrainedService.transferNeedDate(null, null, null, NOW), "then the run's moment");
    }

    // ---- a residual's demands once its source dates it ----------------------------------------------------------

    @Test
    public void eachDemandOfAResidualIsLateAgainstItsOwnDate() {
        Timestamp arrival = day(5);
        assertEquals("Y", MrpPegging.lateFlag(peg("00001", 10, day(3)), arrival));
        assertEquals("N", MrpPegging.lateFlag(peg("00002", 10, day(5)), arrival));
        assertEquals("N", MrpPegging.lateFlag(peg("00003", 10, day(9)), arrival));
        assertEquals("N",
                MrpPegging.lateFlag(peg("00004", 10, null), arrival),
                "a demand with no date of its own is never late");
    }

    // ---- late before short: what a residual's source covers (decision 2026-10-28, ruling 9) ---------------------

    /** The destination's pegs of a residual as its run left them: short for their whole share. */
    private static List<Map<String, Object>> residualPegs() {
        List<Map<String, Object>> pegs = List.of(peg("00001", 40, day(2)), peg("00002", 30, day(9)),
                peg("00003", 30, day(5)));
        pegs.forEach(peg -> {
            peg.put("isShort", "Y");
            peg.put("isLate", "N");
            peg.put("unmetQuantity", peg.get("quantity"));
        });
        return pegs;
    }

    private static void assertOutcome(MrpPegging.PegOutcome outcome, String isLate, long unmet) {
        assertEquals(isLate, outcome.isLate());
        assertEquals(unmet > 0 ? "Y" : "N", outcome.isShort());
        if (unmet > 0) {
            assertQuantity(unmet, outcome.unmetQuantity());
        } else {
            assertNull(outcome.unmetQuantity());
        }
    }

    @Test
    public void aResidualItsSourceCoversInTimeLeavesNoDemandShortOrLate() {
        Map<String, MrpPegging.PegOutcome> outcomes = MrpPegging.residualOutcome(residualPegs(), day(2),
                BigDecimal.ZERO);
        assertOutcome(outcomes.get("00001"), "N", 0);
        assertOutcome(outcomes.get("00002"), "N", 0);
        assertOutcome(outcomes.get("00003"), "N", 0);
    }

    @Test
    public void aResidualItsSourceCoversLateIsLateNotShortForTheDemandsItReachesAfterTheirDate() {
        Map<String, MrpPegging.PegOutcome> outcomes = MrpPegging.residualOutcome(residualPegs(), day(6),
                BigDecimal.ZERO);
        assertOutcome(outcomes.get("00001"), "Y", 0);
        assertOutcome(outcomes.get("00002"), "N", 0);
        assertOutcome(outcomes.get("00003"), "Y", 0);
    }

    @Test
    public void whatTheSourceCannotCoverIsShortLatestNeedFirstAndTheRestIsLate() {
        Map<String, MrpPegging.PegOutcome> outcomes = MrpPegging.residualOutcome(residualPegs(), day(6),
                BigDecimal.valueOf(40));
        assertOutcome(outcomes.get("00001"), "Y", 0);
        assertEquals("N",
                outcomes.get("00002").isLate(),
                "the latest need is wanted after the residual is dated, so it is short but not late");
        assertOutcome(outcomes.get("00002"), "N", 30);
        assertOutcome(outcomes.get("00003"), "Y", 10);
    }

    /**
     * A residual its source plans entirely past the horizon still carries the source's dates, so every demand it serves
     * is short and, where those dates fall after the demand's own need, late as well (decision 2026-10-28, ruling 14).
     */
    @Test
    public void aResidualItsSourceCannotCoverAtAllIsShortForEveryDemandAndLateWhereItsDateIsAfterTheNeed() {
        Map<String, MrpPegging.PegOutcome> outcomes = MrpPegging.residualOutcome(residualPegs(), day(6),
                BigDecimal.valueOf(100));
        assertOutcome(outcomes.get("00001"), "Y", 40);
        assertOutcome(outcomes.get("00002"), "N", 30);
        assertOutcome(outcomes.get("00003"), "Y", 30);
        assertTrue(outcomes.get("00002").recordedOn(residualPegs().get(1)),
                "a demand wanted after the residual's date is left as the destination wrote it");
        assertFalse(outcomes.get("00001").recordedOn(residualPegs().get(0)), "a demand wanted before it turns late");
    }

    @Test
    public void anOutcomeAppliedToAPegIsRecordedOnIt() {
        Map<String, Object> peg = residualPegs().get(2);
        MrpPegging.PegOutcome outcome = MrpPegging.residualOutcome(List.of(peg), day(6), BigDecimal.TEN)
                .get("00003");
        assertFalse(outcome.recordedOn(peg));
        outcome.applyTo(peg);
        assertTrue(outcome.recordedOn(peg));
        assertEquals("Y", peg.get("isLate"));
        assertQuantity(10, (BigDecimal) peg.get("unmetQuantity"));
    }

    // ---- what a source raises for a residual ----------------------------------------------------------------------

    @Test
    public void whatASourceRaisesForAResidualIsPeggedToIt() {
        Demand residual = Demand.transferRequirement("FG", BigDecimal.TEN, day(6), day(3), "RESID1", "STORE", false,
                true);
        assertEquals("TRANSFER_REQ_REQ", residual.getMrpEventTypeId());
        assertEquals(MrpPegging.fromRequirement("RESID1"), residual.getPeggingIdentity());

        SupplyOrder made = SupplyOrder.manufactured("FG", BigDecimal.TEN, day(1), false);
        made.getPegShares().add(new PegShare(0, BigDecimal.TEN, null, false, day(3), List.of(), null));
        DemandPlan plan = new DemandPlan("FG", BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, false, false,
                new Binding(null, null), new LinkedList<>(List.of(made)), new LinkedList<>(), Map.of(), null);
        List<PegRow> rows = MrpPegging.rowsFor(plan, List.of(residual), Map.of("FG", "DC-REQ"), "DC-RUN", 1L);
        assertEquals(1, rows.size());
        assertEquals("TRANSFER_REQ_REQ", rows.get(0).fields().get("mrpEventTypeId"));
        assertEquals("RESID1", rows.get(0).fields().get("fromRequirementId"));
    }

    // ---- a store's residual deleted by its own run ------------------------------------------------------------------

    @Test
    public void aCentresPegPlannedFromAStoresDeletedResidualKeepsItsPlaceAndLosesOnlyThatLink() {
        Map<String, Object> centrePeg = UtilMisc.toMap("requirementId", "DC-REQ-SUB",
                "fromRequirementId", "STORE-RESID", "parentRequirementId", "DC-REQ-FG");
        assertEquals(List.of("fromRequirementId"),
                MrpPegging.referencesToClear(centrePeg, Set.of("STORE-RESID", "STORE-REQ")));
    }

    // ---- a transfer constraint met at the source --------------------------------------------------------------------

    @Test
    public void aTransferShortfallBecomesTheMainConstraintOfADemandThatHadNone() {
        assertTrue(MrpPegging.transferTakesMain(true, null));
        assertTrue(MrpPegging.transferTakesMain(false, null));
    }

    @Test
    public void aTransferShortfallBeatsAMainConstraintThatOnlyMadeTheDemandLate() {
        assertTrue(MrpPegging.transferTakesMain(true, UtilMisc.toMap("isShort", "N", "isLate", "Y")));
    }

    @Test
    public void aTransferShortfallLeavesAMainConstraintThatCutTheQuantity() {
        assertFalse(MrpPegging.transferTakesMain(true, UtilMisc.toMap("isShort", "Y")));
        assertFalse(MrpPegging.transferTakesMain(false, UtilMisc.toMap("isShort", "N", "isLate", "Y")),
                "lateness never displaces a main constraint");
    }

    @Test
    public void theTransferConstraintRowIsNumberedAfterTheRowsAlreadyThere() {
        Map<String, Object> peg = peg("00002", 10, day(3));
        List<Map<String, Object>> rows = List.of(
                MrpPegging.constraintRow(peg, 1, MrpConstraint.shipping("FG", "SHIP"), false));
        Map<String, Object> row = MrpPegging.constraintRow(peg, MrpPegging.nextConstraintSeq(rows),
                MrpConstraint.transfer("FG"), true);
        assertEquals("00002", row.get("constraintSeqId"));
        assertEquals("00002", row.get("peggingSeqId"));
        assertEquals(MrpConstraint.TRANSFER, row.get("constraintReasonEnumId"));
        assertEquals("FG", row.get("constraintProductId"));
        assertEquals("Y", row.get("isPrimary"));
        assertTrue(MrpPegging.records(row, MrpConstraint.transfer("FG")));
        assertFalse(MrpPegging.records(row, MrpConstraint.transfer("SUB")));
    }

    @Test
    public void whenTheMainTransferConstraintGoesAShortLevelIsChosenBeforeALateOne() {
        Map<String, Object> top = UtilMisc.toMap("requirementId", "R-FG", "isShort", "N", "isLate", "Y");
        Map<String, Object> component = UtilMisc.toMap("requirementId", "R-SUB", "parentRequirementId", "R-FG",
                "isShort", "Y", "isLate", "N");
        List<Map<String, Object>> demandPegs = List.of(top, component);
        PeggedConstraint late = new PeggedConstraint(top,
                UtilMisc.toMap("constraintSeqId", "00001", "isPrimary", "N"), MrpPegging.depthOf(top, demandPegs));
        PeggedConstraint cut = new PeggedConstraint(component,
                UtilMisc.toMap("constraintSeqId", "00001", "isPrimary", "N"),
                MrpPegging.depthOf(component, demandPegs));
        assertEquals(0, late.depth());
        assertEquals(1, cut.depth());
        assertSame(cut, MrpPegging.chooseMainAgain(List.of(late, cut)));
    }

    @Test
    public void whenTheMainTransferConstraintGoesTheLevelNearerTheDemandIsChosen() {
        Map<String, Object> top = UtilMisc.toMap("requirementId", "R-FG", "isShort", "N", "isLate", "Y");
        Map<String, Object> component = UtilMisc.toMap("requirementId", "R-SUB", "parentRequirementId", "R-FG",
                "isShort", "N", "isLate", "Y");
        PeggedConstraint upper = new PeggedConstraint(top,
                UtilMisc.toMap("constraintSeqId", "00002", "isPrimary", "N"), 0);
        PeggedConstraint lower = new PeggedConstraint(component,
                UtilMisc.toMap("constraintSeqId", "00001", "isPrimary", "N"), 1);
        assertSame(upper, MrpPegging.chooseMainAgain(List.of(lower, upper)));
    }

    @Test
    public void aDemandNoLongerShortOrLateIsLeftWithNoMainConstraint() {
        Map<String, Object> onTime = UtilMisc.toMap("requirementId", "R-FG", "isShort", "N", "isLate", "N");
        assertNull(MrpPegging.chooseMainAgain(List.of(new PeggedConstraint(onTime,
                UtilMisc.toMap("constraintSeqId", "00001", "isPrimary", "N"), 0))));
    }

    @Test
    public void aTransferThatNowOnlyMakesTheDemandLateGivesTheMainConstraintToACutElsewhere() {
        Map<String, Object> residual = UtilMisc.toMap("requirementId", "R-FG", "isShort", "N", "isLate", "Y");
        Map<String, Object> component = UtilMisc.toMap("requirementId", "R-SUB", "parentRequirementId", "R-FG",
                "isShort", "Y", "isLate", "N");
        PeggedConstraint transfer = new PeggedConstraint(residual,
                UtilMisc.toMap("constraintSeqId", "00001", "isPrimary", "Y"), 0);
        PeggedConstraint cut = new PeggedConstraint(component,
                UtilMisc.toMap("constraintSeqId", "00001", "isPrimary", "N"), 1);
        assertSame(cut, MrpPegging.mainAfterTransferChange(transfer, true, List.of(transfer, cut)));
    }

    @Test
    public void aTransferThatNowOnlyMakesTheDemandLateStaysMainWithNothingElseCut() {
        Map<String, Object> residual = UtilMisc.toMap("requirementId", "R-FG", "isShort", "N", "isLate", "Y");
        PeggedConstraint transfer = new PeggedConstraint(residual,
                UtilMisc.toMap("constraintSeqId", "00001", "isPrimary", "Y"), 0);
        assertSame(transfer, MrpPegging.mainAfterTransferChange(transfer, true, List.of(transfer)));
    }

    @Test
    public void aTransferThatNowCutsTheQuantityTakesTheMainConstraintFromADelay() {
        Map<String, Object> top = UtilMisc.toMap("requirementId", "R-FG", "isShort", "N", "isLate", "Y");
        Map<String, Object> moved = UtilMisc.toMap("requirementId", "R-SUB", "parentRequirementId", "R-FG",
                "isShort", "Y", "isLate", "N");
        PeggedConstraint delay = new PeggedConstraint(top,
                UtilMisc.toMap("constraintSeqId", "00001", "isPrimary", "Y"), 0);
        PeggedConstraint transfer = new PeggedConstraint(moved,
                UtilMisc.toMap("constraintSeqId", "00001", "isPrimary", "N"), 1);
        assertSame(transfer, MrpPegging.mainAfterTransferChange(transfer, false, List.of(delay, transfer)));
        assertSame(delay,
                MrpPegging.mainAfterTransferChange(transfer, true, List.of(delay, transfer)),
                "a transfer that stays a delay leaves the main constraint where it is");
    }

    // ---- a source's requirement left by its destination's run (decision 2026-10-28, ruling 9) -----------------

    @Test
    public void aSourcesRequirementLeftByItsDestinationsRunIsReportedOnce() {
        Set<String> deleted = Set.of("STORE-RESID", "STORE-REQ");
        Map<String, Set<String>> removed = new HashMap<>();
        for (Map<String, Object> row : List.of(
                UtilMisc.<String, Object>toMap("requirementId", "DC-REQ-FG", "peggingSeqId", "00001",
                        "fromRequirementId", "STORE-RESID"),
                UtilMisc.<String, Object>toMap("requirementId", "DC-REQ-FG", "peggingSeqId", "00002",
                        "fromRequirementId", "STORE-RESID"),
                UtilMisc.<String, Object>toMap("requirementId", "STORE-APPROVED", "peggingSeqId", "00001",
                        "parentRequirementId", "STORE-REQ"))) {
            MrpPegging.noteRemoved(removed, row, MrpPegging.referencesToClear(row, deleted));
        }
        Map<String, String> facilities = Map.of("DC-REQ-FG", "DC", "STORE-APPROVED", "STORE");
        List<MrpPegging.Orphan> orphans = MrpPegging.orphansElsewhere(removed, facilities, Set.of("STORE"));
        assertEquals(1, orphans.size(), "one per requirement, none for the store's own");
        assertEquals("DC-REQ-FG", orphans.get(0).requirementId());
        assertEquals("DC", orphans.get(0).facilityId());
        assertEquals(Set.of("STORE-RESID"), orphans.get(0).removedRequirementIds());
        assertTrue(MrpPegging.orphansElsewhere(removed, facilities, Set.of("STORE", "DC")).isEmpty(),
                "a group run planning the centre again says nothing");
    }

    // ---- a gap the source cannot record ----------------------------------------------------------------------

    @Test
    public void aGapThatCannotBeRecordedStopsTheRun() {
        Delegator unavailable = (Delegator) Proxy.newProxyInstance(Delegator.class.getClassLoader(),
                new Class<?>[] {Delegator.class}, (proxy, method, args) -> {
                    if (Arrays.asList(method.getExceptionTypes()).contains(GenericEntityException.class)) {
                        throw new GenericEntityException("database unavailable");
                    }
                    if ("toString".equals(method.getName())) {
                        return "unavailable";
                    }
                    if ("getDelegator".equals(method.getName())) {
                        return proxy;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        try {
            MrpConstrainedService.recordOutboundGap(unavailable, "DC", "XFER1", "FG", BigDecimal.TEN);
            fail("a gap that cannot be recorded must stop the run");
        } catch (MrpRunFailure e) {
            assertEquals("ManufacturingMrpTransferGapNotRecorded", e.getLabel());
            assertEquals("DC", e.getParams().get("facilityId"));
            assertEquals("XFER1", e.getParams().get("requirementId"));
        }
    }

    // ---- a shortfall made or bought at the destination though lanes exist ------------------------------------

    @Test
    public void aPurchaseAtTheDestinationIsPeggedToTheOrderWithNoTransferConstraint() {
        Demand order = new Demand("FG", BigDecimal.TEN, day(5), "SALES_ORDER_SHIP", "SO1-00001",
                Demand.PRIORITY_SALES_ORDER).withPeggingIdentity(MrpPegging.salesOrderLine("SO1", "00001", "00001"));
        SupplyOrder bought = SupplyOrder.purchase("FG", BigDecimal.TEN, day(1), false);
        bought.getPegShares().add(new PegShare(0, BigDecimal.TEN, null, false, day(5), List.of(), null));
        DemandPlan plan = new DemandPlan("FG", BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, false, false,
                new Binding(null, null), new LinkedList<>(List.of(bought)), new LinkedList<>(), Map.of(), null);
        List<PegRow> rows = MrpPegging.rowsFor(plan, List.of(order), Map.of("FG", "STORE-REQ"), "STORE-RUN", 1L);
        assertEquals(1, rows.size());
        assertEquals("SALES_ORDER_SHIP", rows.get(0).fields().get("mrpEventTypeId"));
        assertEquals("SO1", rows.get(0).fields().get("orderId"));
        assertNull(rows.get(0).fields().get("fromRequirementId"));
        assertTrue(rows.get(0).constraints().stream()
                .noneMatch(row -> MrpConstraint.TRANSFER.equals(row.get("constraintReasonEnumId"))));
    }
}
