package com.tomato.support.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public class SupportAskRequest {

    @NotNull(message = "order_id is required")
    @JsonAlias({"order_id"})
    private Long orderId;

    @NotBlank(message = "question is required")
    @JsonAlias({"message", "query"})
    private String question;

    public Long getOrderId() {
        return orderId;
    }

    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }
}
