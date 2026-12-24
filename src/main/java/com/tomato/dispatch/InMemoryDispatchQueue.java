package com.tomato.dispatch;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-process async dispatch queue with dedicated background worker pool.
 * Used for standalone dev/test runs when an external RabbitMQ broker is disabled.
 */
@Service
@ConditionalOnProperty(name = "app.dispatch.queue", havingValue = "inmemory")
public class InMemoryDispatchQueue implements DispatchQueue {

    private static final Logger log = LoggerFactory.getLogger(InMemoryDispatchQueue.class);

    private final DispatchOfferService offerService;
    private final int workerCount;
    private final LinkedBlockingQueue<Long> queue = new LinkedBlockingQueue<>(10_000);
    private final AtomicBoolean running = new AtomicBoolean(true);

    private ExecutorService workers;
    private ScheduledExecutorService delayScheduler;

    public InMemoryDispatchQueue(
            @Lazy DispatchOfferService offerService,
            @Value("${app.dispatch.concurrency:4}") int workerCount) {
        this.offerService = offerService;
        this.workerCount = Math.max(1, workerCount);
    }

    @PostConstruct
    public void start() {
        this.workers = Executors.newFixedThreadPool(workerCount, r -> {
            Thread t = new Thread(r, "dispatch-worker");
            t.setDaemon(true);
            return t;
        });
        this.delayScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dispatch-delay-scheduler");
            t.setDaemon(true);
            return t;
        });

        for (int i = 0; i < workerCount; i++) {
            workers.submit(this::workerLoop);
        }
        log.info("Started in-memory async dispatch queue with {} workers", workerCount);
    }

    private void workerLoop() {
        while (running.get()) {
            try {
                Long orderId = queue.poll(500, TimeUnit.MILLISECONDS);
                if (orderId != null) {
                    offerService.dispatchNextRider(orderId);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                log.warn("Error processing dispatch queue item: {}", ex.getMessage());
            }
        }
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (delayScheduler != null) {
            delayScheduler.shutdownNow();
        }
        if (workers != null) {
            workers.shutdownNow();
        }
    }

    @Override
    public void enqueue(Long orderId) {
        if (!queue.offer(orderId)) {
            log.warn("Dispatch queue full; dropping duplicate/overflow enqueue for orderId={}", orderId);
        }
    }

    @Override
    public void enqueueDelayed(Long orderId, long delayMillis) {
        if (running.get() && delayScheduler != null) {
            delayScheduler.schedule(() -> enqueue(orderId), delayMillis, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public String getBackendName() {
        return "in-memory-async-queue";
    }
}
