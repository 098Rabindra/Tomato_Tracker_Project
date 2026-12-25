package com.tomato.dispatch;

import com.tomato.exception.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.rider.GeoUtils;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderRepository;
import com.tomato.rider.RiderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class DispatchOfferService {

    private static final Logger log = LoggerFactory.getLogger(DispatchOfferService.class);

    private final DispatchOfferRepository offerRepository;
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final OrderService orderService;
    private final RiderService riderService;
    private final DispatchQueue dispatchQueue;
    private final TransactionTemplate txTemplate;

    private final long offerTimeoutSeconds;
    private final double baseRadiusKm;
    private final double maxRadiusKm;
    private final double batchDetourKm;

    public DispatchOfferService(
            DispatchOfferRepository offerRepository,
            OrderRepository orderRepository,
            RiderRepository riderRepository,
            OrderService orderService,
            RiderService riderService,
            DispatchQueue dispatchQueue,
            PlatformTransactionManager transactionManager,
            @Value("${app.dispatch.offer-timeout-seconds:30}") long offerTimeoutSeconds,
            @Value("${app.dispatch.base-radius-km:5.0}") double baseRadiusKm,
            @Value("${app.dispatch.max-radius-km:15.0}") double maxRadiusKm,
            @Value("${app.dispatch.batch-detour-km:2.0}") double batchDetourKm) {
        this.offerRepository = offerRepository;
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.orderService = orderService;
        this.riderService = riderService;
        this.dispatchQueue = dispatchQueue;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.offerTimeoutSeconds = offerTimeoutSeconds;
        this.baseRadiusKm = baseRadiusKm;
        this.maxRadiusKm = maxRadiusKm;
        this.batchDetourKm = batchDetourKm;
    }

    public List<DispatchOffer> getPendingOffers(Long riderId) {
        LocalDateTime now = LocalDateTime.now();
        return offerRepository.findByRiderIdAndStatusAndExpiresAtAfter(riderId, OfferStatus.PENDING, now);
    }

    public List<DispatchOffer> getOffersForOrder(Long orderId) {
        return offerRepository.findByOrderIdOrderByCreatedAtAscIdAsc(orderId);
    }

    /**
     * Atomically assigns an order to the accepting rider under concurrent calls.
     * - Executes in a single TransactionTemplate returning a typed outcome so:
     *   (1) unexpected exceptions ALWAYS roll back completely (never partial state),
     *   (2) EXPIRED / SUPERSEDED offer updates commit cleanly with ZERO self-deadlock,
     *   (3) follow-up async dispatch enqueue and HTTP 409 exception happen AFTER commit.
     * - Lock ordering: Order -> Rider -> DispatchOffer (deadlock-free).
     * - Defense-in-depth: pessimistic row locks + atomic conditional SQL UPDATEs + @Version.
     */
    public OfferActionResult acceptOffer(Long offerId, Long riderId) {
        AcceptTxOutcome outcome = txTemplate.execute(txStatus -> doAcceptInTx(offerId, riderId));
        if (outcome == null) {
            throw ApiException.conflict("CONFLICT", "Offer acceptance failed, please retry");
        }

        if (outcome.reEnqueueOrderId != null) {
            dispatchQueue.enqueue(outcome.reEnqueueOrderId);
        }

        if (outcome.error != null) {
            throw outcome.error;
        }

        if (outcome.assignedOrder != null) {
            orderService.notifyRiderAssigned(outcome.assignedOrder, riderId);
        }

        return outcome.result;
    }

    private AcceptTxOutcome doAcceptInTx(Long offerId, Long riderId) {
        LocalDateTime now = LocalDateTime.now();

        DispatchOffer lookup = offerRepository.findById(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId));

        if (!lookup.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "This offer does not belong to this rider");
        }

        Long orderId = lookup.getOrderId();

        // Lock 1: Order row
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

        // Lock 2: Rider row
        Rider rider = riderRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found: " + riderId));

        // Lock 3: DispatchOffer row
        DispatchOffer offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId));

        if (!offer.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "This offer does not belong to this rider");
        }

        if (offer.getStatus() == OfferStatus.EXPIRED) {
            return AcceptTxOutcome.fail(ApiException.conflict("OFFER_EXPIRED",
                    "Offer has expired after " + offerTimeoutSeconds + " seconds and moved to another rider"), null);
        }
        if (offer.getStatus() == OfferStatus.SUPERSEDED) {
            return AcceptTxOutcome.fail(ApiException.conflict("ORDER_ALREADY_ASSIGNED",
                    "This order has already been assigned to another rider or cancelled"), null);
        }
        if (offer.getStatus() != OfferStatus.PENDING) {
            return AcceptTxOutcome.fail(ApiException.conflict("OFFER_NOT_PENDING",
                    "Offer is not pending (current status: " + offer.getStatus() + ")"), null);
        }

        // Accept-after-timeout: commit EXPIRED in THIS tx, then enqueue next rider & throw 409 after commit
        if (!now.isBefore(offer.getExpiresAt())) {
            offer.setStatus(OfferStatus.EXPIRED);
            offer.setRespondedAt(now);
            offerRepository.saveAndFlush(offer);

            orderService.recordEvent(orderId, "OFFER_EXPIRED", order.getStatus().name(), order.getStatus().name(),
                    "SYSTEM", null, "Rider " + riderId + " attempted to accept expired offer " + offerId);

            Long reEnqueue = (order.getStatus() == OrderStatus.READY && order.getRiderId() == null) ? orderId : null;
            return AcceptTxOutcome.fail(
                    ApiException.conflict("OFFER_EXPIRED",
                            "Offer has expired after " + offerTimeoutSeconds + " seconds"),
                    reEnqueue
            );
        }

        if (order.getStatus() != OrderStatus.READY) {
            offer.setStatus(OfferStatus.SUPERSEDED);
            offer.setRespondedAt(now);
            offerRepository.saveAndFlush(offer);
            orderService.recordEvent(orderId, "OFFER_SUPERSEDED", order.getStatus().name(), order.getStatus().name(),
                    "SYSTEM", null, "Offer " + offerId + " superseded; order status is " + order.getStatus());
            return AcceptTxOutcome.fail(
                    ApiException.conflict("ORDER_NOT_READY",
                            "Order is no longer READY (current status: " + order.getStatus() + ")"),
                    null
            );
        }

        if (order.getRiderId() != null) {
            offer.setStatus(OfferStatus.SUPERSEDED);
            offer.setRespondedAt(now);
            offerRepository.saveAndFlush(offer);
            orderService.recordEvent(orderId, "OFFER_SUPERSEDED", order.getStatus().name(), order.getStatus().name(),
                    "SYSTEM", null, "Offer " + offerId + " superseded; order already assigned to rider " + order.getRiderId());
            return AcceptTxOutcome.fail(
                    ApiException.conflict("ORDER_ALREADY_ASSIGNED",
                            "Order has already been assigned to another rider"),
                    null
            );
        }

        int currentActive = rider.getActiveOrderCount();
        int capacity = rider.getCapacity();
        if (currentActive >= capacity) {
            throw ApiException.conflict("RIDER_AT_CAPACITY",
                    "Rider is already at maximum capacity (" + capacity + ")");
        }

        boolean isBatched = currentActive > 0;
        Double distanceKm = offer.getDistanceKm();

        // Atomic conditional UPDATE 1: assign rider to order ONLY if still READY and rider_id IS NULL
        int orderRows = orderRepository.assignRiderAtomically(orderId, riderId, OrderStatus.READY, now);
        if (orderRows != 1) {
            throw ApiException.conflict("ORDER_ALREADY_ASSIGNED",
                    "Order was concurrently assigned to another rider");
        }

        // Atomic conditional UPDATE 2: increment rider active count ONLY if active_order_count < capacity
        int riderRows = riderRepository.incrementActiveOrdersIfCapacityAvailable(riderId);
        if (riderRows != 1) {
            throw ApiException.conflict("RIDER_AT_CAPACITY",
                    "Rider reached maximum capacity concurrently");
        }

        // Atomic conditional UPDATE 3: transition offer PENDING -> ACCEPTED
        int offerRows = offerRepository.transitionOfferStatus(offerId, OfferStatus.PENDING, OfferStatus.ACCEPTED, now);
        if (offerRows != 1) {
            throw ApiException.conflict("OFFER_NOT_PENDING",
                    "Offer state changed concurrently");
        }

        // Supersede any competing PENDING offers for this order
        offerRepository.supersedeOtherPendingOffers(orderId, offerId, now);

        int newActiveCount = currentActive + 1;
        String eventNote = isBatched
                ? "Rider " + riderId + " accepted batched order (load " + newActiveCount + "/" + capacity + ")"
                : "Rider " + riderId + " accepted offer " + offerId + " (load " + newActiveCount + "/" + capacity + ")";
        orderService.recordEvent(orderId, "RIDER_ASSIGNED", OrderStatus.READY.name(), OrderStatus.READY.name(),
                "RIDER", riderId, eventNote);

        Order freshOrder = orderRepository.findById(orderId).orElse(null);

        OfferActionResult result = new OfferActionResult(
                offerId,
                orderId,
                riderId,
                OfferStatus.ACCEPTED.name(),
                newActiveCount,
                capacity,
                isBatched,
                distanceKm,
                "Offer accepted successfully"
        );
        return AcceptTxOutcome.ok(result, freshOrder);
    }

    public OfferActionResult rejectOffer(Long offerId, Long riderId) {
        AcceptTxOutcome outcome = txTemplate.execute(txStatus -> doRejectInTx(offerId, riderId));
        if (outcome == null) {
            throw ApiException.conflict("CONFLICT", "Offer rejection failed, please retry");
        }

        if (outcome.reEnqueueOrderId != null) {
            dispatchQueue.enqueue(outcome.reEnqueueOrderId);
        }

        if (outcome.error != null) {
            throw outcome.error;
        }

        return outcome.result;
    }

    private AcceptTxOutcome doRejectInTx(Long offerId, Long riderId) {
        LocalDateTime now = LocalDateTime.now();

        DispatchOffer lookup = offerRepository.findById(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId));

        if (!lookup.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "This offer does not belong to this rider");
        }

        Long orderId = lookup.getOrderId();

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));
        DispatchOffer offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found: " + offerId));

        if (offer.getStatus() != OfferStatus.PENDING) {
            throw ApiException.conflict("OFFER_NOT_PENDING",
                    "Offer is not pending (current status: " + offer.getStatus() + ")");
        }

        Long reEnqueue = (order.getStatus() == OrderStatus.READY && order.getRiderId() == null) ? orderId : null;

        if (!now.isBefore(offer.getExpiresAt())) {
            offer.setStatus(OfferStatus.EXPIRED);
            offer.setRespondedAt(now);
            offerRepository.saveAndFlush(offer);
            orderService.recordEvent(orderId, "OFFER_EXPIRED", order.getStatus().name(), order.getStatus().name(),
                    "SYSTEM", null, "Offer " + offerId + " expired before reject");
            return AcceptTxOutcome.fail(ApiException.conflict("OFFER_EXPIRED", "Offer has expired"), reEnqueue);
        }

        offer.setStatus(OfferStatus.REJECTED);
        offer.setRespondedAt(now);
        offerRepository.saveAndFlush(offer);

        orderService.recordEvent(orderId, "OFFER_REJECTED", order.getStatus().name(), order.getStatus().name(),
                "RIDER", riderId, "Rider " + riderId + " rejected offer " + offerId);

        OfferActionResult result = new OfferActionResult(
                offerId,
                orderId,
                riderId,
                OfferStatus.REJECTED.name(),
                null,
                null,
                offer.isBatched(),
                offer.getDistanceKm(),
                "Offer rejected; dispatching next nearest rider"
        );
        return new AcceptTxOutcome(result, null, null, reEnqueue);
    }

    /**
     * Sends the ready order to every eligible nearby rider. The order lock and atomic
     * assignment ensure that only the first rider to accept can claim it.
     */
    @Transactional
    public Optional<DispatchOffer> dispatchNextRider(Long orderId) {
        Optional<Order> orderOpt = orderRepository.findByIdForUpdate(orderId);
        if (orderOpt.isEmpty()) {
            return Optional.empty();
        }
        Order order = orderOpt.get();

        if (order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            return Optional.empty();
        }

        LocalDateTime now = LocalDateTime.now();
        List<DispatchOffer> previousOffers = offerRepository.findByOrderId(orderId);

        boolean alreadyAccepted = previousOffers.stream()
                .anyMatch(o -> o.getStatus() == OfferStatus.ACCEPTED);
        if (alreadyAccepted) {
            return Optional.empty();
        }

        for (DispatchOffer offer : previousOffers) {
            if (offer.getStatus() == OfferStatus.PENDING) {
                if (now.isBefore(offer.getExpiresAt())) {
                    return Optional.empty();
                }
                offer.setStatus(OfferStatus.EXPIRED);
                offer.setRespondedAt(now);
                offerRepository.save(offer);
            }
        }

        Set<Long> excludedRiderIds = previousOffers.stream()
                .filter(o -> o.getStatus() == OfferStatus.REJECTED
                        || o.getStatus() == OfferStatus.EXPIRED)
                .map(DispatchOffer::getRiderId)
                .collect(Collectors.toSet());

        double surgeFactor = Math.max(1.0, order.getSurgeMultiplier());
        int attemptNumber = previousOffers.size() + 1;
        LocalDateTime readySince = order.getReadyAt() != null ? order.getReadyAt() : order.getCreatedAt();
        long elapsedExpansionSteps = readySince == null
                ? 0
                : Math.max(0, Duration.between(readySince, now).getSeconds() / 15);
        long offerExpansionSteps = Math.max(0, attemptNumber - 1);
        long expansionSteps = Math.max(offerExpansionSteps, elapsedExpansionSteps);
        double expandedRadius = Math.min(
                maxRadiusKm,
                baseRadiusKm * surgeFactor + expansionSteps * 1.5
        );

        List<RiderService.RiderCandidate> candidates = riderService.findNearbyCandidates(
                order.getRestaurantLat(),
                order.getRestaurantLng(),
                expandedRadius
        );

        // Pass 1: prefer riders whose active + pending offers are strictly below capacity
        List<ScoredCandidate> scored = scoreCandidates(candidates, excludedRiderIds, order, now, true);

        // Pass 2: fallback if all nearby riders are currently holding pending offers (small fleet)
        if (scored.isEmpty()) {
            scored = scoreCandidates(candidates, excludedRiderIds, order, now, false);
        }

        // Pass 3: retry previously expired/rejected riders past 60s cooldown so orders never stall
        if (scored.isEmpty() && !candidates.isEmpty()) {
            LocalDateTime retryCutoff = now.minusSeconds(60);
            Set<Long> recentlyDeclined = previousOffers.stream()
                    .filter(o -> o.getRespondedAt() != null && o.getRespondedAt().isAfter(retryCutoff))
                    .map(DispatchOffer::getRiderId)
                    .collect(Collectors.toSet());
            scored = scoreCandidates(candidates, recentlyDeclined, order, now, false);
        }

        if (scored.isEmpty()) {
            log.debug("No eligible rider found for orderId={} within {} km (attempt {})",
                    orderId, expandedRadius, attemptNumber);
            return Optional.empty();
        }

        List<DispatchOffer> createdOffers = new ArrayList<>(scored.size());
        for (ScoredCandidate candidate : scored) {
            Rider rider = candidate.candidate().rider();
            DispatchOffer newOffer = new DispatchOffer();
            newOffer.setOrderId(orderId);
            newOffer.setRiderId(rider.getId());
            newOffer.setStatus(OfferStatus.PENDING);
            newOffer.setAttemptNumber(attemptNumber);
            newOffer.setDistanceKm(GeoUtils.round(candidate.candidate().distanceKm(), 2));
            newOffer.setBatched(candidate.batched());
            newOffer.setCreatedAt(now);
            newOffer.setExpiresAt(now.plusSeconds(offerTimeoutSeconds));

            DispatchOffer saved = offerRepository.saveAndFlush(newOffer);
            String note = candidate.batched()
                    ? "Batched offer " + saved.getId() + " sent to rider " + rider.getId()
                    + " (" + saved.getDistanceKm() + " km away, expires in " + offerTimeoutSeconds + "s)"
                    : "Offer " + saved.getId() + " sent to rider " + rider.getId()
                    + " (" + saved.getDistanceKm() + " km away, expires in " + offerTimeoutSeconds + "s)";
            orderService.recordEvent(orderId, "OFFER_CREATED", order.getStatus().name(), order.getStatus().name(),
                    "SYSTEM", null, note);
            log.debug("Created dispatch offerId={} for orderId={} -> riderId={} (dist={}km, batched={})",
                    saved.getId(), orderId, rider.getId(), saved.getDistanceKm(), saved.isBatched());
            createdOffers.add(saved);
        }
        return Optional.of(createdOffers.get(0));
    }

    private List<ScoredCandidate> scoreCandidates(List<RiderService.RiderCandidate> candidates,
                                                  Set<Long> excludedRiderIds,
                                                  Order order,
                                                  LocalDateTime now,
                                                  boolean strictPendingCap) {
        return candidates.stream()
                .filter(c -> !excludedRiderIds.contains(c.rider().getId()))
                .map(c -> scoreCandidate(c, order, now, strictPendingCap))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .sorted(Comparator.comparingDouble(ScoredCandidate::score))
                .toList();
    }

    private Optional<ScoredCandidate> scoreCandidate(RiderService.RiderCandidate candidate,
                                                     Order newOrder,
                                                     LocalDateTime now,
                                                     boolean strictPendingCap) {
        Rider rider = candidate.rider();
        if (!rider.hasCapacity()) {
            return Optional.empty();
        }

        long pendingCount = offerRepository.countByRiderIdAndStatusAndExpiresAtAfter(
                rider.getId(), OfferStatus.PENDING, now);
        if (strictPendingCap && (rider.getActiveOrderCount() + pendingCount) >= rider.getCapacity()) {
            return Optional.empty();
        }

        double pendingPenalty = pendingCount * 1.25;

        if (rider.getActiveOrderCount() == 0) {
            return Optional.of(new ScoredCandidate(candidate, candidate.distanceKm() + pendingPenalty, false));
        }

        List<Order> activeOrders = orderService.getActiveOrdersForRider(rider.getId());
        if (activeOrders.isEmpty()) {
            return Optional.of(new ScoredCandidate(candidate, candidate.distanceKm() + pendingPenalty, false));
        }

        boolean compatible = false;
        double minDetour = Double.MAX_VALUE;
        for (Order existing : activeOrders) {
            double restDist = GeoUtils.haversineKm(
                    existing.getRestaurantLat(), existing.getRestaurantLng(),
                    newOrder.getRestaurantLat(), newOrder.getRestaurantLng()
            );
            double dropDist = GeoUtils.haversineKm(
                    existing.getDropoffLat(), existing.getDropoffLng(),
                    newOrder.getDropoffLat(), newOrder.getDropoffLng()
            );
            boolean sameRestaurant = existing.getRestaurantId().equals(newOrder.getRestaurantId());
            if (sameRestaurant || (restDist <= batchDetourKm && dropDist <= batchDetourKm * 1.5)) {
                compatible = true;
                minDetour = Math.min(minDetour, restDist + (dropDist * 0.5));
            }
        }

        if (!compatible) {
            return Optional.empty();
        }

        double effectiveScore = candidate.distanceKm() + (minDetour * 0.4) + pendingPenalty - 0.3;
        return Optional.of(new ScoredCandidate(candidate, Math.max(0.0, effectiveScore), true));
    }

    @Scheduled(fixedRate = 2000)
    public void sweepExpiredOffersAndUnassignedOrders() {
        LocalDateTime now = LocalDateTime.now();

        List<DispatchOffer> expired = offerRepository.findByStatusAndExpiresAtBefore(OfferStatus.PENDING, now);
        for (DispatchOffer offer : expired) {
            try {
                int updated = expireSingleOffer(offer.getId(), now);
                if (updated == 1) {
                    log.debug("Expired offerId={} for orderId={}; enqueueing next rider",
                            offer.getId(), offer.getOrderId());
                    dispatchQueue.enqueue(offer.getOrderId());
                }
            } catch (Exception ex) {
                log.warn("Failed expiring offerId={}: {}", offer.getId(), ex.getMessage());
            }
        }

        List<Order> unassignedReady = orderRepository.findByStatusAndRiderIdIsNull(OrderStatus.READY);
        for (Order order : unassignedReady) {
            try {
                boolean hasValidPending = offerRepository.findByOrderId(order.getId()).stream()
                        .anyMatch(o -> o.getStatus() == OfferStatus.PENDING && now.isBefore(o.getExpiresAt()));
                if (!hasValidPending) {
                    dispatchQueue.enqueue(order.getId());
                }
            } catch (Exception ex) {
                log.warn("Failed re-enqueueing unassigned READY orderId={}: {}", order.getId(), ex.getMessage());
            }
        }
    }

    @Transactional
    public int expireSingleOffer(Long offerId, LocalDateTime now) {
        return offerRepository.expireOfferIfTimedOut(offerId, now);
    }

    public long getOfferTimeoutSeconds() {
        return offerTimeoutSeconds;
    }

    private record AcceptTxOutcome(
            OfferActionResult result,
            Order assignedOrder,
            ApiException error,
            Long reEnqueueOrderId
    ) {
        static AcceptTxOutcome ok(OfferActionResult result, Order assignedOrder) {
            return new AcceptTxOutcome(result, assignedOrder, null, null);
        }

        static AcceptTxOutcome fail(ApiException error, Long reEnqueueOrderId) {
            return new AcceptTxOutcome(null, null, error, reEnqueueOrderId);
        }
    }

    private record ScoredCandidate(RiderService.RiderCandidate candidate, double score, boolean batched) {
    }

    public record OfferActionResult(
            Long offerId,
            Long orderId,
            Long riderId,
            String status,
            Integer activeOrderCount,
            Integer capacity,
            boolean batched,
            Double distanceKm,
            String message
    ) {
    }
}
