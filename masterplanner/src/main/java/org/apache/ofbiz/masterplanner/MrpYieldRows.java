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
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.entity.util.EntityUtil;
import org.apache.ofbiz.product.product.ProductWorker;

/**
 * Reads the planned yields recorded as {@code WorkEffortGoodStandard} rows of type {@code PROD_YIELD}: a row links a
 * work effort to a product, and its {@code estimatedQuantity} is the good units of that product expected per unit
 * started there, a decimal more than 0 and at most 1 (0.98 for 98%). The work effort is a routing (its overall yield
 * for the product), a routing operation, or the header or a task of a Production Run, which carry copies made when
 * the run was created. Rows are dated, so a yield may change over time.
 *
 * <p>A product's rows on a routing and its operations are read once, for every date, and the yields in effect on a
 * date are picked from them in memory. A variant with no rows of its own uses its virtual product's rows, so a
 * product family is entered once. {@link MrpYield} holds the rules applied to what is read here.</p>
 */
public final class MrpYieldRows {

    /** The type of the rows. */
    public static final String PROD_YIELD = "PROD_YIELD";
    /** The unit types a product may be made in fractions of; a product in any other unit, or none, is counted whole. */
    private static final Set<String> FRACTIONAL_UNIT_TYPES = Set.of("WEIGHT_MEASURE", "VOLUME_LIQ_MEASURE",
            "VOLUME_DRY_MEASURE", "LENGTH_MEASURE", "AREA_MEASURE");

    private final String headId;
    private final List<String> stepIds;
    private final List<GenericValue> rows;

    private MrpYieldRows(String headId, List<String> stepIds, List<GenericValue> rows) {
        this.headId = headId;
        this.stepIds = stepIds;
        this.rows = rows;
    }

    /**
     * The yields that apply on one date.
     *
     * @param overall the yield on the routing or run header, or null when none
     * @param operations the yield on each operation or run task, in routing order, null where none
     * @param invalid the rows in effect whose value is out of range, as "workEffortId / productId", ignored
     */
    public record Applied(BigDecimal overall, List<BigDecimal> operations, List<String> invalid) {

        /** No yield anywhere: 100%. */
        public static final Applied NONE = new Applied(null, List.of(), List.of());

        /** @return the yield of the whole routing, {@link MrpYield#combined} */
        public BigDecimal combined() {
            return MrpYield.combined(overall, operations);
        }

        /** @return the share of the units started reaching each operation, {@link MrpYield#arrivals} */
        public List<BigDecimal> arrivals() {
            return MrpYield.arrivals(overall, operations);
        }
    }

    /**
     * The position of an operation or run task among the steps these rows were read for.
     *
     * @param stepId the operation or run task
     * @return its position in routing order, -1 when it is not one of them
     */
    public int indexOf(String stepId) {
        return stepId == null ? -1 : stepIds.indexOf(stepId);
    }

    /**
     * The share of the units started reaching a step, {@link Applied#arrivals}: 1 for a step not found or when no
     * operation yield applies.
     *
     * @param applied the yields that apply
     * @param index the step's position, {@link #indexOf}
     * @return the share reaching it
     */
    public static BigDecimal shareReaching(Applied applied, int index) {
        List<BigDecimal> arrivals = applied.arrivals();
        return index < 0 || index >= arrivals.size() ? BigDecimal.ONE : arrivals.get(index);
    }

    /**
     * Reads a product's rows on a routing and its operations, or on a run header and its tasks.
     *
     * @param delegator the delegator
     * @param productId the product made
     * @param headId the routing or run header, or null when unknown
     * @param stepIds the operations or run tasks, in routing order
     * @param variantFallback whether a variant without rows of its own reads its virtual product's
     * @param useCache whether to read through the entity cache: true for routings, which rarely change
     * @return the rows read, for every date
     * @throws GenericEntityException when the rows cannot be read
     */
    public static MrpYieldRows read(Delegator delegator, String productId, String headId, List<String> stepIds,
            boolean variantFallback, boolean useCache) throws GenericEntityException {
        List<String> workEffortIds = new ArrayList<>(stepIds);
        if (UtilValidate.isNotEmpty(headId)) {
            workEffortIds.add(headId);
        }
        if (UtilValidate.isEmpty(productId) || workEffortIds.isEmpty()) {
            return new MrpYieldRows(headId, stepIds, List.of());
        }
        List<GenericValue> rows = query(delegator, productId, workEffortIds, useCache);
        if (rows.isEmpty() && variantFallback) {
            GenericValue virtual = ProductWorker.getParentProduct(productId, delegator);
            if (virtual != null) {
                rows = query(delegator, virtual.getString("productId"), workEffortIds, useCache);
            }
        }
        return new MrpYieldRows(headId, List.copyOf(stepIds), rows);
    }

    private static List<GenericValue> query(Delegator delegator, String productId, List<String> workEffortIds,
            boolean useCache) throws GenericEntityException {
        return EntityQuery.use(delegator).from("WorkEffortGoodStandard")
                .where(EntityCondition.makeCondition("workEffortGoodStdTypeId", PROD_YIELD),
                        EntityCondition.makeCondition("productId", productId),
                        EntityCondition.makeCondition("workEffortId", EntityOperator.IN, workEffortIds))
                .orderBy("-fromDate").cache(useCache).queryList();
    }

    /**
     * An open Production Run's expected output and the units still to pass each of its tasks: what its tasks declared
     * (good and rejected units, {@link MrpRunProgress}) with the PROD_YIELD rows copied onto the run for its product.
     * A run with no rows gives the expected output and units of {@link MrpRunProgress}.
     *
     * @param delegator the delegator
     * @param header the run header, or a view row carrying its workEffortId, quantityToProduce and quantityProduced
     * @param productId the product the run delivers
     * @param tasks the run's PROD_ORDER_TASK work efforts in routing order
     * @return the run's expected output and the units still to pass each task, in the order given
     * @throws GenericEntityException when the rows cannot be read
     */
    public static MrpYield.OpenRun openRun(Delegator delegator, GenericValue header, String productId,
            List<GenericValue> tasks) throws GenericEntityException {
        List<String> taskIds = new ArrayList<>(tasks.size());
        for (GenericValue task : tasks) {
            taskIds.add(task.getString("workEffortId"));
        }
        Applied applied = read(delegator, productId, header.getString("workEffortId"), taskIds, false, false)
                .on(UtilDateTime.nowTimestamp());
        List<MrpYield.Progress> progress = new ArrayList<>(tasks.size());
        for (int i = 0; i < tasks.size(); i++) {
            GenericValue task = tasks.get(i);
            progress.add(new MrpYield.Progress(task.getBigDecimal("quantityProduced"),
                    task.getBigDecimal("quantityRejected"), applied.operations().isEmpty() ? null
                    : applied.operations().get(i)));
        }
        MrpYield.OpenRun run = MrpYield.openRun(header.getBigDecimal("quantityToProduce"),
                header.getBigDecimal("quantityProduced"), applied.overall(), progress);
        boolean planned = applied.overall() != null || applied.operations().stream().anyMatch(v -> v != null);
        if (planned && countedInWholeUnits(delegator, productId)) {
            // Planned losses leave a fraction of a unit no run can deliver.
            return new MrpYield.OpenRun(MrpYield.wholeUnits(run.expectedOutput()), run.stillToPass());
        }
        return run;
    }

    /**
     * Whether a product is counted in whole units, so its good output is rounded down: every product except one whose
     * quantity unit measures weight, volume, length or area, which may be made in fractions of its unit. A product
     * with no unit, as most made products, or in "each" (OTH_ea) or any other unit, is counted whole.
     *
     * @param delegator the delegator
     * @param productId the product
     * @return true when its good output is rounded down to whole units
     * @throws GenericEntityException when the product or its unit cannot be read
     */
    public static boolean countedInWholeUnits(Delegator delegator, String productId) throws GenericEntityException {
        GenericValue product = EntityQuery.use(delegator).from("Product").where("productId", productId).cache()
                .queryOne();
        return product == null || countedInWholeUnits(product);
    }

    /**
     * As {@link #countedInWholeUnits(Delegator, String)}, for a product already read.
     *
     * @param product the product
     * @return true when its good output is rounded down to whole units
     * @throws GenericEntityException when the product's unit cannot be read
     */
    public static boolean countedInWholeUnits(GenericValue product) throws GenericEntityException {
        String unitId = product.getString("quantityUomId");
        if (UtilValidate.isEmpty(unitId)) {
            return true;
        }
        GenericValue unit = EntityQuery.use(product.getDelegator()).from("Uom").where("uomId", unitId).cache()
                .queryOne();
        return unit == null || !FRACTIONAL_UNIT_TYPES.contains(unit.getString("uomTypeId"));
    }

    /**
     * As {@link #openRun(Delegator, GenericValue, String, List)}, reading the run's tasks in routing order.
     *
     * @param delegator the delegator
     * @param header the run header, or a view row carrying its workEffortId, quantityToProduce and quantityProduced
     * @param productId the product the run delivers
     * @return the run's expected output and the units still to pass each task
     * @throws GenericEntityException when the run's tasks or rows cannot be read
     */
    public static MrpYield.OpenRun openRun(Delegator delegator, GenericValue header, String productId)
            throws GenericEntityException {
        return openRun(delegator, header, productId, EntityQuery.use(delegator).from("WorkEffort")
                .where("workEffortParentId", header.getString("workEffortId"), "workEffortTypeId", "PROD_ORDER_TASK")
                .orderBy("priority").queryList());
    }

    /** @return whether no row was read at all */
    public boolean isEmpty() {
        return rows.isEmpty();
    }

    /**
     * The yields in effect on a date. Where a work effort has several rows in effect, the latest to start is used.
     *
     * @param asOf the date
     * @return the yields, with any out of range listed and left out
     */
    public Applied on(Timestamp asOf) {
        if (rows.isEmpty()) {
            return Applied.NONE;
        }
        List<GenericValue> inEffect = EntityUtil.filterByDate(rows, asOf);
        List<String> invalid = new ArrayList<>();
        BigDecimal overall = valueOf(inEffect, headId, invalid);
        List<BigDecimal> operations = new ArrayList<>(stepIds.size());
        for (String stepId : stepIds) {
            operations.add(valueOf(inEffect, stepId, invalid));
        }
        return new Applied(overall, Collections.unmodifiableList(operations), List.copyOf(invalid));
    }

    private static BigDecimal valueOf(List<GenericValue> inEffect, String workEffortId, List<String> invalid) {
        if (workEffortId == null) {
            return null;
        }
        for (GenericValue row : inEffect) {
            if (!workEffortId.equals(row.getString("workEffortId"))) {
                continue;
            }
            BigDecimal value = valueOf(row);
            if (value != null && !MrpYield.isValid(value)) {
                invalid.add(workEffortId + " / " + row.getString("productId"));
                return null;
            }
            return value;
        }
        return null;
    }

    /**
     * The yield on one row. {@code estimatedQuantity} is a double, and {@code getBigDecimal} would turn 0.98 into
     * 0.97999..., starting 101 units for 98 good; {@link BigDecimal#valueOf(double)} keeps the value as typed.
     *
     * @param row a PROD_YIELD row
     * @return its yield, or null when empty
     */
    public static BigDecimal valueOf(GenericValue row) {
        Double value = row.getDouble("estimatedQuantity");
        return value == null ? null : BigDecimal.valueOf(value);
    }
}
