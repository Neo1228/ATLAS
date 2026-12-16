package com.atlas.payment;

import static com.atlas.payment.BillingRecoveryTimeline.row;

import com.atlas.payment.BillingRecoveryFixtures.Approval;
import com.atlas.payment.BillingRecoveryTimeline.Seen;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

/** 마감 C 뒤에 읽어도 늦게 도착한 성공을 마감 전 성공으로 소급하지 않는다. */
final class BillingRecoveryAudit {
    record Expected(UUID id, Instant start, Instant due, long amount, int failures) {
        static Expected read(JdbcTemplate jdbc, UUID id) {
            return jdbc.queryForObject("""
                    SELECT current_period_start, next_billing_at, unit_amount_won * quantity AS amount,
                           failed_payment_count FROM subscription WHERE subscription_id=?
                    """, (rs, index) -> new Expected(id, instant(rs, "current_period_start"),
                            instant(rs, "next_billing_at"), rs.getLong("amount"), rs.getInt("failed_payment_count")), id);
        }
    }

    private final JdbcTemplate reader;
    private final Instant cutoff;
    private final List<Expected> expected;
    private final List<Approval> approvals;
    private final Map<UUID, Integer> ordinals = new HashMap<>();
    private final Map<UUID, Seen> seen = new HashMap<>();
    private final List<String> failures = new ArrayList<>();
    private final List<String> invalid = new ArrayList<>();

    BillingRecoveryAudit(JdbcTemplate reader, Instant cutoff, List<Expected> expected, List<Approval> approvals) {
        this.reader = reader;
        this.cutoff = cutoff;
        this.expected = List.copyOf(expected);
        this.approvals = List.copyOf(approvals);
        for (int i = 0; i < expected.size(); i++) ordinals.put(expected.get(i).id(), i + 1);
    }

    Map<UUID, Integer> ordinals() { return ordinals; }
    Map<UUID, Seen> seen() { return seen; }
    List<String> failures() { return failures; }
    List<String> invalid() { return invalid; }

    void invoices(Path out, Instant relativeCutoff) throws IOException {
        String template = new ClassPathResource("billing-isolation/audit.sql").getContentAsString(StandardCharsets.UTF_8);
        String args = "(?::uuid,?::timestamptz,?::timestamptz,?::bigint,?::integer,?::timestamptz)";
        String sql = template.replace("/*bindings*/", String.join(",", Collections.nCopies(expected.size(), args)));
        List<Object> parameters = new ArrayList<>();
        for (Expected e : expected) {
            Collections.addAll(parameters, e.id(), Timestamp.from(e.start()), Timestamp.from(e.due()),
                    e.amount(), e.failures(), Timestamp.from(cutoff));
        }
        List<String> rows = new ArrayList<>();
        rows.add("ordinal,subscription_id,period_start,due,total,by_cutoff,by_relative,model,commit,seen,expected_amount_won,amount_won,correct");
        reader.query(sql, rs -> {
            UUID id = rs.getObject("subscription_id", UUID.class);
            int ordinal = ordinals.get(id);
            Expected e = expected.get(ordinal - 1);
            Seen first = seen.get(id);
            Instant commit = instant(rs, "commit_time");
            Instant model = instant(rs, "model_time");
            int total = rs.getInt("total");
            int byCutoff = rs.getInt("by_cutoff");
            int byRelative = commit != null && relativeCutoff != null && !commit.isAfter(relativeCutoff) ? 1 : 0;
            boolean correct = total == 1 && rs.getBoolean("correct") && rs.getBoolean("advanced_once")
                    && rs.getBoolean("failures_preserved") && "ACTIVE".equals(rs.getString("subscription_status"));
            if (!correct || (commit != null && byCutoff != 1)) failures.add("invoice-" + ordinal);
            if (total > 0 && (first == null || !first.xid().equals(rs.getString("invoice_xid"))
                    || commit == null || model == null || commit.isBefore(model)
                    || first.at().isBefore(commit))) invalid.add("timeline-" + ordinal);
            rows.add(row(ordinal, id, e.start(), e.due(), total, byCutoff, byRelative, model, commit,
                    first == null ? null : first.at(), rs.getLong("amount"), rs.getObject("amount_won"), correct));
        }, parameters.toArray());
        if (rows.size() != 26) invalid.add("invoice-count");
        Files.write(out.resolve("billing.csv"), rows, StandardOpenOption.CREATE_NEW);
    }

    void jobs(Path out, Instant relativeCutoff, Map<String, Integer> before, Map<String, Integer> after)
            throws IOException {
        List<String> rows = new ArrayList<>();
        rows.add("ordinal,attempt_id,job,stage,payment,checkout,order_state,available,reserved,claimed,"
                + "journals,attempt_count,last_attempt,available_at,commit,by_cutoff,by_relative,gets,correct");
        for (int i = 0; i < approvals.size(); i++) {
            Approval a = approvals.get(i);
            int ordinal = i + 1;
            int gets = after.getOrDefault(a.route(), 0) - before.getOrDefault(a.route(), 0);
            if (gets == 0) invalid.add("missing-get-" + ordinal);
            if (gets > 1) failures.add("repeated-get-" + ordinal);
            reader.query("""
                    SELECT j.status, j.work_stage, j.attempt_count, j.last_attempt_at, j.available_at,
                           pg_xact_commit_timestamp(j.xmin) AS commit_time,
                           a.state AS payment, a.authorization_active, a.provider_capture_id,
                           c.state AS checkout, o.state AS order_state,
                           (SELECT count(*) FROM settlement_journal s WHERE s.checkout_id=c.checkout_id
                              OR s.source_attempt_id=a.attempt_id OR s.source_order_id=o.order_id) AS journals,
                           p.available, p.reserved, p.claimed
                    FROM (VALUES (?::uuid,?::uuid,?::uuid)) AS input(attempt_id,checkout_id,order_id)
                    LEFT JOIN payment_attempt a ON a.attempt_id=input.attempt_id AND a.checkout_id=input.checkout_id
                    LEFT JOIN payment_recovery_job j ON j.payment_attempt_id=a.attempt_id
                    LEFT JOIN buyer_checkout c ON c.checkout_id=input.checkout_id
                    LEFT JOIN purchase_order o ON o.order_id=input.order_id AND o.checkout_id=c.checkout_id
                    LEFT JOIN LATERAL (
                        SELECT sum(available) AS available, sum(reserved) AS reserved, sum(claimed) AS claimed
                        FROM inventory_pool WHERE seller_id=? AND sku_id=?
                    ) p ON true
                    """, rs -> {
                Instant commit = instant(rs, "commit_time");
                boolean completed = "COMPLETED".equals(rs.getString("status"));
                boolean byCutoff = completed && commit != null && !commit.isAfter(cutoff);
                boolean byRelative = completed && commit != null && relativeCutoff != null
                        && !commit.isAfter(relativeCutoff);
                boolean correct = completed && "APPLY".equals(rs.getString("work_stage"))
                        && "VOIDED".equals(rs.getString("payment"))
                        && !rs.getBoolean("authorization_active") && rs.getString("provider_capture_id") == null
                        && "FAILED".equals(rs.getString("checkout")) && "FAILED".equals(rs.getString("order_state"))
                        && rs.getInt("available") == 1 && rs.getInt("reserved") == 0 && rs.getInt("claimed") == 0
                        && rs.getInt("journals") == 0;
                if (completed && commit == null) invalid.add("job-time-" + ordinal);
                if (!correct || (commit != null && !byCutoff)) failures.add("recovery-" + ordinal);
                rows.add(row(ordinal, a.attempt(), rs.getString("status"), rs.getString("work_stage"),
                        rs.getString("payment"), rs.getString("checkout"), rs.getString("order_state"),
                        rs.getObject("available"), rs.getObject("reserved"), rs.getObject("claimed"),
                        rs.getInt("journals"), rs.getObject("attempt_count"), instant(rs, "last_attempt_at"),
                        instant(rs, "available_at"), commit, byCutoff, byRelative, gets, correct));
            }, a.attempt(), a.checkout(), a.order(), a.seller(), a.sku());
        }
        if (rows.size() != 9) invalid.add("recovery-count");
        Files.write(out.resolve("recovery.csv"), rows, StandardOpenOption.CREATE_NEW);
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
