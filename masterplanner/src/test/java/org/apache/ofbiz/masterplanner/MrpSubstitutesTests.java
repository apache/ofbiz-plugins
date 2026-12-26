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

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link MrpSubstitutes#fromRows}: order, the empty quantity, rows ignored (OFBIZ-13794). Pure JUnit. */
public class MrpSubstitutesTests {

    private static Map<String, Object> row(String from, String to, Long sequenceNum, String quantity) {
        Map<String, Object> row = new HashMap<>();
        row.put("productId", from);
        row.put("productIdTo", to);
        row.put("sequenceNum", sequenceNum);
        row.put("quantity", quantity == null ? null : new BigDecimal(quantity));
        return row;
    }

    private static List<String> order(MrpSubstitutes.Loaded loaded, String component) {
        return loaded.byComponent().get(component).stream().map(MrpSubstitution.Substitute::productId)
                .collect(Collectors.toList());
    }

    @Test
    public void substitutesAreTriedBySequenceThenProductTheUnsequencedLast() {
        MrpSubstitutes.Loaded loaded = MrpSubstitutes.fromRows(List.of(row("A", "D", null, null),
                row("A", "C", 2L, null), row("A", "B", 2L, null), row("A", "E", 1L, null)), Set.of("A"));
        assertEquals(List.of("E", "B", "C", "D"), order(loaded, "A"));
    }

    @Test
    public void anEmptyQuantityMeansOneForOne() {
        MrpSubstitutes.Loaded loaded = MrpSubstitutes.fromRows(List.of(row("A", "B", 1L, null)), Set.of("A"));
        assertEquals(0, BigDecimal.ONE.compareTo(loaded.byComponent().get("A").get(0).perUnit()));
    }

    @Test
    public void aRowWithoutAUsableQuantityIsIgnoredAndReported() {
        MrpSubstitutes.Loaded loaded = MrpSubstitutes.fromRows(List.of(row("A", "B", 1L, "0"),
                row("A", "C", 2L, "-1"), row("A", "D", 3L, "2")), Set.of("A"));
        assertEquals(List.of("D"), order(loaded, "A"));
        assertEquals(2, loaded.ignored().size());
        assertEquals("B", loaded.ignored().get(0).productIdTo());
    }

    @Test
    public void onlyTheFacilitysComponentsAndNoSelfSubstituteAreKept() {
        MrpSubstitutes.Loaded loaded = MrpSubstitutes.fromRows(List.of(row("A", "A", 1L, null),
                row("X", "B", 1L, null)), Set.of("A"));
        assertTrue(loaded.byComponent().isEmpty());
        assertTrue(loaded.ignored().isEmpty());
    }
}
