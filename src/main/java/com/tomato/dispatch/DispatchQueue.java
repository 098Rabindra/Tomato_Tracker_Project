package com.tomato.dispatch;

public interface DispatchQueue {

    void enqueue(Long orderId);

    void enqueueDelayed(Long orderId, long delayMillis);

    String getBackendName();
}
