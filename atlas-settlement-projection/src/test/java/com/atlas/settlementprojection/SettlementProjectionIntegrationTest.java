package com.atlas.settlementprojection;

import static com.atlas.settlementprojection.ProjectionFixtures.SELLER_A;
import static com.atlas.settlementprojection.ProjectionFixtures.SELLER_B;
import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.settlementprojection.model.LedgerEventMessage;
import com.atlas.settlementprojection.repository.SettlementProjectionRepository;
import com.atlas.settlementprojection.service.SettlementProjectionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 투영이 지켜야 할 돈 불변식: 같은 이벤트가 두 번 와도, 순서가 뒤집혀도 잔액과 합계가 한 번 적용한 값과 같고, 대사 값이
 * 어긋나면 drift 로 남는다.
 */
@Testcontainers
class SettlementProjectionIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6");

    /** 원본 쪽 대사 hash 식과 같은 입력의 기대값. atlas-application 의 SettlementEntryEventIntegrationTest 가 같은 값을 단언한다. */
    static final long GOLDEN_ENTRY_HASH = 6_142_108_825_879_956_390L;

    @Test
    void duplicateDeliveryChangesNothingAndIsCounted() {
        Fixture fixture = new Fixture();
        List<LedgerEventMessage.Entry> entries = ProjectionFixtures.captureEntries(6);
        fixture.service.process(new ArrayList<>(entries));
        Map<String, Object> once = fixture.state();

        fixture.service.process(new ArrayList<>(entries));

        assertThat(fixture.state()).as("두 번째 전달은 상태를 바꾸지 않는다").isEqualTo(once);
        assertThat(fixture.meters.counter("atlas.settlement.projection.entries.duplicate").count())
                .isEqualTo(entries.size());
        assertThat(fixture.meters.counter("atlas.settlement.projection.entries.applied").count())
                .isEqualTo(entries.size());
    }

    @Test
    void reversedAndInterleavedDeliveryEndsInTheSameStateAsInOrderDelivery() {
        List<LedgerEventMessage.Entry> entries = ProjectionFixtures.captureEntries(8);
        Fixture inOrder = new Fixture();
        inOrder.service.process(new ArrayList<>(entries));

        Fixture reversed = new Fixture();
        List<LedgerEventMessage.Entry> backwards = new ArrayList<>(entries);
        Collections.reverse(backwards);
        // 한 묶음에 뒤집힌 순서, 다음 묶음에 앞부분 재전달을 섞는다.
        reversed.service.process(new ArrayList<>(backwards.subList(0, 20)));
        reversed.service.process(new ArrayList<>(backwards.subList(10, backwards.size())));

        assertThat(reversed.state()).isEqualTo(inOrder.state());
        assertThat(reversed.balance(SELLER_A).lastEventSeq()).as("워터마크는 가장 큰 순번에서 줄지 않는다")
                .isEqualTo(entries.stream().filter(e -> e.sellerId().equals(SELLER_A))
                        .mapToLong(LedgerEventMessage.Entry::eventSeq).max().orElseThrow());
    }

    @Test
    void balanceEqualsTheSignedSumOfTheAppliedEntries() {
        Fixture fixture = new Fixture();
        List<LedgerEventMessage.Entry> entries = ProjectionFixtures.captureEntries(4);
        fixture.service.process(new ArrayList<>(entries));

        long payable = entries.stream().filter(e -> e.sellerId().equals(SELLER_A))
                .filter(e -> e.accountCode().equals("SELLER_PAYABLE")).mapToLong(LedgerEventMessage.Entry::amountWon).sum();
        assertThat(fixture.balance(SELLER_A).payableWon()).isEqualTo(payable);
        assertThat(fixture.balance(SELLER_A).reserveWon() + fixture.balance(SELLER_A).feeWon()
                + fixture.balance(SELLER_A).payableWon()).as("분개 균형: 대변 합 = 지급 가능 + 수수료 + 보류")
                .isEqualTo(entries.stream().filter(e -> e.sellerId().equals(SELLER_A))
                        .filter(e -> e.accountCode().equals("PSP_CLEARING")).mapToLong(LedgerEventMessage.Entry::amountWon).sum());
    }

    @Test
    void checksumMatchesWhenEveryEntryIsAppliedAndRecordsDriftWhenOneIsMissing() {
        Fixture fixture = new Fixture();
        List<LedgerEventMessage.Entry> entries = ProjectionFixtures.captureEntries(4);
        List<LedgerEventMessage> stream = new ArrayList<>(entries);
        stream.add(fixture.sourceChecksum(entries, SELLER_A));
        stream.add(fixture.sourceChecksum(entries, SELLER_B));
        fixture.service.process(stream);
        assertThat(fixture.drifts()).as("모두 적용되면 대사 값이 같다").isZero();
        assertThat(fixture.meters.counter("atlas.settlement.projection.checksum.match").count()).isEqualTo(2.0);

        // 투영 쪽에서 항목 하나가 사라진 상황(소비자 버그, 수동 변경)
        fixture.jdbc.update("DELETE FROM settlement_projection_entry WHERE ledger_entry_id = ?",
                entries.get(1).ledgerEntryId());
        fixture.service.process(new ArrayList<>(List.of(fixture.sourceChecksum(entries, SELLER_A))));

        assertThat(fixture.drifts()).as("사라진 항목 1건을 drift 로 남긴다").isEqualTo(1);
        Map<String, Object> drift = fixture.jdbc.queryForMap(
                "SELECT source_count, projected_count FROM settlement_projection_drift");
        assertThat(drift.get("source_count")).isEqualTo(8L);
        assertThat(drift.get("projected_count")).isEqualTo(7L);
    }

    @Test
    void checksumHashFormulaKeepsTheGoldenValue() {
        Fixture fixture = new Fixture();
        // 입력: 항목 id 018f0000-0000-7000-8000-000000000001, 판매자 A, SELLER_PAYABLE, CREDIT, 9700
        List<LedgerEventMessage.Entry> one = List.of(new LedgerEventMessage.Entry(
                UUID.fromString("018f0000-0000-7000-8000-000000000001"), SELLER_A, "SELLER_PAYABLE", "CREDIT", 9_700,
                Instant.parse("2026-12-01T00:00:00Z"), 1, 1, Instant.parse("2026-12-01T00:00:00Z")));
        fixture.service.process(new ArrayList<>(one));
        LedgerEventMessage.Checksum window = new LedgerEventMessage.Checksum(SELLER_A, 0, 0, 1, 1, 1, 9_700, 0);

        assertThat(new SettlementProjectionRepository(fixture.jdbc).checksum(window).entryHash())
                .isEqualTo(GOLDEN_ENTRY_HASH);
    }

    private static final class Fixture {
        final DataSource dataSource = ProjectionTestDatabase.migrated(POSTGRES);
        final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final SettlementProjectionService service;

        Fixture() {
            SettlementProjectionRepository repository = new SettlementProjectionRepository(jdbc);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
            SettlementProjectionService target = new SettlementProjectionService(repository, Clock.systemUTC(), meters);
            // @Transactional 프록시 없이도 한 묶음이 한 트랜잭션이 되도록 테스트에서는 템플릿으로 감싼다.
            this.service = new SettlementProjectionService(repository, Clock.systemUTC(), meters) {
                @Override
                public void process(List<LedgerEventMessage> messages) {
                    tx.executeWithoutResult(status -> target.process(messages));
                }
            };
        }

        Map<String, Object> state() {
            return Map.of(
                    "entries", jdbc.queryForList("SELECT ledger_entry_id, seller_id, account_code, entry_side, amount_won, "
                            + "tx_id, event_seq FROM settlement_projection_entry ORDER BY ledger_entry_id"),
                    "daily", jdbc.queryForList("SELECT * FROM settlement_projection_daily "
                            + "ORDER BY seller_id, day, account_code, entry_side"),
                    "seller", jdbc.queryForList("SELECT * FROM settlement_projection_seller ORDER BY seller_id"));
        }

        com.atlas.settlementprojection.dto.response.SellerBalanceResponse balance(UUID seller) {
            return new SettlementProjectionService(new SettlementProjectionRepository(jdbc), Clock.systemUTC(),
                    new SimpleMeterRegistry()).balance(seller);
        }

        long drifts() {
            Long count = jdbc.queryForObject("SELECT count(*) FROM settlement_projection_drift", Long.class);
            return count == null ? 0 : count;
        }

        /** 원본이 보냈을 대사 값을 테스트가 직접 계산한다(원본 식과 같은 hash 식을 임시 표에 적용). */
        LedgerEventMessage.Checksum sourceChecksum(List<LedgerEventMessage.Entry> entries, UUID seller) {
            long toTx = entries.stream().mapToLong(LedgerEventMessage.Entry::txId).max().orElseThrow();
            long toSeq = entries.stream().mapToLong(LedgerEventMessage.Entry::eventSeq).max().orElseThrow();
            jdbc.execute("CREATE TABLE IF NOT EXISTS source_entry (entry_id uuid, seller_id uuid, "
                    + "account_code text, entry_side text, amount_won bigint)");
            jdbc.execute("TRUNCATE source_entry");
            for (LedgerEventMessage.Entry e : entries) {
                jdbc.update("INSERT INTO source_entry VALUES (?, ?, ?, ?, ?)", e.ledgerEntryId(), e.sellerId(),
                        e.accountCode(), e.entrySide(), e.amountWon());
            }
            Map<String, Object> row = jdbc.queryForMap("""
                    SELECT count(*) AS c,
                           sum(CASE WHEN n.entry_side = 'CREDIT' THEN n.amount_won ELSE -n.amount_won END) AS s,
                           bit_xor(hashtextextended(n.entry_id::text || ':' || n.seller_id::text || ':' || n.account_code
                               || ':' || n.entry_side || ':' || n.amount_won::text, 0)) AS h
                    FROM source_entry n WHERE n.seller_id = ?
                    """, seller);
            return new LedgerEventMessage.Checksum(seller, 0, 0, toTx, toSeq, ((Number) row.get("c")).longValue(),
                    ((Number) row.get("s")).longValue(), ((Number) row.get("h")).longValue());
        }
    }
}
