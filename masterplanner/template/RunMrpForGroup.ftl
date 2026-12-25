<#--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
-->
<#-- The Run MRP form for a facility group: the group, the mode and the rule for the whole run re-draw it, so the
     members listed below are the ones the cycle will plan, each with the mode it will be planned in and its rule. A
     single form widget cannot draw one field per member, which is why this form is a template. -->
<form method="post" name="RunMrpForGroup" action="<@ofbizUrl>runMrp</@ofbizUrl>">
  <table class="basic-table" cellspacing="0">
    <tr>
      <td class="label">${uiLabelMap.ManufacturingMrpName}</td>
      <td><input type="text" name="mrpName" size="20" value="${parameters.mrpName!}"/></td>
    </tr>
    <tr>
      <td class="label">${uiLabelMap.ProductFacilityGroup}</td>
      <td>
        <#-- Clearing the group returns to the single-facility form. -->
        <select name="facilityGroupId" title="${uiLabelMap.ManufacturingMrpFacilityGroupPlansEveryMember}"
            onchange="document.RunMrpForGroup.action='<@ofbizUrl>RunMrp</@ofbizUrl>';document.RunMrpForGroup.submit()">
          <option value=""></option>
          <#list facilityGroups as facilityGroup>
            <option value="${facilityGroup.facilityGroupId}"<#if facilityGroup.facilityGroupId == parameters.facilityGroupId!> selected="selected"</#if>>${facilityGroup.facilityGroupName!} [${facilityGroup.facilityGroupId}]</option>
          </#list>
        </select>
      </td>
    </tr>
    <tr>
      <td class="label">${uiLabelMap.ManufacturingMrpMode}</td>
      <td>
        <select name="mrpMode"
            onchange="document.RunMrpForGroup.action='<@ofbizUrl>RunMrp</@ofbizUrl>';document.RunMrpForGroup.submit()">
          <option value="">${uiLabelMap.ManufacturingMrpModeEachFacilityDefault}</option>
          <#list mrpModes as mrpMode>
            <option value="${mrpMode.enumId}"<#if mrpMode.enumId == parameters.mrpMode!> selected="selected"</#if>>${mrpMode.get("description", locale)!mrpMode.enumId}</option>
          </#list>
        </select>
      </td>
    </tr>
    <#-- Only when a member will be planned Unconstrained: plan those members through the planning rules, with
         capacity off. Ticking it redraws the form, which then offers the rules for them. -->
    <#if groupApplyRulesOffered>
    <tr>
      <td class="label">${uiLabelMap.ManufacturingMrpApplyRules}</td>
      <td><input type="checkbox" name="applyRules" value="Y"<#if (parameters.applyRules!"") == "Y"> checked="checked"</#if>
          title="${uiLabelMap.ManufacturingMrpApplyRulesTooltip}"
          onclick="document.RunMrpForGroup.action='<@ofbizUrl>RunMrp</@ofbizUrl>';document.RunMrpForGroup.submit()"/></td>
    </tr>
    </#if>
    <#-- A rule for the whole run, offered only when a member will be planned in a mode that reads rules. -->
    <#if groupRulesOffered>
    <tr>
      <td class="label">${uiLabelMap.ManufacturingMrpRule}</td>
      <td>
        <select name="groupMrpRuleId" title="${uiLabelMap.ManufacturingMrpGroupRuleHelp}"
            onchange="document.RunMrpForGroup.action='<@ofbizUrl>RunMrp</@ofbizUrl>';document.RunMrpForGroup.submit()">
          <option value="">${uiLabelMap.ManufacturingMrpRuleEachMemberDefault}</option>
          <#list mrpRules as rule>
            <option value="${rule.mrpRuleId}"<#if rule.mrpRuleId == parameters.groupMrpRuleId!> selected="selected"</#if>>${rule.ruleName!} [${rule.mrpRuleId}]</option>
          </#list>
        </select>
        <span class="tooltip">${uiLabelMap.ManufacturingMrpGroupRuleHelp}</span>
      </td>
    </tr>
    </#if>
    <#-- Only the classic engine reads the offset, so it is offered only when a member will be planned by it. -->
    <#if showGroupYearsOffset>
    <tr>
      <td class="label">${uiLabelMap.FormFieldTitle_defaultYearsOffset}</td>
      <td><input type="text" name="defaultYearsOffset" size="5" value="${parameters.defaultYearsOffset!"1"}"/></td>
    </tr>
    </#if>
    <#-- A simulation (Scenario Planning): every member's requirements are Simulated, beside its proposed plan, as one
         tick covers the whole group run. -->
    <tr>
      <td class="label">${uiLabelMap.ManufacturingMrpSimulation}</td>
      <td><input type="checkbox" name="isSimulation" value="Y"<#if (parameters.isSimulation!"") == "Y"> checked="checked"</#if>
          title="${uiLabelMap.ManufacturingMrpSimulationTooltip}"/></td>
    </tr>
    <tr>
      <td class="label">${uiLabelMap.ManufacturingMrpPlanningHorizonDays}</td>
      <td><input type="text" name="planningHorizonDays" size="5" value="${parameters.planningHorizonDays!}"
          title="${uiLabelMap.ManufacturingMrpPlanningHorizonDaysTooltip}"/></td>
    </tr>
  </table>
  <p>${uiLabelMap.ManufacturingMrpMemberRuleHelp}</p>
  <table class="basic-table hover-bar" cellspacing="0">
    <tr class="header-row">
      <td>${uiLabelMap.ProductFacility}</td>
      <td>${uiLabelMap.ManufacturingMrpMode}</td>
      <td>${uiLabelMap.ManufacturingMrpRule}</td>
    </tr>
    <#list memberRows as row>
    <tr<#if row?item_parity == "even"> class="alternate-row"</#if>>
      <td>${(row.facility.facilityName)!} [${row.facilityId}]</td>
      <td>${(row.mode.get("description", locale))!uiLabelMap.ManufacturingMrpModeUnconstrainedByDefault}</td>
      <td>
        <#if row.takesRules>
          <#-- Nothing is picked unless the planner picks: a pick here would outrank the rule for the whole run. The
               empty choice names the rule the member plans under without one. -->
          <select name="memberRule_${row.facilityId}">
            <option value="">${uiLabelMap.ManufacturingMrpRuleNotPicked}: <#if row.unpicked??>${row.unpicked.ruleName!} [${row.unpicked.mrpRuleId}]<#else>${uiLabelMap.CommonNone}</#if></option>
            <#list mrpRules as rule>
              <option value="${rule.mrpRuleId}"<#if rule.mrpRuleId == row.chosen!> selected="selected"</#if>>${rule.ruleName!} [${rule.mrpRuleId}]</option>
            </#list>
          </select>
        <#else>
          ${uiLabelMap.ManufacturingMrpRuleNotRead}
        </#if>
      </td>
    </tr>
    </#list>
  </table>
  <input type="submit" class="smallSubmit" value="${uiLabelMap.CommonSubmit}"/>
</form>
