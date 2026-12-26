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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.masterplanner.MrpCapacityBuilder;
import org.apache.ofbiz.masterplanner.MrpCapacityLedger;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * An open Production Run's progress read from its operations: each operation is booked for the units still to pass
 * it, and units rejected at any operation leave the run's expected output. Built on the transfer fixture, so every
 * row is MRPXF_ prefixed and removed afterwards, and no demo row is touched.
 */
@JunitJupiterTest
public class MrpOpenRunProgressTests extends MrpTransferFixture {

    private static final String RUN = PREFIX + "PRG_RUN";
    private static final String FIRST = RUN + "_1";
    private static final String CAL = PREFIX + "PRG_CAL";
    private static final String RULE = PREFIX + "PRG_RULE";
    private static final String UNCONSTRAINED = "MRP_UNCONSTRAINED";
    private static final long MINUTE = 60000L;
    /** Four minutes a deck, so each operation of 300 spans days and the run's finish shows what was declared. */
    private static final long PER_UNIT = 4L * MINUTE;
    private static final String[] MACHINES = {PREFIX + "PRG_M1", PREFIX + "PRG_M2", PREFIX + "PRG_M3"};
    private static final String[] EVERY_DAY = {"monday", "tuesday", "wednesday", "thursday", "friday", "saturday",
        "sunday"};

    // ---- the fixture ---------------------------------------------------------------------------------------

    /**
     * Three machines working eight hours every day, and a running run of 300 decks at the plant whose three
     * operations take four minutes a deck each, one on each machine, with no setup. Every day works, so the case
     * gives the same bookings whatever the weekday it runs. Open runs are chained by the day, so each operation is
     * made longer than a day: otherwise all three would share the first day and the finish would not move.
     */
    private void runningRun() throws GenericEntityException {
        Map<String, Object> week = UtilMisc.toMap("calendarWeekId", CAL, "description", CAL);
        for (String day : EVERY_DAY) {
            week.put(day + "StartTime", Time.valueOf("08:30:00"));
            week.put(day + "Capacity", (double) (8L * 60L * MINUTE));
        }
        untrackedDelegator().create("TechDataCalendarWeek", week);
        create("TechDataCalendar", "calendarId", CAL, "calendarWeekId", CAL, "description", CAL);
        for (String machine : MACHINES) {
            create("FixedAsset", "fixedAssetId", machine, "fixedAssetTypeId", "EQUIPMENT", "fixedAssetName", machine,
                    "calendarId", CAL, "locatedAtFacilityId", PLANT);
        }
        stock(PLANT, DECK, 0, 0, 0);
        rule(RULE, PLANTS, 1);
        create("WorkEffort", "workEffortId", RUN, "workEffortTypeId", "PROD_ORDER_HEADER",
                "currentStatusId", "PRUN_RUNNING", "facilityId", PLANT, "quantityToProduce", new BigDecimal("300"),
                "quantityProduced", BigDecimal.ZERO, "estimatedStartDate", now(), "actualStartDate", now(),
                "estimatedCompletionDate", days(3));
        create("WorkEffortGoodStandard", "workEffortId", RUN, "productId", DECK,
                "workEffortGoodStdTypeId", "PRUN_PROD_DELIV", "statusId", "WEGS_CREATED", "fromDate", days(-1),
                "estimatedQuantity", 300d);
        for (int i = 0; i < MACHINES.length; i++) {
            create("WorkEffort", "workEffortId", RUN + "_" + (i + 1), "workEffortTypeId", "PROD_ORDER_TASK",
                    "workEffortParentId", RUN, "currentStatusId", i == 0 ? "PRUN_RUNNING" : "PRUN_CREATED",
                    "facilityId", PLANT, "fixedAssetId", MACHINES[i], "priority", (long) (i + 1),
                    "estimatedStartDate", now(), "estimatedSetupMillis", 0d,
                    "estimatedMilliSeconds", (double) PER_UNIT);
        }
    }

    /** What an operator declares on an operation, written as data as the case needs only the record. */
    private void declare(String taskId, long good, long rejected) throws GenericEntityException {
        untrackedDelegator().storeByCondition("WorkEffort", UtilMisc.toMap("quantityProduced", BigDecimal.valueOf(good),
                "quantityRejected", BigDecimal.valueOf(rejected)), EntityCondition.makeCondition("workEffortId", taskId));
    }

    /** The units each unfinished operation of the run is booked for, as the Constrained run reads it. */
    private List<Long> bookedUnits() {
        MrpCapacityBuilder builder = new MrpCapacityBuilder(delegator(),
                new MrpCapacityLedger(now().getTime(), HORIZON_DAYS), now(), HORIZON_DAYS, PLANT);
        List<Long> units = new ArrayList<>();
        for (MrpCapacityBuilder.CommittedRun run : builder.readOpenRuns(PLANT)) {
            if (RUN.equals(run.getWorkEffortId())) {
                for (MrpCapacityBuilder.CommittedTask task : run.getTasks()) {
                    units.add(task.getWorkMillis() / PER_UNIT);
                }
            }
        }
        return units;
    }

    /**
     * The run's one expected receipt. Looked up by the fixture's product rather than the plant: the Unconstrained run
     * records an open run's receipt with no facility on it.
     */
    private GenericValue supply() throws GenericEntityException {
        List<GenericValue> receipts = EntityQuery.use(delegator()).from("MrpEvent")
                .where("productId", DECK, "mrpEventTypeId", "MANUF_ORDER_RECP").queryList();
        assertEquals(1, receipts.size(), "one receipt from the run");
        return receipts.get(0);
    }

    // ---- the cases -----------------------------------------------------------------------------------------

    /**
     * PRG-1: 200 good declared on the first of three operations. The first is booked for the 100 still to pass it
     * and the other two for all 300, and the run's output is dated earlier than with nothing declared.
     */
    @Test
    @Order(1)
    public void testEachOperationIsBookedForTheUnitsStillToPassIt() throws Exception {
        runningRun();
        assertEquals(UtilMisc.toList(300L, 300L, 300L), bookedUnits());
        runAlone(PLANT);
        Timestamp undeclared = supply().getTimestamp("eventDate");

        declare(FIRST, 200, 0);
        assertEquals(UtilMisc.toList(100L, 300L, 300L), bookedUnits());
        runAlone(PLANT);
        Timestamp declared = supply().getTimestamp("eventDate");
        assertTrue(declared.before(undeclared), "dated " + declared + ", before " + undeclared);
    }

    /**
     * PRG-2: 200 good and 50 rejected on the first operation. It is booked for the 50 still to pass it, the other
     * two for the 250 that can reach them, and the Constrained run expects 250 from the run.
     */
    @Test
    @Order(2)
    public void testRejectedUnitsLeaveTheConstrainedRunsExpectedOutput() throws Exception {
        runningRun();
        declare(FIRST, 200, 50);
        assertEquals(UtilMisc.toList(50L, 250L, 250L), bookedUnits());
        runAlone(PLANT);
        assertQuantity("the run's expected output", 250, supply().getBigDecimal("quantity"));
    }

    /**
     * PRG-3: as PRG-2, planned by the Unconstrained run, which expects 250 from the run at its stored completion date.
     * Run as a Facility Group run, as a single-facility Unconstrained run clears every facility's events.
     */
    @Test
    @Order(3)
    public void testRejectedUnitsLeaveTheUnconstrainedRunsExpectedOutput() throws Exception {
        runningRun();
        declare(FIRST, 200, 50);
        runGroup(PLANTS, UNCONSTRAINED);
        GenericValue receipt = supply();
        assertQuantity("the run's expected output", 250, receipt.getBigDecimal("quantity"));
        assertAt("the run's stored completion date", days(3), receipt.getTimestamp("eventDate"));
    }
}
