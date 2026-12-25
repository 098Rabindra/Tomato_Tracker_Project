package com.tomato.order;

import com.tomato.dispatch.DispatchOfferRepository;
import com.tomato.dispatch.DispatchQueue;
import com.tomato.exception.ApiException;
import com.tomato.order.dto.CreateOrderRequest;
import com.tomato.restaurant.Restaurant;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderRepository;
import com.tomato.rider.RiderService;
import com.tomato.user.Role;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderEventRepository orderEventRepository;
    private final DispatchOfferRepository offerRepository;
    private final DispatchQueue dispatchQueue;
    private final RestaurantService restaurantService;
    private final RiderService riderService;
    private final RiderRepository riderRepository;
    private final List<OrderLifecycleListener> lifecycleListeners;

    public OrderService(
            OrderRepository orderRepository,
            OrderEventRepository orderEventRepository,
            DispatchOfferRepository offerRepository,
            @Lazy DispatchQueue dispatchQueue,
            RestaurantService restaurantService,
            RiderService riderService,
            RiderRepository riderRepository,
            @Autowired(required = false) @Lazy List<OrderLifecycleListener> lifecycleListeners) {
        this.orderRepository = orderRepository;
        this.orderEventRepository = orderEventRepository;
        this.offerRepository = offerRepository;
        this.dispatchQueue = dispatchQueue;
        this.restaurantService = restaurantService;
        this.riderService = riderService;
        this.riderRepository = riderRepository;
        this.lifecycleListeners = lifecycleListeners != null ? lifecycleListeners : List.of();
    }

    public CreateOrderResult createOrder(Long customerId, CreateOrderRequest request, String idempotencyKey) {
        String normalizedKey = (idempotencyKey != null && !idempotencyKey.isBlank())
                ? idempotencyKey.trim()
                : null;

        if (normalizedKey != null) {
            Optional<Order> existing = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, normalizedKey);
            if (existing.isPresent()) {
                return new CreateOrderResult(existing.get(), true);
            }
        }

        Optional<Restaurant> restaurantOpt = restaurantService.findById(request.getRestaurantId());
        double restLat = request.getRestaurantLat() != null
                ? request.getRestaurantLat()
                : restaurantOpt.map(Restaurant::getLatitude).orElse(RestaurantService.DEFAULT_LATITUDE);
        double restLng = request.getRestaurantLng() != null
                ? request.getRestaurantLng()
                : restaurantOpt.map(Restaurant::getLongitude).orElse(RestaurantService.DEFAULT_LONGITUDE);

        // Default dropoff ~1.5km NE of restaurant if caller omitted dropoff coords
        double dropLat = request.getDropoffLat() != null ? request.getDropoffLat() : restLat + 0.012;
        double dropLng = request.getDropoffLng() != null ? request.getDropoffLng() : restLng + 0.010;

        LocalDateTime now = LocalDateTime.now();
        Order order = new Order();
        order.setCustomerId(customerId);
        order.setRestaurantId(request.getRestaurantId());
        order.setTotal(request.getTotal());
        order.setStatus(OrderStatus.PLACED);
        order.setPaymentStatus(PaymentStatus.PENDING);
        order.setPaymentMethod(request.getPaymentMethod());
        order.setIdempotencyKey(normalizedKey);
        order.setRestaurantLat(restLat);
        order.setRestaurantLng(restLng);
        order.setDropoffLat(dropLat);
        order.setDropoffLng(dropLng);
        order.setItemsSummary(request.getItemsSummary());
        order.setNotes(request.getNotes());
        order.setEstimatedPrepMinutes(restaurantOpt.map(Restaurant::getAvgPrepMinutes).orElse(10));
        order.setSurgeMultiplier(computeSurgeMultiplier());
        order.setCreatedAt(now);
        order.setUpdatedAt(now);

        Order saved;
        try {
            saved = orderRepository.saveAndFlush(order);
        } catch (DataIntegrityViolationException ex) {
            if (normalizedKey != null) {
                Optional<Order> existing = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, normalizedKey);
                if (existing.isPresent()) {
                    return new CreateOrderResult(existing.get(), true);
                }
            }
            throw ex;
        }

        recordEvent(saved.getId(), "ORDER_PLACED", null, OrderStatus.PLACED.name(),
                Role.CUSTOMER.name(), customerId, "Order placed; awaiting payment confirmation");
        notifyStatusChanged(saved, null, "Order placed");
        return new CreateOrderResult(saved, false);
    }

    public double computeSurgeMultiplier() {
        long waitingOrders = orderRepository.countByStatusAndRiderIdIsNull(OrderStatus.READY);
        int freeRiders = Math.max(1, riderService.countEligibleAvailableRiders());
        double ratio = (double) waitingOrders / freeRiders;
        if (ratio <= 0.8) {
            return 1.0;
        }
        if (ratio <= 1.5) {
            return 1.25;
        }
        if (ratio <= 2.5) {
            return 1.5;
        }
        return 2.0;
    }

    public Order getOrderById(Long id) {
        return orderRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND",
                        "Order not found with ID: " + id));
    }

    public List<Order> getAllOrders() {
        return orderRepository.findAll();
    }

    public List<Order> getOrdersByCustomer(Long customerId) {
        return orderRepository.findByCustomerId(customerId);
    }

    public List<Order> getOrdersByRestaurant(Long restaurantId) {
        return orderRepository.findByRestaurantId(restaurantId);
    }

    public List<Order> getActiveOrdersForRider(Long riderId) {
        return orderRepository.findByRiderIdAndStatusIn(
                riderId, List.of(OrderStatus.READY, OrderStatus.PICKED_UP, OrderStatus.DELIVERED));
    }

    public List<OrderEvent> getOrderEvents(Long orderId) {
        return orderEventRepository.findByOrderIdOrderByCreatedAtAscIdAsc(orderId);
    }

    public boolean canAccessOrder(Order order, Long userId, Role role) {
        if (role == Role.ADMIN) {
            return true;
        }
        if (role == Role.CUSTOMER) {
            return order.getCustomerId().equals(userId);
        }
        if (role == Role.RESTAURANT) {
            return restaurantService.findByUserId(userId)
                    .map(r -> r.getId().equals(order.getRestaurantId()))
                    .orElse(false);
        }
        if (role == Role.RIDER) {
            if (order.getRiderId() == null) {
                return false;
            }
            return riderService.findByUserId(userId)
                    .map(r -> r.getId().equals(order.getRiderId()))
                    .orElse(false);
        }
        return false;
    }

    @Transactional
    public Order updateOrderStatus(Long id, OrderStatus newStatus, Long actorUserId, Role actorRole, String reason) {
        Order order = orderRepository.findByIdForUpdate(id)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND",
                        "Order not found with ID: " + id));

        OrderStatus currentStatus = order.getStatus();

        // Authorization & ownership checks per transition
        validateActorForTransition(order, currentStatus, newStatus, actorUserId, actorRole);

        // Legal state machine transition check
        boolean validTransition = isLegalTransition(currentStatus, newStatus);
        if (!validTransition) {
            throw ApiException.conflict("INVALID_STATE_TRANSITION",
                    "Invalid order status transition: " + currentStatus + " to " + newStatus);
        }

        // Payment must be confirmed before the restaurant starts preparing the order.
        if (newStatus == OrderStatus.READY && order.getPaymentMethod() == PaymentMethod.ONLINE
                && order.getPaymentStatus() != PaymentStatus.PAID) {
            throw ApiException.conflict("PAYMENT_REQUIRED",
                    "Order cannot be marked ready before payment succeeds");
        }

        if (newStatus == OrderStatus.DELIVERED && order.getPaymentStatus() != PaymentStatus.PAID) {
            throw ApiException.conflict("PAYMENT_REQUIRED",
                    "Order cannot be delivered before payment is collected");
        }

        // Rider must be assigned before PICKED_UP
        if (newStatus == OrderStatus.PICKED_UP && order.getRiderId() == null) {
            throw ApiException.conflict("NO_RIDER_ASSIGNED",
                    "Cannot mark order PICKED_UP before a rider is assigned");
        }

        LocalDateTime now = LocalDateTime.now();
        order.setStatus(newStatus);
        order.setUpdatedAt(now);

        switch (newStatus) {
            case ACCEPTED -> order.setAcceptedAt(now);
            case READY -> {
                order.setReadyAt(now);
                order.setSurgeMultiplier(computeSurgeMultiplier());
            }
            case PICKED_UP -> order.setPickedUpAt(now);
            case DELIVERED -> order.setDeliveredAt(now);
            case CANCELLED -> {
                order.setCancelledAt(now);
                order.setCancellationReason(reason != null && !reason.isBlank() ? reason : "Cancelled by " + actorRole);
            }
            default -> {
            }
        }

        Order updatedOrder = orderRepository.saveAndFlush(order);

        // Release rider capacity atomically when order completes or is cancelled after assignment
        if ((newStatus == OrderStatus.DELIVERED || newStatus == OrderStatus.CANCELLED)
                && updatedOrder.getRiderId() != null) {
            riderRepository.decrementActiveOrders(updatedOrder.getRiderId());
        }

        // Immediately supersede any pending dispatch offers when an order is cancelled
        if (newStatus == OrderStatus.CANCELLED) {
            offerRepository.supersedeAllPendingOffersForOrder(updatedOrder.getId(), now);
        }

        String note = (reason != null && !reason.isBlank())
                ? reason
                : "Status changed from " + currentStatus + " to " + newStatus;
        recordEvent(updatedOrder.getId(), "STATUS_CHANGED", currentStatus.name(), newStatus.name(),
                actorRole.name(), actorUserId, note);

        notifyStatusChanged(updatedOrder, currentStatus, note);

        // Trigger async dispatch ONLY AFTER transaction commits
        if (newStatus == OrderStatus.READY && updatedOrder.getRiderId() == null) {
            Long orderId = updatedOrder.getId();
            enqueueDispatchAfterCommit(orderId);
        }

        return updatedOrder;
    }

    private void enqueueDispatchAfterCommit(Long orderId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchQueue.enqueue(orderId);
                }
            });
        } else {
            dispatchQueue.enqueue(orderId);
        }
    }

    private boolean isLegalTransition(OrderStatus current, OrderStatus next) {
        return switch (current) {
            case PLACED -> next == OrderStatus.ACCEPTED || next == OrderStatus.CANCELLED;
            case ACCEPTED -> next == OrderStatus.READY || next == OrderStatus.CANCELLED;
            case READY -> next == OrderStatus.PICKED_UP || next == OrderStatus.CANCELLED;
            case PICKED_UP -> next == OrderStatus.DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }

    private void validateActorForTransition(Order order, OrderStatus current, OrderStatus next,
                                            Long actorUserId, Role actorRole) {
        if (actorRole == Role.ADMIN) {
            return;
        }

        if (next == OrderStatus.CANCELLED) {
            if (actorRole == Role.CUSTOMER) {
                if (!order.getCustomerId().equals(actorUserId)) {
                    throw ApiException.forbidden("FORBIDDEN", "You can only cancel your own orders");
                }
                if (current != OrderStatus.PLACED && current != OrderStatus.ACCEPTED) {
                    throw ApiException.conflict("INVALID_STATE_TRANSITION",
                            "Customers can only cancel orders in PLACED or ACCEPTED status");
                }
                return;
            }
            if (actorRole == Role.RESTAURANT) {
                assertRestaurantOwner(order, actorUserId);
                if (current != OrderStatus.PLACED && current != OrderStatus.ACCEPTED) {
                    throw ApiException.conflict("INVALID_STATE_TRANSITION",
                            "Restaurants can only cancel orders before READY status");
                }
                return;
            }
            throw ApiException.forbidden("FORBIDDEN", "Riders cannot cancel orders");
        }

        if (next == OrderStatus.ACCEPTED || next == OrderStatus.READY) {
            if (actorRole != Role.RESTAURANT) {
                throw ApiException.forbidden("FORBIDDEN", "Only the restaurant or admin can mark order " + next);
            }
            assertRestaurantOwner(order, actorUserId);
            return;
        }

        if (next == OrderStatus.PICKED_UP && actorRole == Role.RESTAURANT) {
            assertRestaurantOwner(order, actorUserId);
            return;
        }

        if (next == OrderStatus.PICKED_UP || next == OrderStatus.DELIVERED) {
            if (actorRole != Role.RIDER) {
                throw ApiException.forbidden("FORBIDDEN", "Only the assigned rider or admin can mark order " + next);
            }
            Rider rider = riderService.findByUserId(actorUserId)
                    .orElseThrow(() -> ApiException.forbidden("FORBIDDEN", "Rider profile not found"));
            if (order.getRiderId() == null || !order.getRiderId().equals(rider.getId())) {
                throw ApiException.forbidden("FORBIDDEN", "Only the assigned rider can update this order");
            }
        }
    }

    private void assertRestaurantOwner(Order order, Long actorUserId) {
        Restaurant restaurant = restaurantService.findByUserId(actorUserId)
                .orElseThrow(() -> ApiException.forbidden("FORBIDDEN", "Restaurant profile not found"));
        if (!restaurant.getId().equals(order.getRestaurantId())) {
            throw ApiException.forbidden("FORBIDDEN", "You can only manage orders for your own restaurant");
        }
    }

    @Transactional
    public Order markPaymentSucceeded(Long orderId, String eventId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND",
                        "Order not found with ID: " + orderId));
        if (order.getPaymentMethod() == PaymentMethod.CASH_ON_DELIVERY) {
            throw ApiException.conflict("CASH_ON_DELIVERY_ONLY",
                    "Cash-on-delivery payment must be confirmed by the assigned rider");
        }
        if (order.getPaymentStatus() != PaymentStatus.PAID) {
            order.setPaymentStatus(PaymentStatus.PAID);
            order.setPaidAt(LocalDateTime.now());
            order.setUpdatedAt(LocalDateTime.now());
            order = orderRepository.saveAndFlush(order);
            recordEvent(order.getId(), "PAYMENT_SUCCEEDED", order.getStatus().name(), order.getStatus().name(),
                    "PAYMENT_GATEWAY", null, "Payment confirmed (event " + eventId + ")");
            notifyPaymentUpdated(order);
        }
        return order;
    }

    @Transactional
    public Order markPaymentFailed(Long orderId, String eventId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND",
                        "Order not found with ID: " + orderId));
        if (order.getPaymentMethod() == PaymentMethod.CASH_ON_DELIVERY) {
            throw ApiException.conflict("CASH_ON_DELIVERY_ONLY",
                    "Cash-on-delivery payments cannot be failed by the online payment provider");
        }
        if (order.getPaymentStatus() != PaymentStatus.PAID) {
            order.setPaymentStatus(PaymentStatus.FAILED);
            order.setUpdatedAt(LocalDateTime.now());
            order = orderRepository.saveAndFlush(order);
            recordEvent(order.getId(), "PAYMENT_FAILED", order.getStatus().name(), order.getStatus().name(),
                    "PAYMENT_GATEWAY", null, "Payment failed (event " + eventId + ")");
            notifyPaymentUpdated(order);
        }
        return order;
    }

    @Transactional
    public Order collectCashPayment(Long orderId, BigDecimal amount, Long actorUserId, Role actorRole) {
        if (actorRole != Role.RIDER) {
            throw ApiException.forbidden("FORBIDDEN", "Only the assigned rider can confirm cash collection");
        }

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND",
                        "Order not found with ID: " + orderId));
        Rider rider = riderService.findByUserId(actorUserId)
                .orElseThrow(() -> ApiException.forbidden("FORBIDDEN", "Rider profile not found"));
        if (order.getRiderId() == null || !order.getRiderId().equals(rider.getId())) {
            throw ApiException.forbidden("FORBIDDEN", "Only the assigned rider can confirm this payment");
        }
        if (order.getPaymentMethod() != PaymentMethod.CASH_ON_DELIVERY) {
            throw ApiException.conflict("CASH_PAYMENT_NOT_ALLOWED",
                    "Cash collection is only available for cash-on-delivery orders");
        }
        if (amount.compareTo(order.getTotal()) != 0) {
            throw ApiException.badRequest("PAYMENT_AMOUNT_MISMATCH",
                    "Collected amount must match the order total");
        }
        if (order.getPaymentStatus() == PaymentStatus.PAID) {
            return order;
        }
        if (order.getStatus() != OrderStatus.PICKED_UP) {
            throw ApiException.conflict("ORDER_NOT_PICKED_UP",
                    "Cash can be collected after the rider picks up the order");
        }
        if (order.getPaymentStatus() != PaymentStatus.PENDING) {
            throw ApiException.conflict("INVALID_PAYMENT_STATUS",
                    "This cash-on-delivery payment is not pending");
        }

        LocalDateTime now = LocalDateTime.now();
        order.setPaymentStatus(PaymentStatus.PAID);
        order.setPaidAt(now);
        order.setUpdatedAt(now);
        Order paidOrder = orderRepository.saveAndFlush(order);
        recordEvent(orderId, "CASH_PAYMENT_COLLECTED", PaymentStatus.PENDING.name(),
                PaymentStatus.PAID.name(), actorRole.name(), actorUserId,
                "Assigned rider confirmed cash collection of " + amount.toPlainString());
        notifyPaymentUpdated(paidOrder);
        return paidOrder;
    }

    public OrderEvent recordEvent(Long orderId, String eventType, String fromStatus, String toStatus,
                                  String actorRole, Long actorId, String note) {
        return orderEventRepository.save(
                new OrderEvent(orderId, eventType, fromStatus, toStatus, actorRole, actorId, note)
        );
    }

    private void notifyStatusChanged(Order order, OrderStatus previousStatus, String note) {
        for (OrderLifecycleListener listener : lifecycleListeners) {
            try {
                listener.onOrderStatusChanged(order, previousStatus, note);
            } catch (Exception ignored) {
            }
        }
    }

    public void notifyRiderAssigned(Order order, Long riderId) {
        for (OrderLifecycleListener listener : lifecycleListeners) {
            try {
                listener.onRiderAssigned(order, riderId);
            } catch (Exception ignored) {
            }
        }
    }

    private void notifyPaymentUpdated(Order order) {
        for (OrderLifecycleListener listener : lifecycleListeners) {
            try {
                listener.onPaymentUpdated(order);
            } catch (Exception ignored) {
            }
        }
    }

    public record CreateOrderResult(Order order, boolean replayed) {
    }
}
