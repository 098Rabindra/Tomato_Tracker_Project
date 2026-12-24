package com.tomato;

import com.tomato.config.RateLimitFilter;
import com.tomato.order.Order;
import com.tomato.order.OrderStatus;
import com.tomato.rider.HybridRiderLocationStore;
import com.tomato.rider.RiderLocation;
import com.tomato.rider.RiderLocationStore;
import com.tomato.tracking.EtaService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TomatoUnitTests {

    @Test
    void locationStoreFindsNearestAndEvictsSilentRiders() {
        HybridRiderLocationStore store = new HybridRiderLocationStore("memory", 60, null);
        long now = System.currentTimeMillis();

        // Rider 1: ~0.1 km away
        store.updateLocation(1L, 12.9720, 77.5950, now);
        // Rider 2: ~1.2 km away
        store.updateLocation(2L, 12.9820, 77.5946, now);
        // Rider 3: silent for 90s -> offline!
        store.updateLocation(3L, 12.9716, 77.5946, now - 90_000L);

        List<RiderLocationStore.NearbyRider> nearby = store.findNearby(12.9716, 77.5946, 5.0);
        assertEquals(2, nearby.size());
        assertEquals(1L, nearby.get(0).riderId());
        assertEquals(2L, nearby.get(1).riderId());

        List<Long> evicted = store.evictOfflineRiders(now - 60_000L);
        assertEquals(List.of(3L), evicted);
        assertFalse(store.isOnline(3L, now - 60_000L));
        assertTrue(store.isOnline(1L, now - 60_000L));
    }

    @Test
    void etaShrinksAsRiderApproachesDropoff() {
        EtaService etaService = new EtaService();
        Order order = new Order();
        order.setStatus(OrderStatus.PICKED_UP);
        order.setRestaurantLat(12.9716);
        order.setRestaurantLng(77.5946);
        order.setDropoffLat(12.9916);
        order.setDropoffLng(77.6146);
        order.setSurgeMultiplier(1.0);
        order.setCreatedAt(LocalDateTime.now());

        EtaService.EtaEstimate far = etaService.estimate(order,
                new RiderLocation(1L, 12.9716, 77.5946, System.currentTimeMillis()));
        EtaService.EtaEstimate near = etaService.estimate(order,
                new RiderLocation(1L, 12.9896, 77.6126, System.currentTimeMillis()));

        assertTrue(near.etaSeconds() < far.etaSeconds());
        assertTrue(near.distanceKm() < far.distanceKm());
        assertEquals("TO_CUSTOMER", near.leg());
    }

    @Test
    void rateLimitFilterBlocksAfterQuotaExceeded() throws Exception {
        RateLimitFilter filter = new RateLimitFilter(true, 2, 10);

        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/orders/1");
            req.setRemoteAddr("10.0.0.1");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertEquals(200, res.getStatus());
            assertEquals("2", res.getHeader("X-RateLimit-Limit"));
        }

        MockHttpServletRequest blockedReq = new MockHttpServletRequest("GET", "/api/orders/1");
        blockedReq.setRemoteAddr("10.0.0.1");
        MockHttpServletResponse blockedRes = new MockHttpServletResponse();
        filter.doFilter(blockedReq, blockedRes, new MockFilterChain());
        assertEquals(429, blockedRes.getStatus());
        assertTrue(blockedRes.getContentAsString().contains("RATE_LIMITED"));
    }
}
