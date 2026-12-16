package com.atlas.ad.repository;

import com.atlas.ad.persistence.projection.AdCloseRows.Adjustment;
import com.atlas.ad.persistence.projection.AdProjections.AdConversionItem;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdConversionAdjustmentRepository {
    private final JdbcTemplate jdbc;

    public AdConversionAdjustmentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean insertItem(String conversionEventId, UUID orderItemId, long valueMicros) {
        return jdbc.update("""
                INSERT INTO ad_conversion_item(conversion_event_id, order_item_id, value_micros)
                VALUES (?, ?, ?) ON CONFLICT (conversion_event_id, order_item_id) DO NOTHING
                """, conversionEventId, orderItemId, valueMicros) == 1;
    }

    public List<AdConversionItem> findItems(String conversionEventId) {
        return jdbc.query("""
                SELECT order_item_id, value_micros FROM ad_conversion_item
                WHERE conversion_event_id = ? ORDER BY order_item_id
                """, (row, number) -> new AdConversionItem(row.getObject("order_item_id", UUID.class),
                row.getLong("value_micros")), conversionEventId);
    }

    /** 같은 adjustment_key 재적용은 0행으로 끝난다(멱등). */
    public boolean insertAdjustment(String conversionEventId, UUID bidId, String adjustmentType, String reason,
            long deltaValueMicros, String adjustmentKey, String sourceType, String sourceId, Instant occurredAt) {
        return jdbc.update("""
                INSERT INTO ad_conversion_adjustment(conversion_event_id, bid_id, adjustment_type, reason,
                                                      delta_value_micros, adjustment_key, source_type, source_id,
                                                      occurred_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (adjustment_key) DO NOTHING
                """, conversionEventId, bidId, adjustmentType, reason, deltaValueMicros, adjustmentKey,
                sourceType, sourceId, Timestamp.from(occurredAt)) == 1;
    }

    public List<Adjustment> findAdjustments(String eventId) {
        return jdbc.query("""
                SELECT bid_id, adjustment_type, reason, source_type, source_id, delta_value_micros
                FROM ad_conversion_adjustment WHERE conversion_event_id = ?
                """, (row, number) -> new Adjustment(row.getObject(1, UUID.class), row.getString(2), row.getString(3),
                row.getString(4), row.getString(5), row.getLong(6)), eventId);
    }

    public long adjustedMicros(String conversionEventId) {
        Long value = jdbc.queryForObject("""
                SELECT COALESCE(sum(delta_value_micros), 0) FROM ad_conversion_adjustment
                WHERE conversion_event_id = ?
                """, Long.class, conversionEventId);
        return value == null ? 0L : value;
    }
}
