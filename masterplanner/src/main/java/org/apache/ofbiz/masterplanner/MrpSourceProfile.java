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
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What one source facility can give a transfer of one product, as the source's own run would serve it (design
 * §7.13–7.14).
 *
 * <p>Within the planning horizon, the demands ahead of a transfer are those the source's rule ranks ahead of
 * transfer requirements — its sales orders, its open production runs' components, stock already leaving — and every
 * transfer already claimed on the source, approved or proposed earlier in this run, all whatever their date: nothing
 * already claimed is promised again, so a new need gets only stock nobody has claimed. The classes ranked after
 * transfer requirements come after it. Supply counts from the date it lands. The transfer can have the lowest
 * balance projected from its ship date to the end of the horizon, less the minimum-stock floor while the source's
 * rule keeps it: anything more would leave a demand ahead of it short.</p>
 *
 * <p>Pure and in memory: the run's view of a source loads it once per source and product per run, and every
 * question the search asks is then a lookup. A claim made by one shortfall is added here at once, so the next sees
 * it.</p>
 */
public final class MrpSourceProfile {

    private record Movement(int rank, Timestamp date, BigDecimal quantity) { }

    /** A transfer already claimed on the source counts ahead of any later request, below every ranked class. */
    private static final int CLAIMED = Integer.MIN_VALUE;

    private final BigDecimal onHand;
    private final BigDecimal floor;
    private final int transferRank;
    private final Timestamp horizonEnd;
    private final NavigableMap<Timestamp, BigDecimal> receipts = new TreeMap<>();
    private final List<Movement> demands = new ArrayList<>();

    /**
     * An empty profile of the source's stock, to which its firm receipts, demands and claims are then added.
     *
     * @param onHand what can physically leave the source now; null is none
     * @param floor the minimum stock a transfer must leave in place; null or zero when the source's rule does not
     *        keep it
     * @param transferRank where transfer requirements stand in the source's ladder: classes ranked ahead of it net
     *        against a transfer, classes ranked after it do not
     * @param horizonEnd the end of the planning horizon; demand due after it belongs to a later plan
     */
    public MrpSourceProfile(BigDecimal onHand, BigDecimal floor, int transferRank, Timestamp horizonEnd) {
        this.onHand = onHand == null ? BigDecimal.ZERO : onHand;
        this.floor = floor == null ? BigDecimal.ZERO : floor;
        this.transferRank = transferRank;
        this.horizonEnd = horizonEnd;
    }

    /** Firm supply landing at the source on the date. */
    public void addReceipt(Timestamp date, BigDecimal quantity) {
        receipts.merge(date, quantity, BigDecimal::add);
    }

    /** Firm demand at the source at its rank in the source's ladder; one due beyond the horizon is not this plan's. */
    public void addDemand(int rank, Timestamp date, BigDecimal quantity) {
        if (!date.after(horizonEnd)) {
            demands.add(new Movement(rank, date, quantity));
        }
    }

    /**
     * A transfer on this source — approved, proposed earlier in this run, or claimed by a shortfall a moment ago —
     * leaving on its ship date. It counts against every later request whatever the two dates: a claim shipping later
     * than the request still has its stock taken from the balance on its own date, so the earlier request cannot
     * have stock that is already promised.
     */
    public void claim(Timestamp shipDate, BigDecimal quantity) {
        addDemand(CLAIMED, shipDate, quantity);
    }

    /** What a transfer leaving on the date can have; negative when the demands ahead of it already exceed supply. */
    public BigDecimal spareOn(Timestamp shipDate) {
        NavigableMap<Timestamp, BigDecimal> ahead = new TreeMap<>();
        for (Movement m : demands) {
            if (m.rank() < transferRank || (m.rank() == transferRank && !m.date().after(shipDate))) {
                ahead.merge(m.date(), m.quantity(), BigDecimal::add);
            }
        }
        TreeSet<Timestamp> checkpoints = new TreeSet<>();
        // A ship date beyond the horizon has no later checkpoint in it; asking the map for an inverted range throws.
        if (!shipDate.after(horizonEnd)) {
            checkpoints.addAll(ahead.subMap(shipDate, false, horizonEnd, true).keySet());
        }
        checkpoints.add(shipDate);
        BigDecimal lowest = null;
        for (Timestamp t : checkpoints) {
            BigDecimal balance = onHand.add(sum(receipts.headMap(t, true))).subtract(sum(ahead.headMap(t, true)))
                    .subtract(floor);
            lowest = lowest == null || balance.compareTo(lowest) < 0 ? balance : lowest;
        }
        return lowest;
    }

    /**
     * The first date, from notBefore up to latest, on which a transfer of the whole quantity can leave; null when
     * none can. What a transfer can have only rises when a receipt lands, so the candidates are notBefore and each
     * later receipt date.
     */
    public Timestamp firstDateToSpare(BigDecimal quantity, Timestamp notBefore, Timestamp latest) {
        if (notBefore.after(latest)) {
            return null;
        }
        if (spareOn(notBefore).compareTo(quantity) >= 0) {
            return notBefore;
        }
        for (Timestamp date : receipts.subMap(notBefore, false, latest, true).keySet()) {
            if (spareOn(date).compareTo(quantity) >= 0) {
                return date;
            }
        }
        return null;
    }

    private static BigDecimal sum(Map<Timestamp, BigDecimal> movements) {
        BigDecimal total = BigDecimal.ZERO;
        for (BigDecimal quantity : movements.values()) {
            total = total.add(quantity);
        }
        return total;
    }
}
