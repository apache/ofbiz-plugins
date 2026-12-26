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

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpChainSizer}: a demand's levels sized to what the whole chain can make inside the horizon
 * (OFBIZ-13462, R25). Times are in minutes and a working day holds 480 of them, so the expected quantities can be
 * worked out by hand from the formula (T - setups) / (sum of times per unit).
 */
public class MrpChainSizerTests {

    private static final int DAYS = 8;
    private static final double DAY = 480;

    /** A machine free all day on every day of the horizon. */
    private static double[] freeEveryDay() {
        double[] free = new double[DAYS];
        Arrays.fill(free, DAY);
        return free;
    }

    private static MrpChainSizer.Step step(double setup, double perUnit, double[] free) {
        return new MrpChainSizer.Step(setup, perUnit, free);
    }

    private static MrpChainSizer.Level made(String id, MrpChainSizer.Step... steps) {
        return MrpChainSizer.Level.made(id, 0, List.of(steps));
    }

    private static double units(Map<String, MrpChainSizer.Result> results, String id) {
        return Math.floor(results.get(id).units() + 1e-6);
    }

    /** Plenty of a part leaves the level bound by its own time, so no part is named: (3 840 - 15) / 5. */
    @Test
    public void aPartWithPlentyReadyIsNotNamed() {
        MrpChainSizer.Level veneer = MrpChainSizer.Level.bought("VENEER", 100_000_000, Double.POSITIVE_INFINITY);
        MrpChainSizer.Level skate = made("SKATE", step(15, 5, freeEveryDay())).part(veneer, 2);
        Map<String, MrpChainSizer.Result> results = MrpChainSizer.size(skate, DAYS);
        assertEquals(765, units(results, "SKATE"), 0);
        assertNull(results.get("SKATE").bindingPart());
    }

    /** A level alone gets its machine's whole horizon, as before: (3 840 - 15) / 5. */
    @Test
    public void aLevelAloneIsSizedToItsWholeHorizon() {
        MrpChainSizer.Level skate = made("SKATE", step(15, 5, freeEveryDay()));
        assertEquals(765, units(MrpChainSizer.size(skate, DAYS), "SKATE"), 0);
    }

    /** The deck, then the assembly from the decks, on free machines: (3 840 - 30) / 10, for both. */
    @Test
    public void aChainOnFreeMachinesFollowsTheFormula() {
        MrpChainSizer.Level deck = made("DECK", step(15, 5, freeEveryDay()));
        MrpChainSizer.Level skate = made("SKATE", step(15, 5, freeEveryDay())).part(deck, 1);
        Map<String, MrpChainSizer.Result> results = MrpChainSizer.size(skate, DAYS);
        assertEquals(381, units(results, "SKATE"), 0);
        assertEquals(381, units(results, "DECK"), 0, "the deck makes only what the assembly can still use");
        assertEquals("DECK", results.get("SKATE").bindingPart());
    }

    /**
     * The deck's machine is booked for the first three days, so the decks are ready from day 3 on, and the assembly
     * gets what is left after them: the switch-over falls at day 5.5, and (2.5 x 480 - 15) / 5 = 237.
     */
    @Test
    public void aBookedMachineMovesTheSwitchOverLater() {
        double[] lam = freeEveryDay();
        lam[0] = 0;
        lam[1] = 0;
        lam[2] = 0;
        MrpChainSizer.Level deck = made("DECK", step(15, 5, lam));
        MrpChainSizer.Level skate = made("SKATE", step(15, 5, freeEveryDay())).part(deck, 1);
        assertEquals(237, units(MrpChainSizer.size(skate, DAYS), "SKATE"), 0);
    }

    /**
     * Two components: one deck (5 minutes) and two wheel assemblies (3 minutes each, so 6 per skateboard). The wheels
     * are the bottleneck: S / 6 = (3 840 - S) / 5, so S = 2 094.5 and 349 skateboards, from 349 decks and 698 wheels.
     */
    @Test
    public void theBottleneckComponentDecides() {
        MrpChainSizer.Level deck = made("DECK", step(0, 5, freeEveryDay()));
        MrpChainSizer.Level wheels = made("WHEELS", step(0, 3, freeEveryDay()));
        MrpChainSizer.Level skate = made("SKATE", step(0, 5, freeEveryDay())).part(deck, 1).part(wheels, 2);
        Map<String, MrpChainSizer.Result> results = MrpChainSizer.size(skate, DAYS);
        assertEquals(349, units(results, "SKATE"), 0);
        assertEquals("WHEELS", results.get("SKATE").bindingPart());
        assertEquals(698, units(results, "WHEELS"), 0);
        // By then the faster deck could have 418 ready; the planner caps a short level to what its parent uses.
        assertEquals(418, units(results, "DECK"), 0);
    }

    /** Stock of the deck counts from the start: 100 + S / 5 = (3 840 - S) / 5, so 434 skateboards. */
    @Test
    public void aComponentsStockIsReadyFromTheStart() {
        MrpChainSizer.Level deck = MrpChainSizer.Level.made("DECK", 100, List.of(step(0, 5, freeEveryDay())));
        MrpChainSizer.Level skate = made("SKATE", step(0, 5, freeEveryDay())).part(deck, 1);
        assertEquals(434, units(MrpChainSizer.size(skate, DAYS), "SKATE"), 0);
    }

    /** A weekend inside the horizon gives no time: six working days, 2 880 minutes, and 288 skateboards. */
    @Test
    public void aDayWithoutWorkingTimeCountsForNothing() {
        double[] week = {DAY, DAY, DAY, DAY, DAY, 0, 0, DAY};
        MrpChainSizer.Level deck = made("DECK", step(0, 5, week));
        MrpChainSizer.Level skate = made("SKATE", step(0, 5, week)).part(deck, 1);
        assertEquals(288, units(MrpChainSizer.size(skate, DAYS), "SKATE"), 0);
    }

    /** Two operations of one routing on two machines run one after the other, as two levels do: 381. */
    @Test
    public void theOperationsOfOneRoutingRunOneAfterTheOther() {
        MrpChainSizer.Level skate = made("SKATE", step(15, 5, freeEveryDay()), step(15, 5, freeEveryDay()));
        assertEquals(381, units(MrpChainSizer.size(skate, DAYS), "SKATE"), 0);
    }

    /** A bought part arriving at day 2 leaves the assembly six days: 6 x 480 / 5 = 576. */
    @Test
    public void aBoughtPartIsReadyFromItsArrival() {
        MrpChainSizer.Level bolts = MrpChainSizer.Level.bought("BOLTS", 0, 2);
        MrpChainSizer.Level skate = made("SKATE", step(0, 5, freeEveryDay())).part(bolts, 4);
        Map<String, MrpChainSizer.Result> results = MrpChainSizer.size(skate, DAYS);
        assertEquals(576, units(results, "SKATE"), 0);
        assertNull(results.get("BOLTS").bindingPart(), "a part bought in time limits nothing");
    }

    /** A bought part that cannot arrive inside the horizon leaves only its stock: 40 bolts, 4 a skateboard, 10. */
    @Test
    public void aBoughtPartThatCannotArriveLeavesOnlyItsStock() {
        MrpChainSizer.Level bolts = MrpChainSizer.Level.bought("BOLTS", 40, Double.POSITIVE_INFINITY);
        MrpChainSizer.Level skate = made("SKATE", step(0, 5, freeEveryDay())).part(bolts, 4);
        assertEquals(10, units(MrpChainSizer.size(skate, DAYS), "SKATE"), 0);
    }

    /** A level whose routing books no machine time makes whatever its components have ready. */
    @Test
    public void aLevelBookingNoMachineTimeTakesWhatItsPartsHave() {
        MrpChainSizer.Level deck = made("DECK", step(0, 5, freeEveryDay()));
        MrpChainSizer.Level kit = MrpChainSizer.Level.made("KIT", 0, List.of()).part(deck, 1);
        assertEquals(768, units(MrpChainSizer.size(kit, DAYS), "KIT"), 0);
    }

    /** A setup longer than the free time makes nothing. */
    @Test
    public void aSetupThatDoesNotFitMakesNothing() {
        double[] short1 = new double[DAYS];
        short1[0] = 10;
        MrpChainSizer.Level skate = made("SKATE", step(15, 5, short1));
        assertEquals(0, units(MrpChainSizer.size(skate, DAYS), "SKATE"), 0);
    }
}
