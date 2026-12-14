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
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.manufacturing.techdata.TechDataServices;

/**
 * The days a facility takes to ship a product ({@code ProductFacility.daysToShip}), counted as OFBiz's MRP counts
 * them: eight working hours a day, walked through a working calendar.
 *
 * <p>The calendar is the facility's SHIPPING calendar when it has one. Otherwise it is the one OFBiz's
 * Unconstrained MRP walks ({@code ProposedOrder.calculateStartDate}): for a made product, the calendar of the routing
 * task the time is added to, which is the DEFAULT calendar when the task's machine has none; for a bought product,
 * the SUPPLIER calendar. Where there is no SUPPLIER calendar OFBiz fails; here the DEFAULT calendar is used, as for
 * a routing task, and with no calendar at all the days are counted as calendar days with a warning, so the run goes
 * on.</p>
 *
 * <p>Choosing the calendar and counting through it are kept free of the entity engine, so the rule can be read and
 * tested on its own; {@link #before(Delegator, String, String, boolean, GenericValue, Timestamp, int)} reads the calendars
 * from the database.</p>
 */
public final class MrpDaysToShip {

    private static final String MODULE = MrpDaysToShip.class.getName();

    /** A working day, as OFBiz's MRP counts days to ship and lead times. */
    public static final long MILLIS_PER_WORK_DAY = 8L * 60L * 60L * 1000L;
    /** The calendar a bought product's days to ship are counted in. */
    public static final String SUPPLIER = "SUPPLIER";
    /** The calendar used when no other applies. */
    public static final String DEFAULT = "DEFAULT";

    private MrpDaysToShip() {
    }

    /**
     * Moves a moment by an amount of working time through a calendar.
     *
     * @param <C> the calendar
     */
    @FunctionalInterface
    public interface Walk<C> {
        /**
         * The moment {@code millis} of the calendar's working time away from {@code from}.
         *
         * @param calendar the calendar walked
         * @param from where the walk starts
         * @param millis how much working time is walked, never negative
         * @return where the walk ends
         */
        Timestamp walk(C calendar, Timestamp from, long millis);
    }

    /**
     * The calendar a product's days to ship are counted in at a facility.
     *
     * @param <C> the calendar
     * @param shipping the facility's SHIPPING calendar, null when it has none
     * @param made whether the facility makes the product rather than buys it
     * @param routingTask the calendar of the routing task the time is added to, null when the product has no
     *        routing task; read only for a made product at a facility without a SHIPPING calendar
     * @param byId a calendar by its id, null when there is no such calendar
     * @return the calendar to walk, or null when there is none
     */
    public static <C> C calendar(C shipping, boolean made, Supplier<C> routingTask, Function<String, C> byId) {
        if (shipping != null) {
            return shipping;
        }
        C calendar = made ? routingTask.get() : byId.apply(SUPPLIER);
        return calendar != null ? calendar : byId.apply(DEFAULT);
    }

    /**
     * The moment the given days to ship before {@code from}: walked back through the calendar, or counted as
     * calendar days, with a warning, when there is none.
     *
     * @param <C> the calendar
     * @param calendar the calendar to walk, null when there is none
     * @param from the moment the goods must have shipped by
     * @param days the days to ship; none leaves the moment as it is
     * @param backward a backward walk through the calendar
     * @param what what is shipped from where, for the warning
     * @return the moment the goods must be ready to ship
     */
    public static <C> Timestamp back(C calendar, Timestamp from, int days, Walk<C> backward, String what) {
        if (days <= 0) {
            return from;
        }
        if (calendar == null) {
            warnCalendarDays(what);
            return UtilDateTime.addDaysToTimestamp(from, -days);
        }
        return backward.walk(calendar, from, days * MILLIS_PER_WORK_DAY);
    }

    /**
     * The moment the given days to ship after {@code from}: walked forward through the calendar, or counted as
     * calendar days, with a warning, when there is none.
     *
     * @param <C> the calendar
     * @param calendar the calendar to walk, null when there is none
     * @param from the moment the goods are ready to ship
     * @param days the days to ship; none leaves the moment as it is
     * @param forward a forward walk through the calendar
     * @param what what is shipped from where, for the warning
     * @return the moment the goods have shipped
     */
    public static <C> Timestamp forward(C calendar, Timestamp from, int days, Walk<C> forward, String what) {
        if (days <= 0) {
            return from;
        }
        if (calendar == null) {
            warnCalendarDays(what);
            return UtilDateTime.addDaysToTimestamp(from, days);
        }
        return forward.walk(calendar, from, days * MILLIS_PER_WORK_DAY);
    }

    /**
     * The moment the given days to ship before {@code from} at a facility, reading the calendars from the database.
     *
     * @param delegator the delegator
     * @param facilityId the facility shipping the product
     * @param productId the product shipped
     * @param made whether the facility makes the product rather than buys it
     * @param routingTask for a made product, the routing task the time is added to; null when it has none
     * @param from the moment the goods must have shipped by; the SHIPPING calendar in force then is walked
     * @param days the days to ship
     * @return the moment the goods must be ready to ship
     * @throws GenericEntityException when the facility's SHIPPING calendar cannot be read
     */
    public static Timestamp before(Delegator delegator, String facilityId, String productId, boolean made,
            GenericValue routingTask, Timestamp from, int days) throws GenericEntityException {
        if (days <= 0) {
            return from;
        }
        return back(calendarFor(delegator, facilityId, made, routingTask, from), from, days,
                TechDataServices::addBackward, "of " + productId + " at " + facilityId);
    }

    /**
     * The calendar {@link #before} walks the days to ship through, read from the database: the facility's SHIPPING
     * calendar, else the one {@link #calendar} chooses for the product; null when there is none.
     *
     * @param delegator the delegator
     * @param facilityId the facility shipping the product
     * @param made whether the facility makes the product rather than buys it
     * @param routingTask for a made product, the routing task the time is added to; null when it has none
     * @param date the moment the SHIPPING calendar must be in force
     * @return the calendar walked, or null when the days are counted as calendar days
     * @throws GenericEntityException when the facility's SHIPPING calendar cannot be read
     */
    public static GenericValue calendarFor(Delegator delegator, String facilityId, boolean made,
            GenericValue routingTask, Timestamp date) throws GenericEntityException {
        Supplier<GenericValue> taskCalendar = () -> routingTask == null ? null
                : TechDataServices.getTechDataCalendar(routingTask);
        return calendar(shippingCalendar(delegator, facilityId, date), made, taskCalendar,
                calendarId -> techDataCalendar(delegator, calendarId));
    }

    /**
     * The facility's SHIPPING calendar in force at a date.
     *
     * @param delegator the delegator
     * @param facilityId the facility
     * @param date the date the calendar must be in force on
     * @return the calendar, or null when the facility has none
     * @throws GenericEntityException when it cannot be read
     */
    public static GenericValue shippingCalendar(Delegator delegator, String facilityId, Timestamp date)
            throws GenericEntityException {
        GenericValue facilityCalendar = EntityQuery.use(delegator).from("FacilityCalendar")
                .where("facilityId", facilityId, "facilityCalendarTypeId", "SHIPPING")
                .filterByDate(date).orderBy("-fromDate").queryFirst();
        return facilityCalendar == null ? null : EntityQuery.use(delegator).from("TechDataCalendar")
                .where("calendarId", facilityCalendar.getString("calendarId")).cache(true).queryOne();
    }

    /**
     * A calendar by its id.
     *
     * @param delegator the delegator
     * @param calendarId the calendar's id
     * @return the calendar, or null when there is none or it cannot be read
     */
    public static GenericValue techDataCalendar(Delegator delegator, String calendarId) {
        try {
            return EntityQuery.use(delegator).from("TechDataCalendar").where("calendarId", calendarId).cache(true)
                    .queryOne();
        } catch (GenericEntityException e) {
            Debug.logWarning("MRP: could not read the " + calendarId + " calendar: " + e.getMessage(), MODULE);
            return null;
        }
    }

    private static void warnCalendarDays(String what) {
        Debug.logWarning("MRP: no SHIPPING, " + SUPPLIER + " or " + DEFAULT + " calendar to count days to ship "
                + what + "; counted as calendar days", MODULE);
    }
}
