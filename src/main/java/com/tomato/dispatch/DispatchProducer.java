package com.tomato.dispatch;

import org.springframework.stereotype.Service;

@Service
public class DispatchProducer {

    private final DispatchQueue dispatchQueue;

    public DispatchProducer(DispatchQueue dispatchQueue) {
        this.dispatchQueue = dispatchQueue;
    }

    public void sendDispatchRequest(Long orderId) {
        dispatchQueue.enqueue(orderId);
    }
}
