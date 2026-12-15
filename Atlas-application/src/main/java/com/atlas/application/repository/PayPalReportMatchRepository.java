package com.atlas.application.repository;

import com.atlas.application.persistence.projection.PayPalReportMatchFacts;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * PayPal report 대사 read model. payment와 order table을 함께 읽어야 하므로 application 조립 계층이 소유한다.
 * payment module은 결제 실행·provider 사실만 소유하고, report 대사는 이 read model을 쓴다(ADR-0141).
 */
@Repository
public class PayPalReportMatchRepository {
    private static final String QUERY = """
            SELECT provider_capture_id AS record_id,
                   'CAPTURE' AS match_kind,
                   state = 'CAPTURED' AS confirmed,
                   provider_capture_id AS capture_id,
                   provider_amount_minor,
                   provider_currency,
                   attempt_id AS ledger_source_id
            FROM payment_attempt
            WHERE provider_capture_id IN (:recordIds)
            UNION ALL
            SELECT operation.provider_refund_id AS record_id,
                   'REFUND' AS match_kind,
                   operation.refund_state = 'COMPLETED' AS confirmed,
                   operation.capture_id,
                   operation.provider_amount_minor,
                   operation.provider_currency,
                   COALESCE(request.refund_id, operation.refund_operation_id) AS ledger_source_id
            FROM payment_refund_operation operation
            LEFT JOIN order_refund_request request
              ON request.payment_refund_operation_id = operation.refund_operation_id
            WHERE operation.provider_refund_id IN (:recordIds)
            UNION ALL
            SELECT provider_resource_id AS record_id,
                   'REFUND' AS match_kind,
                   status IN ('POSTING', 'POSTED') AS confirmed,
                   capture_id,
                   provider_amount_minor,
                   provider_currency,
                   adjustment_id AS ledger_source_id
            FROM payment_provider_adjustment
            WHERE provider_resource_id IN (:recordIds) AND kind IN ('REFUND', 'REVERSAL')
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public PayPalReportMatchRepository(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    public List<PayPalReportMatchFacts> findByRecordIds(Collection<String> recordIds) {
        if (recordIds == null || recordIds.isEmpty()) return List.of();
        LinkedHashSet<String> ids = recordIds.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .collect(LinkedHashSet::new, LinkedHashSet::add, LinkedHashSet::addAll);
        if (ids.isEmpty()) return List.of();
        return jdbc.query(QUERY, new MapSqlParameterSource("recordIds", ids), (resultSet, rowNumber) ->
                new PayPalReportMatchFacts(resultSet.getString("record_id"), resultSet.getString("match_kind"),
                        resultSet.getBoolean("confirmed"), resultSet.getString("capture_id"),
                        resultSet.getObject("provider_amount_minor", Long.class),
                        resultSet.getString("provider_currency"),
                        resultSet.getObject("ledger_source_id", UUID.class)));
    }
}
