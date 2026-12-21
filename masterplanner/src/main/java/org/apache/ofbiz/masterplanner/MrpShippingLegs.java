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
import java.util.HashMap;
import java.util.Map;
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
 * A transfer's two legs at its source (design §8.1–8.2): out of the door, the source's ProductFacility.daysToShip,
 * else its Facility.defaultDaysToShip; and carriage, the pair's transit.
 *
 * <p>Where the source has a SHIPPING calendar both legs are walked through it in one walk, at eight working hours a
 * day, the walk OFBIZ-13462 uses for the outbound leg. Where it has none the legs are walked apart, in their order
 * (decision 2026-10-14): the days to ship through the calendar the product's days to ship are counted in there, as
 * OFBiz's MRP counts them ({@link MrpDaysToShip}: the routing task's calendar for a product it makes, the SUPPLIER
 * calendar for one it buys, the DEFAULT calendar when that is missing, calendar days with a warning when there is no
 * calendar at all); the transit in calendar days, as carriage runs whatever the source's working week.</p>
 */
public final class MrpShippingLegs implements MrpTransferSearch.Legs {

    private static final String MODULE = MrpShippingLegs.class.getName();

    private final Delegator delegator;
    private final Timestamp asOf;
    private final Function<String, GenericValue> withoutShippingCalendar;
    private final Map<String, GenericValue> calendars = new HashMap<>();
    private final Map<String, GenericValue> productCalendars = new HashMap<>();
    private final Map<String, Integer> daysToShip = new HashMap<>();

    /**
     * Legs for one run, each source's days-to-ship and calendar read once and kept for the run.
     *
     * @param asOf the run's start: the SHIPPING calendar in force then is the one walked
     * @param withoutShippingCalendar the calendar a product's days to ship are counted in where the source has no
     *        SHIPPING calendar, null when there is none; whether a product is made or bought does not depend on the
     *        facility, so one answer serves every source
     */
    public MrpShippingLegs(Delegator delegator, Timestamp asOf,
            Function<String, GenericValue> withoutShippingCalendar) {
        this.delegator = delegator;
        this.asOf = asOf;
        this.withoutShippingCalendar = withoutShippingCalendar;
    }

    @Override
    public int daysToShip(String sourceFacilityId, String productId) {
        return daysToShip.computeIfAbsent(sourceFacilityId + "|" + productId, k -> readDaysToShip(sourceFacilityId,
                productId));
    }

    @Override
    public Timestamp back(String sourceFacilityId, String productId, Timestamp from, int shipDays, int transitDays) {
        return back(shippingCalendar(sourceFacilityId), () -> productCalendar(productId), from, shipDays, transitDays,
                TechDataServices::addBackward, "of " + productId + " from " + sourceFacilityId);
    }

    @Override
    public Timestamp forward(String sourceFacilityId, String productId, Timestamp from, int shipDays,
            int transitDays) {
        return forward(shippingCalendar(sourceFacilityId), () -> productCalendar(productId), from, shipDays,
                transitDays, TechDataServices::addForward, "of " + productId + " from " + sourceFacilityId);
    }

    /**
     * The legs walked back from the arrival: with a SHIPPING calendar both in one walk through it; without one the
     * transit first, in calendar days, then the days to ship through the product's calendar.
     *
     * @param <C> the calendar
     * @param shipping the source's SHIPPING calendar, null when it has none
     * @param productCalendar the calendar the product's days to ship are counted in, read only without SHIPPING
     * @param from the arrival
     * @param shipDays the source's days to ship
     * @param transitDays the pair's transit
     * @param backward a backward walk through a calendar
     * @param what what is shipped from where, for a warning
     * @return the ship date
     */
    static <C> Timestamp back(C shipping, Supplier<C> productCalendar, Timestamp from, int shipDays, int transitDays,
            MrpDaysToShip.Walk<C> backward, String what) {
        if (shipping != null) {
            return MrpDaysToShip.back(shipping, from, shipDays + transitDays, backward, what);
        }
        Timestamp shipped = transitDays > 0 ? UtilDateTime.addDaysToTimestamp(from, -transitDays) : from;
        return shipDays > 0 ? MrpDaysToShip.back(productCalendar.get(), shipped, shipDays, backward, what) : shipped;
    }

    /**
     * The legs walked forward from the ship date: with a SHIPPING calendar both in one walk through it; without one
     * the days to ship first, through the product's calendar, then the transit in calendar days.
     *
     * @param <C> the calendar
     * @param shipping the source's SHIPPING calendar, null when it has none
     * @param productCalendar the calendar the product's days to ship are counted in, read only without SHIPPING
     * @param from the ship date
     * @param shipDays the source's days to ship
     * @param transitDays the pair's transit
     * @param forward a forward walk through a calendar
     * @param what what is shipped from where, for a warning
     * @return the arrival
     */
    static <C> Timestamp forward(C shipping, Supplier<C> productCalendar, Timestamp from, int shipDays,
            int transitDays, MrpDaysToShip.Walk<C> forward, String what) {
        if (shipping != null) {
            return MrpDaysToShip.forward(shipping, from, shipDays + transitDays, forward, what);
        }
        Timestamp shipped = shipDays > 0 ? MrpDaysToShip.forward(productCalendar.get(), from, shipDays, forward, what)
                : from;
        return transitDays > 0 ? UtilDateTime.addDaysToTimestamp(shipped, transitDays) : shipped;
    }

    /** The source's days-to-ship for the product, else the facility's default, else none. */
    private int readDaysToShip(String source, String productId) {
        try {
            GenericValue productFacility = EntityQuery.use(delegator).from("ProductFacility")
                    .where("facilityId", source, "productId", productId).cache(true).queryOne();
            if (productFacility != null && productFacility.getLong("daysToShip") != null) {
                return productFacility.getLong("daysToShip").intValue();
            }
            GenericValue facility = EntityQuery.use(delegator).from("Facility")
                    .where("facilityId", source).cache(true).queryOne();
            if (facility != null && facility.getLong("defaultDaysToShip") != null) {
                return facility.getLong("defaultDaysToShip").intValue();
            }
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not read days-to-ship at " + source + ": " + e.getMessage(),
                    MODULE);
        }
        return 0;
    }

    /** The calendar the product's days to ship are counted in where the source has no SHIPPING calendar. */
    private GenericValue productCalendar(String productId) {
        if (!productCalendars.containsKey(productId)) {
            productCalendars.put(productId, withoutShippingCalendar.apply(productId));
        }
        return productCalendars.get(productId);
    }

    /**
     * The source's SHIPPING calendar in force at the run's start; null (cached too) when it has none. Also the calendar
     * the transfer time fence of a lane out of the source is counted on.
     */
    GenericValue shippingCalendar(String source) {
        if (calendars.containsKey(source)) {
            return calendars.get(source);
        }
        GenericValue calendar = null;
        try {
            calendar = MrpDaysToShip.shippingCalendar(delegator, source, asOf);
        } catch (GenericEntityException e) {
            Debug.logWarning("Constrained MRP: could not read the SHIPPING calendar for " + source + ": "
                    + e.getMessage(), MODULE);
        }
        calendars.put(source, calendar);
        return calendar;
    }
}
