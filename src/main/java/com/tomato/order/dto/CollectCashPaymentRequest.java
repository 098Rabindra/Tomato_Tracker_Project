package com.tomato.order.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

public record CollectCashPaymentRequest(
        @NotNull(message = "Collected amount is required")
        @DecimalMin(value = "0.01", message = "Collected amount must be greater than zero")
        BigDecimal amount) {
}
