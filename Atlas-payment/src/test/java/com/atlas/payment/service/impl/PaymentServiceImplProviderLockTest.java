package com.atlas.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.payment.dto.response.PaymentProviderResponse;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.model.PaymentPhase;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.persistence.entity.PaymentAttempt;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.util.JdkIdGenerator;

class PaymentServiceImplProviderLockTest {
    @Test
    void ownerLockIsReleasedBeforeProviderHttpCall() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        PaymentAttempt attempt = new PaymentAttempt(orderId, attemptId, PaymentState.CAPTURE_PENDING,
                PaymentPhase.CAPTURE, true);
        attempt.setTotalWon(1_000);
        PaymentAttemptRepository attempts = mock(PaymentAttemptRepository.class);
        when(attempts.findByOrderId(orderId)).thenReturn(Optional.of(attempt));
        when(attempts.findWithLockByAttemptId(attemptId)).thenReturn(Optional.of(attempt));
        when(attempts.databaseNow()).thenReturn(Instant.EPOCH);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());
        CountDownLatch providerStarted = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);
        PaymentProvider provider = mock(PaymentProvider.class);
        when(provider.providerCurrency()).thenReturn("KRW");
        when(provider.requiresFxSnapshot()).thenReturn(false);
        when(provider.perform(any())).thenAnswer(invocation -> {
            providerStarted.countDown();
            if (!releaseProvider.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting to release provider");
            }
            return new PaymentProviderResponse(PaymentProviderResponse.Outcome.CAPTURED,
                    null, null, "CAPTURE-1", null);
        });
        PaymentServiceImpl.OwnerLocks locks = new PaymentServiceImpl.OwnerLocks();
        PaymentServiceImpl service = new PaymentServiceImpl(attempts, mock(PaymentRecoveryRepository.class),
                transactionManager, provider, mock(FxConversionService.class), locks, mock(PaymentRefunds.class),
                mock(PaymentWebhooks.class), new JdkIdGenerator(), Clock.systemUTC(), "https://example.test",
                Duration.ofSeconds(30), Duration.ofMinutes(30), Duration.ofSeconds(2), Duration.ofSeconds(10));
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<PaymentResponse> reconcile = executor.submit(() -> service.reconcile(orderId, "reconcile-lock"));
            assertThat(providerStarted.await(10, TimeUnit.SECONDS)).isTrue();
            Future<String> lockProbe = executor.submit(() -> locks.withLock(orderId, () -> "acquired"));
            assertThat(lockProbe.get(1, TimeUnit.SECONDS))
                    .as("owner lock must not be held while PayPal HTTP call is running")
                    .isEqualTo("acquired");
            releaseProvider.countDown();
            assertThat(reconcile.get(10, TimeUnit.SECONDS).state()).isEqualTo(PaymentState.CAPTURED);
        } finally {
            releaseProvider.countDown();
        }
        assertThat(locks.registeredKeyCount()).isZero();
    }
}
