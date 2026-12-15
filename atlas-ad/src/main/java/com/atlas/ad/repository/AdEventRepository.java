package com.atlas.ad.repository;

import com.atlas.ad.model.AdEventType;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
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
            Instant receivedAt, String payloadHash, UUID orderId, Long valueMicros) {
        return jdbc.update("""
                INSERT INTO ad_event(event_id, event_type, bid_id, occurred_at, received_at, payload_hash,
                                     order_id, value_micros)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (event_id) DO NOTHING
                """, eventId, type.name(), bidId, Timestamp.from(occurredAt), Timestamp.from(receivedAt),
                payloadHash, orderId, valueMicros) == 1;
    }

    public boolean hasEvent(UUID bidId, AdEventType type) {
        Boolean exists = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM ad_event WHERE bid_id = ? AND event_type = ?)",
                Boolean.class, bidId, type.name());
        return Boolean.TRUE.equals(exists);
    }

    public Optional<Instant> findLatestClickAt(UUID bidId) {
        return jdbc.query("""
                SELECT max(occurred_at) AS click_at FROM ad_event
                WHERE bid_id = ? AND event_type = 'CLICK'
                """, (row, number) -> {
                    Timestamp clickAt = row.getTimestamp("click_at");
                    return clickAt == null ? null : clickAt.toInstant();
                }, bidId).stream().filter(Objects::nonNull).findFirst();
    }

    public Optional<String> findEventPayloadHash(String eventId) {
        return jdbc.query("SELECT payload_hash FROM ad_event WHERE event_id = ?",
                (row, number) -> row.getString("payload_hash"), eventId).stream().findFirst();
    }
}
