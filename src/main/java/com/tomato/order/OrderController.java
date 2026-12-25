package com.tomato.order;

import com.tomato.auth.JwtUtils;
import com.tomato.exception.ApiException;
import com.tomato.order.dto.CreateOrderRequest;
import com.tomato.order.dto.CollectCashPaymentRequest;
import com.tomato.order.dto.UpdateOrderStatusRequest;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.RiderService;
import com.tomato.user.Role;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;
    private final RestaurantService restaurantService;
    private final RiderService riderService;

    public OrderController(OrderService orderService, RestaurantService restaurantService, RiderService riderService) {
        this.orderService = orderService;
        this.restaurantService = restaurantService;
        this.riderService = riderService;
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('CUSTOMER', 'ADMIN')")
    public ResponseEntity<Order> createOrder(
            @Valid @RequestBody CreateOrderRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @AuthenticationPrincipal Jwt jwt) {

        Long customerId = JwtUtils.getUserId(jwt);
        OrderService.CreateOrderResult result = orderService.createOrder(customerId, request, idempotencyKey);

        if (result.replayed()) {
            return ResponseEntity.ok()
                    .header("Idempotent-Replayed", "true")
                    .body(result.order());
        }

        return ResponseEntity.status(HttpStatus.CREATED).body(result.order());
    }

    @GetMapping
    public ResponseEntity<List<Order>> getMyOrders(@AuthenticationPrincipal Jwt jwt) {
        Long userId = JwtUtils.getUserId(jwt);
        Role role = JwtUtils.getRole(jwt);

        if (role == Role.ADMIN) {
            return ResponseEntity.ok(orderService.getAllOrders());
        }
        if (role == Role.RESTAURANT) {
            Long restId = restaurantService.findByUserId(userId)
                    .map(r -> r.getId())
                    .orElse(-1L);
            return ResponseEntity.ok(orderService.getOrdersByRestaurant(restId));
        }
        if (role == Role.RIDER) {
            Long riderId = riderService.findByUserId(userId)
                    .map(r -> r.getId())
                    .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider profile not found"));
            return ResponseEntity.ok(orderService.getActiveOrdersForRider(riderId));
        }
        return ResponseEntity.ok(orderService.getOrdersByCustomer(userId));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Order> getOrderById(
            @PathVariable Long id,
            @AuthenticationPrincipal Jwt jwt) {

        Long userId = JwtUtils.getUserId(jwt);
        Role role = JwtUtils.getRole(jwt);
        Order order = orderService.getOrderById(id);

        if (!orderService.canAccessOrder(order, userId, role)) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have permission to view this order");
        }

        return ResponseEntity.ok(order);
    }

    @GetMapping("/{id}/events")
    public ResponseEntity<List<OrderEvent>> getOrderEvents(
            @PathVariable Long id,
            @AuthenticationPrincipal Jwt jwt) {

        Long userId = JwtUtils.getUserId(jwt);
        Role role = JwtUtils.getRole(jwt);
        Order order = orderService.getOrderById(id);

        if (!orderService.canAccessOrder(order, userId, role)) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have permission to view this order");
        }

        return ResponseEntity.ok(orderService.getOrderEvents(id));
    }

    @PostMapping("/{id}/status")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')")
    public ResponseEntity<Order> updateOrderStatus(
            @PathVariable Long id,
            @Valid @RequestBody UpdateOrderStatusRequest request,
            @AuthenticationPrincipal Jwt jwt) {

        OrderStatus status;
        try {
            status = OrderStatus.valueOf(request.getStatus().trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("INVALID_STATUS",
                    "Unknown order status: " + request.getStatus());
        }

        Long userId = JwtUtils.getUserId(jwt);
        Role role = JwtUtils.getRole(jwt);

        Order updatedOrder = orderService.updateOrderStatus(id, status, userId, role, request.getReason());
        return ResponseEntity.ok(updatedOrder);
    }

    @PostMapping("/{id}/cash-payment")
    @PreAuthorize("hasRole('RIDER')")
    public ResponseEntity<Order> collectCashPayment(
            @PathVariable Long id,
            @Valid @RequestBody CollectCashPaymentRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        Order paidOrder = orderService.collectCashPayment(
                id, request.amount(), JwtUtils.getUserId(jwt), JwtUtils.getRole(jwt));
        return ResponseEntity.ok(paidOrder);
    }
}
