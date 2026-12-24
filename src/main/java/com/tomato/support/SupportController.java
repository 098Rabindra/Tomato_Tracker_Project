package com.tomato.support;

import com.tomato.auth.JwtUtils;
import com.tomato.exception.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderService;
import com.tomato.support.dto.SupportAskRequest;
import com.tomato.user.Role;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/support")
public class SupportController {

    private final SupportService supportService;
    private final OrderService orderService;

    public SupportController(SupportService supportService, OrderService orderService) {
        this.supportService = supportService;
        this.orderService = orderService;
    }

    @PostMapping("/ask")
    public ResponseEntity<Map<String, Object>> ask(
            @Valid @RequestBody SupportAskRequest request,
            @AuthenticationPrincipal Jwt jwt) {

        Long userId = JwtUtils.getUserId(jwt);
        Role role = JwtUtils.getRole(jwt);
        Order order = orderService.getOrderById(request.getOrderId());

        if (!orderService.canAccessOrder(order, userId, role)) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have permission to query this order");
        }

        return ResponseEntity.ok(supportService.ask(order, request.getQuestion()));
    }

    @GetMapping("/delays")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> getDelayBreakdown() {
        return ResponseEntity.ok(supportService.getDelaySummaryForOps());
    }
}
