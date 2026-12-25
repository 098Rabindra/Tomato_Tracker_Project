package com.tomato.restaurant;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface DishRepository extends JpaRepository<Dish, Long> {

    List<Dish> findByRestaurantIdOrderByIdDesc(Long restaurantId);

    List<Dish> findByRestaurantIdAndAvailableTrueOrderByIdDesc(Long restaurantId);

    Optional<Dish> findByIdAndRestaurantId(Long id, Long restaurantId);
}
