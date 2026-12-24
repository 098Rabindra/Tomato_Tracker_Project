package com.tomato.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, Long> {

    List<Order> findByCustomerId(Long customerId);

    List<Order> findByRestaurantId(Long restaurantId);

    Optional<Order> findByCustomerIdAndIdempotencyKey(Long customerId, String idempotencyKey);

    List<Order> findByRiderIdAndStatusIn(Long riderId, Collection<OrderStatus> statuses);

    List<Order> findByStatusAndRiderIdIsNull(OrderStatus status);

    List<Order> findByStatusIn(Collection<OrderStatus> statuses);

    long countByStatusAndRiderIdIsNull(OrderStatus status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") Long id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Order o
               SET o.riderId = :riderId,
                   o.assignedAt = :assignedAt,
                   o.updatedAt = :assignedAt
             WHERE o.id = :orderId
               AND o.riderId IS NULL
               AND o.status = :expectedStatus
            """)
    int assignRiderAtomically(@Param("orderId") Long orderId,
                              @Param("riderId") Long riderId,
                              @Param("expectedStatus") OrderStatus expectedStatus,
                              @Param("assignedAt") LocalDateTime assignedAt);
}
