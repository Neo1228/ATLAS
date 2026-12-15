package com.atlas.payment.repository;

import com.atlas.payment.persistence.projection.SharedExchangeRateQuote;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** replica 간 공유 환율 캐시 한 행. 시각은 DB clock_timestamp()로 기록·판정해 노드 시계 차이를 피한다. */
@Repository
public class ExchangeRateQuoteRepository {
    private final JdbcTemplate jdbc;

    public ExchangeRateQuoteRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<SharedExchangeRateQuote> find() {
        return jdbc.query("""
                SELECT won_per_usd, source, as_of_date, fetched_at, retry_not_before, clock_timestamp() AS db_now
                FROM payment_fx_quote WHERE id = 1
                """, resultSet -> {
            if (!resultSet.next()) return Optional.empty();
            Timestamp retry = resultSet.getTimestamp("retry_not_before");
            return Optional.of(new SharedExchangeRateQuote(
                    resultSet.getBigDecimal("won_per_usd"), resultSet.getString("source"),
                    resultSet.getDate("as_of_date").toLocalDate(),
                    resultSet.getTimestamp("fetched_at").toInstant(),
                    retry == null ? null : retry.toInstant(),
                    resultSet.getTimestamp("db_now").toInstant()));
        });
    }

    public void saveSuccess(java.math.BigDecimal wonPerUsd, String source, java.time.LocalDate asOfDate) {
        jdbc.update("""
                INSERT INTO payment_fx_quote(id, won_per_usd, source, as_of_date, fetched_at, retry_not_before, updated_at)
                VALUES (1, ?, ?, ?, clock_timestamp(), NULL, clock_timestamp())
                ON CONFLICT (id) DO UPDATE SET
                    won_per_usd = EXCLUDED.won_per_usd,
                    source = EXCLUDED.source,
                    as_of_date = EXCLUDED.as_of_date,
                    fetched_at = clock_timestamp(),
                    retry_not_before = NULL,
                    updated_at = clock_timestamp()
                """, wonPerUsd, source, Date.valueOf(asOfDate));
    }

    /** 테스트가 공유 캐시 상태를 비울 때만 쓴다. */
    public void clear() {
        jdbc.update("DELETE FROM payment_fx_quote WHERE id = 1");
    }

    /** cold cache 실패에는 row가 없을 수 있으므로 update 0행을 허용한다. */
    public void saveFailure(Duration backoff) {
        jdbc.update("""
                UPDATE payment_fx_quote
                SET retry_not_before = clock_timestamp() + (? * interval '1 millisecond'),
                    updated_at = clock_timestamp()
                WHERE id = 1
                """, Math.max(0, backoff.toMillis()));
    }
}
