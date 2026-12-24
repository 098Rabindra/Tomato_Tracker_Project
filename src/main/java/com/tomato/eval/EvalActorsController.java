package com.tomato.eval;

import com.tomato.auth.JwtService;
import com.tomato.exception.ApiException;
import com.tomato.restaurant.Restaurant;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderRepository;
import com.tomato.rider.RiderService;
import com.tomato.user.AppUser;
import com.tomato.user.Role;
import com.tomato.user.UserService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

@RestController
@RequestMapping("/api/eval")
public class EvalActorsController {

    private static final AtomicLong PHONE_SEQ = new AtomicLong(System.currentTimeMillis() % 1_000_000_000L);

    private final boolean evalEnabled;
    private final UserService userService;
    private final RiderRepository riderRepository;
    private final RiderService riderService;
    private final RestaurantService restaurantService;
    private final JwtService jwtService;
    private final PasswordEncoder passwordEncoder;

    public EvalActorsController(
            @Value("${app.eval.enabled:false}") boolean evalEnabled,
            UserService userService,
            RiderRepository riderRepository,
            RiderService riderService,
            RestaurantService restaurantService,
            JwtService jwtService,
            PasswordEncoder passwordEncoder) {
        this.evalEnabled = evalEnabled;
        this.userService = userService;
        this.riderRepository = riderRepository;
        this.riderService = riderService;
        this.restaurantService = restaurantService;
        this.jwtService = jwtService;
        this.passwordEncoder = passwordEncoder;
    }

    @PostMapping("/actors")
    public ResponseEntity<Map<String, Object>> createActors(@RequestBody(required = false) Map<String, Object> body) {
        if (!evalEnabled) {
            throw ApiException.notFound("NOT_FOUND", "Eval endpoint is disabled");
        }
        if (body == null) {
            body = Map.of();
        }

        int numRiders = intParam(body, "riders", 0, 500);
        int numRestaurants = intParam(body, "restaurants", 0, 200);
        int numCustomers = intParam(body, "customers", 0, 500);
        int riderCapacity = Math.max(1, intParam(body, "rider_capacity", 2, 20));

        double centerLat = RestaurantService.DEFAULT_LATITUDE;
        double centerLng = RestaurantService.DEFAULT_LONGITUDE;
        Object nearObj = body.get("near");
        if (nearObj instanceof Map<?, ?> nearMap) {
            centerLat = doubleParam(nearMap, "lat", doubleParam(nearMap, "latitude", centerLat));
            centerLng = doubleParam(nearMap, "lng", doubleParam(nearMap, "longitude", centerLng));
        }

        String runId = UUID.randomUUID().toString().substring(0, 8);
        String encodedPass = passwordEncoder.encode("eval-pass-" + runId);

        List<Map<String, Object>> ridersOut = new ArrayList<>();
        for (int i = 0; i < numRiders; i++) {
            AppUser user = new AppUser();
            user.setFullName("Eval Rider " + runId + "-" + i);
            user.setEmail("eval.rider." + runId + "." + i + "@tomato.test");
            user.setPassword(encodedPass);
            user.setRole(Role.RIDER);
            user = userService.saveUser(user);

            double jitterLat = centerLat + ThreadLocalRandom.current().nextDouble(-0.004, 0.004);
            double jitterLng = centerLng + ThreadLocalRandom.current().nextDouble(-0.004, 0.004);

            Rider rider = new Rider();
            rider.setUserId(user.getId());
            rider.setFullName(user.getFullName());
            rider.setPhone(String.format("%010d", Math.abs(PHONE_SEQ.incrementAndGet()) % 10_000_000_000L));
            rider.setCapacity(riderCapacity);
            rider.setActiveOrderCount(0);
            rider.setAvailable(true);
            rider.setOnline(true);
            rider.setLatitude(jitterLat);
            rider.setLongitude(jitterLng);
            rider.setLastLocationUpdate(LocalDateTime.now());
            rider = riderRepository.save(rider);

            // Seed hot GEO location store immediately so riders are discoverable right away
            riderService.getLocationStore().updateLocation(rider.getId(), jitterLat, jitterLng, System.currentTimeMillis());

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rider.getId());
            item.put("token", jwtService.generateToken(user));
            item.put("capacity", rider.getCapacity());
            ridersOut.add(item);
        }

        List<Map<String, Object>> restaurantsOut = new ArrayList<>();
        for (int i = 0; i < numRestaurants; i++) {
            AppUser user = new AppUser();
            user.setFullName("Eval Restaurant " + runId + "-" + i);
            user.setEmail("eval.restaurant." + runId + "." + i + "@tomato.test");
            user.setPassword(encodedPass);
            user.setRole(Role.RESTAURANT);
            user = userService.saveUser(user);

            double jitterLat = centerLat + ThreadLocalRandom.current().nextDouble(-0.002, 0.002);
            double jitterLng = centerLng + ThreadLocalRandom.current().nextDouble(-0.002, 0.002);
            Restaurant restaurant = restaurantService.createRestaurant(
                    user.getId(), user.getFullName(), jitterLat, jitterLng);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", restaurant.getId());
            item.put("token", jwtService.generateToken(user));
            restaurantsOut.add(item);
        }

        List<Map<String, Object>> customersOut = new ArrayList<>();
        for (int i = 0; i < numCustomers; i++) {
            AppUser user = new AppUser();
            user.setFullName("Eval Customer " + runId + "-" + i);
            user.setEmail("eval.customer." + runId + "." + i + "@tomato.test");
            user.setPassword(encodedPass);
            user.setRole(Role.CUSTOMER);
            user = userService.saveUser(user);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", user.getId());
            item.put("token", jwtService.generateToken(user));
            customersOut.add(item);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("riders", ridersOut);
        response.put("restaurants", restaurantsOut);
        response.put("customers", customersOut);
        return ResponseEntity.ok(response);
    }

    private int intParam(Map<String, Object> map, String key, int defaultValue, int max) {
        Object v = map.get(key);
        if (v == null) {
            return defaultValue;
        }
        int parsed = (v instanceof Number n) ? n.intValue() : Integer.parseInt(v.toString().trim());
        if (parsed < 0 || parsed > max) {
            throw ApiException.badRequest("INVALID_PARAMETER", key + " must be between 0 and " + max);
        }
        return parsed;
    }

    private double doubleParam(Map<?, ?> map, String key, double defaultValue) {
        Object v = map.get(key);
        if (v == null) {
            return defaultValue;
        }
        return (v instanceof Number n) ? n.doubleValue() : Double.parseDouble(v.toString().trim());
    }
}
