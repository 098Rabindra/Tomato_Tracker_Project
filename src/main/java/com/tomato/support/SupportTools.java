package com.tomato.support;

import com.tomato.dispatch.DispatchOffer;
import com.tomato.dispatch.DispatchOfferRepository;
import com.tomato.dispatch.OfferStatus;
import com.tomato.order.Order;
import com.tomato.order.OrderEvent;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.order.PaymentStatus;
import com.tomato.rider.RiderLocation;
import com.tomato.rider.RiderService;
import com.tomato.tracking.EtaService;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Grounded read-only tool suite invoked by the AI support agent.
 * Every status, timestamp, ETA, and delay reason is read directly from live system state.
 */
@Component
public class SupportTools {

    private static final long PAYMENT_SLA_SECONDS = 120;
    private static final long PREP_SLA_MULTIPLIER_MIN = 2; // beyond estimatedPrepMinutes
    private static final long ASSIGNMENT_SLA_SECONDS = 45;
    private static final long PICKUP_SLA_SECONDS = 480;    // 8 min after assignment
    private static final long TRANSIT_SLA_SECONDS = 1800;  // 30 min after pickup

    private final OrderService orderService;
    private final RiderService riderService;
    private final EtaService etaService;
    private final DispatchOfferRepository offerRepository;

    public SupportTools(OrderService orderService,
                        RiderService riderService,
                        EtaService etaService,
                        DispatchOfferRepository offerRepository) {
        this.orderService = orderService;
        this.riderService = riderService;
        this.etaService = etaService;
        this.offerRepository = offerRepository;
    }

    public Map<String, Object> getOrderDetails(Order order) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("order_id", order.getId());
        data.put("status", order.getStatus().name());
        data.put("payment_status", order.getPaymentStatus().name());
        data.put("total", order.getTotal());
        data.put("restaurant_id", order.getRestaurantId());
        data.put("rider_id", order.getRiderId());
        data.put("surge_multiplier", order.getSurgeMultiplier());
        data.put("estimated_prep_minutes", order.getEstimatedPrepMinutes());
        data.put("created_at", order.getCreatedAt() != null ? order.getCreatedAt().toString() : null);
        data.put("accepted_at", order.getAcceptedAt() != null ? order.getAcceptedAt().toString() : null);
        data.put("ready_at", order.getReadyAt() != null ? order.getReadyAt().toString() : null);
        data.put("assigned_at", order.getAssignedAt() != null ? order.getAssignedAt().toString() : null);
        data.put("picked_up_at", order.getPickedUpAt() != null ? order.getPickedUpAt().toString() : null);
        data.put("delivered_at", order.getDeliveredAt() != null ? order.getDeliveredAt().toString() : null);
        data.put("cancelled_at", order.getCancelledAt() != null ? order.getCancelledAt().toString() : null);
        if (order.getCancellationReason() != null) {
            data.put("cancellation_reason", order.getCancellationReason());
        }
        return data;
    }

    public Map<String, Object> getOrderTimeline(Long orderId) {
        List<OrderEvent> events = orderService.getOrderEvents(orderId);
        List<Map<String, Object>> timeline = events.stream().map(e -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("event_type", e.getEventType());
            item.put("from_status", e.getFromStatus());
            item.put("to_status", e.getToStatus());
            item.put("note", e.getNote());
            item.put("at", e.getCreatedAt().toString());
            return item;
        }).toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", orderId);
        result.put("event_count", timeline.size());
        result.put("events", timeline);
        return result;
    }

    public Map<String, Object> getRiderLocationAndEta(Order order) {
        RiderLocation loc = order.getRiderId() != null
                ? riderService.getLiveLocation(order.getRiderId()).orElse(null)
                : null;
        EtaService.EtaEstimate eta = etaService.estimate(order, loc);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rider_id", order.getRiderId());
        result.put("eta_minutes", eta.etaMinutes());
        result.put("eta_seconds", eta.etaSeconds());
        result.put("distance_km", eta.distanceKm());
        result.put("distance_to_restaurant_km", eta.distanceToRestaurantKm());
        result.put("leg", eta.leg());
        if (loc != null) {
            result.put("rider_lat", loc.latitude());
            result.put("rider_lng", loc.longitude());
            result.put("last_ping_age_seconds", Math.max(0, (System.currentTimeMillis() - loc.updatedAtMillis()) / 1000));
        } else {
            result.put("rider_lat", null);
            result.put("rider_lng", null);
        }
        return result;
    }

    public Map<String, Object> getDispatchStatus(Long orderId) {
        List<DispatchOffer> offers = offerRepository.findByOrderIdOrderByCreatedAtAscIdAsc(orderId);
        long pending = offers.stream().filter(o -> o.getStatus() == OfferStatus.PENDING).count();
        long accepted = offers.stream().filter(o -> o.getStatus() == OfferStatus.ACCEPTED).count();
        long rejected = offers.stream().filter(o -> o.getStatus() == OfferStatus.REJECTED).count();
        long expired = offers.stream().filter(o -> o.getStatus() == OfferStatus.EXPIRED).count();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total_offers", offers.size());
        result.put("pending_offers", pending);
        result.put("accepted_offers", accepted);
        result.put("rejected_offers", rejected);
        result.put("expired_offers", expired);
        result.put("available_riders_now", riderService.countEligibleAvailableRiders());
        return result;
    }

    public Map<String, Object> classifyDelayReason(Order order) {
        LocalDateTime now = LocalDateTime.now();
        OrderStatus status = order.getStatus();
        String category = "ON_TRACK";
        String summary = "Order is progressing normally.";
        long elapsedSeconds = 0;

        if (status == OrderStatus.DELIVERED) {
            category = "DELIVERED";
            summary = "Order has already been delivered.";
        } else if (status == OrderStatus.CANCELLED) {
            category = "CANCELLED";
            summary = "Order was cancelled"
                    + (order.getCancellationReason() != null ? ": " + order.getCancellationReason() : ".");
        } else if (status == OrderStatus.PLACED) {
            elapsedSeconds = Duration.between(order.getCreatedAt(), now).getSeconds();
            if (order.getPaymentStatus() != PaymentStatus.PAID && elapsedSeconds >= PAYMENT_SLA_SECONDS) {
                category = "PAYMENT_PENDING";
                summary = "Order is waiting for payment confirmation (" + elapsedSeconds + "s since placed).";
            } else if (order.getPaymentStatus() == PaymentStatus.PAID && elapsedSeconds >= 60) {
                category = "RESTAURANT_CONFIRMATION_DELAY";
                summary = "Payment succeeded, waiting for the restaurant to accept the order (" + elapsedSeconds + "s elapsed).";
            } else {
                summary = "Order was just placed and is awaiting "
                        + (order.getPaymentStatus() == PaymentStatus.PAID ? "restaurant confirmation." : "payment confirmation.");
            }
        } else if (status == OrderStatus.ACCEPTED) {
            LocalDateTime start = order.getAcceptedAt() != null ? order.getAcceptedAt() : order.getCreatedAt();
            elapsedSeconds = Duration.between(start, now).getSeconds();
            long prepSlaSec = (order.getEstimatedPrepMinutes() + PREP_SLA_MULTIPLIER_MIN) * 60L;
            if (elapsedSeconds > prepSlaSec) {
                category = "RESTAURANT_PREP_DELAY";
                summary = "Restaurant preparation has exceeded the " + order.getEstimatedPrepMinutes()
                        + " minute estimate (" + (elapsedSeconds / 60) + " min elapsed).";
            } else {
                summary = "Restaurant is currently preparing the order (" + (elapsedSeconds / 60) + " min elapsed).";
            }
        } else if (status == OrderStatus.READY) {
            LocalDateTime readyStart = order.getReadyAt() != null ? order.getReadyAt() : order.getUpdatedAt();
            if (readyStart != null) {
                elapsedSeconds = Duration.between(readyStart, now).getSeconds();
            }
            if (order.getRiderId() == null) {
                List<DispatchOffer> offers = offerRepository.findByOrderId(order.getId());
                long rejectedOrExpired = offers.stream()
                        .filter(o -> o.getStatus() == OfferStatus.REJECTED || o.getStatus() == OfferStatus.EXPIRED)
                        .count();
                int freeRiders = riderService.countEligibleAvailableRiders();
                if (freeRiders == 0) {
                    category = "NO_RIDERS_AVAILABLE";
                    summary = "Food is ready, but there are currently no available online riders nearby.";
                } else if (rejectedOrExpired > 0 || elapsedSeconds > ASSIGNMENT_SLA_SECONDS) {
                    category = "RIDER_ASSIGNMENT_DELAY";
                    summary = "Food is ready and waiting for a rider to accept ("
                            + rejectedOrExpired + " rejected/expired offer(s), " + elapsedSeconds + "s waiting).";
                } else {
                    summary = "Food is ready; actively dispatching to the nearest available rider.";
                }
            } else {
                LocalDateTime assignedStart = order.getAssignedAt() != null ? order.getAssignedAt() : readyStart;
                long pickupWaitSec = assignedStart != null ? Duration.between(assignedStart, now).getSeconds() : 0;
                elapsedSeconds = pickupWaitSec;
                if (pickupWaitSec > PICKUP_SLA_SECONDS) {
                    category = "RIDER_PICKUP_DELAY";
                    summary = "Rider " + order.getRiderId() + " is assigned but pickup has taken "
                            + (pickupWaitSec / 60) + " minutes.";
                } else {
                    summary = "Rider " + order.getRiderId() + " is heading to the restaurant to pick up the order.";
                }
            }
        } else if (status == OrderStatus.PICKED_UP) {
            LocalDateTime pickedStart = order.getPickedUpAt() != null ? order.getPickedUpAt() : order.getUpdatedAt();
            if (pickedStart != null) {
                elapsedSeconds = Duration.between(pickedStart, now).getSeconds();
            }
            if (elapsedSeconds > TRANSIT_SLA_SECONDS) {
                category = "IN_TRANSIT_DELAY";
                summary = "Order is in transit longer than expected (" + (elapsedSeconds / 60) + " min since pickup).";
            } else {
                summary = "Rider " + order.getRiderId() + " is on the way to the delivery location.";
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", order.getId());
        result.put("status", status.name());
        result.put("delay_reason", category);
        result.put("delayed", !category.equals("ON_TRACK") && !category.equals("DELIVERED") && !category.equals("CANCELLED"));
        result.put("elapsed_seconds_in_stage", elapsedSeconds);
        result.put("summary", summary);
        result.put("surge_multiplier", order.getSurgeMultiplier());
        return result;
    }
}
