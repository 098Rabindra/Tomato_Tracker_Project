package com.tomato.payment;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "payment_events", uniqueConstraints = {
        @UniqueConstraint(name = "uk_payment_events_event_id", columnNames = {"eventId"})
})
public class PaymentEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 128)
    private String eventId;

    @Column(nullable = false, length = 64)
    private String eventType;

    @Column(nullable = false)
    private Long orderId;

    @Column(precision = 10, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, length = 32)
    private String processingStatus;

    @Column(nullable = false)
    private LocalDateTime processedAt;

    public PaymentEvent() {
    }

    public PaymentEvent(String eventId, String eventType, Long orderId, BigDecimal amount, String processingStatus) {
        this.eventId = eventId;
        this.eventType = eventType;
        this.orderId = orderId;
        this.amount = amount;
        this.processingStatus = processingStatus;
        this.processedAt = LocalDateTime.now();
    }

    public Long getId() {
        return id;
    }

    public String getEventId() {
        return eventId;
    }

    public String getEventType() {
        return eventType;
    }

    public Long getOrderId() {
        return orderId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getProcessingStatus() {
        return processingStatus;
    }

    public LocalDateTime getProcessedAt() {
        return processedAt;
    }
}
