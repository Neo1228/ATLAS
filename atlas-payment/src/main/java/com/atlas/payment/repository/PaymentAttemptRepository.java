package com.atlas.payment.repository;

import com.atlas.payment.persistence.entity.PaymentAttempt;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentAttemptRepository extends JpaRepository<PaymentAttempt, UUID> {
    @Modifying
    @Query(value = """
            INSERT INTO payment_attempt
                (order_id, attempt_id, state, payment_phase, authorization_active, total_won)
            VALUES (:orderId, :attemptId, 'NOT_STARTED', 'AUTHORIZATION', FALSE, :totalWon)
            ON CONFLICT (order_id) DO UPDATE
            SET total_won = EXCLUDED.total_won
            WHERE payment_attempt.state = 'NOT_STARTED' AND payment_attempt.total_won IS NULL
            """, nativeQuery = true)
    void insertInitial(@Param("orderId") UUID orderId, @Param("totalWon") long totalWon,
            @Param("attemptId") UUID attemptId);

    @Modifying
    @Query(value = """
            INSERT INTO payment_attempt
                (checkout_id, attempt_id, state, payment_phase, authorization_active, total_won)
            VALUES (:checkoutId, :attemptId, 'NOT_STARTED', 'AUTHORIZATION', FALSE, :totalWon)
            ON CONFLICT (checkout_id) DO UPDATE
            SET total_won = EXCLUDED.total_won
            WHERE payment_attempt.state = 'NOT_STARTED' AND payment_attempt.total_won IS NULL
            """, nativeQuery = true)
    void insertCheckoutInitial(@Param("checkoutId") UUID checkoutId, @Param("totalWon") long totalWon,
            @Param("attemptId") UUID attemptId);

    Optional<PaymentAttempt> findByOrderId(UUID orderId);
    Optional<PaymentAttempt> findByCheckoutId(UUID checkoutId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select attempt from PaymentAttempt attempt where attempt.orderId = :orderId")
    Optional<PaymentAttempt> findWithLockByOrderId(@Param("orderId") UUID orderId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select attempt from PaymentAttempt attempt where attempt.checkoutId = :checkoutId")
    Optional<PaymentAttempt> findWithLockByCheckoutId(@Param("checkoutId") UUID checkoutId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select attempt from PaymentAttempt attempt where attempt.attemptId = :attemptId")
    Optional<PaymentAttempt> findWithLockByAttemptId(@Param("attemptId") UUID attemptId);
    /**
     * DB 시계. 인스턴스 간 claim 만료 판정이 노드 시계 차이에 좌우되지 않게 한다(ADR-0120).
     */
    @Query(value = "SELECT clock_timestamp()", nativeQuery = true)
    Instant databaseNow();
    Optional<PaymentAttempt> findByProviderOrderId(String providerOrderId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select attempt from PaymentAttempt attempt where attempt.providerOrderId = :providerOrderId")
    Optional<PaymentAttempt> findWithLockByProviderOrderId(@Param("providerOrderId") String providerOrderId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select attempt from PaymentAttempt attempt where attempt.providerCaptureId = :providerCaptureId")
    Optional<PaymentAttempt> findWithLockByProviderCaptureId(@Param("providerCaptureId") String providerCaptureId);
    Optional<PaymentAttempt> findByProviderCaptureId(String providerCaptureId);
}