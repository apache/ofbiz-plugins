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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;

/**
 * The resources a routing task may use: its own machine (WorkEffort.fixedAssetId, the primary), the primary's ranked
 * alternates, and the resources each of them needs at the same time (its simultaneous resources), all read from
 * {@code WorkEffortFixedAssetAssoc}.
 *
 * <p>Pure apart from {@link #optionsOf}: the Constrained run asks it for a task's options in the order to try them,
 * and for the option to keep when none of them makes the date.</p>
 */
public final class MrpTaskResources {

    /** A resource that may replace the one its row hangs off. */
    public static final String ALTERNATE = "FA_ASSOC_ALTERNATE";
    /** A resource needed together with the one its row hangs off, for the whole of its work. */
    public static final String SIMULTANEOUS = "FA_ASSOC_SIMULT";
    private static final String MODULE = MrpTaskResources.class.getName();

    private MrpTaskResources() {
    }

    /** One {@code WorkEffortFixedAssetAssoc} row in force; the times are null where the row leaves them empty. */
    public record Row(String fixedAssetId, String fixedAssetIdTo, String typeId, Long sequenceNum, Long setupMillis,
            Long perUnitMillis) {
    }

    /** A resource held beside the machine for the whole of its work, and the resources that may replace it. */
    public record Companion(String fixedAssetId, List<String> alternates) {
        /** @return the companion itself first, then its alternates, best first */
        public List<String> inRankOrder() {
            List<String> all = new ArrayList<>();
            all.add(fixedAssetId);
            all.addAll(alternates);
            return all;
        }
    }

    /**
     * One way to run a task: a resource with its own times, and its companions.
     *
     * @param fixedAssetId the resource the work runs on
     * @param assocTypeId null for the primary, {@link #ALTERNATE} otherwise
     * @param rank 0 for the primary, the row's sequenceNum for an alternate
     * @param setupMillis the alternate's own setup; null means the task's
     * @param perUnitMillis the alternate's own run time per unit; null means the task's
     * @param companions the resources needed together with this one
     */
    public record Option(String fixedAssetId, String assocTypeId, long rank, Long setupMillis, Long perUnitMillis,
            List<Companion> companions) {
        /** @return whether this is the task's own machine */
        public boolean isPrimary() {
            return assocTypeId == null;
        }
    }

    /**
     * What a task booked on one resource: the window its work ran between and the working time.
     *
     * @param fixedAssetId the resource
     * @param assocTypeId null for the primary or a member of its group, otherwise {@link #ALTERNATE} or
     *        {@link #SIMULTANEOUS}
     * @param start when the work on it starts
     * @param end when the work on it ends
     * @param millis the working time booked on it
     */
    public record Booking(String fixedAssetId, String assocTypeId, Timestamp start, Timestamp end, long millis) {
    }

    /**
     * A task's options, best first: the primary, then, when {@code useAlternates}, the primary's alternates by
     * sequenceNum (empty counts as 0, a tie keeps the primary first, then goes by fixed asset id). Every option
     * carries the simultaneous resources hanging off its own resource, nothing inherited from the primary, each with
     * its own alternates when {@code useAlternates}.
     *
     * @param primaryId the task's own machine
     * @param rows the task's rows in force
     * @param useAlternates the Planning Rule setting MRS_USE_ALT_RES
     * @return never empty
     */
    public static List<Option> optionsFrom(String primaryId, List<Row> rows, boolean useAlternates) {
        List<Option> options = new ArrayList<>();
        options.add(new Option(primaryId, null, 0L, null, null, companionsOf(primaryId, rows, useAlternates)));
        if (useAlternates) {
            for (Row row : ranked(alternatesOf(primaryId, rows))) {
                options.add(new Option(row.fixedAssetIdTo(), ALTERNATE, rankOf(row), row.setupMillis(),
                        row.perUnitMillis(), companionsOf(row.fixedAssetIdTo(), rows, true)));
            }
        }
        return options;
    }

    private static List<Row> alternatesOf(String resourceId, List<Row> rows) {
        List<Row> alternates = new ArrayList<>();
        for (Row row : rows) {
            if (ALTERNATE.equals(row.typeId()) && resourceId.equals(row.fixedAssetId())) {
                alternates.add(row);
            }
        }
        return alternates;
    }

    private static List<Row> ranked(List<Row> rows) {
        rows.sort(Comparator.comparingLong(MrpTaskResources::rankOf).thenComparing(Row::fixedAssetIdTo));
        return rows;
    }

    private static List<Companion> companionsOf(String resourceId, List<Row> rows, boolean useAlternates) {
        List<Companion> companions = new ArrayList<>();
        for (Row row : rows) {
            if (SIMULTANEOUS.equals(row.typeId()) && resourceId.equals(row.fixedAssetId())) {
                List<String> alternates = useAlternates
                        ? ranked(alternatesOf(row.fixedAssetIdTo(), rows)).stream().map(Row::fixedAssetIdTo).toList()
                        : List.of();
                companions.add(new Companion(row.fixedAssetIdTo(), alternates));
            }
        }
        companions.sort(Comparator.comparing(Companion::fixedAssetId));
        return companions;
    }

    private static long rankOf(Row row) {
        return row.sequenceNum() == null ? 0L : Math.max(0L, row.sequenceNum());
    }

    /**
     * The option to keep when none makes the date: the least Short, then the least Late, then the better rank, which
     * is the lower index as options come best first.
     *
     * @param shortUnits per option, what it cannot make inside the horizon
     * @param lateMillis per option, how long after the need it finishes
     * @return the index, or -1 when there is nothing to choose from
     */
    public static int choose(List<Long> shortUnits, List<Long> lateMillis) {
        int best = -1;
        for (int i = 0; i < shortUnits.size(); i++) {
            if (best < 0 || shortUnits.get(i) < shortUnits.get(best)
                    || (shortUnits.get(i).equals(shortUnits.get(best)) && lateMillis.get(i) < lateMillis.get(best))) {
                best = i;
            }
        }
        return best;
    }

    /**
     * A task's options from its rows in force at {@code asOf}.
     *
     * @param delegator the delegator to read with
     * @param task the routing task; its fixedAssetId is the primary
     * @param asOf the moment the rows must be in force at
     * @param useAlternates the Planning Rule setting MRS_USE_ALT_RES
     * @return empty when the task has no machine, the primary alone when it has no rows
     */
    public static List<Option> optionsOf(Delegator delegator, GenericValue task, Timestamp asOf,
            boolean useAlternates) {
        String primaryId = task.getString("fixedAssetId");
        if (primaryId == null) {
            return List.of();
        }
        List<Row> rows = new ArrayList<>();
        try {
            for (GenericValue v : EntityQuery.use(delegator).from("WorkEffortFixedAssetAssoc")
                    .where("workEffortId", task.getString("workEffortId")).filterByDate(asOf).queryList()) {
                rows.add(new Row(v.getString("fixedAssetId"), v.getString("fixedAssetIdTo"),
                        v.getString("fixedAssetAssocTypeId"), v.getLong("sequenceNum"),
                        millisOf(v.getDouble("estimatedSetupMillis")), millisOf(v.getDouble("estimatedMilliSeconds"))));
            }
        } catch (GenericEntityException e) {
            Debug.logError(e, "Constrained MRP: cannot read the resources of routing task ["
                    + task.getString("workEffortId") + "]: " + e.getMessage(), MODULE);
        }
        return optionsFrom(primaryId, rows, useAlternates);
    }

    private static Long millisOf(Double value) {
        return value == null ? null : Math.round(value);
    }
}
