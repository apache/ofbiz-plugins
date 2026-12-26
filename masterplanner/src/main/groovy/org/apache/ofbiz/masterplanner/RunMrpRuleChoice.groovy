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

// The Rule field depends on two others - the facility and the mode - and OFBiz's dependent drop-down helper
// follows only one parent. So the form re-submits to this screen when either changes, and the choice is worked
// out here by the same methods the run is settled with.
facilityId = parameters.facilityId
mrpMode = facilityId ? MrpServices.resolveMode(delegator, facilityId, parameters.mrpMode) : parameters.mrpMode
// A run names a facility or a facility group, never both, so choosing one hides the other; the service refuses
// the pair too, for callers that never see this screen.
context.facilityChosen = facilityId as boolean
context.groupChosen = parameters.facilityGroupId as boolean
// Apply planning rules is offered only for an Unconstrained run - the mode picked, else the facility's default - as a
// Constrained run applies them anyway. Ticking it redraws the form: the rule appears and the years offset goes.
context.applyRulesOffered = mrpMode != MrpServices.MODE_CONSTRAINED
applyRules = context.applyRulesOffered && parameters.applyRules == 'Y'
context.applyRulesChecked = applyRules
// Default Years Offset is offered only where the engine reads it.
context.showYearsOffset = MrpServices.readsYearsOffset(mrpMode, applyRules)
// Rules are read only by a mode that takes them, so only there is a rule offered. The facility's default rule is
// preselected; the facility field clears the pick when it changes, so a new facility starts from its own default.
ruleOffered = facilityId && MrpRuleInForce.modeTakesRules(mrpMode, applyRules)
if (ruleOffered) {
    defaultRuleId = MrpRuleInForce.defaultRuleOf(delegator, facilityId)
    context.facilityHasNoDefaultRule = !defaultRuleId
    parameters.mrpRuleId = parameters.mrpRuleId ?: defaultRuleId
}
context.ruleOffered = ruleOffered
