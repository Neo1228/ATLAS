package com.atlas.ad.repository;

import com.atlas.ad.model.AdPacing;
import java.sql.Date;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdBudgetRepository {
    private final JdbcTemplate jdbc;

    public AdBudgetRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 캠페인·날짜의 샤드 0..shards-1 버킷을 한 문장으로 준비한다. 한도는 원 단위 정수 나눗셈이고
     * 나머지는 마지막 샤드에 몰아 합계가 일일 한도와 같게 한다. 한도가 0인 샤드도 행으로 두어 고정 개수를 유지한다.
     */
    public void ensureBuckets(UUID campaignId, LocalDate date, int shards, long limitWon) {
        jdbc.update("""
                INSERT INTO ad_budget_bucket(campaign_id, budget_date, shard_no, limit_won,
                                             reserved_micros, spent_micros)
                SELECT ?, ?, shard::smallint,
                       ?::bigint / ?::int + CASE WHEN shard = ?::int - 1 THEN ?::bigint % ?::int ELSE 0 END,
                       0, 0
                FROM generate_series(0, ?::int - 1) AS shard
                ON CONFLICT (campaign_id, budget_date, shard_no) DO NOTHING
                """, campaignId, Date.valueOf(date), limitWon, shards, shards, limitWon, shards, shards);
    }

    public boolean hasDayBuckets(UUID campaignId, LocalDate date) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ad_budget_bucket WHERE campaign_id = ? AND budget_date = ?)
                """, Boolean.class, campaignId, Date.valueOf(date));
        return Boolean.TRUE.equals(exists);
    }

    /**
     * 모든 샤드의 한도를 새 일일 예산 비율로 바꾼다. 어느 샤드든 이미 지출·예약한 금액보다 낮으면 그 샤드는
     * 갱신하지 않고 false를 돌려준다. 호출자 트랜잭션에서 전체를 롤백해 부분 변경을 남기지 않는다.
     */
    public boolean updateLimits(UUID campaignId, LocalDate date, int shards, long limitWon) {
        int updated = jdbc.update("""
                WITH shard_limits AS (
                    SELECT shard,
                           ?::bigint / ?::int
                           + CASE WHEN shard = ?::int - 1 THEN ?::bigint % ?::int ELSE 0 END AS limit_won
                    FROM generate_series(0, ?::int - 1) AS shard
                )
                UPDATE ad_budget_bucket bucket
                SET limit_won = limits.limit_won
                FROM shard_limits limits
                WHERE bucket.campaign_id = ? AND bucket.budget_date = ?
                  AND bucket.shard_no = limits.shard
                  AND bucket.spent_micros + bucket.reserved_micros <= limits.limit_won * 1000000
                """, limitWon, shards, shards, limitWon, shards, shards,
                campaignId, Date.valueOf(date));
        return updated == shards;
    }

    /**
     * 선택한 샤드의 한도를 넘지 않을 때만 예약 금액을 늘린다. EVEN pacing이면 UTC 하루 경과 비율만큼
     * 줄어든 한도를 쓴다. 샤드별 조건부 UPDATE라 여러 인스턴스가 동시에 예약해도 합계 한도를 넘지 않는다.
     */
    public boolean reserve(UUID campaignId, LocalDate date, int shardNo, long amountMicros,
            AdPacing pacing, Instant now) {
        long elapsedMicros = elapsedMicros(date, now);
        return jdbc.update("""
                UPDATE ad_budget_bucket
                SET reserved_micros = reserved_micros + ?
                WHERE campaign_id = ? AND budget_date = ? AND shard_no = ?
                  AND spent_micros + reserved_micros + ? <=
                      CASE WHEN ? THEN
                          (limit_won * 1000000::numeric * ?::numeric / 86400000000::numeric)::bigint
                      ELSE limit_won * 1000000 END
                """, amountMicros, campaignId, Date.valueOf(date), shardNo, amountMicros,
                pacing == AdPacing.EVEN, elapsedMicros) == 1;
    }

    private static long elapsedMicros(LocalDate date, Instant now) {
        Instant dayStart = date.atStartOfDay(ZoneOffset.UTC).toInstant();
        long micros = Duration.between(dayStart, now).toMillis() * 1000L;
        return Math.max(0, Math.min(86_400_000_000L, micros));
    }

    public boolean release(UUID campaignId, LocalDate date, int shardNo, long amountMicros) {
        return jdbc.update("""
                UPDATE ad_budget_bucket
                SET reserved_micros = reserved_micros - ?
                WHERE campaign_id = ? AND budget_date = ? AND shard_no = ? AND reserved_micros >= ?
                """, amountMicros, campaignId, Date.valueOf(date), shardNo, amountMicros) == 1;
    }

    /** 예약 금액을 실제 지출로 옮긴다. 같은 transaction에서 원장 삽입과 함께 호출한다. */
    public boolean charge(UUID campaignId, LocalDate date, int shardNo, long amountMicros) {
        return jdbc.update("""
                UPDATE ad_budget_bucket
                SET reserved_micros = reserved_micros - ?, spent_micros = spent_micros + ?
                WHERE campaign_id = ? AND budget_date = ? AND shard_no = ?
                  AND reserved_micros >= ? AND spent_micros + ? <= limit_won * 1000000
                """, amountMicros, amountMicros, campaignId, Date.valueOf(date), shardNo,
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
