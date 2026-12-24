package com.tomato.rider;

import java.util.List;
import java.util.Optional;

public interface RiderLocationStore {

    void updateLocation(Long riderId, double latitude, double longitude, long timestampMillis);

    Optional<RiderLocation> getLocation(Long riderId);

    List<NearbyRider> findNearby(double latitude, double longitude, double radiusKm);

    List<Long> evictOfflineRiders(long cutoffMillis);

    void markOffline(Long riderId);

    boolean isOnline(Long riderId, long cutoffMillis);

    int activeCount(long cutoffMillis);

    String getActiveBackend();

    record NearbyRider(Long riderId, double latitude, double longitude, double distanceKm, long updatedAtMillis) {
    }
}
