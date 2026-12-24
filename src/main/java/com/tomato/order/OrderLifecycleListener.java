package com.tomato.order;

public interface OrderLifecycleListener {

    void onOrderStatusChanged(Order order, OrderStatus previousStatus, String note);

    void onRiderAssigned(Order order, Long riderId);

    void onPaymentUpdated(Order order);
}
