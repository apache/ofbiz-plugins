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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/** The options of a routing task built from its resource rows, and the choice among them when none is on time. */
public class MrpTaskResourcesTests {

    private static MrpTaskResources.Row alt(String from, String to, Long seq, Long setup, Long perUnit) {
        return new MrpTaskResources.Row(from, to, MrpTaskResources.ALTERNATE, seq, setup, perUnit);
    }

    private static MrpTaskResources.Row sim(String from, String to) {
        return new MrpTaskResources.Row(from, to, MrpTaskResources.SIMULTANEOUS, null, null, null);
    }

    private static List<String> ids(List<MrpTaskResources.Option> options) {
        return options.stream().map(MrpTaskResources.Option::fixedAssetId).toList();
    }

    /** No rows: one option, the primary, with no companion - the task plans as it always has. */
    @Test
    public void noRowsGiveThePrimaryAlone() {
        List<MrpTaskResources.Option> options = MrpTaskResources.optionsFrom("P1", List.of(), true);
        assertEquals(1, options.size());
        assertTrue(options.get(0).isPrimary());
        assertTrue(options.get(0).companions().isEmpty());
    }

    /** Alternates come after the primary in sequenceNum order; empty or 0 ranks with the primary but after it. */
    @Test
    public void alternatesAreRankedAfterThePrimary() {
        List<MrpTaskResources.Option> options = MrpTaskResources.optionsFrom("P1", List.of(
                alt("P1", "P3", 2L, null, null), alt("P1", "P2", 1L, 0L, 80000L), alt("P1", "P0", null, null, null)),
                true);
        assertEquals(List.of("P1", "P0", "P2", "P3"), ids(options));
        assertEquals(Long.valueOf(80000L), options.get(2).perUnitMillis());
        assertEquals(MrpTaskResources.ALTERNATE, options.get(1).assocTypeId());
    }

    /** With the switch off, alternates are ignored, the machine's and a companion's alike; companions stay. */
    @Test
    public void switchOffKeepsCompanionsOnly() {
        List<MrpTaskResources.Option> options = MrpTaskResources.optionsFrom("P1", List.of(
                alt("P1", "P2", 1L, null, null), sim("P1", "DIE1"), alt("DIE1", "DIE2", 1L, null, null)), false);
        assertEquals(1, options.size());
        assertEquals("DIE1", options.get(0).companions().get(0).fixedAssetId());
        assertTrue(options.get(0).companions().get(0).alternates().isEmpty());
    }

    /** A companion's alternates come in rank order; an alternate machine needs a companion only through its own row. */
    @Test
    public void companionsHangOffTheirOwnResource() {
        List<MrpTaskResources.Option> options = MrpTaskResources.optionsFrom("P1", List.of(
                alt("P1", "P2", 1L, null, null), sim("P1", "DIE1"), alt("DIE1", "DIE3", 2L, null, null),
                alt("DIE1", "DIE2", 1L, null, null)), true);
        assertEquals(List.of("DIE1", "DIE2", "DIE3"), options.get(0).companions().get(0).inRankOrder());
        assertTrue(options.get(1).companions().isEmpty());
    }

    /** An alternate of a companion is not an option for the machine. */
    @Test
    public void companionAlternateIsNotAMachineOption() {
        List<MrpTaskResources.Option> options = MrpTaskResources.optionsFrom("P1", List.of(
                sim("P1", "DIE1"), alt("DIE1", "DIE2", 1L, null, null)), true);
        assertEquals(List.of("P1"), ids(options));
    }

    /** Least Short first, then least Late, then rank (the lower index). */
    @Test
    public void choiceIsLeastShortThenLeastLateThenRank() {
        assertEquals(1, MrpTaskResources.choose(List.of(10L, 0L, 0L), List.of(0L, 500L, 500L)));
        assertEquals(2, MrpTaskResources.choose(List.of(0L, 0L, 0L), List.of(900L, 700L, 600L)));
        assertEquals(0, MrpTaskResources.choose(List.of(0L, 0L), List.of(600L, 600L)));
        assertEquals(-1, MrpTaskResources.choose(List.of(), List.of()));
    }
}
