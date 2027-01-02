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
import java.util.Calendar;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.masterplanner.MrpCapacityLedger.Allocation;

/**
 * Run-scoped bundle that carries the finite-capacity machinery (ledger, scheduler, builder) into the
 * Constrained run's planning, so the planner needs a single call per order and no knowledge of the ledger
 * internals.
 *
 * <p>Present only for a Constrained run; an Unconstrained run passes {@code null} and behaves exactly as
 * today.</p>
 */
public final class MrpCapacityContext {

    private static final String MODULE = MrpCapacityContext.class.getName();
    private static final long MS_DAY = 24L * 60L * 60L * 1000L;

    /** Open production runs seeded into this ledger, with where their remaining work came to rest. */
    private final List<MrpCapacityBuilder.CommittedRun> committedRuns = new ArrayList<>();
    private final MrpCapacityLedger ledger;
    private final MrpCapacityScheduler scheduler;
    private final MrpCapacityBuilder builder;
    private final long runStartDayMillis;
    /** The moment the plan is produced: no work, booked or not, may be dated before it. */
    private final long runStartMillis;
    /**
     * Where each machine's would-be work ends for the orders, or the parts of orders, that cannot be made this run.
     * Nothing is booked for them, so this is the only trace they leave: the next such order on the machine is dated
     * after it instead of over it.
     */
    private final Map<String, Long> notionallyBusyUntil = new HashMap<>();
    /** Local midnight of each day offset, 0..horizonDays inclusive; see {@link #dayStartMillis(int)}. */
    private final long[] dayStarts;
    private final int horizonDays;
    /** The Planning Rule setting MRS_SPLIT_ALT_RES for this run; off unless the planner turns it on. */
    private boolean splitAmongAlternates;
    /**
     * The moment the order being scheduled has its parts, and the step they gate: its first step booking machine
     * time. Set for each order; null when the order waits for nothing.
     */
    private Timestamp readyAt;
    private String readyTaskId;
    /** Each asset's working week, learned once from the horizon, for reasoning about days beyond it. */
    private final Map<String, Map<Integer, long[]>> weeklyPatternCache = new HashMap<>();
    /** Idle stretches held in front of orders waiting for parts, offered to later orders that fit whole. */
    private final List<IdleWindow> idleWindows = new ArrayList<>();
    /** The window each stretch of held idle time opened, so the window goes when the time is given back. */
    private final Map<Allocation, IdleWindow> windowOfHold = new IdentityHashMap<>();
    /**
     * Whether a lower-priority order may take machine time held idle in front of an order waiting for parts.
     *
     * <p>True is what an absent {@code MRS_IDL_CAP_USE_ENUM} means, so a context nobody configures fills idle
     * windows. False keeps strict demand priority: the window stays empty rather than serving a lower-priority
     * order ahead of the one that is waiting.</p>
     */
    private boolean idleWindowFillingAllowed = true;

    /** Set from the planning rule's {@code MRS_IDL_CAP_USE_ENUM}; see {@link #idleWindowFillingAllowed}. */
    public void setIdleWindowFillingAllowed(boolean allowed) {
        this.idleWindowFillingAllowed = allowed;
    }

    /**
     * Capacity switched off, for an Unconstrained run with planning rules: every task runs on its primary resource,
     * which runs any number of tasks at once, each in the working hours of the resource's calendar. Nothing is
     * booked, so nothing queues, and the plan differs from a Constrained one by exactly what capacity costs.
     */
    private boolean capacityOff;

    /**
     * Switch capacity off for the rest of the run. Called after the production runs already on the floor are seeded:
     * they stay supply at the dates the seeding gave them, and nothing planned afterwards reads what they hold.
     */
    public void switchCapacityOff() {
        capacityOff = true;
    }

    /** Whether capacity is switched off for this run ({@link #switchCapacityOff}). */
    public boolean isCapacityOff() {
        return capacityOff;
    }

    /**
     * Package-private so the calendar arithmetic, which every date this class reports comes out of, can be
     * unit-tested against a hand-built ledger; {@link #createAndSeed} cannot be reached without a database.
     */
    MrpCapacityContext(MrpCapacityLedger ledger, MrpCapacityBuilder builder, Timestamp runStart, int horizonDays) {
        this.ledger = ledger;
        this.builder = builder;
        this.scheduler = new MrpCapacityScheduler(ledger);
        this.horizonDays = horizonDays;
        this.runStartDayMillis = MrpCapacityLedger.floorToDay(runStart.getTime());
        this.runStartMillis = runStart.getTime();
        // True local midnight for every day of the horizon, resolved once. Precomputed rather than derived on
        // demand because almost every date this class reports is measured from one of these boundaries.
        this.dayStarts = new long[horizonDays + 1];
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(runStartDayMillis);
        for (int d = 0; d <= horizonDays; d++) {
            dayStarts[d] = MrpCapacityLedger.floorToDay(cursor.getTimeInMillis());
            cursor.add(Calendar.DAY_OF_MONTH, 1);
        }
    }

    /**
     * Build a context and seed it with the facility's committed production-run load, placing the committed runs
     * against a material ledger so each is floored on the parts it consumes and its own output is credited back
     * for the runs that consume it.
     *
     * @param runStart the run's "now"; day offset 0 of the ledger
     * @param horizonDays planning horizon in days
     * @param material the run's material ledger, already carrying on-hand stock and any approved purchase
     *        orders; null to place on capacity alone, ignoring component readiness
     */
    public static MrpCapacityContext createAndSeed(Delegator delegator, String facilityId, Timestamp runStart,
            int horizonDays, MrpMaterialLedger material) {
        MrpCapacityLedger ledger = new MrpCapacityLedger(runStart.getTime(), horizonDays);
        MrpCapacityBuilder builder = new MrpCapacityBuilder(delegator, ledger, runStart, horizonDays, facilityId);
        MrpCapacityContext context = new MrpCapacityContext(ledger, builder, runStart, horizonDays);
        context.placeCommittedRuns(builder.readOpenRuns(facilityId), material);
        return context;
    }

    /** Where the machines this plan used stand, when worth reporting; see {@link MrpCapacityBuilder#getFindings()}. */
    public List<MrpCapacityBuilder.Finding> getAssetFindings() {
        return builder.getFindings();
    }

    /**
     * Lay open production runs into the ledger the way a planned requirement is scheduled, so their completion
     * dates mean the same thing: each run's steps <b>chained</b> in routing order rather than each starting from
     * its own anchor, no run beginning before the parts it consumes can be there, and every run stacking behind
     * the load already committed ahead of it.
     *
     * <p>Runs are placed producer-before-consumer, and each one's output is credited to the material ledger as
     * it is placed — so a run fed by another open run is floored on that run's real finish, not on an estimate
     * made before either was scheduled. A cyclic or unresolvable order falls back to estimated-start order,
     * which is the best available reading when the data does not describe a chain.</p>
     */
    void placeCommittedRuns(List<MrpCapacityBuilder.CommittedRun> runs, MrpMaterialLedger material) {
        for (MrpCapacityBuilder.CommittedRun run : inDependencyOrder(runs)) {
            int floorOffset = 0;
            for (MrpCapacityBuilder.CommittedTask task : run.getTasks()) {
                floorOffset = Math.max(floorOffset, task.getAnchorOffset());
            }
            Timestamp componentFloor = componentReadiness(run, material);
            if (componentFloor != null) {
                int floorDay = ledger.dayOffset(componentFloor.getTime());
                if (floorDay >= 0) {
                    floorOffset = Math.max(floorOffset, floorDay);
                } else if (componentFloor.after(new Timestamp(runStartDayMillis))) {
                    // The parts cannot be here before the fence ends, so none of this run belongs inside the
                    // plan. Booking it from day one would reserve machine time for work that cannot happen and
                    // credit output that will not arrive.
                    committedRuns.add(run);
                    continue;
                }
                // Otherwise the parts were already due in the past, which the fence start already covers.
            }
            List<Allocation> placed = new ArrayList<>();
            // When the step before finished. The next step starts then, or earlier on the units already waiting in front
            // of it, but never before its parts are there, however free its own machine is.
            Timestamp previousEnd = null;
            for (MrpCapacityBuilder.CommittedTask task : run.getTasks()) {
                Timestamp readyAt = later(componentFloor, readyAfter(task, previousEnd));
                int day = (readyAt == null) ? floorOffset
                        : (int) Math.max(floorOffset, Math.min(dayOffsetOf(readyAt.getTime()), (long) horizonDays - 1));
                long fromOffset = (readyAt == null) ? 0L : workOffsetOf(task.getFixedAssetId(), day, readyAt);
                List<Allocation> taskPlaced = builder.debitForwardFill(task.getFixedAssetId(), day, fromOffset,
                        task.getWorkMillis());
                placed.addAll(taskPlaced);
                // What the step holds beside its machine is taken for the same hours. Committed work is a fact: a
                // resource already taken then is left as it is, and the run stands.
                for (String companion : task.getCompanions()) {
                    ensureAsset(companion);
                    if (ledger.isTracked(companion)) {
                        holdAlongside(companion, taskPlaced);
                    }
                }
                previousEnd = later(readyAt, endOfBookedWork(taskPlaced));
            }
            run.placed(placed);
            committedRuns.add(run);
            // One source of truth for a run's finish, so the material credit here and the supply event recorded
            // by the run driver cannot disagree about whether the run delivers.
            Timestamp completion = committedRunCompletion(run);
            if (material != null && completion != null && run.getProductId() != null
                    && run.getRemainingQuantity().compareTo(BigDecimal.ZERO) > 0) {
                material.scheduleReceipt(run.getProductId(), run.getRemainingQuantity(), completion);
            }
        }
    }

    /**
     * When a step of an open run may start, given when the step before it finished: then, or earlier by the lead the
     * units already waiting in front of it allow, walked back through the step's own calendar.
     *
     * @return the moment, or null when nothing ahead of the step holds it back
     */
    private Timestamp readyAfter(MrpCapacityBuilder.CommittedTask task, Timestamp previousEnd) {
        long lead = task.getStartLeadMillis();
        if (previousEnd == null || lead == Long.MAX_VALUE) {
            return null;
        }
        if (lead <= 0L) {
            return previousEnd;
        }
        String assetKey = task.getFixedAssetId();
        return workStartBack(day -> projectedDay(assetKey, day), previousEnd, lead, "asset [" + assetKey + "]",
                "a step of an open run");
    }

    /**
     * The soonest every component of an open run could be on hand, or null when stock already covers them all.
     * A run cannot finish earlier than its parts allow, however free its machine is.
     */
    private Timestamp componentReadiness(MrpCapacityBuilder.CommittedRun run, MrpMaterialLedger material) {
        if (material == null) {
            return null;
        }
        Timestamp latest = null;
        for (Map.Entry<String, BigDecimal> need : run.getComponentNeeds().entrySet()) {
            Timestamp covered = material.coveredFrom(need.getKey(), need.getValue());
            if (covered != null && (latest == null || covered.after(latest))) {
                latest = covered;
            }
        }
        return latest;
    }

    /**
     * Producer before consumer: a run is placed only once every open run supplying one of its components has
     * been. Runs whose inputs nothing else produces go first; anything left over when no further progress can be
     * made (a cycle, or a component produced by a run outside this set) follows in estimated-start order.
     */
    private List<MrpCapacityBuilder.CommittedRun> inDependencyOrder(List<MrpCapacityBuilder.CommittedRun> runs) {
        List<MrpCapacityBuilder.CommittedRun> remaining = new ArrayList<>(runs);
        remaining.sort(Comparator.comparing(MrpCapacityBuilder.CommittedRun::getEstimatedStartDate,
                Comparator.nullsFirst(Comparator.naturalOrder())));
        List<MrpCapacityBuilder.CommittedRun> ordered = new ArrayList<>();
        Set<String> pending = new HashSet<>();
        for (MrpCapacityBuilder.CommittedRun run : remaining) {
            if (run.getProductId() != null) {
                pending.add(run.getProductId());
            }
        }
        boolean progressed = true;
        while (UtilValidate.isNotEmpty(remaining) && progressed) {
            progressed = false;
            for (MrpCapacityBuilder.CommittedRun run : new ArrayList<>(remaining)) {
                boolean waitsOnAnother = false;
                for (String component : run.getComponentNeeds().keySet()) {
                    if (pending.contains(component) && !component.equals(run.getProductId())) {
                        waitsOnAnother = true;
                        break;
                    }
                }
                if (!waitsOnAnother) {
                    ordered.add(run);
                    remaining.remove(run);
                    pending.remove(run.getProductId());
                    progressed = true;
                }
            }
        }
        ordered.addAll(remaining); // cyclic or externally-fed: estimated-start order is the honest fallback
        return ordered;
    }

    /**
     * The open production runs whose work was seeded into this ledger, each carrying where that work landed.
     * Their output is firm supply the plan must net against rather than re-plan.
     */
    public List<MrpCapacityBuilder.CommittedRun> getCommittedRuns() {
        return committedRuns;
    }

    /**
     * When an open production run's remaining work actually finishes: the end of the last capacity bucket it
     * occupies, after stacking behind everything committed ahead of it.
     *
     * <p>A run that books no machine time at all needs care, because two very different situations look
     * identical from the bookings alone.</p>
     *
     * <p><b>Every capacity-bearing step already finished.</b> Nothing is left to schedule, but the run still
     * owes output and only a machine-less step — a trim, an inspection — stands between it and delivery. Its
     * finish comes from its own header instead, held at the fence start so a receipt is never dated in the past
     * where it could net against demand that has already gone by. Reading this as "no supply" would make a run's
     * remaining units vanish from the plan the moment its last machine step was finished.</p>
     *
     * <p><b>Machine work that could not be placed inside the fence</b> — its components cannot arrive in the
     * window. Here null is right: the output genuinely will not land inside the plan, and crediting it would
     * promise units that cannot be made.</p>
     *
     * <p>The two are told apart by whether the run has any capacity-bearing step left at all.</p>
     */
    public Timestamp committedRunCompletion(MrpCapacityBuilder.CommittedRun run) {
        Timestamp booked = endOfBookedWork(run.getAllocations());
        if (booked != null) {
            return booked;
        }
        if (UtilValidate.isNotEmpty(run.getTasks())) {
            return null; // has machine work still to do, but it could not be placed inside the fence
        }
        Timestamp fenceStart = new Timestamp(runStartDayMillis);
        Timestamp estimated = run.getEstimatedCompletionDate();
        return (estimated == null || estimated.before(fenceStart)) ? fenceStart : estimated;
    }

    /**
     * Finite-schedule a whole routing (all tasks of one proposed order) against remaining capacity.
     *
     * <p>Backward-first from the due date, chaining tasks (each task ends when the next begins). If the
     * backward pass cannot fit before run start (capacity exhausted in the past), every debit made is
     * released and the whole routing is re-scheduled <b>forward</b> from now, each task starting when the one
     * before it finishes — the order is then marked <b>late</b>. Tasks with a tracked fixed asset consume ledger
     * capacity; a task with no tracked asset books nothing, but any time it carries is walked through the default
     * calendar, so the tasks around it move by that much.</p>
     *
     * @param tasks the order's routing tasks in routing (forward) order
     * @param requiredByDate the order's due date
     * @return the per-task start dates, the order's start date, and whether it was delayed
     */
    public OrderSchedule scheduleOrder(List<TaskLoad> tasks, Timestamp requiredByDate) {
        return scheduleOrder(tasks, requiredByDate, null);
    }

    /**
     * As {@link #scheduleOrder(List, Timestamp)}, but no work may start before {@code earliestStartDate} —
     * used when the order's components cannot be on hand until then, so material lead time and capacity
     * contention <b>add up</b> instead of the larger one hiding the other.
     *
     * @param earliestStartDate the date material is available; null means "no material constraint"
     */
    public OrderSchedule scheduleOrder(List<TaskLoad> tasks, Timestamp requiredByDate, Timestamp earliestStartDate) {
        return scheduleOrder(tasks, requiredByDate, earliestStartDate, true);
    }

    /**
     * As {@link #scheduleOrder(List, Timestamp, Timestamp)}, choosing whether the whole days before
     * {@code earliestStartDate} are held idle in front of the order. They are for an order waiting for its parts, so a
     * lower-priority order cannot run through its wait; they are not for an order held to a planning time fence, which
     * no new order may run before either, so a later order finds them free and is held to the fence in its turn. The
     * part of the start's own day before it is held either way, so no later order is dated over it.
     *
     * @param holdDaysBefore whether the whole days before the earliest start are held idle in front of the order
     */
    public OrderSchedule scheduleOrder(List<TaskLoad> tasks, Timestamp requiredByDate, Timestamp earliestStartDate,
            boolean holdDaysBefore) {
        TaskLoad gated = (earliestStartDate == null) ? null : firstTracked(tasks);
        readyAt = (gated == null) ? null : earliestStartDate;
        readyTaskId = (gated == null) ? null : gated.workEffortId;
        Map<String, Timestamp> starts = new HashMap<>();
        List<Allocation> allocations = new ArrayList<>();
        long dueDiff = dayOffsetOf(requiredByDate.getTime());
        int earliestOff = 0;
        if (earliestStartDate != null) {
            long earliestDiff = dayOffsetOf(earliestStartDate.getTime());
            earliestOff = (int) Math.max(0L, Math.min(earliestDiff, (long) horizonDays - 1));
        }
        boolean feasible = dueDiff >= earliestOff;
        List<MrpCapacityScheduler.Result> placed = new ArrayList<>();
        // What each step was booked on, recorded on the requirement, and the simultaneous resources held beside the
        // machines. Kept apart from the machines' own bookings so the order's dates are read off the machines alone.
        Map<String, Placement> placements = new LinkedHashMap<>();
        List<Allocation> heldAlongside = new ArrayList<>();
        // Where the steps naming no machine run: they book nothing, so the order's start and completion have to
        // take them in from here rather than from the bookings.
        Timestamp untrackedStart = null;
        Timestamp untrackedEnd = null;
        long notBefore = (earliestStartDate == null) ? runStartMillis
                : Math.max(runStartMillis, earliestStartDate.getTime());
        // Taken BEFORE either placement attempt, because the hours in front of the peg are unavailable to this
        // order too - it cannot start before its parts - and because a backward fit lands on the peg's day
        // without ever consulting the moment within it. Held separately so it can be handed back if the order
        // turns out not to be placeable at all; charged capacity with no order behind it is capacity lost.
        // Chosen BEFORE the hours are held, because holding them fills that machine and a later choice would
        // then pick its neighbour - protecting one machine while the order ran on another.
        String gatedMember = (earliestStartDate == null) ? null : gatedMemberOf(tasks, earliestOff);
        String gatedWorkEffortId = (gatedMember == null) ? null : firstTracked(tasks).workEffortId;
        List<Allocation> idleAheadOfPeg =
                reserveTimeAheadOfThePeg(earliestOff, earliestStartDate, gatedMember, holdDaysBefore);

        if (feasible) {
            // The moment the step being placed must finish by: the order's due date for the last step, then
            // each predecessor's successor start as the routing is walked backwards. Carried as a clock moment
            // rather than a day, so a step due at 16:00 finishes at 16:00 instead of anywhere on that date.
            Timestamp limit = requiredByDate;
            int endOff = (int) Math.min(dueDiff, (long) horizonDays - 1);
            for (int i = tasks.size() - 1; i >= 0 && feasible; i--) {
                TaskLoad t = tasks.get(i);
                if (isTracked(t)) {
                    endOff = (int) Math.min(dayOffsetOf(limit.getTime()), (long) horizonDays - 1);
                    if (t.hasAlternatives()) {
                        Placement p = placeBackwardOnOptions(t, endOff, limit, earliestOff, gatedWorkEffortId,
                                gatedMember);
                        if (p == null) {
                            // No single option makes the date. Shared between them it may, when the rule splits.
                            p = divideAcrossOptions(t, endOff, limit, earliestOff);
                        }
                        if (p == null) {
                            feasible = false;
                            break;
                        }
                        placed.addAll(p.results);
                        heldAlongside.addAll(p.held);
                        placements.put(t.workEffortId, p);
                        Timestamp taskStart = startOfBookedWork(p.machine);
                        int earliestDay = Math.min(endOff, firstDayOf(p.results));
                        starts.put(t.workEffortId, taskStart != null ? taskStart : dayStart(earliestDay));
                        endOff = earliestDay;
                        if (taskStart != null) {
                            limit = taskStart;
                        }
                        continue;
                    }
                    // Work assigned to a machine group runs on ONE of its machines, so the group resolves to a
                    // list of candidates. The finish moment is measured on a machine rather than on the group:
                    // the group's offsets span every member's summed hours, so a work-offset taken from it
                    // means nothing to any single machine. Members of a group share a shift window, so
                    // measuring on the first candidate holds for whichever one the work lands on.
                    List<String> candidates = candidatesFor(t, gatedWorkEffortId, gatedMember);
                    MrpCapacityScheduler.Result r = scheduler.scheduleBackwardOn(candidates, endOff,
                            workOffsetOf(candidates.get(0), endOff, limit), t.totalTimeMillis);
                    // Placing work before material can arrive is not a valid backward fit.
                    if (!r.isScheduled() || r.getStartDayOffset() < earliestOff) {
                        // No single machine can deliver it on time. Only now is dividing it worth a setup per
                        // piece: an order that already meets its date gains nothing from finishing earlier.
                        List<MrpCapacityScheduler.Result> pieces =
                                divideAcrossMembers(t, candidates, endOff, limit, earliestOff,
                                        MrpCapacityScheduler.DayWindow.WHOLE_DAY);
                        if (UtilValidate.isNotEmpty(pieces)) {
                            placed.addAll(pieces);
                            placements.put(t.workEffortId, Placement.plain(pieces));
                            Timestamp taskStart = startOfBookedWork(allocationsOf(pieces));
                            int earliestPieceDay = endOff;
                            for (MrpCapacityScheduler.Result piece : pieces) {
                                earliestPieceDay = Math.min(earliestPieceDay, piece.getStartDayOffset());
                            }
                            starts.put(t.workEffortId,
                                    taskStart != null ? taskStart : dayStart(earliestPieceDay));
                            // The predecessor step must finish before the EARLIEST piece begins, since every
                            // piece needs its parts.
                            endOff = earliestPieceDay;
                            if (taskStart != null) {
                                limit = taskStart;
                            }
                            continue;
                        }
                        if (r.isScheduled()) {
                            placed.add(r);
                        }
                        feasible = false;
                        break;
                    }
                    placed.add(r);
                    placements.put(t.workEffortId, Placement.plain(List.of(r)));
                    Timestamp taskStart = startOfBookedWork(r.getAllocations());
                    starts.put(t.workEffortId, taskStart != null ? taskStart : dayStart(r.getStartDayOffset()));
                    endOff = r.getStartDayOffset();
                    if (taskStart != null) {
                        limit = taskStart;
                    }
                } else {
                    // No machine, so no capacity: the step books nothing, and any number of them run at once. One
                    // with a time still takes it, walked back through the default calendar as the classic engine
                    // walks it - with capacity off, every step, through its own resource's calendar - so the step
                    // before it finishes that much earlier and a part it consumes is needed when it starts. With no
                    // time it starts at the moment it must be done by.
                    long time = timeWithoutCapacity(t);
                    if (time > 0L) {
                        Timestamp taskStart = workStartBack(dayOf(t), limit, time, calendarLabel(t), t.workEffortId);
                        if (taskStart.getTime() < notBefore) {
                            feasible = false; // it would have to start before now, or before its parts are there
                            break;
                        }
                        untrackedEnd = later(untrackedEnd, limit);
                        untrackedStart = earlier(untrackedStart, taskStart);
                        limit = taskStart;
                    }
                    starts.put(t.workEffortId, limit);
                }
            }
            if (feasible) {
                return withResources(tasks, rendered(starts, tasks, allocationsOf(placed), earliestStartDate, false,
                        false, untrackedStart, untrackedEnd), heldAlongside, placements);
            }
        }

        // Backward infeasible (due date past, or it would need to start before material is available):
        // release and forward-schedule the whole routing from the earliest date work can actually begin.
        ledger.releaseAll(allocationsOf(placed));
        ledger.releaseAll(heldAlongside);
        heldAlongside.clear();
        placements.clear();
        starts.clear();
        // Backward placement failed, so this order is about to be pushed out to the first day with capacity left -
        // past any order waiting for its parts. Before doing that, see whether it fits whole into the idle time
        // held in front of one. Only tried here: an order that placed backward is already where it wants to be,
        // and pulling it early would build stock sooner than the demand needs it. Only for an order with no
        // material peg of its own, since one that is waiting cannot start before its own parts arrive.
        // Nor for an order with a choice of resources: the window was held on one machine, and an order that could
        // run elsewhere is placed option by option below instead.
        if (!capacityOff && earliestStartDate == null && tasks.stream().noneMatch(TaskLoad::hasAlternatives)) {
            OrderSchedule filled = fillIdleWindow(tasks, starts, requiredByDate);
            if (filled != null) {
                TaskLoad only = firstTracked(tasks);
                if (only != null) {
                    placements.put(only.workEffortId, new Placement(null, List.of(), filled.getAllocations(),
                            List.of(), List.of()));
                }
                return withResources(tasks, filled, List.of(), placements);
            }
            starts.clear();
        }
        int startOff = earliestOff;
        boolean horizonExceeded = false;
        untrackedStart = null;
        untrackedEnd = null;
        for (TaskLoad t : tasks) {
            if (isTracked(t)) {
                List<String> candidates = candidatesFor(t, gatedWorkEffortId, gatedMember);
                holdForwardPlacementTo(later(later(endOfBookedWork(allocations), untrackedEnd), earliestStartDate));
                // A task with a choice of resources runs on the one finishing least short, then least late; when
                // none fits inside the horizon it is judged on its primary below, as any other task is.
                Placement chosen = t.hasAlternatives() ? placeForwardOnOptions(t, startOff, requiredByDate) : null;
                if (t.hasAlternatives()) {
                    chosen = divideForwardIfEarlier(t, startOff, requiredByDate, chosen);
                }
                MrpCapacityScheduler.Result r = t.hasAlternatives() ? null
                        : scheduler.scheduleForwardOn(candidates, startOff, t.totalTimeMillis);
                scheduler.clearStartFloor();
                if (chosen != null) {
                    allocations.addAll(chosen.machine);
                    heldAlongside.addAll(chosen.held);
                    placements.put(t.workEffortId, chosen);
                    starts.put(t.workEffortId, firstNonNull(startOfBookedWork(chosen.machine),
                            dayStart(firstDayOf(chosen.results))));
                    startOff = lastDayOf(chosen.results);
                } else if (r != null && r.isScheduled()) {
                    allocations.addAll(r.getAllocations());
                    placements.put(t.workEffortId, Placement.plain(List.of(r)));
                    starts.put(t.workEffortId, firstNonNull(startOfBookedWork(r.getAllocations()),
                            dayStart(r.getStartDayOffset())));
                    startOff = r.getEndDayOffset();
                } else {
                    // Horizon exhausted for this task: the routing cannot be completed before the fence, so the
                    // order cannot be made at all this run. Everything booked for it is handed back and the walk
                    // stops - holding capacity for a routing that will never finish would deny it to an order
                    // that can, and letting the remaining steps carry on booking compounds that.
                    horizonExceeded = true;
                    ledger.releaseAll(allocations);
                    allocations.clear();
                    ledger.releaseAll(heldAlongside);
                    heldAlongside.clear();
                    placements.clear();
                    // Nothing of this order will run, so the machine it was holding idle goes back on offer.
                    releaseIdleHold(idleAheadOfPeg);
                    idleAheadOfPeg.clear();
                    // Dated from when a machine that could run it next has time, not from the fence start, so an
                    // order that cannot be made is not dated over hours another order already holds. Taken after
                    // the releases above, so it reflects what OTHER orders hold rather than what this one briefly
                    // booked. Each member is asked because the group's own bucket has no shift position.
                    Timestamp blockedFloor = dayStart(startOff);
                    Timestamp machineFree = null;
                    String freestMember = candidates.get(0);
                    for (String candidate : candidates) {
                        Timestamp free = firstFreeMoment(candidate);
                        if (free != null && (machineFree == null || free.before(machineFree))) {
                            machineFree = free;
                            freestMember = candidate;
                        }
                    }
                    Timestamp blockedFrom = (machineFree != null && machineFree.after(blockedFloor))
                            ? machineFree : blockedFloor;
                    starts.put(t.workEffortId, nextWorkingMoment(freestMember, blockedFrom));
                    break;
                }
            } else {
                long time = timeWithoutCapacity(t);
                if (time > 0L) {
                    // Begun once the work before it is done, and walked forward through the default calendar.
                    Timestamp from = later(later(dayStart(startOff), endOfBookedWork(allocations)),
                            earliestStartDate);
                    if (capacityOff) {
                        // Every step is timed here with capacity off, so each waits for the one before it to end,
                        // and none starts before the run does.
                        from = later(later(from, untrackedEnd), new Timestamp(runStartMillis));
                    }
                    long[] window = workWindowForward(dayOf(t), from, time);
                    untrackedStart = earlier(untrackedStart, new Timestamp(window[0]));
                    untrackedEnd = later(untrackedEnd, new Timestamp(window[1]));
                    starts.put(t.workEffortId, new Timestamp(window[0]));
                    startOff = (int) Math.max(startOff, Math.min(dayOffsetOf(window[1]), (long) horizonDays));
                } else {
                    starts.put(t.workEffortId, dayStart(startOff));
                }
            }
        }
        if (!horizonExceeded && untrackedEnd != null && untrackedEnd.after(getHorizonEndDate())) {
            // A step naming no machine still has to finish inside the fence, or the order is not made this run.
            horizonExceeded = true;
            ledger.releaseAll(allocations);
            allocations.clear();
            ledger.releaseAll(heldAlongside);
            heldAlongside.clear();
            placements.clear();
            releaseIdleHold(idleAheadOfPeg);
            idleAheadOfPeg.clear();
        }
        return withResources(tasks, rendered(starts, tasks, allocations, earliestStartDate, true, horizonExceeded,
                untrackedStart, untrackedEnd), heldAlongside, placements);
    }

    // ---- a task with a choice of resources (alternate and simultaneous resources) ---------------------------

    /**
     * Whether a task with alternates may be shared between them when no single one makes the date: the Planning
     * Rule setting MRS_SPLIT_ALT_RES, in force only together with MRS_USE_ALT_RES.
     */
    public void splitAmongAlternates(boolean split) {
        this.splitAmongAlternates = split;
    }

    /** Whether a task with alternates may be shared between them in this run. */
    boolean splitsAmongAlternates() {
        return splitAmongAlternates;
    }

    /** What one step booked: the option it ran on (null for a step with no choice), its machines, what it held. */
    private static final class Placement {
        private final MrpTaskResources.Option option;
        private final List<MrpCapacityScheduler.Result> results;
        private final List<Allocation> machine;
        private final List<Allocation> held;
        /** Each simultaneous resource held, by the key actually held: a member of a group, or an alternate. */
        private final List<String> heldOn;
        /** The pieces of a step divided among its options, each on its own option; empty for a step on one. */
        private final List<Placement> pieces;

        private Placement(MrpTaskResources.Option option, List<MrpCapacityScheduler.Result> results,
                List<Allocation> machine, List<Allocation> held, List<String> heldOn) {
            this(option, results, machine, held, heldOn, List.of());
        }

        private Placement(MrpTaskResources.Option option, List<MrpCapacityScheduler.Result> results,
                List<Allocation> machine, List<Allocation> held, List<String> heldOn, List<Placement> pieces) {
            this.option = option;
            this.results = results;
            this.machine = machine;
            this.held = held;
            this.heldOn = heldOn;
            this.pieces = pieces;
        }

        private static Placement plain(List<MrpCapacityScheduler.Result> results) {
            return new Placement(null, results, allocationsOf(results), List.of(), List.of());
        }

        /** A step divided among its options: everything its pieces booked and held, and the pieces themselves. */
        private static Placement divided(List<Placement> pieces) {
            List<MrpCapacityScheduler.Result> results = new ArrayList<>();
            List<Allocation> machine = new ArrayList<>();
            List<Allocation> held = new ArrayList<>();
            for (Placement piece : pieces) {
                results.addAll(piece.results);
                machine.addAll(piece.machine);
                held.addAll(piece.held);
            }
            return new Placement(null, results, machine, held, List.of(), List.copyOf(pieces));
        }
    }

    private static int firstDayOf(List<MrpCapacityScheduler.Result> results) {
        int first = Integer.MAX_VALUE;
        for (MrpCapacityScheduler.Result r : results) {
            first = Math.min(first, r.getStartDayOffset());
        }
        return first;
    }

    private static int lastDayOf(List<MrpCapacityScheduler.Result> results) {
        int last = 0;
        for (MrpCapacityScheduler.Result r : results) {
            last = Math.max(last, r.getEndDayOffset());
        }
        return last;
    }

    /**
     * Place one step backward on a list of candidate machines, finishing by {@code limit}, dividing it among them
     * only when no single one can deliver it on time - as a step with no choice of resources is placed.
     *
     * @return the placements, or an empty list when it cannot start at or after {@code earliestOff}; nothing stays
     *         booked then
     */
    private List<MrpCapacityScheduler.Result> placeBackward(TaskLoad t, List<String> candidates, int endOff,
            Timestamp limit, int earliestOff, MrpCapacityScheduler.DayWindow window) {
        MrpCapacityScheduler.Result r = scheduler.scheduleBackwardOn(candidates, endOff,
                workOffsetOf(candidates.get(0), endOff, limit), t.totalTimeMillis, window);
        if (r.isScheduled() && r.getStartDayOffset() >= earliestOff) {
            return List.of(r);
        }
        if (r.isScheduled()) {
            ledger.releaseAll(r.getAllocations());
        }
        return divideAcrossMembers(t, candidates, endOff, limit, earliestOff, window);
    }

    /**
     * Try a step's options in rank order and keep the first that makes the date: the primary wherever it can,
     * building ahead if need be, and an alternate only for what the primary cannot make in time. For each option the
     * work is placed on its machine as a step with no choice is placed, then every resource it needs together with
     * the machine is held for the same hours; when one cannot be, everything is handed back and the option is tried
     * again finishing where that attempt started, until it would start before {@code earliestOff}.
     *
     * @return the placement, or null when no option makes the date
     */
    private Placement placeBackwardOnOptions(TaskLoad t, int endOff, Timestamp limit, int earliestOff,
            String gatedWorkEffortId, String gatedMember) {
        for (TaskLoad.Alternative alternative : t.getAlternatives()) {
            TaskLoad onIt = alternative.load();
            if (!isTracked(onIt)) {
                continue;
            }
            List<String> candidates = alternative.option().isPrimary()
                    ? candidatesFor(onIt, gatedWorkEffortId, gatedMember) : ledger.membersOf(onIt.fixedAssetId);
            Timestamp finishBy = limit;
            int end = endOff;
            while (end >= earliestOff) {
                MrpCapacityScheduler.DayWindow window = notBeforeReady(onIt, candidates.get(0),
                        companionWindow(alternative.option(), candidates.get(0)));
                List<MrpCapacityScheduler.Result> results = placeBackward(onIt, candidates, end, finishBy, earliestOff,
                        window);
                if (results.isEmpty()) {
                    break;
                }
                List<Allocation> machine = allocationsOf(results);
                List<Allocation> held = new ArrayList<>();
                List<String> heldOn = new ArrayList<>();
                if (holdCompanions(alternative.option(), machine, held, heldOn)) {
                    return new Placement(alternative.option(), results, machine, held, heldOn);
                }
                ledger.releaseAll(machine);
                Timestamp started = startOfBookedWork(machine);
                if (started == null || !started.before(finishBy)) {
                    break;
                }
                finishBy = started;
                end = (int) Math.min(dayOffsetOf(finishBy.getTime()), (long) horizonDays - 1);
            }
        }
        return null;
    }

    /**
     * Hold every resource an option needs together with its machine, for the machine's hours. Each is tried as
     * itself, then its alternates in rank order (there are none unless the rule uses alternates), each a group's
     * members in turn. A resource with no tracked capacity is always free and is recorded as held. All or nothing:
     * when one cannot be held, what was held is handed back.
     *
     * @return whether every one was held
     */
    private boolean holdCompanions(MrpTaskResources.Option option, List<Allocation> machine, List<Allocation> held,
            List<String> heldOn) {
        for (MrpTaskResources.Companion companion : option.companions()) {
            String got = null;
            for (String candidate : companion.inRankOrder()) {
                ensureAsset(candidate);
                if (!ledger.isTracked(candidate)) {
                    got = candidate;
                    break;
                }
                for (String member : ledger.membersOf(candidate)) {
                    List<Allocation> taken = holdAlongside(member, machine);
                    if (taken != null) {
                        held.addAll(taken);
                        got = member;
                        break;
                    }
                }
                if (got != null) {
                    break;
                }
            }
            if (got == null) {
                ledger.releaseAll(held);
                held.clear();
                heldOn.clear();
                return false;
            }
            heldOn.add(got);
        }
        return true;
    }

    /**
     * Share a step among its options when no single one makes the date and the rule splits (MRS_SPLIT_ALT_RES): the
     * primary first, then each alternate in rank order, each taking the most whole units it can finish by
     * {@code limit} as one unbroken piece on one of its machines, with its simultaneous resources held beside it,
     * starting no earlier than {@code earliestOff}. Every piece pays its option's own setup.
     *
     * <p>All or nothing: when the pieces cannot cover the whole quantity, everything is handed back and null is
     * returned, so the order is placed as it would be without splitting. A step is divided only when it can be:
     * every option has a run time per unit and the quantity is a whole number of at least two.</p>
     *
     * @return the divided placement, or null with nothing booked
     */
    private Placement divideAcrossOptions(TaskLoad t, int endOff, Timestamp limit, int earliestOff) {
        if (!splitAmongAlternates || !t.isDivisible() || t.getAlternatives().size() < 2) {
            return null;
        }
        long unitsLeft = t.getQuantity().longValue();
        List<Placement> pieces = new ArrayList<>();
        for (TaskLoad.Alternative alternative : t.getAlternatives()) {
            if (unitsLeft <= 0L) {
                break;
            }
            TaskLoad onIt = alternative.load();
            if (!isTracked(onIt) || !onIt.isDivisible()) {
                continue;
            }
            Placement piece = null;
            long units = 0L;
            for (String machine : scheduler.orderedByRoom(ledger.membersOf(onIt.fixedAssetId), endOff)) {
                long[] placedUnits = new long[1];
                piece = largestPieceBackward(alternative, machine, endOff, limit, earliestOff, unitsLeft, placedUnits);
                if (piece != null) {
                    units = placedUnits[0];
                    break;
                }
            }
            if (piece != null) {
                pieces.add(piece);
                unitsLeft -= units;
            }
        }
        if (unitsLeft > 0L || pieces.isEmpty()) {
            for (Placement piece : pieces) {
                ledger.releaseAll(piece.machine);
                ledger.releaseAll(piece.held);
            }
            return null;
        }
        return Placement.divided(pieces);
    }

    /**
     * The largest piece of a step, at most {@code unitsWanted} units, that one machine of an option can finish by
     * {@code limit} with its simultaneous resources held beside it, found by halving the range between what is known
     * to fit and what is known not to: a dozen trial placements at most for a quantity in the thousands.
     *
     * @param placedUnits receives the units of the piece booked
     * @return the piece booked, or null with nothing booked when not even one unit fits
     */
    private Placement largestPieceBackward(TaskLoad.Alternative alternative, String machine, int endOff,
            Timestamp limit, int earliestOff, long unitsWanted, long[] placedUnits) {
        TaskLoad onIt = alternative.load();
        MrpCapacityScheduler.DayWindow window = notBeforeReady(onIt, machine,
                companionWindow(alternative.option(), machine));
        long finish = workOffsetOf(machine, endOff, limit);
        long room = ledger.windowUsableMillis(machine, earliestOff, endOff);
        long fits = 0L;
        long failsAt = Math.min(unitsWanted, MrpCapacityScheduler.maxUnitsSchedulable(room, onIt.getSetupMillis(),
                onIt.getPerUnitMillis())) + 1L;
        if (failsAt <= 1L) {
            return null;
        }
        // Try the most it might take first: a machine with the room usually takes it, and is then placed once.
        long trying = failsAt - 1L;
        while (trying > fits) {
            Placement trial = pieceBackward(alternative, machine, endOff, finish, earliestOff, window, trying);
            if (trial != null) {
                if (trying == failsAt - 1L) {
                    placedUnits[0] = trying;
                    return trial;
                }
                ledger.releaseAll(trial.machine);
                ledger.releaseAll(trial.held);
                fits = trying;
            } else {
                failsAt = trying;
            }
            trying = fits + (failsAt - fits) / 2L;
        }
        if (fits <= 0L) {
            return null;
        }
        placedUnits[0] = fits;
        return pieceBackward(alternative, machine, endOff, finish, earliestOff, window, fits);
    }

    /** A piece of {@code units} units on one machine of an option, booked with its resources, or null. */
    private Placement pieceBackward(TaskLoad.Alternative alternative, String machine, int endOff, long finish,
            int earliestOff, MrpCapacityScheduler.DayWindow window, long units) {
        TaskLoad onIt = alternative.load();
        MrpCapacityScheduler.Result r = scheduler.scheduleBackward(machine, endOff, finish,
                onIt.getSetupMillis() + units * onIt.getPerUnitMillis(), window);
        if (!r.isScheduled()) {
            return null;
        }
        if (r.getStartDayOffset() < earliestOff) {
            ledger.releaseAll(r.getAllocations());
            return null;
        }
        List<Allocation> held = new ArrayList<>();
        List<String> heldOn = new ArrayList<>();
        if (!holdCompanions(alternative.option(), r.getAllocations(), held, heldOn)) {
            ledger.releaseAll(r.getAllocations());
            return null;
        }
        return new Placement(alternative.option(), List.of(r), r.getAllocations(), held, heldOn);
    }

    /**
     * For an order late anyway, when the rule splits: the step shared among its options so that it ends as early as
     * it can, kept only when that ends before {@code single}, the best single option already booked, or when no
     * single option fits inside the horizon. Each day from {@code startOff} on is tried as the day every piece must
     * finish by; the first on which the whole quantity fits is the earliest.
     *
     * @param single the best single option, booked; null when none fits inside the horizon
     * @return the placement to keep, booked: the division, or the single option re-booked as it was
     */
    private Placement divideForwardIfEarlier(TaskLoad t, int startOff, Timestamp requiredByDate, Placement single) {
        if (!splitAmongAlternates || !t.isDivisible() || t.getAlternatives().size() < 2) {
            return single;
        }
        Timestamp singleEnd = single == null ? null : endOfBookedWork(single.machine);
        if (single != null) {
            ledger.releaseAll(single.machine);
            ledger.releaseAll(single.held);
        }
        int lastDay = singleEnd == null ? horizonDays - 1
                : (int) Math.min(dayOffsetOf(singleEnd.getTime()), (long) horizonDays - 1);
        for (int day = Math.max(0, startOff); day <= lastDay; day++) {
            Placement divided = divideAcrossOptions(t, day, dayStart(day + 1), startOff);
            if (divided == null) {
                continue;
            }
            Timestamp end = endOfBookedWork(divided.machine);
            if (singleEnd == null || (end != null && end.before(singleEnd))) {
                return divided;
            }
            ledger.releaseAll(divided.machine);
            ledger.releaseAll(divided.held);
            break;
        }
        return single == null ? null : placeForwardOnOptions(t, startOff, requiredByDate);
    }

    /**
     * A machine's hours for the step its order's parts gate, narrowed to the moment the parts are ready: closed on
     * every day before it, and opening at that moment on its day. Without it, a step placed on one of several
     * resources started at the shift's opening on that day, before its parts existed, while the order's own dates
     * started when they did; the resources were then compared, and booked, on hours the step could not use. The
     * step's single machine needs none of this, since the hours before the parts are held on it.
     *
     * @return {@code window} unchanged for any other step, or for an order waiting for nothing
     */
    private MrpCapacityScheduler.DayWindow notBeforeReady(TaskLoad task, String machineKey,
            MrpCapacityScheduler.DayWindow window) {
        if (readyAt == null || !task.workEffortId.equals(readyTaskId)) {
            return window;
        }
        long readyDay = dayOffsetOf(readyAt.getTime());
        if (readyDay < 0L) {
            return window;
        }
        long readyOffset = readyDay < horizonDays ? workOffsetOf(machineKey, (int) readyDay, readyAt) : 0L;
        return new MrpCapacityScheduler.DayWindow() {
            @Override
            public long opens(int dayOffset) {
                if (dayOffset < readyDay) {
                    return Long.MAX_VALUE;
                }
                return dayOffset == readyDay ? Math.max(window.opens(dayOffset), readyOffset) : window.opens(dayOffset);
            }

            @Override
            public long closes(int dayOffset) {
                return window.closes(dayOffset);
            }
        };
    }

    /**
     * The hours of each day a machine may work for an option: the hours every resource the option needs together
     * with the machine also works. A die with a shorter day than its press, for example on a day the press has
     * overtime and the die has none, narrows the press's day to the die's, so the work is placed where both are
     * there instead of being refused for the hours the die is not.
     *
     * <p>A resource that may be replaced by its alternates offers the hours any of them works, from the earliest
     * opening to the latest close; a group offers its first member's, since members share a shift. A resource with
     * no tracked calendar narrows nothing. Bookings already on a resource are not part of the window: holding it
     * beside the machine checks those, and a clash is retried as before.</p>
     *
     * @param machineKey the machine the work is placed on, or the first of the group's machines it may be placed on
     * @return the whole day for an option needing no other resource
     */
    private MrpCapacityScheduler.DayWindow companionWindow(MrpTaskResources.Option option, String machineKey) {
        List<List<String>> needed = new ArrayList<>();
        for (MrpTaskResources.Companion companion : option.companions()) {
            List<String> choices = new ArrayList<>();
            for (String candidate : companion.inRankOrder()) {
                ensureAsset(candidate);
                if (!ledger.isTracked(candidate)) {
                    choices = null;
                    break;
                }
                choices.add(ledger.membersOf(candidate).get(0));
            }
            if (choices != null) {
                needed.add(choices);
            }
        }
        if (needed.isEmpty()) {
            return MrpCapacityScheduler.DayWindow.WHOLE_DAY;
        }
        return new MrpCapacityScheduler.DayWindow() {
            @Override
            public long opens(int dayOffset) {
                long opens = 0L;
                for (List<String> choices : needed) {
                    long earliest = Long.MAX_VALUE;
                    for (String resource : choices) {
                        if (ledger.gross(resource, dayOffset) > 0L) {
                            earliest = Math.min(earliest, ledger.shiftStart(resource, dayOffset));
                        }
                    }
                    if (earliest == Long.MAX_VALUE) {
                        return Long.MAX_VALUE;
                    }
                    opens = Math.max(opens, earliest - ledger.shiftStart(machineKey, dayOffset));
                }
                return opens;
            }

            @Override
            public long closes(int dayOffset) {
                long closes = Long.MAX_VALUE;
                for (List<String> choices : needed) {
                    long latest = 0L;
                    for (String resource : choices) {
                        long gross = ledger.gross(resource, dayOffset);
                        if (gross > 0L) {
                            latest = Math.max(latest, ledger.shiftStart(resource, dayOffset)
                                    + gross / Math.max(1, ledger.parallelism(resource, dayOffset)));
                        }
                    }
                    closes = Math.min(closes, latest - ledger.shiftStart(machineKey, dayOffset));
                }
                return closes;
            }
        };
    }

    /**
     * Forward, for an order late anyway: book each option in turn from {@code startOff} on, its resources held
     * beside it, note whether it fits inside the horizon and when it ends, hand it back, and keep the least Short,
     * then the least Late, then the best ranked.
     *
     * @return the chosen option booked, or null when none fits inside the horizon
     */
    private Placement placeForwardOnOptions(TaskLoad t, int startOff, Timestamp requiredByDate) {
        List<TaskLoad.Alternative> options = t.getAlternatives();
        List<Long> shortUnits = new ArrayList<>();
        List<Long> lateMillis = new ArrayList<>();
        List<Integer> fromDays = new ArrayList<>();
        for (TaskLoad.Alternative alternative : options) {
            int fromDay = -1;
            Placement trial = null;
            if (isTracked(alternative.load())) {
                for (int day = startOff; day < horizonDays && trial == null; day++) {
                    trial = placeForwardAt(alternative, day);
                    fromDay = day;
                }
            }
            fromDays.add(trial == null ? -1 : fromDay);
            if (trial == null) {
                shortUnits.add(1L);
                lateMillis.add(Long.MAX_VALUE);
                continue;
            }
            Timestamp end = endOfBookedWork(trial.machine);
            shortUnits.add(0L);
            lateMillis.add(end == null ? 0L : Math.max(0L, end.getTime() - requiredByDate.getTime()));
            ledger.releaseAll(trial.machine);
            ledger.releaseAll(trial.held);
        }
        int best = MrpTaskResources.choose(shortUnits, lateMillis);
        if (best < 0 || fromDays.get(best) < 0) {
            return null;
        }
        return placeForwardAt(options.get(best), fromDays.get(best));
    }

    /** An option booked forward from a day with its resources held beside it, or null with nothing booked. */
    private Placement placeForwardAt(TaskLoad.Alternative alternative, int day) {
        TaskLoad onIt = alternative.load();
        List<String> machines = ledger.membersOf(onIt.fixedAssetId);
        MrpCapacityScheduler.Result r = scheduler.scheduleForwardOn(machines, day, onIt.totalTimeMillis,
                notBeforeReady(onIt, machines.get(0), companionWindow(alternative.option(), machines.get(0))));
        if (!r.isScheduled()) {
            return null;
        }
        List<Allocation> held = new ArrayList<>();
        List<String> heldOn = new ArrayList<>();
        if (!holdCompanions(alternative.option(), r.getAllocations(), held, heldOn)) {
            ledger.releaseAll(r.getAllocations());
            return null;
        }
        return new Placement(alternative.option(), List.of(r), r.getAllocations(), held, heldOn);
    }

    /**
     * An order's schedule with what it holds beside its machines and every resource each step was booked on: the
     * machines it ran on, by the key actually booked, then each resource held beside them for the same window.
     */
    private OrderSchedule withResources(List<TaskLoad> tasks, OrderSchedule schedule, List<Allocation> held,
            Map<String, Placement> placements) {
        schedule.heldAlongside = new ArrayList<>(held);
        Map<String, List<MrpTaskResources.Booking>> bookings = new LinkedHashMap<>();
        placements.forEach((workEffortId, whole) -> {
            List<MrpTaskResources.Booking> rows = new ArrayList<>();
            for (Placement p : whole.pieces.isEmpty() ? List.of(whole) : whole.pieces) {
                rows.addAll(rowsOf(p));
            }
            bookings.put(workEffortId, merged(rows));
        });
        schedule.resourceBookings = capacityOff ? primaryBookings(tasks, schedule.getTaskStartDates()) : bookings;
        return schedule;
    }

    /**
     * With capacity off, each step on its primary resource, from its start for its own time through that resource's
     * calendar, so the requirement records the load each primary carries - the input a capacity decision needs.
     */
    private Map<String, List<MrpTaskResources.Booking>> primaryBookings(List<TaskLoad> tasks,
            Map<String, Timestamp> starts) {
        Map<String, List<MrpTaskResources.Booking>> bookings = new LinkedHashMap<>();
        for (TaskLoad t : tasks) {
            Timestamp start = starts.get(t.workEffortId);
            if (t.fixedAssetId == null || t.totalTimeMillis <= 0L || start == null) {
                continue;
            }
            long[] window = workWindowForward(dayOf(t), start, t.totalTimeMillis);
            bookings.put(t.workEffortId, List.of(new MrpTaskResources.Booking(primaryOf(t), null, start,
                    new Timestamp(window[1]), t.totalTimeMillis)));
        }
        return bookings;
    }

    /** What one placement booked: its machines, then each resource held beside them for the same window. */
    private List<MrpTaskResources.Booking> rowsOf(Placement p) {
        List<MrpTaskResources.Booking> rows = new ArrayList<>();
        String machineType = (p.option == null || p.option.isPrimary()) ? null : MrpTaskResources.ALTERNATE;
        Map<String, List<Allocation>> byAsset = new LinkedHashMap<>();
        for (Allocation a : p.machine) {
            byAsset.computeIfAbsent(a.getAssetKey(), k -> new ArrayList<>()).add(a);
        }
        byAsset.forEach((asset, allocs) -> rows.add(new MrpTaskResources.Booking(asset, machineType,
                startOfBookedWork(allocs), endOfBookedWork(allocs), bookedWorkMillis(allocs))));
        Timestamp start = startOfBookedWork(p.machine);
        Timestamp end = endOfBookedWork(p.machine);
        long work = bookedWorkMillis(p.machine);
        for (String resource : p.heldOn) {
            rows.add(new MrpTaskResources.Booking(resource, MrpTaskResources.SIMULTANEOUS, start, end, work));
        }
        return rows;
    }

    /**
     * One row per resource: a resource booked by two pieces of a divided step, such as a die held beside both, is
     * recorded once, from the first piece's start to the last piece's end, with the time of both. Machines come
     * first, in the order they were booked, then the resources held beside them.
     */
    private static List<MrpTaskResources.Booking> merged(List<MrpTaskResources.Booking> rows) {
        Map<String, MrpTaskResources.Booking> byResource = new LinkedHashMap<>();
        for (MrpTaskResources.Booking row : rows) {
            byResource.merge(row.fixedAssetId(), row, (a, b) -> new MrpTaskResources.Booking(a.fixedAssetId(),
                    a.assocTypeId(), earlier(a.start(), b.start()), later(a.end(), b.end()), a.millis() + b.millis()));
        }
        List<MrpTaskResources.Booking> machines = new ArrayList<>();
        List<MrpTaskResources.Booking> beside = new ArrayList<>();
        for (MrpTaskResources.Booking row : byResource.values()) {
            if (MrpTaskResources.SIMULTANEOUS.equals(row.assocTypeId())) {
                beside.add(row);
            } else {
                machines.add(row);
            }
        }
        machines.addAll(beside);
        return machines;
    }

    /**
     * Hold the next step placed forward back to the moment the work ahead of it is done: the step before it finished,
     * or its parts arrived. Its machine may be free earlier that day, but the step has nothing to work on yet, and
     * starting it there would also date the order's completion before its last step ends.
     *
     * @param readyAt that moment; null when nothing holds the step back
     */
    private void holdForwardPlacementTo(Timestamp readyAt) {
        if (readyAt == null) {
            return;
        }
        int day = (int) Math.max(0L, Math.min(dayOffsetOf(readyAt.getTime()), (long) horizonDays - 1));
        scheduler.startNoEarlierThan(day, assetKey -> workOffsetOf(assetKey, day, readyAt));
    }

    /**
     * Hold the machine idle in front of an order waiting for its parts, for an order that did NOT have to be
     * moved to respect them.
     *
     * <p>Placed to finish at its due moment, an order often lands after its parts by itself, without a material
     * floor pushing it there. The hours it waits through are just as unusable by it, and left uncharged they
     * would go to the next demand, which would run straight through them.</p>
     *
     * <p>Charged hours are not lost: each day's held stretch is offered to a later order that can finish inside
     * it, so a small job may still use the morning while a large one cannot.</p>
     */
    public void holdTimeAheadOf(List<TaskLoad> tasks, Timestamp peg) {
        if (peg == null || UtilValidate.isEmpty(tasks)) {
            return;
        }
        long pegDay = dayOffsetOf(peg.getTime());
        if (pegDay < 0) {
            return; // the parts were already due before this run began; nothing ahead of it to hold
        }
        int pegOffset = (int) Math.min(pegDay, (long) horizonDays - 1);
        // Allocations are deliberately kept: the hours are charged to nobody, which is what makes them held.
        reserveTimeAheadOfThePeg(pegOffset, peg, gatedMemberOf(tasks, pegOffset), true);
    }

    /**
     * Hold the machine idle in front of an order that is waiting for its parts, so nothing of lower priority is
     * planned into the gap.
     *
     * <p>Capacity is a bucket of work milliseconds per day, which records how much a day holds but not WHEN. An
     * order pegged to the afternoon consumed from that undifferentiated pool, so the morning it could not use
     * stayed on offer: the next demand was rendered into hours this order already occupies, and two orders came
     * back booked on one machine at one time. Charging the gap closes that - the hours in front of the peg are
     * taken off the day, and a later demand simply finds them gone.</p>
     *
     * <p>Demands are planned highest-first, so the hours given up here can only ever have gone to something
     * lower. Each held stretch is recorded as an idle window that a later order may use only if it fits whole
     * inside it, so the waiting order never moves (see {@link #fillIdleWindow}); the planning rule can forbid
     * even that.</p>
     *
     * <p>Whole days before the peg go too, not just the part-day in front of it: a demand waiting a week on a
     * delivery holds its machine for that week, pessimistic on purpose. Nothing before the run start is charged -
     * that time cannot be planned by anyone, so protecting it would only throw capacity away.</p>
     *
     * <p>The charge lands in the ordinary consumed counter, so anything reading utilisation off the ledger sees
     * these hours as busy while the machine stands still.</p>
     *
     * @param wholeDays whether the whole days before the peg's day are held too, or only the part of that day before it
     */
    private List<Allocation> reserveTimeAheadOfThePeg(int pegDayOffset, Timestamp pegMoment,
            String gatedMember, boolean wholeDays) {
        List<Allocation> reserved = new ArrayList<>();
        if (pegMoment == null || gatedMember == null) {
            return reserved;
        }
        for (int day = wholeDays ? 0 : pegDayOffset; day < pegDayOffset; day++) {
            long idle = ledger.usable(gatedMember, day);
            if (idle > 0L) {
                holdIdle(reserved, gatedMember, day, idle);
            }
        }
        // On the peg's own day, only the part before it. Work millis, not clock: machines running side by side
        // consume the bucket faster, which is the same conversion every rendered date uses.
        long shiftOpens = dayStartMillis(pegDayOffset) + ledger.shiftStart(gatedMember, pegDayOffset);
        long idleClock = pegMoment.getTime() - shiftOpens;
        if (idleClock > 0L) {
            long idleWork = Math.min(idleClock * ledger.parallelism(gatedMember, pegDayOffset),
                    ledger.usable(gatedMember, pegDayOffset));
            if (idleWork > 0L) {
                holdIdle(reserved, gatedMember, pegDayOffset, idleWork);
            }
        }
        return reserved;
    }

    /**
     * The machine a material peg actually gates: the first capacity-bearing step's machine, resolved to a
     * single member when that step names a group.
     *
     * <p>One machine, not the whole group. An order waiting for its parts will occupy one machine, so one
     * machine's hours are held in front of it; holding the group would deny its other machines to work that
     * could perfectly well run. The member is chosen the same way placement chooses — emptiest first, ties on
     * id — so the hours held and the machine the order lands on are the same one. Held on a different machine
     * they would protect capacity the order never uses, and the waiting order would find its own machine taken.
     * </p>
     *
     * @return the machine, or null when no step of this routing books machine time
     */
    private String gatedMemberOf(List<TaskLoad> tasks, int pegDayOffset) {
        TaskLoad first = firstTracked(tasks);
        return (first == null) ? null
                : scheduler.orderedByRoom(ledger.membersOf(first.fixedAssetId), pegDayOffset).get(0);
    }

    /** The routing's first capacity-bearing step, or null when none books machine time. */
    private TaskLoad firstTracked(List<TaskLoad> tasks) {
        for (TaskLoad task : tasks) {
            if (isTracked(task)) {
                return task;
            }
        }
        return null;
    }

    /**
     * Divide a step between a group's machines when no single machine can deliver it on time.
     *
     * <p>Tried only after every machine has been offered the whole order, because dividing costs a setup per
     * piece and an order that already meets its date gains nothing by finishing earlier — the same reasoning
     * that places work to finish when it is due rather than as early as the machine allows.</p>
     *
     * <p>Pieces are whole units, assigned emptiest machine first, at most one piece per machine. Each is
     * placed as an unbroken block on its own machine, so no piece is itself split. Whatever no machine can
     * take is left for the caller to report as unmet rather than quietly dropped.</p>
     *
     * <p>A step confined to one machine — the step a material peg gates — is never divided: its candidate list
     * holds a single machine, so there is nothing to divide it between.</p>
     *
     * @param limit the moment the step must finish by, measured per candidate machine
     * @param earliestOff first day material allows work to begin
     * @param window the part of each day the machines may use: the hours their simultaneous resources work
     * @return the placements, or an empty list when the step cannot or need not be divided
     */
    private List<MrpCapacityScheduler.Result> divideAcrossMembers(TaskLoad t, List<String> candidates,
            int endOff, Timestamp limit, int earliestOff, MrpCapacityScheduler.DayWindow window) {
        List<MrpCapacityScheduler.Result> pieces = new ArrayList<>();
        if (!t.isDivisible() || candidates.size() < 2) {
            return pieces;
        }
        long unitsWanted = t.getQuantity().longValue();
        long unitsLeft = unitsWanted;
        for (String candidate : scheduler.orderedByRoom(candidates, endOff)) {
            if (unitsLeft <= 0L) {
                break;
            }
            // What this machine could take if all its remaining hours were one run. The placement below is the
            // real test: it needs an UNBROKEN run, which this figure does not promise.
            long room = ledger.windowUsableMillis(candidate, earliestOff, endOff);
            long units = Math.min(MrpCapacityScheduler.maxUnitsSchedulable(room, t.getSetupMillis(),
                    t.getPerUnitMillis()), unitsLeft);
            long finish = workOffsetOf(candidate, endOff, limit);
            while (units > 0L) {
                MrpCapacityScheduler.Result r = scheduler.scheduleBackward(candidate, endOff, finish,
                        t.getSetupMillis() + units * t.getPerUnitMillis(), window);
                if (r.isScheduled() && r.getStartDayOffset() >= earliestOff) {
                    pieces.add(r);
                    unitsLeft -= units;
                    break;
                }
                if (r.isScheduled()) {
                    ledger.releaseAll(r.getAllocations()); // would start before its parts can be there
                }
                // The hours are there but not in one run, or not late enough. Offer this machine a smaller
                // piece rather than abandoning it: halving converges in a few steps and never splits a piece.
                units = units / 2L;
            }
        }
        if (unitsLeft >= unitsWanted) {
            // Nothing placed. Hand back anything provisional so the caller's own fallback is not competing
            // with this attempt's bookings.
            ledger.releaseAll(allocationsOf(pieces));
            pieces.clear();
        }
        return pieces;
    }

    /** Every allocation across a set of placements, for rendering a step divided between machines. */
    private static List<Allocation> allocationsOf(List<MrpCapacityScheduler.Result> results) {
        List<Allocation> all = new ArrayList<>();
        for (MrpCapacityScheduler.Result r : results) {
            all.addAll(r.getAllocations());
        }
        return all;
    }

    /**
     * The machines a step may run on: its group's members, or the single machine already committed to.
     *
     * <p>The step a peg gates is confined to the machine whose hours were held in front of it. Letting it
     * choose again would send it to the emptier neighbour — the held machine being, by then, the fuller one —
     * and the hours held would protect a machine the order never touches.</p>
     */
    private List<String> candidatesFor(TaskLoad task, String gatedWorkEffortId, String gatedMember) {
        if (gatedWorkEffortId != null && gatedWorkEffortId.equals(task.workEffortId)) {
            return List.of(gatedMember);
        }
        return ledger.membersOf(task.fixedAssetId);
    }

    /**
     * Where a clock moment falls inside one day's working window, as a work offset the ledger can use.
     *
     * <p>Work millis rather than clock millis, because that is the space bookings live in: machines running
     * side by side consume the bucket faster, which is the same conversion every rendered date uses. A moment
     * before the shift opens yields zero — nothing can be placed on that day — and one after it closes yields
     * the whole day, since the entire shift is then available to finish in.</p>
     */
    private long workOffsetOf(String assetKey, int dayOffset, Timestamp moment) {
        long gross = ledger.gross(assetKey, dayOffset);
        if (moment == null || gross <= 0L) {
            return gross;
        }
        long intoShift = moment.getTime() - (dayStartMillis(dayOffset) + ledger.shiftStart(assetKey, dayOffset));
        if (intoShift <= 0L) {
            return 0L;
        }
        return Math.min(intoShift * ledger.parallelism(assetKey, dayOffset), gross);
    }

    /**
     * Hold a resource for the same clock hours as a machine's work: the resource a routing task needs together with
     * its machine (a simultaneous resource), such as a die in a press.
     *
     * <p>Every piece of the machine's work is turned into the clock hours it runs between, and those hours into the
     * resource's own working window. Each must lie inside the resource's working hours that day and be booked by
     * nothing else. All or nothing: when one piece fails, what was held is handed back and null is returned, so the
     * caller can try another resource or another time.</p>
     *
     * @param companionKey the resource to hold
     * @param machine the machine's allocations for the work
     * @return the resource's allocations, or null when it cannot be held for all of them
     */
    List<Allocation> holdAlongside(String companionKey, List<Allocation> machine) {
        List<Allocation> held = new ArrayList<>();
        for (Allocation a : machine) {
            int d = a.getDayOffset();
            long clockFrom = withinWorkingTime(a.getAssetKey(), d, a.getStartOffsetMillis()).getTime();
            long clockTo = withinWorkingTime(a.getAssetKey(), d, a.getEndOffsetMillis()).getTime();
            long opens = dayStartMillis(d) + ledger.shiftStart(companionKey, d);
            int machines = Math.max(1, ledger.parallelism(companionKey, d));
            long from = (clockFrom - opens) * machines;
            long to = (clockTo - opens) * machines;
            if (!ledger.isFreeRange(companionKey, d, from, to)) {
                ledger.releaseAll(held);
                return null;
            }
            addIfPresent(held, ledger.debitRange(companionKey, d, from, to));
        }
        return held;
    }

    private static void addIfPresent(List<Allocation> target, Allocation allocation) {
        if (allocation != null) {
            target.add(allocation);
        }
    }

    /**
     * Remember where an idle window sits on the clock, so a later order small enough to finish inside it can use
     * it instead of the machine standing still.
     *
     * <p>The window begins where the day's booked work has already reached — shift opening plus what is consumed
     * so far — and runs for the idle span about to be charged. Both are converted from work time to clock time by
     * that day's machine count, the same conversion every rendered date uses.</p>
     */
    private IdleWindow recordIdleWindow(String assetKey, int dayOffset, long idleWork) {
        int machines = ledger.parallelism(assetKey, dayOffset);
        long from = bookedUpTo(assetKey, dayOffset);
        IdleWindow window = new IdleWindow(assetKey, from, from + idleWork / machines, machines);
        idleWindows.add(window);
        return window;
    }

    /** Charge a stretch of idle time to nobody, opening the window a later order may fill. */
    private void holdIdle(List<Allocation> held, String assetKey, int dayOffset, long idleWork) {
        IdleWindow window = recordIdleWindow(assetKey, dayOffset, idleWork);
        Allocation allocation = ledger.debit(assetKey, dayOffset, idleWork);
        if (allocation == null) {
            idleWindows.remove(window);
            return;
        }
        held.add(allocation);
        windowOfHold.put(allocation, window);
    }

    /**
     * Give back idle time held in front of an order that will not run after all, with the windows it opened. The
     * hours are free again and anyone may book them, so no order may still be placed in them as though they were
     * held: it would run on the machine at the same time as whatever booked them.
     */
    private void releaseIdleHold(List<Allocation> held) {
        ledger.releaseAll(held);
        for (Allocation allocation : held) {
            idleWindows.remove(windowOfHold.remove(allocation));
        }
    }

    /** The clock moment a day's booked work has reached: shift opening plus consumed work over the machines. */
    private long bookedUpTo(String assetKey, int dayOffset) {
        long consumed = ledger.gross(assetKey, dayOffset) - ledger.usable(assetKey, dayOffset);
        return dayStartMillis(dayOffset) + ledger.shiftStart(assetKey, dayOffset)
                + consumed / ledger.parallelism(assetKey, dayOffset);
    }

    /**
     * Place an order wholly inside an idle window left in front of an order waiting for its parts, or return null
     * when none can take it.
     *
     * <p>Two rules, and they are the whole of it. The window ENDS where the waiting order begins, so filling it
     * cannot move that order by a millisecond — the higher-priority demand never budges. And the work must fit
     * ENTIRELY in what is left of the window: an order that would run past the end is not started at all, because
     * splitting it around the waiting order would break the run in two and pay its setup twice, which the plan
     * charges only once.</p>
     *
     * <p>No capacity is debited here. Charging the idle span already took it off the day, so filling the window
     * is a re-labelling of hours the ledger has spent — which is also why a filler cannot overdraw the day.</p>
     *
     * <p>Limited to a routing with a SINGLE capacity-bearing step. "Fits entirely" has no clear meaning for work
     * that chains across machines, each with its own windows; such a routing simply queues normally.</p>
     */
    private OrderSchedule fillIdleWindow(List<TaskLoad> tasks, Map<String, Timestamp> starts,
            Timestamp requiredByDate) {
        if (!idleWindowFillingAllowed) {
            // MRP_CAPC_NONE: the window is held for the order that is waiting, and for nothing else. Idle
            // time is accepted as the price of not serving a lower-priority demand ahead of a higher one.
            return null;
        }
        TaskLoad only = null;
        for (TaskLoad task : tasks) {
            if (!isTracked(task)) {
                if (timeWithoutCapacity(task) > 0L) {
                    return null; // its time runs outside the window; queue normally
                }
                continue;
            }
            if (only != null) {
                return null; // more than one machine involved; queue normally
            }
            only = task;
        }
        if (only == null) {
            return null;
        }
        IdleWindow chosen = null;
        long workClock = 0L;
        // Windows are recorded against one MACHINE, since that is what was held idle. A filler naming the
        // group has to be matched against the same machine or it would never find the window at all.
        List<String> fillerRunsOn = ledger.membersOf(only.fixedAssetId);
        for (IdleWindow window : idleWindows) {
            if (!fillerRunsOn.contains(window.assetKey)) {
                continue;
            }
            long needs = only.totalTimeMillis / window.machines;
            if (needs <= 0L || window.remaining() < needs) {
                continue;
            }
            if (chosen == null || window.from < chosen.from) {
                chosen = window; // the earliest window that can take the whole job
                workClock = needs;
            }
        }
        if (chosen == null) {
            return null;
        }
        // Windows with nothing left are dropped as they are found: they accumulate one per order that waits for
        // parts, and every later order would otherwise re-examine them for the rest of the run.
        idleWindows.removeIf(window -> window.remaining() <= 0L);
        Timestamp from = new Timestamp(chosen.from);
        Timestamp to = new Timestamp(chosen.from + workClock);
        chosen.from += workClock; // what is left stays available to something smaller still
        starts.put(only.workEffortId, from);
        return new OrderSchedule(starts, from, to.after(requiredByDate), false, List.of(), to);
    }

    /** A stretch of machine time held idle in front of an order waiting for its parts. */
    private static final class IdleWindow {
        private final String assetKey;
        private final int machines;
        private long from;
        private final long to;

        private IdleWindow(String assetKey, long from, long to, int machines) {
            this.assetKey = assetKey;
            this.from = from;
            this.to = to;
            this.machines = machines;
        }

        private long remaining() {
            return to - from;
        }
    }

    /**
     * Render an order's clock window from what was booked, held to the moment its parts can actually be there.
     *
     * <p>Capacity is kept as a bucket of work milliseconds per day, so {@code earliestStartDate} reaches the
     * scheduler only as a day offset — "not before 12:55" cannot be expressed. Within a day the rendered start is
     * the shift opening plus whatever was already booked, which lands correctly when another order holds the
     * machine but collapses to the shift opening when the constraint is a child's completion or a delivery, since
     * nothing has consumed that time. Holding the window here keeps the start and the completion as ONE
     * calculation, owned by the scheduler: callers read the dates rather than reconstructing them, so there is
     * only one answer.</p>
     *
     * <p>Only the dates are held here; the skipped time itself is reserved by {@link #reserveTimeAheadOfThePeg}.</p>
     */
    private OrderSchedule rendered(Map<String, Timestamp> starts, List<TaskLoad> tasks,
            List<Allocation> allocations, Timestamp earliestStartDate, boolean late, boolean horizonExceeded,
            Timestamp untrackedStart, Timestamp untrackedEnd) {
        // Steps naming no machine book nothing, so they are taken in alongside the bookings: an order starting or
        // finishing with one starts or finishes when that step does.
        Timestamp start = firstNonNull(earlier(startOfBookedWork(allocations), untrackedStart),
                UtilValidate.isEmpty(tasks) ? null : starts.get(tasks.get(0).workEffortId));
        Timestamp completion = later(endOfBookedWork(allocations), untrackedEnd);
        if (earliestStartDate == null || start == null || !start.before(earliestStartDate)) {
            return new OrderSchedule(starts, start, late, horizonExceeded, allocations, completion);
        }
        long workMillis = bookedWorkMillis(allocations);
        Timestamp heldCompletion = (workMillis > 0L && completion != null)
                ? later(workingTimeEnd(lastAllocation(allocations).getAssetKey(), earliestStartDate, workMillis),
                        untrackedEnd)
                : completion;
        return new OrderSchedule(starts, earliestStartDate, late, horizonExceeded, allocations, heldCompletion);
    }

    /** Work milliseconds this order booked, across every day and asset it touches. */
    private static long bookedWorkMillis(List<Allocation> allocations) {
        long total = 0L;
        for (Allocation allocation : allocations) {
            total += allocation.getEndOffsetMillis() - allocation.getStartOffsetMillis();
        }
        return total;
    }

    /**
     * The allocation holding the last of this order's booked work: the latest day, then the latest end on it. Its
     * asset is the one whose calendar the completion is walked through. Null when there is none.
     */
    private static Allocation lastAllocation(List<Allocation> allocations) {
        int lastDay = -1;
        long lastEnd = 0L;
        Allocation last = null;
        for (Allocation allocation : allocations) {
            if (allocation.getDayOffset() > lastDay
                    || (allocation.getDayOffset() == lastDay && allocation.getEndOffsetMillis() > lastEnd)) {
                lastDay = allocation.getDayOffset();
                lastEnd = allocation.getEndOffsetMillis();
                last = allocation;
            }
        }
        return last;
    }

    /**
     * The dates a routing would occupy if it could only begin at {@code earliestStart}, walked through each
     * asset's working calendar and booking <b>nothing</b>.
     *
     * <p>A level that can make nothing this run still has to report its requirement, where it would have
     * started and where the work would have finished. It must not reserve machine time it cannot use, though:
     * debiting for output that never happens would deny a later demand capacity that is genuinely free. Always
     * late, and horizon-exceeded when the work runs past the fence — which is the very condition that left the
     * level unmakeable.</p>
     */
    public OrderSchedule unbookedSchedule(List<TaskLoad> tasks, Timestamp earliestStart) {
        Timestamp from = (earliestStart != null) ? earliestStart : new Timestamp(runStartDayMillis);
        Map<String, Timestamp> starts = new HashMap<>();
        Timestamp cursor = from;
        Timestamp orderStart = null;
        for (TaskLoad t : tasks) {
            // No work is booked here, so nothing else stops this order being dated over hours another order
            // already holds. An order reaching this method is one the fence could not take, which usually means
            // the machine is full - so the honest earliest start is when that machine next has time, not the
            // run's own start.
            Timestamp readyFrom = cursor;
            if (isTracked(t)) {
                Timestamp machineFree = firstFreeMoment(t.fixedAssetId);
                if (machineFree != null && machineFree.after(readyFrom)) {
                    readyFrom = machineFree;
                }
                // Behind any order already dated on this machine that cannot be made either.
                readyFrom = afterNotionalWork(t.fixedAssetId, readyFrom);
            }
            Timestamp taskStart;
            long time = timeWithoutCapacity(t);
            if (time > 0L) {
                long[] window = workWindowForward(dayOf(t), readyFrom, time);
                taskStart = new Timestamp(window[0]);
                cursor = new Timestamp(window[1]);
            } else {
                taskStart = nextWorkingMoment(t.fixedAssetId, readyFrom);
                cursor = workingTimeEnd(t.fixedAssetId, taskStart, t.totalTimeMillis);
            }
            starts.put(t.workEffortId, taskStart);
            if (orderStart == null) {
                orderStart = taskStart;
            }
        }
        boolean beyondHorizon = cursor != null && cursor.after(getHorizonEndDate());
        OrderSchedule unbooked = new OrderSchedule(starts, firstNonNull(orderStart, from), true, beyondHorizon,
                new ArrayList<>(), cursor);
        if (capacityOff) {
            unbooked.resourceBookings = primaryBookings(tasks, starts);
        }
        return unbooked;
    }

    /**
     * Record where an order, or the part of it that cannot be made this run, would have finished on this machine, so
     * the next order on it that cannot be made either is dated after it, in the order the demands were planned.
     * Nothing is booked: the hours stay free for any order that can use them.
     */
    public void holdNotionally(String fixedAssetId, Timestamp until) {
        if (fixedAssetId != null && until != null) {
            notionallyBusyUntil.merge(fixedAssetId, until.getTime(), Math::max);
        }
    }

    /** The later of {@code from} and the end of the would-be work already dated on this machine. */
    public Timestamp afterNotionalWork(String fixedAssetId, Timestamp from) {
        Long busyUntil = (fixedAssetId == null) ? null : notionallyBusyUntil.get(fixedAssetId);
        return (busyUntil == null || from == null || busyUntil <= from.getTime()) ? from : new Timestamp(busyUntil);
    }

    /**
     * The first moment this asset still has machine time, or the first working moment beyond the fence when it
     * has none left at all.
     *
     * <p>Within a day the position is the shift opening plus what is already booked, the same conversion every
     * rendered date uses — so an asset half consumed on a day reports the middle of that day, not its opening.
     * An asset full for the whole fence reports the next working moment after it, which is as precise as the
     * plan can honestly be: beyond the fence there is no capacity model to queue against.</p>
     */
    private Timestamp firstFreeMoment(String fixedAssetId) {
        for (int day = 0; day < horizonDays; day++) {
            if (ledger.usable(fixedAssetId, day) > 0L) {
                return new Timestamp(bookedUpTo(fixedAssetId, day));
            }
        }
        return nextWorkingMoment(fixedAssetId, getHorizonEndDate());
    }

    /**
     * Per-task start dates of the <b>ideal</b> backward schedule: what the due date demands, measured against each
     * asset's calendar and ignoring both existing load and the run's start.
     *
     * <p>Component need dates are taken from this, not from the finite schedule. If the finite plan has already
     * slipped, dating components off that slipped plan would quietly re-baseline the promise and hide the
     * procurement exception — a purchase would look on time precisely because the order it feeds was given up
     * on. The ideal dates can fall before now; that is the point, since it is what makes the purchase late.</p>
     *
     * <p>Walked from the due MOMENT back through each step's shifts, as the classic engine walks a routing through
     * its calendars, so a part is needed by the moment the step consuming it starts rather than by the start of
     * that step's day. A step naming no machine still takes its time, through the default calendar.</p>
     *
     * <p>Nothing is debited: this is a dating calculation, not a reservation.</p>
     */
    public Map<String, Timestamp> idealTaskStartDates(List<TaskLoad> tasks, Timestamp requiredByDate) {
        Map<String, Timestamp> starts = new HashMap<>();
        Timestamp end = requiredByDate;
        for (int i = tasks.size() - 1; i >= 0; i--) {
            TaskLoad t = tasks.get(i);
            if (isTracked(t) && t.totalTimeMillis > 0) {
                // Measured on ONE machine of a group, because that is how the work will actually run. Reading the
                // group's summed calendar here would compute the ideal against a rate the finite plan never uses,
                // and every pooled order would then show as late against its own ideal date.
                String idealAsset = ledger.membersOf(t.fixedAssetId).get(0);
                end = workStartBack(day -> projectedDay(idealAsset, day), end, t.totalTimeMillis,
                        "asset [" + idealAsset + "]", t.workEffortId);
            } else if (timeWithoutCapacity(t) > 0L) {
                end = workStartBack(dayOf(t), end, t.totalTimeMillis, calendarLabel(t),
                        t.workEffortId);
            }
            starts.put(t.workEffortId, end); // the previous task must finish before this one begins
        }
        return starts;
    }

    /**
     * When work of this length must start to finish by {@code end}, walking back through a calendar shift by shift:
     * the part of each shift before {@code end}, then whole earlier shifts.
     *
     * <p>For the ideal dates the calendar is read for every day, inside the horizon as well as beyond and before it:
     * an ideal date ignores the hours the run has already used up today and every other order's bookings, but never
     * a holiday, which is the calendar rather than load.</p>
     *
     * @param dayOf a day's {shift opening, work millis, machines running at once}, or null for a closed day
     * @param calendarOf what the calendar belongs to, for the warning when it offers no working time at all
     */
    private Timestamp workStartBack(LongFunction<long[]> dayOf, Timestamp end, long workMillis, String calendarOf,
            String workEffortId) {
        long remaining = workMillis;
        long until = end.getTime();
        long dayStart = MrpCapacityLedger.floorToDay(until);
        // A calendar with no working day at all would otherwise walk backwards for ever, since nothing ever reduces
        // the work left. Bounded generously: enough days to cover this work content at one working day a week, plus
        // a year. Reaching the bound means the calendar offers no usable time, which is a data problem worth
        // naming — the date it produces is arbitrary, and the order itself will already be reported short.
        long maxDaysBack = 366L + 7L * (workMillis / MrpCapacityLedger.MILLIS_PER_WORK_DAY + 1L);
        for (long daysWalked = 0L; daysWalked <= maxDaysBack; daysWalked++) {
            long[] shift = dayOf.apply(dayStart);
            if (shift != null && shift[1] > 0L) {
                int machines = (int) Math.max(1L, shift.length > 2 ? shift[2] : 1L);
                long opens = dayStart + shift[0];
                long windowEnd = Math.min(until, opens + shift[1] / machines);
                if (windowEnd > opens) {
                    long workThere = (windowEnd - opens) * machines;
                    if (remaining <= workThere) {
                        return new Timestamp(windowEnd - remaining / machines);
                    }
                    remaining -= workThere;
                }
            }
            until = dayStart;
            dayStart = MrpCapacityLedger.floorToDay(dayStart - 1L);
        }
        Debug.logWarning("Finite MRP: " + calendarOf + " offers no working time in its calendar, so no start can be"
                + " derived for " + workEffortId + "; check its TechDataCalendar", MODULE);
        return new Timestamp(dayStart);
    }

    /**
     * When work of this length, begun no earlier than {@code from}, starts and ends, walking forward through a
     * calendar shift by shift. Nothing is booked.
     *
     * @return {start millis, end millis}
     */
    private static long[] workWindowForward(LongFunction<long[]> dayOf, Timestamp from, long workMillis) {
        long remaining = workMillis;
        long cursor = from.getTime();
        long dayStart = MrpCapacityLedger.floorToDay(cursor);
        long started = -1L;
        long maxDays = 366L + 7L * (workMillis / MrpCapacityLedger.MILLIS_PER_WORK_DAY + 1L);
        for (long day = 0L; day <= maxDays; day++) {
            long[] shift = dayOf.apply(dayStart);
            if (shift != null && shift[1] > 0L) {
                int machines = (int) Math.max(1L, shift.length > 2 ? shift[2] : 1L);
                long opens = dayStart + shift[0];
                long begin = Math.max(cursor, opens);
                long closes = opens + shift[1] / machines;
                if (closes > begin) {
                    started = (started < 0L) ? begin : started;
                    long workThere = (closes - begin) * machines;
                    if (remaining <= workThere) {
                        return new long[] {started, begin + remaining / machines};
                    }
                    remaining -= workThere;
                }
            }
            // Twenty-six hours past a midnight is always inside the next local day, whether that day is 23, 24 or
            // 25 hours long, so flooring it finds the next midnight across a daylight-saving change too.
            dayStart = MrpCapacityLedger.floorToDay(dayStart + 26L * 60L * 60L * 1000L);
            cursor = dayStart;
        }
        return new long[] {started < 0L ? from.getTime() : started, cursor + remaining};
    }

    /**
     * Whether a calendar gives a day any working time, read as the ledger reads it: its week, with an exception day
     * ({@code TechDataCalendarExcDay}) such as a holiday over it. A calendar with no week to read, like no calendar at
     * all, leaves every day working.
     */
    boolean worksOn(String calendarId, Timestamp day) {
        long[] shift = (builder == null) ? null : builder.calendarShiftOn(calendarId, day.getTime());
        return shift == null || shift[1] > 0L;
    }

    /** Whether a calendar has a working week to read, as the ledger reads it; false when there is nothing to read. */
    boolean hasWorkingWeek(String calendarId) {
        return builder != null && builder.calendarShiftOn(calendarId, runStartMillis) != null;
    }

    /** A day of the calendar a step naming no machine is timed against, or null when there is none to read. */
    private long[] noMachineDay(long dayStartMillis) {
        return (builder == null) ? null
                : builder.calendarShiftOn(MrpCapacityBuilder.DEFAULT_CALENDAR_ID, dayStartMillis);
    }

    /**
     * How long a step takes without booking any capacity: its estimate when it names no machine the ledger tracks,
     * or when capacity is off, timed through the calendar {@link #dayOf} gives it; nothing when it carries no time or,
     * for a step naming no machine, there is no default calendar to time it by.
     */
    private long timeWithoutCapacity(TaskLoad t) {
        if (isTracked(t) || t.totalTimeMillis <= 0L) {
            return 0L;
        }
        if (capacityOff && t.fixedAssetId != null) {
            return t.totalTimeMillis;
        }
        return noMachineDay(runStartDayMillis) == null ? 0L : t.totalTimeMillis;
    }

    /**
     * The calendar a step taking no capacity is timed through: with capacity off, its primary resource's own day -
     * the ledger's inside the horizon, which carries exception days and overtime, the resource's calendar beyond it -
     * and otherwise, for a step naming no machine, the default calendar.
     */
    private LongFunction<long[]> dayOf(TaskLoad t) {
        if (capacityOff && t.fixedAssetId != null) {
            String machine = primaryOf(t);
            return day -> machineDay(machine, day);
        }
        return this::noMachineDay;
    }

    /** What {@link #dayOf} times a step against, for the warning when it offers no working time. */
    private String calendarLabel(TaskLoad t) {
        return capacityOff && t.fixedAssetId != null ? "asset [" + primaryOf(t) + "]" : "the default calendar";
    }

    /** The resource a step runs on with capacity off: the one it names, or the first member of the group it names. */
    private String primaryOf(TaskLoad t) {
        ensureAsset(t.fixedAssetId);
        return ledger.membersOf(t.fixedAssetId).get(0);
    }

    /** A resource's working day: {shift opening, working millis, machines at once}, or null when it does not work. */
    private long[] machineDay(String fixedAssetId, long dayStartMillis) {
        long gross = grossOn(fixedAssetId, dayStartMillis);
        return gross <= 0L ? null : new long[] {shiftStartOn(fixedAssetId, dayStartMillis), gross,
            machinesOn(fixedAssetId, dayStartMillis)};
    }

    private static Timestamp earlier(Timestamp a, Timestamp b) {
        return (a == null || (b != null && b.before(a))) ? b : a;
    }

    private static Timestamp later(Timestamp a, Timestamp b) {
        return (a == null || (b != null && b.after(a))) ? b : a;
    }

    /** The moment the run starts: the first moment work can be planned at. */
    public Timestamp getRunStartDate() {
        return new Timestamp(runStartMillis);
    }

    /** Release all capacity debited by a schedule attempt (used to undo a rejected quantity in the search). */
    public void release(OrderSchedule schedule) {
        if (schedule != null) {
            ledger.releaseAll(schedule.getAllocations());
            ledger.releaseAll(schedule.getHeldAlongside());
        }
    }

    /**
     * Whether a routing task consumes machine capacity. A task with no fixed asset, or one carrying no work at all
     * (neither setup nor run time), is <b>instantaneous</b>: it takes no capacity and adds no duration, so the
     * scheduler steps over it without advancing the day offset. Only a task with a tracked asset AND real work
     * competes for capacity.
     */
    private boolean isTracked(TaskLoad t) {
        // With capacity off no task competes for capacity: each takes its own time through its resource's calendar
        // (timeWithoutCapacity).
        if (capacityOff || t.fixedAssetId == null || t.totalTimeMillis <= 0L) {
            return false;
        }
        ensureAsset(t.fixedAssetId); // the hook, not the builder: see ensureAsset
        return ledger.isTracked(t.fixedAssetId);
    }

    /**
     * The clock moment the last of these bookings finishes: the latest day touched, then that day's shift start
     * plus the working time booked on it up to and including this order's slice. Machine time is booked in
     * whole-day buckets, so within a day the order sits after whatever was already booked — which is exactly the
     * offset each {@link Allocation} carries.
     *
     * @return end of work, or null when nothing was booked (an instantaneous routing)
     */
    private Timestamp endOfBookedWork(List<Allocation> allocations) {
        Allocation last = UtilValidate.isEmpty(allocations) ? null : lastAllocation(allocations);
        if (last == null) {
            return null;
        }
        // Allocations count WORK milliseconds. Machines running side by side consume that work in a fraction of
        // the clock time, so the offset is divided by how many run at once - otherwise a pooled batch's completion
        // is reported hours after the shift it actually finished in.
        return withinWorkingTime(last.getAssetKey(), last.getDayOffset(), last.getEndOffsetMillis());
    }

    /**
     * Convert a booked work-offset into a clock moment that is always inside working hours.
     *
     * <p>Normally the offset divided by the machines running at once lands inside the day, and that is the answer.
     * An offset that would convert to more clock time than the asset's own day holds is walked through the asset's
     * calendar instead, so the moment lands on a real working day at a real working hour rather than after the
     * shift has closed. It is a guard: a machine of a group books its own hours, so no booking produces one.</p>
     */
    private Timestamp withinWorkingTime(String fixedAssetId, int dayOffset, long workOffsetMillis) {
        long shiftOpens = dayStartMillis(dayOffset) + ledger.shiftStart(fixedAssetId, dayOffset);
        int machines = Math.max(1, ledger.parallelism(fixedAssetId, dayOffset));
        long clockIntoDay = workOffsetMillis / machines;
        long dayClock = ledger.gross(fixedAssetId, dayOffset) / machines;
        if (dayClock > 0L && clockIntoDay > dayClock) {
            return workingTimeEnd(fixedAssetId, new Timestamp(shiftOpens), workOffsetMillis);
        }
        return new Timestamp(shiftOpens + clockIntoDay);
    }

    /** First non-null of the two, so a routing that books no machine time still reports a start. */
    private static Timestamp firstNonNull(Timestamp preferred, Timestamp fallback) {
        return preferred != null ? preferred : fallback;
    }

    /**
     * The clock moment this order's booked work begins: the earliest day it touches, then that day's shift start
     * plus whatever was already booked on it before this order. Symmetric with {@link #endOfBookedWork}, so
     * consecutive orders sharing a machine hand over cleanly — the successor's start equals its predecessor's
     * finish instead of both reporting the start of the day bucket they share.
     *
     * @return start of work, or null when nothing was booked (an instantaneous routing)
     */
    private Timestamp startOfBookedWork(List<Allocation> allocations) {
        if (UtilValidate.isEmpty(allocations)) {
            return null;
        }
        int firstDay = Integer.MAX_VALUE;
        long startOffsetOnFirstDay = 0L;
        String assetOnFirstDay = null;
        for (Allocation allocation : allocations) {
            if (allocation.getDayOffset() < firstDay
                    || (allocation.getDayOffset() == firstDay
                            && allocation.getStartOffsetMillis() < startOffsetOnFirstDay)) {
                firstDay = allocation.getDayOffset();
                startOffsetOnFirstDay = allocation.getStartOffsetMillis();
                assetOnFirstDay = allocation.getAssetKey();
            }
        }
        if (firstDay == Integer.MAX_VALUE) {
            return null;
        }
        // As with the end of work, a booked offset is work rather than clock time.
        return withinWorkingTime(assetOnFirstDay, firstDay, startOffsetOnFirstDay);
    }

    /**
     * The next moment this asset could actually be working, at or after the given time. Inside that day's shift the
     * time itself is returned; at or past the shift's end (or on a non-working day) it rolls forward to the start of
     * the next day the asset works.
     *
     * <p>Used when one level is pegged to another's completion: parts finished as the shift closes cannot be worked
     * on that evening, so the consuming level starts when the plant next opens rather than at a moment no machine
     * is running. Returns the original time when no working day remains inside the horizon — the level then makes
     * nothing and its dates show it running past the fence.</p>
     */
    public Timestamp nextWorkingMoment(String fixedAssetId, Timestamp from) {
        if (from == null || fixedAssetId == null) {
            return from;
        }
        ensureAsset(fixedAssetId);
        long fromMillis = from.getTime();
        long diffDays = dayOffsetOf(fromMillis);
        int firstDay = (int) Math.max(0L, diffDays);
        for (int d = firstDay; d < horizonDays; d++) {
            long gross = ledger.gross(fixedAssetId, d);
            if (gross <= 0) {
                continue; // the asset does not work that day
            }
            long shiftOpens = dayStartMillis(d) + ledger.shiftStart(fixedAssetId, d);
            if (fromMillis <= shiftOpens) {
                return new Timestamp(shiftOpens);
            }
            if (fromMillis < shiftOpens + gross / ledger.parallelism(fixedAssetId, d)) {
                return from; // mid-shift: work can carry on right away
            }
        }
        // Nothing left inside the horizon. The moment still has to be one the plant could work, so project the
        // asset's weekly pattern past the fence rather than reporting a time no machine is running (an evening or
        // a weekend). Beyond the horizon there is no capacity model, so this is a date for the planner to read -
        // the quantity and shortfall fields say nothing can actually be made there.
        return nextWorkingMomentBeyondHorizon(fixedAssetId, from);
    }

    /**
     * The asset's first working moment beyond the horizon: the first day from {@code from} onwards that its
     * calendar actually opens, at that day's shift opening.
     *
     * <p>Read day by day from the calendar rather than from a weekly pattern, so a day the calendar closes —
     * a holiday, a shutdown — is skipped here as it would be inside the fence. A pattern alone would offer work
     * on a date the plant is shut, and the same calendar would then mean two different things either side of
     * the fence.</p>
     *
     * <p>Falls back to the given time when no working day can be found at all, which means the asset's calendar
     * offers none: a data problem the plan reports through the quantity it cannot make.</p>
     */
    private Timestamp nextWorkingMomentBeyondHorizon(String fixedAssetId, Timestamp from) {
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(MrpCapacityLedger.floorToDay(from.getTime()));
        // The moment's OWN day is tested first, exactly as inside the horizon, so a start already rolled forward
        // to a shift opening beyond the fence is not pushed on to the next working day.
        //
        // Bounded at a year rather than a fortnight: a fortnight is enough to meet any weekly pattern, but a
        // plant shutdown can close a calendar for longer than that, and the first working day after it is still
        // the honest answer.
        for (int i = 0; i <= 366; i++) {
            long dayStart = MrpCapacityLedger.floorToDay(cursor.getTimeInMillis());
            long[] shift = projectedDay(fixedAssetId, dayStart);
            if (shift != null && shift[1] > 0L) {
                long shiftOpens = dayStart + shift[0];
                if (from.getTime() <= shiftOpens) {
                    return new Timestamp(shiftOpens);
                }
                if (from.getTime() < shiftOpens + shift[1] / (int) Math.max(1L, shift[2])) {
                    return from; // mid-shift: work can carry on right away
                }
            }
            cursor.add(Calendar.DAY_OF_MONTH, 1);
        }
        return from;
    }

    /**
     * The asset's working week as learned from the horizon: weekday to {shift start, shift length}. Used to reason
     * about days beyond the planning window, where the ledger holds no capacity but the shop still keeps its
     * pattern — so a projected date is a real working moment rather than an evening or a weekend.
     */
    private Map<Integer, long[]> weeklyPattern(String fixedAssetId) {
        return weeklyPatternCache.computeIfAbsent(fixedAssetId, key -> {
            Map<Integer, long[]> pattern = new HashMap<>();
            for (int d = 0; d < horizonDays; d++) {
                long gross = ledger.gross(key, d);
                if (gross <= 0) {
                    continue;
                }
                Calendar day = Calendar.getInstance();
                day.setTimeInMillis(dayStartMillis(d));
                pattern.putIfAbsent(day.get(Calendar.DAY_OF_WEEK),
                        new long[] {ledger.shiftStart(key, d), gross, ledger.parallelism(key, d)});
            }
            return pattern;
        });
    }

    /**
     * When a run of this much machine time, begun at {@code from}, would actually finish — walking the asset's
     * working calendar rather than adding raw milliseconds. Work stops at each shift close and resumes at the next
     * working day's opening, so the answer is always a real shop-floor moment and never drifts into an evening or
     * across a weekend.
     *
     * <p>Days inside the horizon use the ledger's own capacity (including exception days); beyond it the asset's
     * weekly pattern is projected, since that is all that is known out there.</p>
     */
    public Timestamp workingTimeEnd(String fixedAssetId, Timestamp from, long workMillis) {
        if (from == null) {
            return null;
        }
        if (workMillis <= 0L || fixedAssetId == null) {
            return from;
        }
        Timestamp cursor = nextWorkingMoment(fixedAssetId, from);
        long remaining = workMillis;
        for (int guard = 0; guard < 500; guard++) {
            long dayStartMillis = MrpCapacityLedger.floorToDay(cursor.getTime());
            long shiftLength = grossOn(fixedAssetId, dayStartMillis);
            // Machines running side by side shorten the clock, not the shift: a pool of two offers 16 hours of
            // work across one 8-hour day. So the window is the gross divided by how many run at once, and each
            // millisecond of that window absorbs that many milliseconds of work.
            int machines = machinesOn(fixedAssetId, dayStartMillis);
            long shiftCloses = dayStartMillis + shiftStartOn(fixedAssetId, dayStartMillis) + shiftLength / machines;
            long clockLeftToday = shiftCloses - cursor.getTime();
            if (clockLeftToday > 0L) {
                long workToday = clockLeftToday * machines;
                if (remaining <= workToday) {
                    return new Timestamp(cursor.getTime() + remaining / machines);
                }
                remaining -= workToday;
            }
            Timestamp next = nextWorkingMoment(fixedAssetId, new Timestamp(shiftCloses + 1L));
            if (!next.after(cursor)) {
                break; // no pattern to advance through - stop rather than loop
            }
            cursor = next;
        }
        return new Timestamp(cursor.getTime() + remaining);
    }

    /**
     * An asset's working picture for a day outside the horizon: {shift opening, gross, machines}.
     *
     * <p>The real calendar answers first, so exception days — holidays, shutdowns — govern dates beyond the
     * fence and dates before the run alike, exactly as they do inside it. A configured closure is a fact about
     * the plant rather than a forecast, so it belongs in the finite dates and the ideal dates equally; leaving
     * it out beyond the fence made the same calendar mean two different things either side of it.</p>
     *
     * <p>The working week observed across the horizon stands in only when there is no calendar to consult — a
     * context built without a builder, or an asset never resolved.</p>
     */
    private long[] projectedDay(String fixedAssetId, long dayStartMillis) {
        if (builder != null) {
            long[] fromCalendar = builder.calendarDayOn(fixedAssetId, dayStartMillis);
            if (fromCalendar != null) {
                return fromCalendar;
            }
        }
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(dayStartMillis);
        return weeklyPattern(fixedAssetId).get(day.get(Calendar.DAY_OF_WEEK));
    }

    /** Shift length for a day: the ledger inside the horizon, the asset's calendar beyond it. */
    private long grossOn(String fixedAssetId, long dayStartMillis) {
        long diffDays = dayOffsetOf(dayStartMillis);
        if (diffDays >= 0 && diffDays < horizonDays) {
            return ledger.gross(fixedAssetId, (int) diffDays);
        }
        long[] shift = projectedDay(fixedAssetId, dayStartMillis);
        return shift == null ? 0L : shift[1];
    }

    /** Shift opening for a day: the ledger inside the horizon, the asset's calendar beyond it. */
    private long shiftStartOn(String fixedAssetId, long dayStartMillis) {
        long diffDays = dayOffsetOf(dayStartMillis);
        if (diffDays >= 0 && diffDays < horizonDays) {
            return ledger.shiftStart(fixedAssetId, (int) diffDays);
        }
        long[] shift = projectedDay(fixedAssetId, dayStartMillis);
        return shift == null ? 0L : shift[0];
    }

    /**
     * How many machines run at once on a day: the ledger inside the horizon, the weekly pattern beyond it.
     *
     * <p>Day-aware because a pool's members need not share a calendar. Dividing by the full member count on a
     * day when only some of them work halves the pool's window and puts its close at midday.</p>
     */
    private int machinesOn(String fixedAssetId, long dayStartMillis) {
        long diffDays = dayOffsetOf(dayStartMillis);
        if (diffDays >= 0 && diffDays < horizonDays) {
            return ledger.parallelism(fixedAssetId, (int) diffDays);
        }
        long[] shift = projectedDay(fixedAssetId, dayStartMillis);
        return (shift == null || shift.length < 3) ? 1 : (int) Math.max(1L, shift[2]);
    }

    private Timestamp dayStart(int dayOffset) {
        return new Timestamp(dayStartMillis(dayOffset));
    }

    public MrpCapacityLedger getLedger() {
        return ledger;
    }

    /**
     * The last instant inside the planning horizon. Supply that cannot be produced or delivered by then is
     * genuinely unobtainable for this run and must be shorted rather than merely delayed.
     */
    public Timestamp getHorizonEndDate() {
        return new Timestamp(dayStartMillis(horizonDays) - 1L);
    }

    /**
     * Remaining usable capacity on an asset from {@code fromDate} to the end of the horizon. Production cannot
     * begin before its material is on hand, so when a component arrives late the window that is actually
     * available to build in is only what is left after that arrival — sizing against the full horizon would
     * promise output there is no longer time to make.
     */
    public long windowUsableFrom(String fixedAssetId, Timestamp fromDate) {
        if (fromDate == null) {
            return ledger.windowUsableMillis(fixedAssetId, 0, Integer.MAX_VALUE);
        }
        long diffDays = dayOffsetOf(fromDate.getTime());
        // A moment beyond the plan has NO capacity available to it. Clamping the offset back into the horizon would
        // hand such a level the final planning day's capacity - time that exists before it can even begin.
        if (diffDays >= horizonDays) {
            return 0L;
        }
        int startOffset = (int) Math.max(0L, diffDays);
        // Every later day is available in full, but on the starting day only the part of the shift still ahead of
        // that moment can be worked, or a level beginning mid-afternoon would be credited with a full day's output.
        return ledger.windowUsableMillis(fixedAssetId, startOffset + 1, Integer.MAX_VALUE)
                + workableOnDayFrom(fixedAssetId, startOffset, fromDate.getTime(),
                        ledger.usable(fixedAssetId, startOffset));
    }

    /**
     * The working time an asset's calendar offers from {@code fromDate} to the end of the horizon, counted as
     * {@link #windowUsableFrom} counts what is left of it but as if nothing were booked. Set against what is left, it
     * tells time other work took apart from time there never was.
     *
     * @param fromDate the start of the span; null for the whole horizon
     */
    public long windowGrossFrom(String fixedAssetId, Timestamp fromDate) {
        long diffDays = fromDate == null ? 0L : dayOffsetOf(fromDate.getTime());
        if (diffDays >= horizonDays) {
            return 0L;
        }
        int startOffset = (int) Math.max(0L, diffDays);
        long total = 0L;
        for (int d = startOffset + 1; d < horizonDays; d++) {
            total += ledger.gross(fixedAssetId, d);
        }
        long firstDay = ledger.gross(fixedAssetId, startOffset);
        return total + (fromDate == null ? firstDay
                : workableOnDayFrom(fixedAssetId, startOffset, fromDate.getTime(), firstDay));
    }

    /**
     * Of the working time a day offers, what is still workable from a given moment: all of it when the moment is at
     * or before the shift opens, nothing once the shift has closed, and otherwise no more than the time left between
     * that moment and the close.
     *
     * @param remaining the day's time being counted: what is left of its capacity, or all of it
     */
    private long workableOnDayFrom(String fixedAssetId, int dayOffset, long fromMillis, long remaining) {
        if (remaining <= 0L) {
            return 0L;
        }
        long shiftOpens = dayStartMillis(dayOffset)
                + ledger.shiftStart(fixedAssetId, dayOffset);
        int machines = ledger.parallelism(fixedAssetId, dayOffset);
        long shiftCloses = shiftOpens + ledger.gross(fixedAssetId, dayOffset) / machines;
        if (fromMillis <= shiftOpens) {
            return remaining;
        }
        if (fromMillis >= shiftCloses) {
            return 0L;
        }
        return Math.min(remaining, (shiftCloses - fromMillis) * machines);
    }

    /** Ensure a fixed asset's capacity is resolved (calendar-expanded) and registered in the ledger. */
    public void ensureAsset(String fixedAssetId) {
        // An asset the ledger already holds needs no resolving, so this costs nothing on the hot path and lets a
        // pre-seeded ledger stand on its own without a builder behind it.
        if (fixedAssetId == null || ledger.isTracked(fixedAssetId)) {
            return;
        }
        builder.ensureAsset(fixedAssetId);
    }

    /**
     * The calendar whose working time an asset offers, so a run that is late for want of working time can name it.
     * Null when there is no asset, or no builder to have read its calendar.
     */
    public String calendarOf(String fixedAssetId) {
        if (fixedAssetId == null || builder == null) {
            return null;
        }
        ensureAsset(fixedAssetId);
        return builder.calendarOf(fixedAssetId);
    }

    /**
     * Each work center a routing's tasks would book, as it stands before they are booked: whether its calendar has
     * any working time between the run and {@code until}, whether the time still free on it in that span is too
     * little for the work the routing puts on it, and whether work booked on it took time that work needed. Read
     * before the level is scheduled, so its own booking never makes a work center look full.
     *
     * <p>A need at or before the run's start leaves a span with no length: no closed day took time from it, so it is
     * not a calendar constraint. Bookings are judged up to when the work would end on the free work center, when that
     * is after the need: work that could never meet its need is still made later by what others booked first.</p>
     *
     * @param tasks the routing's tasks at the level's quantity
     * @param until the level's need date
     * @return one entry per tracked work center, in routing order
     */
    public List<MrpConstraint.WorkCenter> workCentersBefore(List<TaskLoad> tasks, Timestamp until) {
        Map<String, Long> workByAsset = new LinkedHashMap<>();
        for (TaskLoad task : tasks) {
            // A step with a choice of resources is judged on every one it could have run on, each at its own time:
            // any of them being full is part of why the level is late.
            List<TaskLoad> judged = new ArrayList<>();
            if (task.hasAlternatives()) {
                for (TaskLoad.Alternative alternative : task.getAlternatives()) {
                    judged.add(alternative.load());
                    for (MrpTaskResources.Companion companion : alternative.option().companions()) {
                        for (String resource : companion.inRankOrder()) {
                            judged.add(new TaskLoad(task.workEffortId, resource,
                                    alternative.load().getTotalTimeMillis()));
                        }
                    }
                }
            } else {
                judged.add(task);
            }
            for (TaskLoad load : judged) {
                if (load.fixedAssetId == null || load.getTotalTimeMillis() <= 0L) {
                    continue;
                }
                if (builder != null) {
                    ensureAsset(load.fixedAssetId);
                }
                if (ledger.isTracked(load.fixedAssetId)) {
                    workByAsset.merge(load.fixedAssetId, load.getTotalTimeMillis(), Long::sum);
                }
            }
        }
        Timestamp runStart = new Timestamp(runStartMillis);
        List<MrpConstraint.WorkCenter> workCenters = new ArrayList<>();
        workByAsset.forEach((fixedAssetId, work) -> {
            long freeBefore = until == null ? 0L
                    : windowUsableFrom(fixedAssetId, runStart) - windowUsableFrom(fixedAssetId, until);
            boolean works = until != null && (!until.after(runStart) || worksBetween(fixedAssetId, runStart, until));
            Timestamp judgedUntil = later(until, workingTimeEnd(fixedAssetId, runStart, work));
            long free = windowUsableFrom(fixedAssetId, runStart) - windowUsableFrom(fixedAssetId, judgedUntil);
            long offered = windowGrossFrom(fixedAssetId, runStart) - windowGrossFrom(fixedAssetId, judgedUntil);
            workCenters.add(new MrpConstraint.WorkCenter(fixedAssetId, calendarOf(fixedAssetId), works,
                    work > freeBefore, free < Math.min(work, offered)));
        });
        return workCenters;
    }

    /**
     * The work centers of a short level as they stand to the horizon's end: full when what each can still make there
     * is less than the level's need, booked when work already booked on it took units it could otherwise have made of
     * it. A level that can start only after the horizon's end has a span with no length, which no closed day took
     * from it.
     *
     * @param unitsByAsset what each work center can still make from {@code from} to the horizon's end
     * @param unitsIfFree what each could make over the same span with nothing booked on it
     * @param need the level's need, in its own units
     * @param from when the level can start
     * @return one entry per work center of {@code unitsByAsset}, in its order
     */
    public List<MrpConstraint.WorkCenter> workCentersToHorizon(Map<String, Long> unitsByAsset,
            Map<String, Long> unitsIfFree, BigDecimal need, Timestamp from) {
        Timestamp horizonEnd = getHorizonEndDate();
        List<MrpConstraint.WorkCenter> workCenters = new ArrayList<>();
        unitsByAsset.forEach((fixedAssetId, units) -> {
            BigDecimal free = BigDecimal.valueOf(units);
            BigDecimal offered = BigDecimal.valueOf(unitsIfFree.getOrDefault(fixedAssetId, units));
            workCenters.add(new MrpConstraint.WorkCenter(fixedAssetId, calendarOf(fixedAssetId),
                    !horizonEnd.after(from) || worksBetween(fixedAssetId, from, horizonEnd),
                    free.compareTo(need) < 0, free.compareTo(need.min(offered)) < 0));
        });
        return workCenters;
    }

    /**
     * Whether an asset's calendar offers any working time between two moments inside the horizon, however much of
     * it is already booked. Tells a level that waited for working time to exist apart from one that waited for a
     * machine to come free.
     *
     * @param fixedAssetId the asset
     * @param from the start of the span, clamped to the run
     * @param until the end of the span, clamped to the horizon
     * @return true when the asset works at some moment of the span; false for no asset or an empty span
     */
    public boolean worksBetween(String fixedAssetId, Timestamp from, Timestamp until) {
        if (fixedAssetId == null || from == null || until == null || !until.after(from)) {
            return false;
        }
        if (builder != null) {
            ensureAsset(fixedAssetId);
        }
        int firstDay = (int) Math.max(0L, dayOffsetOf(from.getTime()));
        long lastDay = Math.min(horizonDays - 1L, dayOffsetOf(until.getTime()));
        for (int d = firstDay; d <= lastDay; d++) {
            long gross = ledger.gross(fixedAssetId, d);
            if (gross <= 0L) {
                continue;
            }
            long shiftOpens = dayStartMillis(d) + ledger.shiftStart(fixedAssetId, d);
            long shiftCloses = shiftOpens + gross / ledger.parallelism(fixedAssetId, d);
            if (shiftOpens < until.getTime() && shiftCloses > from.getTime()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Remaining usable capacity on an asset across the whole planning horizon. Bottleneck sizing uses this
     * (not a window ending at the due date) so a quantity that fits within the horizon but not before its due date is
     * <b>delayed</b> (made late), and only a quantity that exceeds the whole horizon is <b>shorted</b> —
     * matching the delay-then-short policy.
     */
    public long windowUsableToHorizon(String fixedAssetId) {
        return ledger.windowUsableMillis(fixedAssetId, 0, Integer.MAX_VALUE);
    }

    /** One routing task's capacity demand: its work effort id, fixed asset (may be null), and work time. */
    public static final class TaskLoad {
        private final String workEffortId;
        private final String fixedAssetId;
        private final long totalTimeMillis;
        private final long setupMillis;
        private final long perUnitMillis;
        private final BigDecimal quantity;
        /** The ways the task may run, best first; empty for a task with no alternate or simultaneous resource. */
        private final List<Alternative> alternatives;

        /**
         * One way to run a task: an option of its resources, and the task's load on that option's machine.
         *
         * @param option the machine and the resources it needs together with it
         * @param load the task's time on that machine
         */
        public record Alternative(MrpTaskResources.Option option, TaskLoad load) {
        }

        /**
         * A task whose time can be decomposed, so it may be divided between a machine group's machines.
         *
         * <p>The total is passed in rather than derived from setup and rate. The framework's own estimate
         * ({@code ProductionRun.getEstimatedTaskTime}) defaults a missing per-unit time to 1 ms and can be
         * replaced wholesale by a custom estimate service, so recomputing it here would silently move every
         * date in the plan. Setup and rate are carried alongside it purely so a piece of a divided task can
         * be costed.</p>
         *
         * @param setupMillis one-off setup, paid again by each piece when the task is divided
         * @param perUnitMillis run time per unit; 0 means the task cannot be divided
         * @param quantity units this load covers
         * @param totalTimeMillis the authoritative total for the whole quantity
         */
        public TaskLoad(String workEffortId, String fixedAssetId, long setupMillis, long perUnitMillis,
                BigDecimal quantity, long totalTimeMillis) {
            this.workEffortId = workEffortId;
            this.fixedAssetId = fixedAssetId;
            this.totalTimeMillis = totalTimeMillis;
            this.setupMillis = Math.max(0L, setupMillis);
            this.perUnitMillis = Math.max(0L, perUnitMillis);
            this.quantity = quantity == null ? BigDecimal.ZERO : quantity;
            this.alternatives = List.of();
        }

        /**
         * A task known only by its total — one indivisible block.
         *
         * <p>Used where the per-unit rate is unavailable or the total came from a custom estimate service.
         * Such a task is never divided across a group's machines: we cannot tell how much of the total is
         * setup, so we cannot tell what a second piece would cost.</p>
         */
        public TaskLoad(String workEffortId, String fixedAssetId, long totalTimeMillis) {
            this.workEffortId = workEffortId;
            this.fixedAssetId = fixedAssetId;
            this.totalTimeMillis = totalTimeMillis;
            this.setupMillis = totalTimeMillis;
            this.perUnitMillis = 0L;
            this.quantity = BigDecimal.ONE;
            this.alternatives = List.of();
        }

        private TaskLoad(TaskLoad base, List<Alternative> alternatives) {
            this.workEffortId = base.workEffortId;
            this.fixedAssetId = base.fixedAssetId;
            this.totalTimeMillis = base.totalTimeMillis;
            this.setupMillis = base.setupMillis;
            this.perUnitMillis = base.perUnitMillis;
            this.quantity = base.quantity;
            this.alternatives = List.copyOf(alternatives);
        }

        /**
         * This load with the ways it may run, best first. The first is the primary, whose load is this very task
         * on its own machine; the order is the order they are tried in.
         */
        public TaskLoad withAlternatives(List<Alternative> options) {
            return new TaskLoad(this, options);
        }

        /** The ways the task may run, best first; empty when it has only its own machine. */
        public List<Alternative> getAlternatives() {
            return alternatives;
        }

        /** Whether the task has an alternate or a simultaneous resource, and so is placed option by option. */
        public boolean hasAlternatives() {
            return alternatives.size() > 1
                    || (alternatives.size() == 1 && !alternatives.get(0).option().companions().isEmpty());
        }

        /** The routing task this load is for. */
        public String getWorkEffortId() {
            return workEffortId;
        }

        /** The machine (or machine group) the load runs on. */
        public String getFixedAssetId() {
            return fixedAssetId;
        }

        /** Machine time this task needs for the whole quantity (setup plus per-unit run time). */
        public long getTotalTimeMillis() {
            return totalTimeMillis;
        }

        /** One-off setup, paid again by every piece when the task is divided across machines. */
        public long getSetupMillis() {
            return setupMillis;
        }

        /** Run time per unit; 0 when unknown, which makes the task indivisible. */
        public long getPerUnitMillis() {
            return perUnitMillis;
        }

        public BigDecimal getQuantity() {
            return quantity;
        }

        /**
         * Whether this task may be divided between a group's machines.
         *
         * <p>Needs a per-unit rate to cost a piece, and at least two whole units to have anything to divide.
         * A fractional quantity is refused rather than rounded: rounding pieces up would build more than the
         * demand asked for, and rounding down would lose units without reporting them short.</p>
         */
        public boolean isDivisible() {
            return perUnitMillis > 0L
                    && quantity.stripTrailingZeros().scale() <= 0
                    && quantity.compareTo(BigDecimal.valueOf(2L)) >= 0;
        }
    }

    /**
     * Result of finite-scheduling a whole order: per-task starts, the order start, whether it was delayed,
     * whether it could not fully fit before the horizon (shorting needed), and the debits made (for release).
     */
    public static final class OrderSchedule {
        private final Map<String, Timestamp> taskStartDates;
        private final Timestamp requirementStartDate;
        private final boolean late;
        private final boolean horizonExceeded;
        private final List<Allocation> allocations;
        /** The real end of booked work; null when the routing booked no machine time. */
        private final Timestamp completionDate;
        /** What simultaneous resources were held beside the machines, handed back with them on release. */
        private List<Allocation> heldAlongside = List.of();
        /** Every resource each routing task was booked on, keyed by the task's workEffortId. */
        private Map<String, List<MrpTaskResources.Booking>> resourceBookings = Map.of();

        OrderSchedule(Map<String, Timestamp> taskStartDates, Timestamp requirementStartDate, boolean late,
                boolean horizonExceeded, List<Allocation> allocations, Timestamp completionDate) {
            this.taskStartDates = taskStartDates;
            this.requirementStartDate = requirementStartDate;
            this.late = late;
            this.horizonExceeded = horizonExceeded;
            this.allocations = allocations;
            this.completionDate = completionDate;
        }

        /**
         * When this order's output is actually finished: the moment the last booked machine time on its last
         * working day ends, not the whole of that day — otherwise the next batch, legitimately starting that same
         * day on the capacity left over, would appear to begin before its predecessor had finished.
         *
         * <p>Falls back to the last task's day when the routing booked no machine time at all (every step
         * instantaneous), which is the correct answer for work that takes no time.</p>
         */
        public Timestamp getCompletionDate() {
            if (completionDate != null) {
                return completionDate;
            }
            Timestamp latest = null;
            for (Timestamp start : taskStartDates.values()) {
                if (start != null && (latest == null || start.after(latest))) {
                    latest = start;
                }
            }
            return latest;
        }

        public Timestamp getRequirementStartDate() {
            return requirementStartDate;
        }

        /** When each routing task was placed to start, keyed by its workEffortId. */
        Map<String, Timestamp> getTaskStartDates() {
            return taskStartDates;
        }

        public boolean isLate() {
            return late;
        }

        /** True when the routing could not be fully placed before the planning horizon (needs shorting). */
        public boolean isHorizonExceeded() {
            return horizonExceeded;
        }

        List<Allocation> getAllocations() {
            return allocations;
        }

        List<Allocation> getHeldAlongside() {
            return heldAlongside;
        }

        /**
         * Every resource each routing task was booked on, keyed by the task's workEffortId: its machine, or the
         * machines of its group it was divided between, then each resource held beside it. Empty for an order the
         * horizon could not take, which books nothing.
         */
        public Map<String, List<MrpTaskResources.Booking>> getResourceBookings() {
            return resourceBookings;
        }
    }

    /**
     * Local midnight of a day offset, walked through the calendar rather than added as a multiple of 24 hours.
     *
     * <p>A local day is 23 or 25 hours long across a daylight-saving change, so adding fixed 24-hour blocks to
     * the run's first midnight drifts off the real day boundary as soon as the horizon spans one. Every bucket
     * after the change would then be mis-indexed and, because shift openings are measured from the day's start,
     * every clock time this class reports beyond it would be an hour out.</p>
     */
    private long dayStartMillis(int dayOffset) {
        if (dayOffset >= 0 && dayOffset < dayStarts.length) {
            return dayStarts[dayOffset];
        }
        Calendar cursor = Calendar.getInstance();
        cursor.setTimeInMillis(runStartDayMillis);
        cursor.add(Calendar.DAY_OF_MONTH, dayOffset);
        return MrpCapacityLedger.floorToDay(cursor.getTimeInMillis());
    }

    /** Which day bucket a moment falls in, by real local days rather than fixed 24-hour blocks. */
    private int dayOffsetOf(long epochMillis) {
        long floored = MrpCapacityLedger.floorToDay(epochMillis);
        int estimate = (int) Math.floorDiv(floored - runStartDayMillis, MS_DAY);
        // The flat estimate can be one out either side once a daylight-saving change is in range; the real
        // boundary settles it.
        for (int candidate = estimate - 1; candidate <= estimate + 1; candidate++) {
            if (dayStartMillis(candidate) == floored) {
                return candidate;
            }
        }
        return estimate;
    }
}
