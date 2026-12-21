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
import java.util.ArrayList;
import java.util.List;

/**
 * Something that held a demand back at one level of its plan: the {@code MRP_CONSTRAINT} reason and the product,
 * work center or calendar it names, as recorded on a {@code RequirementPeggingConstraint} row.
 *
 * <p>A level records every constraint met at its own level: what limited its quantity when it is short, otherwise
 * what made it late. What held back one of its components is recorded on the component's own pegging, not repeated
 * on the level that waited for it.</p>
 *
 * @param reasonEnumId the {@code MRP_CONSTRAINT} enumeration
 * @param productId the product the constraint is about
 * @param fixedAssetId the work center, for a capacity or calendar constraint
 * @param calendarId the calendar, for a capacity, calendar, lead time, production lead time, shipping or time fence
 *        constraint
 */
public record MrpConstraint(String reasonEnumId, String productId, String fixedAssetId, String calendarId) {

    /**
     * A work center did not have enough free working time before the need, because demands planned earlier or open
     * production runs had booked it. Names the level made there, the work center and the work center's calendar.
     */
    public static final String CAPACITY = "MRP_CNST_CAPACITY";
    /**
     * There was no working time at all before the need: closed days, holidays, or a work center with no shifts.
     * Names the level, the work center and the calendar that has no working time.
     */
    public static final String CALENDAR = "MRP_CNST_CALENDAR";
    /**
     * A component was not available and could not be obtained within the planning horizon - no stock, no supplier,
     * or a lead time running past the horizon - so it limited the quantity. Names the component.
     */
    public static final String MATERIAL = "MRP_CNST_MATERIAL";
    /**
     * A bought component can be obtained within the horizon, but the supplier's lead time brings it in after it is
     * needed. Names the component and the SUPPLIER calendar the lead time is walked through.
     */
    public static final String LEAD_TIME = "MRP_CNST_LEAD_TIME";
    /**
     * A made level could not be made before its need even on free work centers: the need leaves less working time
     * than its routing takes, and none of its work centers was booked or closed in that time. Names the level and the
     * calendar of the work center that had too little time. A bought component is late by {@link #LEAD_TIME}.
     */
    public static final String PROD_LEAD_TIME = "MRP_CNST_MFG_LT";
    /**
     * The facility's days to ship leave too little time to have the goods ready to ship by the due date. Names the
     * product and the calendar the days to ship were walked through.
     */
    public static final String SHIPPING = "MRP_CNST_SHIPPING";
    /**
     * A transfer could not cover the need: the facility has lanes, but their sources could not spare the stock or the
     * transit made the transfer late. Names the product; the source is on the transfer requirement. A facility with
     * no lane for the product never records it: it makes or buys the product, and what limits that is the constraint.
     */
    public static final String TRANSFER = "MRP_CNST_TRANSFER";
    /**
     * A planning time fence kept the level's new supply out of the near term ({@link MrpTimeFence}): a purchase that
     * would have arrived, a production run that would have started, or a transfer that would have shipped inside it was
     * proposed at the fence's end instead, later than it would have been without it. Names the product and the
     * calendar the fence was counted on: SUPPLIER for a purchase, the making facility's for a production run, the
     * source's SHIPPING calendar for a transfer on its lane; none when it was counted in plain days.
     */
    public static final String TIME_FENCE = "MRP_CNST_TIME_FENCE";

    static MrpConstraint capacity(String productId, String fixedAssetId, String calendarId) {
        return new MrpConstraint(CAPACITY, productId, fixedAssetId, calendarId);
    }

    static MrpConstraint calendar(String productId, String fixedAssetId, String calendarId) {
        return new MrpConstraint(CALENDAR, productId, fixedAssetId, calendarId);
    }

    static MrpConstraint material(String productId) {
        return new MrpConstraint(MATERIAL, productId, null, null);
    }

    static MrpConstraint leadTime(String productId, String calendarId) {
        return new MrpConstraint(LEAD_TIME, productId, null, calendarId);
    }

    static MrpConstraint productionLeadTime(String productId, String calendarId) {
        return new MrpConstraint(PROD_LEAD_TIME, productId, null, calendarId);
    }

    static MrpConstraint shipping(String productId, String calendarId) {
        return new MrpConstraint(SHIPPING, productId, null, calendarId);
    }

    static MrpConstraint transfer(String productId) {
        return new MrpConstraint(TRANSFER, productId, null, null);
    }

    static MrpConstraint timeFence(String productId, String calendarId) {
        return new MrpConstraint(TIME_FENCE, productId, null, calendarId);
    }

    /**
     * Why a work center could not do a level's work in time: its calendar when it offers no working time at all
     * before the moment that mattered, otherwise its load.
     *
     * @param worksBefore whether the work center's calendar has any working time between the run and that moment
     */
    static MrpConstraint workCenter(String productId, String fixedAssetId, String calendarId, boolean worksBefore) {
        return worksBefore ? capacity(productId, fixedAssetId, calendarId)
                : calendar(productId, fixedAssetId, calendarId);
    }

    /**
     * Every work center of a level's routing that held the level back: one with no working time at all is a
     * calendar constraint, one booked by other work so its free time no longer covered the level's a capacity
     * constraint, and one with room to spare none. Where none was closed or booked but one still had too little time,
     * because the need leaves less working time than the work takes, the level is late or short for want of time to
     * make it: one production lead time constraint, on that work center's calendar.
     *
     * @param productId the level made on them
     * @param workCenters each work center of the routing as the plan found it, in routing order
     * @return the constraints, one per work center that held the level back
     */
    static List<MrpConstraint> ofWorkCenters(String productId, List<WorkCenter> workCenters) {
        List<MrpConstraint> constraints = new ArrayList<>();
        WorkCenter shortOfTime = null;
        for (WorkCenter workCenter : workCenters) {
            if (!workCenter.works() || (workCenter.full() && workCenter.booked())) {
                addOnce(constraints, workCenter(productId, workCenter.fixedAssetId(), workCenter.calendarId(),
                        workCenter.works()));
            } else if (workCenter.full() && shortOfTime == null) {
                shortOfTime = workCenter;
            }
        }
        if (constraints.isEmpty() && shortOfTime != null) {
            constraints.add(productionLeadTime(productId, shortOfTime.calendarId()));
        }
        return constraints;
    }

    /** Adds a constraint to a level's list unless it is already there, so a cause met twice is recorded once. */
    static void addOnce(List<MrpConstraint> constraints, MrpConstraint constraint) {
        if (constraint != null && !constraints.contains(constraint)) {
            constraints.add(constraint);
        }
    }

    /**
     * Adds a demand's main constraint to the peg of the demand's own product when that peg is late or short, so the
     * requirement a planner looks at first names why, even where the cause was met at a component (decision
     * 2026-10-28, ruling 8, amended 2026-11-16). The main constraint stays primary on the level it was met at; on the
     * demand's own peg it is one more constraint, recorded once.
     *
     * @param constraints the constraints of the peg at the demand's own product, to which this adds
     * @param main the demand's main constraint, or null when it has none
     * @param late whether that peg is late
     * @param unmetQuantity what that peg is short of, or null
     */
    static void addMainCause(List<MrpConstraint> constraints, MrpConstraint main, boolean late,
            BigDecimal unmetQuantity) {
        if (late || unmetQuantity != null && unmetQuantity.signum() > 0) {
            addOnce(constraints, main);
        }
    }

    /**
     * The main constraint of a demand among all those met at the levels of its plan (decision 2026-10-28, ruling 8):
     * one that cut the quantity beats one that only made the demand late; between two of the same kind the larger
     * amount wins - more units cut, or a longer delay; then the level nearer the demand's own product, then the one
     * found first at its level.
     *
     * @param candidates every constraint met, each with the level and amount it was met with
     * @return the main one, or null when there is none
     */
    static Candidate mainOf(List<Candidate> candidates) {
        Candidate main = null;
        for (Candidate candidate : candidates) {
            if (main == null || candidate.beats(main)) {
                main = candidate;
            }
        }
        return main;
    }

    /**
     * One constraint met at one level of a demand's plan, as a candidate for the demand's main constraint.
     *
     * @param constraint the constraint
     * @param levelProductId the level it was met at
     * @param depth the level's depth in the bill of materials, 0 at the demand's own product
     * @param position its place among the constraints of its level, counted from 0
     * @param cut whether it cut the quantity, rather than only making the level late
     * @param amount the units of the demand's own product it cut, or the milliseconds it made the level late
     */
    record Candidate(MrpConstraint constraint, String levelProductId, int depth, int position, boolean cut,
            BigDecimal amount) {

        private boolean beats(Candidate other) {
            if (cut != other.cut) {
                return cut;
            }
            int byAmount = amountOrZero(amount).compareTo(amountOrZero(other.amount));
            if (byAmount != 0) {
                return byAmount > 0;
            }
            if (depth != other.depth) {
                return depth < other.depth;
            }
            return position < other.position;
        }

        private static BigDecimal amountOrZero(BigDecimal amount) {
            return amount == null ? BigDecimal.ZERO : amount;
        }
    }

    /**
     * One work center of a level's routing, as the plan found it over the span that mattered: up to the need date
     * for a level that is late, to the horizon's end for one that is short.
     *
     * @param fixedAssetId the work center
     * @param calendarId the calendar its working time comes from
     * @param works whether that calendar has any working time in the span; true for a span with no length, which no
     *        closed day can have taken from the level
     * @param full whether the time left free in the span is too little for the level's work on it
     * @param booked whether work already booked on it took time the level's work needed: free, it would have offered
     *        more of that work by then
     */
    public record WorkCenter(String fixedAssetId, String calendarId, boolean works, boolean full, boolean booked) {
    }
}
