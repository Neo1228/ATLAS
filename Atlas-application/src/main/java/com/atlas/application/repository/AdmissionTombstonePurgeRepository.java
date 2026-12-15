package com.atlas.application.repository;

import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 종료된 admission ticket 정리. admission과 order 두 module의 table을 함께 판단해야 하므로
 * 조립 계층인 application이 소유한다(ADR-0141). admission module은 자기 table만 남긴다.
 */
@Repository
public class AdmissionTombstonePurgeRepository {
    private final JdbcTemplate jdbc;

    public AdmissionTombstonePurgeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public int purge(Instant createdBefore, int limit) {
        if (limit < 1 || limit > 5_000) {
            throw new IllegalArgumentException("purge limit must be between 1 and 5000");
        }
        return jdbc.update("""
                DELETE FROM admission_ticket
                WHERE ticket_id IN (
                    SELECT t.ticket_id FROM admission_ticket t
                    WHERE t.status IN ('EXPIRED', 'CHECKOUT_FAILED') AND t.checkout_started_at IS NULL AND t.created_at < ?
                      AND NOT EXISTS (SELECT 1 FROM purchase_order o WHERE o.ticket_id = t.ticket_id)
                    ORDER BY t.created_at, t.ticket_id
                    LIMIT ?
                    FOR UPDATE OF t SKIP LOCKED)
                """, Timestamp.from(createdBefore), limit);
    }
}
