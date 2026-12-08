package com.atlas.settlement.repository;

import com.atlas.settlement.model.PayoutDispatchMetrics;
import com.atlas.settlement.model.PayoutDispatchPlan;
import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutDispatchState;
import com.atlas.settlement.service.PayoutDispatchStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcPayoutDispatchRepository implements PayoutDispatchStore {
    private final JdbcTemplate jdbc;

    public JdbcPayoutDispatchRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional(readOnly = true)
    @Override
    public Optional<PayoutDispatchRecord> find(UUID payoutId) {
        return jdbc.query("SELECT * FROM settlement_payout_dispatch_outbox WHERE payout_id = ?",
                (rs, row) -> map(rs), payoutId).stream().findFirst();
    }

    /** Idempotently enqueue approval-time facts; conflicting financial facts are never overwritten. */
    @Transactional
    @Override
    public PayoutDispatchRecord enqueue(PayoutDispatchPlan p) {
        Objects.requireNonNull(p);
        jdbc.update("""
                INSERT INTO settlement_payout_dispatch_outbox (
                  payout_id, profile_version, recipient_email_ciphertext, recipient_country_code,
                  payout_currency, requested_amount_won, provider_amount_minor, fx_rate_won_per_usd,
                  fx_source, fx_as_of_date, provider_debit_book_value_won, payout_fx_rounding_expense_won,
                  sender_batch_id, sender_item_id, paypal_request_id, request_payload_sha256,
                  status, available_at, first_enqueued_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'USD', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', now(), now(), now(), now())
                ON CONFLICT (payout_id) DO NOTHING
                """, p.payoutId(), p.profileVersion(), p.recipientEmailCiphertext(), p.recipientCountryCode(),
                p.requestedAmountWon(), p.providerAmountMinor(), p.fxRateWonPerUsd(), p.fxSource(), p.fxAsOfDate(),
                p.providerDebitBookValueWon(), p.payoutFxRoundingExpenseWon(), p.senderBatchId(), p.senderItemId(),
                p.paypalRequestId(), p.requestPayloadSha256());
        return find(p.payoutId()).orElseThrow(
                () -> new IllegalStateException("Payout dispatch disappeared after enqueue"));
    }

    /** Lease due work atomically across instances. Expired leases are reclaimed with a fresh token. */
    @Transactional
    @Override
    public List<PayoutDispatchRecord> claim(int limit, Duration leaseDuration) {
        if (limit <= 0 || leaseDuration.isNegative() || leaseDuration.isZero()) return List.of();
        return jdbc.query("""
                WITH candidates AS (
                  SELECT o.payout_id FROM settlement_payout_dispatch_outbox o
                  WHERE ((o.status IN ('PENDING','WAITING_PROVIDER') AND o.available_at <= now())
                     OR (o.status='LEASED' AND o.lease_until <= now()))
                  ORDER BY o.available_at, o.first_enqueued_at, o.payout_id
                  LIMIT ?
                  FOR UPDATE OF o SKIP LOCKED
                )
                UPDATE settlement_payout_dispatch_outbox o
                SET status='LEASED', lease_token=gen_random_uuid(), lease_until=now() + (? * interval '1 millisecond'),
                    attempt_count=o.attempt_count+1, last_attempt_at=now(), updated_at=now()
                FROM candidates c WHERE o.payout_id=c.payout_id
                RETURNING o.*
                """, (rs, row) -> map(rs), limit, leaseDuration.toMillis());
    }

    @Transactional
    @Override
    public boolean reschedule(PayoutDispatchRecord r, Duration delay, String safeCode, PayoutDispatchState resultingStatus) {
        if (resultingStatus != PayoutDispatchState.PENDING && resultingStatus != PayoutDispatchState.WAITING_PROVIDER
                && resultingStatus != PayoutDispatchState.NEEDS_REVIEW) {
            throw new IllegalArgumentException("Invalid dispatch retry status");
        }
        return jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox SET status=?, available_at=now() + (? * interval '1 millisecond'),
                  last_error_code=?, lease_token=NULL, lease_until=NULL, updated_at=now()
                WHERE payout_id=? AND status='LEASED' AND lease_token=?
                """, resultingStatus.name(), Math.max(0, delay.toMillis()), safeCode, r.payoutId(), r.leaseToken()) == 1;
    }

    @Transactional
    @Override
    public boolean deferHeld(PayoutDispatchRecord r, Duration delay, String holdCode) {
        // claim이 올린 attempt_count를 같은 문장에서 되돌린다. 보류 확인은 PayPal을 부르지 않으므로 시도가 아니다.
        return jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox SET status='PENDING',
                  available_at=now() + (? * interval '1 millisecond'), last_error_code=?,
                  attempt_count=GREATEST(attempt_count - 1, 0), lease_token=NULL, lease_until=NULL, updated_at=now()
                WHERE payout_id=? AND status='LEASED' AND lease_token=? AND provider_batch_id IS NULL
                """, Math.max(0, delay.toMillis()), holdCode, r.payoutId(), r.leaseToken()) == 1;
    }

    @Transactional
    @Override
    public boolean transition(PayoutDispatchRecord r, PayoutDispatchState status, String safeCode) {
        if (status == PayoutDispatchState.LEASED) {
            throw new IllegalArgumentException("Invalid dispatch status");
        }
        return jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox SET status=?, last_error_code=?, lease_token=NULL,
                  lease_until=NULL, updated_at=now() WHERE payout_id=? AND status='LEASED' AND lease_token=?
                """, status.name(), safeCode, r.payoutId(), r.leaseToken()) == 1;
    }

    @Transactional
    @Override
    public boolean cancelPending(UUID payoutId) {
        return jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox
                SET status = 'CANCELLED', last_error_code = 'OPERATOR_CANCELLED', updated_at = now()
                WHERE payout_id = ? AND status = 'PENDING'
                """, payoutId) == 1;
    }

    /** 임대 조건을 걸지 않는다. 임대를 잃은 worker도 PayPal에 보내기 전에 이 값을 커밋해야 하기 때문이다. */
    @Transactional
    @Override
    public void recordProviderHandoff(UUID payoutId) {
        jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox
                SET provider_handoff_at = COALESCE(provider_handoff_at, now()), updated_at = now()
                WHERE payout_id = ?
                """, payoutId);
    }

    @Transactional
    @Override
    public boolean requeueNeedsReview(UUID payoutId) {
        // first_enqueued_at은 승인 시각이자 환율 스냅샷의 나이 기준이라 다시 쓰지 않는다(ADR-0030, ADR-0118 결정 7).
        return jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox
                SET status = CASE WHEN provider_batch_id IS NULL THEN 'PENDING' ELSE 'WAITING_PROVIDER' END,
                    attempt_count = 0, available_at = now(), last_error_code = 'OPERATOR_REQUEUED',
                    updated_at = now()
                WHERE payout_id = ? AND status = 'NEEDS_REVIEW'
                """, payoutId) == 1;
    }

    @Transactional
    @Override
    public boolean resolveNeedsReview(UUID payoutId, PayoutDispatchState result, String batchId, String itemId,
            Long feeMinor, Long feeWon, String safeCode) {
        if (result != PayoutDispatchState.COMPLETED && result != PayoutDispatchState.FAILED) {
            throw new IllegalArgumentException("Invalid manual payout resolution");
        }
        String itemStatus = result == PayoutDispatchState.COMPLETED ? "SUCCESS" : "FAILED";
        String feeCurrency = feeMinor == null ? null : "USD";
        return jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox
                SET status = ?, provider_batch_id = COALESCE(?, provider_batch_id),
                    provider_batch_status = 'MANUAL_RECONCILIATION',
                    provider_item_id = COALESCE(?, provider_item_id),
                    provider_item_status = ?, provider_fee_minor = ?, provider_fee_currency = ?,
                    provider_fee_won = ?, last_error_code = ?, updated_at = now()
                WHERE payout_id = ? AND status = 'NEEDS_REVIEW'
                """, result.name(), batchId, itemId, itemStatus, feeMinor, feeCurrency, feeWon,
                safeCode, payoutId) == 1;
    }

    @Transactional
    @Override
    public boolean recordProviderEvidence(PayoutDispatchRecord r, String batchId, String batchStatus,
                                          String itemId, String itemStatus, Long feeMinor,
                                          String feeCurrency, Long feeWon) {
        return jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox SET provider_batch_id=COALESCE(?, provider_batch_id),
                  provider_batch_status=?, provider_item_id=?, provider_item_status=?, provider_fee_minor=?,
                  provider_fee_currency=?, provider_fee_won=?, updated_at=now()
                WHERE payout_id=? AND status='LEASED' AND lease_token=?
                """, batchId, batchStatus, itemId, itemStatus, feeMinor, feeCurrency, feeWon,
                r.payoutId(), r.leaseToken()) == 1;
    }

    @Override
    public PayoutDispatchMetrics metricsSnapshot() {
        return jdbc.queryForObject("""
                SELECT count(*) FILTER (WHERE status IN ('PENDING','WAITING_PROVIDER')) backlog,
                  count(*) FILTER (WHERE status='LEASED') leased,
                  count(*) FILTER (WHERE status='NEEDS_REVIEW') needs_review,
                  count(*) FILTER (WHERE status='COMPLETED') completed,
                  count(*) FILTER (WHERE status='FAILED') failed,
                  COALESCE(EXTRACT(EPOCH FROM (
                    now() - MIN(first_enqueued_at) FILTER (
                      WHERE status IN ('PENDING','WAITING_PROVIDER','LEASED')))), 0) oldest_age_seconds
                FROM settlement_payout_dispatch_outbox
                """, (rs, n) -> new PayoutDispatchMetrics(rs.getLong("backlog"), rs.getLong("leased"),
                rs.getLong("needs_review"), rs.getLong("completed"), rs.getLong("failed"),
                rs.getDouble("oldest_age_seconds")));
    }

    @Override
    public List<PayoutDispatchRecord> findNeedsReview(int limit, int offset) {
        return jdbc.query("""
                SELECT * FROM settlement_payout_dispatch_outbox
                WHERE status = 'NEEDS_REVIEW'
                ORDER BY first_enqueued_at, payout_id
                LIMIT ? OFFSET ?
                """, (rs, row) -> map(rs), limit, offset);
    }

    private static PayoutDispatchRecord map(ResultSet rs) throws SQLException {
        return new PayoutDispatchRecord(rs.getObject("payout_id", UUID.class), rs.getInt("profile_version"),
                rs.getString("recipient_email_ciphertext"), rs.getString("recipient_country_code"),
                rs.getString("payout_currency"), rs.getLong("requested_amount_won"), rs.getLong("provider_amount_minor"),
                rs.getBigDecimal("fx_rate_won_per_usd"), rs.getString("fx_source"), rs.getDate("fx_as_of_date").toLocalDate(),
                rs.getLong("provider_debit_book_value_won"), rs.getLong("payout_fx_rounding_expense_won"),
                (Long) rs.getObject("provider_fee_minor"), rs.getString("provider_fee_currency"),
                (Long) rs.getObject("provider_fee_won"), rs.getString("sender_batch_id"), rs.getString("sender_item_id"),
                rs.getString("paypal_request_id"), rs.getString("request_payload_sha256"), rs.getString("provider_batch_id"),
                rs.getString("provider_item_id"), rs.getString("provider_batch_status"), rs.getString("provider_item_status"),
                PayoutDispatchState.valueOf(rs.getString("status")), rs.getTimestamp("available_at").toInstant(),
                rs.getTimestamp("first_enqueued_at").toInstant(), rs.getInt("attempt_count"),
                rs.getTimestamp("last_attempt_at") == null ? null : rs.getTimestamp("last_attempt_at").toInstant(),
                rs.getString("last_error_code"), rs.getObject("lease_token", UUID.class),
                rs.getTimestamp("lease_until") == null ? null : rs.getTimestamp("lease_until").toInstant(),
                rs.getTimestamp("provider_handoff_at") == null ? null
                        : rs.getTimestamp("provider_handoff_at").toInstant());
    }
}
