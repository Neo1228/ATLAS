package com.atlas.payment.repository;

import java.util.Collection;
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

    public PaymentReconciliationRepository(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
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
