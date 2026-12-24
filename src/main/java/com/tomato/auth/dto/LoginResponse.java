package com.tomato.auth.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class LoginResponse {

    private String token;
    private String tokenType;
    private Long userId;
    private String email;
    private String role;
    private Long riderId;
    private Long restaurantId;

    public LoginResponse() {
    }

    public LoginResponse(String token, Long userId, String email, String role) {
        this(token, userId, email, role, null, null);
    }

    public LoginResponse(String token, Long userId, String email, String role, Long riderId, Long restaurantId) {
        this.token = token;
        this.tokenType = "Bearer";
        this.userId = userId;
        this.email = email;
        this.role = role;
        this.riderId = riderId;
        this.restaurantId = restaurantId;
    }

    public String getToken() {
        return token;
    }

    public String getTokenType() {
        return tokenType;
    }

    public Long getUserId() {
        return userId;
    }

    public String getEmail() {
        return email;
    }

    public String getRole() {
        return role;
    }

    public Long getRiderId() {
        return riderId;
    }

    public Long getRestaurantId() {
        return restaurantId;
    }
}
