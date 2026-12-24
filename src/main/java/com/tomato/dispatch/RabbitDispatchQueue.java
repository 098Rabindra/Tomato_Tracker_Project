package com.tomato.dispatch;

import com.tomato.config.RabbitMQConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Service
@ConditionalOnProperty(name = "app.dispatch.queue", havingValue = "rabbitmq", matchIfMissing = true)
public class RabbitDispatchQueue implements DispatchQueue {

    private static final Logger log = LoggerFactory.getLogger(RabbitDispatchQueue.class);

    private final RabbitTemplate rabbitTemplate;
    private final ScheduledExecutorService delayScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dispatch-delay-scheduler");
        t.setDaemon(true);
        return t;
    });

    public RabbitDispatchQueue(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    @Override
    public void enqueue(Long orderId) {
        rabbitTemplate.convertAndSend(
                RabbitMQConfig.DISPATCH_EXCHANGE,
                RabbitMQConfig.DISPATCH_ROUTING_KEY,
                orderId
        );
        log.debug("Enqueued dispatch request to RabbitMQ for orderId={}", orderId);
    }

    @Override
    public void enqueueDelayed(Long orderId, long delayMillis) {
        delayScheduler.schedule(() -> enqueue(orderId), delayMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public String getBackendName() {
        return "rabbitmq";
    }
}
