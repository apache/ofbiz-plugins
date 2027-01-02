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

import org.junit.jupiter.api.Test;

/**
 * The status a run writes its requirements in, and the status row they get, for a real run and a simulation
 * (Scenario Planning).
 */
public class MrpDraftPlanStatusTests {

    @Test
    public void aRunOfOneFacilityProposesOrSimulates() {
        assertEquals("REQ_PROPOSED", MrpDraftPlan.proposalStatus(null, false));
        assertEquals("REQ_SIMULATED", MrpDraftPlan.proposalStatus(null, true));
    }

    @Test
    public void aGroupRunWritesDraftsEitherWay() {
        assertEquals("REQ_DRAFT", MrpDraftPlan.proposalStatus("NET", false));
        assertEquals("REQ_DRAFT", MrpDraftPlan.proposalStatus("NET", true));
    }

    @Test
    public void aDraftsStatusRowIsTheStatusItIsPublishedIn() {
        assertEquals("REQ_PROPOSED", MrpDraftPlan.historyStatus("REQ_DRAFT", false));
        assertEquals("REQ_SIMULATED", MrpDraftPlan.historyStatus("REQ_DRAFT", true));
        assertEquals("REQ_SIMULATED", MrpDraftPlan.historyStatus("REQ_SIMULATED", true));
        assertEquals("REQ_PROPOSED", MrpDraftPlan.historyStatus("REQ_PROPOSED", false));
    }

    @Test
    public void aFinishedRunStandsProposedOrSimulated() {
        assertEquals("REQ_PROPOSED", MrpDraftPlan.publishedStatus(false));
        assertEquals("REQ_SIMULATED", MrpDraftPlan.publishedStatus(true));
    }
}
