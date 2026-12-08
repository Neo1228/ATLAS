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
}
