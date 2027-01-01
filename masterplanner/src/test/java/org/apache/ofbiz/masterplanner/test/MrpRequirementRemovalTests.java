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
package org.apache.ofbiz.masterplanner.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.apache.ofbiz.testtools.JupiterTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Removes single requirements as the Requirements page does. Every row is the suite's own, under the MRPRM_ prefix. */
@JunitJupiterTest
public final class MrpRequirementRemovalTests implements JupiterTestHelper {

    private static final String PREFIX = "MRPRM_";
    private static final String MADE = PREFIX + "MADE";
    private static final String COMPONENT = PREFIX + "COMPONENT";
    private static final String ORDER = PREFIX + "ORDER";

    @BeforeEach
    @AfterEach
    void removeFixture() throws GenericEntityException {
        for (String entity : List.of("RequirementPeggingConstraint", "RequirementPegging", "OrderRequirementCommitment",
                "RequirementStatus", "RequirementRole", "Requirement")) {
            removeOwn(entity, "requirementId");
        }
        removeOwn("OrderItem", "orderId");
        removeOwn("OrderHeader", "orderId");
    }

    @Test
    void whatARunProposedIsRemovedWithItsPegging() throws Exception {
        proposed(MADE, null);
        proposed(COMPONENT, MADE);
        create("RequirementPeggingConstraint", "requirementId", MADE, "peggingSeqId", "00001", "constraintSeqId", "00001",
                "constraintReasonEnumId", "MRP_CNST_CALENDAR", "isPrimary", "Y");

        Map<String, Object> result = remove(MADE);
        assertTrue(ServiceUtil.isSuccess(result), () -> ServiceUtil.getErrorMessage(result));
        for (String entity : List.of("Requirement", "RequirementStatus", "RequirementPegging", "RequirementPeggingConstraint")) {
            assertEquals(0, count(entity, MADE), entity);
        }
        GenericValue peg = from("RequirementPegging").where("requirementId", COMPONENT).queryFirst();
        assertNull(peg.get("parentRequirementId"), "the requirement for its component stays, and names it no longer");
        assertTrue(ServiceUtil.isSuccess(remove(COMPONENT)));
        assertRefused(MADE, "no requirement");
    }

    @Test
    void whatWasOrderedStays() throws Exception {
        proposed(MADE, null);
        create("OrderHeader", "orderId", ORDER, "orderTypeId", "PURCHASE_ORDER");
        create("OrderItem", "orderId", ORDER, "orderItemSeqId", "00001");
        create("OrderRequirementCommitment", "orderId", ORDER, "orderItemSeqId", "00001", "requirementId", MADE);
        assertRefused(MADE, "order");

        assertEquals(1, count("Requirement", MADE));
        assertEquals(1, count("RequirementPegging", MADE), "its pegging stays with it");
    }

    private void proposed(String requirementId, String parentRequirementId) throws GenericEntityException {
        create("Requirement", "requirementId", requirementId, "requirementTypeId", "PRODUCT_REQUIREMENT", "statusId", "REQ_PROPOSED",
                "quantity", BigDecimal.TEN);
        create("RequirementStatus", "requirementId", requirementId, "statusId", "REQ_PROPOSED");
        create("RequirementPegging", "requirementId", requirementId, "peggingSeqId", "00001", "mrpEventTypeId", "SALES_ORDER_SHIP",
                "parentRequirementId", parentRequirementId);
    }

    private Map<String, Object> remove(String requirementId) throws Exception {
        return getDispatcher().runSync("removeMrpRequirement", UtilMisc.toMap("requirementId", requirementId,
                "userLogin", getUserLogin(), "locale", Locale.ENGLISH));
    }

    private void assertRefused(String requirementId, String reason) throws Exception {
        String message = ServiceUtil.getErrorMessage(remove(requirementId));
        assertTrue(message.contains(requirementId) && message.contains(reason), message);
        assertFalse(message.contains("Exception"), message);
    }

    private long count(String entity, String requirementId) throws GenericEntityException {
        return from(entity).where("requirementId", requirementId).queryCount();
    }

    private void create(String entity, Object... fields) throws GenericEntityException {
        getDelegator().create(entity, UtilMisc.toMap(fields));
    }

    private void removeOwn(String entity, String field) throws GenericEntityException {
        getDelegator().removeByCondition(entity, EntityCondition.makeCondition(field, EntityOperator.LIKE, PREFIX + "%"));
    }
}
