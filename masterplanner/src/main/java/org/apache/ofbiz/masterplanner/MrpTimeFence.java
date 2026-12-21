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
import java.util.function.UnaryOperator;

import org.apache.ofbiz.base.util.UtilDateTime;

/**
 * Planning time fences: the days from a run's start inside which a Constrained run honouring them proposes no new
 * supply on its own (rule setting {@code MRS_HONOR_PLAN_FENCE}).
 *
 * <p>Each fence protects a commitment made where its days are set: a supplier's, on {@code
 * SupplierProduct.planFreezeFence}, which keeps a proposed purchase from arriving inside it; a plant's, on {@code
 * Facility.planFreezeFence}, which keeps a proposed production run from starting inside it; and a lane's, on {@code
 * FacilityAssoc.planFreezeFence} for the pair and direction, which keeps a proposed transfer or residual from
 * shipping on that lane inside it (OFBIZ-13900). A fence left empty, or set to 0, is no fence. Firm supply, stock
 * and substitutes are never fenced: only the run's own proposals are.</p>
 *
 * <p>A fence of N days ends N working days after the run's start, walked forward at eight working hours a day through
 * the calendar the supply it fences is already counted on, as a supplier's lead time and a facility's days to ship
 * are walked; with no such calendar the days are plain days. Choosing that calendar and reading the days is the
 * caller's; what is decided here is kept free of the entity engine, so it can be read and tested on its own.</p>
 */
public final class MrpTimeFence {

    private MrpTimeFence() {
    }

    /**
     * One fence as a run honours it: the moment it ends, and the calendar it was counted on, which a peg it held back
     * names with {@link MrpConstraint#TIME_FENCE}.
     *
     * @param end the first moment new supply may start, arrive or ship
     * @param calendarId the calendar its days were walked through; null when they were plain days
     */
    public record Fence(Timestamp end, String calendarId) {

        /**
         * Whether the fence holds back a proposal that would otherwise start, arrive or ship at the moment given:
         * the moment falls inside it.
         *
         * @param moment the proposal's own date without the fence; null holds nothing back
         */
        public boolean holdsBack(Timestamp moment) {
            return moment != null && end.after(moment);
        }

        /** The moment given, or the fence's end when the moment falls inside the fence. */
        public Timestamp floor(Timestamp moment) {
            return holdsBack(moment) ? end : moment;
        }
    }

    /**
     * The dates of a proposed purchase once its supplier's fence is honoured.
     *
     * @param startDate when the order has to be placed
     * @param arrivalDate when the goods arrive
     * @param late whether they arrive after they are needed
     * @param heldBy the fence that moved the arrival later; null when the purchase arrives as it would without it
     * @param lateWithoutFence whether the purchase would be late without the fence too: its lead time alone already
     *        brings it in after the need
     */
    public record Purchase(Timestamp startDate, Timestamp arrivalDate, boolean late, Fence heldBy,
            boolean lateWithoutFence) {
    }

    /** Whether a fence of so many days is set: empty, 0 or less is no fence. */
    public static boolean isSet(Long days) {
        return days != null && days > 0L;
    }

    /**
     * A fence of the given days from the run's start, walked through a calendar, or counted as plain days when there
     * is none.
     *
     * @param <C> the calendar
     * @param days the fence's days as set; empty or 0 is no fence
     * @param calendar the calendar the fenced supply is counted on, null for plain days
     * @param calendarId that calendar's id, recorded on the pegs the fence holds back
     * @param runStart the run's start, where the fence is counted from
     * @param forward a forward walk through the calendar
     * @return the fence, or null when none is set
     */
    public static <C> Fence of(Long days, C calendar, String calendarId, Timestamp runStart,
            MrpDaysToShip.Walk<C> forward) {
        if (!isSet(days)) {
            return null;
        }
        if (calendar == null) {
            return new Fence(UtilDateTime.addDaysToTimestamp(runStart, days.intValue()), null);
        }
        return new Fence(MrpDaysToShip.forward(calendar, runStart, days.intValue(), forward, calendarId), calendarId);
    }

    /**
     * A proposed purchase as the supplier's fence lets it be: one arriving inside the fence arrives at its end instead,
     * Late, ordered no earlier than its lead time before that and never before the run; one arriving at or after the
     * end, on time or already late by its lead time, is left as it is.
     *
     * @param startDate when the order would be placed without the fence
     * @param arrivalDate when it would arrive without the fence: the need, or the run's start plus the lead time
     * @param late whether it would be late without the fence
     * @param now the run's start
     * @param fence the supplier's fence; null when there is none or the rule does not honour it
     * @param orderedBy the latest moment an order arriving at a given moment can be placed: the lead time walked back
     * @return the purchase's dates
     */
    public static Purchase purchase(Timestamp startDate, Timestamp arrivalDate, boolean late, Timestamp now,
            Fence fence, UnaryOperator<Timestamp> orderedBy) {
        if (fence == null || !fence.holdsBack(arrivalDate)) {
            return new Purchase(startDate, arrivalDate, late, null, late);
        }
        Timestamp orderDate = orderedBy.apply(fence.end());
        Timestamp start = orderDate == null || orderDate.before(now) ? now : orderDate;
        // The arrival without the fence is the need or later, so the fence's end, after it, is always after the need.
        return new Purchase(start, fence.end(), true, fence, late);
    }
}
