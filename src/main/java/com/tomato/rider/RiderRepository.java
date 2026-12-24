package com.tomato.rider;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface RiderRepository extends JpaRepository<Rider, Long> {

    Optional<Rider> findByUserId(Long userId);

    Optional<Rider> findByPhone(String phone);

    List<Rider> findByAvailableTrue();

    List<Rider> findByOnlineTrue();

    List<Rider> findByOnlineTrueAndLastLocationUpdateBefore(LocalDateTime cutoff);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Rider r WHERE r.id = :id")
    Optional<Rider> findByIdForUpdate(@Param("id") Long id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Rider r
               SET r.activeOrderCount = r.activeOrderCount + 1,
                   r.available = CASE WHEN (r.activeOrderCount + 1) >= r.capacity THEN false ELSE true END
             WHERE r.id = :riderId
               AND r.activeOrderCount < r.capacity
            """)
    int incrementActiveOrdersIfCapacityAvailable(@Param("riderId") Long riderId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Rider r
               SET r.activeOrderCount = CASE WHEN r.activeOrderCount > 0 THEN r.activeOrderCount - 1 ELSE 0 END,
                   r.available = CASE WHEN r.online = true AND (CASE WHEN r.activeOrderCount > 0 THEN r.activeOrderCount - 1 ELSE 0 END) < r.capacity THEN true ELSE false END
             WHERE r.id = :riderId
            """)
    int decrementActiveOrders(@Param("riderId") Long riderId);
}
