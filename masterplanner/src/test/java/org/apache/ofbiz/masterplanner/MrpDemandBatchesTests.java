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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.apache.ofbiz.masterplanner.MrpConstrainedService.Demand;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpDemandBatches}: the two settings read or refused, which demands share a batch, the order of
 * its members, when it is due and where it is planned (OFBIZ-13788). Pure JUnit, on the ticket's dates: the run on
 * Monday 2 March 2026 at 08:00.
 */
public class MrpDemandBatchesTests {

    private static final String RUN = "2026-03-02 08:00:00";
    private static final String DMD = MrpRuleInForce.SETTING_DEMAND_AGGREGATION;
    private static final String WEDNESDAY = "2026-03-04 00:00:00";
    /** No ladder: each type is a rank of its own, in the engine's order. */
    private static final MrpDemandPriority NO_LADDER = new MrpDemandPriority(Map.of(), true);
    /** A ladder giving sales orders and forecast one sequence number, so one rank. */
    private static final MrpDemandPriority SALES_AND_FORECAST = new MrpDemandPriority(
            Map.of(Demand.PRIORITY_SALES_ORDER, 1, Demand.PRIORITY_FORECAST, 1), true);
    /** A ladder giving sales orders and production runs one sequence number, so one rank. */
    private static final MrpDemandPriority SALES_AND_RUNS = new MrpDemandPriority(
            Map.of(Demand.PRIORITY_SALES_ORDER, 1, Demand.PRIORITY_PRODUCTION_RUN, 1), true);

    private static Timestamp at(String moment) {
        return Timestamp.valueOf(moment);
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    private static MrpBatchBuckets days(int periods) {
        return new MrpBatchBuckets(false, periods, at(RUN), null, Locale.UK);
    }

    private static MrpBatchBuckets weeks(int periods) {
        return new MrpBatchBuckets(true, periods, at(RUN), null, Locale.UK);
    }

    private static Demand salesOrder(String orderId, String productId, String quantity, String due) {
        return new Demand(productId, bd(quantity), due == null ? null : at(due), "SALES_ORDER_SHIP", orderId,
                Demand.PRIORITY_SALES_ORDER).withPeggingIdentity(MrpPegging.salesOrderLine(orderId, "00001", "00001"));
    }

    private static Demand forecast(String forecastId, String productId, String quantity, String due) {
        return new Demand(productId, bd(quantity), at(due), "SALES_FORECAST", forecastId, Demand.PRIORITY_FORECAST)
                .withPeggingIdentity(MrpPegging.salesForecastLine(forecastId, "00001"));
    }

    private static Demand productionRun(String workEffortId, String productId, String quantity, String due) {
        return new Demand(productId, bd(quantity), at(due), "MANUF_ORDER_REQ", workEffortId,
                Demand.PRIORITY_PRODUCTION_RUN).withPeggingIdentity(MrpPegging.productionRun(workEffortId));
    }

    private static Demand transfer(String requirementId, String destination, boolean surplus, String need, String ship) {
        return Demand.transferRequirement("ITEM", bd("10"), at(need), at(ship), requirementId, destination, surplus,
                false);
    }

    /** A Minimum Stock demand, undated as the run collects it, named so the batches can be read. */
    private static Demand minimumStock(String name, String productId, String quantity) {
        return new Demand(productId, bd(quantity), null, "REQUIRED_MRP", name, Demand.PRIORITY_SAFETY_STOCK);
    }

    /** The batches as the run makes them, where every residual's limits change something: its own kind's batch. */
    private static List<MrpDemandBatches.Batch> batches(MrpDemandPriority ladder, MrpBatchBuckets buckets,
            Demand... demands) {
        return batches(ladder, buckets, productId -> false, demands);
    }

    /** The batches as the run makes them: the demands sorted by priority under the ladder, then grouped. */
    private static List<MrpDemandBatches.Batch> batches(MrpDemandPriority ladder, MrpBatchBuckets buckets,
            Predicate<String> residualJoinsOwn, Demand... demands) {
        List<Demand> sorted = new ArrayList<>(List.of(demands));
        sorted.sort(MrpConstrainedService.byPriority(ladder));
        return MrpDemandBatches.group(sorted, buckets, ladder::rankOf, at(RUN), residualJoinsOwn);
    }

    /** Each batch as its members' event names joined by "+", the batches in planning order. */
    private static String describe(List<MrpDemandBatches.Batch> batches) {
        return batches.stream().map(batch -> batch.members().stream().map(Demand::getEventName)
                .collect(Collectors.joining("+"))).collect(Collectors.joining(" "));
    }

    private static void assertRefused(String label, String period, String periods) {
        try {
            MrpDemandBatches.aggregationOf(DMD, "FAC", "RULE", at(RUN), period, periods);
            fail(period + "/" + periods + " should be refused");
        } catch (MrpRunFailure e) {
            assertEquals(label, e.getLabel(), period + "/" + periods);
        }
    }

    /** CASE-1: without the setting, or with NONE, nothing merges. */
    @Test
    public void absentAndNoneMeanNoAggregation() {
        assertFalse(MrpDemandBatches.aggregationOf(DMD, "FAC", "RULE", at(RUN), null, null).merges());
        assertFalse(MrpDemandBatches.aggregationOf(DMD, "FAC", "RULE", at(RUN), "MRP_AGGR_NONE", null).merges());
        assertEquals("SO-A SO-B", describe(batches(NO_LADDER, null, salesOrder("SO-A", "SKATE", "60", WEDNESDAY),
                salesOrder("SO-B", "SKATE", "50", WEDNESDAY))));
    }

    /**
     * OFBIZ-13832: requirement aggregation is read and refused as demand aggregation is, and its refusal names its own
     * setting.
     */
    @Test
    public void aRequirementAggregationRefusalNamesItsSetting() {
        String setting = MrpRuleInForce.SETTING_REQUIREMENT_AGGREGATION;
        assertEquals(new MrpDemandBatches.Aggregation("MRP_AGGR_WEEK", 2),
                MrpDemandBatches.aggregationOf(setting, "FAC", "RULE", at(RUN), "MRP_AGGR_WEEK", "2"));
        for (String[] refused : new String[][] {{"MRP_AGGR_NONE", "2"}, {"MRP_AGGR_DAY", "0"}, {"X", null}}) {
            try {
                MrpDemandBatches.aggregationOf(setting, "FAC", "RULE", at(RUN), refused[0], refused[1]);
                fail(refused[0] + "/" + refused[1] + " should be refused");
            } catch (MrpRunFailure e) {
                assertEquals(setting, e.getParams().get("settingEnumId"));
            }
        }
    }

    /** DAY and WEEK carry their periods, the row's qualifier, 1 when it has none. */
    @Test
    public void dayAndWeekCarryTheirPeriods() {
        assertEquals(new MrpDemandBatches.Aggregation("MRP_AGGR_DAY", 1),
                MrpDemandBatches.aggregationOf(DMD, "FAC", "RULE", at(RUN), "MRP_AGGR_DAY", null));
        MrpDemandBatches.Aggregation weeks = MrpDemandBatches.aggregationOf(DMD, "FAC", "RULE", at(RUN), "MRP_AGGR_WEEK", "2");
        assertEquals(2, weeks.periods());
        assertTrue(weeks.byWeek());
    }

    /**
     * A value the engine does not know, and periods that are not a whole number of 1 or more, are refused when the run
     * starts, never read as what absence means.
     */
    @Test
    public void anUnknownValueIsRefused() {
        assertRefused("ManufacturingMrpAggregationValueUnknown", "MRP_AGGR_MONTH", null);
        for (String periods : List.of("0", "1.5", "-2", "x")) {
            assertRefused("ManufacturingMrpAggregationPeriodsUnusable", "MRP_AGGR_DAY", periods);
        }
    }

    /** CASE-18: periods beside NONE, or on a row with no value, have no buckets to count and are refused. */
    @Test
    public void periodsWithoutDayOrWeekAreRefused() {
        assertRefused("ManufacturingMrpAggregationPeriodsUnusable", null, "2");
        assertRefused("ManufacturingMrpAggregationPeriodsUnusable", "MRP_AGGR_NONE", "2");
    }

    /**
     * CASE-2 and CASE-3: one product and one day merge whatever the rank, a forecast with the sales orders under the
     * default order as under a ladder ranking them together; another product's forecast stays apart.
     */
    @Test
    public void demandsOfAnyRankMerge() {
        Demand[] demands = {forecast("FC-1", "SKATE", "40", WEDNESDAY), salesOrder("SO-B", "SKATE", "50", WEDNESDAY),
            salesOrder("SO-A", "SKATE", "60", WEDNESDAY), forecast("FC-2", "WHEEL", "40", WEDNESDAY)};
        assertEquals("SO-A+SO-B+FC-1 FC-2", describe(batches(NO_LADDER, days(1), demands)));
        assertEquals(3, batches(SALES_AND_FORECAST, days(1), demands).get(0).members().size());
    }

    /** Without a ladder each type is a rank of its own: a sales order goes before a production run due earlier. */
    @Test
    public void withoutALadderEachTypeIsARankOfItsOwn() {
        assertEquals("SO-A+WE-1", describe(batches(NO_LADDER, days(1), productionRun("WE-1", "DECK", "30", WEDNESDAY),
                salesOrder("SO-A", "DECK", "30", "2026-03-04 10:00:00"))));
    }

    /**
     * CASE-15: at their source, residual transfers to two destinations share a batch, surplus transfers to two
     * destinations share another, and the source's own sales order due the same day has a batch of its own. Each
     * member keeps its own destination.
     */
    @Test
    public void transfersMergeAcrossDestinationsByKindApartFromOtherDemands() {
        String ship = "2026-03-06 00:00:00";
        List<MrpDemandBatches.Batch> batches = batches(NO_LADDER, days(1), transfer("R1", "S1", false, ship, ship),
                transfer("R3", "S3", false, ship, ship), transfer("R4", "S1", true, ship, ship),
                transfer("R5", "S3", true, ship, ship), salesOrder("SO-I", "ITEM", "10", ship));
        assertEquals("SO-I R1+R3 R4+R5", describe(batches));
        assertEquals("S3", batches.get(1).members().get(1).getDestinationFacilityId());
    }

    /** A transfer at its source falls in the bucket of the date it must leave, not of the date it is wanted. */
    @Test
    public void aTransferIsBucketedByTheDateItMustLeave() {
        assertEquals("R3 R1+R2", describe(batches(NO_LADDER, days(1),
                transfer("R3", "S1", false, "2026-03-06 00:00:00", "2026-03-05 00:00:00"),
                transfer("R1", "S1", false, "2026-03-09 00:00:00", "2026-03-06 00:00:00"),
                transfer("R2", "S1", false, "2026-03-10 00:00:00", "2026-03-06 00:00:00"))));
    }

    /** CASE-14: an undated demand never merges. */
    @Test
    public void undatedDemandNeverMerges() {
        assertEquals("SO-A SO-B", describe(batches(NO_LADDER, days(1), salesOrder("SO-A", "SKATE", "60", null),
                salesOrder("SO-B", "SKATE", "50", null))));
    }

    /**
     * Minimum Stock is batched as due at the run's start, the need date its peg names: it falls in the run's first
     * bucket and merges there with its product's other demands, and the batch is due at the run's start. A demand of
     * the next bucket stays apart.
     */
    @Test
    public void minimumStockIsBatchedAtTheRunsStart() {
        List<MrpDemandBatches.Batch> batches = batches(NO_LADDER, days(1), minimumStock("MIN", "SKATE", "100"),
                salesOrder("SO-MON", "SKATE", "60", "2026-03-02 15:00:00"),
                salesOrder("SO-TUE", "SKATE", "50", "2026-03-03 00:00:00"));
        assertEquals("SO-MON+MIN SO-TUE", describe(batches));
        assertEquals(Integer.valueOf(0), batches.get(0).bucket());
        assertEquals(at(RUN), batches.get(0).date());
    }

    /** A sales order with no ship date still merges with nothing, Minimum Stock at the run's start included. */
    @Test
    public void aSalesOrderWithNoShipDateStaysApartFromMinimumStock() {
        assertEquals("SO-MON+MIN SO-U", describe(batches(NO_LADDER, days(1), salesOrder("SO-U", "SKATE", "40", null),
                minimumStock("MIN", "SKATE", "100"), salesOrder("SO-MON", "SKATE", "60", "2026-03-02 15:00:00"))));
    }

    /**
     * A residual whose limits change nothing for its product at the source joins the source's own batch of its bucket,
     * each member keeping its place: the DC's sales order and the residuals to two stores make one batch, while the
     * surplus transfers stay a batch of their own. Swapnil's case: the plant's Minimum Stock and a store's residual
     * leaving at the run's start make one batch, due then.
     */
    @Test
    public void aResidualJoinsTheSourcesOwnBatchWhereItsLimitsChangeNothing() {
        String ship = "2026-03-06 00:00:00";
        assertEquals("SO-I+R1+R3 R4+R5", describe(batches(NO_LADDER, days(1), productId -> true,
                transfer("R1", "S1", false, ship, ship), transfer("R3", "S3", false, ship, ship),
                transfer("R4", "S1", true, ship, ship), transfer("R5", "S3", true, ship, ship),
                salesOrder("SO-I", "ITEM", "10", ship))));
        List<MrpDemandBatches.Batch> plant = batches(NO_LADDER, days(1), productId -> true,
                minimumStock("MIN", "ITEM", "100"), transfer("R1", "S1", false, "2026-02-27 00:00:00", RUN));
        assertEquals("R1+MIN", describe(plant));
        assertEquals(at(RUN), plant.get(0).date());
    }

    /**
     * With the setting absent or NONE nothing new merges: Minimum Stock, and a residual whose limits change nothing,
     * are batches of one in no bucket, as before.
     */
    @Test
    public void withoutAggregationMinimumStockAndResidualsStayBatchesOfOne() {
        List<MrpDemandBatches.Batch> batches = batches(NO_LADDER, null, productId -> true,
                minimumStock("MIN", "ITEM", "100"), transfer("R1", "S1", false, RUN, RUN),
                salesOrder("SO-I", "ITEM", "10", RUN));
        assertEquals("SO-I R1 MIN", describe(batches));
        assertNull(batches.get(2).bucket());
    }

    /**
     * Swapnil's case: the plant has no lane in for the product, makes it and has none on hand, so nothing can be held
     * back from a residual whatever its minimum. Likewise with stock on hand, where no minimum is kept and no surplus
     * transfer claims any.
     */
    @Test
    public void aResidualsLimitsChangeNothingWithNoLaneAndNothingToHold() {
        assertTrue(MrpDemandBatches.residualLimitsChangeNothing(false, bd("100"), BigDecimal.ZERO, BigDecimal.ZERO,
                true));
        assertTrue(MrpDemandBatches.residualLimitsChangeNothing(false, BigDecimal.ZERO, BigDecimal.ZERO, bd("50"),
                false));
    }

    /** Swapnil's counter-case: a lane in from Plant2, which the residual may not use, keeps it apart. */
    @Test
    public void aResidualStaysApartWithALaneIn() {
        assertFalse(MrpDemandBatches.residualLimitsChangeNothing(true, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, true));
    }

    /**
     * Stock the residual must leave alone keeps it apart: the floor over stock on hand, a surplus transfer's claim
     * over it, or a bought product with none on hand yet, whose lot surplus goes on hand while the run plans.
     */
    @Test
    public void aResidualStaysApartWhereStockIsHeldBack() {
        assertFalse(MrpDemandBatches.residualLimitsChangeNothing(false, bd("100"), BigDecimal.ZERO, bd("30"), true));
        assertFalse(MrpDemandBatches.residualLimitsChangeNothing(false, BigDecimal.ZERO, bd("20"), bd("30"), true));
        assertFalse(MrpDemandBatches.residualLimitsChangeNothing(false, bd("100"), BigDecimal.ZERO, BigDecimal.ZERO,
                false));
    }

    /**
     * CASE-2, CASE-3, CASE-5, CASE-8: a batch is due when its earliest member is, as stored, whatever its bucket and
     * whatever that member's rank.
     */
    @Test
    public void aBatchIsDatedByItsEarliestMember() {
        MrpDemandBatches.Batch week = batches(NO_LADDER, weeks(1), salesOrder("SO-A", "SKATE", "60", WEDNESDAY),
                salesOrder("SO-C", "SKATE", "30", "2026-03-06 00:00:00")).get(0);
        assertEquals(at(WEDNESDAY), week.date());
        assertEquals(0, bd("90").compareTo(week.quantity()));
        MrpDemandBatches.Batch weekend = batches(NO_LADDER, days(1),
                salesOrder("SO-SAT", "SKATE", "40", "2026-03-07 00:00:00"),
                salesOrder("SO-SUN", "SKATE", "20", "2026-03-08 00:00:00")).get(0);
        assertEquals(at("2026-03-07 00:00:00"), weekend.date());
        MrpDemandBatches.Batch mixed = batches(NO_LADDER, days(1), salesOrder("SO-A", "SKATE", "60", "2026-03-04 15:00:00"),
                forecast("FC-1", "SKATE", "50", WEDNESDAY)).get(0);
        assertEquals("SO-A+FC-1", describe(List.of(mixed)));
        assertEquals(at(WEDNESDAY), mixed.date());
    }

    /** CASE-7: a batch holding a past-due demand is dated before the run, by that demand. */
    @Test
    public void aPastDueBatchIsDatedBeforeTheRun() {
        List<MrpDemandBatches.Batch> batches = batches(NO_LADDER, days(2),
                salesOrder("SO-P", "SKATE", "30", "2026-02-26 00:00:00"),
                salesOrder("SO-T", "SKATE", "40", "2026-03-03 00:00:00"),
                salesOrder("SO-B", "SKATE", "50", WEDNESDAY));
        assertEquals("SO-P+SO-T SO-B", describe(batches));
        assertEquals(at("2026-02-26 00:00:00"), batches.get(0).date());
    }

    /**
     * A batch stands where its most urgent member stands in the run's own sort: behind another product's demand of its
     * rank due earlier, and with a forecast riding at its sales order's place, ahead of another product's production
     * run.
     */
    @Test
    public void aBatchTakesItsMostUrgentMembersPlace() {
        assertEquals("X1+X2 Y1", describe(batches(NO_LADDER, days(1), salesOrder("X1", "X", "10", "2026-03-04 10:00:00"),
                salesOrder("Y1", "Y", "10", "2026-03-04 12:00:00"), salesOrder("X2", "X", "10", "2026-03-04 15:00:00"))));
        assertEquals("Y1 X1+X2", describe(batches(NO_LADDER, days(1), salesOrder("Y1", "Y", "10", "2026-03-03 12:00:00"),
                salesOrder("X1", "X", "10", "2026-03-03 15:00:00"), salesOrder("X2", "X", "10", "2026-03-03 16:00:00"))));
        assertEquals("X1+XF WE-Y", describe(batches(NO_LADDER, days(1), forecast("XF", "X", "10", WEDNESDAY),
                productionRun("WE-Y", "Y", "10", WEDNESDAY), salesOrder("X1", "X", "10", "2026-03-04 15:00:00"))));
    }

    /** A batch with a sales order is planned to be ready to ship, one without is not, and an undated one is due now. */
    @Test
    public void aBatchWithASalesOrderShipsToCustomer() {
        assertTrue(batches(NO_LADDER, days(1), salesOrder("SO-A", "SKATE", "60", WEDNESDAY),
                forecast("FC-1", "SKATE", "40", WEDNESDAY)).get(0).shipsToCustomer());
        assertFalse(batches(NO_LADDER, days(1), forecast("FC-1", "SKATE", "40", WEDNESDAY)).get(0).shipsToCustomer());
        assertEquals(at(RUN), batches(NO_LADDER, days(1), salesOrder("SO-U", "SKATE", "60", null)).get(0)
                .plannerMembers(at(RUN)).get(0).due());
    }

    /**
     * CASE-3, CASE-10 and CASE-11: members go by rank, then due time, then the fixed id. A forecast due first goes
     * after the sales order under the default order, and before it when the two are ranked together; at one rank and
     * one moment the id decides, never the type.
     */
    @Test
    public void membersGoByRankThenDueTimeThenId() {
        assertEquals("SO-A+SO-B", describe(batches(NO_LADDER, days(1), salesOrder("SO-B", "SKATE", "50", "2026-03-04 15:00:00"),
                salesOrder("SO-A", "SKATE", "60", "2026-03-04 10:00:00"))));
        Demand[] orderAndForecast = {salesOrder("SO-A", "SKATE", "60", "2026-03-04 15:00:00"),
            forecast("FC-1", "SKATE", "50", WEDNESDAY)};
        assertEquals("SO-A+FC-1", describe(batches(NO_LADDER, days(1), orderAndForecast)));
        assertEquals("FC-1+SO-A", describe(batches(SALES_AND_FORECAST, days(1), orderAndForecast)));
        assertEquals("PR-0+SO1+SO2", describe(batches(SALES_AND_RUNS, days(1), salesOrder("SO2", "DECK", "30", WEDNESDAY),
                salesOrder("SO1", "DECK", "30", WEDNESDAY), productionRun("PR-0", "DECK", "30", WEDNESDAY))));
    }

    private static final String TUESDAY_CLOSE = "2026-03-03 16:30:00";
    private static final String THURSDAY = "2026-03-05 12:00:00";

    private static MrpDemandBatches.Level skate(String gross, String pegged, String unmet, String available) {
        return new MrpDemandBatches.Level("SKATE", null, 0, null, bd(gross), bd(pegged), bd(unmet), at(available),
                false);
    }

    private static MrpDemandBatches.Level deck(String gross, String pegged, boolean late) {
        return new MrpDemandBatches.Level("DECK", "SKATE", 1, BigDecimal.ONE, bd(gross), bd(pegged), BigDecimal.ZERO,
                at(TUESDAY_CLOSE), late);
    }

    /** Each share as member:quantity/unmet/late, joined by commas. */
    private static String shares(Map<String, List<MrpDemandBatches.Share>> byProduct, String productId) {
        return byProduct.get(productId).stream().map(share -> share.member() + ":"
                + share.quantity().stripTrailingZeros().toPlainString() + "/"
                + share.unmet().stripTrailingZeros().toPlainString() + "/" + (share.late() ? "Y" : "N"))
                .collect(Collectors.joining(","));
    }

    private static Map<String, List<MrpDemandBatches.Share>> split(List<MrpDemandBatches.Level> levels,
            String... quantities) {
        List<BigDecimal> asked = List.of(quantities).stream().map(BigDecimal::new).collect(Collectors.toList());
        List<Timestamp> needs = asked.stream().map(q -> at(WEDNESDAY)).collect(Collectors.toList());
        return MrpDemandBatches.shares(levels, asked, needs);
    }

    /** The worked example: 20 skateboards and 30 decks in stock go to SO-A, the first member. */
    @Test
    public void stockGoesToTheFirstMembersAtEveryLevel() {
        Map<String, List<MrpDemandBatches.Share>> byProduct = split(List.of(deck("90", "60", false),
                skate("110", "90", "0", TUESDAY_CLOSE)), "60", "50");
        assertEquals("0:40/0/N,1:50/0/N", shares(byProduct, "SKATE"));
        assertEquals("0:10/0/N,1:50/0/N", shares(byProduct, "DECK"));
    }

    /** The worked example, 70 of 90 made: the 20 unmet fall on SO-B, Short and Late; SO-A is Late too. */
    @Test
    public void aShortfallFallsOnTheLastMembersAndLateBeforeShort() {
        assertEquals("0:40/0/Y,1:50/20/Y", shares(split(List.of(skate("110", "90", "20", THURSDAY)), "60", "50"),
                "SKATE"));
    }

    /**
     * The decks for the skateboard's lot - ten here - are needed by no member, yet raised for the batch: they are
     * pegged to the last member, so the decks' shares add up to the 70 raised.
     */
    @Test
    public void aParentsLotIsPeggedToTheLastMember() {
        assertEquals("0:10/0/N,1:60/0/N", shares(split(List.of(skate("110", "90", "0", TUESDAY_CLOSE),
                deck("100", "70", false)), "60", "50"), "DECK"));
    }

    /** R7: below the demand's own product every member is late with the level, though on time at its own product. */
    @Test
    public void belowItsOwnProductEveryMemberIsLateWithTheLevel() {
        Map<String, List<MrpDemandBatches.Share>> byProduct = split(List.of(skate("110", "90", "0", TUESDAY_CLOSE),
                deck("90", "60", true)), "60", "50");
        assertEquals("0:40/0/N,1:50/0/N", shares(byProduct, "SKATE"));
        assertEquals("0:10/0/Y,1:50/0/Y", shares(byProduct, "DECK"));
    }

    /** A member the stock covers has no share, so no peg, at that level or below. */
    @Test
    public void aMemberCoveredFromStockHasNoShare() {
        Map<String, List<MrpDemandBatches.Share>> byProduct = split(List.of(skate("110", "40", "0", TUESDAY_CLOSE),
                deck("40", "40", false)), "60", "50");
        assertEquals("1:40/0/N", shares(byProduct, "SKATE"));
        assertEquals("1:40/0/N", shares(byProduct, "DECK"));
    }

    /** A batch of one gets today's figures: the level's pegged quantity and unmet quantity. */
    @Test
    public void aBatchOfOneGetsTheLevelsOwnFigures() {
        Map<String, List<MrpDemandBatches.Share>> byProduct = split(List.of(skate("60", "40", "10", THURSDAY),
                deck("40", "25", false)), "60");
        assertEquals("0:40/10/Y", shares(byProduct, "SKATE"));
        assertEquals("0:25/0/N", shares(byProduct, "DECK"));
    }

    /** The messages' figures: a batch short by 30 leaves SO-B 30 short; short by 70, SO-A 20 and SO-B 50. */
    @Test
    public void theBatchsShortfallFallsOnTheLastMembers() {
        List<Demand> members = List.of(salesOrder("SO-A", "SKATE", "60", WEDNESDAY),
                salesOrder("SO-B", "SKATE", "50", WEDNESDAY));
        assertEquals(List.of(BigDecimal.ZERO, bd("30")), MrpDemandBatches.unmetOfMembers(members, bd("30")));
        assertEquals(List.of(bd("20"), bd("50")), MrpDemandBatches.unmetOfMembers(members, bd("70")));
    }
}
