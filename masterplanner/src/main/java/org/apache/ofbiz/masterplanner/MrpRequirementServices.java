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
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.LocalDispatcher;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * The requirements an MRP run proposes, written by the plugin itself rather than by stock {@code createRequirement}.
 *
 * <p>Stock {@code createRequirement} writes the requirement's first {@code RequirementStatus} from a commit ECA,
 * asynchronously, after the requirement's transaction. A regenerative run that starts before that status lands clears
 * the requirement's statuses, then the status arrives, and deleting the requirement fails on {@code REQ_STTS_REQ},
 * which takes the whole run's transaction down. Writing the status in line, in the caller's transaction, removes the
 * window. What the other stock ECAs of {@code createRequirement} do for a requirement MRP proposes is done here in
 * line as well: a purchase requirement is assigned to its supplier. The customer request ECA never applies to MRP, and
 * the Manufacturing one only to an approved internal requirement, which MRP never proposes.</p>
 */
public final class MrpRequirementServices {

    private static final String MODULE = MrpRequirementServices.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";

    private MrpRequirementServices() {
    }

    /**
     * Creates a requirement proposed by an MRP run, with its first status, in the caller's transaction.
     *
     * <p>Takes every non-key {@code Requirement} field, as stock {@code createRequirement} does, and stamps the
     * creation and last modification as that service does. A {@code PRODUCT_REQUIREMENT} with a product is assigned
     * to its supplier by stock {@code autoAssignRequirementToSupplier}.</p>
     *
     * @param dctx the dispatch context
     * @param context the requirement's fields and the user login
     * @return the new requirementId, or an error saying why the requirement could not be created
     */
    public static Map<String, Object> createMrpRequirement(DispatchContext dctx, Map<String, ? extends Object> context) {
        Delegator delegator = dctx.getDelegator();
        LocalDispatcher dispatcher = dctx.getDispatcher();
        GenericValue userLogin = (GenericValue) context.get("userLogin");
        Locale locale = (Locale) context.get("locale");
        String userLoginId = userLogin != null ? userLogin.getString("userLoginId") : null;
        Timestamp now = UtilDateTime.nowTimestamp();

        GenericValue requirement = delegator.makeValue("Requirement");
        requirement.setNonPKFields(context);
        String requirementId = delegator.getNextSeqId("Requirement");
        requirement.set("requirementId", requirementId);
        String statusId = (String) context.get("statusId");
        if (UtilValidate.isEmpty(statusId)) {
            requirement.set("statusId", "REQ_CREATED");
        }
        requirement.set("createdDate", now);
        requirement.set("lastModifiedDate", now);
        requirement.set("createdByUserLogin", userLoginId);
        requirement.set("lastModifiedByUserLogin", userLoginId);
        try {
            requirement.create();
            // As stock writes it, only for a status the caller named; a facility-group run's draft gets the row it
            // will have once the run publishes it (MrpDraftPlan.historyStatus).
            if (UtilValidate.isNotEmpty(statusId)) {
                delegator.create("RequirementStatus", UtilMisc.toMap("requirementId", requirementId,
                        "statusId", MrpDraftPlan.historyStatus(statusId, "Y".equals(context.get("isSimulation"))),
                        "statusDate", now,
                        "changeByUserLoginId", userLoginId));
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not create the requirement for product " + context.get("productId"), MODULE);
            return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRequirementNotCreated",
                    UtilMisc.toMap("productId", context.get("productId"), "errorString", e.getMessage()), locale));
        }
        if ("PRODUCT_REQUIREMENT".equals(requirement.getString("requirementTypeId"))
                && UtilValidate.isNotEmpty(requirement.getString("productId"))) {
            try {
                Map<String, Object> assigned = dispatcher.runSync("autoAssignRequirementToSupplier",
                        UtilMisc.toMap("requirementId", requirementId, "userLogin", userLogin));
                if (ServiceUtil.isError(assigned)) {
                    return ServiceUtil.returnError(ServiceUtil.getErrorMessage(assigned));
                }
            } catch (GenericServiceException e) {
                Debug.logError(e, "Could not assign requirement " + requirementId + " to its supplier", MODULE);
                return ServiceUtil.returnError(UtilProperties.getMessage(RESOURCE, "ManufacturingMrpRequirementNotCreated",
                        UtilMisc.toMap("productId", context.get("productId"), "errorString", e.getMessage()), locale));
            }
        }
        Map<String, Object> result = ServiceUtil.returnSuccess();
        result.put("requirementId", requirementId);
        return result;
    }

    /**
     * Service {@code removeMrpRequirement}: remove one requirement, with its pegging.
     *
     * <p>Stock {@code deleteRequirementAndRelated} does not know these rows, whose keys then refuse the removal of
     * whatever a run proposed. A requirement that an order was placed for is history of the order, and stays.</p>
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
            MrpConstrainedService.removePegging(delegator, List.of(requirement));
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

    /**
     * The {@code system} user, who creates the requirements of an MRP run: the run itself is already permitted, so
     * the run's user needs no Order Manager permission for the requirements it proposes.
     *
     * @param delegator the delegator
     * @return the system user login, or null when it cannot be read
     */
    public static GenericValue systemUserLogin(Delegator delegator) {
        try {
            return EntityQuery.use(delegator).from("UserLogin").where("userLoginId", "system").cache().queryOne();
        } catch (GenericEntityException e) {
            Debug.logError(e, "Could not read the system user login", MODULE);
            return null;
        }
    }
}
