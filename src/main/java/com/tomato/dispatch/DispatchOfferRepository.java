package com.tomato.dispatch;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface DispatchOfferRepository extends JpaRepository<DispatchOffer, Long> {

    List<DispatchOffer> findByRiderIdAndStatus(Long riderId, OfferStatus status);

    List<DispatchOffer> findByRiderIdAndStatusAndExpiresAtAfter(Long riderId, OfferStatus status, LocalDateTime now);

    List<DispatchOffer> findByOrderId(Long orderId);

    List<DispatchOffer> findByOrderIdOrderByCreatedAtAscIdAsc(Long orderId);

    List<DispatchOffer> findByStatus(OfferStatus status);

    List<DispatchOffer> findByStatusAndExpiresAtBefore(OfferStatus status, LocalDateTime now);

    boolean existsByOrderIdAndStatus(Long orderId, OfferStatus status);

    long countByRiderIdAndStatusAndExpiresAtAfter(Long riderId, OfferStatus status, LocalDateTime now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM DispatchOffer o WHERE o.id = :id")
    Optional<DispatchOffer> findByIdForUpdate(@Param("id") Long id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE DispatchOffer o
               SET o.status = :newStatus,
                   o.respondedAt = :now
             WHERE o.id = :offerId
               AND o.status = :expectedStatus
            """)
    int transitionOfferStatus(@Param("offerId") Long offerId,
                              @Param("expectedStatus") OfferStatus expectedStatus,
                              @Param("newStatus") OfferStatus newStatus,
                              @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE DispatchOffer o
               SET o.status = 'SUPERSEDED',
                   o.respondedAt = :now
             WHERE o.orderId = :orderId
               AND o.id <> :acceptedOfferId
               AND o.status = 'PENDING'
            """)
    int supersedeOtherPendingOffers(@Param("orderId") Long orderId,
                                    @Param("acceptedOfferId") Long acceptedOfferId,
                                    @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE DispatchOffer o
               SET o.status = 'SUPERSEDED',
                   o.respondedAt = :now
             WHERE o.orderId = :orderId
               AND o.status = 'PENDING'
            """)
    int supersedeAllPendingOffersForOrder(@Param("orderId") Long orderId,
                                          @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE DispatchOffer o
               SET o.status = 'EXPIRED',
                   o.respondedAt = :now
             WHERE o.status = 'PENDING'
               AND o.expiresAt <= :now
               AND o.id = :offerId
            """)
    int expireOfferIfTimedOut(@Param("offerId") Long offerId, @Param("now") LocalDateTime now);
}
