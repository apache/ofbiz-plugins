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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ofbiz.base.util.Debug;
import org.apache.ofbiz.base.util.UtilDateTime;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.base.util.UtilValidate;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.GenericEntityException;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.condition.EntityCondition;
import org.apache.ofbiz.entity.condition.EntityOperator;
import org.apache.ofbiz.entity.util.EntityQuery;

/**
 * Loads what each source can spare (design §7.13–7.19) as a {@link MrpSourceProfile}, once per source and product
 * per run, and hands the same object back for every later question, so a claim made by one shortfall is seen by
 * the next.
 *
 * <p>Firm is the whole test. Receipts: approved purchase and production run requirements on their required-by
 * date, purchase orders on the date the engine itself dates them, open production runs' output on their estimated
 * completion, approved transfers into the source on their required-by date, and stock in flight into it on its
 * receive date, else its send date plus the pair's transit. Demand: sales orders exactly as the engine collects
 * them (§7.15), open production runs' components less what was issued, and non-serialised stock in flight out of
 * it on its send date — a serialised item in flight is already off the on-hand count by its status (§7.17).
 * Forecasts and approved-but-unreleased production run requirements are intentions, and are not read (§7.16).</p>
 *
 * <p>Each demand is ranked by the source's own ladder, so {@link MrpSourceProfile} can give a transfer only what
 * the source's own run would. A source whose ladder does not name transfer requirements is not asked at all.</p>
 *
 * <p>Claims: approved transfer requirements on the source, and — in a group run — the transfer requirements
 * proposed earlier in this run by its members, which survive the run's up-front wipe and so can only be this run's.
 * A proposal from any earlier run is never read: reviewing proposals before the next run is the planning process's
 * job. Every claim counts against a new request whatever its ship date: nothing already claimed is promised
 * again. Every residual a source holds claims its parts as well as its product (decision 2026-10-09, item 11): one
 * given to it in this run had them claimed on the run's network when it was given, and they are read from there; one
 * approved in an earlier run has them claimed here, from the bill of materials, when the source's book is read.</p>
 *
 * <p>Each kind of document is read once per source per run, into a {@link SourceBook} grouped by product, and a
 * product's profile is built from that book: reading the source's order book again for every product would cost
 * products × sources × the whole book. The book is read before the first profile of its source, and so before
 * the first claim this run makes on that source, so nothing it holds can be counted twice.</p>
 *
 * <p>Writes nothing, explodes nothing, books no capacity.</p>
 */
public final class MrpSourcePosition implements MrpTransferSearch.Sources {

    private static final String MODULE = MrpSourcePosition.class.getName();
    private static final List<String> IN_FLIGHT = UtilMisc.toList("IXF_REQUESTED", "IXF_SCHEDULED", "IXF_EN_ROUTE");
    private static final List<String> FINISHED_RUN = UtilMisc.toList("PRUN_CLOSED", "PRUN_COMPLETED",
            "PRUN_CANCELLED");
    /** Marks a source that does not stock the product, so the miss is cached as well. */
    private static final MrpSourceProfile NOT_STOCKED = new MrpSourceProfile(BigDecimal.ZERO, BigDecimal.ZERO, 0,
            new Timestamp(0));

    /** Stock already leaving was committed before anything this run ranks, so it is ahead of every class. */
    private static final int ALREADY_LEAVING = Integer.MIN_VALUE;

    /** A dated quantity: a receipt or a claim. */
    private record Dated(Timestamp date, BigDecimal quantity) { }

    /** A dated demand, ranked on the source's own ladder. */
    private record Ranked(int rank, Timestamp date, BigDecimal quantity) { }

    /**
     * One source's documents, read once and grouped by product, each product's entries kept in reading order.
     * Dates are already floored at the run's start, so a profile is built from the book exactly as it would be
     * from the documents themselves.
     */
    private static final class SourceBook {
        private final MrpDemandPriority ladder;
        private final Map<String, List<Dated>> receipts = new HashMap<>();
        private final Map<String, List<Ranked>> demands = new HashMap<>();
        private final Map<String, List<Dated>> claims = new HashMap<>();
        /** Approved residuals on the source inside the horizon, by product, whose parts are claimed too. */
        private final Map<String, BigDecimal> heldResiduals = new LinkedHashMap<>();

        SourceBook(MrpDemandPriority ladder) {
            this.ladder = ladder;
        }

        void receipt(String productId, Timestamp date, BigDecimal quantity) {
            receipts.computeIfAbsent(productId, k -> new ArrayList<>()).add(new Dated(date, quantity));
        }

        void demand(String productId, int rank, Timestamp date, BigDecimal quantity) {
            demands.computeIfAbsent(productId, k -> new ArrayList<>()).add(new Ranked(rank, date, quantity));
        }

        void claim(String productId, Timestamp date, BigDecimal quantity) {
            claims.computeIfAbsent(productId, k -> new ArrayList<>()).add(new Dated(date, quantity));
        }
    }

    private final Delegator delegator;
    private final Timestamp now;
    private final Timestamp horizonEnd;
    private final MrpTransferSettings settings;
    private final MrpTransferNetwork network;
    private final MrpTransferSearch.Making making;
    /** The batch of the group run the destination is planned in, whose drafts a source has been given; or null. */
    private final String mrpBatchId;
    private final Map<String, MrpSourceProfile> profiles = new HashMap<>();
    private final Map<String, SourceBook> books = new HashMap<>();

    /**
     * One per destination run: every source is read as of the run's start and netted up to the run's horizon, so
     * what a source can spare is judged over the same window the destination plans.
     *
     * @param now the run's start; documents dated before it count from it
     * @param horizonEnd the end of the run's planning horizon; demand due after it is not netted
     * @param settings whose rule decides whether a source keeps its minimum stock
     * @param network the run's lanes, for the transit of stock already in flight and the run's own members
     */
    public MrpSourcePosition(Delegator delegator, Timestamp now, Timestamp horizonEnd, MrpTransferSettings settings,
            MrpTransferNetwork network) {
        this(delegator, now, horizonEnd, settings, network, null);
    }

    /**
     * As the position above, also told how products are made, so the parts of the residuals a source already holds
     * are claimed with them (decision 2026-10-09, item 11, agreed refinement).
     *
     * @param making each product's bill of materials; null when none is known, so held residuals claim no parts
     */
    public MrpSourcePosition(Delegator delegator, Timestamp now, Timestamp horizonEnd, MrpTransferSettings settings,
            MrpTransferNetwork network, MrpTransferSearch.Making making) {
        this(delegator, now, horizonEnd, settings, network, making, null);
    }

    /**
     * As the position above, for a destination planned in a facility-group run: a source has also been given the
     * transfer requirements the run's members planned before it proposed, still drafts of the run.
     *
     * @param mrpBatchId the batch of the group run; null outside one, where only approved transfers are on a source
     */
    public MrpSourcePosition(Delegator delegator, Timestamp now, Timestamp horizonEnd, MrpTransferSettings settings,
            MrpTransferNetwork network, MrpTransferSearch.Making making, String mrpBatchId) {
        this.delegator = delegator;
        this.now = now;
        this.horizonEnd = horizonEnd;
        this.settings = settings;
        this.network = network;
        this.making = making;
        this.mrpBatchId = mrpBatchId;
    }

    @Override
    public MrpSourceProfile profile(String sourceFacilityId, String productId) {
        String key = sourceFacilityId + "|" + productId;
        MrpSourceProfile profile = profiles.get(key);
        if (profile == null) {
            // The source's book comes first: reading it claims the parts of the residuals the source holds, which
            // loads the profiles of those parts - possibly this one - so none is built twice.
            readBook(sourceFacilityId);
            profile = profiles.get(key);
            if (profile == null) {
                profile = load(sourceFacilityId, productId);
                profiles.put(key, profile);
            }
        }
        return profile == NOT_STOCKED ? null : profile;
    }

    /**
     * Reads the source's book the first time any of its products is asked about, then claims the parts of each
     * residual it holds from an earlier run, product by product, so no request in this run counts them as spare.
     * A failed read is logged and left for the next question to retry; the product asked about is then not offered.
     */
    private void readBook(String source) {
        if (books.containsKey(source)) {
            return;
        }
        SourceBook book;
        try {
            book = book(source);
        } catch (GenericEntityException e) {
            Debug.logError(e, "Constrained MRP: could not read what " + source + " can spare; it is not offered as a "
                    + "source", MODULE);
            return;
        }
        if (making != null) {
            for (Map.Entry<String, BigDecimal> held : book.heldResiduals.entrySet()) {
                MrpTransferSearch.claimHeldResidualParts(part -> profile(source, part), making, held.getKey(),
                        held.getValue(), now, horizonEnd);
            }
        }
    }

    @Override
    public boolean plansTransferRequirements(String sourceFacilityId) {
        return settings.plansTransferRequirements(sourceFacilityId);
    }

    /**
     * Claims the part on the source's profile and on the run's network, so the members planned after this one,
     * each reading the source afresh, find it claimed too (decision 2026-10-09, item 11).
     */
    @Override
    public void claimComponent(String sourceFacilityId, String productId, Timestamp date, BigDecimal quantity) {
        MrpTransferSearch.Sources.super.claimComponent(sourceFacilityId, productId, date, quantity);
        network.claimPart(sourceFacilityId, productId, date, quantity);
    }

    private MrpSourceProfile load(String source, String productId) {
        try {
            GenericValue productFacility = EntityQuery.use(delegator).from("ProductFacility")
                    .where("facilityId", source, "productId", productId).queryOne();
            if (productFacility == null) {
                return NOT_STOCKED;
            }
            BigDecimal floor = settings.keepsMinimumStock(source) && productFacility.getBigDecimal("minimumStock")
                    != null ? productFacility.getBigDecimal("minimumStock") : BigDecimal.ZERO;
            SourceBook book = book(source);
            MrpSourceProfile profile = new MrpSourceProfile(movableOnHand(source, productId), floor,
                    book.ladder.rankOf(MrpConstrainedService.Demand.PRIORITY_TRANSFER_REQ), horizonEnd);
            for (Dated receipt : book.receipts.getOrDefault(productId, List.of())) {
                profile.addReceipt(receipt.date(), receipt.quantity());
            }
            for (Ranked demand : book.demands.getOrDefault(productId, List.of())) {
                profile.addDemand(demand.rank(), demand.date(), demand.quantity());
            }
            for (Dated claim : book.claims.getOrDefault(productId, List.of())) {
                profile.claim(claim.date(), claim.quantity());
            }
            // Parts a member planned earlier in the run counted for a residual made from spare here. One claimed
            // by this member after the profile is loaded goes onto the profile directly, so none counts twice.
            for (MrpTransferNetwork.PartClaim claim : network.partsClaimed(source, productId)) {
                profile.claim(claim.date(), claim.quantity());
            }
            return profile;
        } catch (GenericEntityException e) {
            Debug.logError(e, "Constrained MRP: could not read what " + source + " can spare of " + productId
                    + "; it is not offered as a source", MODULE);
            return NOT_STOCKED;
        }
    }

    /** The source's book, read the first time any of its products is asked about; a failed read is not kept. */
    private SourceBook book(String source) throws GenericEntityException {
        SourceBook book = books.get(source);
        if (book == null) {
            // The source's own ladder ranks its demands, so a transfer gets what the source's own run would give it.
            book = new SourceBook(settings.ladderOf(source));
            receipts(book, source);
            demands(book, source);
            claims(book, source);
            books.put(source, book);
        }
        return book;
    }

    /**
     * What can physically leave: every non-serialised item's on-hand, plus one per serialised item while it is
     * INV_AVAILABLE — the status prepareInventoryTransfer requires, so the planning figure and the execution gate
     * agree (§7.17). An item type with no rule here is skipped rather than assumed to be bulk stock.
     */
    private BigDecimal movableOnHand(String source, String productId) throws GenericEntityException {
        BigDecimal total = BigDecimal.ZERO;
        for (GenericValue item : EntityQuery.use(delegator).from("InventoryItem")
                .where("facilityId", source, "productId", productId).queryList()) {
            String itemType = item.getString("inventoryItemTypeId");
            if ("SERIALIZED_INV_ITEM".equals(itemType)) {
                if ("INV_AVAILABLE".equals(item.getString("statusId"))) {
                    total = total.add(BigDecimal.ONE);
                }
            } else if ("NON_SERIAL_INV_ITEM".equals(itemType)) {
                total = total.add(MrpRunProgress.zero(item.getBigDecimal("quantityOnHandTotal")));
            }
        }
        return total;
    }

    private void receipts(SourceBook book, String source) throws GenericEntityException {
        for (String type : UtilMisc.toList("PRODUCT_REQUIREMENT", "INTERNAL_REQUIREMENT", "TRANSFER_REQUIREMENT")) {
            for (GenericValue r : MrpConstrainedService.approvedRequirements(delegator, type, source)) {
                book.receipt(r.getString("productId"), dated(r.getTimestamp("requiredByDate")),
                        r.getBigDecimal("quantity"));
            }
        }
        for (MrpConstrainedService.FirmQuantity po : MrpConstrainedService.purchaseOrderReceipts(delegator, source,
                now)) {
            book.receipt(po.productId(), po.date(), po.quantity());
        }
        for (GenericValue run : openRuns(source, "PROD_ORDER_HEADER")) {
            // Every product the run delivers gets its remaining output, as when each was looked up on its own.
            Set<String> delivered = new LinkedHashSet<>();
            for (GenericValue deliverable : EntityQuery.use(delegator).from("WorkEffortGoodStandard").where(
                    "workEffortId", run.getString("workEffortId"), "workEffortGoodStdTypeId", "PRUN_PROD_DELIV")
                    .filterByDate().queryList()) {
                if (UtilValidate.isNotEmpty(deliverable.getString("productId"))) {
                    delivered.add(deliverable.getString("productId"));
                }
            }
            BigDecimal remaining = MrpRunProgress.expectedOutput(run.getBigDecimal("quantityToProduce"),
                    run.getBigDecimal("quantityProduced"),
                    MrpRunProgress.rejectedUnits(delegator, run.getString("workEffortId")));
            if (remaining.signum() > 0) {
                for (String productId : delivered) {
                    book.receipt(productId, dated(run.getTimestamp("estimatedCompletionDate")), remaining);
                }
            }
        }
        for (GenericValue transfer : inFlight("facilityIdTo", source)) {
            GenericValue item = transfer.getRelatedOne("InventoryItem", false);
            BigDecimal quantity = itemQuantity(item, true);
            if (quantity.signum() > 0) {
                Timestamp receive = transfer.getTimestamp("receiveDate");
                if (receive == null) {
                    receive = UtilDateTime.addDaysToTimestamp(dated(transfer.getTimestamp("sendDate")),
                            network.transitDays(transfer.getString("facilityId"), source));
                }
                book.receipt(item.getString("productId"), dated(receive), quantity);
            }
        }
    }

    private void demands(SourceBook book, String source) throws GenericEntityException {
        int salesOrder = book.ladder.rankOf(MrpConstrainedService.Demand.PRIORITY_SALES_ORDER);
        int productionRun = book.ladder.rankOf(MrpConstrainedService.Demand.PRIORITY_PRODUCTION_RUN);
        for (MrpConstrainedService.Demand d : MrpConstrainedService.salesOrderDemands(delegator, source)) {
            book.demand(d.getProductId(), salesOrder, dated(d.getRequiredByDate()), d.getQuantity());
        }
        for (GenericValue task : openRuns(source, "PROD_ORDER_TASK")) {
            String taskId = task.getString("workEffortId");
            // What was issued to the task, per product: each need of a product is reduced by all of it.
            Map<String, BigDecimal> issuedByProduct = new HashMap<>();
            for (GenericValue issue : EntityQuery.use(delegator).from("WorkEffortAndInventoryAssign")
                    .where("workEffortId", taskId).queryList()) {
                if (UtilValidate.isNotEmpty(issue.getString("productId"))) {
                    issuedByProduct.merge(issue.getString("productId"), MrpRunProgress.zero(issue.getBigDecimal("quantity")),
                            BigDecimal::add);
                }
            }
            for (GenericValue need : EntityQuery.use(delegator).from("WorkEffortGoodStandard").where("workEffortId",
                    taskId, "workEffortGoodStdTypeId", "PRUNT_PROD_NEEDED").filterByDate().queryList()) {
                String productId = need.getString("productId");
                if (UtilValidate.isEmpty(productId)) {
                    continue;
                }
                BigDecimal outstanding = MrpRunProgress.zero(need.getBigDecimal("estimatedQuantity"))
                        .subtract(issuedByProduct.getOrDefault(productId, BigDecimal.ZERO));
                if (outstanding.signum() > 0) {
                    book.demand(productId, productionRun, dated(task.getTimestamp("estimatedStartDate")),
                            outstanding);
                }
            }
        }
        for (GenericValue transfer : inFlight("facilityId", source)) {
            GenericValue item = transfer.getRelatedOne("InventoryItem", false);
            BigDecimal quantity = itemQuantity(item, false);
            if (quantity.signum() > 0) {
                book.demand(item.getString("productId"), ALREADY_LEAVING, dated(transfer.getTimestamp("sendDate")),
                        quantity);
            }
        }
    }

    /**
     * Transfers already on the source, each on its ship date - its start, else its required-by date: the approved
     * ones and, in a group run, the drafts the run's members planned before this one proposed. A previous plan's
     * proposals are never claims, nor are drafts of any other run.
     */
    private void claims(SourceBook book, String source) throws GenericEntityException {
        List<GenericValue> onSource = new ArrayList<>(EntityQuery.use(delegator).from("Requirement")
                .where("requirementTypeId", "TRANSFER_REQUIREMENT", "facilityIdFrom", source,
                        "statusId", "REQ_APPROVED").queryList());
        if (UtilValidate.isNotEmpty(mrpBatchId)) {
            onSource.addAll(MrpDraftPlan.transferDraftsOfRun(delegator, mrpBatchId, source));
        }
        for (GenericValue r : onSource) {
            if (UtilValidate.isEmpty(r.getString("productId"))) {
                continue;
            }
            Timestamp shipDate = r.getTimestamp("requirementStartDate") != null
                    ? r.getTimestamp("requirementStartDate") : r.getTimestamp("requiredByDate");
            book.claim(r.getString("productId"), dated(shipDate), MrpRunProgress.zero(r.getBigDecimal("quantity")));
            // An approved residual is made here, so its parts are claimed as well as its product. Only one inside
            // the horizon: its product claim counts only then. One proposed earlier in this run has its parts
            // claimed on the network already, when it was given to this source.
            if ("REQ_APPROVED".equals(r.getString("statusId")) && "Y".equals(r.getString("isXferResidual"))
                    && !dated(shipDate).after(horizonEnd)) {
                book.heldResiduals.merge(r.getString("productId"), MrpRunProgress.zero(r.getBigDecimal("quantity")),
                        BigDecimal::add);
            }
        }
    }

    private List<GenericValue> openRuns(String source, String workEffortTypeId) throws GenericEntityException {
        return EntityQuery.use(delegator).from("WorkEffort").where(
                EntityCondition.makeCondition("facilityId", source),
                EntityCondition.makeCondition("workEffortTypeId", workEffortTypeId),
                EntityCondition.makeCondition("currentStatusId", EntityOperator.NOT_IN, FINISHED_RUN)).queryList();
    }

    /** Transfers moving into or out of the facility; a move between two of its own locations is neither. */
    private List<GenericValue> inFlight(String side, String facilityId) throws GenericEntityException {
        List<GenericValue> moving = new ArrayList<>();
        for (GenericValue transfer : EntityQuery.use(delegator).from("InventoryTransfer").where(
                EntityCondition.makeCondition(side, facilityId),
                EntityCondition.makeCondition("statusId", EntityOperator.IN, IN_FLIGHT)).queryList()) {
            if (!MrpConstrainedService.isMoveWithinFacility(transfer)) {
                moving.add(transfer);
            }
        }
        return moving;
    }

    /** The moving item's quantity, for its own product; outbound, only a non-serialised item counts (§7.17). */
    private static BigDecimal itemQuantity(GenericValue item, boolean inbound) {
        if (item == null || UtilValidate.isEmpty(item.getString("productId"))) {
            return BigDecimal.ZERO;
        }
        if (!inbound && !"NON_SERIAL_INV_ITEM".equals(item.getString("inventoryItemTypeId"))) {
            return BigDecimal.ZERO;
        }
        return "SERIALIZED_INV_ITEM".equals(item.getString("inventoryItemTypeId")) ? BigDecimal.ONE
                : MrpRunProgress.zero(item.getBigDecimal("quantityOnHandTotal"));
    }

    private Timestamp dated(Timestamp date) {
        return date == null || date.before(now) ? now : date;
    }
}
