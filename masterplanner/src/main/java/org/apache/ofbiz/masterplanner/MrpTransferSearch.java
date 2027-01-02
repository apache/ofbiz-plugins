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
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.apache.ofbiz.base.util.UtilMisc;

/**
 * One shortfall's sourcing decision at one destination (design §7.7, §7.8, §7.20–7.21, §8.4–8.5).
 *
 * <p>Three passes over the destination's own candidates. In time first: the first candidate that can spare the
 * whole shortfall early enough to arrive by the need date supplies it. Then the earliest late arrival inside the
 * horizon, equal arrivals to the one listed first. Then, when the destination's rule sends the remainder to a
 * source, the whole shortfall goes to a source as a residual - unless the destination's candidates come from its own
 * facility lanes, which never send one, so a residual never starts a chain; otherwise — or with no candidate — it is
 * made or bought at the destination. A candidate is never asked for part, and a transfer is never compared with
 * buying. A source whose rule does not plan transfer requirements is no candidate in any pass.</p>
 *
 * <p>Which source a residual goes to (decision 2026-10-09, item 11): the candidates are asked again in lane order,
 * and one qualifies when its spare covers every part of the product's bill of materials at every level - the product
 * itself and each sub-assembly netted first, only what is still missing exploded into its own parts, nothing bought
 * or transferred for it. It is timed as a transfer is: its parts are ready on the first date all of them can be
 * spared, it is made by its routing's estimate from then, and it ships no earlier than it must leave; the first
 * candidate that delivers in time takes it, else the one that delivers earliest, Late. The parts counted are claimed
 * on the source, so no later request in the run counts them again. When no candidate qualifies, or the product is
 * bought rather than made, the residual goes to the last candidate that stocks the product and can deliver inside the
 * horizon, which makes or buys what it lacks; what it has of the parts is claimed all the same. So is what a source
 * has of the parts of a residual it already holds from an earlier run ({@link #claimHeldResidualParts}): every
 * residual a source holds claims its parts as well as its product. A source's spare is known here only up to the
 * demand on its books: what its own plan will later explode for its own orders is not, so a part counted as spare
 * may still be bought.</p>
 *
 * <p>Dates: the need date is the demand's own, or the run's moment when the demand is undated or already overdue;
 * the ideal ship date is the need date walked back through the source's legs (days-to-ship, then carriage); the ship
 * date is the first date from then, and never before the run, on which the source can spare all of it; the arrival
 * is the ship date walked forward by the same legs, and the transfer is late when it arrives after the need date.
 * What a transfer or residual takes is claimed on the source's profile at once, so the next shortfall in the run
 * sees what is left - whichever needs it first: a claim made earlier in the run counts against a later request
 * whatever the two ship dates, so the same stock is never promised twice.</p>
 *
 * <p>Where the destination's rule honours the planning time fences ({@link #honourTransferFences}), nothing ships
 * from a source before the end of the transfer fence of its lane into this destination: its ideal ship date is held
 * to it, and so is the ship date of a residual made from its spare.</p>
 */
public final class MrpTransferSearch {

    /** What each source can spare; null when the source does not stock the product (§7.4). */
    public interface Sources {
        /** The source's profile for the product, the same object for every call in the run; null when not stocked. */
        MrpSourceProfile profile(String sourceFacilityId, String productId);

        /**
         * Whether the source plans transfer requirements under its own rule. One whose ladder does not name
         * {@code TRANSFER_REQ_REQ} would drop a transfer requirement on it unplanned, so it is neither a transfer
         * nor a residual candidate. Yes by default: a source without a ladder plans every type.
         */
        default boolean plansTransferRequirements(String sourceFacilityId) {
            return true;
        }

        /**
         * Claims a part a residual will be made from at its source, so no later request in the run counts it again.
         * On the source's profile by default; a run planning several facilities also keeps it for those planned later.
         */
        default void claimComponent(String sourceFacilityId, String productId, Timestamp date, BigDecimal quantity) {
            MrpSourceProfile profile = profile(sourceFacilityId, productId);
            if (profile != null) {
                profile.claim(date, quantity);
            }
        }
    }

    /**
     * One product of a bill of materials at one unit of the product a residual is for: depth 0 is that product, every
     * other part names the parent it goes into. One part per product, as the planner explodes it.
     *
     * @param productId the part
     * @param parentProductId the part it goes into; null for the product itself
     * @param depth how deep it sits; a part used at several depths sits at the deepest
     * @param perRootUnit how many of it one unit of the product needs, through every level above it
     * @param made whether it is made from parts of its own; one that is not is bought, and only spare can cover it
     */
    public record Part(String productId, String parentProductId, int depth, BigDecimal perRootUnit, boolean made) { }

    /**
     * How a product is made, for deciding which source can make a residual from its spare (decision 2026-10-09,
     * item 11). Read from the structure the planner already holds for the run, so asking is a lookup.
     */
    public interface Making {
        /** The product's bill of materials, the product itself included at depth 0; empty when it is unknown. */
        List<Part> parts(String productId);

        /** When making the quantity of a made product ends if started at {@code start}, as its routing estimates. */
        Timestamp madeBy(String productId, BigDecimal quantity, Timestamp start);
    }

    /** Making for a search that knows no bill of materials: every product is bought, so a residual goes last. */
    private static final Making NOTHING_MADE = new Making() {
        @Override
        public List<Part> parts(String productId) {
            return Collections.emptyList();
        }

        @Override
        public Timestamp madeBy(String productId, BigDecimal quantity, Timestamp start) {
            return start;
        }
    };

    /**
     * The source's outbound legs: its days-to-ship, and a walk through its SHIPPING calendar (§8.1–8.2), or, where it
     * has none, through the calendar the product's days to ship are counted in (decision 2026-10-14, A).
     */
    public interface Legs {
        /** Whole days the source takes to get the product out of the door; zero when none is recorded. */
        int daysToShip(String sourceFacilityId, String productId);

        /**
         * The ship date for an arrival on {@code from}: the transit and the days to ship walked back, through the
         * source's SHIPPING calendar, or, where it has none, the transit in calendar days and the days to ship
         * through the product's calendar.
         */
        Timestamp back(String sourceFacilityId, String productId, Timestamp from, int shipDays, int transitDays);

        /** The arrival for a ship date on {@code from}: the same legs walked forward, days to ship first. */
        Timestamp forward(String sourceFacilityId, String productId, Timestamp from, int shipDays, int transitDays);
    }

    /**
     * How a shortfall is answered: a transfer of stock the source can spare, a residual its source is asked to plan,
     * or neither, so it is made or bought at the destination as without transfers.
     */
    public enum Kind { TRANSFER, RESIDUAL, MAKE_OR_BUY }

    /** The outcome for one shortfall: a transfer, a residual, or make-or-buy at the destination. */
    public static final class Decision {
        private final Kind kind;
        private final String sourceFacilityId;
        private final BigDecimal quantity;
        private final Timestamp shipDate;
        private final Timestamp arrivalDate;
        private final Timestamp neededBy;
        private final boolean late;
        private final MrpTimeFence.Fence timeFence;
        private final boolean lateWithoutFence;

        private Decision(Kind kind, String sourceFacilityId, BigDecimal quantity, Timestamp shipDate,
                Timestamp arrivalDate, Timestamp neededBy, boolean late) {
            this(kind, sourceFacilityId, quantity, shipDate, arrivalDate, neededBy, late, null, late);
        }

        private Decision(Kind kind, String sourceFacilityId, BigDecimal quantity, Timestamp shipDate,
                Timestamp arrivalDate, Timestamp neededBy, boolean late, MrpTimeFence.Fence timeFence,
                boolean lateWithoutFence) {
            this.kind = kind;
            this.sourceFacilityId = sourceFacilityId;
            this.quantity = quantity;
            this.shipDate = shipDate;
            this.arrivalDate = arrivalDate;
            this.neededBy = neededBy;
            this.late = late;
            this.timeFence = timeFence;
            this.lateWithoutFence = lateWithoutFence;
        }

        static Decision makeOrBuy() {
            return new Decision(Kind.MAKE_OR_BUY, null, null, null, null, null, false);
        }

        /** Whether the shortfall is transferred, sent to its source as a residual, or made or bought here. */
        public Kind getKind() {
            return kind;
        }

        /** The facility asked to supply it; null for make-or-buy. */
        public String getSourceFacilityId() {
            return sourceFacilityId;
        }

        /** The whole shortfall: a source is never asked for part of it. */
        public BigDecimal getQuantity() {
            return quantity;
        }

        /** When the goods leave the source, never before the run. */
        public Timestamp getShipDate() {
            return shipDate;
        }

        /** When the goods reach the destination: the ship date walked forward by the source's legs. */
        public Timestamp getArrivalDate() {
            return arrivalDate;
        }

        /** The date the destination needs the goods by, the run's moment for an overdue or undated demand. */
        public Timestamp getNeededBy() {
            return neededBy;
        }

        /** Whether the goods arrive after they are needed. */
        public boolean isLate() {
            return late;
        }

        /**
         * Whether the transfer held the need back, which the pegging records as a {@link MrpConstraint#TRANSFER}
         * constraint (decision 2026-10-28, ruling 7): a residual, which no source could spare whole in time, or a
         * transfer arriving after the need. Make-or-buy never is: with no lane, or none whose source could cover it,
         * the level is made or bought here, and what limits that is its constraint.
         */
        public boolean heldBack() {
            return kind == Kind.RESIDUAL || (kind == Kind.TRANSFER && late);
        }

        /**
         * The lane's transfer time fence when it moved the ship date later than it would have been without it;
         * null when it did not, or the destination's rule does not honour the fences.
         */
        public MrpTimeFence.Fence getTimeFence() {
            return timeFence;
        }

        /**
         * Whether the transfer would have held the need back without the source's time fence too: a residual, or a
         * transfer whose arrival without the fence would already be after the need. As {@link #heldBack()} where no
         * fence moved it.
         */
        public boolean heldBackWithoutFence() {
            return kind == Kind.RESIDUAL || (kind == Kind.TRANSFER && lateWithoutFence);
        }
    }

    /** A residual a candidate can make from its spare: the decision, the parts it counts and when they are ready. */
    private record MadeFromSpare(Decision decision, Map<String, BigDecimal> parts, Timestamp partsReady) { }

    /** What a source's spare covers of a bill of materials: parts counted, what each level still makes, when. */
    private record Netting(Map<String, BigDecimal> counted, Map<String, BigDecimal> stillToMake, Timestamp ready,
            boolean covered) { }

    private final String destination;
    private final MrpTransferNetwork network;
    private final Sources sources;
    private final Legs legs;
    private final Timestamp now;
    private final Timestamp horizonEnd;
    private final boolean residualToSource;
    private final Making making;
    private final List<MrpTransferNetwork.Report> reports = new ArrayList<>();
    private final Set<String> reportedPairs = new HashSet<>();
    private final Set<String> reportedNotPlanning = new HashSet<>();
    /** The fence of the lane from each source while the destination's rule honours them; null when it does not. */
    private Function<String, MrpTimeFence.Fence> transferFences;

    /**
     * The search of one destination for one run, so the pairs it has reported are reported once per run.
     *
     * @param destination the facility being planned
     * @param network the run's lanes, which give the destination's candidates in the order to ask them
     * @param sources what each candidate can spare, shared by every shortfall of the run so claims are seen
     * @param legs each source's days-to-ship and shipping calendar
     * @param now the run's start: nothing ships before it
     * @param horizonEnd the end of the planning horizon: nothing arriving after it is a candidate
     * @param residualToSource whether the destination's rule sends what no candidate can cover to a candidate
     */
    public MrpTransferSearch(String destination, MrpTransferNetwork network, Sources sources, Legs legs,
            Timestamp now, Timestamp horizonEnd, boolean residualToSource) {
        this(destination, network, sources, legs, now, horizonEnd, residualToSource, NOTHING_MADE);
    }

    /**
     * As the search above, also told how products are made, so a residual goes to the first candidate that can make
     * it from its own spare components (decision 2026-10-09, item 11).
     *
     * @param making each product's bill of materials and how long making it takes
     */
    public MrpTransferSearch(String destination, MrpTransferNetwork network, Sources sources, Legs legs,
            Timestamp now, Timestamp horizonEnd, boolean residualToSource, Making making) {
        this.destination = destination;
        this.network = network;
        this.sources = sources;
        this.legs = legs;
        this.now = now;
        this.horizonEnd = horizonEnd;
        this.residualToSource = residualToSource;
        this.making = making;
    }

    /**
     * Has the search honour the lanes' transfer time fences, as the destination's rule asks: nothing is shipped from
     * a source, as a transfer or a residual, before the end of its fence.
     *
     * @param fences the fence of the lane from each source, null for a lane with none
     */
    public void honourTransferFences(Function<String, MrpTimeFence.Fence> fences) {
        this.transferFences = fences;
    }

    /** Decides how the shortfall is answered; a transfer or residual is claimed on its source before returning. */
    public Decision decide(String productId, BigDecimal shortfall, Timestamp neededBy) {
        if (shortfall == null || shortfall.signum() <= 0) {
            return Decision.makeOrBuy();
        }
        // The need date the decision is measured against, and the transfer's ideal date: the demand's own date, or
        // the run's moment when it is undated (minimum stock) or already past - nothing can arrive before now.
        Timestamp need = neededBy == null || neededBy.before(now) ? now : neededBy;
        Decision earliestLate = null;
        MrpTransferNetwork.Candidate lateCandidate = null;
        Decision lastDeliverable = null;
        MrpTransferNetwork.Candidate lastCandidate = null;
        for (MrpTransferNetwork.Candidate candidate : network.candidates(destination, productId)) {
            String source = candidate.sourceFacilityId();
            // A source whose rule does not plan transfer requirements is passed over before its documents are read:
            // whatever it could spare, a requirement on it would not be planned there. Said once per source, so the
            // planner sees why a lane is never used.
            if (!sources.plansTransferRequirements(source)) {
                if (reportedNotPlanning.add(source)) {
                    reports.add(new MrpTransferNetwork.Report("ManufacturingMrpTransferSourceNotPlanning",
                            UtilMisc.toMap("facilityId", source, "facilityIdTo", destination)));
                }
                continue;
            }
            MrpSourceProfile profile = sources.profile(source, productId);
            if (profile == null) {
                continue;
            }
            int shipDays = legs.daysToShip(source, productId);
            int transitDays = candidate.transitDays();
            Timestamp unfencedStart = later(walkBack(source, productId, need, shipDays, transitDays), now);
            MrpTimeFence.Fence fence = fenceOf(source);
            Timestamp start = fence == null ? unfencedStart : fence.floor(unfencedStart);
            Timestamp soonest = walkForward(source, productId, start, shipDays, transitDays);
            if (!soonest.after(horizonEnd)) {
                lastDeliverable = new Decision(Kind.RESIDUAL, source, shortfall, start, soonest, need,
                        soonest.after(need), heldBy(fence, unfencedStart), soonest.after(need));
                lastCandidate = candidate;
            }
            Timestamp ship = profile.firstDateToSpare(shortfall, start, horizonEnd);
            if (ship == null) {
                continue;
            }
            Timestamp arrival = walkForward(source, productId, ship, shipDays, transitDays);
            if (arrival.after(horizonEnd)) {
                continue;
            }
            // When the fence moved the earliest date, the date the source could ship without it tells whether the
            // fence is what holds the transfer back, and whether it would have been late anyway.
            Timestamp unfencedShip = start.equals(unfencedStart) ? ship
                    : profile.firstDateToSpare(shortfall, unfencedStart, horizonEnd);
            MrpTimeFence.Fence heldBy = heldBy(fence, unfencedShip);
            boolean lateWithoutFence = heldBy == null ? arrival.after(need)
                    : walkForward(source, productId, unfencedShip, shipDays, transitDays).after(need);
            Decision transfer = new Decision(Kind.TRANSFER, source, shortfall, ship, arrival, need,
                    arrival.after(need), heldBy, lateWithoutFence);
            if (!transfer.isLate()) {
                return taken(transfer, candidate, profile);
            }
            if (earliestLate == null || arrival.before(earliestLate.getArrivalDate())) {
                earliestLate = transfer;
                lateCandidate = candidate;
            }
        }
        if (earliestLate != null) {
            return taken(earliestLate, lateCandidate, sources.profile(earliestLate.getSourceFacilityId(), productId));
        }
        // A destination drawing on its own facility lanes - no product list, no group lane reaching it - never sends
        // a residual, whatever its rule says, so no residual ever starts a chain; what its lanes cannot cover whole
        // is made or bought here, exactly as under MRP_RESID_DEST.
        boolean ownFacilityLanes = network.laneLevel(destination, productId)
                == MrpTransferNetwork.LaneLevel.FACILITY_LANES;
        if (residualToSource && !ownFacilityLanes) {
            Decision madeFromSpare = toFirstThatMakesItFromSpare(productId, shortfall, need);
            if (madeFromSpare != null) {
                return madeFromSpare;
            }
            if (lastDeliverable != null) {
                // The last candidate makes the residual from what it has and buys or transfers the rest; what it
                // has is claimed now, so no later request in the run counts it as spare.
                claimWhatItHas(lastDeliverable.getSourceFacilityId(), productId, shortfall);
                return taken(lastDeliverable, lastCandidate,
                        sources.profile(lastDeliverable.getSourceFacilityId(), productId));
            }
            reports.add(new MrpTransferNetwork.Report("ManufacturingMrpTransferNoCandidate", UtilMisc.toMap(
                    "facilityId", destination, "productId", productId, "quantity", shortfall)));
        }
        return Decision.makeOrBuy();
    }

    /**
     * The residual given to the first candidate, in lane order, that can make it from its own spare and deliver in
     * time, else to the one that delivers earliest, Late; null when none can, or when the product is not made. The
     * candidate chosen has the product and the parts it counts claimed before returning.
     */
    private Decision toFirstThatMakesItFromSpare(String productId, BigDecimal quantity, Timestamp need) {
        List<Part> parts = making.parts(productId);
        if (!isMade(parts)) {
            return null;
        }
        MadeFromSpare earliestLate = null;
        MrpTransferNetwork.Candidate lateCandidate = null;
        for (MrpTransferNetwork.Candidate candidate : network.candidates(destination, productId)) {
            String source = candidate.sourceFacilityId();
            if (!sources.plansTransferRequirements(source) || sources.profile(source, productId) == null) {
                continue;
            }
            MadeFromSpare made = madeFromSpare(candidate, parts, quantity, need);
            if (made == null) {
                continue;
            }
            if (!made.decision().isLate()) {
                return takenFromSpare(made, candidate, productId);
            }
            if (earliestLate == null
                    || made.decision().getArrivalDate().before(earliestLate.decision().getArrivalDate())) {
                earliestLate = made;
                lateCandidate = candidate;
            }
        }
        return earliestLate == null ? null : takenFromSpare(earliestLate, lateCandidate, productId);
    }

    /**
     * Whether the candidate's spare covers every part of the bill of materials ({@link #net}), and when it could
     * deliver: parts ready, then made level by level, then the legs. Null when a bought part is not covered, or when
     * it could deliver only after the horizon.
     */
    private MadeFromSpare madeFromSpare(MrpTransferNetwork.Candidate candidate, List<Part> parts, BigDecimal quantity,
            Timestamp need) {
        String source = candidate.sourceFacilityId();
        List<Part> byDepth = byDepth(parts);
        String productId = byDepth.get(0).productId();
        Netting netting = net(part -> sources.profile(source, part), byDepth, quantity,
                sources.profile(source, productId).spareOn(horizonEnd), now, horizonEnd);
        if (!netting.covered()) {
            return null;
        }
        // The deepest level is made first, each level once the one below it is done; the parts of one level are
        // made side by side.
        Timestamp made = netting.ready();
        for (int depth = byDepth.get(byDepth.size() - 1).depth(); depth >= 0; depth--) {
            Timestamp levelDone = made;
            for (Part part : byDepth) {
                BigDecimal toMake = netting.stillToMake().get(part.productId());
                if (part.depth() == depth && part.made() && toMake.signum() > 0) {
                    levelDone = later(levelDone, making.madeBy(part.productId(), toMake, made));
                }
            }
            made = levelDone;
        }
        int shipDays = legs.daysToShip(source, productId);
        int transitDays = candidate.transitDays();
        Timestamp unfencedShip = later(later(walkBack(source, productId, need, shipDays, transitDays), now), made);
        MrpTimeFence.Fence fence = fenceOf(source);
        Timestamp ship = fence == null ? unfencedShip : fence.floor(unfencedShip);
        Timestamp arrival = walkForward(source, productId, ship, shipDays, transitDays);
        if (arrival.after(horizonEnd)) {
            return null;
        }
        return new MadeFromSpare(new Decision(Kind.RESIDUAL, source, quantity, ship, arrival, need,
                arrival.after(need), heldBy(fence, unfencedShip), arrival.after(need)), netting.counted(),
                netting.ready());
    }

    /**
     * Claims a residual made from spare: the product on its ship date, as every residual, and each part counted
     * below it from the date the parts are ready. The product's own spare is inside the product's claim already.
     */
    private Decision takenFromSpare(MadeFromSpare made, MrpTransferNetwork.Candidate candidate, String productId) {
        String source = candidate.sourceFacilityId();
        for (Map.Entry<String, BigDecimal> part : made.parts().entrySet()) {
            sources.claimComponent(source, part.getKey(), made.partsReady(), part.getValue());
        }
        return taken(made.decision(), candidate, sources.profile(source, productId));
    }

    /**
     * Claims the parts a residual falling back to the last candidate will be made from, as far as that candidate's
     * spare covers them (agreed refinement of decision 2026-10-09, item 11); the rest it buys or transfers. Nothing
     * for a product it buys. Called before the product itself is claimed, so the candidate's own spare of the
     * product is used first.
     */
    private void claimWhatItHas(String source, String productId, BigDecimal quantity) {
        List<Part> parts = making.parts(productId);
        if (!isMade(parts)) {
            return;
        }
        Netting netting = net(part -> sources.profile(source, part), byDepth(parts), quantity,
                sources.profile(source, productId).spareOn(horizonEnd), now, horizonEnd);
        for (Map.Entry<String, BigDecimal> part : netting.counted().entrySet()) {
            sources.claimComponent(source, part.getKey(), netting.ready(), part.getValue());
        }
    }

    /**
     * Claims at a source the parts of the residuals of one product it already holds from earlier runs, which are
     * read as claims on the product (agreed refinement of decision 2026-10-09, item 11), so no request in this run
     * counts those parts as spare. The source uses its own spare of the product first: the held quantity is already
     * claimed on the product's profile, so what it can give them is its spare with that claim put back. The parts of
     * the rest are claimed as far as its spare covers them, from the date they are ready; nothing for a product it
     * buys.
     *
     * @param spareOf the source's profile of a product, null when it does not stock it
     * @param making each product's bill of materials
     * @param productId the product the held residuals are for
     * @param held the quantity they ask for, every unit of it already claimed on the product's profile
     * @param now the run's start
     * @param horizonEnd the end of the planning horizon
     */
    static void claimHeldResidualParts(Function<String, MrpSourceProfile> spareOf, Making making, String productId,
            BigDecimal held, Timestamp now, Timestamp horizonEnd) {
        List<Part> parts = making.parts(productId);
        MrpSourceProfile product = spareOf.apply(productId);
        if (!isMade(parts) || product == null || held == null || held.signum() <= 0) {
            return;
        }
        Netting netting = net(spareOf, byDepth(parts), held, product.spareOn(horizonEnd).add(held), now, horizonEnd);
        for (Map.Entry<String, BigDecimal> part : netting.counted().entrySet()) {
            spareOf.apply(part.getKey()).claim(netting.ready(), part.getValue());
        }
    }

    /**
     * Nets a quantity of a made product through its bill of materials against one source's spare, as the source's
     * own plan nets it: the product takes the spare given for it, and each part below takes its own spare against
     * what its parent still has to make, a made part passing what is still missing down to its own parts. Covered
     * when no bought part is left missing. Every part is netted either way, so what a source has can be claimed even
     * when it is not enough.
     *
     * @param spareOf the source's profile of a product, null when it does not stock it
     * @param byDepth the bill of materials, parents before their parts
     * @param quantity how much of the product is wanted
     * @param productSpare what the source can give of the product itself
     * @return the parts counted below the product, what each level still has to make, and when the parts counted
     *         and the product's own spare are ready
     */
    private static Netting net(Function<String, MrpSourceProfile> spareOf, List<Part> byDepth, BigDecimal quantity,
            BigDecimal productSpare, Timestamp now, Timestamp horizonEnd) {
        Map<String, Part> partById = new HashMap<>();
        Map<String, BigDecimal> stillToMake = new HashMap<>();
        Map<String, BigDecimal> counted = new LinkedHashMap<>();
        Timestamp ready = now;
        boolean covered = true;
        for (Part part : byDepth) {
            partById.put(part.productId(), part);
            boolean root = part.depth() == 0;
            MrpSourceProfile profile = spareOf.apply(part.productId());
            BigDecimal needed = root ? quantity : neededFor(part, partById, stillToMake);
            BigDecimal spare = root ? productSpare : profile == null ? BigDecimal.ZERO : profile.spareOn(horizonEnd);
            BigDecimal taken = needed.min(spare).max(BigDecimal.ZERO);
            if (taken.signum() > 0 && profile != null) {
                // The product's own spare given for held residuals has their claim put back, so its profile may
                // find no date for it; that spare then dates nothing. A part's spare by the horizon's end always
                // has a first date inside it.
                Timestamp spareFrom = profile.firstDateToSpare(taken, now, horizonEnd);
                if (spareFrom != null) {
                    ready = later(ready, spareFrom);
                } else if (!root) {
                    taken = BigDecimal.ZERO;
                }
                if (!root && taken.signum() > 0) {
                    counted.put(part.productId(), taken);
                }
            }
            BigDecimal missing = needed.subtract(taken);
            if (missing.signum() > 0 && !part.made()) {
                covered = false;
            }
            stillToMake.put(part.productId(), part.made() ? missing : BigDecimal.ZERO);
        }
        return new Netting(counted, stillToMake, ready, covered);
    }

    /** What a part's parent still has to make, in the part's own units. */
    private static BigDecimal neededFor(Part part, Map<String, Part> partById, Map<String, BigDecimal> stillToMake) {
        Part parent = partById.get(part.parentProductId());
        BigDecimal parentToMake = stillToMake.getOrDefault(part.parentProductId(), BigDecimal.ZERO);
        BigDecimal perParentUnit = parent == null || parent.perRootUnit().signum() <= 0 ? part.perRootUnit()
                : part.perRootUnit().divide(parent.perRootUnit(), MrpBottleneckSizer.QTY_SCALE + 4,
                        RoundingMode.HALF_UP);
        return parentToMake.multiply(perParentUnit).setScale(MrpBottleneckSizer.QTY_SCALE, RoundingMode.HALF_UP);
    }

    /** Whether the bill of materials is of a product that is made; one bought, or not known, has no parts to count. */
    private static boolean isMade(List<Part> parts) {
        return parts.stream().anyMatch(part -> part.depth() == 0 && part.made());
    }

    private static List<Part> byDepth(List<Part> parts) {
        List<Part> byDepth = new ArrayList<>(parts);
        byDepth.sort(Comparator.comparingInt(Part::depth));
        return byDepth;
    }

    /** What the run reports about this destination's search: pairs used with no transit, residuals kept. */
    public List<MrpTransferNetwork.Report> reports() {
        return Collections.unmodifiableList(reports);
    }

    private Decision taken(Decision decision, MrpTransferNetwork.Candidate candidate, MrpSourceProfile profile) {
        profile.claim(decision.getShipDate(), decision.getQuantity());
        if (!candidate.transitRecorded() && reportedPairs.add(candidate.sourceFacilityId())) {
            reports.add(new MrpTransferNetwork.Report("ManufacturingMrpTransferNoTransit", UtilMisc.toMap(
                    "facilityId", candidate.sourceFacilityId(), "facilityIdTo", destination)));
        }
        return decision;
    }

    /** The lane's transfer time fence while the destination's rule honours the fences; null otherwise. */
    private MrpTimeFence.Fence fenceOf(String source) {
        return transferFences == null ? null : transferFences.apply(source);
    }

    /** The fence when it holds back what would otherwise ship at the moment given; null when it does not. */
    private static MrpTimeFence.Fence heldBy(MrpTimeFence.Fence fence, Timestamp unfencedShip) {
        return fence != null && fence.holdsBack(unfencedShip) ? fence : null;
    }

    private Timestamp walkBack(String source, String productId, Timestamp from, int shipDays, int transitDays) {
        return shipDays + transitDays <= 0 ? from : legs.back(source, productId, from, shipDays, transitDays);
    }

    private Timestamp walkForward(String source, String productId, Timestamp from, int shipDays, int transitDays) {
        return shipDays + transitDays <= 0 ? from : legs.forward(source, productId, from, shipDays, transitDays);
    }

    private static Timestamp later(Timestamp a, Timestamp b) {
        return a.after(b) ? a : b;
    }
}
