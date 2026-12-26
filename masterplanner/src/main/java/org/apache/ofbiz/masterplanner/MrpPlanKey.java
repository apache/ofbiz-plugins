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

import java.util.Collection;
import java.util.List;

import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;

/**
 * The key a plan is replaced by (Scenario Planning): its Facility, its mode and the Planning Rule it was made under.
 *
 * <p>A Facility holds, per key, one proposed plan and one simulation side by side, and a run replaces only the plan of
 * its own key and kind, so plans of the same Facility made under other rules, or the other kind under the same rule,
 * stay to be compared. A run under no rule has the empty rule as its key. The classic Unconstrained engine reads no
 * rule, so its plans all have the empty rule; an Unconstrained run with Apply planning rules always records a rule, the
 * engine default included, so its plans never share a key with the classic plan.</p>
 *
 * @param facilityId the facility planned
 * @param mrpModeEnumId the mode, MRP_CONSTRAINED or MRP_UNCONSTRAINED
 * @param mrpRuleId the rule the run used, or null for none
 */
public record MrpPlanKey(String facilityId, String mrpModeEnumId, String mrpRuleId) {

    private static final List<String> PROPOSED = List.of("REQ_PROPOSED");
    private static final List<String> SIMULATED = List.of("REQ_SIMULATED");

    /**
     * The statuses of an earlier plan's requirements a run removes: those of its own kind still waiting for the
     * planner, i.e. simulated ones for a simulation and proposed ones for a real run, so neither kind replaces the
     * other. Approved, rejected and later requirements are the planner's decisions and are never removed.
     *
     * @param simulation whether the run is a simulation
     * @return the requirement statuses the run replaces
     */
    public static List<String> replacedStatuses(boolean simulation) {
        return simulation ? SIMULATED : PROPOSED;
    }

    /**
     * The run headers of this key of one kind: simulations, or real runs, whose flag is N or empty.
     *
     * @param simulation whether the headers wanted are simulations
     * @return a condition on {@code MrpRun}
     */
    public EntityCondition headersOfKind(boolean simulation) {
        EntityCondition kind = simulation ? EntityCondition.makeCondition("isSimulation", "Y")
                : EntityCondition.makeCondition(EntityCondition.makeCondition("isSimulation", null), EntityOperator.OR,
                        EntityCondition.makeCondition("isSimulation", "N"));
        return EntityCondition.makeCondition(headers(), EntityOperator.AND, kind);
    }

    /**
     * The key of the plan a run header belongs to.
     *
     * @param header an {@code MrpRun}
     * @return its facility, mode and rule
     */
    public static MrpPlanKey of(GenericValue header) {
        return new MrpPlanKey(header.getString("facilityId"), header.getString("mrpModeEnumId"),
                header.getString("mrpRuleId"));
    }

    /**
     * Whether this is the classic engine's plan: Unconstrained, under no rule. Every other plan - Constrained, or
     * Unconstrained with planning rules - is made and cleared by the Constrained engine.
     *
     * @return true for the classic plan's key
     */
    public boolean isClassic() {
        return !MrpServices.MODE_CONSTRAINED.equals(mrpModeEnumId) && UtilValidate.isEmpty(mrpRuleId);
    }

    /**
     * The run headers of this key; an empty rule matches only headers with no rule.
     *
     * @return a condition on {@code MrpRun}
     */
    public EntityCondition headers() {
        return EntityCondition.makeCondition(facilityAndMode(), EntityOperator.AND,
                EntityCondition.makeCondition("mrpRuleId", mrpRuleId));
    }

    /**
     * The requirements of this key in one of the given statuses.
     *
     * @param statusIds the requirement statuses wanted
     * @return a condition on {@code Requirement}
     */
    public EntityCondition requirements(Collection<String> statusIds) {
        return EntityCondition.makeCondition(headers(), EntityOperator.AND,
                EntityCondition.makeCondition("statusId", EntityOperator.IN, statusIds));
    }

    private EntityCondition facilityAndMode() {
        return EntityCondition.makeCondition(EntityCondition.makeCondition("facilityId", facilityId),
                EntityOperator.AND, EntityCondition.makeCondition("mrpModeEnumId", mrpModeEnumId));
    }
}
