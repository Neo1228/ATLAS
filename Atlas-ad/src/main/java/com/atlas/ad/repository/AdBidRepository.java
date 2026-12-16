package com.atlas.ad.repository;

import com.atlas.ad.model.AdReservationStatus;
import com.atlas.ad.persistence.projection.AdCloseRows.Input;
import com.atlas.ad.persistence.projection.AdProjections.AdBidReservation;
import com.atlas.ad.persistence.projection.AdProjections.AdConversionCandidate;
import com.atlas.ad.persistence.projection.AdProjections.AdConvertedCandidate;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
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
            String frequencyKey, String attributionToken) {
        return jdbc.update("""
                INSERT INTO ad_bid_reservation(bid_id, request_id, imp_id, campaign_id, creative_id, budget_date,
                                               shard_no, amount_micros, status, expires_at, created_at, frequency_key,
                                               attribution_token)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'RESERVED', ?, ?, ?, ?)
                ON CONFLICT (request_id, imp_id) DO NOTHING
                """, bidId, requestId, impId, campaignId, creativeId, Date.valueOf(budgetDate), shardNo,
                amountMicros, Timestamp.from(expiresAt), Timestamp.from(now), frequencyKey,
                attributionToken) == 1;
    }

    public Optional<AdBidReservation> findReservation(UUID bidId) {
        return jdbc.query("""
                SELECT bid_id, request_id, imp_id, campaign_id, creative_id, budget_date, shard_no,
                       amount_micros, status, expires_at, created_at, frequency_key, attribution_token, conversion_closed_at
                FROM ad_bid_reservation WHERE bid_id = ?
                """, AdBidRepository::mapReservation, bidId).stream().findFirst();
    }

    public Optional<AdBidReservation> findReservationForUpdate(UUID bidId) {
        return jdbc.query("""
                SELECT bid_id, request_id, imp_id, campaign_id, creative_id, budget_date, shard_no,
                       amount_micros, status, expires_at, created_at, frequency_key, attribution_token, conversion_closed_at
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
                       amount_micros, status, expires_at, created_at, frequency_key, attribution_token, conversion_closed_at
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
                          amount_micros, status, expires_at, created_at, frequency_key, attribution_token, conversion_closed_at
                """, AdBidRepository::mapReservation, bidId, Timestamp.from(now));
        return rows.stream().findFirst();
    }

    /**
     * 클릭이 있고 아직 전환되지 않은 CHARGED 예약 후보를 keyset 순서로 조회한다.
     * 오래된 무매칭 후보가 한 배치를 점유하지 않도록 cursor(click_at, bid_id) 다음부터 이어 읽는다.
     */
    public List<AdConversionCandidate> findConversionCandidates(Instant now, Instant afterClickAt,
            UUID afterBidId, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT r.bid_id, r.campaign_id, r.creative_id, r.attribution_token,
                       c.seller_id, cr.product_id, cr.landing_sku_id, max(e.occurred_at) AS click_at
                FROM ad_bid_reservation r
                JOIN ad_campaign c ON c.campaign_id = r.campaign_id
                JOIN ad_creative cr ON cr.creative_id = r.creative_id
                JOIN ad_event e ON e.bid_id = r.bid_id AND e.event_type = 'CLICK' AND e.occurred_at <= ?
                WHERE r.status = 'CHARGED' AND r.attribution_token IS NOT NULL
                  AND btrim(r.attribution_token) <> '' AND r.conversion_closed_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM ad_event conv
                                  WHERE conv.bid_id = r.bid_id AND conv.event_type = 'CONVERSION')
                GROUP BY r.bid_id, r.campaign_id, r.creative_id, r.attribution_token,
                         c.seller_id, cr.product_id, cr.landing_sku_id
                """);
        List<Object> args = new ArrayList<>();
        args.add(Timestamp.from(now));
        if (afterClickAt != null && afterBidId != null) {
            sql.append(" HAVING (max(e.occurred_at), r.bid_id) > (?, ?)");
            args.add(Timestamp.from(afterClickAt));
            args.add(afterBidId);
        }
        sql.append(" ORDER BY max(e.occurred_at), r.bid_id LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (row, number) -> new AdConversionCandidate(
                row.getObject("bid_id", UUID.class).toString(),
                row.getObject("campaign_id", UUID.class).toString(),
                row.getObject("creative_id", UUID.class).toString(),
                row.getString("attribution_token"),
                row.getObject("seller_id", UUID.class).toString(),
                uuidString(row, "product_id"),
                row.getString("landing_sku_id"),
                row.getTimestamp("click_at").toInstant()), args.toArray());
    }

    /** 마감 검사는 종료된 클릭도 포함한다. 다른 날 이미 전환된 예약은 재선택하지 않는다. */
    public List<Input> findCloseInputs(UUID campaignId, Instant from, Instant to, long windowMillis) {
        return jdbc.query("""
                SELECT r.bid_id, c.seller_id, cr.product_id, cr.landing_sku_id, r.attribution_token,
                       clicked.click_at, r.conversion_closed_at IS NOT NULL AS closed, conv.event_id, conv.order_id,
                       conv.value_micros, r.status = 'CHARGED' AS charged, conv.occurred_at
                FROM ad_bid_reservation r JOIN ad_campaign c ON c.campaign_id = r.campaign_id
                LEFT JOIN ad_creative cr ON cr.creative_id = r.creative_id AND cr.campaign_id = r.campaign_id
                LEFT JOIN ad_event conv ON conv.bid_id = r.bid_id AND conv.event_type = 'CONVERSION'
                LEFT JOIN LATERAL (
                    SELECT e.occurred_at AS click_at FROM ad_event e
                    WHERE e.bid_id = r.bid_id AND e.event_type = 'CLICK' AND conv.event_id IS NULL
                    UNION ALL
                    SELECT max(e.occurred_at) FROM ad_event e
                    WHERE e.bid_id = r.bid_id AND e.event_type = 'CLICK' AND e.occurred_at <= conv.occurred_at
                    HAVING conv.event_id IS NOT NULL
                ) clicked ON true
                WHERE r.campaign_id = ? AND ((conv.occurred_at >= ? AND conv.occurred_at < ?)
                    OR (conv.event_id IS NULL AND r.status = 'CHARGED' AND btrim(r.attribution_token) <> ''
                        AND clicked.click_at >= ? AND clicked.click_at < ?))
                ORDER BY r.bid_id
                """, (row, number) -> new Input(row.getObject(1, UUID.class), row.getObject(2, UUID.class),
                row.getObject(3, UUID.class), row.getString(4), row.getString(5),
                row.getTimestamp(6) == null ? null : row.getTimestamp(6).toInstant(), row.getBoolean(7),
                row.getString(8), row.getObject(9, UUID.class), row.getObject(10, Long.class), row.getBoolean(11),
                row.getTimestamp(12) == null ? null : row.getTimestamp(12).toInstant()),
                campaignId, Timestamp.from(from), Timestamp.from(to), Timestamp.from(from.minusMillis(windowMillis)),
                Timestamp.from(to));
    }

    /** 이미 전환된 예약을 keyset 순서로 읽는다. 환불·분쟁 보정 reconciliation의 대상 목록이다. */
    public List<AdConvertedCandidate> findConvertedCandidates(Instant afterConvertedAt, UUID afterBidId, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT r.bid_id, conv.event_id AS conversion_event_id, conv.order_id,
                       COALESCE(conv.value_micros, 0) AS value_micros, conv.occurred_at,
                       r.campaign_id, r.creative_id, r.attribution_token,
                       c.seller_id, cr.product_id, cr.landing_sku_id
                FROM ad_event conv
                JOIN ad_bid_reservation r ON r.bid_id = conv.bid_id
                JOIN ad_campaign c ON c.campaign_id = r.campaign_id
                JOIN ad_creative cr ON cr.creative_id = r.creative_id
                WHERE conv.event_type = 'CONVERSION' AND conv.order_id IS NOT NULL
                  AND r.status = 'CHARGED'
                """);
        List<Object> args = new ArrayList<>();
        if (afterConvertedAt != null && afterBidId != null) {
            sql.append(" AND (conv.occurred_at, r.bid_id) > (?, ?)");
            args.add(Timestamp.from(afterConvertedAt));
            args.add(afterBidId);
        }
        sql.append(" ORDER BY conv.occurred_at, r.bid_id LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (row, number) -> new AdConvertedCandidate(
                row.getObject("bid_id", UUID.class).toString(), row.getString("conversion_event_id"),
                row.getObject("campaign_id", UUID.class).toString(), row.getObject("creative_id", UUID.class).toString(),
                row.getString("attribution_token"), row.getObject("seller_id", UUID.class).toString(),
                uuidString(row, "product_id"), row.getString("landing_sku_id"),
                row.getObject("order_id", UUID.class).toString(), row.getLong("value_micros"),
                row.getTimestamp("occurred_at").toInstant()), args.toArray());
    }

    /** keyset 대상에서 빠진 과거 전환을 증거 없이 정상 또는 혼합 주문으로 분류하지 않는다. */
    public long countUnresolvedConversions() {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM ad_event e
                LEFT JOIN ad_bid_reservation r ON r.bid_id = e.bid_id
                LEFT JOIN ad_campaign c ON c.campaign_id = r.campaign_id
                LEFT JOIN ad_creative cr ON cr.creative_id = r.creative_id
                WHERE e.event_type = 'CONVERSION'
                  AND (e.order_id IS NULL OR r.status IS DISTINCT FROM 'CHARGED'
                    OR c.campaign_id IS NULL OR cr.creative_id IS NULL)
                """, Long.class);
        return count == null ? 0L : count;
    }

    /** 귀속 창이 지난 미매칭 후보를 종료해 이후 reconciliation 배치에서 제외한다. */
    public boolean closeConversionCandidate(UUID bidId, Instant now) {
        return jdbc.update("""
                UPDATE ad_bid_reservation
                SET conversion_closed_at = ?
                WHERE bid_id = ? AND status = 'CHARGED' AND conversion_closed_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM ad_event conv
                                  WHERE conv.bid_id = ad_bid_reservation.bid_id
                                    AND conv.event_type = 'CONVERSION')
                """, Timestamp.from(now), bidId) == 1;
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
        Timestamp closed = row.getTimestamp("conversion_closed_at");
        return new AdBidReservation(row.getObject("bid_id", UUID.class).toString(),
                row.getString("request_id"), row.getString("imp_id"),
                row.getObject("campaign_id", UUID.class).toString(), uuidString(row, "creative_id"),
                row.getDate("budget_date").toLocalDate().toString(), row.getInt("shard_no"),
                row.getLong("amount_micros"), AdReservationStatus.valueOf(row.getString("status")),
                row.getTimestamp("expires_at").toInstant(), row.getTimestamp("created_at").toInstant(),
                row.getString("frequency_key"), row.getString("attribution_token"),
                closed == null ? null : closed.toInstant());
    }
}
