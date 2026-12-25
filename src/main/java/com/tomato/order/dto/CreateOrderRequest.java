package com.tomato.order.dto;

import com.tomato.order.PaymentMethod;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class CreateOrderRequest {

    @NotNull(message = "Restaurant ID is required")
    @JsonAlias({"restaurant_id"})
    private Long restaurantId;

    @NotNull(message = "Order total is required")
    @DecimalMin(value = "0.01", message = "Order total must be greater than zero")
    @JsonAlias({"amount"})
    private BigDecimal total;

    @JsonAlias({"dropoff_lat", "customer_lat", "customerLat"})
    private Double dropoffLat;

    @JsonAlias({"dropoff_lng", "customer_lng", "customerLng"})
    private Double dropoffLng;

    @JsonAlias({"restaurant_lat", "pickup_lat", "pickupLat"})
    private Double restaurantLat;

    @JsonAlias({"restaurant_lng", "pickup_lng", "pickupLng"})
    private Double restaurantLng;

    private Map<String, Object> dropoff;
    private Map<String, Object> pickup;

    @JsonAlias({"items_summary"})
    private String itemsSummary;

    private Object items;

    private String notes;

    @JsonAlias("payment_method")
    private PaymentMethod paymentMethod = PaymentMethod.ONLINE;

    public Long getRestaurantId() {
        return restaurantId;
    }

    public void setRestaurantId(Long restaurantId) {
        this.restaurantId = restaurantId;
    }

    public BigDecimal getTotal() {
        return total;
    }

    public void setTotal(BigDecimal total) {
        this.total = total;
    }

    public Double getDropoffLat() {
        return dropoffLat != null ? dropoffLat : extractCoord(dropoff, "lat", "latitude");
    }

    public void setDropoffLat(Double dropoffLat) {
        this.dropoffLat = dropoffLat;
    }

    public Double getDropoffLng() {
        return dropoffLng != null ? dropoffLng : extractCoord(dropoff, "lng", "longitude");
    }

    public void setDropoffLng(Double dropoffLng) {
        this.dropoffLng = dropoffLng;
    }

    public Double getRestaurantLat() {
        return restaurantLat != null ? restaurantLat : extractCoord(pickup, "lat", "latitude");
    }

    public void setRestaurantLat(Double restaurantLat) {
        this.restaurantLat = restaurantLat;
    }

    public Double getRestaurantLng() {
        return restaurantLng != null ? restaurantLng : extractCoord(pickup, "lng", "longitude");
    }

    public void setRestaurantLng(Double restaurantLng) {
        this.restaurantLng = restaurantLng;
    }

    public Map<String, Object> getDropoff() {
        return dropoff;
    }

    public void setDropoff(Map<String, Object> dropoff) {
        this.dropoff = dropoff;
    }

    public Map<String, Object> getPickup() {
        return pickup;
    }

    public void setPickup(Map<String, Object> pickup) {
        this.pickup = pickup;
    }

    public String getItemsSummary() {
        if (itemsSummary != null && !itemsSummary.isBlank()) {
            return itemsSummary;
        }
        if (items != null) {
            String raw = items.toString();
            return raw.length() > 990 ? raw.substring(0, 990) : raw;
        }
        return null;
    }

    public void setItemsSummary(String itemsSummary) {
        this.itemsSummary = itemsSummary;
    }

    public Object getItems() {
        return items;
    }

    public void setItems(Object items) {
        this.items = items;
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = notes;
    }

    public PaymentMethod getPaymentMethod() {
        return paymentMethod != null ? paymentMethod : PaymentMethod.ONLINE;
    }

    public void setPaymentMethod(PaymentMethod paymentMethod) {
        this.paymentMethod = paymentMethod;
    }

    private static Double extractCoord(Map<String, Object> map, String k1, String k2) {
        if (map == null) {
            return null;
        }
        Object v = map.containsKey(k1) ? map.get(k1) : map.get(k2);
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        if (v instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }
}
