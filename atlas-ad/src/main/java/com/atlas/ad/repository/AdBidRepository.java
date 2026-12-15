package com.atlas.ad.repository;

import com.atlas.ad.model.AdReservationStatus;
import com.atlas.ad.persistence.projection.AdBidReservation;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdBidRepository {
    private final JdbcTemplate jdbc;

    public AdBidRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean insertReservation(UUID bidId, String requestId, String impId, UUID campaignId,
            UUID creativeId, LocalDate budgetDate, int shardNo, long amountMicros, Instant expiresAt, Instant now,
            String frequencyKey) {
        return jdbc.update("""
                INSERT INTO ad_bid_reservation(bid_id, request_id, imp_id, campaign_id, creative_id, budget_date,
                                               shard_no, amount_micros, status, expires_at, created_at, frequency_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'RESERVED', ?, ?, ?)
                ON CONFLICT (request_id, imp_id) DO NOTHING
                """, bidId, requestId, impId, campaignId, creativeId, Date.valueOf(budgetDate), shardNo,
                amountMicros, Timestamp.from(expiresAt), Timestamp.from(now), frequencyKey) == 1;
    }

    public Optional<AdBidReservation> findReservation(UUID bidId) {
        return jdbc.query("""
                SELECT bid_id, request_id, imp_id, campaign_id, creative_id, budget_date, shard_no,
                       amount_micros, status, expires_at, created_at, frequency_key
                FROM ad_bid_reservation WHERE bid_id = ?
                """, AdBidRepository::mapReservation, bidId).stream().findFirst();
    }

    public Optional<AdBidReservation> findReservationForUpdate(UUID bidId) {
        return jdbc.query("""
                SELECT bid_id, request_id, imp_id, campaign_id, creative_id, budget_date, shard_no,
                       amount_micros, status, expires_at, created_at, frequency_key
                FROM ad_bid_reservation WHERE bid_id = ? FOR UPDATE
                """, AdBidRepository::mapReservation, bidId).stream().findFirst();
    }

    public boolean transitionReservation(UUID bidId, AdReservationStatus expected,
            AdReservationStatus next) {
        return jdbc.update("UPDATE ad_bid_reservation SET status = ? WHERE bid_id = ? AND status = ?",
                next.name(), bidId, expected.name()) == 1;
    }

    public List<AdBidReservation> findExpiredActive(Instant now, int limit) {
        return jdbc.query("""
                SELECT bid_id, request_id, imp_id, campaign_id, creative_id, budget_date, shard_no,
                       amount_micros, status, expires_at, created_at, frequency_key
                FROM ad_bid_reservation
                WHERE status IN ('RESERVED', 'WON') AND expires_at <= ?
                ORDER BY expires_at
                LIMIT ?
                """, AdBidRepository::mapReservation, Timestamp.from(now), limit);
    }

    /** 만료 예약 하나를 원자적으로 EXPIRED로 옮긴다. 이긴 트랜잭션만 예산을 해제한다. */
    public Optional<AdBidReservation> expireReservation(UUID bidId, Instant now) {
        List<AdBidReservation> rows = jdbc.query("""
                UPDATE ad_bid_reservation
                SET status = 'EXPIRED'
                WHERE bid_id = ? AND status IN ('RESERVED', 'WON') AND expires_at <= ?
                RETURNING bid_id, request_id, imp_id, campaign_id, creative_id, budget_date, shard_no,
                          amount_micros, status, expires_at, created_at, frequency_key
                """, AdBidRepository::mapReservation, bidId, Timestamp.from(now));
        return rows.stream().findFirst();
    }

    public long activeReservationMicros(UUID campaignId) {
        Long value = jdbc.queryForObject("""
                SELECT COALESCE(sum(amount_micros), 0) FROM ad_bid_reservation
                WHERE campaign_id = ? AND status IN ('RESERVED', 'WON')
                """, Long.class, campaignId);
        return value == null ? 0 : value;
    }

    private static String uuidString(ResultSet row, String column) throws SQLException {
        UUID value = row.getObject(column, UUID.class);
        return value == null ? null : value.toString();
    }

    private static AdBidReservation mapReservation(ResultSet row, int number) throws SQLException {
        return new AdBidReservation(row.getObject("bid_id", UUID.class).toString(),
                row.getString("request_id"), row.getString("imp_id"),
                row.getObject("campaign_id", UUID.class).toString(), uuidString(row, "creative_id"),
                row.getDate("budget_date").toLocalDate().toString(), row.getInt("shard_no"),
                row.getLong("amount_micros"), AdReservationStatus.valueOf(row.getString("status")),
                row.getTimestamp("expires_at").toInstant(), row.getTimestamp("created_at").toInstant(),
                row.getString("frequency_key"));
    }
}
