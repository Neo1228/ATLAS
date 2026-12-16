package com.atlas.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.payment.dto.response.FxResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.PaymentPhase;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.persistence.entity.PaymentAttempt;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.provider.exchange.CachingExchangeRateProvider;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import com.atlas.payment.repository.PaymentRefundRepository;
import com.atlas.payment.repository.PaymentWebhookEventRepository;
import com.atlas.payment.service.FxQuoteObserver;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

/** 실제 DB 경합과 별도로, 잠금과 flush 중 어느 대기에서 기한을 넘겼는지 단조 시계로 고정한다. */
class PaymentFxSnapshotTest {
    private static final long LIMIT = Duration.ofSeconds(600).toNanos();
    private final UUID order = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();
    private final PaymentAttempt initial = attempt();
    private final PaymentAttempt locked = attempt();
    private final AtomicLong time = new AtomicLong();
    private final PaymentAttemptRepository attempts = mock(PaymentAttemptRepository.class);
    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private final PaymentProvider provider = mock(PaymentProvider.class);
    private final FxQuoteObserver observer = mock(FxQuoteObserver.class);
    private final PaymentServiceImpl payments;

    PaymentFxSnapshotTest() {
        var quote = new FxResponse.ExchangeRateQuote(new BigDecimal("1332.4"), "BOK_ECOS_731Y001_0000001",
                LocalDate.of(2026, 12, 15));
        var cache = new CachingExchangeRateProvider(() -> quote, time::get, Duration.ofSeconds(60),
                Duration.ofSeconds(600), Duration.ZERO, null, observer);
        when(tx.getTransaction(any(TransactionDefinition.class))).thenAnswer(invocation -> new SimpleTransactionStatus());
        when(provider.requiresFxSnapshot()).thenReturn(true);
        when(attempts.findByOrderId(order)).thenReturn(Optional.of(initial));
        when(attempts.findById(id)).thenReturn(Optional.of(initial));
        when(attempts.findWithLockByAttemptId(id)).thenReturn(Optional.of(locked));
        payments = PaymentServiceFactory.create(attempts, mock(PaymentRefundRepository.class),
                mock(PaymentWebhookEventRepository.class), mock(PaymentRecoveryRepository.class), tx, provider,
                new FxConversionService(cache, observer), "https://example.test");
    }

    @Test
    void expiryWhileWaitingForTheLockSkipsBothUpdateAndProviderOrder() {
        when(attempts.findWithLockByAttemptId(id)).thenAnswer(ignored -> {
            time.set(LIMIT + 1);
            return Optional.of(locked);
        });
        assertBlocked();
        assertThat(locked.hasFxSnapshot()).isFalse();
        verify(attempts, never()).saveAndFlush(any());
    }

    @Test
    void expiryDuringFlushRollsBackBeforeAnyProviderOrder() {
        when(attempts.saveAndFlush(locked)).thenAnswer(ignored -> {
            time.set(LIMIT + 1);
            return locked;
        });
        assertBlocked();
        verify(attempts).saveAndFlush(locked);
    }

    @Test
    void anotherWinnerIsReusedEvenIfOurProofExpiredWhileWaiting() {
        when(attempts.findWithLockByAttemptId(id)).thenAnswer(ignored -> {
            time.set(LIMIT + 1);
            if (!locked.hasFxSnapshot()) {
                locked.setFxSnapshot(new BigDecimal("1340"), "BOK_ECOS_731Y001_0000001",
                        LocalDate.of(2026, 12, 15), 1_284, "USD");
                locked.setState(PaymentState.VOIDED);
            }
            return Optional.of(locked);
        });
        assertThat(payments.submitInitial(order, BigDecimal.valueOf(17_200)).state()).isEqualTo(PaymentState.VOIDED);
        verify(observer).snapshot(FxQuoteObserver.Snapshot.REUSED);
        verify(attempts, never()).saveAndFlush(any());
        verify(provider, never()).perform(any());
    }

    @Test
    void cancellationDuringConversionCannotFreezeANewAmount() {
        locked.setState(PaymentState.VOIDED);
        assertThatThrownBy(() -> payments.submitInitial(order, BigDecimal.valueOf(17_200)))
                .isInstanceOfSatisfying(PaymentException.class, failure ->
                        assertThat(failure.code()).isEqualTo(PaymentException.Code.INVALID_REQUEST));
        verify(attempts, never()).saveAndFlush(any());
        verify(provider, never()).perform(any());
    }

    private void assertBlocked() {
        assertThatThrownBy(() -> payments.submitInitial(order, BigDecimal.valueOf(17_200)))
                .isInstanceOfSatisfying(PaymentException.class, failure ->
                        assertThat(failure.code()).isEqualTo(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE));
        verify(tx).rollback(any());
        verify(provider, never()).perform(any());
        verify(observer).snapshot(FxQuoteObserver.Snapshot.BLOCKED);
        verify(observer, never()).snapshot(FxQuoteObserver.Snapshot.FIXED);
    }

    private PaymentAttempt attempt() {
        var attempt = new PaymentAttempt(order, id, PaymentState.NOT_STARTED, PaymentPhase.AUTHORIZATION, false);
        attempt.setTotalWon(17_200);
        return attempt;
    }
}
