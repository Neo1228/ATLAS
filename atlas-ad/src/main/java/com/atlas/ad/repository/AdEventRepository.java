package com.atlas.ad.repository;

import com.atlas.ad.model.AdEventType;
import com.atlas.ad.model.AdLedgerEntryType;
import com.atlas.ad.persistence.projection.AdLedgerEntry;
import com.atlas.ad.persistence.projection.AdStats;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdEventRepository {
    private final JdbcTemplate jdbc;

    public AdEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean insertEvent(String eventId, AdEventType type, UUID bidId, Instant occurredAt,
            Instant receivedAt, String payloadHash) {
        return jdbc.update("""
                INSERT INTO ad_event(event_id, event_type, bid_id, occurred_at, received_at, payload_hash)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (event_id) DO NOTHING
                """, eventId, type.name(), bidId, Timestamp.from(occurredAt), Timestamp.from(receivedAt),
                payloadHash) == 1;
    }

    public Optional<String> findEventPayloadHash(String eventId) {
        return jdbc.query("SELECT payload_hash FROM ad_event WHERE event_id = ?",
                (row, number) -> row.getString("payload_hash"), eventId).stream().findFirst();
    }

    public void insertLedgerEntry(UUID entryId, UUID bidId, String eventId, AdLedgerEntryType type,
            long amountMicros, Instant now) {
        jdbc.update("""
                INSERT INTO ad_billing_ledger(entry_id, bid_id, event_id, entry_type, amount_micros, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, entryId, bidId, eventId, type.name(), amountMicros, Timestamp.from(now));
    }

    public Optional<AdLedgerEntry> findLedgerByBidAndType(UUID bidId, AdLedgerEntryType type) {
        return jdbc.query("""
                SELECT entry_id, bid_id, event_id, entry_type, amount_micros, created_at
                FROM ad_billing_ledger WHERE bid_id = ? AND entry_type = ?
                """, AdEventRepository::mapLedger, bidId, type.name()).stream().findFirst();
    }

    public List<AdLedgerEntry> listLedger(UUID campaignId, int limit) {
        return jdbc.query("""
                SELECT ledger.entry_id, ledger.bid_id, ledger.event_id, ledger.entry_type,
                       ledger.amount_micros, ledger.created_at
                FROM ad_billing_ledger ledger
                JOIN ad_bid_reservation reservation ON reservation.bid_id = ledger.bid_id
                WHERE reservation.campaign_id = ?
                ORDER BY ledger.created_at DESC, ledger.entry_id
                LIMIT ?
                """, AdEventRepository::mapLedger, campaignId, limit);
    }

    public List<AdStats> stats(UUID campaignId, LocalDate from, LocalDate to) {
        return jdbc.query("""
                SELECT CAST(event.occurred_at AT TIME ZONE 'UTC' AS date) AS day,
                       count(ledger.entry_id) AS impressions,
                       count(*) FILTER (WHERE event.event_type = 'CLICK') AS clicks,
                       count(*) FILTER (WHERE event.event_type = 'CONVERSION') AS conversions,
                       COALESCE(sum(ledger.amount_micros), 0) AS spend_micros
                FROM ad_event event
                JOIN ad_bid_reservation reservation ON reservation.bid_id = event.bid_id
                LEFT JOIN ad_billing_ledger ledger ON ledger.event_id = event.event_id AND ledger.entry_type = 'CHARGE'
                WHERE reservation.campaign_id = ?
                  AND event.occurred_at >= ? AND event.occurred_at < ?
                GROUP BY day ORDER BY day
                """, (row, number) -> new AdStats(campaignId.toString(),
                row.getDate("day").toLocalDate().toString(), row.getLong("impressions"),
                row.getLong("clicks"), row.getLong("conversions"), row.getLong("spend_micros")),
                campaignId, Timestamp.from(from.atStartOfDay(ZoneOffset.UTC).toInstant()),
                Timestamp.from(to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()));
    }

    public long chargeLedgerMicros(UUID campaignId) {
        Long value = jdbc.queryForObject("""
                SELECT COALESCE(sum(ledger.amount_micros), 0) FROM ad_billing_ledger ledger
                JOIN ad_bid_reservation reservation ON reservation.bid_id = ledger.bid_id
                WHERE reservation.campaign_id = ? AND ledger.entry_type = 'CHARGE'
                """, Long.class, campaignId);
        return value == null ? 0 : value;
    }

    private static AdLedgerEntry mapLedger(ResultSet row, int number) throws SQLException {
        return new AdLedgerEntry(row.getObject("entry_id", UUID.class).toString(),
                row.getObject("bid_id", UUID.class).toString(), row.getString("event_id"),
                AdLedgerEntryType.valueOf(row.getString("entry_type")), row.getLong("amount_micros"),
                row.getTimestamp("created_at").toInstant());
    }
}
