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
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.entity.condition.EntityCondition
import org.apache.ofbiz.entity.condition.EntityOperator

// The scenarios on offer (Scenario Planning), either the runs of one Facility or the runs of one Facility Group, as the
// planner chooses. A Facility's scenarios are its current plans, proposed and simulated, i.e. the latest finished run
// of each Facility, mode and rule. An earlier run whose header stays because a requirement approved or rejected from it
// remains is a trace, not a plan to compare, and is read on the MRP Log. A Facility Group's scenarios are its group
// runs whose every member is still such a current plan. Each is listed by the name the planner gave the run, when there
// is one, then what it planned, its kind and start, and how many requirements it proposed.
// Labels are read here rather than from uiLabelMap, which the decorator only loads after this screen's actions run.
real = UtilProperties.getMessage('MasterPlannerUiLabels', 'ManufacturingMrpScenarioReal', locale)
simulated = UtilProperties.getMessage('MasterPlannerUiLabels', 'ManufacturingMrpSimulation', locale)
baselineMark = UtilProperties.getMessage('MasterPlannerUiLabels', 'ManufacturingMrpScenarioBaselineMark', locale)
allDemandTypes = UtilProperties.getMessage('MasterPlannerUiLabels', 'ManufacturingMrpScenarioAllDemandTypes', locale)
started = { run -> UtilDateTime.timeStampToString(run.startDatetime, 'yyyy-MM-dd HH:mm', timeZone, locale) }
kind = { run -> run.isSimulation == 'Y' ? simulated : real }
byGroup = parameters.compareBy == 'GROUP'
context.compareBy = byGroup ? 'GROUP' : 'FACILITY'
// Newest first within each Facility, mode and rule, so the first run of each kind met is the current one.
runs = from('MrpRun').select('mrpId', 'mrpName', 'facilityId', 'mrpModeEnumId', 'mrpRuleId', 'isSimulation',
        'startDatetime').where(EntityCondition.makeCondition('endDatetime', EntityOperator.NOT_EQUAL, null))
        .orderBy('facilityId', 'mrpModeEnumId', 'mrpRuleId', '-startDatetime').queryList()
        .unique(false) { run -> [run.facilityId, run.mrpModeEnumId, run.mrpRuleId, run.isSimulation == 'Y'] }
// How many requirements each run proposed, shown with the scenario: one that proposed none, e.g. a facility with
// nothing to plan, can only compare as empty lines, which the planner sees before picking it.
requirementCounts = [:].withDefault { 0 }
MrpIdBatches.of(runs*.mrpId).each { batch ->
    from('RequirementPegging').select('mrpId', 'requirementId').distinct()
            .where(EntityCondition.makeCondition('mrpId', EntityOperator.IN, batch)).queryList()
            .each { peg -> requirementCounts[peg.mrpId]++ }
}
requirementsOf = { mrpIds ->
    '(' + UtilProperties.getMessage('MasterPlannerUiLabels', 'ManufacturingMrpScenarioRequirementCount',
            [count: mrpIds.sum { requirementCounts[it] }], locale) + ')'
}
// Each scenario: what it is compared within (its Facility or Facility Group), its run of each Facility, and what names
// it on a row: its name, or else what tells it from the other scenarios of the same Facility or group.
if (byGroup) {
    currentIds = runs*.mrpId as Set
    scenarios = from('MrpRun').select('mrpId', 'mrpName', 'facilityId', 'facilityGroupId', 'mrpBatchId',
            'isSimulation', 'startDatetime').where(EntityCondition.makeCondition('mrpBatchId', EntityOperator.NOT_EQUAL,
            null)).orderBy('startDatetime').queryList().groupBy { it.mrpBatchId }
            .findAll { batchId, members -> members.every { it.mrpId in currentIds } }
            .collect { batchId, members ->
                GenericValue first = members[0]
                [scenarioId: batchId, within: first.facilityGroupId, start: first.startDatetime,
                 runsByFacility: members.collectEntries { [(it.facilityId): it.mrpId] },
                 name: first.mrpName ?: [kind(first), started(first)].join(' '),
                 description: [first.mrpName, first.facilityGroupId, kind(first), started(first), "[${batchId}]",
                               requirementsOf(members*.mrpId)].findAll { it }.join(' ')]
            }.sort { -it.start.time }
} else {
    scenarios = runs.collect { run ->
        [scenarioId: run.mrpId, within: run.facilityId, runsByFacility: [(run.facilityId): run.mrpId],
         name: run.mrpName ?: [run.mrpRuleId ?: '-', kind(run), started(run)].join(' '),
         description: [run.mrpName, run.facilityId, run.mrpModeEnumId, run.mrpRuleId ?: '-', kind(run), started(run),
                       "[${run.mrpId}]", requirementsOf([run.mrpId])].findAll { it }.join(' ')]
    }
}
context.scenarios = scenarios
// The scenarios to compare with the baseline: the others of its Facility or Facility Group, as plans are compared
// within one.
baseline = scenarios.find { it.scenarioId == parameters.baselineScenarioId }
context.comparableScenarios = scenarios.findAll { scenario ->
    baseline == null || (scenario.scenarioId != baseline.scenarioId && scenario.within == baseline.within)
}
// The scenarios compared with the baseline arrive as one value or, when several are picked, as a list.
compared = parameters.comparedScenarioIds
comparableIds = context.comparableScenarios*.scenarioId
comparedIds = (compared instanceof Collection ? compared : [compared]).findAll { it in comparableIds }
// The lists stay empty until a baseline and at least one other scenario are picked.
if (baseline && comparedIds) {
    compareRuns = [(baseline.scenarioId): baseline.runsByFacility]
    comparedIds.each { id -> compareRuns[id] = scenarios.find { it.scenarioId == id }.runsByFacility }
    comparison = MrpScenarioComparison.compare(delegator, baseline.scenarioId, compareRuns)
    context.comparison = comparison
    nameOf = { scenarioId -> scenarios.find { it.scenarioId == scenarioId }.name }
    scenarioOf = { row -> nameOf(row.scenarioId) + (row.isBaseline == 'Y' ? " ${baselineMark}" : '') }
    typeNames = from('MrpEventType').queryList().collectEntries { type ->
        [(type.mrpEventTypeId): type.eventTypeName ?: type.get('description', locale) ?: type.mrpEventTypeId]
    }
    context.productLines = comparison.products.collect { row -> row + [scenario: scenarioOf(row)] }
    // The demands are drawn by a template, so what it shows is put in words here.
    context.demandGroups = comparison.demands.collect { group ->
        group + [demandType: group.demandTypeId ? typeNames[group.demandTypeId] ?: group.demandTypeId : allDemandTypes,
                 summary: group.summary.collect { row -> row + [scenario: scenarioOf(row)] },
                 details: group.details.collect { row ->
                     row + [scenario: scenarioOf(row),
                            achievable: row.achievable ? UtilDateTime.timeStampToString(row.achievable,
                                    'yyyy-MM-dd HH:mm', timeZone, locale) : null,
                            unmetQuantity: row.unmetQuantity?.toPlainString()]
                 }]
    }
}
