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

package org.apache.ofbiz.masterplanner;

import java.util.Locale;
import java.util.Map;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * The services of Master Planner on the requirements an MRP run proposed.
 */
public final class MrpRequirementServices {

    private static final String MODULE = MrpRequirementServices.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";

    private MrpRequirementServices() {
    }

    /**
     * Service {@code removeMrpRequirement}: remove one requirement from the Requirements list.
     *
     * <p>A requirement that an order was placed for is history of the order, and stays. Stock
     * {@code deleteRequirementAndRelated}, which does the removal, removes any requirement it is given.</p>
     *
     * @param dctx the dispatch context
     * @param context the requirementId and the user login
     * @return success, or an error saying why the requirement stays
     */
    public static Map<String, Object> removeMrpRequirement(DispatchContext dctx, Map<String, ? extends Object> context) {
        Delegator delegator = dctx.getDelegator();
        Locale locale = (Locale) context.get("locale");
        String requirementId = (String) context.get("requirementId");
        Map<String, Object> named = UtilMisc.toMap("requirementId", requirementId);
        try {
            GenericValue requirement = EntityQuery.use(delegator).from("Requirement").where(named).queryOne();
            if (requirement == null) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRequirementNotFound", named, locale));
            }
            if (EntityQuery.use(delegator).from("OrderRequirementCommitment").where(named).queryCount() > 0) {
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRequirementHasOrder", named, locale));
            }
            Map<String, Object> removed = dctx.getDispatcher().runSync("deleteRequirementAndRelated", UtilMisc.toMap(
                    "requirementId", requirementId, "userLogin", context.get("userLogin"), "locale", locale));
            if (ServiceUtil.isError(removed)) {
                return ServiceUtil.returnError(ServiceUtil.getErrorMessage(removed));
            }
        } catch (GenericEntityException | GenericServiceException e) {
            Debug.logError(e, "Could not remove requirement " + requirementId, MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRequirementNotRemoved",
                    UtilMisc.toMap("requirementId", requirementId, "errorString", e.getMessage()), locale));
        }
        return ServiceUtil.returnSuccess(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRequirementRemoved", named, locale));
    }
}
