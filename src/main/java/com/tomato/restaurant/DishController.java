package com.tomato.restaurant;

import com.tomato.auth.JwtUtils;
import com.tomato.exception.ApiException;
import com.tomato.user.Role;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/restaurants/{restaurantId}/dishes")
public class DishController {

    private final DishService dishService;
    private final RestaurantService restaurantService;
    private final DishImageStorage imageStorage;

    public DishController(DishService dishService, RestaurantService restaurantService,
                          DishImageStorage imageStorage) {
        this.dishService = dishService;
        this.restaurantService = restaurantService;
        this.imageStorage = imageStorage;
    }

    private boolean isOwnerOrAdmin(Long restaurantId, Jwt jwt) {
        Role role = JwtUtils.getRole(jwt);
        if (role == Role.ADMIN) {
            return true;
        }
        return role == Role.RESTAURANT && restaurantService.findById(restaurantId)
                .map(restaurant -> restaurant.getUserId().equals(JwtUtils.getUserId(jwt)))
                .orElse(false);
    }

    private void requireOwnerOrAdmin(Long restaurantId, Jwt jwt) {
        if (!isOwnerOrAdmin(restaurantId, jwt)) {
            throw ApiException.forbidden("FORBIDDEN", "You can only manage your own restaurant menu");
        }
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')")
    public ResponseEntity<List<Dish>> listDishes(
            @PathVariable Long restaurantId,
            @AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok(dishService.listDishes(restaurantId, isOwnerOrAdmin(restaurantId, jwt)));
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('RESTAURANT', 'ADMIN')")
    public ResponseEntity<Dish> createDish(
            @PathVariable Long restaurantId,
            @Valid @RequestBody DishRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        requireOwnerOrAdmin(restaurantId, jwt);
        return ResponseEntity.status(HttpStatus.CREATED).body(dishService.createDish(restaurantId, request));
    }

    @PutMapping("/{dishId}")
    @PreAuthorize("hasAnyRole('RESTAURANT', 'ADMIN')")
    public ResponseEntity<Dish> updateDish(
            @PathVariable Long restaurantId,
            @PathVariable Long dishId,
            @Valid @RequestBody DishRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        requireOwnerOrAdmin(restaurantId, jwt);
        return ResponseEntity.ok(dishService.updateDish(restaurantId, dishId, request));
    }

    @PostMapping(value = "/image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAnyRole('RESTAURANT', 'ADMIN')")
    public ResponseEntity<Map<String, String>> uploadImage(
            @PathVariable Long restaurantId,
            @RequestPart("image") MultipartFile image,
            @AuthenticationPrincipal Jwt jwt) {
        requireOwnerOrAdmin(restaurantId, jwt);
        restaurantService.getRestaurantById(restaurantId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Map.of("imageUrl", imageStorage.store(image)));
    }
}
