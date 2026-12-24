package com.tomato.admin;

import com.tomato.dispatch.DispatchQueue;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.rider.RiderService;
import com.tomato.support.SupportService;
import com.tomato.tracking.TrackingService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/admin")
@PreAuthorize("hasRole('ADMIN')")
public class AdminController {

    private final OrderService orderService;
    private final OrderRepository orderRepository;
    private final RiderService riderService;
    private final DispatchQueue dispatchQueue;
    private final TrackingService trackingService;
    private final SupportService supportService;

    public AdminController(OrderService orderService,
                           OrderRepository orderRepository,
                           RiderService riderService,
                           DispatchQueue dispatchQueue,
                           TrackingService trackingService,
                           SupportService supportService) {
        this.orderService = orderService;
        this.orderRepository = orderRepository;
        this.riderService = riderService;
        this.dispatchQueue = dispatchQueue;
        this.trackingService = trackingService;
        this.supportService = supportService;
    }

    @GetMapping("/metrics")
    public ResponseEntity<Map<String, Object>> getMetrics() {
        long cutoff = System.currentTimeMillis() - 60_000L;
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("surge_multiplier", orderService.computeSurgeMultiplier());
        metrics.put("unassigned_ready_orders", orderRepository.countByStatusAndRiderIdIsNull(OrderStatus.READY));
        metrics.put("online_riders_in_geo_store", riderService.getLocationStore().activeCount(cutoff));
        metrics.put("eligible_available_riders", riderService.countEligibleAvailableRiders());
        metrics.put("location_store_backend", riderService.getLocationStore().getActiveBackend());
        metrics.put("dispatch_queue_backend", dispatchQueue.getBackendName());
        metrics.put("active_sse_subscribers", trackingService.getActiveSubscriberCount());
        metrics.put("total_orders", orderRepository.count());
        return ResponseEntity.ok(metrics);
    }

    @GetMapping("/delays")
    public ResponseEntity<Map<String, Object>> getDelays() {
        return ResponseEntity.ok(supportService.getDelaySummaryForOps());
    }
}
