package com.atlas.ad;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.ad.AdAdjustmentDataset.Input;
import com.atlas.order.model.OrderRefundPaymentStatus;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** EXP-224: 전체 대조의 복구 한계. 테스트 DB는 유지하고 앱만 교체한다. */
@EnabledIfEnvironmentVariable(named = "ATLAS_1339_RECOVERY", matches = "1")
class AdAdjustmentRecoveryIntegrationTest {
    private static final LocalDate DAY = AdAdjustmentDataset.PAID_AT.atZone(ZoneOffset.UTC).toLocalDate();

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void failedRowsRecoverAfterRestartWithoutDroppingLateCommitsOrReopeningClosedStats() throws Exception {
        try (PostgreSQLContainer postgres = AdAdjustmentDataset.postgres()) {
            postgres.start();
            String original;
            long captured;
            try (var first = AdAdjustmentDataset.recovering(postgres, 3, true)) {
                first.warmUp();
                for (int targets : List.of(2, 3, 4)) checkPageBoundary(first, targets);
                checkProviderLossOwners(first);
                first.seed(0, 8, 1, true);
                List<Input> rows = first.inputs();
                first.complete(rows.getLast());
                assertThat(first.refunds.updatePaymentStatus(rows.get(2).refundId(),
                        OrderRefundPaymentStatus.NOT_APPLICABLE)).isTrue();
                assertThat(first.refunds.updatePaymentStatus(rows.get(3).refundId(),
                        OrderRefundPaymentStatus.UNKNOWN)).isTrue();
                assertThat(first.refunds.updatePaymentStatus(rows.get(4).refundId(),
                        OrderRefundPaymentStatus.FAILED)).isTrue();
                // 전환보다 환불이 먼저 끝난 마지막 예약은 원 전환을 저장한 뒤에만 차감한다.
                assertThat(first.serving.reconcileConversionAdjustments()).isOne();
                assertThat(first.serving.reconcileConversions()).isOne();
                assertThat(first.serving.reconcileConversionAdjustments()).isOne();
                assertThat(first.difference().clean()).isTrue();
                assertThat(first.serving.captureConversionDailySnapshot(DAY)).isOne();
                captured = snapshot(first);
                assertThat(captured).isEqualTo(140_000_000_000L);
                original = first.originalHash();
                injectFailures(first, rows);
            }
            try (var left = AdAdjustmentDataset.recovering(postgres, 3, false);
                    var right = AdAdjustmentDataset.recovering(postgres, 6, false)) {
                // 완료 응답 유실을 가정해 이미 반영한 정상 건도 재조회한다.
                assertThat(race(left, right)).isEqualTo(2);
                assertThat(left.difference().clean()).isTrue();
                reverseCommitOrder(left, right);
                assertThat(left.serving.reconcileConversionAdjustments()).isZero();
                assertThat(left.difference().clean()).isTrue();
                assertThat(left.difference().newRows()).isEqualTo(7);
                assertThat(left.originalHash()).isEqualTo(original);
                assertThat(left.serving.captureConversionDailySnapshot(DAY)).isZero();
                assertThat(snapshot(left)).isEqualTo(captured);
            }
        }
    }

    private static void checkPageBoundary(AdAdjustmentDataset data, int targets) {
        data.transactions.executeWithoutResult(status -> {
            data.seed(0, targets, 2, false);
            List<Input> inputs = data.inputs();
            for (Input input : inputs) data.complete(input);
            assertThat(data.serving.reconcileConversionAdjustments()).isEqualTo(2 * inputs.size());
            assertThat(data.serving.reconcileConversionAdjustments()).isZero();
            assertThat(data.difference().clean()).isTrue();
            status.setRollbackOnly();
        });
    }

    private static void checkProviderLossOwners(AdAdjustmentDataset data) {
        data.transactions.executeWithoutResult(status -> {
            data.seed(0, 2, 1, false);
            // 첫 건은 주문 소유 결제, 두 번째 건은 checkout 소유 결제다. 둘 다 1만 원을 먼저 환불한다.
            data.jdbc.execute("""
                    INSERT INTO campaign(campaign_id,seller_id,sku_id,status,queue_ticket_ttl_seconds,created_at)
                    SELECT campaign_id,seller_id,'exp-a-' || product_id,'OPEN',300,paid_at
                    FROM exp_1339_input WHERE n=1
                    """);
            data.jdbc.execute("""
                    INSERT INTO admission_ticket(ticket_id,campaign_id,seller_id,sku_id,buyer_ref,idempotency_key,
                        sequence,status,created_at,checkout_slot_held)
                    SELECT md5('1339:ticket')::uuid,campaign_id,seller_id,'exp-a-' || product_id,'exp-1',
                           'exp-ticket',1,'CHECKOUT_SUBMITTED',paid_at,false
                    FROM exp_1339_input WHERE n=1
                    """);
            data.jdbc.execute("""
                    UPDATE purchase_order o SET checkout_id=NULL,checkout_key=NULL,order_source='CAMPAIGN',
                        campaign_id=x.campaign_id,ticket_id=md5('1339:ticket')::uuid
                    FROM exp_1339_input x WHERE x.order_id=o.order_id AND x.n=1
                    """);
            data.jdbc.execute("""
                    INSERT INTO payment_attempt(order_id,checkout_id,attempt_id,state,payment_phase,authorization_active,
                        total_won,provider_amount_minor,provider_currency,fx_rate_won_per_usd,fx_rate_source,fx_rate_as_of)
                    SELECT CASE WHEN n=1 THEN order_id END,CASE WHEN n=2 THEN checkout_id END,
                           md5('1339:attempt:' || n)::uuid,'CAPTURED','CAPTURE',false,20000,20000,'USD',1,
                           'TEST',current_date FROM exp_1339_input
                    """);
            data.jdbc.execute("""
                    INSERT INTO payment_provider_adjustment(adjustment_id,kind,provider_resource_id,attempt_id,
                        provider_amount_minor,provider_currency,amount_won,provider_status,status,first_event_id,
                        last_event_id,created_at,updated_at)
                    SELECT md5('1339:loss:' || n)::uuid, CASE WHEN n=1 THEN 'DISPUTE' ELSE 'REVERSAL' END,
                           'loss-' || n,md5('1339:attempt:' || n)::uuid,20000,'USD',20000,'TEST',
                           CASE WHEN n=1 THEN 'HOLD' ELSE 'POSTED' END,'event-' || n,'event-' || n,now(),now()
                    FROM exp_1339_input
                    """);
            for (Input input : data.inputs()) data.complete(input);
            assertThat(data.serving.reconcileConversionAdjustments()).isEqualTo(3);
            assertThat(data.jdbc.queryForObject("""
                    SELECT count(*) FROM ad_conversion_adjustment WHERE source_type='PAYMENT_DISPUTE'
                    """, Long.class)).isZero();
            data.jdbc.update("""
                    UPDATE payment_provider_adjustment SET status='POSTED',updated_at=clock_timestamp()
                    WHERE provider_resource_id='loss-1' AND status='HOLD'
                    """);
            assertThat(data.serving.reconcileConversionAdjustments()).isOne();
            assertThat(data.serving.reconcileConversionAdjustments()).isZero();
            assertThat(data.jdbc.queryForObject("""
                    SELECT count(*) FROM exp_1339_input x JOIN order_item i USING(order_id)
                    JOIN ad_conversion_adjustment a ON a.bid_id=x.bid_id
                    WHERE a.source_type=CASE WHEN n=1 THEN 'PAYMENT_DISPUTE' ELSE 'PAYMENT_REVERSAL' END
                      AND a.source_id=md5('1339:loss:' || n)::uuid || ':' || i.order_item_id
                      AND a.delta_value_micros=-10000000000
                    """, Long.class)).isEqualTo(2L);
            assertThat(data.jdbc.queryForObject("""
                    SELECT count(*) FROM (SELECT bid_id FROM ad_conversion_adjustment GROUP BY bid_id
                        HAVING count(*)=2 AND sum(delta_value_micros)=-20000000000) settled
                    """, Long.class)).isEqualTo(2L);
            status.setRollbackOnly();
        });
    }

    private static long snapshot(AdAdjustmentDataset data) {
        return data.jdbc.queryForObject("""
                SELECT net_value_micros FROM ad_conversion_daily_snapshot WHERE snapshot_date = ?
                """, Long.class, DAY);
    }

    private static void injectFailures(AdAdjustmentDataset data, List<Input> rows) throws Exception {
        data.jdbc.execute("CREATE TABLE exp_1339_fault(bid_id uuid PRIMARY KEY, enabled boolean)");
        data.jdbc.update("INSERT INTO exp_1339_fault VALUES (?, true)", rows.get(1).bidId());
        data.jdbc.execute("""
                CREATE FUNCTION exp_1339_fail() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF EXISTS (SELECT 1 FROM exp_1339_fault WHERE bid_id=NEW.bid_id AND enabled) THEN
                        RAISE EXCEPTION 'EXP-224: after insert';
                    END IF;
                    RETURN NEW;
                END; $$
                """);
        data.jdbc.execute("""
                CREATE TRIGGER exp_1339_inject AFTER INSERT ON ad_conversion_adjustment
                FOR EACH ROW EXECUTE FUNCTION exp_1339_fail()
                """);
        data.complete(rows.getFirst());
        data.complete(rows.get(1));
        data.complete(rows.get(5));
        try (Connection blocker = data.jdbc.getDataSource().getConnection();
                PreparedStatement lock = blocker.prepareStatement(
                        "SELECT bid_id FROM ad_bid_reservation WHERE bid_id = ? FOR UPDATE")) {
            blocker.setAutoCommit(false);
            lock.setObject(1, rows.getFirst().bidId());
            try (var result = lock.executeQuery()) {
                assertThat(result.next()).isTrue();
            }
            try {
                // 첫 행은 500ms 잠금 제한, 두 번째 행은 INSERT 직후 실패. 뒤쪽 정상 행만 커밋.
                assertThat(data.serving.reconcileConversionAdjustments()).isOne();
                assertThat(data.difference().missing()).isEqualTo(2);
                assertThat(data.serving.reconcileConversionAdjustments()).isZero();
                assertThat(data.meters.get("atlas.ad.conversion.adjustment.failed").counter().count()).isEqualTo(4);
            } finally {
                blocker.rollback();
            }
        }
        data.jdbc.update("UPDATE exp_1339_fault SET enabled = false WHERE enabled");
    }

    private static int race(AdAdjustmentDataset left, AdAdjustmentDataset right) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(() -> {
                start.await();
                return left.serving.reconcileConversionAdjustments();
            });
            var b = workers.submit(() -> {
                start.await();
                return right.serving.reconcileConversionAdjustments();
            });
            start.countDown();
            return a.get(20, TimeUnit.SECONDS) + b.get(20, TimeUnit.SECONDS);
        }
    }

    private static void reverseCommitOrder(AdAdjustmentDataset left, AdAdjustmentDataset right) throws Exception {
        List<Input> rows = left.inputs();
        try (Connection slow = left.jdbc.getDataSource().getConnection();
                PreparedStatement change = slow.prepareStatement("""
                        UPDATE order_refund_request SET payment_refund_status='COMPLETED'
                        WHERE refund_id=? AND payment_refund_status='UNKNOWN'
                        """)) {
            slow.setAutoCommit(false);
            change.setObject(1, rows.get(3).refundId());
            assertThat(change.executeUpdate()).isOne();
            right.complete(rows.get(6));
            assertThat(right.serving.reconcileConversionAdjustments()).isOne();
            // 5초의 최근 재조회 구간보다 오래 열린 트랜잭션도 다음 전체 순회에서 발견해야 한다.
            Thread.sleep(5100);
            slow.commit();
        }
        assertThat(left.serving.reconcileConversionAdjustments()).isOne();
    }
}
