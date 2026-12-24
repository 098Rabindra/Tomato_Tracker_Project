package com.tomato.restaurant;

import com.tomato.exception.ApiException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

@Service
public class RestaurantService {

    public static final double DEFAULT_LATITUDE = 12.9716;
    public static final double DEFAULT_LONGITUDE = 77.5946;

    private final RestaurantRepository restaurantRepository;

    public RestaurantService(RestaurantRepository restaurantRepository) {
        this.restaurantRepository = restaurantRepository;
    }

    public Restaurant createRestaurant(Long userId, String name, Double lat, Double lng) {
        Restaurant restaurant = new Restaurant();
        restaurant.setUserId(userId);
        restaurant.setName(name != null && !name.isBlank() ? name : "Restaurant");
        restaurant.setLatitude(lat != null ? lat : DEFAULT_LATITUDE);
        restaurant.setLongitude(lng != null ? lng : DEFAULT_LONGITUDE);
        restaurant.setAvgPrepMinutes(10);
        return restaurantRepository.save(restaurant);
    }

    public Restaurant getRestaurantById(Long id) {
        return restaurantRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("RESTAURANT_NOT_FOUND",
                        "Restaurant not found with ID: " + id));
    }

    public Optional<Restaurant> findById(Long id) {
        return restaurantRepository.findById(id);
    }

    public Optional<Restaurant> findByUserId(Long userId) {
        return restaurantRepository.findByUserId(userId);
    }

    public List<Restaurant> getAllRestaurants() {
        return restaurantRepository.findAll();
    }

    public Restaurant updateLocation(Long id, double lat, double lng) {
        Restaurant restaurant = getRestaurantById(id);
        restaurant.setLatitude(lat);
        restaurant.setLongitude(lng);
        return restaurantRepository.save(restaurant);
    }
}
