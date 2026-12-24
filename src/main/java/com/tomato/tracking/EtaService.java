package com.tomato.tracking;

import com.tomato.order.Order;
import com.tomato.order.OrderStatus;
import com.tomato.rider.GeoUtils;
import com.tomato.rider.RiderLocation;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;

@Service
public class EtaService {

    private static final double ROAD_FACTOR = 1.3;
    private static final double AVG_SPEED_KM_PER_HOUR = 22.0;
    private static final double HANDOFF_BUFFER_MIN = 1.0;
    private static final double DISPATCH_WAIT_BUFFER_MIN = 2.0;

    public EtaEstimate estimate(Order order, RiderLocation riderLocation) {
        OrderStatus status = order.getStatus();
        if (status == OrderStatus.DELIVERED) {
            return new EtaEstimate(0, 0, 0.0, 0.0, "DELIVERED");
        }
        if (status == OrderStatus.CANCELLED) {
            return new EtaEstimate(null, null, null, null, "CANCELLED");
        }

        double surgeTrafficFactor = 1.0 + Math.max(0.0, (order.getSurgeMultiplier() - 1.0) * 0.25);
        double effectiveSpeedKmPerMin = (AVG_SPEED_KM_PER_HOUR / 60.0) / surgeTrafficFactor;

        double restToDropoffKm = GeoUtils.haversineKm(
                order.getRestaurantLat(), order.getRestaurantLng(),
                order.getDropoffLat(), order.getDropoffLng()
        ) * ROAD_FACTOR;

        double riderToRestKm = 0.0;
        double remainingDistanceKm;
        double etaMinutes;
        String leg;

        switch (status) {
            case PLACED -> {
                long prepMin = order.getEstimatedPrepMinutes();
                remainingDistanceKm = restToDropoffKm;
                etaMinutes = prepMin + DISPATCH_WAIT_BUFFER_MIN + (restToDropoffKm / effectiveSpeedKmPerMin);
                leg = "AWAITING_CONFIRMATION";
            }
            case ACCEPTED -> {
                long elapsedPrepMin = order.getAcceptedAt() != null
                        ? Math.max(0, Duration.between(order.getAcceptedAt(), LocalDateTime.now()).toMinutes())
                        : 0;
                long remainingPrepMin = Math.max(1, order.getEstimatedPrepMinutes() - elapsedPrepMin);
                remainingDistanceKm = restToDropoffKm;
                etaMinutes = remainingPrepMin + HANDOFF_BUFFER_MIN + (restToDropoffKm / effectiveSpeedKmPerMin);
                leg = "PREPARING";
            }
            case READY -> {
                if (riderLocation != null) {
                    riderToRestKm = GeoUtils.haversineKm(
                            riderLocation.latitude(), riderLocation.longitude(),
                            order.getRestaurantLat(), order.getRestaurantLng()
                    ) * ROAD_FACTOR;
                    remainingDistanceKm = riderToRestKm + restToDropoffKm;
                    etaMinutes = (riderToRestKm / effectiveSpeedKmPerMin)
                            + HANDOFF_BUFFER_MIN
                            + (restToDropoffKm / effectiveSpeedKmPerMin);
                    leg = "TO_RESTAURANT";
                } else {
                    remainingDistanceKm = restToDropoffKm;
                    etaMinutes = DISPATCH_WAIT_BUFFER_MIN + HANDOFF_BUFFER_MIN
                            + (restToDropoffKm / effectiveSpeedKmPerMin);
                    leg = "FINDING_RIDER";
                }
            }
            case PICKED_UP -> {
                if (riderLocation != null) {
                    remainingDistanceKm = GeoUtils.haversineKm(
                            riderLocation.latitude(), riderLocation.longitude(),
                            order.getDropoffLat(), order.getDropoffLng()
                    ) * ROAD_FACTOR;
                } else {
                    remainingDistanceKm = restToDropoffKm;
                }
                etaMinutes = Math.max(0.5, remainingDistanceKm / effectiveSpeedKmPerMin);
                leg = "TO_CUSTOMER";
            }
            default -> {
                remainingDistanceKm = restToDropoffKm;
                etaMinutes = restToDropoffKm / effectiveSpeedKmPerMin;
                leg = status.name();
            }
        }

        int etaSeconds = (int) Math.max(30, Math.round(etaMinutes * 60.0));
        int roundedMinutes = (int) Math.max(1, Math.ceil(etaMinutes));
        return new EtaEstimate(
                roundedMinutes,
                etaSeconds,
                GeoUtils.round(remainingDistanceKm, 2),
                GeoUtils.round(riderToRestKm, 2),
                leg
        );
    }

    public record EtaEstimate(
            Integer etaMinutes,
            Integer etaSeconds,
            Double distanceKm,
            Double distanceToRestaurantKm,
            String leg
    ) {
    }
}
