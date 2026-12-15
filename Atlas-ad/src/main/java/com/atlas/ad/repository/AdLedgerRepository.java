package com.atlas.ad.repository;

import com.atlas.ad.model.AdLedgerEntryType;
import com.atlas.ad.persistence.projection.AdProjections.AdLedgerEntry;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdLedgerRepository {
    private final JdbcTemplate jdbc;

    public AdLedgerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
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
                """, AdLedgerRepository::mapLedger, bidId, type.name()).stream().findFirst();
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
                """, AdLedgerRepository::mapLedger, campaignId, limit);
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
