package com.tomato.rider;

public interface RiderLocationListener {

    void onLocationUpdated(Long riderId, double latitude, double longitude, long timestampMillis);
}
