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

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Cutting the ids of a large plan into batches short enough for one IN condition each. */
public class MrpIdBatchesTests {

    private static List<String> ids(int count) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add("R" + i);
        }
        return ids;
    }

    @Test
    public void noIdsMakeNoBatch() {
        assertTrue(MrpIdBatches.of(new ArrayList<>()).isEmpty());
    }

    @Test
    public void idsThatFitMakeOneBatch() {
        assertEquals(List.of(ids(MrpIdBatches.SIZE)), MrpIdBatches.of(ids(MrpIdBatches.SIZE)));
    }

    @Test
    public void moreIdsAreCutInOrderWithTheRestLast() {
        List<String> all = ids(2 * MrpIdBatches.SIZE + 1);
        List<List<String>> batches = MrpIdBatches.of(all);
        assertEquals(3, batches.size());
        assertEquals(all.subList(0, MrpIdBatches.SIZE), batches.get(0));
        assertEquals(all.subList(MrpIdBatches.SIZE, 2 * MrpIdBatches.SIZE), batches.get(1));
        assertEquals(List.of("R" + 2 * MrpIdBatches.SIZE), batches.get(2));
    }
}
