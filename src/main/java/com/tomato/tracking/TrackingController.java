package com.tomato.tracking;

import com.tomato.auth.JwtUtils;
import com.tomato.exception.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderService;
import com.tomato.user.Role;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/orders")
public class TrackingController {

    private final TrackingService trackingService;
    private final OrderService orderService;

    public TrackingController(TrackingService trackingService, OrderService orderService) {
        this.trackingService = trackingService;
        this.orderService = orderService;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter trackOrder(@PathVariable Long id, @AuthenticationPrincipal Jwt jwt) {
        Long userId = JwtUtils.getUserId(jwt);
        Role role = JwtUtils.getRole(jwt);
        Order order = orderService.getOrderById(id);

        if (!orderService.canAccessOrder(order, userId, role)) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have permission to track this order");
        }

        return trackingService.subscribe(id);
    }
}
