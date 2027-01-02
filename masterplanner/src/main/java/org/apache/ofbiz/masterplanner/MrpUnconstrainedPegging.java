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
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ofbiz.base.util.UtilFormatOut;
import org.apache.ofbiz.masterplanner.MrpPegging.PegRow;

/**
 * The {@code RequirementPegging} rows of an Unconstrained run: which demands each requirement the classic engine
 * proposes ends up serving.
 *
 * <p>The classic engine nets one product at a time over its MRP events in date order, and an event merges every demand
 * of its product, date and type, so the demands behind a requirement cannot be read back from the events. This follows
 * the same netting alongside it, demand by demand: stock above the minimum serves the earliest demand first, a
 * requirement serves what stock could not, then the minimum stock it restores, and its reorder surplus serves the later
 * demands it covers. It only records: every quantity and date of the plan stays the classic engine's own.</p>
 */
public final class MrpUnconstrainedPegging {

    /** The type a minimum stock top-up is pegged as; it names no demand. */
    static final String MIN_STOCK = "REQUIRED_MRP";
    /** The type of the component demand the classic engine writes for the orders it proposes. */
    static final String COMPONENT_DEMAND = "MRP_REQUIREMENT";
    private static final int QTY_SCALE = 6;
    private static final int SEQ_ID_DIGITS = 5;

    private MrpUnconstrainedPegging() {
    }

    /**
     * A demand, or the share of one a component carries, waiting in a merged MRP event. A slice without identity is
     * quantity no demand stands behind - a parent's surplus going to stock - which is netted like any other but pegs
     * nothing.
     */
    public static final class Slice {
        private final Map<String, Object> identity;
        private final String mrpEventTypeId;
        private final Timestamp idealRequiredByDate;
        private final String parentRequirementId;
        private final String demandKey;
        private long planningSequenceNum;
        private BigDecimal open;

        Slice(Map<String, Object> identity, String mrpEventTypeId, Timestamp idealRequiredByDate,
                String parentRequirementId, String demandKey, long planningSequenceNum, BigDecimal quantity) {
            this.identity = identity;
            this.mrpEventTypeId = mrpEventTypeId;
            this.idealRequiredByDate = idealRequiredByDate;
            this.parentRequirementId = parentRequirementId;
            this.demandKey = demandKey;
            this.planningSequenceNum = planningSequenceNum;
            this.open = quantity;
        }

        /** Whether a peg can name this slice's demand. */
        boolean isPegged() {
            return identity != null;
        }

        /** Takes part of this slice off as a slice of its own, for the same demand. */
        Slice split(BigDecimal quantity) {
            open = open.subtract(quantity);
            return new Slice(identity, mrpEventTypeId, idealRequiredByDate, parentRequirementId, demandKey,
                    planningSequenceNum, quantity);
        }

        BigDecimal getOpen() {
            return open;
        }

        /** One field of the demand's identity, such as its orderId; null for a slice that pegs nothing. */
        Object identityValue(String field) {
            return identity == null ? null : identity.get(field);
        }

        String getMrpEventTypeId() {
            return mrpEventTypeId;
        }

        String getParentRequirementId() {
            return parentRequirementId;
        }

        long getPlanningSequenceNum() {
            return planningSequenceNum;
        }
    }

    /** A component demand the classic engine wrote for a proposed order, as {@code processBomComponent} writes it. */
    public record ComponentDemand(String productId, Timestamp eventDate, BigDecimal quantity) {
    }

    /**
     * The demands of one Unconstrained run, kept by the merged MRP event they are in, so the netting can tell which
     * demands an event holds. Filled while the events are written: the run's own demands first, then, level by level,
     * the component shares of the orders it proposes.
     */
    public static final class Ledger {
        private final Map<String, LinkedList<Slice>> byEvent = new HashMap<>();
        private long lastSequence;

        /** A demand of the run's own: a sales order line, the components of a production run, or a forecast line. */
        public void addDemand(String productId, Timestamp eventDate, String mrpEventTypeId, BigDecimal quantity,
                Map<String, Object> identity) {
            if (quantity == null || quantity.signum() <= 0) {
                return;
            }
            add(productId, eventDate, mrpEventTypeId, new Slice(identity, mrpEventTypeId, eventDate, null,
                    mrpEventTypeId + identity, 0, quantity));
        }

        void add(String productId, Timestamp eventDate, String eventTypeId, Slice slice) {
            byEvent.computeIfAbsent(key(productId, eventDate, eventTypeId), k -> new LinkedList<>()).add(slice);
        }

        /**
         * The demands behind a demand event of this quantity, in the order they were written. The last is split when
         * the event holds less of it - two events whose dates the database tells apart but the key does not - and any
         * quantity no demand was written for, such as a minimum stock marker's, is a slice that pegs nothing. Each
         * demand is numbered the first time it is netted, which is the order the run planned it in.
         */
        public List<Slice> take(String productId, Timestamp eventDate, String eventTypeId, BigDecimal quantity) {
            List<Slice> taken = new LinkedList<>();
            LinkedList<Slice> waiting = byEvent.getOrDefault(key(productId, eventDate, eventTypeId), new LinkedList<>());
            BigDecimal left = quantity;
            while (left.signum() > 0 && !waiting.isEmpty()) {
                Slice next = waiting.getFirst();
                if (next.isPegged() && next.planningSequenceNum == 0) {
                    next.planningSequenceNum = ++lastSequence;
                }
                if (next.open.compareTo(left) <= 0) {
                    taken.add(waiting.removeFirst());
                    left = left.subtract(next.open);
                } else {
                    taken.add(next.split(left));
                    left = BigDecimal.ZERO;
                }
            }
            if (left.signum() > 0) {
                taken.add(new Slice(null, eventTypeId, eventDate, null, null, 0, left));
            }
            return taken;
        }

        long nextSequence() {
            return ++lastSequence;
        }

        private static String key(String productId, Timestamp eventDate, String eventTypeId) {
            return productId + "|" + (eventDate == null ? "" : eventDate.getTime()) + "|" + eventTypeId;
        }
    }

    /** Stock held above the minimum: on hand or received, or the surplus of a proposed order. */
    private static final class Source {
        private final OrderPegs order;
        private BigDecimal quantity;

        Source(OrderPegs order, BigDecimal quantity) {
            this.order = order;
            this.quantity = quantity;
        }
    }

    /**
     * The classic netting of one product, demand by demand: what is held above the minimum serves demands first come,
     * a requirement serves what that could not, then the minimum stock it restores, and the rest of it - its reorder
     * surplus - serves the later demands it covers, first come.
     */
    public static final class Netting {
        private final String productId;
        private final BigDecimal minimumStock;
        private final Timestamp now;
        private final Ledger ledger;
        private final LinkedList<Source> sources = new LinkedList<>();
        /** The minimum stock still to restore: how far stock is below the minimum with no demand behind it. */
        private BigDecimal belowMinimum = BigDecimal.ZERO;
        private final List<Slice> unserved = new LinkedList<>();

        public Netting(String productId, BigDecimal onHand, BigDecimal minimumStock, Timestamp now, Ledger ledger) {
            this.productId = productId;
            this.minimumStock = minimumStock == null ? BigDecimal.ZERO : minimumStock;
            this.now = now;
            this.ledger = ledger;
            BigDecimal above = (onHand == null ? BigDecimal.ZERO : onHand).subtract(this.minimumStock);
            if (above.signum() > 0) {
                sources.add(new Source(null, above));
            } else {
                belowMinimum = above.negate();
            }
        }

        /** A demand event: its demands take what is held above the minimum, oldest first. */
        public void demand(List<Slice> slices) {
            for (Slice slice : slices) {
                BigDecimal need = slice.open;
                while (need.signum() > 0 && !sources.isEmpty()) {
                    Source source = sources.getFirst();
                    BigDecimal taken = need.min(source.quantity);
                    if (source.order != null) {
                        source.order.serve(slice, taken);
                    }
                    source.quantity = source.quantity.subtract(taken);
                    if (source.quantity.signum() <= 0) {
                        sources.removeFirst();
                    }
                    need = need.subtract(taken);
                }
                if (need.signum() > 0) {
                    unserved.add(need.compareTo(slice.open) == 0 ? slice : slice.split(need));
                }
            }
        }

        /** A receipt: it serves what nothing has yet, then restores the minimum, and the rest is held above it. */
        public void supply(BigDecimal quantity) {
            BigDecimal left = quantity;
            for (Iterator<Slice> it = unserved.iterator(); it.hasNext() && left.signum() > 0;) {
                Slice slice = it.next();
                BigDecimal served = slice.open.min(left);
                slice.open = slice.open.subtract(served);
                left = left.subtract(served);
                if (slice.open.signum() <= 0) {
                    it.remove();
                }
            }
            BigDecimal restoring = left.min(belowMinimum);
            belowMinimum = belowMinimum.subtract(restoring);
            left = left.subtract(restoring);
            if (left.signum() > 0) {
                sources.add(new Source(null, left));
            }
        }

        /**
         * The requirement the classic engine raises here: it serves the demands nothing else has, then the minimum
         * stock it restores, and holds the rest for the demands after it.
         */
        public OrderPegs order(BigDecimal quantity) {
            OrderPegs pegs = new OrderPegs(productId, quantity);
            BigDecimal left = quantity;
            for (Iterator<Slice> it = unserved.iterator(); it.hasNext() && left.signum() > 0;) {
                Slice slice = it.next();
                BigDecimal served = slice.open.min(left);
                pegs.serve(slice, served);
                slice.open = slice.open.subtract(served);
                left = left.subtract(served);
                if (slice.open.signum() <= 0) {
                    it.remove();
                }
            }
            BigDecimal restored = left.min(belowMinimum);
            if (restored.signum() > 0) {
                pegs.serve(new Slice(Collections.emptyMap(), MIN_STOCK, now, null, MIN_STOCK + "|" + productId,
                        ledger.nextSequence(), restored), restored);
                belowMinimum = belowMinimum.subtract(restored);
                left = left.subtract(restored);
            }
            if (left.signum() > 0) {
                sources.add(new Source(pegs, left));
            }
            return pegs;
        }

        /** The stock the classic engine would show at this point, from what the netting holds. */
        BigDecimal stock() {
            BigDecimal stock = minimumStock.subtract(belowMinimum);
            for (Source source : sources) {
                stock = stock.add(source.quantity);
            }
            for (Slice slice : unserved) {
                stock = stock.subtract(slice.open);
            }
            return stock;
        }
    }

    /** One demand's share of a proposed order. */
    record Allocation(Slice slice, BigDecimal quantity) {
    }

    /** What one proposed order serves: each demand's share of it, in the order they took it. */
    public static final class OrderPegs {
        private final String productId;
        private final BigDecimal quantity;
        private final List<Allocation> allocations = new LinkedList<>();
        private boolean made;
        private String leadTimeCalendarId;

        OrderPegs(String productId, BigDecimal quantity) {
            this.productId = productId;
            this.quantity = quantity;
        }

        /**
         * Says how the order is supplied, for the constraint its lateness records: a made order is held back by its
         * production lead time, a bought one by its supplier's lead time.
         *
         * @param isMade whether the order is made rather than bought
         * @param calendarId the calendar a bought order's lead time is walked through, null when there is none
         * @return these pegs
         */
        public OrderPegs suppliedBy(boolean isMade, String calendarId) {
            this.made = isMade;
            this.leadTimeCalendarId = calendarId;
            return this;
        }

        void serve(Slice slice, BigDecimal served) {
            if (slice.isPegged() && served.signum() > 0) {
                allocations.add(new Allocation(slice, served));
            }
        }

        List<Allocation> getAllocations() {
            return allocations;
        }

        /**
         * Adds to the ledger the component demand this order's explosion wrote, shared among the demands the order
         * serves in proportion to their shares of it, so the component's requirement pegs the same demands one level
         * down. What the order holds for no demand - its surplus - passes down as quantity that pegs nothing.
         *
         * @param requirementId the requirement raised for this order, the components' parent; when none was raised -
         *        a product the facility does not stock - each share keeps the parent its demand had above
         */
        public void addComponentShares(Ledger ledger, ComponentDemand component, String requirementId) {
            if (component.quantity() == null || component.quantity().signum() <= 0
                    || quantity == null || quantity.signum() <= 0) {
                return;
            }
            List<Slice> shares = new LinkedList<>();
            BigDecimal shared = BigDecimal.ZERO;
            for (Allocation allocation : allocations) {
                BigDecimal share = component.quantity().multiply(allocation.quantity())
                        .divide(quantity, QTY_SCALE, RoundingMode.HALF_UP);
                Slice demand = allocation.slice();
                shares.add(new Slice(demand.identity, demand.mrpEventTypeId, component.eventDate(),
                        requirementId != null ? requirementId : demand.parentRequirementId, demand.demandKey,
                        demand.planningSequenceNum, share));
                shared = shared.add(share);
            }
            BigDecimal rest = component.quantity().subtract(shared);
            if (rest.signum() < 0 && !shares.isEmpty()) {
                Slice last = shares.get(shares.size() - 1);
                last.open = last.open.add(rest);
            } else if (rest.signum() > 0) {
                shares.add(new Slice(null, COMPONENT_DEMAND, component.eventDate(), null, null, 0, rest));
            }
            for (Slice share : shares) {
                ledger.add(component.productId(), component.eventDate(), COMPONENT_DEMAND, share);
            }
        }
    }

    /**
     * The pegging rows of one requirement the run proposed: one per demand it serves, numbered from 1, with the shares
     * a demand took from it added up.
     *
     * <p>The Unconstrained run plans with unlimited capacity and proposes the whole of every need, so no row is short.
     * A row is late when the requirement, having to start before the run, is available only after the demand's own
     * date; then its constraint is its production lead time when it is made, or its supplier's lead time when it is
     * bought, as nothing else can hold an Unconstrained requirement back. The minimum stock has no date of its own and
     * is never late. A demand's first late row in the run - the level nearest the demand, as the levels are pegged from
     * the top - carries its primary constraint.</p>
     *
     * @param requiredByDate when the requirement is needed, as the classic engine dates it
     * @param requirementStartDate when it must start, as the classic engine schedules it
     * @param primaryTaken the demands already given a primary constraint in this run, to which this adds
     */
    public static List<PegRow> rowsFor(String requirementId, OrderPegs pegs, String mrpId, Timestamp requiredByDate,
            Timestamp requirementStartDate, Timestamp now, Set<String> primaryTaken) {
        long delay = requirementStartDate != null && requirementStartDate.before(now)
                ? now.getTime() - requirementStartDate.getTime() : 0L;
        Timestamp available = requiredByDate == null ? null : new Timestamp(requiredByDate.getTime() + delay);
        Map<String, Allocation> byDemand = new LinkedHashMap<>();
        for (Allocation allocation : pegs.getAllocations()) {
            Slice slice = allocation.slice();
            String key = slice.demandKey + "|" + slice.parentRequirementId;
            Allocation same = byDemand.get(key);
            byDemand.put(key, same == null ? allocation
                    : new Allocation(earlier(same.slice(), slice), same.quantity().add(allocation.quantity())));
        }
        List<PegRow> rows = new LinkedList<>();
        int seq = 0;
        for (Allocation allocation : byDemand.values()) {
            Slice slice = allocation.slice();
            boolean late = !MIN_STOCK.equals(slice.mrpEventTypeId) && available != null
                    && slice.idealRequiredByDate != null && available.after(slice.idealRequiredByDate);
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("requirementId", requirementId);
            fields.put("peggingSeqId", UtilFormatOut.formatPaddedNumber(++seq, SEQ_ID_DIGITS));
            fields.put("mrpId", mrpId);
            fields.put("mrpEventTypeId", slice.mrpEventTypeId);
            fields.putAll(slice.identity);
            fields.put("parentRequirementId", slice.parentRequirementId);
            fields.put("quantity", allocation.quantity());
            fields.put("idealRequiredByDate", slice.idealRequiredByDate);
            fields.put("isLate", late ? "Y" : "N");
            fields.put("isShort", "N");
            fields.put("planningSequenceNum", slice.planningSequenceNum > 0 ? slice.planningSequenceNum : null);
            PegRow row = new PegRow(fields, new LinkedList<>());
            if (late) {
                MrpConstraint heldBackBy = pegs.made ? MrpConstraint.productionLeadTime(pegs.productId, null)
                        : MrpConstraint.leadTime(pegs.productId, pegs.leadTimeCalendarId);
                row.addConstraint(heldBackBy, primaryTaken.add(slice.demandKey));
            }
            rows.add(row);
        }
        return rows;
    }

    /** Of two slices of one demand, the one needed first, whose date the merged row keeps. */
    private static Slice earlier(Slice a, Slice b) {
        if (a.idealRequiredByDate == null) {
            return b;
        }
        return b.idealRequiredByDate != null && b.idealRequiredByDate.before(a.idealRequiredByDate) ? b : a;
    }
}
