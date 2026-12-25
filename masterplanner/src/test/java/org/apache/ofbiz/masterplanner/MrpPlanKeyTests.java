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

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * The key a plan is replaced by (Scenario Planning): which run headers and requirements each of its conditions picks.
 */
public class MrpPlanKeyTests {

    private static Map<String, Object> row(String facilityId, String mode, String ruleId, String statusId) {
        Map<String, Object> row = new HashMap<>();
        row.put("facilityId", facilityId);
        row.put("mrpModeEnumId", mode);
        row.put("mrpRuleId", ruleId);
        row.put("statusId", statusId);
        row.put("isSimulation", null);
        return row;
    }

    @Test
    public void headersMatchOnlyTheSameFacilityModeAndRule() {
        MrpPlanKey key = new MrpPlanKey("F", "MRP_CONSTRAINED", "A");
        assertTrue(key.headers().mapMatches(null, row("F", "MRP_CONSTRAINED", "A", null)));
        assertFalse(key.headers().mapMatches(null, row("F", "MRP_CONSTRAINED", "B", null)));
        assertFalse(key.headers().mapMatches(null, row("F", "MRP_CONSTRAINED", null, null)));
        assertFalse(key.headers().mapMatches(null, row("F", "MRP_UNCONSTRAINED", "A", null)));
        assertFalse(key.headers().mapMatches(null, row("G", "MRP_CONSTRAINED", "A", null)));
    }

    @Test
    public void aRunUnderNoRuleMatchesRowsWithNoRule() {
        MrpPlanKey key = new MrpPlanKey("F", "MRP_CONSTRAINED", null);
        assertTrue(key.headers().mapMatches(null, row("F", "MRP_CONSTRAINED", null, null)));
        assertFalse(key.headers().mapMatches(null, row("F", "MRP_CONSTRAINED", "A", null)));
    }

    @Test
    public void requirementsAreTheKeysInTheGivenStatuses() {
        MrpPlanKey key = new MrpPlanKey("F", "MRP_CONSTRAINED", "A");
        assertTrue(key.requirements(List.of("REQ_PROPOSED")).mapMatches(null,
                row("F", "MRP_CONSTRAINED", "A", "REQ_PROPOSED")));
        assertFalse(key.requirements(List.of("REQ_PROPOSED")).mapMatches(null,
                row("F", "MRP_CONSTRAINED", "A", "REQ_APPROVED")));
        assertFalse(key.requirements(List.of("REQ_PROPOSED")).mapMatches(null,
                row("F", "MRP_CONSTRAINED", "B", "REQ_PROPOSED")));
    }

    @Test
    public void eachKindReplacesOnlyItsOwnRequirements() {
        assertEquals(List.of("REQ_PROPOSED"), MrpPlanKey.replacedStatuses(false));
        assertEquals(List.of("REQ_SIMULATED"), MrpPlanKey.replacedStatuses(true));
    }

    @Test
    public void headersOfKindTellSimulationsFromRealRuns() {
        MrpPlanKey key = new MrpPlanKey("F", "MRP_CONSTRAINED", "A");
        Map<String, Object> simulation = row("F", "MRP_CONSTRAINED", "A", null);
        simulation.put("isSimulation", "Y");
        Map<String, Object> real = row("F", "MRP_CONSTRAINED", "A", null);
        Map<String, Object> realN = row("F", "MRP_CONSTRAINED", "A", null);
        realN.put("isSimulation", "N");
        assertTrue(key.headersOfKind(true).mapMatches(null, simulation));
        assertFalse(key.headersOfKind(true).mapMatches(null, real));
        assertTrue(key.headersOfKind(false).mapMatches(null, real));
        assertTrue(key.headersOfKind(false).mapMatches(null, realN));
        assertFalse(key.headersOfKind(false).mapMatches(null, simulation));
        Map<String, Object> otherRule = row("F", "MRP_CONSTRAINED", "B", null);
        otherRule.put("isSimulation", "Y");
        assertFalse(key.headersOfKind(true).mapMatches(null, otherRule));
    }

    /** Only an Unconstrained plan with no rule is the classic engine's; a checked plan always records a rule. */
    @Test
    public void onlyAnUnconstrainedPlanWithNoRuleIsClassic() {
        assertTrue(new MrpPlanKey("F", MrpServices.MODE_UNCONSTRAINED, null).isClassic());
        assertFalse(new MrpPlanKey("F", MrpServices.MODE_UNCONSTRAINED, "MRP_ENGINE_DEFAULT").isClassic());
        assertFalse(new MrpPlanKey("F", MrpServices.MODE_CONSTRAINED, null).isClassic());
    }
}
