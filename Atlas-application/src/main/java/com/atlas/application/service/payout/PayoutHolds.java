package com.atlas.application.service.payout;

import com.atlas.account.service.AccountService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.service.PayoutHoldCheck;
import com.atlas.settlement.service.SettlementPayoutService;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 지급 전에 확인하는 계정 정지와 진행 중 분쟁 보류를 한 곳에서 판정한다. */
@Component
public class PayoutHolds implements PayoutHoldCheck {
    static final String OPEN_DISPUTE = "OPEN_DISPUTE";
    static final String SELLER_ACCOUNT_DISABLED = "SELLER_ACCOUNT_DISABLED";

    private final AccountService accounts;
    private final OrderRefundService refunds;
    private final SettlementPayoutService payouts;

    public PayoutHolds(AccountService accounts, OrderRefundService refunds, SettlementPayoutService payouts) {
        this.accounts = accounts;
        this.refunds = refunds;
        this.payouts = payouts;
    }

    @Override
    public Optional<String> holdReason(UUID sellerId) {
        if (accounts.isSellerAccountDisabled(sellerId)) return Optional.of(SELLER_ACCOUNT_DISABLED);
        long disputedWon = refunds.disputeHoldWon(sellerId);
        if (disputedWon <= 0) return Optional.empty();
        PayoutResponse.Summary summary = payouts.summary(sellerId);
        long coverWon = Math.addExact(summary.availablePayoutAmountWon(), Math.max(0, summary.reserveAmountWon()));
        return coverWon < disputedWon ? Optional.of(OPEN_DISPUTE) : Optional.empty();
    }
}
