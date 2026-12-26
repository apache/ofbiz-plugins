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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Sizes a demand's levels to what the whole chain can make inside the horizon (OFBIZ-13462, R25).
 *
 * <p>A level can start only once the whole batch of its components is finished, as no job is ever split, so a
 * component's machine time counts only before the moment the level consuming it starts, and the level's own only after
 * it. Sizing each level against its machine's whole horizon lets a component fill its machine to the horizon's end,
 * and the level above it is then left with no time at all: asking for more delivers less. Here every level is given
 * the quantity it can make by the moment its parent must start, and the demand's own product the quantity it can make
 * by the horizon's end.</p>
 *
 * <p>Time runs in day positions: day {@code d} spans {@code [d, d + 1)}, and the free time inside a day is taken as
 * spread over it. A step's free time up to a position is {@code W(x)}. The units a step can finish by {@code x}, given
 * what its inputs have ready by each moment, are the largest {@code min(ready(y), (W(x) - W(y) - setup) / perUnit)}
 * over the switch-over moments {@code y <= x}: the inputs must be ready at {@code y}, and the step's own work fit
 * between {@code y} and {@code x}. In the simple case of one chain on free machines this is the formula
 * {@code (T - setups) / (sum of times per unit)}. The first term grows with {@code y} and the second shrinks, so they
 * cross once; the crossing is found by walking the days to the one it falls in, then solved inside that day.</p>
 *
 * <p>A level with several components can start only when all of them are ready, so its input at each moment is the
 * smallest of theirs, in its own units: the bottleneck component decides, and may differ from moment to moment.</p>
 *
 * <p>Pure: it reads nothing but what it is given, so it is tested on its own.</p>
 */
public final class MrpChainSizer {

    /** Stands for "no limit": a part bought in time, or a level whose routing books no machine time. */
    static final double UNLIMITED = 1e18;
    /** How far apart, in days, the two ends of the crossing search may be before it stops: about a tenth of a second. */
    private static final double DAY_PRECISION = 1e-6;

    private MrpChainSizer() {
    }

    /**
     * One operation of a level's routing on one machine.
     *
     * @param setup the operation's setup, in milliseconds
     * @param perUnit its run time per unit of the level, in milliseconds
     * @param free the machine's free working time per day of the horizon, in milliseconds, already scaled to this
     *        operation's share where levels running at the same time share the machine
     */
    public record Step(double setup, double perUnit, double[] free) { }

    /**
     * A component of a level.
     *
     * @param level the component
     * @param perParent component units one unit of the level consumes
     */
    public record Part(Level level, double perParent) { }

    /** A level of the demand's bill of materials: made by its steps from its parts, or bought. */
    public static final class Level {
        private final String id;
        private final double stock;
        private final List<Step> steps;
        private final List<Part> parts = new ArrayList<>();
        private final double arrival;

        private Level(String id, double stock, List<Step> steps, double arrival) {
            this.id = id;
            this.stock = stock;
            this.steps = steps;
            this.arrival = arrival;
        }

        /**
         * A level made here, by its routing's operations in order, from its parts.
         *
         * @param stock what it has on hand and coming in time, in its own units
         * @param steps its routing's operations that book machine time, in routing order; empty when none does
         */
        public static Level made(String id, double stock, List<Step> steps) {
            return new Level(id, stock, steps, Double.NaN);
        }

        /**
         * A level bought: its stock now, and from its arrival as much as is wanted.
         *
         * @param arrival the day position a purchase ordered now arrives at; {@link Double#POSITIVE_INFINITY} when it
         *        cannot arrive inside the horizon, so only its stock counts
         */
        public static Level bought(String id, double stock, double arrival) {
            return new Level(id, stock, List.of(), arrival);
        }

        /** Adds a component of this level. */
        public Level part(Level component, double perParent) {
            parts.add(new Part(component, perParent));
            return this;
        }

        public String getId() {
            return id;
        }

        private boolean isBought() {
            return !Double.isNaN(arrival);
        }
    }

    /**
     * What one level can make in the chain.
     *
     * @param units the level's units by the moment it is needed, its stock included
     * @param bindingPart the component that bound the level at its switch-over moment; null when none did
     */
    public record Result(double units, String bindingPart) { }

    /**
     * Sizes every level of a demand's tree: the demand's own product by the horizon's end, every other level by the
     * moment the level consuming it must start.
     *
     * @param root the demand's own product
     * @param horizonDays the days of the horizon, so the horizon ends at position {@code horizonDays}
     * @return each level's result, by id
     */
    public static Map<String, Result> size(Level root, int horizonDays) {
        Sizing sizing = new Sizing(horizonDays);
        Map<String, Result> results = new HashMap<>();
        sizing.assign(root, horizonDays, results);
        return results;
    }

    /** One sizing pass: the curves of every level, built once and read at whatever moments the levels need. */
    private static final class Sizing {
        private final int horizon;
        /** Each made level's ready curve per step at the day boundaries; the last step's is the level's output. */
        private final Map<Level, double[][]> grids = new HashMap<>();
        private final Map<double[], double[]> cumulative = new HashMap<>();

        private Sizing(int horizon) {
            this.horizon = horizon;
        }

        /** Gives a level its result at the moment it is needed by, then its parts theirs at its switch-over moment. */
        private void assign(Level level, double neededBy, Map<String, Result> results) {
            if (level.isBought()) {
                results.put(level.id, new Result(ready(level, neededBy), null));
                return;
            }
            // Walk the routing back from the last operation: each finishes by the moment the next must start.
            double x = neededBy;
            double units = UNLIMITED;
            // The parts bind only where every operation met its input; one that ran out of its own time first leaves
            // the level bound by its own capacity, whatever its parts have ready.
            boolean partsBind = true;
            for (int i = level.steps.size() - 1; i >= 0; i--) {
                Crossing crossing = cross(level, i, x);
                units = Math.min(units, crossing.units);
                partsBind = partsBind && crossing.inputBinds;
                x = crossing.at;
            }
            if (level.steps.isEmpty()) {
                units = input(level, x);
            }
            String binding = partsBind ? bindingPart(level, x) : null;
            results.put(level.id, new Result(Math.min(UNLIMITED, level.stock + units), binding));
            for (Part part : level.parts) {
                assign(part.level, x, results);
            }
        }

        /** The part whose readiness, in this level's units, is the smallest at the moment given; null with no part. */
        private String bindingPart(Level level, double y) {
            String binding = null;
            double least = UNLIMITED;
            for (Part part : level.parts) {
                double inUnits = ready(part.level, y) / part.perParent;
                if (inUnits < least) {
                    least = inUnits;
                    binding = part.level.id;
                }
            }
            return binding;
        }

        /** A level's units ready at the moment given: its stock and what it has made or received by then. */
        private double ready(Level level, double y) {
            if (level.isBought()) {
                return y >= level.arrival ? UNLIMITED : level.stock;
            }
            return Math.min(UNLIMITED, level.stock + output(level, y));
        }

        /** What a made level has finished by the moment given. */
        private double output(Level level, double y) {
            if (level.steps.isEmpty()) {
                return input(level, y);
            }
            return interpolate(grid(level)[level.steps.size() - 1], y);
        }

        /** What a level's first operation can work on by the moment given: the smallest of its parts, in its units. */
        private double input(Level level, double y) {
            double least = UNLIMITED;
            for (Part part : level.parts) {
                least = Math.min(least, ready(part.level, y) / part.perParent);
            }
            return least;
        }

        /** What step i of a level can work on by the moment given: the level's input, or the step before's output. */
        private double stepInput(Level level, int i, double y) {
            return i == 0 ? input(level, y) : interpolate(grid(level)[i - 1], y);
        }

        /** A level's ready curve per step at every day boundary, built once. */
        private double[][] grid(Level level) {
            double[][] grid = grids.get(level);
            if (grid != null) {
                return grid;
            }
            grid = new double[level.steps.size()][];
            grids.put(level, grid);
            for (int i = 0; i < level.steps.size(); i++) {
                double[] curve = new double[horizon + 1];
                for (int k = 0; k <= horizon; k++) {
                    curve[k] = cross(level, i, k).units;
                }
                grid[i] = curve;
            }
            return grid;
        }

        /**
         * The most units step i of a level can finish by x, and the switch-over moment that gives them: the largest
         * {@code min(input(y), room(y))} over {@code y <= x}, where the room is what the step's own free time between
         * y and x can make.
         */
        private Crossing cross(Level level, int i, double x) {
            Step step = level.steps.get(i);
            double[] w = cumulative(step.free);
            double wx = at(w, step.free, x);
            // The input only grows with y and the room only shrinks, so the best y is where they cross: the last y at
            // which the input is still no more than the room. Walk the days to the one it falls in.
            double lo = 0;
            if (stepInput(level, i, 0) > room(step, w, wx, 0)) {
                return new Crossing(Math.max(0, room(step, w, wx, 0)), 0, false);
            }
            double hi = x;
            for (int d = 1; d < x; d++) {
                if (stepInput(level, i, d) > room(step, w, wx, d)) {
                    hi = d;
                    break;
                }
                lo = d;
            }
            if (stepInput(level, i, hi) <= room(step, w, wx, hi)) {
                return new Crossing(Math.max(0, stepInput(level, i, hi)), hi, true);
            }
            // Inside that day: the input may jump at an arrival, so the crossing is narrowed down rather than solved
            // as two straight lines.
            while (hi - lo > DAY_PRECISION) {
                double mid = (lo + hi) / 2;
                if (stepInput(level, i, mid) > room(step, w, wx, mid)) {
                    hi = mid;
                } else {
                    lo = mid;
                }
            }
            // Across that narrow span both are straight lines, unless the input jumps inside it, so their meeting point
            // is solved exactly; the ends are kept as candidates for the jump.
            double gapLo = stepInput(level, i, lo) - room(step, w, wx, lo);
            double gapHi = stepInput(level, i, hi) - room(step, w, wx, hi);
            double meet = gapHi > gapLo ? lo + (hi - lo) * (-gapLo / (gapHi - gapLo)) : lo;
            Crossing best = new Crossing(-1, lo, true);
            for (double y : new double[] {lo, meet, hi}) {
                double units = Math.min(stepInput(level, i, y), room(step, w, wx, y));
                if (units > best.units) {
                    best = new Crossing(units, y, true);
                }
            }
            return new Crossing(Math.max(0, best.units), best.at, true);
        }

        /** What a step's free time between y and the end it must finish by can make, after its setup. */
        private double room(Step step, double[] w, double wx, double y) {
            double free = wx - at(w, step.free, y) - step.setup;
            if (free < 0) {
                return -1;
            }
            return step.perUnit <= 0 ? UNLIMITED : free / step.perUnit;
        }

        /** The running total of a step's free time at every day boundary. */
        private double[] cumulative(double[] free) {
            return cumulative.computeIfAbsent(free, f -> {
                double[] w = new double[horizon + 1];
                for (int d = 0; d < horizon; d++) {
                    w[d + 1] = w[d] + (d < f.length ? f[d] : 0);
                }
                return w;
            });
        }

        /** The free time up to position x: the whole days before it and the part of its own day it has reached. */
        private double at(double[] w, double[] free, double x) {
            if (x <= 0) {
                return 0;
            }
            if (x >= horizon) {
                return w[horizon];
            }
            int d = (int) Math.floor(x);
            return w[d] + (x - d) * (d < free.length ? free[d] : 0);
        }

        /** A curve known at the day boundaries, read in between as a straight line across the day. */
        private double interpolate(double[] curve, double y) {
            if (y <= 0) {
                return curve[0];
            }
            if (y >= horizon) {
                return curve[horizon];
            }
            int d = (int) Math.floor(y);
            return curve[d] + (y - d) * (curve[d + 1] - curve[d]);
        }
    }

    /**
     * The units a step can make, the switch-over moment that gives them, and whether its input bound it there: false
     * when even all of its own time, from the run's start, makes less than its input has ready.
     */
    private record Crossing(double units, double at, boolean inputBinds) { }
}
