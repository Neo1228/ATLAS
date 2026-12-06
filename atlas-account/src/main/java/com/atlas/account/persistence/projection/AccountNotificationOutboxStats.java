package com.atlas.account.persistence.projection;

/** pg_stat_user_tables에서 읽은 알림 outbox dead/live tuple. */
public record AccountNotificationOutboxStats(long deadTuples, long liveTuples) {
}
