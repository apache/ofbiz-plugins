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
import java.util.Locale;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilProperties;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;

/**
 * The sales forecast lines a run of one facility reads, the same for both engines, so they always see the same
 * forecast demand.
 *
 * <p>A line is planned only at the facility on it, whatever organization owns its forecast. A line without a facility
 * is planned nowhere: the runs of the facilities its forecast's organization owns report it instead, since planning
 * it at each of them would count one forecast once per facility.</p>
 *
 * <p>A forecast without a period is due on the day of the run, as minimum stock is: it never ends, so it is planned
 * by every run until it is given a period or removed.</p>
 */
public final class MrpForecastLines {

    private static final String MODULE = MrpForecastLines.class.getName();
    private static final String RESOURCE = "MasterPlannerUiLabels";

    /**
     * A line to plan at the run's facility, due at the start of its forecast's period, or undated when the forecast
     * has no period or its period no start; each engine then dates it as it dates minimum stock.
     */
    public record Line(GenericValue detail, Timestamp dueDate) { }

    private final List<Line> planned;
    private final List<GenericValue> withoutFacility;

    private MrpForecastLines(List<Line> planned, List<GenericValue> withoutFacility) {
        this.planned = Collections.unmodifiableList(planned);
        this.withoutFacility = Collections.unmodifiableList(withoutFacility);
    }

    /**
     * Read the forecast lines of a run of one facility.
     *
     * <p>The lines to plan are every line at the facility whose forecast has no period or a period that has not
     * ended. The lines to report are the lines without a facility of the forecasts the facility's owning organization
     * has, on the same terms, and only those with a product and a quantity above zero: a line with only an amount or
     * a product category is skipped without a report, as neither engine can plan it.</p>
     *
     * @param delegator the delegator
     * @param facilityId the facility the run plans
     * @param now the run's moment; a forecast whose period ended before it can no longer be consumed
     * @return the lines to plan and the lines to report
     * @throws GenericEntityException when a forecast, its period or its lines cannot be read
     */
    public static MrpForecastLines read(Delegator delegator, String facilityId, Timestamp now)
            throws GenericEntityException {
        List<Line> planned = new ArrayList<>();
        for (GenericValue detail : EntityQuery.use(delegator).from("SalesForecastDetail")
                .where("facilityId", facilityId).orderBy("salesForecastId", "salesForecastDetailId").queryList()) {
            GenericValue forecast = EntityQuery.use(delegator).from("SalesForecast")
                    .where("salesForecastId", detail.getString("salesForecastId")).queryOne();
            if (isOpen(delegator, forecast, now)) {
                GenericValue period = periodOf(delegator, forecast);
                planned.add(new Line(detail, period == null ? null : period.getTimestamp("fromDate")));
            }
        }
        List<GenericValue> withoutFacility = new ArrayList<>();
        // Not from the cache: the owner decides which forecasts are read, and a stale owner would read the wrong ones.
        GenericValue facility = EntityQuery.use(delegator).from("Facility").where("facilityId", facilityId).queryOne();
        String ownerPartyId = facility == null ? null : facility.getString("ownerPartyId");
        if (UtilValidate.isNotEmpty(ownerPartyId)) {
            for (GenericValue forecast : EntityQuery.use(delegator).from("SalesForecast")
                    .where("organizationPartyId", ownerPartyId).orderBy("salesForecastId").queryList()) {
                if (!isOpen(delegator, forecast, now)) {
                    continue;
                }
                for (GenericValue detail : EntityQuery.use(delegator).from("SalesForecastDetail")
                        .where("salesForecastId", forecast.getString("salesForecastId"), "facilityId", null)
                        .orderBy("salesForecastDetailId").queryList()) {
                    if (hasProductAndQuantity(detail)) {
                        withoutFacility.add(detail);
                    }
                }
            }
        }
        return new MrpForecastLines(planned, withoutFacility);
    }

    /** The lines to plan at the run's facility, by forecast and line. */
    public List<Line> planned() {
        return planned;
    }

    /**
     * One message for each line without a facility, saying it was not planned. Each is also written to the server
     * log, because a run started from the Run MRP screen runs as a job, and a job's messages are not kept.
     *
     * @param locale the locale of the run's messages
     * @return the messages, by forecast and line
     */
    public List<String> messages(Locale locale) {
        List<String> messages = new ArrayList<>();
        for (GenericValue detail : withoutFacility) {
            String message = UtilProperties.getMessage(RESOURCE, "ManufacturingMrpSalesForecastLineNoFacility",
                    UtilMisc.toMap("salesForecastId", detail.getString("salesForecastId"),
                            "salesForecastDetailId", detail.getString("salesForecastDetailId"),
                            "productId", detail.getString("productId")), locale);
            Debug.logWarning(message, MODULE);
            messages.add(message);
        }
        return messages;
    }

    /** Whether the forecast can still be consumed: it has no period, or its period has not ended before now. */
    private static boolean isOpen(Delegator delegator, GenericValue forecast, Timestamp now)
            throws GenericEntityException {
        if (forecast == null) {
            return false;
        }
        GenericValue period = periodOf(delegator, forecast);
        Timestamp thruDate = period == null ? null : period.getTimestamp("thruDate");
        return thruDate == null || !thruDate.before(now);
    }

    /** The forecast's period, or null when it has none. */
    private static GenericValue periodOf(Delegator delegator, GenericValue forecast) throws GenericEntityException {
        if (UtilValidate.isEmpty(forecast.getString("customTimePeriodId"))) {
            return null;
        }
        return EntityQuery.use(delegator).from("CustomTimePeriod")
                .where("customTimePeriodId", forecast.getString("customTimePeriodId")).cache(true).queryOne();
    }

    /** The test the Constrained run plans a line by: a product, and a quantity above zero. */
    private static boolean hasProductAndQuantity(GenericValue detail) {
        BigDecimal quantity = detail.getBigDecimal("quantity");
        return UtilValidate.isNotEmpty(detail.getString("productId")) && quantity != null
                && quantity.compareTo(BigDecimal.ZERO) > 0;
    }
}
