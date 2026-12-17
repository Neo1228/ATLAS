package com.atlas.payment.repository;

import com.atlas.payment.persistence.entity.PaymentRefundOperation;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.persistence.projection.RefundedTotals;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentRefundRepository {
    private static final RowMapper<PaymentRefundOperation> ROW_MAPPER = (resultSet, rowNumber) ->
            new PaymentRefundOperation(
                    resultSet.getObject("refund_operation_id", UUID.class),
                    resultSet.getObject("attempt_id", UUID.class),
                    resultSet.getString("capture_id"),
                    resultSet.getString("idempotency_key"),
                    resultSet.getLong("amount_won"),
                    resultSet.getString("currency"),
                    resultSet.getObject("provider_amount_minor", Long.class),
                    resultSet.getString("provider_currency"),
                    resultSet.getObject("provider_request_id", UUID.class),
                    resultSet.getString("provider_refund_id"),
                    resultSet.getString("provider_status"),
                    PaymentRefundState.valueOf(resultSet.getString("refund_state")),
                    resultSet.getTimestamp("created_at").toInstant(),
                    resultSet.getTimestamp("updated_at").toInstant(),
                    resultSet.getObject("provider_call_claim_token", UUID.class),
                    resultSet.getTimestamp("provider_call_claim_until") == null ? null
                            : resultSet.getTimestamp("provider_call_claim_until").toInstant());

    private final JdbcTemplate jdbc;
    private final boolean resultOutboxEnabled;

    public PaymentRefundRepository(JdbcTemplate jdbc,
            @Value("${atlas.payment.outbox.enabled:false}") boolean resultOutboxEnabled) {
        this.jdbc = jdbc;
        this.resultOutboxEnabled = resultOutboxEnabled;
    }

    public void lockAttempt(UUID attemptId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                (RowCallbackHandler) resultSet -> { }, attemptId.toString());
    }
    public PaymentRefundOperation reserve(UUID operationId, UUID attemptId, String captureId,
            String idempotencyKey, long amountWon, long providerAmountMinor, String providerCurrency,
            UUID providerRequestId, Instant now) {
        jdbc.update("""
                INSERT INTO payment_refund_operation
                    (refund_operation_id, attempt_id, capture_id, idempotency_key, amount_won, currency,
                     provider_amount_minor, provider_currency, provider_request_id, refund_state,
                     created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'KRW', ?, ?, ?, 'PENDING', ?, ?)
                ON CONFLICT (attempt_id, idempotency_key) DO NOTHING
                """, operationId, attemptId, captureId, idempotencyKey, amountWon,
                providerAmountMinor, providerCurrency, providerRequestId, Timestamp.from(now), Timestamp.from(now));
        return findByAttemptIdAndIdempotencyKeyForUpdate(attemptId, idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("Refund operation reservation was not persisted"));
    }

    public Optional<PaymentRefundOperation> findByAttemptIdAndIdempotencyKeyForUpdate(
            UUID attemptId, String idempotencyKey) {
        return queryOne("""
                SELECT * FROM payment_refund_operation
                WHERE attempt_id = ? AND idempotency_key = ?
                FOR UPDATE
                """, attemptId, idempotencyKey);
    }

    public Instant databaseNow() {
        Timestamp now = jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        if (now == null) throw new IllegalStateException("Database clock returned no value");
        return now.toInstant();
    }

    public void setProviderCallClaim(UUID refundOperationId, UUID claimToken, Instant claimUntil) {
        int updated = jdbc.update("""
                UPDATE payment_refund_operation
                SET provider_call_claim_token = ?, provider_call_claim_until = ?
                WHERE refund_operation_id = ?
                """, claimToken, Timestamp.from(claimUntil), refundOperationId);
        if (updated != 1) throw new IllegalStateException("Refund operation disappeared while claiming provider call");
    }

    public void clearProviderCallClaim(UUID refundOperationId, UUID claimToken) {
        jdbc.update("""
                UPDATE payment_refund_operation
                SET provider_call_claim_token = NULL, provider_call_claim_until = NULL
                WHERE refund_operation_id = ? AND provider_call_claim_token = ?
                """, refundOperationId, claimToken);
    }

    public Optional<PaymentRefundOperation> findByOperationIdForUpdate(UUID refundOperationId) {
        return queryOne("""
                SELECT * FROM payment_refund_operation
                WHERE refund_operation_id = ?
                FOR UPDATE
                """, refundOperationId);
    }

    public void updateResult(UUID refundOperationId, PaymentRefundState state, String providerRefundId,
            String providerStatus, Instant updatedAt) {
        // UPDATE 는 FOR NO KEY UPDATE 만 잡는다. 같은 트랜잭션이 뒤이어 FOR UPDATE 로 올리는 사이,
        // 다른 트랜잭션이 이 행을 가리키는 FK 갱신으로 FOR KEY SHARE 를 쥔 채 FOR UPDATE 로 올리면
        // 서로의 약한 락을 기다리는 교착(40P01)이 된다. 처음부터 FOR UPDATE 로 잡아 올림 자체를 없앤다.
        PaymentRefundOperation current = findByOperationIdForUpdate(refundOperationId)
                .orElseThrow(() -> new IllegalStateException("Refund operation disappeared during update"));
        if (current.state() == PaymentRefundState.COMPLETED || current.state() == PaymentRefundState.FAILED) {
            // 종결된 환불의 provider 증거를 늦은 웹훅·재전송으로 바꾸지 않는다.
            return;
        }
        int updated = jdbc.update("""
                UPDATE payment_refund_operation
                SET refund_state = ?,
                    provider_refund_id = COALESCE(?, provider_refund_id),
                    provider_status = COALESCE(?, provider_status),
                    updated_at = ?
                WHERE refund_operation_id = ? AND refund_state NOT IN ('COMPLETED', 'FAILED')
                """, state.name(), providerRefundId, providerStatus, Timestamp.from(updatedAt), refundOperationId);
        if (updated != 1) throw new IllegalStateException("Refund operation disappeared during update");
        if (resultOutboxEnabled && (state == PaymentRefundState.COMPLETED || state == PaymentRefundState.FAILED)) {
            String recordedProviderRefundId = providerRefundId != null ? providerRefundId : current.providerRefundId();
            jdbc.update("""
                    INSERT INTO payment_refund_result_outbox(
                        refund_operation_id, attempt_id, result_status, provider_refund_id, amount_won, currency,
                        aggregate_version, status, next_attempt_at, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 1, 'PENDING', ?, ?, ?)
                    ON CONFLICT (refund_operation_id) DO NOTHING
                    """, refundOperationId, current.attemptId(), state.name(), recordedProviderRefundId,
                    current.amountWon(), current.currency(), Timestamp.from(updatedAt), Timestamp.from(updatedAt),
                    Timestamp.from(updatedAt));
        }
    }

    /**
     * capture 남은 금액을 정하는 유일한 합. 우리 환불({@code PaymentRefunds})과 provider 발 환불·역전·판매자 패소 분쟁(ADR-0115)
     * ({@code ProviderAdjustmentRecorder})이 둘 다 이 값을 빼므로 한쪽이 다른 쪽을 모르고 capture를 넘겨 환불하지 않는다.
     * 두 표의 원화·센트는 방향이 다르게 환산된다(ADR-0113 "환불 합"): 우리 환불은 원화가 기준이고 센트는 누적 원화를
     * HALF_UP 한 값, provider 사건은 센트가 기준이고 원화는 capture 비율로 내린 값이다. 어느 쪽이든 각 행의 원화·센트는
     * 같은 사건의 두 표현이라 그대로 더한다. 역전을 되돌린 재입금(ADR-0116)은 capture 에 그 금액을 다시 남기므로 뺀다.
     */
    public RefundedTotals refundedTotalsForAttempt(UUID attemptId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(provider_amount_minor), 0) AS provider_amount_minor,
                       COALESCE(SUM(amount_won), 0) AS amount_won
                FROM (
                    SELECT provider_amount_minor, amount_won FROM payment_refund_operation
                    WHERE attempt_id = ? AND refund_state <> 'FAILED'
                    UNION ALL
                    SELECT CASE WHEN kind = 'CREDIT_BACK' THEN -provider_amount_minor ELSE provider_amount_minor END,
                           CASE WHEN kind = 'CREDIT_BACK' THEN -amount_won ELSE amount_won END
                    FROM payment_provider_adjustment
                    WHERE attempt_id = ? AND kind IN ('REFUND', 'REVERSAL', 'DISPUTE', 'CREDIT_BACK')
                      AND status IN ('POSTING', 'POSTED')
                ) refunded
                """, (resultSet, rowNumber) -> new RefundedTotals(
                        resultSet.getLong("provider_amount_minor"), resultSet.getLong("amount_won")),
                attemptId, attemptId);
    }

    public boolean hasUnpricedNonFailedRefunds(UUID attemptId) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM payment_refund_operation
                    WHERE attempt_id = ? AND refund_state <> 'FAILED' AND provider_amount_minor IS NULL
                )
                """, Boolean.class, attemptId);
        return Boolean.TRUE.equals(exists);
    }

    /**
     * 환불 웹훅 하나가 가리킬 수 있는 우리 환불 작업을 한 문장으로 잠근다(ADR-0116 2절): 그 refund id 를 가진 작업과,
     * 같은 capture 에서 아직 refund id 를 저장하지 못한 작업(FAILED 제외). 우리 환불은 작업을 commit 한 뒤 PayPal 을
     * 부르므로, 사건이 우리 환불이면 그 작업은 둘 중 하나로 반드시 보인다.
     *
     * <p>운영자 종료나 PayPal 응답 기록이 그 행을 쥐고 있으면 기다렸다가, 커밋된 새 행으로 조건을 다시 본다(READ COMMITTED 의
     * {@code FOR UPDATE} 재확인). 그래서 id 를 저장하는 쪽과 이 조회가 같은 행에서 줄을 서고, 두 번째로 다시 찾는 조회가
     * 필요 없다. 여러 행은 작업 id 순으로 잠근다.
     */
    public List<PaymentRefundOperation> lockRefundsMatchingEvent(String providerRefundId, String captureId) {
        return jdbc.query("""
                SELECT * FROM payment_refund_operation
                WHERE provider_refund_id = ?
                   OR (capture_id = ? AND provider_refund_id IS NULL AND refund_state <> 'FAILED')
                ORDER BY refund_operation_id
                FOR UPDATE
                """, ROW_MAPPER, providerRefundId, captureId);
    }

    /**
     * PayPal refund id 가 이미 우리 환불이나 PayPal 쪽 환불·역전({@code payment_provider_adjustment}, 같은 id 공간)으로
     * 기록됐는가. 기록된 id 를 다른 환불로 다시 확정하면 판매자 원장에서 같은 돈을 두 번 뺀다.
     */
    public boolean isProviderRefundIdRecorded(String providerRefundId) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM payment_refund_operation WHERE provider_refund_id = ?)
                    OR EXISTS (SELECT 1 FROM payment_provider_adjustment
                               WHERE provider_resource_id = ? AND kind IN ('REFUND', 'REVERSAL'))
                """, Boolean.class, providerRefundId, providerRefundId);
        return Boolean.TRUE.equals(exists);
    }

    /** Bounded read-only candidate scan; rows without a provider refund ID remain visible for manual recovery. */
    public List<PaymentRefundOperation> listPendingForProviderReconciliation(UUID afterOperationId, int limit) {
        if (limit < 1 || limit > 500) throw new IllegalArgumentException("limit must be between 1 and 500");
        return jdbc.query("""
                SELECT * FROM payment_refund_operation
                WHERE refund_state IN ('PENDING', 'UNKNOWN')
                  AND (?::uuid IS NULL OR refund_operation_id > ?)
                ORDER BY refund_operation_id
                LIMIT ?
                """, ROW_MAPPER, afterOperationId, afterOperationId, limit);
    }

    /**
     * 운영자가 결과 불명 환불을 닫은 사실을 {@code domain_audit_event}에 남긴다. 상태 변경과 같은 트랜잭션에서 부른다.
     * payload 에는 자유 텍스트를 넣지 않고 결과와 증거(PayPal refund id 또는 {@code NOT_FOUND})만 둔다(V9 규약).
     */
    public void recordOperatorResolution(PaymentRefundOperation operation, PaymentRefundState outcome,
            String evidence, String actor, Instant occurredAt) {
        jdbc.update("""
                INSERT INTO domain_audit_event(occurred_at, source_table, source_id, event_type, aggregate_type,
                                               aggregate_id, actor, payload)
                VALUES (?, 'payment_refund_operation', ?, 'PAYMENT_REFUND_RESOLVED_BY_OPERATOR',
                        'payment_refund_operation', ?, ?,
                        jsonb_build_object('refund_operation_id', ?::text, 'attempt_id', ?::text,
                                           'outcome', ?::text, 'evidence', ?::text, 'amount_won', ?::bigint))
                """, Timestamp.from(occurredAt), operation.refundOperationId().toString(),
                operation.refundOperationId().toString(), actor, operation.refundOperationId().toString(),
                operation.attemptId().toString(), outcome.name(), evidence, operation.amountWon());
    }

    /** 같은 결과와 증거로 운영자가 이미 닫은 작업인가. 같은 요청의 재전송을 같은 결과로 돌려주는 데 쓴다. */
    public boolean hasOperatorResolution(UUID refundOperationId, PaymentRefundState outcome, String evidence,
            String actor) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM domain_audit_event
                    WHERE aggregate_type = 'payment_refund_operation' AND aggregate_id = ?
                      AND event_type = 'PAYMENT_REFUND_RESOLVED_BY_OPERATOR'
                      AND payload->>'outcome' = ? AND payload->>'evidence' = ? AND actor = ?
                )
                """, Boolean.class, refundOperationId.toString(), outcome.name(), evidence, actor);
        return Boolean.TRUE.equals(exists);
    }
    private Optional<PaymentRefundOperation> queryOne(String sql, Object... parameters) {
        return jdbc.query(sql, ROW_MAPPER, parameters).stream().findFirst();
    }
}