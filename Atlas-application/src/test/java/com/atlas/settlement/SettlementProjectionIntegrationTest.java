package com.atlas.settlement;

import static com.atlas.settlement.ProjectionFixtures.SELLER_A;
import static com.atlas.settlement.ProjectionFixtures.SELLER_B;
import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import com.atlas.settlement.dto.response.SettlementProjectionResponse;
import com.atlas.settlement.persistence.projection.SettlementEntryChecksum;
import com.atlas.settlement.repository.SettlementProjectionRepository;
import com.atlas.settlement.service.impl.SettlementProjectionServiceImpl;
import com.atlas.support.ReadModelTestDatabase;
import com.atlas.support.SharedPostgresContainer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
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
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    /** 원본 쪽 대사 hash 식과 같은 입력의 기대값. SettlementEntryEventIntegrationTest 가 같은 값을 단언한다. */
    static final long GOLDEN_ENTRY_HASH = 6_142_108_825_879_956_390L;

    @Test
    void duplicateDeliveryChangesNothingAndIsCounted() {
        Fixture fixture = new Fixture();
        List<SettlementEntryEventResponse> entries = new ArrayList<>(ProjectionFixtures.captureEntries(6));
        SettlementProjectionResponse.Batch first = fixture.service.process(entries);
        Map<String, Object> once = fixture.state();

        SettlementProjectionResponse.Batch second = fixture.service.process(entries);

        assertThat(fixture.state()).as("두 번째 전달은 상태를 바꾸지 않는다").isEqualTo(once);
        assertThat(first.applied()).isEqualTo(entries.size());
        assertThat(second.applied()).isZero();
        assertThat(second.duplicates()).isEqualTo(entries.size());
        assertThat(second.oldestOccurredAt()).as("중복 재전달은 지연 표본이 아니다").isEmpty();
    }

    @Test
    void reversedAndInterleavedDeliveryEndsInTheSameStateAsInOrderDelivery() {
        List<SettlementEntryEventResponse.Entry> entries = ProjectionFixtures.captureEntries(8);
        Fixture inOrder = new Fixture();
        inOrder.service.process(new ArrayList<>(entries));

        Fixture reversed = new Fixture();
        List<SettlementEntryEventResponse> backwards = new ArrayList<>(entries);
        Collections.reverse(backwards);
        // 한 묶음에 뒤집힌 순서, 다음 묶음에 앞부분 재전달을 섞는다.
        reversed.service.process(new ArrayList<>(backwards.subList(0, 20)));
        reversed.service.process(new ArrayList<>(backwards.subList(10, backwards.size())));

        assertThat(reversed.state()).isEqualTo(inOrder.state());
        assertThat(reversed.service.balance(SELLER_A).lastEventSeq()).as("워터마크는 가장 큰 순번에서 줄지 않는다")
                .isEqualTo(entries.stream().filter(e -> e.sellerId().equals(SELLER_A))
                        .mapToLong(SettlementEntryEventResponse.Entry::eventSeq).max().orElseThrow());
    }

    @Test
    void balanceEqualsTheSignedSumOfTheAppliedEntries() {
        Fixture fixture = new Fixture();
        List<SettlementEntryEventResponse.Entry> entries = ProjectionFixtures.captureEntries(4);
        fixture.service.process(new ArrayList<>(entries));

        SettlementProjectionResponse.Balance balance = fixture.service.balance(SELLER_A);
        long payable = entries.stream().filter(e -> e.sellerId().equals(SELLER_A))
                .filter(e -> e.accountCode().equals("SELLER_PAYABLE"))
                .mapToLong(SettlementEntryEventResponse.Entry::amountWon).sum();
        assertThat(balance.payableWon()).isEqualTo(payable);
        assertThat(balance.reserveWon() + balance.feeWon() + balance.payableWon())
                .as("분개 균형: 대변 합 = 지급 가능 + 수수료 + 보류")
                .isEqualTo(entries.stream().filter(e -> e.sellerId().equals(SELLER_A))
                        .filter(e -> e.accountCode().equals("PSP_CLEARING"))
                        .mapToLong(SettlementEntryEventResponse.Entry::amountWon).sum());
    }

    @Test
    void checksumMatchesWhenEveryEntryIsAppliedAndRecordsDriftWhenOneIsMissing() {
        Fixture fixture = new Fixture();
        List<SettlementEntryEventResponse.Entry> entries = ProjectionFixtures.captureEntries(4);
        List<SettlementEntryEventResponse> stream = new ArrayList<>(entries);
        stream.add(fixture.sourceChecksum(entries, SELLER_A));
        stream.add(fixture.sourceChecksum(entries, SELLER_B));
        SettlementProjectionResponse.Batch batch = fixture.service.process(stream);
        assertThat(fixture.drifts()).as("모두 적용되면 대사 값이 같다").isZero();
        assertThat(batch.matched()).isEqualTo(2);

        // 투영 쪽에서 항목 하나가 사라진 상황(소비자 버그, 수동 변경)
        fixture.jdbc.update("DELETE FROM settlement_projection_entry WHERE ledger_entry_id = ?",
                entries.get(1).ledgerEntryId());
        SettlementProjectionResponse.Batch recheck = fixture.service
                .process(new ArrayList<>(List.of(fixture.sourceChecksum(entries, SELLER_A))));

        assertThat(recheck.drifted()).isEqualTo(1);
        assertThat(fixture.drifts()).as("사라진 항목 1건을 drift 로 남긴다").isEqualTo(1);
        Map<String, Object> drift = fixture.jdbc.queryForMap(
                "SELECT source_count, projected_count FROM settlement_projection_drift");
        assertThat(drift.get("source_count")).isEqualTo(8L);
        assertThat(drift.get("projected_count")).isEqualTo(7L);

        fixture.service.process(new ArrayList<>(List.of(fixture.sourceChecksum(entries, SELLER_A))));
        assertThat(fixture.drifts()).as("같은 대사 이벤트 재전달은 같은 구간 drift 한 행만 남긴다").isEqualTo(1);
    }

    @Test
    void checksumHashFormulaKeepsTheGoldenValue() {
        Fixture fixture = new Fixture();
        // 입력: 항목 id 018f0000-0000-7000-8000-000000000001, 판매자 A, SELLER_PAYABLE, CREDIT, 9700
        List<SettlementEntryEventResponse> one = List.of(new SettlementEntryEventResponse.Entry(1, 1,
                UUID.fromString("018f0000-0000-7000-8000-000000000001"), SELLER_A, UUID.randomUUID(),
                "SELLER_PAYABLE", "CREDIT", 9_700, Instant.parse("2026-12-01T00:00:00Z"),
                Instant.parse("2026-12-01T00:00:00Z")));
        fixture.service.process(new ArrayList<>(one));

        SettlementEntryChecksum projected = fixture.repository.checksum(SELLER_A, 0, 0, 1, 1);

        assertThat(projected.entryHash()).isEqualTo(GOLDEN_ENTRY_HASH);
    }

    private static final class Fixture {
        final DataSource dataSource = ReadModelTestDatabase.migrated(POSTGRES, "classpath:db/settlement-projection");
        final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        final SettlementProjectionRepository repository = new SettlementProjectionRepository(dataSource);
        final SettlementProjectionServiceImpl service = new SettlementProjectionServiceImpl(repository);

        Map<String, Object> state() {
            return Map.of(
                    "entries", jdbc.queryForList("SELECT ledger_entry_id, seller_id, account_code, entry_side, amount_won, "
                            + "tx_id, event_seq FROM settlement_projection_entry ORDER BY ledger_entry_id"),
                    "daily", jdbc.queryForList("SELECT * FROM settlement_projection_daily "
                            + "ORDER BY seller_id, day, account_code, entry_side"),
                    "seller", jdbc.queryForList("SELECT * FROM settlement_projection_seller ORDER BY seller_id"));
        }

        long drifts() {
            Long count = jdbc.queryForObject("SELECT count(*) FROM settlement_projection_drift", Long.class);
            return count == null ? 0 : count;
        }

        /** 원본이 보냈을 대사 값을 테스트가 직접 계산한다(원본 식과 같은 hash 식을 임시 표에 적용). */
        SettlementEntryEventResponse.Checksum sourceChecksum(List<SettlementEntryEventResponse.Entry> entries,
                UUID seller) {
            long toTx = entries.stream().mapToLong(SettlementEntryEventResponse.Entry::txId).max().orElseThrow();
            long toSeq = entries.stream().mapToLong(SettlementEntryEventResponse.Entry::eventSeq).max().orElseThrow();
            jdbc.execute("CREATE TABLE IF NOT EXISTS source_entry (entry_id uuid, seller_id uuid, "
                    + "account_code text, entry_side text, amount_won bigint)");
            jdbc.execute("TRUNCATE source_entry");
            for (SettlementEntryEventResponse.Entry e : entries) {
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
            return new SettlementEntryEventResponse.Checksum(seller, 0, 0, toTx, toSeq,
                    ((Number) row.get("c")).longValue(), ((Number) row.get("s")).longValue(),
                    ((Number) row.get("h")).longValue());
        }
    }
}
