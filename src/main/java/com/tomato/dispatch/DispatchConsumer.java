package com.tomato.dispatch;

import com.tomato.config.RabbitMQConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "app.dispatch.queue", havingValue = "rabbitmq", matchIfMissing = true)
public class DispatchConsumer {

    private static final Logger log = LoggerFactory.getLogger(DispatchConsumer.class);

    private final DispatchOfferService offerService;

    public DispatchConsumer(DispatchOfferService offerService) {
        this.offerService = offerService;
    }

    @RabbitListener(queues = RabbitMQConfig.DISPATCH_QUEUE)
    public void receiveDispatchRequest(Long orderId) {
        log.debug("Received dispatch request from RabbitMQ for orderId={}", orderId);
        offerService.dispatchNextRider(orderId);
    }
}
