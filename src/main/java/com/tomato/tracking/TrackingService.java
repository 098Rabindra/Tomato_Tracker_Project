package com.tomato.tracking;

import com.tomato.order.Order;
import com.tomato.order.OrderLifecycleListener;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.rider.RiderLocation;
import com.tomato.rider.RiderLocationListener;
import com.tomato.rider.RiderService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class TrackingService implements OrderLifecycleListener, RiderLocationListener {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);
    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L; // 30 minutes

    private final OrderService orderService;
    private final RiderService riderService;
    private final EtaService etaService;

    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();

    public TrackingService(OrderService orderService, RiderService riderService, EtaService etaService) {
        this.orderService = orderService;
        this.riderService = riderService;
        this.etaService = etaService;
    }

    public SseEmitter subscribe(Long orderId) {
        Order order = orderService.getOrderById(orderId);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);

        CopyOnWriteArrayList<SseEmitter> list =
                emittersByOrder.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        // Immediately send current snapshot with live rider location and ETA
        RiderLocation riderLoc = order.getRiderId() != null
                ? riderService.getLiveLocation(order.getRiderId()).orElse(null)
                : null;
        Map<String, Object> snapshot = buildPayload(order, riderLoc, "snapshot", "Subscribed to order tracking");
        sendSingle(orderId, emitter, "snapshot", snapshot);

        return emitter;
    }

    public Map<String, Object> buildPayload(Order order, RiderLocation riderLoc, String eventType, String note) {
        EtaService.EtaEstimate eta = etaService.estimate(order, riderLoc);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", eventType);
        payload.put("order_id", order.getId());
        payload.put("status", order.getStatus().name());
        payload.put("payment_status", order.getPaymentStatus().name());
        payload.put("rider_id", order.getRiderId());
        payload.put("surge_multiplier", order.getSurgeMultiplier());
        payload.put("eta_minutes", eta.etaMinutes());
        payload.put("eta_seconds", eta.etaSeconds());
        payload.put("distance_km", eta.distanceKm());
        payload.put("distance_to_restaurant_km", eta.distanceToRestaurantKm());
        payload.put("leg", eta.leg());

        if (riderLoc != null) {
            Map<String, Object> loc = new LinkedHashMap<>();
            loc.put("lat", riderLoc.latitude());
            loc.put("lng", riderLoc.longitude());
            loc.put("latitude", riderLoc.latitude());
            loc.put("longitude", riderLoc.longitude());
            loc.put("updated_at_ms", riderLoc.updatedAtMillis());
            payload.put("rider_location", loc);
        } else {
            payload.put("rider_location", null);
        }

        if (note != null) {
            payload.put("message", note);
        }
        payload.put("timestamp", Instant.now().toString());
        return payload;
    }

    private void broadcast(Long orderId, String eventName, Map<String, Object> payload) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            sendSingle(orderId, emitter, eventName, payload);
        }
    }

    private void sendSingle(Long orderId, SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event()
                    .name(eventName)
                    .data(data));
        } catch (IOException | IllegalStateException ex) {
            removeEmitter(orderId, emitter);
        }
    }

    private void removeEmitter(Long orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emittersByOrder.remove(orderId, list);
            }
        }
    }

    @Override
    public void onOrderStatusChanged(Order order, OrderStatus previousStatus, String note) {
        if (!emittersByOrder.containsKey(order.getId())) {
            return;
        }
        RiderLocation riderLoc = order.getRiderId() != null
                ? riderService.getLiveLocation(order.getRiderId()).orElse(null)
                : null;
        broadcast(order.getId(), "status", buildPayload(order, riderLoc, "status", note));
    }

    @Override
    public void onRiderAssigned(Order order, Long riderId) {
        if (!emittersByOrder.containsKey(order.getId())) {
            return;
        }
        RiderLocation riderLoc = riderService.getLiveLocation(riderId).orElse(null);
        broadcast(order.getId(), "rider_assigned",
                buildPayload(order, riderLoc, "rider_assigned", "Rider " + riderId + " assigned"));
    }

    @Override
    public void onPaymentUpdated(Order order) {
        if (!emittersByOrder.containsKey(order.getId())) {
            return;
        }
        broadcast(order.getId(), "payment",
                buildPayload(order, null, "payment", "Payment status: " + order.getPaymentStatus().name()));
    }

    @Override
    public void onLocationUpdated(Long riderId, double latitude, double longitude, long timestampMillis) {
        if (emittersByOrder.isEmpty()) {
            return;
        }
        List<Order> activeOrders = orderService.getActiveOrdersForRider(riderId);
        if (activeOrders.isEmpty()) {
            return;
        }
        RiderLocation loc = new RiderLocation(riderId, latitude, longitude, timestampMillis);
        for (Order order : activeOrders) {
            if (emittersByOrder.containsKey(order.getId())) {
                broadcast(order.getId(), "location",
                        buildPayload(order, loc, "location", "Rider location updated"));
            }
        }
    }

    @Scheduled(fixedRate = 15000)
    public void sendHeartbeats() {
        for (Map.Entry<Long, CopyOnWriteArrayList<SseEmitter>> entry : emittersByOrder.entrySet()) {
            Long orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("heartbeat"));
                } catch (IOException | IllegalStateException ex) {
                    removeEmitter(orderId, emitter);
                }
            }
        }
    }

    public int getActiveSubscriberCount() {
        return emittersByOrder.values().stream().mapToInt(List::size).sum();
    }

    @PreDestroy
    public void shutdown() {
        for (CopyOnWriteArrayList<SseEmitter> list : emittersByOrder.values()) {
            for (SseEmitter emitter : list) {
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
        emittersByOrder.clear();
    }
}
