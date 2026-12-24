package com.tomato.rider;

import com.tomato.auth.JwtUtils;
import com.tomato.exception.ApiException;
import com.tomato.rider.dto.AvailabilityRequest;
import com.tomato.rider.dto.LocationRequest;
import com.tomato.user.Role;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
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
public class RiderController {

    private final RiderService riderService;

    public RiderController(RiderService riderService) {
        this.riderService = riderService;
    }

    private void assertOwnerOrAdmin(Rider rider, Jwt jwt) {
        Role role = JwtUtils.getRole(jwt);
        if (role == Role.ADMIN) {
            return;
        }
        Long userId = JwtUtils.getUserId(jwt);
        if (!rider.getUserId().equals(userId)) {
            throw ApiException.forbidden("FORBIDDEN", "You can only act on your own rider profile");
        }
    }

    @PostMapping("/register")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public ResponseEntity<Rider> registerRider(
            @RequestBody Rider rider,
            @AuthenticationPrincipal Jwt jwt) {

        Long userId = JwtUtils.getUserId(jwt);
        rider.setUserId(userId);
        Rider savedRider = riderService.registerRider(rider);
        return ResponseEntity.status(HttpStatus.CREATED).body(savedRider);
    }

    @GetMapping("/{id}")
    public ResponseEntity<Rider> getRiderById(@PathVariable Long id, @AuthenticationPrincipal Jwt jwt) {
        Rider rider = riderService.getRiderById(id);
        assertOwnerOrAdmin(rider, jwt);
        return ResponseEntity.ok(rider);
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<Rider>> getAllRiders() {
        return ResponseEntity.ok(riderService.getAllRiders());
    }

    @PostMapping("/{id}/location")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public ResponseEntity<Map<String, Object>> updateLocation(
            @PathVariable Long id,
            @Valid @RequestBody LocationRequest request,
            @AuthenticationPrincipal Jwt jwt) {

        Rider rider = riderService.getRiderById(id);
        assertOwnerOrAdmin(rider, jwt);

        Rider updated = riderService.updateLocation(id, request.getLatitude(), request.getLongitude());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", updated.getId());
        body.put("lat", request.getLatitude());
        body.put("lng", request.getLongitude());
        body.put("latitude", request.getLatitude());
        body.put("longitude", request.getLongitude());
        body.put("online", updated.isOnline());
        body.put("available", updated.isAvailable());
        body.put("capacity", updated.getCapacity());
        body.put("activeOrderCount", updated.getActiveOrderCount());
        body.put("store", riderService.getLocationStore().getActiveBackend());
        body.put("lastLocationUpdate", updated.getLastLocationUpdate());
        return ResponseEntity.ok(body);
    }

    @PatchMapping("/{id}/availability")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public ResponseEntity<Rider> updateAvailability(
            @PathVariable Long id,
            @Valid @RequestBody AvailabilityRequest request,
            @AuthenticationPrincipal Jwt jwt) {

        Rider rider = riderService.getRiderById(id);
        assertOwnerOrAdmin(rider, jwt);

        Rider updatedRider = riderService.updateAvailability(id, request.getAvailable());
        return ResponseEntity.ok(updatedRider);
    }

    @GetMapping("/nearby")
    @PreAuthorize("hasAnyRole('RESTAURANT', 'RIDER', 'ADMIN')")
    public ResponseEntity<List<Rider>> getNearbyRiders(
            @RequestParam(required = false) Double latitude,
            @RequestParam(required = false) Double lat,
            @RequestParam(required = false) Double longitude,
            @RequestParam(required = false) Double lng,
            @RequestParam(defaultValue = "5") double radiusKm) {

        Double resolvedLat = latitude != null ? latitude : lat;
        Double resolvedLng = longitude != null ? longitude : lng;
        if (resolvedLat == null || resolvedLng == null) {
            throw ApiException.badRequest("MISSING_COORDINATES",
                    "latitude/lat and longitude/lng query parameters are required");
        }

        List<Rider> riders = riderService.getNearbyAvailableRiders(resolvedLat, resolvedLng, radiusKm);
        return ResponseEntity.ok(riders);
    }
}
