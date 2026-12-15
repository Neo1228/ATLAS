package com.atlas.application.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.application.repository.PayPalReconciliationCheckpointRepository;
import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.provider.PayPalReconciliationProvider;
import com.atlas.payment.provider.paypal.PayPalTransactionPage;
import com.atlas.payment.service.PayPalPullReconciliationService;
import com.atlas.payment.service.PayPalReportMatchQueryService;
import com.atlas.settlement.service.SettlementReconciliationQuery;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.junit.jupiter.api.Nested;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;

class PayPalReconciliationSchedulerTest {
    private static final Instant NOW = Instant.parse("2026-11-30T12:00:00Z");
    private static final Instant WINDOW_END = Instant.parse("2026-11-30T00:00:00Z");

    private final PayPalReconciliationCheckpointRepository checkpoints =
            mock(PayPalReconciliationCheckpointRepository.class);
    private final PayPalReconciliationProvider paypal = mock(PayPalReconciliationProvider.class);
    private final PayPalPullReconciliationService pullPayments = mock(PayPalPullReconciliationService.class);
    private final OrderRefundService orderRefunds = mock(OrderRefundService.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);

    @Test
    void cursorIsNotAdvancedWhenAProviderPageFails() {
        when(checkpoints.claim(eq("paypal-transactions-daily"), any(UUID.class))).thenReturn(true);
        when(checkpoints.lastSuccessfulAt("paypal-transactions-daily")).thenReturn(Optional.empty());
        when(checkpoints.renew(eq("paypal-transactions-daily"), any(UUID.class))).thenReturn(true);
        when(checkpoints.advance(eq("paypal-transactions-daily"), any(UUID.class), any(Instant.class))).thenReturn(true);
        when(paypal.searchTransactions(any(), any(), eq(1)))
                .thenReturn(new PayPalTransactionPage(List.of(), 1, 500, true));
        when(paypal.searchTransactions(any(), any(), eq(2))).thenThrow(new IllegalStateException("provider unavailable"));
        PayPalTransactionReconciliationService transactions = new PayPalTransactionReconciliationService(
                paypal, mock(PayPalReportMatchQueryService.class), mock(SettlementReconciliationQuery.class));
        PayPalReconciliationScheduler worker = worker(transactions);

        worker.reconcileDailyTransactions();

        verify(checkpoints, never()).complete(eq("paypal-transactions-daily"), any(UUID.class), any(Instant.class));
        verify(checkpoints).release(eq("paypal-transactions-daily"), any(UUID.class));
    }

    @Test
    void cursorAdvancesOnlyAfterProviderReportsTheFinalPage() {
        when(checkpoints.claim(eq("paypal-transactions-daily"), any(UUID.class))).thenReturn(true);
        when(checkpoints.lastSuccessfulAt("paypal-transactions-daily")).thenReturn(Optional.empty());
        when(checkpoints.renew(eq("paypal-transactions-daily"), any(UUID.class))).thenReturn(true);
        when(checkpoints.advance(eq("paypal-transactions-daily"), any(UUID.class), any(Instant.class))).thenReturn(true);
        when(paypal.searchTransactions(any(), any(), eq(1)))
                .thenReturn(new PayPalTransactionPage(List.of(), 1, 500, true));
        when(paypal.searchTransactions(any(), any(), eq(2)))
                .thenReturn(new PayPalTransactionPage(List.of(), 2, 500, false));
        when(checkpoints.complete(eq("paypal-transactions-daily"), any(UUID.class), eq(WINDOW_END))).thenReturn(true);
        PayPalTransactionReconciliationService transactions = new PayPalTransactionReconciliationService(
                paypal, mock(PayPalReportMatchQueryService.class), mock(SettlementReconciliationQuery.class));
        PayPalReconciliationScheduler worker = worker(transactions);

        worker.reconcileDailyTransactions();

        verify(paypal).searchTransactions(Instant.parse("2026-11-29T00:00:00Z"), WINDOW_END, 1);
        verify(paypal).searchTransactions(Instant.parse("2026-11-29T00:00:00Z"), WINDOW_END, 2);
        verify(checkpoints).complete(eq("paypal-transactions-daily"), any(UUID.class), eq(WINDOW_END));
    }

    private PayPalReconciliationScheduler worker(PayPalTransactionReconciliationService transactions) {
        return new PayPalReconciliationScheduler(checkpoints, transactions, paypal, pullPayments, orderRefunds,
                transactionManager, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Nested
    static class PayPalReconciliationSchedulerEnabledTest {

        private final ApplicationContextRunner runner = new ApplicationContextRunner()
                .withBean(PayPalReconciliationCheckpointRepository.class,
                        () -> mock(PayPalReconciliationCheckpointRepository.class))
                .withBean(PayPalTransactionReconciliationService.class,
                        () -> mock(PayPalTransactionReconciliationService.class))
                .withBean(PayPalReconciliationProvider.class, () -> mock(PayPalReconciliationProvider.class))
                .withBean(PayPalPullReconciliationService.class, () -> mock(PayPalPullReconciliationService.class))
                .withBean(OrderRefundService.class, () -> mock(OrderRefundService.class))
                .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
                .withBean(Clock.class, Clock::systemUTC)
                .withUserConfiguration(PayPalReconciliationScheduler.class);

        @Test
        void runsByDefaultWhenTheProviderIsPayPal() {
            runner.withPropertyValues("atlas.payment.provider=paypal")
                    .run(context -> assertThat(context).hasSingleBean(PayPalReconciliationScheduler.class));
        }

        @Test
        void canBeSwitchedOffWithoutChangingTheProvider() {
            runner.withPropertyValues("atlas.payment.provider=paypal",
                            "atlas.payment.paypal.reconciliation.worker.enabled=false")
                    .run(context -> assertThat(context).doesNotHaveBean(PayPalReconciliationScheduler.class));
        }

        @Test
        void staysOffWhenTheProviderIsNotPayPal() {
            runner.withPropertyValues("atlas.payment.provider=disabled")
                    .run(context -> assertThat(context).doesNotHaveBean(PayPalReconciliationScheduler.class));
        }

    }
}
