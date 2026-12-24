package com.tomato.restaurant;

import com.tomato.auth.JwtUtils;
import com.tomato.exception.ApiException;
import com.tomato.rider.dto.LocationRequest;
import com.tomato.user.Role;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/restaurants")
public class RestaurantController {

    private final RestaurantService restaurantService;

    public RestaurantController(RestaurantService restaurantService) {
        this.restaurantService = restaurantService;
    }

    @GetMapping
    public ResponseEntity<List<Restaurant>> listRestaurants() {
        return ResponseEntity.ok(restaurantService.getAllRestaurants());
    }

    @GetMapping("/{id}")
    public ResponseEntity<Restaurant> getRestaurant(@PathVariable Long id) {
        return ResponseEntity.ok(restaurantService.getRestaurantById(id));
    }

    @PostMapping("/{id}/location")
    @PreAuthorize("hasAnyRole('RESTAURANT', 'ADMIN')")
    public ResponseEntity<Restaurant> updateLocation(
            @PathVariable Long id,
            @Valid @RequestBody LocationRequest request,
            @AuthenticationPrincipal Jwt jwt) {

        Restaurant restaurant = restaurantService.getRestaurantById(id);
        Role role = JwtUtils.getRole(jwt);
        Long userId = JwtUtils.getUserId(jwt);

        if (role != Role.ADMIN && !restaurant.getUserId().equals(userId)) {
            throw ApiException.forbidden("FORBIDDEN", "You can only update your own restaurant location");
        }

        return ResponseEntity.ok(
                restaurantService.updateLocation(id, request.getLatitude(), request.getLongitude())
        );
    }
}
