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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.util.EntityQuery;

/**
 * The substitutes a Constrained run may use (OFBIZ-13794): ProductAssoc rows of type PRODUCT_SUBSTITUTE in force on the
 * run's date, productId the component and productIdTo the substitute, for the components the facility stocks.
 */
public final class MrpSubstitutes {

    /** A row left out because its quantity is zero or less, which would draw nothing or a negative quantity. */
    public record Ignored(String productId, String productIdTo, BigDecimal quantity) { }

    /** Each component's substitutes in the order they are tried, and the rows left out. */
    public record Loaded(Map<String, List<MrpSubstitution.Substitute>> byComponent, List<Ignored> ignored) { }

    private MrpSubstitutes() {
    }

    /**
     * Reads the rows in force once per run. Every row of the type is read and filtered here rather than queried per
     * component, so a facility stocking thousands of products costs one query.
     */
    public static Loaded load(Delegator delegator, Set<String> components, Timestamp asOf)
            throws GenericEntityException {
        return fromRows(EntityQuery.use(delegator).from("ProductAssoc")
                .where("productAssocTypeId", "PRODUCT_SUBSTITUTE").filterByDate(asOf).queryList(), components);
    }

    /**
     * Orders and filters the rows: by sequenceNum, rows without one last, then by productIdTo, so a run's choice is
     * reproducible; an empty quantity means one for one; a row substituting a product for itself is dropped.
     */
    static Loaded fromRows(List<? extends Map<String, ? extends Object>> rows, Set<String> components) {
        List<Map<String, ? extends Object>> sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.<Map<String, ? extends Object>, Long>comparing(row -> (Long) row.get("sequenceNum"),
                Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(row -> (String) row.get("productIdTo")));
        Map<String, List<MrpSubstitution.Substitute>> byComponent = new LinkedHashMap<>();
        List<Ignored> ignored = new ArrayList<>();
        for (Map<String, ? extends Object> row : sorted) {
            String component = (String) row.get("productId");
            String substitute = (String) row.get("productIdTo");
            if (!components.contains(component) || component.equals(substitute)) {
                continue;
            }
            BigDecimal quantity = (BigDecimal) row.get("quantity");
            if (quantity != null && quantity.signum() <= 0) {
                ignored.add(new Ignored(component, substitute, quantity));
                continue;
            }
            byComponent.computeIfAbsent(component, key -> new ArrayList<>()).add(new MrpSubstitution.Substitute(
                    substitute, quantity == null ? BigDecimal.ONE : quantity));
        }
        return new Loaded(byComponent, ignored);
    }
}
