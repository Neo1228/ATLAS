package com.atlas.ad;

import com.atlas.ad.AdAdjustmentDataset.Input;
import com.atlas.ad.service.AdServingService;
import com.atlas.application.service.AdConversionScheduler;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** EXP-224 개방형 입력. 다음 요청의 도착 시각은 이전 요청의 처리 시간과 무관하다. */
final class AdAdjustmentTraffic {
    private static final long FOLLOW_UP = TimeUnit.SECONDS.toNanos(300);
    private final AdAdjustmentDataset data;
    private final AdAdjustmentTelemetry telemetry;
    private final List<Arrival> arrivals;
    private final String phase;
    private final long interval;
    private final CountDownLatch firstReturn = new CountDownLatch(1);
    private final CountDownLatch stop = new CountDownLatch(1);
    private long origin;
    private long stoppedAt;

    AdAdjustmentTraffic(AdAdjustmentDataset data, AdAdjustmentTelemetry telemetry, String phase, String load) {
        this.data = data;
        this.telemetry = telemetry;
        this.phase = phase;
        interval = switch (load) {
            case "steady-one" -> 50_000_000L;
            case "steady-two" -> 100_000_000L;
            default -> 0;
        };
        arrivals = "idle".equals(load) ? List.of() : data.inputs().stream().map(Arrival::new).toList();
    }

    private static final class Arrival {
        final Input input;
        long due;
        long start;
        long beforeCommit;
        long returned;
        String result = "pending";
        volatile boolean done;
        Timestamp source;
        Timestamp applied;
        Timestamp observed;
        long previousMiss;
        long pollStart;
        long pollEnd;
        boolean visible;

        Arrival(Input input) {
            this.input = input;
        }
    }

    void run() throws Exception {
        boolean direct = "adjustment".equals(phase) || "observer-off".equals(phase);
        boolean after = "after".equals(phase) && !arrivals.isEmpty();
        AdServingService serving = telemetry.timed(data.serving);
        var job = new AdConversionScheduler(serving, data.dailyClose, data.meters, data.clock);
        try (Connection observer = data.jdbc.getDataSource().getConnection();
                var producers = Executors.newFixedThreadPool(8);
                var runners = Executors.newFixedThreadPool(2)) {
            JdbcTemplate reader = new JdbcTemplate(new SingleConnectionDataSource(observer, true));
            origin = System.nanoTime();
            telemetry.start(origin);
            var writer = runners.submit(() -> {
                if (after && !telemetry.firstPage.await(120, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("첫 보정 페이지 조회 시간 초과");
                }
                submit(producers);
                return null;
            });
            try {
                if (!after) {
                    if (interval == 0) writer.get(120, TimeUnit.SECONDS);
                    else if (!firstReturn.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("원천 응답 없음");
                }
                var scanner = runners.submit(() -> {
                    long due = System.nanoTime();
                    do {
                        telemetry.nextCycle(due);
                        if ("busy".equals(phase)) {
                            // 같은 작업자에서 만료 작업과 2초짜리 선행 작업이 점유한 시간을 분리한다.
                            data.serving.expireDue();
                            Thread.sleep(2000);
                        }
                        if (direct) serving.reconcileConversionAdjustments();
                        else job.reconcile();
                        if (direct || arrivals.isEmpty()) break;
                        due = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    } while (!stop.await(30, TimeUnit.SECONDS));
                    return null;
                });
                try {
                    if ("observer-off".equals(phase)) {
                        scanner.get(1, TimeUnit.HOURS);
                        observe(reader, Long.MAX_VALUE);
                    } else {
                        monitor(reader, writer, scanner, direct);
                    }
                    stoppedAt = System.nanoTime() - origin;
                } finally {
                    stop.countDown();
                }
                writer.get(30, TimeUnit.SECONDS);
                scanner.get(1, TimeUnit.HOURS);
            } finally {
                stop.countDown();
                runners.shutdownNow();
                producers.shutdownNow();
            }
        }
    }

    private void submit(ExecutorService producers) throws Exception {
        long base = System.nanoTime();
        List<Future<?>> results = new ArrayList<>();
        for (int i = 0; i < arrivals.size(); i++) {
            Arrival arrival = arrivals.get(i);
            arrival.due = base + interval * i;
            TimeUnit.NANOSECONDS.sleep(Math.max(0, arrival.due - System.nanoTime()));
            results.add(producers.submit(() -> publish(arrival)));
        }
        for (Future<?> result : results) result.get(30, TimeUnit.SECONDS);
    }

    private void publish(Arrival arrival) {
        arrival.start = System.nanoTime();
        try {
            data.transactions.executeWithoutResult(status -> {
                data.complete(arrival.input);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                        arrival.beforeCommit = System.nanoTime();
                    }
                });
            });
            arrival.result = "committed";
        } catch (RuntimeException error) {
            // 응답 유실과 미커밋을 혼동하지 않도록 실패 건도 원천 테이블에서 다시 읽는다.
            arrival.result = error.getClass().getSimpleName();
        } finally {
            arrival.returned = System.nanoTime();
            arrival.done = true;
            firstReturn.countDown();
        }
    }

    private void monitor(JdbcTemplate reader, Future<?> writer, Future<?> scanner, boolean direct) throws Exception {
        long nextSample = 0;
        long end = Long.MAX_VALUE;
        while (true) {
            long start = System.nanoTime();
            if (start - origin > TimeUnit.HOURS.toNanos(1)) {
                throw new IllegalStateException("관측 작업 1시간 초과: 판정 대상에서 제외");
            }
            if (writer.isDone()) {
                writer.get();
                end = arrivals.stream().mapToLong(a -> a.returned).max().orElse(start) + FOLLOW_UP;
            }
            boolean scanned = scanner.isDone();
            if (scanned) scanner.get();
            if (start >= end) break;
            observe(reader, end);
            if (start >= nextSample) {
                telemetry.sample(reader);
                nextSample = start + TimeUnit.SECONDS.toNanos(1);
            }
            if (writer.isDone() && ((arrivals.isEmpty() || direct) ? scanned
                    : arrivals.stream().allMatch(a -> a.visible))) break;
            TimeUnit.NANOSECONDS.sleep(Math.max(0, start + 100_000_000L - System.nanoTime()));
        }
    }

    /** 별도 연결에서 아직 보이지 않은 출처만 읽는다. 두 항목은 둘 다 보여야 한 환불의 완료다. */
    private void observe(JdbcTemplate reader, long end) {
        Map<Integer, Arrival> pending = arrivals.stream().filter(a -> a.done && !a.visible)
                .collect(Collectors.toMap(a -> a.input.n(), a -> a));
        if (pending.isEmpty()) return;
        String keys = pending.keySet().stream().map(Object::toString).collect(Collectors.joining(",", "{", "}"));
        List<Arrival> observed = new ArrayList<>();
        long start = System.nanoTime();
        reader.query("""
                SELECT x.n, max(pg_xact_commit_timestamp(r.xmin)), count(a.adjustment_id) AS seen,
                       CASE WHEN count(pg_xact_commit_timestamp(a.xmin))=x.width
                            THEN max(pg_xact_commit_timestamp(a.xmin)) END, clock_timestamp()
                FROM exp_1339_input x JOIN order_refund_request r USING(refund_id)
                JOIN order_refund_request_item i USING(refund_id)
                LEFT JOIN ad_conversion_adjustment a ON a.conversion_event_id='order-paid:' || x.bid_id
                   AND a.source_type='ORDER_REFUND' AND a.source_id=x.refund_id || ':' || i.order_item_id
                WHERE x.n=ANY(CAST(? AS int[])) AND r.payment_refund_status='COMPLETED'
                GROUP BY x.n,x.width
                """, (RowCallbackHandler) row -> {
                    Arrival arrival = pending.get(row.getInt(1));
                    arrival.source = row.getTimestamp(2);
                    if (row.getInt(3) == arrival.input.width()) {
                        arrival.applied = row.getTimestamp(4);
                        arrival.observed = row.getTimestamp(5);
                        arrival.pollStart = start;
                        observed.add(arrival);
                    }
                }, keys);
        long finish = System.nanoTime();
        for (Arrival arrival : observed) {
            arrival.pollEnd = finish;
            arrival.visible = finish <= end;
        }
        for (Arrival arrival : pending.values()) {
            if (!arrival.visible && arrival.pollEnd == 0) arrival.previousMiss = start;
        }
    }

    long stoppedAt() {
        return stoppedAt;
    }

    List<String> inputs() {
        List<String> lines = new ArrayList<>();
        lines.add("n,width,due_ns,start_ns,before_commit_ns,returned_ns,result");
        for (Arrival a : arrivals) {
            lines.add(a.input.n() + "," + a.input.width() + "," + offset(a.due) + "," + offset(a.start)
                    + "," + offset(a.beforeCommit) + "," + offset(a.returned) + "," + a.result);
        }
        return lines;
    }

    List<String> commits() {
        List<String> lines = new ArrayList<>();
        lines.add("n,refund_commit,adjustment_commit,observed,previous_miss_ns,poll_start_ns,poll_end_ns,visible");
        for (Arrival a : arrivals) {
            lines.add(a.input.n() + "," + instant(a.source) + "," + instant(a.applied) + "," + instant(a.observed)
                    + "," + offset(a.previousMiss) + "," + offset(a.pollStart) + "," + offset(a.pollEnd)
                    + "," + a.visible);
        }
        return lines;
    }

    private String offset(long time) {
        return time == 0 ? "" : Long.toString(time - origin);
    }

    private static String instant(Timestamp value) {
        return value == null ? "" : value.toInstant().toString();
    }
}
