package com.atlas.settlement.persistence.projection;

import com.atlas.settlement.model.RefundReservationState;
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.model.SettlementStatementEntryType;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class SettlementProjections {
    private SettlementProjections() {
    }

    /** 앞 마감이 남긴 경계(ADR-0104). {@code settled}면 그 경계 아래 항목을 쓸 수 있는 트랜잭션이 모두 끝났다. */
    public record BalanceCheckpointPending(UUID entryId, boolean settled) { }

    public record CaptureJournalRecord(UUID orderId, UUID attemptId, UUID sellerId, long grossAmountWon) {
    }

    public record CheckoutSettlementAllocation(UUID orderId, UUID sellerId, long amountWon) {
    }

    public record CheckoutSettlementRecord(UUID checkoutId, UUID attemptId, long totalAmountWon,
                                           List<CheckoutSettlementAllocation> allocations) {
    }

    /** 원장 불변식 점검 한 건의 결과. {@code violations}가 0이면 해당 불변식이 지켜진 것이다. */
    public record LedgerAuditFinding(String checkName, long violations) {
    }

    public record NegativePayableExposure(long sellerCount, long exposureAmountWon) { }

    /** 기간 안 (계정, 차대)별 금액 합과 항목 수. */
    public record PeriodTotalRecord(String accountCode, String entrySide, long amountWon, long entryCount) { }

    public record RefundJournalRecord(UUID orderId, UUID refundId, UUID sellerId, long amountWon) {
    }

    public record RefundReservation(UUID refundId, UUID orderId, UUID sellerId,
            long amountWon, RefundReservationState status, Instant createdAt, Instant updatedAt) { }

    public record RefundReservationMetrics(long reservationCount, long amountWon) { }

    public record SellerBalanceRecord(UUID sellerId, long payableWon, long reserveWon, long feeWon, long lastEventSeq,
            Instant lastRecordedAt) { }

    public record SellerStatementRow(UUID journalId, UUID orderId, UUID sourceId, SettlementStatementEntryType type,
            Instant recordedAt, long signedAmountWon) {
    }

    /**
     * 기간 흐름 요약.
     *
     * <p>{@code captured}/{@code refundReversal} 은 gross 기준 capture/refund 흐름이고,
     * {@code paidOut} 은 지급 확정으로 원장에서 빠져나간 금액이다. row 와 합계가 어긋나지 않도록
     * 다음 항등식이 성립한다({@code refundReversalAmountWon} 은 음수).
     *
     * <pre>
     * sum(row.signedAmountWon) = capturedAmountWon + refundReversalAmountWon - paidOutAmountWon
     * </pre>
     *
     * <p>수수료·보류는 gross 를 다시 더하지 않도록 별도 합계로 둔다. capture gross 는 이미
     * fee/reserve/seller 몫을 모두 포함하므로, fee·reserve 를 row 나 captured 에 더하면 이중 계산이다.
     *
     * @param capturedAmountWon capture 및 checkout allocation gross 합(지급 분개 제외)
     * @param refundReversalAmountWon refund 분개 합(음수)
     * @param netLedgerChangeWon captured + refundReversal. capture 기간 흐름이며 지급은 포함하지 않는다.
     * @param feeAmountWon 기간 중 PLATFORM_FEE 로 잡힌 수수료(대변 − 차변)
     * @param reserveAmountWon 기간 중 SELLER_RESERVE 순증(대변 − 차변). refund 로 차감되면 줄어든다.
     * @param paidOutAmountWon 기간 중 지급 확정 분개 gross 합(양수 크기). 원장 잔액을 줄인다.
     */
    public record SellerStatementTotals(
            BigInteger capturedAmountWon,
            BigInteger refundReversalAmountWon,
            BigInteger netLedgerChangeWon,
            BigInteger feeAmountWon,
            BigInteger reserveAmountWon,
            BigInteger paidOutAmountWon) {
    }

    /**
     * 원장 항목 삽입 이벤트 한 건(ADR-0167). 순서 키는 ({@code txId}, {@code eventSeq}), 항목의 사실(계정, 금액)은 원장에서
     * join 한 값이다.
     */
    public record SettlementEntryEvent(long eventSeq, long txId, UUID ledgerEntryId, UUID sellerId, UUID journalId,
            String accountCode, String entrySide, long amountWon, Instant recordedAt, Instant occurredAt) { }

    /**
     * relay cursor 와 대사 구간의 끝. {@code checksumDue}는 마지막 대사 구간 발행 뒤 설정한 간격이 지났는지(DB 시계 기준)다.
     */
    public record SettlementEntryEventCursor(long txId, long eventSeq, long checksumTxId, long checksumEventSeq,
            boolean checksumDue) {
        public static final SettlementEntryEventCursor START =
                new SettlementEntryEventCursor(0L, 0L, 0L, 0L, false);
    }

    /** 지급 실행 row. repository 는 이 projection 만 알고, API DTO 변환은 service 가 한다. */
    public record SettlementPayoutRow(
            UUID payoutId,
            UUID sellerId,
            Instant periodStart,
            Instant periodEnd,
            long amountWon,
            long settledAmountWon,
            SettlementPayoutState state,
            Instant requestedAt,
            Instant sentAt,
            Instant confirmedAt,
            Instant cancelledAt) {
    }
}
