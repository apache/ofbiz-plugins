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
<#-- The demands of compared scenarios, facility by facility: the totals of all demand types, then per type how many
     each scenario planned and how many of them are Late or Short. The type is named on its first scenario's row only,
     which is why this list is a template. -->
<#assign facilityId = "">
<#list demandGroups as group>
  <#if group.facilityId != facilityId>
    <#if facilityId?has_content></table></#if>
    <#assign facilityId = group.facilityId>
<h3>${uiLabelMap.ProductFacility}: ${facilityId}</h3>
<table class="basic-table hover-bar" cellspacing="0">
  <tr class="header-row-2">
    <td>${uiLabelMap.ManufacturingMrpScenarioDemandType}</td>
    <td>${uiLabelMap.ManufacturingMrpScenario}</td>
    <td>${uiLabelMap.ManufacturingMrpScenarioPlanned}</td>
    <td>${uiLabelMap.ManufacturingMrpIsLate}</td>
    <td>${uiLabelMap.ManufacturingMrpIsShort}</td>
    <td>${uiLabelMap.ManufacturingMrpScenarioLatePercent}</td>
    <td>${uiLabelMap.ManufacturingMrpScenarioShortPercent}</td>
  </tr>
  </#if>
  <#list group.summary as row>
  <tr<#if row?index % 2 == 1> class="alternate-row"</#if>>
    <td><#if row?is_first><#if group.demandTypeId?has_content>${group.demandType}<#else><b>${group.demandType}</b></#if></#if></td>
    <td>${row.scenario}</td>
    <td>${row.plannedCount}</td>
    <td>${row.lateCount}</td>
    <td>${row.shortCount}</td>
    <td><#if row.latePercent??>${row.latePercent}%</#if></td>
    <td><#if row.shortPercent??>${row.shortPercent}%</#if></td>
  </tr>
  </#list>
  <#if !group?has_next></table></#if>
</#list>
