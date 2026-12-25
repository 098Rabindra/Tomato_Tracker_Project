package com.tomato.restaurant;

import com.tomato.exception.ApiException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class DishService {

    private final DishRepository dishRepository;
    private final RestaurantService restaurantService;

    public DishService(DishRepository dishRepository, RestaurantService restaurantService) {
        this.dishRepository = dishRepository;
        this.restaurantService = restaurantService;
    }

    public List<Dish> listDishes(Long restaurantId, boolean includeUnavailable) {
        restaurantService.getRestaurantById(restaurantId);
        return includeUnavailable
                ? dishRepository.findByRestaurantIdOrderByIdDesc(restaurantId)
                : dishRepository.findByRestaurantIdAndAvailableTrueOrderByIdDesc(restaurantId);
    }

    @Transactional
    public Dish createDish(Long restaurantId, DishRequest request) {
        restaurantService.getRestaurantById(restaurantId);
        Dish dish = new Dish();
        dish.setRestaurantId(restaurantId);
        applyRequest(dish, request);
        return dishRepository.save(dish);
    }

    @Transactional
    public Dish updateDish(Long restaurantId, Long dishId, DishRequest request) {
        Dish dish = dishRepository.findByIdAndRestaurantId(dishId, restaurantId)
                .orElseThrow(() -> ApiException.notFound("DISH_NOT_FOUND", "Dish not found"));
        applyRequest(dish, request);
        return dishRepository.save(dish);
    }

    private void applyRequest(Dish dish, DishRequest request) {
        dish.setName(request.name().trim());
        dish.setDescription(request.description() == null ? "" : request.description().trim());
        dish.setPrice(request.price());
        dish.setImageUrl(request.imageUrl());
        dish.setAvailable(request.available() == null || request.available());
    }
}
