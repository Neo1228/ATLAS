package com.atlas.ad.repository;

import com.atlas.ad.persistence.projection.AdBudgetBucket;
import java.sql.Date;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdBudgetRepository {
    private final JdbcTemplate jdbc;

    public AdBudgetRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void ensureBucket(UUID campaignId, LocalDate date, long limitWon) {
        jdbc.update("""
                INSERT INTO ad_budget_bucket(campaign_id, budget_date, limit_won, reserved_micros, spent_micros)
                VALUES (?, ?, ?, 0, 0)
                ON CONFLICT (campaign_id, budget_date) DO NOTHING
                """, campaignId, Date.valueOf(date), limitWon);
    }

    public Optional<AdBudgetBucket> findBucket(UUID campaignId, LocalDate date) {
        return jdbc.query("""
                SELECT campaign_id, budget_date, limit_won, reserved_micros, spent_micros
                FROM ad_budget_bucket WHERE campaign_id = ? AND budget_date = ?
                """, (row, number) -> new AdBudgetBucket(row.getObject("campaign_id", UUID.class),
                row.getDate("budget_date").toLocalDate(), row.getLong("limit_won"),
                row.getLong("reserved_micros"), row.getLong("spent_micros")),
                campaignId, Date.valueOf(date)).stream().findFirst();
    }

    /** 이미 지출·예약한 금액보다 낮은 한도로는 바꾸지 않는다. 동시 입찰 예약과 같은 행 잠금에서 직렬화된다. */
    public boolean updateLimit(UUID campaignId, LocalDate date, long limitWon) {
        return jdbc.update("""
                UPDATE ad_budget_bucket SET limit_won = ?
                WHERE campaign_id = ? AND budget_date = ?
                  AND spent_micros + reserved_micros <= ? * 1000000
                """, limitWon, campaignId, Date.valueOf(date), limitWon) == 1;
    }

    /** 예산 한도를 넘지 않을 때만 예약 금액을 늘린다. 영향 행 1개면 성공이다. */
    public boolean reserve(UUID campaignId, LocalDate date, long amountMicros) {
        return jdbc.update("""
                UPDATE ad_budget_bucket
                SET reserved_micros = reserved_micros + ?
                WHERE campaign_id = ? AND budget_date = ?
                  AND spent_micros + reserved_micros + ? <= limit_won * 1000000
                """, amountMicros, campaignId, Date.valueOf(date), amountMicros) == 1;
    }

    public boolean release(UUID campaignId, LocalDate date, long amountMicros) {
        return jdbc.update("""
                UPDATE ad_budget_bucket
                SET reserved_micros = reserved_micros - ?
                WHERE campaign_id = ? AND budget_date = ? AND reserved_micros >= ?
                """, amountMicros, campaignId, Date.valueOf(date), amountMicros) == 1;
    }

    /** 예약 금액을 실제 지출로 옮긴다. 같은 transaction에서 원장 삽입과 함께 호출한다. */
    public boolean charge(UUID campaignId, LocalDate date, long amountMicros) {
        return jdbc.update("""
                UPDATE ad_budget_bucket
                SET reserved_micros = reserved_micros - ?, spent_micros = spent_micros + ?
                WHERE campaign_id = ? AND budget_date = ?
                  AND reserved_micros >= ? AND spent_micros + ? <= limit_won * 1000000
                """, amountMicros, amountMicros, campaignId, Date.valueOf(date),
                amountMicros, amountMicros) == 1;
    }

    public long spentMicros(UUID campaignId) {
        Long value = jdbc.queryForObject(
                "SELECT COALESCE(sum(spent_micros), 0) FROM ad_budget_bucket WHERE campaign_id = ?",
                Long.class, campaignId);
        return value == null ? 0 : value;
    }

    public long reservedMicros(UUID campaignId) {
        Long value = jdbc.queryForObject(
                "SELECT COALESCE(sum(reserved_micros), 0) FROM ad_budget_bucket WHERE campaign_id = ?",
                Long.class, campaignId);
        return value == null ? 0 : value;
    }
}
