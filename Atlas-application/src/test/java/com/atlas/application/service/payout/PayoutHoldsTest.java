package com.atlas.application.service.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.account.service.AccountService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.service.SettlementPayoutService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import com.atlas.application.controller.settlement.PayPalPayoutOperatorController;
import com.atlas.application.controller.settlement.SellerPayoutProfileController;
import com.atlas.application.security.PayoutRecipientCipher;
import com.atlas.application.service.payout.PayoutDispatchApprovalCommitService;
import com.atlas.application.service.payout.PayoutDispatchApprovalService;
import com.atlas.application.service.payout.PayoutDispatchScheduler;
import com.atlas.payment.provider.exchange.ExchangeRateProvider;
import com.atlas.payment.provider.paypal.payouts.PayPalPayoutsRestClient;
import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.PayoutOperatorActionType;
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.service.PayoutDispatchAgePolicyService;
import com.atlas.settlement.service.PayoutDispatchStore;
import com.atlas.settlement.service.PayoutOperatorActionStore;
import com.atlas.settlement.service.impl.PayoutFxServiceImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;

class PayoutHoldsTest {
    private final AccountService accounts = mock(AccountService.class);
    private final OrderRefundService refunds = mock(OrderRefundService.class);
    private final SettlementPayoutService payouts = mock(SettlementPayoutService.class);
    private final PayoutHolds holds = new PayoutHolds(accounts, refunds, payouts);
    private final UUID sellerId = UUID.randomUUID();

    @Test
    void holdsWhileSellerAccountIsDisabledWithoutReadingRefunds() {
        when(accounts.isSellerAccountDisabled(sellerId)).thenReturn(true);

        assertThat(holds.holdReason(sellerId)).contains(PayoutHolds.SELLER_ACCOUNT_DISABLED);
        verify(refunds, never()).disputeHoldWon(sellerId);
    }

    @Test
    void holdsOnlyWhenDisputeExceedsAvailableAndReserve() {
        when(accounts.isSellerAccountDisabled(sellerId)).thenReturn(false);
        when(refunds.disputeHoldWon(sellerId)).thenReturn(7_000L);
        when(payouts.summary(sellerId)).thenReturn(new PayoutResponse.Summary(0, 4_000, 2_000, 0, 0, 0, 0));

        assertThat(holds.holdReason(sellerId)).contains(PayoutHolds.OPEN_DISPUTE);
    }

    @Test
    void releasesWhenReserveAndAvailableCoverDispute() {
        when(accounts.isSellerAccountDisabled(sellerId)).thenReturn(false);
        when(refunds.disputeHoldWon(sellerId)).thenReturn(6_000L);
        when(payouts.summary(sellerId)).thenReturn(new PayoutResponse.Summary(0, 4_000, 2_000, 0, 0, 0, 0));

        assertThat(holds.holdReason(sellerId)).isEmpty();
    }

    @Nested
    static class PayoutsDisabledByDefaultTest {


        private static final Class<?>[] PAYOUT_BEANS = {PayPalPayoutsRestClient.class, PayoutDispatchScheduler.class, PayoutDispatchApprovalService.class, PayoutDispatchApprovalCommitService.class, PayoutRecipientCipher.class, SellerPayoutProfileController.class, PayPalPayoutOperatorController.class};

        @Test
        void noPayoutBeanIsRegisteredWhenTheFlagsAreOff() {
            new ApplicationContextRunner().withUserConfiguration(PAYOUT_BEANS).run(context -> {
                assertThat(context).hasNotFailed();
                for (Class<?> type : PAYOUT_BEANS) {
                    assertThat(context).as(type.getSimpleName()).doesNotHaveBean(type);
                }
            });
        }

        /** 대조: 플래그를 켜면 같은 클래스들이 활성화되어 협력 객체가 없는 이 컨텍스트는 기동에 실패한다. */
        @Test
        void enablingTheFlagActivatesTheBeansSoTheConditionIsActuallyWorking() {
            new ApplicationContextRunner().withUserConfiguration(PAYOUT_BEANS)
                    .withPropertyValues("atlas.payment.paypal.payouts.enabled=true")
                    .run(context -> assertThat(context).hasFailed());
        }

    }

}
