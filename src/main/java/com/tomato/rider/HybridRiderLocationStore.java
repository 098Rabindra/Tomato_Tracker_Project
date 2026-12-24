package com.tomato.rider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-throughput rider location store backed by Redis GEO (GEOADD / GEOSEARCH + heartbeat ZSET)
 * with an in-memory spatial grid index as L1 cache and automatic resilience fallback when Redis is
 * disabled or temporarily unreachable.
 */
@Component
public class HybridRiderLocationStore implements RiderLocationStore {

    private static final Logger log = LoggerFactory.getLogger(HybridRiderLocationStore.class);

    public static final String GEO_KEY = "tomato:riders:geo";
    public static final String HEARTBEAT_KEY = "tomato:riders:heartbeats";

    private static final double CELL_DEGREES = 0.05; // ~5.5 km cell size at equator

    private final String storeMode;
    private final long offlineTimeoutMs;
    private final StringRedisTemplate redisTemplate;

    private final ConcurrentHashMap<Long, RiderLocation> memoryLocations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<Long>> spatialGrid = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, String> riderCells = new ConcurrentHashMap<>();

    private volatile boolean redisHealthy = true;
    private volatile long lastRedisFailureLogMs = 0L;

    public HybridRiderLocationStore(
            @Value("${app.location.store:redis}") String storeMode,
            @Value("${app.location.offline-timeout-seconds:60}") long offlineTimeoutSeconds,
            @Autowired(required = false) StringRedisTemplate redisTemplate) {
        this.storeMode = storeMode;
        this.offlineTimeoutMs = offlineTimeoutSeconds * 1000L;
        this.redisTemplate = redisTemplate;
    }

    private boolean useRedis() {
        return "redis".equalsIgnoreCase(storeMode) && redisTemplate != null;
    }

    private String cellKey(double lat, double lng) {
        int latBucket = (int) Math.floor(lat / CELL_DEGREES);
        int lngBucket = (int) Math.floor(lng / CELL_DEGREES);
        return latBucket + ":" + lngBucket;
    }

    private void putMemory(Long riderId, double lat, double lng, long timestampMillis) {
        RiderLocation loc = new RiderLocation(riderId, lat, lng, timestampMillis);
        memoryLocations.put(riderId, loc);

        String newCell = cellKey(lat, lng);
        String oldCell = riderCells.put(riderId, newCell);
        if (oldCell != null && !oldCell.equals(newCell)) {
            Set<Long> oldSet = spatialGrid.get(oldCell);
            if (oldSet != null) {
                oldSet.remove(riderId);
            }
        }
        spatialGrid.computeIfAbsent(newCell, k -> ConcurrentHashMap.newKeySet()).add(riderId);
    }

    private void removeMemory(Long riderId) {
        memoryLocations.remove(riderId);
        String cell = riderCells.remove(riderId);
        if (cell != null) {
            Set<Long> set = spatialGrid.get(cell);
            if (set != null) {
                set.remove(riderId);
            }
        }
    }

    private void logRedisWarning(String op, Exception ex) {
        long now = System.currentTimeMillis();
        redisHealthy = false;
        if (now - lastRedisFailureLogMs > 30_000L) {
            lastRedisFailureLogMs = now;
            log.warn("Redis location store unavailable during {}, falling back to in-memory spatial index: {}",
                    op, ex.getMessage());
        }
    }

    @Override
    public void updateLocation(Long riderId, double latitude, double longitude, long timestampMillis) {
        putMemory(riderId, latitude, longitude, timestampMillis);

        if (useRedis()) {
            try {
                String member = riderId.toString();
                // Redis GEO uses (longitude, latitude)
                redisTemplate.opsForGeo().add(GEO_KEY, new Point(longitude, latitude), member);
                redisTemplate.opsForZSet().add(HEARTBEAT_KEY, member, timestampMillis);
                redisHealthy = true;
            } catch (Exception ex) {
                logRedisWarning("updateLocation", ex);
            }
        }
    }

    @Override
    public Optional<RiderLocation> getLocation(Long riderId) {
        RiderLocation mem = memoryLocations.get(riderId);
        if (mem != null) {
            return Optional.of(mem);
        }
        if (useRedis()) {
            try {
                String member = riderId.toString();
                List<Point> positions = redisTemplate.opsForGeo().position(GEO_KEY, member);
                Double score = redisTemplate.opsForZSet().score(HEARTBEAT_KEY, member);
                if (positions != null && !positions.isEmpty() && positions.get(0) != null && score != null) {
                    Point p = positions.get(0);
                    RiderLocation loc = new RiderLocation(riderId, p.getY(), p.getX(), score.longValue());
                    putMemory(riderId, loc.latitude(), loc.longitude(), loc.updatedAtMillis());
                    redisHealthy = true;
                    return Optional.of(loc);
                }
            } catch (Exception ex) {
                logRedisWarning("getLocation", ex);
            }
        }
        return Optional.empty();
    }

    @Override
    public List<NearbyRider> findNearby(double latitude, double longitude, double radiusKm) {
        long cutoffMillis = System.currentTimeMillis() - offlineTimeoutMs;

        if (useRedis() && redisHealthy) {
            try {
                GeoResults<RedisGeoCommands.GeoLocation<String>> results = redisTemplate.opsForGeo().search(
                        GEO_KEY,
                        GeoReference.fromCoordinate(longitude, latitude),
                        new Distance(radiusKm, Metrics.KILOMETERS),
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                                .includeCoordinates()
                                .includeDistance()
                                .sortAscending()
                );

                List<NearbyRider> nearby = new ArrayList<>();
                if (results != null) {
                    for (GeoResult<RedisGeoCommands.GeoLocation<String>> r : results) {
                        RedisGeoCommands.GeoLocation<String> content = r.getContent();
                        if (content == null || content.getName() == null) {
                            continue;
                        }
                        Long riderId;
                        try {
                            riderId = Long.parseLong(content.getName());
                        } catch (NumberFormatException ignored) {
                            continue;
                        }
                        Double lastPing = redisTemplate.opsForZSet().score(HEARTBEAT_KEY, content.getName());
                        if (lastPing == null || lastPing.longValue() < cutoffMillis) {
                            continue;
                        }
                        Point pt = content.getPoint();
                        double distKm = r.getDistance() != null ? r.getDistance().getValue() : 0.0;
                        nearby.add(new NearbyRider(
                                riderId,
                                pt != null ? pt.getY() : latitude,
                                pt != null ? pt.getX() : longitude,
                                distKm,
                                lastPing.longValue()
                        ));
                    }
                }
                redisHealthy = true;
                return nearby;
            } catch (Exception ex) {
                logRedisWarning("findNearby", ex);
            }
        }

        return findNearbyInMemory(latitude, longitude, radiusKm, cutoffMillis);
    }

    private List<NearbyRider> findNearbyInMemory(double latitude, double longitude, double radiusKm, long cutoffMillis) {
        // Expand grid search window to safely cover radiusKm accounting for latitude cosine shrinkage
        double latDeltaDeg = radiusKm / 111.0;
        double cosLat = Math.max(0.1, Math.cos(Math.toRadians(latitude)));
        double lngDeltaDeg = radiusKm / (111.0 * cosLat);

        int minLat = (int) Math.floor((latitude - latDeltaDeg) / CELL_DEGREES);
        int maxLat = (int) Math.floor((latitude + latDeltaDeg) / CELL_DEGREES);
        int minLng = (int) Math.floor((longitude - lngDeltaDeg) / CELL_DEGREES);
        int maxLng = (int) Math.floor((longitude + lngDeltaDeg) / CELL_DEGREES);

        List<NearbyRider> result = new ArrayList<>();
        for (int latB = minLat; latB <= maxLat; latB++) {
            for (int lngB = minLng; lngB <= maxLng; lngB++) {
                Set<Long> riders = spatialGrid.get(latB + ":" + lngB);
                if (riders == null || riders.isEmpty()) {
                    continue;
                }
                for (Long riderId : riders) {
                    RiderLocation loc = memoryLocations.get(riderId);
                    if (loc == null || loc.updatedAtMillis() < cutoffMillis) {
                        continue;
                    }
                    double distanceKm = GeoUtils.haversineKm(latitude, longitude, loc.latitude(), loc.longitude());
                    if (distanceKm <= radiusKm) {
                        result.add(new NearbyRider(riderId, loc.latitude(), loc.longitude(), distanceKm, loc.updatedAtMillis()));
                    }
                }
            }
        }
        result.sort(Comparator.comparingDouble(NearbyRider::distanceKm));
        return result;
    }

    @Override
    public List<Long> evictOfflineRiders(long cutoffMillis) {
        List<Long> evicted = new ArrayList<>();

        for (Map.Entry<Long, RiderLocation> entry : memoryLocations.entrySet()) {
            if (entry.getValue().updatedAtMillis() < cutoffMillis) {
                evicted.add(entry.getKey());
                removeMemory(entry.getKey());
            }
        }

        if (useRedis()) {
            try {
                Set<String> stale = redisTemplate.opsForZSet().rangeByScore(HEARTBEAT_KEY, Double.NEGATIVE_INFINITY, cutoffMillis - 1);
                if (stale != null && !stale.isEmpty()) {
                    String[] members = stale.toArray(String[]::new);
                    redisTemplate.opsForGeo().remove(GEO_KEY, members);
                    redisTemplate.opsForZSet().remove(HEARTBEAT_KEY, (Object[]) members);
                    for (String m : stale) {
                        try {
                            Long id = Long.parseLong(m);
                            if (!evicted.contains(id)) {
                                evicted.add(id);
                            }
                            removeMemory(id);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                redisHealthy = true;
            } catch (Exception ex) {
                logRedisWarning("evictOfflineRiders", ex);
            }
        }

        return evicted;
    }

    @Override
    public void markOffline(Long riderId) {
        removeMemory(riderId);
        if (useRedis()) {
            try {
                String member = riderId.toString();
                redisTemplate.opsForGeo().remove(GEO_KEY, member);
                redisTemplate.opsForZSet().remove(HEARTBEAT_KEY, member);
                redisHealthy = true;
            } catch (Exception ex) {
                logRedisWarning("markOffline", ex);
            }
        }
    }

    @Override
    public boolean isOnline(Long riderId, long cutoffMillis) {
        RiderLocation loc = memoryLocations.get(riderId);
        if (loc != null) {
            return loc.updatedAtMillis() >= cutoffMillis;
        }
        if (useRedis() && redisHealthy) {
            try {
                Double score = redisTemplate.opsForZSet().score(HEARTBEAT_KEY, riderId.toString());
                redisHealthy = true;
                return score != null && score.longValue() >= cutoffMillis;
            } catch (Exception ex) {
                logRedisWarning("isOnline", ex);
            }
        }
        return false;
    }

    @Override
    public int activeCount(long cutoffMillis) {
        int count = 0;
        for (RiderLocation loc : memoryLocations.values()) {
            if (loc.updatedAtMillis() >= cutoffMillis) {
                count++;
            }
        }
        return count;
    }

    @Override
    public String getActiveBackend() {
        return (useRedis() && redisHealthy) ? "redis-geo" : "in-memory-grid";
    }
}
