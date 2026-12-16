package com.atlas.settlement.repository;

import com.atlas.settlement.persistence.projection.CaptureJournalSource;
import com.atlas.settlement.persistence.projection.RefundJournalSource;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** provider·원장 대조에 쓰는 원장 소스 조회를 담당한다. */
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

    public List<RefundJournalSource> findRefundJournals(Collection<UUID> refundIds) {
        if (refundIds == null || refundIds.isEmpty()) return List.of();
        return jdbc.query("""
                SELECT source_refund_id, gross_amount_won, seller_id
                FROM settlement_journal
                WHERE source_refund_id IN (:refundIds)
                """, new MapSqlParameterSource("refundIds", refundIds), (resultSet, rowNumber) ->
                new RefundJournalSource(
                        resultSet.getObject("source_refund_id", UUID.class),
                        resultSet.getLong("gross_amount_won"),
                        resultSet.getObject("seller_id", UUID.class)));
    }

    public List<CaptureJournalSource> findCaptureJournalSources() {
        return jdbc.query("""
                SELECT journal_id, source_attempt_id
                FROM settlement_journal
                WHERE source_attempt_id IS NOT NULL
                """, (resultSet, rowNumber) -> new CaptureJournalSource(
                resultSet.getObject("journal_id", UUID.class),
                resultSet.getObject("source_attempt_id", UUID.class)));
    }

    private Set<UUID> findSources(String column, Collection<UUID> sourceIds) {
        if (sourceIds == null || sourceIds.isEmpty()) return Set.of();
        String sql = "SELECT " + column + " FROM settlement_journal WHERE " + column + " IN (:sourceIds)";
        return new LinkedHashSet<>(jdbc.query(sql, new MapSqlParameterSource("sourceIds", sourceIds),
                (resultSet, rowNumber) -> resultSet.getObject(column, UUID.class)));
    }
}
