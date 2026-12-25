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

// The review of a group run: one row per member, in the order the cycle will plan them, each with the mode it will be
// planned in and - where that mode reads rules - the rule it plans under when nothing is picked for it, worked out by
// the same method the run settles with, the rule picked for the whole run included. The form re-submits here when the
// group, the mode or the rule for the whole run changes.
facilityGroupId = parameters.facilityGroupId
if (facilityGroupId) {
    showYearsOffset = false
    rulesOffered = false
    // Apply planning rules is offered when a member will be planned Unconstrained, and reaches only those members.
    applyRulesOffered = false
    now = UtilDateTime.nowTimestamp()
    memberRows = MrpFacilityGroupRun.membersOf(delegator, facilityGroupId, now).collect { facilityId ->
        mode = MrpServices.resolveMode(delegator, facilityId, parameters.mrpMode)
        unconstrained = mode != MrpServices.MODE_CONSTRAINED
        applyRulesOffered = applyRulesOffered || unconstrained
        applies = unconstrained && parameters.applyRules == 'Y'
        showYearsOffset = showYearsOffset || MrpServices.readsYearsOffset(mode, applies)
        row = [facilityId: facilityId,
               facility: from('Facility').where('facilityId', facilityId).cache(true).queryOne(),
               mode: mode ? from('Enumeration').where('enumId', mode).cache(true).queryOne() : null,
               takesRules: MrpRuleInForce.modeTakesRules(mode, applies), unpicked: null, chosen: null]
        if (row.takesRules) {
            rulesOffered = true
            // A rule picked for the whole run that does not exist settles to nothing; the run refuses it.
            settled = MrpRuleInForce.settle(delegator, mode, applies, facilityId, facilityGroupId, null,
                    parameters.groupMrpRuleId)
            unpickedRuleId = settled?.mrpRuleId
            row.unpicked = unpickedRuleId ? from('MrpRule').where('mrpRuleId', unpickedRuleId).queryOne() : null
            row.chosen = parameters['memberRule_' + facilityId] ?: null
        }
        return row
    }
    context.memberRows = memberRows
    context.showGroupYearsOffset = showYearsOffset
    context.groupRulesOffered = rulesOffered
    context.groupApplyRulesOffered = applyRulesOffered
    context.mrpRules = from('MrpRule').orderBy('ruleName').queryList()
    context.mrpModes = from('Enumeration').where('enumTypeId', 'MRP_MODE').orderBy('sequenceId').cache(true).queryList()
    context.facilityGroups = from('FacilityGroup').orderBy('facilityGroupName').cache(true).queryList()
}
