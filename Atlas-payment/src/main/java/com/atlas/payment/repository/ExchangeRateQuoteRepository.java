package com.atlas.payment.repository;

import com.atlas.payment.persistence.projection.SharedExchangeRateQuote;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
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

    public Instant databaseNow() {
        return jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
    }

    /** 외부 조회가 끝난 시각을 미리 바인딩한다. 행 잠금 대기는 성공 시각에 포함하지 않는다. */
    public int saveSuccess(BigDecimal wonPerUsd, String source, LocalDate asOfDate, Instant fetchedAt,
            Instant observedFetchedAt) {
        Timestamp received = Timestamp.from(fetchedAt);
        if (observedFetchedAt == null) {
            return jdbc.update("""
                    INSERT INTO payment_fx_quote(id, won_per_usd, source, as_of_date, fetched_at, retry_not_before, updated_at)
                    VALUES (1, ?, ?, ?, ?, NULL, clock_timestamp())
                    ON CONFLICT (id) DO NOTHING
                    """, wonPerUsd, source, Date.valueOf(asOfDate), received);
        }
        return jdbc.update("""
                UPDATE payment_fx_quote
                SET won_per_usd = ?, source = ?, as_of_date = ?, fetched_at = ?,
                    retry_not_before = NULL, updated_at = clock_timestamp()
                WHERE id = 1 AND fetched_at = ? AND fetched_at < ?
                """, wonPerUsd, source, Date.valueOf(asOfDate), received, Timestamp.from(observedFetchedAt), received);
    }

    /** 조회 도중 다른 노드가 성공했다면 새 세대의 재시도를 늦추지 않는다. */
    public int saveFailure(Duration backoff, Instant observedFetchedAt) {
        return jdbc.update("""
                UPDATE payment_fx_quote
                SET retry_not_before = clock_timestamp() + (? * interval '1 millisecond'),
                    updated_at = clock_timestamp()
                WHERE id = 1 AND fetched_at = ?
                """, backoff.toMillis(), Timestamp.from(observedFetchedAt));
    }

    /** 테스트가 공유 캐시 상태를 비울 때만 쓴다. */
    public void clear() {
        jdbc.update("DELETE FROM payment_fx_quote WHERE id = 1");
    }
}
