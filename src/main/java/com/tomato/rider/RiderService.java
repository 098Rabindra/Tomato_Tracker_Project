package com.tomato.rider;

import com.tomato.exception.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
public class RiderService {

    private final RiderRepository riderRepository;
    private final RiderLocationStore locationStore;
    private final List<RiderLocationListener> locationListeners;
    private final long offlineTimeoutSeconds;
    private final long dbSyncIntervalMs;

    private final ConcurrentHashMap<Long, Long> lastDbSyncMillis = new ConcurrentHashMap<>();

    public RiderService(
            RiderRepository riderRepository,
            RiderLocationStore locationStore,
            @Autowired(required = false) @Lazy List<RiderLocationListener> locationListeners,
            @Value("${app.location.offline-timeout-seconds:60}") long offlineTimeoutSeconds,
            @Value("${app.location.db-sync-interval-seconds:30}") long dbSyncIntervalSeconds) {
        this.riderRepository = riderRepository;
        this.locationStore = locationStore;
        this.locationListeners = locationListeners != null ? locationListeners : List.of();
        this.offlineTimeoutSeconds = offlineTimeoutSeconds;
        this.dbSyncIntervalMs = dbSyncIntervalSeconds * 1000L;
    }

    public Rider registerRider(Rider rider) {
        rider.setAvailable(true);
        rider.setOnline(false);
        if (rider.getCapacity() == null || rider.getCapacity() < 1) {
            rider.setCapacity(2);
        }
        rider.setActiveOrderCount(0);
        return riderRepository.save(rider);
    }

    public Rider getRiderById(Long id) {
        return riderRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND",
                        "Rider not found with ID: " + id));
    }

    public Optional<Rider> findByUserId(Long userId) {
        return riderRepository.findByUserId(userId);
    }

    public List<Rider> getAllRiders() {
        return riderRepository.findAll();
    }

    public Rider updateLocation(Long id, Double latitude, Double longitude) {
        long nowMs = System.currentTimeMillis();
        LocalDateTime now = LocalDateTime.now();

        // Check existence (lightweight primary-key lookup)
        Rider rider = getRiderById(id);
        boolean wasOffline = !rider.isOnline();
        boolean missingCoords = rider.getLatitude() == null || rider.getLongitude() == null;

        // Always write to the hot Redis GEO / in-memory spatial index immediately
        locationStore.updateLocation(id, latitude, longitude, nowMs);

        // Throttle DB row writes to avoid hammering PostgreSQL on every 5s ping
        Long lastSync = lastDbSyncMillis.get(id);
        boolean shouldSyncDb = wasOffline || missingCoords || lastSync == null
                || (nowMs - lastSync) >= dbSyncIntervalMs;

        rider.setLatitude(latitude);
        rider.setLongitude(longitude);
        rider.setLastLocationUpdate(now);
        rider.setOnline(true);

        if (shouldSyncDb) {
            rider = riderRepository.save(rider);
            lastDbSyncMillis.put(id, nowMs);
        }

        // Broadcast live location to SSE tracking subscribers
        for (RiderLocationListener listener : locationListeners) {
            try {
                listener.onLocationUpdated(id, latitude, longitude, nowMs);
            } catch (Exception ignored) {
                // Never fail location ingestion because a downstream subscriber errored
            }
        }

        return rider;
    }

    public Optional<RiderLocation> getLiveLocation(Long riderId) {
        Optional<RiderLocation> live = locationStore.getLocation(riderId);
        if (live.isPresent()) {
            return live;
        }
        return riderRepository.findById(riderId)
                .filter(r -> r.getLatitude() != null && r.getLongitude() != null)
                .map(r -> new RiderLocation(
                        r.getId(),
                        r.getLatitude(),
                        r.getLongitude(),
                        r.getLastLocationUpdate() != null
                                ? r.getLastLocationUpdate().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                                : 0L
                ));
    }

    public boolean isRiderOnline(Rider rider) {
        long cutoffMs = System.currentTimeMillis() - (offlineTimeoutSeconds * 1000L);
        if (locationStore.isOnline(rider.getId(), cutoffMs)) {
            return true;
        }
        if (rider.getLastLocationUpdate() == null) {
            return false;
        }
        return !rider.getLastLocationUpdate()
                .isBefore(LocalDateTime.now().minusSeconds(offlineTimeoutSeconds));
    }

    public List<Rider> getAvailableRiders() {
        long cutoff = System.currentTimeMillis() - (offlineTimeoutSeconds * 1000L);
        return riderRepository.findByAvailableTrue().stream()
                .filter(Rider::isOnline)
                .filter(Rider::hasCapacity)
                .filter(r -> locationStore.isOnline(r.getId(), cutoff) || isRiderOnline(r))
                .toList();
    }

    public int countEligibleAvailableRiders() {
        return getAvailableRiders().size();
    }

    public double calculateDistance(double lat1, double lon1, double lat2, double lon2) {
        return GeoUtils.haversineKm(lat1, lon1, lat2, lon2);
    }

    /**
     * Queries the GEO location store first for O(log N + M) nearest-rider lookup,
     * then enriches and filters by availability & remaining capacity.
     */
    public List<RiderCandidate> findNearbyCandidates(
            double targetLatitude,
            double targetLongitude,
            double radiusKm) {

        List<RiderLocationStore.NearbyRider> nearby = locationStore.findNearby(
                targetLatitude, targetLongitude, radiusKm);

        if (nearby.isEmpty()) {
            // Fallback check in case DB has online riders not yet loaded in memory (e.g., after restart)
            long cutoffMs = System.currentTimeMillis() - (offlineTimeoutSeconds * 1000L);
            List<Rider> fallback = riderRepository.findByAvailableTrue().stream()
                    .filter(Rider::isOnline)
                    .filter(Rider::hasCapacity)
                    .filter(r -> r.getLatitude() != null && r.getLongitude() != null)
                    .filter(this::isRiderOnline)
                    .toList();
            List<RiderCandidate> fallbackCandidates = new ArrayList<>();
            for (Rider r : fallback) {
                double dist = GeoUtils.haversineKm(targetLatitude, targetLongitude, r.getLatitude(), r.getLongitude());
                if (dist <= radiusKm) {
                    locationStore.updateLocation(r.getId(), r.getLatitude(), r.getLongitude(),
                            System.currentTimeMillis());
                    fallbackCandidates.add(new RiderCandidate(r, r.getLatitude(), r.getLongitude(), dist));
                }
            }
            fallbackCandidates.sort(Comparator.comparingDouble(RiderCandidate::distanceKm));
            return fallbackCandidates;
        }

        List<Long> ids = nearby.stream().map(RiderLocationStore.NearbyRider::riderId).toList();
        Map<Long, Rider> riderMap = riderRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(Rider::getId, r -> r));

        List<RiderCandidate> candidates = new ArrayList<>();
        for (RiderLocationStore.NearbyRider nr : nearby) {
            Rider rider = riderMap.get(nr.riderId());
            if (rider == null || !rider.isAvailable() || !rider.isOnline() || !rider.hasCapacity()) {
                continue;
            }
            candidates.add(new RiderCandidate(rider, nr.latitude(), nr.longitude(), nr.distanceKm()));
        }
        return candidates;
    }

    public List<Rider> getNearbyAvailableRiders(double latitude, double longitude, double radiusKm) {
        return findNearbyCandidates(latitude, longitude, radiusKm).stream()
                .map(RiderCandidate::rider)
                .toList();
    }

    @Transactional
    public void markOfflineRiders() {
        long cutoffMs = Instant.now().minus(Duration.ofSeconds(offlineTimeoutSeconds)).toEpochMilli();
        LocalDateTime cutoffTime = LocalDateTime.now().minusSeconds(offlineTimeoutSeconds);

        List<Long> evictedIds = locationStore.evictOfflineRiders(cutoffMs);
        if (!evictedIds.isEmpty()) {
            List<Rider> riders = riderRepository.findAllById(evictedIds);
            for (Rider rider : riders) {
                if (rider.isOnline()) {
                    rider.setOnline(false);
                    riderRepository.save(rider);
                }
            }
        }

        // Also sweep any DB rows whose persisted heartbeat is stale
        List<Rider> staleDbRiders = riderRepository.findByOnlineTrueAndLastLocationUpdateBefore(cutoffTime);
        for (Rider rider : staleDbRiders) {
            if (!locationStore.isOnline(rider.getId(), cutoffMs)) {
                rider.setOnline(false);
                riderRepository.save(rider);
            }
        }
    }

    public Rider updateAvailability(Long id, boolean available) {
        Rider rider = getRiderById(id);

        if (available && !isRiderOnline(rider)) {
            throw ApiException.conflict("RIDER_OFFLINE",
                    "Rider must be online before becoming available");
        }
        if (available && !rider.hasCapacity()) {
            throw ApiException.conflict("RIDER_AT_CAPACITY",
                    "Rider is currently at maximum order capacity");
        }

        rider.setAvailable(available);
        return riderRepository.save(rider);
    }

    public RiderLocationStore getLocationStore() {
        return locationStore;
    }

    public record RiderCandidate(Rider rider, double latitude, double longitude, double distanceKm) {
    }
}
