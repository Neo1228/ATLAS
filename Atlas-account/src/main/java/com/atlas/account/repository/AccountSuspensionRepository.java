package com.atlas.account.repository;

import com.atlas.account.model.AccountSuspensionActionType;
import com.atlas.account.persistence.projection.AccountProjections.AccountSuspensionAction;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 운영자 계정 정지 상태와 그 감사 기록을 다룹니다.
 *
 * <p>본인 폐쇄({@code AccountRepository#closeAccount})와 분리합니다. 폐쇄는 이용자
 * 의사에 따른 단방향 전이이고, 정지는 운영 판단이라 해제될 수 있습니다. 같은
 * {@code status} 컬럼을 쓰지만 근거와 책임이 달라 감사를 따로 남깁니다.
 */
@Repository
public class AccountSuspensionRepository {
    private final JdbcTemplate jdbc;

    public AccountSuspensionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 대상 계정이 존재하는지 확인합니다. 없는 계정은 404 로 응답해야 한다. */
    public boolean accountExists(UUID accountId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM user_account WHERE account_id = ?)", Boolean.class, accountId));
    }

    /** 같은 key로 이미 남긴 감사 기록. 있으면 그 요청은 처리된 것이므로 상태를 다시 바꾸지 않는다. */
    public Optional<AccountSuspensionAction> findAction(UUID accountId, String idempotencyKey) {
        return jdbc.query("""
                SELECT action, idempotency_key, actor, reason, created_at
                FROM account_suspension_action
                WHERE account_id = ? AND idempotency_key = ?
                """, (rs, row) -> new AccountSuspensionAction(
                AccountSuspensionActionType.valueOf(rs.getString("action")),
                rs.getString("idempotency_key"),
                rs.getString("actor"),
                rs.getString("reason"),
                rs.getTimestamp("created_at").toInstant()), accountId, idempotencyKey).stream().findFirst();
    }

    /**
     * 요청 하나를 감사 기록으로 선점합니다.
     *
     * <p>상태를 바꾸기 전에 부르는 이유: 같은 key의 경쟁 요청이 unique 위반으로 실패(500)하는 대신, 커밋된 행을 읽어
     * 자기 요청의 재시도인지 판단하게 한다. {@code ON CONFLICT DO NOTHING}은 경쟁 트랜잭션이 커밋될 때까지 기다린 뒤
     * 0을 돌려주므로, 두 요청의 결과는 항상 한 건이다.
     *
     * @return 이 호출이 key를 차지했으면 {@code true}. 이미 같은 key가 있으면 {@code false}
     */
    public boolean recordAction(UUID accountId, AccountSuspensionActionType action, String idempotencyKey,
            String actor, String reason, Instant now) {
        return jdbc.update("""
                INSERT INTO account_suspension_action (
                    suspension_action_id, account_id, action, idempotency_key, actor, reason, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (account_id, idempotency_key) DO NOTHING
                """, UUID.randomUUID(), accountId, action.name(), idempotencyKey, actor, reason,
                Timestamp.from(now)) == 1;
    }

    /** 계정 상태를 바꿉니다. 이미 그 상태였거나 폐쇄된 계정이면 {@code false}입니다. */
    public boolean applyStatus(UUID accountId, AccountSuspensionActionType action, Instant now) {
        boolean suspend = action == AccountSuspensionActionType.SUSPEND;
        return jdbc.update("""
                UPDATE user_account SET status = ?, updated_at = ?
                WHERE account_id = ? AND status = ? AND closed_at IS NULL
                """, suspend ? "DISABLED" : "ACTIVE", Timestamp.from(now), accountId,
                suspend ? "ACTIVE" : "DISABLED") > 0;
    }

    /** 한 계정의 감사 기록을 최신순으로 돌려줍니다. 운영 확인용입니다. */
    public List<AccountSuspensionAction> history(UUID accountId, int limit) {
        return jdbc.query("""
                SELECT action, idempotency_key, actor, reason, created_at
                FROM account_suspension_action
                WHERE account_id = ?
                ORDER BY created_at DESC
                LIMIT ?
                """, (rs, row) -> new AccountSuspensionAction(
                AccountSuspensionActionType.valueOf(rs.getString("action")),
                rs.getString("idempotency_key"),
                rs.getString("actor"),
                rs.getString("reason"),
                rs.getTimestamp("created_at").toInstant()), accountId, limit);
    }
}
