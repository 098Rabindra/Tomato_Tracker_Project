package com.tomato.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableRabbit
@ConditionalOnProperty(name = "app.dispatch.queue", havingValue = "rabbitmq", matchIfMissing = true)
public class RabbitMQConfig {

    public static final String DISPATCH_QUEUE = "tomato.dispatch.queue";
    public static final String DISPATCH_DLQ = "tomato.dispatch.dlq";
    public static final String DISPATCH_EXCHANGE = "tomato.dispatch.exchange";
    public static final String DISPATCH_DLX = "tomato.dispatch.dlx";
    public static final String DISPATCH_ROUTING_KEY = "tomato.dispatch";
    public static final String DISPATCH_DLQ_ROUTING_KEY = "tomato.dispatch.dead";

    @Value("${spring.rabbitmq.host:localhost}")
    private String host;

    @Value("${spring.rabbitmq.port:5672}")
    private int port;

    @Value("${spring.rabbitmq.username:guest}")
    private String username;

    @Value("${spring.rabbitmq.password:guest}")
    private String password;

    @Value("${app.dispatch.concurrency:4}")
    private int concurrency;

    @Value("${app.dispatch.max-concurrency:12}")
    private int maxConcurrency;

    @Bean
    public ConnectionFactory connectionFactory() {
        CachingConnectionFactory factory = new CachingConnectionFactory(host, port);
        factory.setUsername(username);
        factory.setPassword(password);
        return factory;
    }

    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory) {
        return new RabbitTemplate(connectionFactory);
    }

    @Bean
    public RabbitAdmin rabbitAdmin(ConnectionFactory connectionFactory) {
        return new RabbitAdmin(connectionFactory);
    }

    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setConcurrentConsumers(concurrency);
        factory.setMaxConcurrentConsumers(maxConcurrency);
        factory.setDefaultRequeueRejected(false);
        return factory;
    }

    @Bean
    public Queue dispatchQueue() {
        return QueueBuilder.durable(DISPATCH_QUEUE)
                .withArgument("x-dead-letter-exchange", DISPATCH_DLX)
                .withArgument("x-dead-letter-routing-key", DISPATCH_DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Queue dispatchDeadLetterQueue() {
        return QueueBuilder.durable(DISPATCH_DLQ).build();
    }

    @Bean
    public DirectExchange dispatchExchange() {
        return new DirectExchange(DISPATCH_EXCHANGE);
    }

    @Bean
    public DirectExchange dispatchDeadLetterExchange() {
        return new DirectExchange(DISPATCH_DLX);
    }

    @Bean
    public Binding dispatchBinding(Queue dispatchQueue, DirectExchange dispatchExchange) {
        return BindingBuilder.bind(dispatchQueue)
                .to(dispatchExchange)
                .with(DISPATCH_ROUTING_KEY);
    }

    @Bean
    public Binding dispatchDlqBinding(Queue dispatchDeadLetterQueue, DirectExchange dispatchDeadLetterExchange) {
        return BindingBuilder.bind(dispatchDeadLetterQueue)
                .to(dispatchDeadLetterExchange)
                .with(DISPATCH_DLQ_ROUTING_KEY);
    }
}
