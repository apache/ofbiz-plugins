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
import java.util.Map;
import java.util.Set;

import org.apache.ofbiz.base.util.UtilMisc;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MrpPegging}: what a re-initialization clears on the pegging rows that survive it.
 */
public class MrpPeggingTests {

    @Test
    public void aSurvivingPegLosesOnlyItsReferenceToADeletedParent() {
        Map<String, Object> approvedComponent = UtilMisc.toMap("requirementId", "R-APPROVED",
                "parentRequirementId", "R-GONE", "fromRequirementId", "R-KEPT");
        assertEquals(List.of("parentRequirementId"),
                MrpPegging.referencesToClear(approvedComponent, Set.of("R-GONE")));
    }

    @Test
    public void anotherFacilitysPegPlannedFromADeletedTransferLosesThatReference() {
        Map<String, Object> sourcePeg = UtilMisc.toMap("requirementId", "R-AT-SOURCE",
                "fromRequirementId", "R-TRANSFER-AT-DESTINATION");
        assertEquals(List.of("fromRequirementId"),
                MrpPegging.referencesToClear(sourcePeg, Set.of("R-TRANSFER-AT-DESTINATION")));
    }

    @Test
    public void aPegOfADeletedRequirementIsDeletedNotCleared() {
        Map<String, Object> peg = UtilMisc.toMap("requirementId", "R-GONE", "parentRequirementId", "R-ALSO-GONE");
        assertTrue(MrpPegging.referencesToClear(peg, Set.of("R-GONE", "R-ALSO-GONE")).isEmpty());
    }

    @Test
    public void aPegPointingAtNothingDeletedIsLeftAlone() {
        Map<String, Object> peg = UtilMisc.toMap("requirementId", "R-KEPT", "parentRequirementId", "R-KEPT-TOO");
        assertTrue(MrpPegging.referencesToClear(peg, Set.of("R-GONE")).isEmpty());
    }
}
