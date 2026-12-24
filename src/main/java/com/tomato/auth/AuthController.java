package com.tomato.auth;

import com.tomato.auth.dto.LoginRequest;
import com.tomato.auth.dto.LoginResponse;
import com.tomato.auth.dto.RegisterRequest;
import com.tomato.exception.ApiException;
import com.tomato.restaurant.Restaurant;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderService;
import com.tomato.user.AppUser;
import com.tomato.user.Role;
import com.tomato.user.UserService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final UserService userService;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final RiderService riderService;
    private final RestaurantService restaurantService;

    public AuthController(UserService userService,
                          PasswordEncoder passwordEncoder,
                          JwtService jwtService,
                          RiderService riderService,
                          RestaurantService restaurantService) {

        this.userService = userService;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.riderService = riderService;
        this.restaurantService = restaurantService;
    }

    // USER REGISTRATION
    @PostMapping("/register")
    public ResponseEntity<Map<String, Object>> register(
            @Valid @RequestBody RegisterRequest request) {

        if (userService.emailExists(request.getEmail())) {
            throw ApiException.conflict("EMAIL_EXISTS", "Email already registered");
        }

        if (request.getRole() == Role.ADMIN) {
            throw ApiException.forbidden("FORBIDDEN", "Admin registration is not allowed");
        }

        if (request.getRole() == Role.RIDER) {
            if (request.getPhone() == null || !request.getPhone().matches("\\d{10}")) {
                throw ApiException.badRequest("INVALID_PHONE", "Valid 10-digit phone number is required");
            }
        }

        AppUser user = new AppUser();
        user.setFullName(request.getFullName());
        user.setEmail(request.getEmail());
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setRole(request.getRole());

        AppUser savedUser = userService.saveUser(user);

        Long riderId = null;
        Long restaurantId = null;

        if (savedUser.getRole() == Role.RIDER) {
            Rider rider = new Rider();
            rider.setUserId(savedUser.getId());
            rider.setFullName(savedUser.getFullName());
            rider.setPhone(request.getPhone());
            Rider savedRider = riderService.registerRider(rider);
            riderId = savedRider.getId();
        } else if (savedUser.getRole() == Role.RESTAURANT) {
            Restaurant savedRestaurant = restaurantService.createRestaurant(
                    savedUser.getId(),
                    savedUser.getFullName(),
                    request.getLatitude(),
                    request.getLongitude()
            );
            restaurantId = savedRestaurant.getId();
        }

        String token = jwtService.generateToken(savedUser);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", "User registered successfully");
        body.put("userId", savedUser.getId());
        body.put("email", savedUser.getEmail());
        body.put("role", savedUser.getRole().name());
        body.put("token", token);
        body.put("tokenType", "Bearer");
        if (riderId != null) {
            body.put("riderId", riderId);
        }
        if (restaurantId != null) {
            body.put("restaurantId", restaurantId);
        }

        return ResponseEntity.status(HttpStatus.CREATED).body(body);
    }

    // USER LOGIN
    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(
            @Valid @RequestBody LoginRequest request) {

        AppUser user;
        try {
            user = userService.getUserByEmail(request.getEmail());
        } catch (RuntimeException ex) {
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }

        if (!passwordEncoder.matches(request.getPassword(), user.getPassword())) {
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }

        if (!user.isEnabled()) {
            throw ApiException.forbidden("ACCOUNT_DISABLED", "Account is disabled");
        }

        String token = jwtService.generateToken(user);

        Long riderId = null;
        Long restaurantId = null;

        if (user.getRole() == Role.RIDER) {
            riderId = riderService.findByUserId(user.getId())
                    .map(Rider::getId)
                    .orElse(null);
        } else if (user.getRole() == Role.RESTAURANT) {
            restaurantId = restaurantService.findByUserId(user.getId())
                    .map(Restaurant::getId)
                    .orElse(null);
        }

        LoginResponse response = new LoginResponse(
                token,
                user.getId(),
                user.getEmail(),
                user.getRole().name(),
                riderId,
                restaurantId
        );

        return ResponseEntity.ok(response);
    }
}
