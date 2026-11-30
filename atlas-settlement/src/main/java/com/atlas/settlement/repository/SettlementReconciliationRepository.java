package com.atlas.settlement.repository;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** provider 대조에 쓰는 원장 소스 조회를 담당한다. */
@Repository
public class SettlementReconciliationRepository {
    private final NamedParameterJdbcTemplate jdbc;

    public SettlementReconciliationRepository(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    public Set<UUID> captureSourcesWithJournal(Collection<UUID> attemptIds) {
        return findSources("source_attempt_id", attemptIds);
    }

    public Set<UUID> refundSourcesWithJournal(Collection<UUID> refundIds) {
        return findSources("source_refund_id", refundIds);
    }

    private Set<UUID> findSources(String column, Collection<UUID> sourceIds) {
        if (sourceIds == null || sourceIds.isEmpty()) return Set.of();
        String sql = "SELECT " + column + " FROM settlement_journal WHERE " + column + " IN (:sourceIds)";
        return new LinkedHashSet<>(jdbc.query(sql, new MapSqlParameterSource("sourceIds", sourceIds),
                (resultSet, rowNumber) -> resultSet.getObject(column, UUID.class)));
    }
}
