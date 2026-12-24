package com.tomato.rider;

public record RiderLocation(Long riderId, double latitude, double longitude, long updatedAtMillis) {
}
