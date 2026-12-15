package com.atlas.order.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** finalizer가 오래된 checkout 하나에 매 poll 매달리지 않도록 SKIP LOCKED lease를 잡는다. */
@Repository
public class CheckoutFinalizerLeaseRepository {
    private final JdbcTemplate jdbc;

    public CheckoutFinalizerLeaseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public List<UUID> claim(String state, int limit, Instant now, Instant leaseUntil, UUID owner) {
        return jdbc.query("""
                WITH due AS (
                    SELECT checkout_id
                    FROM buyer_checkout
                    WHERE state = ?
                      AND (finalizer_lease_until IS NULL OR finalizer_lease_until <= ?)
                    ORDER BY created_at, checkout_id
                    LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE buyer_checkout checkout
                SET finalizer_lease_owner = ?, finalizer_lease_until = ?
                FROM due
                WHERE checkout.checkout_id = due.checkout_id
                RETURNING checkout.checkout_id
                """, (resultSet, rowNum) -> resultSet.getObject("checkout_id", UUID.class),
                state, Timestamp.from(now), limit, owner, Timestamp.from(leaseUntil));
    }

    /**
     * 같은 transaction 안에서 checkout 행을 잠근 뒤 호출한다. lease 만료 뒤 새 owner가 인계했는지
     * 확인해, 늦은 owner가 상태를 덮어쓰지 못하게 한다.
     */
    @Transactional(readOnly = true)
    public boolean holds(UUID checkoutId, UUID owner) {
        if (checkoutId == null || owner == null) return false;
        Boolean held = jdbc.queryForObject("""
                SELECT finalizer_lease_owner = ?
                   AND finalizer_lease_until > clock_timestamp()
                FROM buyer_checkout
                WHERE checkout_id = ?
                """, Boolean.class, owner, checkoutId);
        return Boolean.TRUE.equals(held);
    }

    @Transactional
    public void release(UUID checkoutId, UUID owner) {
        jdbc.update("""
                UPDATE buyer_checkout
                SET finalizer_lease_owner = NULL, finalizer_lease_until = NULL
                WHERE checkout_id = ? AND finalizer_lease_owner = ?
                """, checkoutId, owner);
    }
}
