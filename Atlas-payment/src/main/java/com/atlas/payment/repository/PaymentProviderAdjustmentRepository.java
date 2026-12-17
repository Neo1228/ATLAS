package com.atlas.payment.repository;

import com.atlas.payment.model.ProviderAdjustmentKind;
import com.atlas.payment.model.ProviderAdjustmentStatus;
import com.atlas.payment.persistence.projection.ProviderAdjustment;
import com.atlas.payment.persistence.projection.ProviderAdjustmentLoss;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** PayPal 쪽에서 시작된 사건(payment_provider_adjustment, V16). */
@Repository
public class PaymentProviderAdjustmentRepository {
    private static final RowMapper<ProviderAdjustment> ROW_MAPPER = (resultSet, rowNumber) -> new ProviderAdjustment(
            resultSet.getObject("adjustment_id", UUID.class),
            ProviderAdjustmentKind.valueOf(resultSet.getString("kind")),
            resultSet.getString("provider_resource_id"),
            resultSet.getObject("attempt_id", UUID.class),
            resultSet.getObject("amount_won", Long.class),
            ProviderAdjustmentStatus.valueOf(resultSet.getString("status")),
            resultSet.getString("review_reason"),
            resultSet.getObject("credited_adjustment_id", UUID.class));

    private final JdbcTemplate jdbc;

    public PaymentProviderAdjustmentRepository(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    /** 환불·역전은 같은 PayPal refund id 공간을 쓰므로 종류와 무관하게 찾는다. */
    public Optional<ProviderAdjustment> findMoneyByResourceIdForUpdate(String providerResourceId) {
        return jdbc.query("""
                SELECT * FROM payment_provider_adjustment
                WHERE provider_resource_id = ? AND kind IN ('REFUND', 'REVERSAL')
                FOR UPDATE
                """, ROW_MAPPER, providerResourceId).stream().findFirst();
    }

    /**
     * 주문 또는 checkout 이 소유한 결제 시도의 완료된(POSTED) provider 분쟁·역전 차감을 시간순으로 읽는다.
     * 분쟁·역전은 payment_attempt 하나를 주인으로 가지므로, 주문 id 는 직접 소유 시도에서, checkout id 는 checkout 소유 시도에서 찾는다.
     */
    public List<ProviderAdjustmentLoss> findPostedLosses(UUID orderId, UUID checkoutId) {
        if ((orderId == null) == (checkoutId == null)) {
            throw new IllegalArgumentException("Exactly one payment owner is required");
        }
        String ownerColumn = orderId != null ? "attempt.order_id" : "attempt.checkout_id";
        UUID ownerId = orderId != null ? orderId : checkoutId;
        return jdbc.query("""
                SELECT adjustment.adjustment_id, adjustment.kind, attempt.order_id, attempt.checkout_id,
                       adjustment.amount_won, adjustment.updated_at
                FROM payment_provider_adjustment adjustment
                JOIN payment_attempt attempt ON attempt.attempt_id = adjustment.attempt_id
                WHERE adjustment.status = 'POSTED' AND adjustment.kind IN ('DISPUTE', 'REVERSAL')
                  AND %s = ?
                ORDER BY adjustment.updated_at, adjustment.adjustment_id
                """.formatted(ownerColumn), (resultSet, rowNumber) -> new ProviderAdjustmentLoss(
                        resultSet.getObject("adjustment_id", UUID.class),
                        ProviderAdjustmentKind.valueOf(resultSet.getString("kind")),
                        resultSet.getObject("order_id", UUID.class),
                        resultSet.getObject("checkout_id", UUID.class),
                        resultSet.getLong("amount_won"),
                        resultSet.getTimestamp("updated_at").toInstant()), ownerId);
    }

    /** 주문·정산 반영이 아직 끝나지 않은 provider 조정 id를 오래된 순으로 조회한다. */
    public List<UUID> findPostingIds(int limit) {
        return jdbc.query("""
                SELECT adjustment_id FROM payment_provider_adjustment
                WHERE status = 'POSTING'
                ORDER BY updated_at, adjustment_id
                LIMIT ?
                """, (resultSet, rowNumber) -> resultSet.getObject("adjustment_id", UUID.class), limit);
    }

    public Optional<ProviderAdjustment> findById(UUID adjustmentId) {
        return jdbc.query("SELECT * FROM payment_provider_adjustment WHERE adjustment_id = ?",
                ROW_MAPPER, adjustmentId).stream().findFirst();
    }

    public Optional<ProviderAdjustment> findByIdForUpdate(UUID adjustmentId) {
        return jdbc.query("SELECT * FROM payment_provider_adjustment WHERE adjustment_id = ? FOR UPDATE",
                ROW_MAPPER, adjustmentId).stream().findFirst();
    }

    /** 운영자가 낸 PayPal 거래 id 로 이미 기록한 재입금. 같은 id 의 재요청을 같은 결과로 돌려주는 데 쓴다. */
    public Optional<ProviderAdjustment> findCreditBackForUpdate(String providerTransactionId) {
        return jdbc.query("""
                SELECT * FROM payment_provider_adjustment
                WHERE kind = 'CREDIT_BACK' AND provider_resource_id = ?
                FOR UPDATE
                """, ROW_MAPPER, providerTransactionId).stream().findFirst();
    }

    /** 이 역전을 되돌린 재입금(역전 하나에 하나, 유일 인덱스 payment_provider_adjustment_credit_back_once). */
    public Optional<ProviderAdjustment> findCreditBackOf(UUID reversalAdjustmentId) {
        return jdbc.query("SELECT * FROM payment_provider_adjustment WHERE credited_adjustment_id = ?",
                ROW_MAPPER, reversalAdjustmentId).stream().findFirst();
    }

    /**
     * 역전 한 건을 되돌리는 재입금을 기록한다. 결제 시도·capture·금액은 역전 행에서 그대로 옮겨 판매자에게 다시 넣는
     * 금액이 뺀 금액과 같게 한다. 같은 거래 id 나 같은 역전의 재입금이 이미 있으면 기록하지 않고 false.
     */
    public boolean insertCreditBack(UUID adjustmentId, UUID reversalAdjustmentId, String providerTransactionId,
            String eventId, Instant now) {
        return jdbc.update("""
                INSERT INTO payment_provider_adjustment (
                    adjustment_id, kind, provider_resource_id, attempt_id, capture_id,
                    provider_amount_minor, provider_currency, amount_won, provider_status,
                    status, credited_adjustment_id, first_event_id, last_event_id, created_at, updated_at)
                SELECT ?, 'CREDIT_BACK', ?, reversal.attempt_id, reversal.capture_id,
                       reversal.provider_amount_minor, reversal.provider_currency, reversal.amount_won,
                       'OPERATOR_CONFIRMED', 'POSTING', reversal.adjustment_id, ?, ?, ?, ?
                FROM payment_provider_adjustment reversal
                WHERE reversal.adjustment_id = ? AND reversal.kind = 'REVERSAL' AND reversal.status = 'POSTED'
                ON CONFLICT DO NOTHING
                """, adjustmentId, providerTransactionId, eventId, eventId, Timestamp.from(now), Timestamp.from(now),
                reversalAdjustmentId) == 1;
    }

    /** 환불·역전 한 건을 기록한다. 같은 refund id 가 이미 있으면 기록하지 않고 false. */
    public boolean insertMoney(UUID adjustmentId, ProviderAdjustmentKind kind, String providerResourceId,
            UUID attemptId, String captureId, Long providerAmountMinor, String providerCurrency, Long amountWon,
            String providerStatus, ProviderAdjustmentStatus status, String reviewReason, String eventId, Instant now) {
        if (!kind.movesMoney()) throw new IllegalArgumentException("Only refund or reversal moves money");
        return jdbc.update("""
                INSERT INTO payment_provider_adjustment (
                    adjustment_id, kind, provider_resource_id, attempt_id, capture_id,
                    provider_amount_minor, provider_currency, amount_won, provider_status,
                    status, review_reason, first_event_id, last_event_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """, adjustmentId, kind.name(), providerResourceId, attemptId, captureId, providerAmountMinor,
                providerCurrency, amountWon, providerStatus, status.name(), reviewReason, eventId, eventId,
                Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    /** 돈을 움직이지 않는 사건(거절·분쟁)을 검토 대기로 둔다. 같은 자원의 후속 사건은 마지막 상태만 갱신한다. */
    public void upsertReview(ProviderAdjustmentKind kind, String providerResourceId, UUID attemptId,
            String captureId, Long providerAmountMinor, String providerCurrency, String providerStatus,
            String reviewReason, String eventId, Instant now) {
        if (kind.movesMoney()) throw new IllegalArgumentException("Refund or reversal must use insertMoney");
        jdbc.update("""
                INSERT INTO payment_provider_adjustment (
                    adjustment_id, kind, provider_resource_id, attempt_id, capture_id,
                    provider_amount_minor, provider_currency, provider_status,
                    status, review_reason, first_event_id, last_event_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'REVIEW', ?, ?, ?, ?, ?)
                ON CONFLICT (kind, provider_resource_id) DO UPDATE
                SET provider_status = EXCLUDED.provider_status,
                    last_event_id = EXCLUDED.last_event_id,
                    updated_at = EXCLUDED.updated_at
                """, UUID.randomUUID(), kind.name(), providerResourceId, attemptId, captureId, providerAmountMinor,
                providerCurrency, providerStatus, reviewReason, eventId, eventId,
                Timestamp.from(now), Timestamp.from(now));
    }

    public Optional<ProviderAdjustment> findDisputeForUpdate(String disputeId) {
        return jdbc.query("""
                SELECT * FROM payment_provider_adjustment
                WHERE kind = 'DISPUTE' AND provider_resource_id = ?
                FOR UPDATE
                """, ROW_MAPPER, disputeId).stream().findFirst();
    }

    /** 분쟁의 첫 사건을 기록한다. 같은 분쟁이 이미 있으면 기록하지 않고 false. */
    public boolean insertDispute(UUID adjustmentId, String disputeId, UUID attemptId, String captureId,
            Long providerAmountMinor, String providerCurrency, Long amountWon, String providerStatus,
            ProviderAdjustmentStatus status, String reviewReason, String eventId, Instant now) {
        return jdbc.update("""
                INSERT INTO payment_provider_adjustment (
                    adjustment_id, kind, provider_resource_id, attempt_id, capture_id,
                    provider_amount_minor, provider_currency, amount_won, provider_status,
                    status, review_reason, first_event_id, last_event_id, created_at, updated_at)
                VALUES (?, 'DISPUTE', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (kind, provider_resource_id) DO NOTHING
                """, adjustmentId, disputeId, attemptId, captureId, providerAmountMinor, providerCurrency, amountWon,
                providerStatus, status.name(), reviewReason, eventId, eventId,
                Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    /**
     * 진행 중({@code HOLD})인 분쟁만 다음 상태로 옮긴다. 끝난 분쟁(차감·종료·검토)은 늦게 온 사건이 되살리지 못한다.
     * 바뀌었으면 true.
     */
    public boolean updateHeldDispute(UUID adjustmentId, Long providerAmountMinor, String providerCurrency,
            Long amountWon, String providerStatus, ProviderAdjustmentStatus status, String reviewReason,
            String eventId, Instant now) {
        return jdbc.update("""
                UPDATE payment_provider_adjustment
                SET provider_amount_minor = ?, provider_currency = ?, amount_won = ?, provider_status = ?,
                status = ?, review_reason = ?, last_event_id = COALESCE(?, last_event_id), updated_at = ?
                WHERE adjustment_id = ? AND status = 'HOLD'
                """, providerAmountMinor, providerCurrency, amountWon, providerStatus, status.name(), reviewReason,
                eventId, Timestamp.from(now), adjustmentId) == 1;
    }

    /** 끝난 분쟁에 늦게 온 사건은 마지막 provider 상태만 남긴다. */
    public void touchDispute(UUID adjustmentId, String providerStatus, String eventId, Instant now) {
        jdbc.update("""
                UPDATE payment_provider_adjustment SET provider_status = ?,
                    last_event_id = COALESCE(?, last_event_id), updated_at = ?
                WHERE adjustment_id = ?
                """, providerStatus, eventId, Timestamp.from(now), adjustmentId);
    }

    /**
     * PayPal 이 시작한 capture 역전 중 원장에 넣은(넣는 중인) 금액에서 되돌린(재입금한) 금액을 뺀 합. 분쟁 차감이 같은 돈을
     * 두 번 빼지 않게 하고, 판매자 승소로 끝난 분쟁에 아직 돌려받지 않은 역전이 있는지 본다(ADR-0116).
     */
    public long reversedMinorForAttempt(UUID attemptId) {
        Long minor = jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE WHEN kind = 'CREDIT_BACK' THEN -provider_amount_minor
                                         ELSE provider_amount_minor END), 0)
                FROM payment_provider_adjustment
                WHERE attempt_id = ? AND kind IN ('REVERSAL', 'CREDIT_BACK') AND status IN ('POSTING', 'POSTED')
                """, Long.class, attemptId);
        return minor == null ? 0 : minor;
    }

    /**
     * 차감 없이 끝난({@code CLOSED}) 분쟁을 재입금 확인 검토로 보낸다. 역전으로 판매자 몫이 이미 빠져 분쟁 생성 때 보류할
     * 몫이 없던 차지백은 {@code CLOSED}로 시작하므로, 판매자 승소 결과가 그 행을 움직여야 한다(ADR-0116).
     */
    public boolean reviewClosedDispute(UUID adjustmentId, String reviewReason, String providerStatus, String eventId,
            Instant now) {
        return jdbc.update("""
                UPDATE payment_provider_adjustment
                SET status = 'REVIEW', review_reason = ?, provider_status = ?,
                    last_event_id = COALESCE(?, last_event_id), updated_at = ?
                WHERE adjustment_id = ? AND kind = 'DISPUTE' AND status = 'CLOSED'
                """, reviewReason, providerStatus, eventId, Timestamp.from(now), adjustmentId) == 1;
    }

    /** 재입금으로 돌려받지 않은 역전이 남지 않으면, 그 결제 시도의 재입금 확인 검토를 닫는다. */
    public int closeCreditBackReviews(UUID attemptId, String reviewReason, Instant now) {
        return jdbc.update("""
                UPDATE payment_provider_adjustment SET status = 'CLOSED', review_reason = NULL, updated_at = ?
                WHERE attempt_id = ? AND kind = 'DISPUTE' AND status = 'REVIEW' AND review_reason = ?
                """, Timestamp.from(now), attemptId, reviewReason);
    }

    /** 운영자 재입금 감사 행(V9 규약: 자유 텍스트 없이 id·금액·증거만). */
    public void recordCreditBackAudit(UUID creditBackId, UUID reversalAdjustmentId, UUID attemptId,
            String providerTransactionId, String actor, Instant occurredAt) {
        jdbc.update("""
                INSERT INTO domain_audit_event(occurred_at, source_table, source_id, event_type, aggregate_type,
                                               aggregate_id, actor, payload)
                SELECT ?, 'payment_provider_adjustment', ?, 'PAYMENT_REVERSAL_CREDITED_BACK_BY_OPERATOR',
                       'payment_provider_adjustment', ?, ?,
                       jsonb_build_object('credit_back_adjustment_id', ?::text, 'reversal_adjustment_id', ?::text,
                                          'attempt_id', ?::text, 'evidence', ?::text, 'amount_won', amount_won)
                FROM payment_provider_adjustment WHERE adjustment_id = ?
                """, Timestamp.from(occurredAt), creditBackId.toString(), reversalAdjustmentId.toString(), actor,
                creditBackId.toString(), reversalAdjustmentId.toString(), attemptId.toString(), providerTransactionId,
                creditBackId);
    }

    /** 같은 재입금 거래를 기록한 감사 행의 운영자가 맞는가. 같은 거래 id 재요청의 actor 불일치를 막는다. */
    public boolean isCreditBackActor(UUID creditBackId, String actor) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM domain_audit_event
                    WHERE event_type = 'PAYMENT_REVERSAL_CREDITED_BACK_BY_OPERATOR'
                      AND source_id = ? AND actor = ?
                )
                """, Boolean.class, creditBackId.toString(), actor));
    }

    /** 이 결제 시도에 판매자 패소로 차감한 분쟁이 있는가. */
    public boolean hasDebitedDispute(UUID attemptId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM payment_provider_adjustment
                    WHERE attempt_id = ? AND kind = 'DISPUTE' AND status IN ('POSTING', 'POSTED'))
                """, Boolean.class, attemptId));
    }

    /** 진행 중인 분쟁과 그 결제 시도의 주인(order 또는 checkout). 부분 인덱스 {@code payment_provider_adjustment_dispute_hold}. */
    public List<ProviderAdjustment.DisputeHold> heldDisputes() {
        return jdbc.query("""
                SELECT adjustment.adjustment_id, attempt.order_id, attempt.checkout_id, adjustment.amount_won
                FROM payment_provider_adjustment adjustment
                JOIN payment_attempt attempt ON attempt.attempt_id = adjustment.attempt_id
                WHERE adjustment.status = 'HOLD'
                ORDER BY adjustment.adjustment_id
                """, (resultSet, rowNumber) -> new ProviderAdjustment.DisputeHold(
                        resultSet.getObject("adjustment_id", UUID.class),
                        resultSet.getObject("order_id", UUID.class),
                        resultSet.getObject("checkout_id", UUID.class),
                        resultSet.getLong("amount_won")));
    }

    public boolean markPosted(UUID adjustmentId, Instant now) {
        return jdbc.update("""
                UPDATE payment_provider_adjustment SET status = 'POSTED', updated_at = ?
                WHERE adjustment_id = ? AND status = 'POSTING'
                """, Timestamp.from(now), adjustmentId) == 1;
    }

    public boolean markReview(UUID adjustmentId, String reviewReason, Instant now) {
        return jdbc.update("""
                UPDATE payment_provider_adjustment SET status = 'REVIEW', review_reason = ?, updated_at = ?
                WHERE adjustment_id = ? AND status = 'POSTING'
                """, reviewReason, Timestamp.from(now), adjustmentId) == 1;
    }

    /** pull 스냅샷 식별자를 PayPal webhook 이벤트 ID와 분리해 저장한다. */
    public boolean insertPullObservation(String resourceType, String resourceId, String factsHash, Instant observedAt) {
        return jdbc.update("""
                INSERT INTO payment_provider_pull_observation
                    (resource_type, provider_resource_id, facts_hash, observed_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (resource_type, provider_resource_id, facts_hash) DO NOTHING
                """, resourceType, resourceId, factsHash, Timestamp.from(observedAt)) == 1;
    }
}
