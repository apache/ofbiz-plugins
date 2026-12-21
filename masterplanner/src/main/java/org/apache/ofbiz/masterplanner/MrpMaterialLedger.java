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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory, run-scoped material availability ledger for the order-based constrained MRP engine — the
 * material twin of {@link MrpCapacityLedger}.
 *
 * <p>Holds, per product, the currently-available quantity that can be consumed <b>without</b> making or
 * buying more: seeded from on-hand quantity plus firm scheduled receipts (approved POs, in-progress
 * production output, on-hand intermediates). As demands are planned in priority order, each order
 * {@link #allocate}s what it can; a shortfall (granted &lt; requested) is a material bottleneck that sizes the
 * finished good down. Producing an intermediate can {@link #credit} supply back for later demands.</p>
 *
 * <p>Pure with respect to the OFBiz container — no entity engine, {@code BigDecimal} arithmetic only — so it
 * is unit-testable without a database. Single-threaded; one instance per {@code executeConstrainedMrp} call.</p>
 */
public final class MrpMaterialLedger {

    /** productId -> quantity on hand and free to consume at any time (never negative). */
    private final Map<String, BigDecimal> available = new HashMap<>();
    /**
     * productId -> firm supply already ordered but not yet on site, each with the moment it lands. Kept apart
     * from on-hand stock because it can only be netted against demand due at or after it arrives: a purchase
     * order landing next Friday cannot cover an operation starting on Monday. Insertion-ordered so a run's
     * arithmetic is reproducible.
     */
    private final Map<String, List<ScheduledReceipt>> scheduled = new LinkedHashMap<>();

    /**
     * Seed (or replace) a product's initial available quantity. Negative or null is treated as zero.
     */
    public void register(String productId, BigDecimal initialAvailable) {
        BigDecimal value = (initialAvailable != null && initialAvailable.compareTo(BigDecimal.ZERO) > 0)
                ? initialAvailable : BigDecimal.ZERO;
        available.put(productId, value);
    }

    /** @return the product's quantity on hand right now, ignoring supply still in transit (zero if untracked). */
    public BigDecimal available(String productId) {
        return available.getOrDefault(productId, BigDecimal.ZERO);
    }

    /**
     * Everything a demand can be netted against: stock on hand plus every firm receipt in the horizon,
     * whenever it lands.
     *
     * <p>Supply arriving after the moment a level would have liked to start still counts. Refusing it would
     * make the plan order the same material twice — once as the existing purchase order or production run, and
     * again as a fresh requirement — so the late supply is netted and raised as an exception instead. The lateness
     * is carried by {@link Allocation#getLatestArrivalDate()}, which pushes the consuming level out to the arrival
     * and flags it, rather than by pretending the supply does not exist.</p>
     */
    public BigDecimal availableWithFirmSupply(String productId) {
        return available(productId).add(allScheduled(productId));
    }

    /** Total firm scheduled receipts for a product across the planning horizon. */
    public BigDecimal allScheduled(String productId) {
        BigDecimal total = BigDecimal.ZERO;
        for (ScheduledReceipt receipt : scheduled.getOrDefault(productId, List.of())) {
            total = total.add(receipt.quantity);
        }
        return total;
    }

    /**
     * Stock on hand plus the firm receipts landing at or before the moment: what can be drawn for a need at that
     * moment without waiting for anything later. A substitute is offered only this much, so a substitution never
     * delays the level it covers (OFBIZ-13794).
     *
     * @param by the moment of the need; null counts every receipt in the horizon
     */
    public BigDecimal availableBy(String productId, Timestamp by) {
        BigDecimal total = available(productId);
        for (ScheduledReceipt receipt : scheduled.getOrDefault(productId, List.of())) {
            if (by == null || !receipt.availableFrom.after(by)) {
                total = total.add(receipt.quantity);
            }
        }
        return total;
    }

    /**
     * Record firm supply that is already ordered and will land at a known moment — an approved purchase order,
     * or the output of a production run already on the floor. It is netted against demand from that moment on,
     * exactly as on-hand stock is from the start of the run.
     */
    public void scheduleReceipt(String productId, BigDecimal quantity, Timestamp availableFrom) {
        if (productId == null || quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        if (availableFrom == null) {
            credit(productId, quantity); // no arrival date to wait for: treat it as already on hand
            return;
        }
        scheduled.computeIfAbsent(productId, k -> new ArrayList<>())
                .add(new ScheduledReceipt(quantity, availableFrom));
    }

    /**
     * The soonest moment at which on-hand stock plus firm arrivals would cover {@code quantity}, or null when
     * even everything scheduled cannot. Null is also returned when stock alone already covers it, since there
     * is then nothing to wait for. This is what lets a level be dated from the arrival that actually releases
     * it rather than from a fresh purchase it does not need to raise.
     */
    public Timestamp coveredFrom(String productId, BigDecimal quantity) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0
                || available(productId).compareTo(quantity) >= 0) {
            return null;
        }
        List<ScheduledReceipt> receipts = new ArrayList<>(scheduled.getOrDefault(productId, List.of()));
        receipts.sort(Comparator.comparing(r -> r.availableFrom));
        BigDecimal running = available(productId);
        for (ScheduledReceipt receipt : receipts) {
            running = running.add(receipt.quantity);
            if (running.compareTo(quantity) >= 0) {
                return receipt.availableFrom;
            }
        }
        return null;
    }

    /**
     * Allocate up to {@code requested} of the product from on-hand stock first, then from firm supply anywhere in
     * the horizon, earliest arrival first. Never over-allocates: on a shortage the granted amount is what was
     * available. Availability never goes negative.
     *
     * @return the recorded {@link Allocation}; {@code getGrantedQuantity()} may be less than {@code requested}
     *         (the difference is the material shortfall that sizes the finished good down)
     */
    public Allocation allocate(String productId, BigDecimal requested) {
        if (requested == null || requested.compareTo(BigDecimal.ZERO) <= 0) {
            return new Allocation(productId, BigDecimal.ZERO, null);
        }
        BigDecimal onHand = available(productId);
        BigDecimal granted = onHand.min(requested).max(BigDecimal.ZERO);
        available.put(productId, onHand.subtract(granted));
        BigDecimal outstanding = requested.subtract(granted);
        Timestamp latestArrival = null;
        if (outstanding.compareTo(BigDecimal.ZERO) > 0) {
            DrawResult draw = drawOnArrivals(productId, outstanding);
            granted = granted.add(draw.taken);
            latestArrival = draw.latestArrival;
        }
        return new Allocation(productId, granted, latestArrival);
    }

    /** Consume up to {@code wanted} from firm scheduled receipts (earliest arrival first), returning amount taken and latest arrival date. */
    private DrawResult drawOnArrivals(String productId, BigDecimal wanted) {
        List<ScheduledReceipt> receipts = scheduled.get(productId);
        if (receipts == null) {
            return new DrawResult(BigDecimal.ZERO, null);
        }
        receipts.sort(Comparator.comparing(r -> r.availableFrom));
        BigDecimal taken = BigDecimal.ZERO;
        Timestamp latestArrival = null;
        for (ScheduledReceipt receipt : receipts) {
            if (taken.compareTo(wanted) >= 0) {
                break;
            }
            if (receipt.quantity.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal take = receipt.quantity.min(wanted.subtract(taken));
            receipt.quantity = receipt.quantity.subtract(take);
            taken = taken.add(take);
            if (latestArrival == null || receipt.availableFrom.after(latestArrival)) {
                latestArrival = receipt.availableFrom;
            }
        }
        return new DrawResult(taken, latestArrival);
    }

    private static final class DrawResult {
        private final BigDecimal taken;
        private final Timestamp latestArrival;

        private DrawResult(BigDecimal taken, Timestamp latestArrival) {
            this.taken = taken;
            this.latestArrival = latestArrival;
        }
    }

    /**
     * Give an allocation back as stock on hand. Meant for an allocation of stock on hand, such as quantity held
     * back for the length of one demand: what it drew from a receipt still on its way would come back as if it had
     * already arrived.
     */
    public void release(Allocation allocation) {
        if (allocation == null || allocation.grantedQuantity.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        available.put(allocation.productId, available(allocation.productId).add(allocation.grantedQuantity));
    }

    /**
     * Add supply back to a product's availability — e.g. an intermediate produced for one demand whose excess
     * (per the make-to-order excess-intermediate rule) can serve later demands this run.
     */
    public void credit(String productId, BigDecimal quantity) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        available.put(productId, available(productId).add(quantity));
    }

    /** Firm supply on its way in: how much lands, and when it can first be consumed. */
    private static final class ScheduledReceipt {
        private BigDecimal quantity;
        private final Timestamp availableFrom;

        private ScheduledReceipt(BigDecimal quantity, Timestamp availableFrom) {
            this.quantity = quantity;
            this.availableFrom = availableFrom;
        }
    }

    /** A recorded material allocation: how much of a product was granted (releasable as a unit) and its latest supply arrival date. */
    public static final class Allocation {
        private final String productId;
        private final BigDecimal grantedQuantity;
        private final Timestamp latestArrivalDate;

        Allocation(String productId, BigDecimal grantedQuantity, Timestamp latestArrivalDate) {
            this.productId = productId;
            this.grantedQuantity = grantedQuantity;
            this.latestArrivalDate = latestArrivalDate;
        }

        public String getProductId() {
            return productId;
        }

        public BigDecimal getGrantedQuantity() {
            return grantedQuantity;
        }

        public Timestamp getLatestArrivalDate() {
            return latestArrivalDate;
        }
    }
}
