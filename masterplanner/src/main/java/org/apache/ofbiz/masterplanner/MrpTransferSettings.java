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

import java.sql.Timestamp;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;

/**
 * The three transfer settings, each read from the rule whose decision it is (design §5.11), and whether a source's
 * rule plans transfer requirements at all.
 *
 * <p>The destination's rule decides whether it proposes transfers and where the remainder no source can cover is
 * planned. The source's rule decides whether a transfer keeps the source's minimum stock, because the buffer is the
 * source's. A source in the same group run uses the rule it plans under in that run; a source outside the run uses
 * its own default rule ({@code Facility.defaultMrpRuleId}), else none. Settings are read as of the run's start.</p>
 */
public final class MrpTransferSettings {

    private static final String MODULE = MrpTransferSettings.class.getName();

    private final Delegator delegator;
    private final Timestamp asOf;
    private final Map<String, String> runMemberRuleIds;
    private final Map<String, String> ruleByFacility = new HashMap<>();
    private final Map<String, MrpDemandPriority> ladderByFacility = new HashMap<>();

    /**
     * Settings for one run, read as of its start.
     *
     * @param asOf the run's start, the moment every rule and setting is read as of
     * @param runMemberRuleIds the rule each member of the group run plans under, by facility, a null value for a member
     *        planning under none; null outside a group run
     */
    public MrpTransferSettings(Delegator delegator, Timestamp asOf, Map<String, String> runMemberRuleIds) {
        this.delegator = delegator;
        this.asOf = asOf;
        this.runMemberRuleIds = runMemberRuleIds == null ? Collections.emptyMap() : runMemberRuleIds;
    }

    /** Whether the destination proposes transfers at all. Absent, or no rule, means no (design §5.1). */
    public boolean generates(String destinationRuleId) {
        return UtilValidate.isNotEmpty(destinationRuleId) && MrpRuleInForce.flagIsSet(delegator, destinationRuleId,
                MrpRuleInForce.SETTING_GENERATE_TRANSFERS, false, asOf);
    }

    /**
     * Whether what no source can cover goes, whole, to a source on the list as a residual: the first that can make
     * it from its spare components, else the last. Absent means no.
     */
    public boolean residualToSource(String destinationRuleId) {
        return UtilValidate.isNotEmpty(destinationRuleId) && MrpRuleInForce.RESIDUAL_AT_SOURCE.equals(
                MrpRuleInForce.valueOf(delegator, destinationRuleId, MrpRuleInForce.SETTING_TRANSFER_RESIDUAL,
                        MrpRuleInForce.RESIDUAL_AT_DESTINATION, asOf));
    }

    /** Whether a transfer keeps the source's minimum stock, under the source's own rule. Absent means yes. */
    public boolean keepsMinimumStock(String sourceFacilityId) {
        String ruleId = ruleOf(sourceFacilityId);
        return UtilValidate.isEmpty(ruleId) || MrpRuleInForce.flagIsSet(delegator, ruleId,
                MrpRuleInForce.SETTING_TRANSFER_KEEPS_MINIMUM, true, asOf);
    }

    /** Whether a facility planned under this rule keeps its minimum stock when it serves transfers; absent: yes. */
    public boolean keepsMinimumStockUnder(String ruleId) {
        return UtilValidate.isEmpty(ruleId) || MrpRuleInForce.flagIsSet(delegator, ruleId,
                MrpRuleInForce.SETTING_TRANSFER_KEEPS_MINIMUM, true, asOf);
    }

    /**
     * The demand priority ladder of the rule a facility plans under in this run, read once per facility: the source
     * position ranks a source's demands by it, and the search asks it whether the source is a candidate at all.
     */
    public MrpDemandPriority ladderOf(String facilityId) {
        return ladderByFacility.computeIfAbsent(facilityId,
                facility -> MrpDemandPriority.forRule(delegator, ruleOf(facility), asOf));
    }

    /**
     * Whether the source plans transfer requirements under its own rule (decision 9, 2026-10-10). A rule whose ladder
     * does not name {@code TRANSFER_REQ_REQ} drops every transfer requirement on the facility when it is planned, so
     * asking it to supply one, as a transfer or as a residual, would raise a requirement nobody plans. A rule without
     * a ladder, and no rule, plan every type, so such a source is asked.
     */
    public boolean plansTransferRequirements(String sourceFacilityId) {
        return ladderOf(sourceFacilityId).plans(MrpConstrainedService.Demand.PRIORITY_TRANSFER_REQ);
    }

    /**
     * The rule a facility plans under in this run: a member's, as the run settled it; for a facility outside the run,
     * its own default rule. Null for none. A facility outside the run never takes a rule picked for the run, nor the
     * run's group default: it is not being planned under them.
     */
    public String ruleOf(String facilityId) {
        if (runMemberRuleIds.containsKey(facilityId)) {
            return runMemberRuleIds.get(facilityId);
        }
        if (!ruleByFacility.containsKey(facilityId)) {
            String ruleId = null;
            try {
                ruleId = MrpRuleInForce.defaultRuleOf(delegator, facilityId);
            } catch (GenericEntityException e) {
                Debug.logWarning("Constrained MRP: could not read the default rule of " + facilityId
                        + "; it is read as none: " + e.getMessage(), MODULE);
            }
            ruleByFacility.put(facilityId, ruleId);
        }
        return ruleByFacility.get(facilityId);
    }
}
