package com.atlas.payment.repository;

import com.atlas.payment.persistence.projection.RefundResultDeliveryRow;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 원장 드리프트 대사에 쓰는 payment 소유 row 존재 여부 조회. */
@Repository
public class PaymentReconciliationRepository {
    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcTemplate template;

    public PaymentReconciliationRepository(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
        this.template = jdbc;
    }

    public Set<UUID> existingRefundOperationIds(Collection<UUID> refundOperationIds) {
        if (refundOperationIds == null || refundOperationIds.isEmpty()) return Set.of();
        return new LinkedHashSet<>(jdbc.query("""
                SELECT refund_operation_id
                FROM payment_refund_operation
                WHERE refund_operation_id IN (:refundOperationIds)
                """, new MapSqlParameterSource("refundOperationIds", refundOperationIds),
                (resultSet, rowNumber) -> resultSet.getObject("refund_operation_id", UUID.class)));
    }

    public Set<UUID> capturedAttemptIdsWithOrder() {
        return new LinkedHashSet<>(jdbc.query("""
                SELECT attempt_id
                FROM payment_attempt
                WHERE state = 'CAPTURED' AND order_id IS NOT NULL
                """, (resultSet, rowNumber) -> resultSet.getObject("attempt_id", UUID.class)));
    }

    public List<RefundResultDeliveryRow> deliveredRefundResultOutboxRows() {
        return template.query("""
                SELECT refund_operation_id, amount_won, result_status
                FROM payment_refund_result_outbox
                WHERE status = 'DONE'
                ORDER BY refund_operation_id
                """, (resultSet, rowNumber) -> new RefundResultDeliveryRow(
                resultSet.getObject("refund_operation_id", UUID.class),
                resultSet.getLong("amount_won"),
                resultSet.getString("result_status")));
    }

    public List<UUID> staleRefundResultOutboxIds(Instant createdBefore) {
        return template.query("""
                SELECT refund_operation_id
                FROM payment_refund_result_outbox
                WHERE status IN ('PENDING', 'PUBLISHED') AND created_at < ?
                ORDER BY created_at, refund_operation_id
                LIMIT 1000
                """, (resultSet, rowNumber) -> resultSet.getObject("refund_operation_id", UUID.class),
                Timestamp.from(createdBefore));
    }

    public Set<UUID> existingAttemptIds(Collection<UUID> attemptIds) {
        if (attemptIds == null || attemptIds.isEmpty()) return Set.of();
        return new LinkedHashSet<>(jdbc.query("""
                SELECT attempt_id
                FROM payment_attempt
                WHERE attempt_id IN (:attemptIds)
                """, new MapSqlParameterSource("attemptIds", attemptIds),
                (resultSet, rowNumber) -> resultSet.getObject("attempt_id", UUID.class)));
    }
}
