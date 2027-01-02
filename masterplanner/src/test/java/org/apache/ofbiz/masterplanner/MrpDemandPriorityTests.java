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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.base.util.UtilXml;
import org.apache.ofbiz.masterplanner.MrpConstrainedService.Demand;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Unit tests for the demand sort a planning rule governs — which demand classes are planned, the order they are
 * served in, and dated-before-undated within a class.
 *
 * <p>Pure JUnit: the ladder is built from ranks directly rather than resolved from a rule, so the sort can be
 * exercised without a database. Resolving a rule needs a {@code Delegator} and is covered by the integration
 * suite instead.</p>
 */
public class MrpDemandPriorityTests {

    private static final Timestamp DUE = Timestamp.valueOf("2026-06-01 10:00:00");

    private static Demand demand(String productId, int priorityClass, Timestamp requiredBy) {
        return new Demand(productId, BigDecimal.ONE, requiredBy, "REQUIRED_MRP", null, priorityClass);
    }

    /** With no rule, the engine's own class values are the order. */
    @Test
    public void noLadderMeansTheEnginesOwnOrder() {
        List<Demand> demands = new ArrayList<>(UtilMisc.toList(
                demand("FCST", Demand.PRIORITY_FORECAST, DUE),
                demand("SO", Demand.PRIORITY_SALES_ORDER, DUE)));

        demands.sort(MrpConstrainedService.byPriority(null));

        assertEquals("SO", demands.get(0).getProductId());
    }

    /**
     * Position in the ladder is the rank, not the number in it.
     *
     * <p>A planner numbering rows 1, 2, 3 and one numbering them 10, 20, 30 must get the same plan, which is
     * why the rule's own sequence numbers never reach the sort.</p>
     */
    @Test
    public void aReorderedLadderChangesWhichDemandIsServedFirst() {
        // Forecast promoted above sales orders: the ranks decide, not the classes.
        MrpDemandPriority ladder = new MrpDemandPriority(UtilMisc.toMap(
                Demand.PRIORITY_FORECAST, 1, Demand.PRIORITY_SALES_ORDER, 2), true);
        List<Demand> demands = new ArrayList<>(UtilMisc.toList(
                demand("SO", Demand.PRIORITY_SALES_ORDER, DUE),
                demand("FCST", Demand.PRIORITY_FORECAST, DUE)));

        demands.sort(MrpConstrainedService.byPriority(ladder));

        assertEquals("FCST", demands.get(0).getProductId());
    }

    /** A ladder plans only the classes it names: leaving a type out is how a rule keeps it from being planned. */
    @Test
    public void aClassTheLadderDoesNotNameIsNotPlanned() {
        MrpDemandPriority ladder = new MrpDemandPriority(
                UtilMisc.toMap(Demand.PRIORITY_SALES_ORDER, 1), true);

        assertTrue(ladder.plans(Demand.PRIORITY_SALES_ORDER));
        assertFalse(ladder.plans(Demand.PRIORITY_FORECAST), "a class the ladder leaves out is not planned");
        assertEquals(UtilMisc.toList("MANUF_ORDER_REQ", "INTERNAL_REQ_REQ", "REQUIRED_MRP",
                "SALES_FORECAST"), ladder.getUnplannedDemandTypes());
    }

    /** Without a ladder - no rule, or a rule with only other settings - every class is planned. */
    @Test
    public void withoutALadderEveryClassIsPlanned() {
        MrpDemandPriority ladder = new MrpDemandPriority(emptyRanks(), true);

        for (int priorityClass : new int[] {Demand.PRIORITY_SALES_ORDER, Demand.PRIORITY_PRODUCTION_RUN,
                Demand.PRIORITY_INTERNAL_REQUIREMENT, Demand.PRIORITY_SAFETY_STOCK, Demand.PRIORITY_FORECAST}) {
            assertTrue(ladder.plans(priorityClass), "class " + priorityClass + " is planned");
            assertEquals(priorityClass, ladder.rankOf(priorityClass), "at its own constant");
        }
        assertTrue(ladder.getUnplannedDemandTypes().isEmpty());
    }

    /**
     * Demand of a type the ladder leaves out is taken out before planning and counted per type. Every type left out
     * is listed, even one with nothing to take out, so the planner sees the gap in the ladder before it matters.
     */
    @Test
    public void unplannedDemandIsTakenOutAndCountedPerType() {
        MrpDemandPriority ladder = new MrpDemandPriority(UtilMisc.toMap(
                Demand.PRIORITY_SALES_ORDER, 1, Demand.PRIORITY_FORECAST, 2), true);
        List<Demand> demands = new ArrayList<>(UtilMisc.toList(
                demand("MIN_A", Demand.PRIORITY_SAFETY_STOCK, null),
                demand("SO", Demand.PRIORITY_SALES_ORDER, DUE),
                demand("PRUN", Demand.PRIORITY_PRODUCTION_RUN, DUE),
                demand("FCST", Demand.PRIORITY_FORECAST, DUE),
                demand("MIN_B", Demand.PRIORITY_SAFETY_STOCK, null)));

        Map<String, Integer> removed = ladder.removeUnplanned(demands);

        Map<String, Integer> expected = new LinkedHashMap<>();
        expected.put("MANUF_ORDER_REQ", 1);
        expected.put("INTERNAL_REQ_REQ", 0);
        expected.put("REQUIRED_MRP", 2);
        assertEquals(new ArrayList<>(expected.entrySet()), new ArrayList<>(removed.entrySet()),
                "each type left out, in the engine's order, with what it left unplanned");
        assertEquals(UtilMisc.toList("SO", "FCST"),
                UtilMisc.toList(demands.get(0).getProductId(), demands.get(1).getProductId()));
        assertEquals(2, demands.size());
    }

    /** Without a ladder nothing is taken out and nothing is reported. */
    @Test
    public void withoutALadderNothingIsTakenOut() {
        MrpDemandPriority ladder = new MrpDemandPriority(emptyRanks(), true);
        List<Demand> demands = new ArrayList<>(UtilMisc.toList(
                demand("SO", Demand.PRIORITY_SALES_ORDER, DUE),
                demand("FCST", Demand.PRIORITY_FORECAST, DUE)));

        assertTrue(ladder.removeUnplanned(demands).isEmpty());
        assertEquals(2, demands.size());
    }

    /**
     * Within a class, dated demand is served before undated — which is what the engine already does, so the
     * default has to reproduce it exactly.
     */
    @Test
    public void datedDemandPrecedesUndatedWithinAClassByDefault() {
        List<Demand> demands = new ArrayList<>(UtilMisc.toList(
                demand("UNDATED", Demand.PRIORITY_SALES_ORDER, null),
                demand("DATED", Demand.PRIORITY_SALES_ORDER, DUE)));

        demands.sort(MrpConstrainedService.byPriority(null));

        assertEquals("DATED", demands.get(0).getProductId());
    }

    /** Set to N, undated comes first inside the class. */
    @Test
    public void undatedDemandPrecedesDatedWhenTheSettingIsN() {
        MrpDemandPriority ladder = new MrpDemandPriority(emptyRanks(), false);
        List<Demand> demands = new ArrayList<>(UtilMisc.toList(
                demand("DATED", Demand.PRIORITY_SALES_ORDER, DUE),
                demand("UNDATED", Demand.PRIORITY_SALES_ORDER, null)));

        demands.sort(MrpConstrainedService.byPriority(ladder));

        assertEquals("UNDATED", demands.get(0).getProductId());
    }

    /**
     * Neither value may cross a priority class.
     *
     * <p>The setting orders demands INSIDE a class, after the ladder has decided the classes, so an undated
     * sales order still outranks a dated forecast under both values.</p>
     */
    @Test
    public void theSettingNeverCrossesAPriorityClass() {
        for (boolean datedFirst : new boolean[] {true, false}) {
            MrpDemandPriority ladder = new MrpDemandPriority(emptyRanks(), datedFirst);
            List<Demand> demands = new ArrayList<>(UtilMisc.toList(
                    demand("DATED_FORECAST", Demand.PRIORITY_FORECAST, DUE),
                    demand("UNDATED_SALES", Demand.PRIORITY_SALES_ORDER, null)));

            demands.sort(MrpConstrainedService.byPriority(ladder));

            assertEquals("UNDATED_SALES", demands.get(0).getProductId(),
                    "the class decides first, whatever the dates (datedFirst=" + datedFirst + ")");
        }
    }

    /** A class of only undated demands still sorts reproducibly, falling through to product id. */
    @Test
    public void aClassOfUndatedDemandsStillSortsReproducibly() {
        List<Demand> demands = new ArrayList<>(UtilMisc.toList(
                demand("ZZZ", Demand.PRIORITY_SALES_ORDER, null),
                demand("AAA", Demand.PRIORITY_SALES_ORDER, null)));

        demands.sort(MrpConstrainedService.byPriority(null));

        assertEquals("AAA", demands.get(0).getProductId());
    }

    /**
     * Demand types given the same sequence number share one rank, and the next number is the next rank.
     *
     * <p>Still the position that counts, not the number: 10, 10, 20 and 1, 1, 5 are the same ladder.</p>
     */
    @Test
    public void tiedSequenceNumbersShareARank() {
        Map<String, Long> ladder = new LinkedHashMap<>();
        ladder.put("REQUIRED_MRP", 20L);
        ladder.put("SALES_ORDER_SHIP", 10L);
        ladder.put("MANUF_ORDER_REQ", 10L);

        Map<Integer, Integer> ranks = MrpDemandPriority.rankLadder(ladder);

        assertEquals(Integer.valueOf(1), ranks.get(Demand.PRIORITY_SALES_ORDER));
        assertEquals(Integer.valueOf(1), ranks.get(Demand.PRIORITY_PRODUCTION_RUN), "a tie is one priority, not two");
        assertEquals(Integer.valueOf(2), ranks.get(Demand.PRIORITY_SAFETY_STOCK), "the next number is the next rank");
    }

    /** A row with no sequence number has no place to share, so it ranks after every numbered row, on its own. */
    @Test
    public void unnumberedRowsRankLastEachOnItsOwn() {
        Map<String, Long> ladder = new LinkedHashMap<>();
        ladder.put("SALES_FORECAST", null);
        ladder.put("REQUIRED_MRP", null);
        ladder.put("SALES_ORDER_SHIP", 10L);

        Map<Integer, Integer> ranks = MrpDemandPriority.rankLadder(ladder);

        assertEquals(Integer.valueOf(1), ranks.get(Demand.PRIORITY_SALES_ORDER));
        assertEquals(Integer.valueOf(2), ranks.get(Demand.PRIORITY_FORECAST));
        assertEquals(Integer.valueOf(3), ranks.get(Demand.PRIORITY_SAFETY_STOCK));
    }

    /**
     * Classes that share a rank are served together, by date: an earlier production-run need goes ahead of a
     * later sales order, and neither class is exhausted before the other starts. The next rank still waits.
     */
    @Test
    public void demandsOfTiedClassesQueueTogetherByDate() {
        MrpDemandPriority ladder = new MrpDemandPriority(UtilMisc.toMap(
                Demand.PRIORITY_SALES_ORDER, 1, Demand.PRIORITY_PRODUCTION_RUN, 1, Demand.PRIORITY_SAFETY_STOCK, 2), true);
        Timestamp later = Timestamp.valueOf("2026-06-05 10:00:00");
        List<Demand> demands = new ArrayList<>(UtilMisc.toList(
                demand("SO_LATER", Demand.PRIORITY_SALES_ORDER, later),
                demand("MIN_STOCK_EARLIEST", Demand.PRIORITY_SAFETY_STOCK, Timestamp.valueOf("2026-05-01 10:00:00")),
                demand("PRUN_EARLIER", Demand.PRIORITY_PRODUCTION_RUN, DUE),
                demand("SO_EARLIER", Demand.PRIORITY_SALES_ORDER, DUE)));

        demands.sort(MrpConstrainedService.byPriority(ladder));

        assertEquals(UtilMisc.toList("PRUN_EARLIER", "SO_EARLIER", "SO_LATER", "MIN_STOCK_EARLIEST"),
                UtilMisc.toList(demands.get(0).getProductId(), demands.get(1).getProductId(),
                        demands.get(2).getProductId(), demands.get(3).getProductId()));
    }

    /** Dated before undated applies across the whole tier, as it does within one class. */
    @Test
    public void aTiedTierStillServesDatedBeforeUndated() {
        MrpDemandPriority ladder = new MrpDemandPriority(UtilMisc.toMap(
                Demand.PRIORITY_SALES_ORDER, 1, Demand.PRIORITY_SAFETY_STOCK, 1), true);
        List<Demand> demands = new ArrayList<>(UtilMisc.toList(
                demand("UNDATED_SO", Demand.PRIORITY_SALES_ORDER, null),
                demand("DATED_MIN_STOCK", Demand.PRIORITY_SAFETY_STOCK, DUE)));

        demands.sort(MrpConstrainedService.byPriority(ladder));

        assertEquals("DATED_MIN_STOCK", demands.get(0).getProductId());
    }

    /**
     * The demand types a rule can rank are the MRP event types seeded with class Demand, and those are exactly the
     * types this engine plans, each with a name a planner can pick it by.
     *
     * <p>The rule screen offers the seeded Demand types and the engine honours its own list, so a type in one but not
     * the other would be offered and rank nothing, or be planned and never rankable. Read from the seed files, since
     * a unit test has no database.</p>
     */
    @Test
    public void theSeededDemandTypesAreTheTypesTheEnginePlans() throws Exception {
        Map<String, String> seeded = new TreeMap<>();
        for (String dir : UtilMisc.toList("applications/datamodel/data", "applications/manufacturing/data",
                "plugins/masterplanner/data")) {
            try (Stream<Path> files = Files.walk(Paths.get(dir))) {
                for (Path file : files.filter(f -> f.toString().endsWith(".xml")).collect(Collectors.toList())) {
                    NodeList types = UtilXml.readXmlDocument(file.toUri().toURL(), false)
                            .getElementsByTagName("MrpEventType");
                    for (int i = 0; i < types.getLength(); i++) {
                        Element type = (Element) types.item(i);
                        if (MrpDemandPriority.DEMAND_CLASS.equals(type.getAttribute("mrpEventClassEnumId"))) {
                            seeded.put(type.getAttribute("mrpEventTypeId"), type.getAttribute("eventTypeName"));
                        }
                    }
                }
            }
        }

        assertEquals(new TreeSet<>(MrpDemandPriority.knownDemandTypes()), seeded.keySet());
        for (Map.Entry<String, String> type : seeded.entrySet()) {
            assertTrue(UtilValidate.isNotEmpty(type.getValue()), type.getKey() + " has no name");
        }
    }

    /** No ladder: every class is planned at its own constant, which is what no rule means. */
    private static Map<Integer, Integer> emptyRanks() {
        return UtilMisc.toMap();
    }
}
