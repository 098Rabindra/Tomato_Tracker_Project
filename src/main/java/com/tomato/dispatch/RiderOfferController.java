package com.tomato.dispatch;

import com.tomato.auth.JwtUtils;
import com.tomato.exception.ApiException;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderService;
import com.tomato.user.Role;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/riders")
public class RiderOfferController {

    private final DispatchOfferService offerService;
    private final RiderService riderService;

    public RiderOfferController(DispatchOfferService offerService, RiderService riderService) {
        this.offerService = offerService;
        this.riderService = riderService;
    }

    private void assertOwnerOrAdmin(Long riderId, Jwt jwt) {
        Role role = JwtUtils.getRole(jwt);
        if (role == Role.ADMIN) {
            return;
        }
        Long userId = JwtUtils.getUserId(jwt);
        Rider rider = riderService.getRiderById(riderId);
        if (!rider.getUserId().equals(userId)) {
            throw ApiException.forbidden("FORBIDDEN", "You can only access offers for your own rider profile");
        }
    }

    // Exact test-hook contract: GET /api/riders/:id/offers -> {"offers": [{"offer_id", "order_id"}]}
    @GetMapping("/{id}/offers")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> getOffers(
            @PathVariable Long id,
            @AuthenticationPrincipal Jwt jwt) {

        assertOwnerOrAdmin(id, jwt);

        List<DispatchOffer> offers = offerService.getPendingOffers(id);
        List<Map<String, Object>> responseOffers = offers.stream().map(offer -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("offer_id", offer.getId());
            item.put("order_id", offer.getOrderId());
            item.put("status", offer.getStatus().name());
            item.put("distance_km", offer.getDistanceKm());
            item.put("batched", offer.isBatched());
            item.put("expires_at", offer.getExpiresAt().toString());
            return item;
        }).toList();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("offers", responseOffers);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> acceptOffer(
            @PathVariable Long id,
            @PathVariable Long offerId,
            @AuthenticationPrincipal Jwt jwt) {

        assertOwnerOrAdmin(id, jwt);

        DispatchOfferService.OfferActionResult result = offerService.acceptOffer(offerId, id);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("message", result.message());
        response.put("offer_id", result.offerId());
        response.put("offerId", result.offerId());
        response.put("order_id", result.orderId());
        response.put("orderId", result.orderId());
        response.put("rider_id", result.riderId());
        response.put("status", result.status());
        response.put("batched", result.batched());
        response.put("active_order_count", result.activeOrderCount());
        response.put("capacity", result.capacity());
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{id}/offers/{offerId}/reject")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> rejectOffer(
            @PathVariable Long id,
            @PathVariable Long offerId,
            @AuthenticationPrincipal Jwt jwt) {

        assertOwnerOrAdmin(id, jwt);

        DispatchOfferService.OfferActionResult result = offerService.rejectOffer(offerId, id);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("message", result.message());
        response.put("offer_id", result.offerId());
        response.put("offerId", result.offerId());
        response.put("order_id", result.orderId());
        response.put("orderId", result.orderId());
        response.put("status", result.status());
        return ResponseEntity.ok(response);
    }
}
