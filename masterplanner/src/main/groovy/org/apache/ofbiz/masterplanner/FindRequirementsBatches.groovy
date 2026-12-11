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
*/
package org.apache.ofbiz.masterplanner

import org.apache.ofbiz.base.util.UtilDateTime
import org.apache.ofbiz.base.util.UtilProperties

// The runs a planner can find requirements of, newest first (OFBIZ-13918): each run, e.g. one simulation, and each
// Facility Group run once, by its batch, as every member of a group run writes its own header under the run's batch,
// so the batch names the whole run, e.g. a whole group simulation. Both lists are built here, so a run's start reads
// in the user's time zone in both. Labels are read here, as uiLabelMap is loaded by the decorator after this screen's
// actions run.
real = UtilProperties.getMessage('MasterPlannerUiLabels', 'ManufacturingMrpScenarioReal', locale)
simulated = UtilProperties.getMessage('MasterPlannerUiLabels', 'ManufacturingMrpSimulation', locale)
started = { run -> UtilDateTime.timeStampToString(run.startDatetime, 'yyyy-MM-dd HH:mm', timeZone, locale) }
kind = { run -> run.isSimulation == 'Y' ? simulated : real }
runs = from('MrpRun').select('mrpId', 'mrpName', 'facilityId', 'facilityGroupId', 'mrpBatchId', 'mrpModeEnumId',
        'mrpRuleId', 'isSimulation', 'startDatetime').orderBy('-startDatetime').queryList()
context.mrpRuns = runs.collect { run ->
    [mrpId: run.mrpId,
     description: [run.mrpName, run.facilityId, run.mrpModeEnumId, run.mrpRuleId ?: '-', kind(run), started(run),
                   "[${run.mrpId}]"].findAll { it }.join(' ')]
}
context.mrpBatches = runs.findAll { it.mrpBatchId }.unique(false) { it.mrpBatchId }.collect { run ->
    [mrpBatchId: run.mrpBatchId,
     description: [run.mrpName, run.facilityGroupId, kind(run), started(run), "[${run.mrpBatchId}]"]
             .findAll { it }.join(' ')]
}
