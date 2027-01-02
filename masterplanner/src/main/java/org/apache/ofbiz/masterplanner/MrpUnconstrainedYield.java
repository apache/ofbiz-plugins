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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilGenerics;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.service.GenericServiceException;
import org.apache.ofbiz.service.LocalDispatcher;
import org.apache.ofbiz.service.ServiceUtil;

/**
 * The planned yields the Unconstrained run starts new supply with: a product's PROD_YIELD rows on its routing and
 * routing operations, read once per run, and the yield in effect on each order's need date picked from them
 * ({@link MrpYieldRows}, {@link MrpYield}). A row whose value is out of range is planned at 100% and reported once in
 * the run's errors.
 */
final class MrpUnconstrainedYield {

    private static final String MODULE = MrpUnconstrainedYield.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";

    private final Delegator delegator;
    private final LocalDispatcher dispatcher;
    private final GenericValue userLogin;
    private final Locale locale;
    private final Map<String, MrpYieldRows> rowsByProduct = new HashMap<>();
    private final Set<String> reported = new HashSet<>();

    MrpUnconstrainedYield(Delegator delegator, LocalDispatcher dispatcher, GenericValue userLogin, Locale locale) {
        this.delegator = delegator;
        this.dispatcher = dispatcher;
        this.userLogin = userLogin;
        this.locale = locale;
    }

    /**
     * The yield to start a new order of a product with.
     *
     * @param mrpId the run, for reporting a value out of range
     * @param productId the product made
     * @param neededBy when the order is needed, which dates the yield
     * @return the yield as a decimal, 1 when none applies
     */
    BigDecimal on(String mrpId, String productId, Timestamp neededBy) {
        MrpYieldRows rows = rowsByProduct.computeIfAbsent(productId, this::read);
        if (rows == null || rows.isEmpty()) {
            return BigDecimal.ONE;
        }
        MrpYieldRows.Applied applied = rows.on(neededBy);
        for (String invalid : applied.invalid()) {
            if (reported.add(invalid)) {
                MrpServices.logMrpError(mrpId, productId, UtilProperties.getMessage(RESOURCE,
                        "ManufacturingMrpYieldIgnored", UtilMisc.toMap("workEffortId", invalid), locale), delegator);
            }
        }
        return applied.combined();
    }

    /**
     * The share of a new order's starts expected to reach the operation that consumes a part.
     *
     * @param productId the product made
     * @param operationId the routing operation consuming the part, null when the BoM names none
     * @param neededBy when the order is needed, which dates the yields
     * @return the share reaching the operation, 1 when none is named or no operation yield applies
     */
    BigDecimal shareReaching(String productId, String operationId, Timestamp neededBy) {
        MrpYieldRows rows = operationId == null ? null : rowsByProduct.computeIfAbsent(productId, this::read);
        if (rows == null || rows.isEmpty()) {
            return BigDecimal.ONE;
        }
        return MrpYieldRows.shareReaching(rows.on(neededBy), rows.indexOf(operationId));
    }

    /** Reads a product's rows on the routing OFBiz chooses for it and that routing's operations; null on failure. */
    private MrpYieldRows read(String productId) {
        try {
            Map<String, Object> out = dispatcher.runSync("getProductRouting",
                    UtilMisc.<String, Object>toMap("productId", productId, "userLogin", userLogin));
            if (ServiceUtil.isError(out)) {
                return null;
            }
            GenericValue routing = (GenericValue) out.get("routing");
            List<String> operationIds = new ArrayList<>();
            List<GenericValue> assocs = UtilGenerics.cast(out.get("tasks"));
            if (assocs != null) {
                for (GenericValue assoc : assocs) {
                    operationIds.add(assoc.getString("workEffortIdTo"));
                }
            }
            return MrpYieldRows.read(delegator, productId, routing == null ? null : routing.getString("workEffortId"),
                    operationIds, true, true);
        } catch (GenericServiceException | GenericEntityException e) {
            Debug.logWarning("MRP: cannot read the planned yields of " + productId + ", planned at 100%: "
                    + e.getMessage(), MODULE);
            return null;
        }
    }
}
