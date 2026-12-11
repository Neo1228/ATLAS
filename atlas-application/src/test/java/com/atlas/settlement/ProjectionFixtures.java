package com.atlas.settlement;

import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 테스트가 공유하는 결정적 원장 항목 묶음. 판매자 2명, capture 형 분개(결제 총액, 수수료, 보류, 지급 가능) 반복. */
final class ProjectionFixtures {
    static final UUID SELLER_A = UUID.fromString("018f0000-0000-7000-8000-00000000000a");
    static final UUID SELLER_B = UUID.fromString("018f0000-0000-7000-8000-00000000000b");

    private ProjectionFixtures() {
    }

    /** 분개 journals 건 x 항목 4건(PSP_CLEARING 차변, SELLER_PAYABLE/PLATFORM_FEE/SELLER_RESERVE 대변). eventSeq 는 1부터 연속. */
    static List<SettlementEntryEventResponse.Entry> captureEntries(int journals) {
        List<SettlementEntryEventResponse.Entry> entries = new ArrayList<>();
        long seq = 0;
        for (int journal = 0; journal < journals; journal++) {
            UUID seller = journal % 2 == 0 ? SELLER_A : SELLER_B;
            long gross = 10_000L + journal * 100L;
            long fee = gross * 3 / 100;
            long reserve = gross * 5 / 100;
            Instant at = Instant.parse("2026-12-01T00:00:00Z").plusSeconds(journal * 3_600L);
            entries.add(entry(++seq, seller, "PSP_CLEARING", "DEBIT", gross, at));
            entries.add(entry(++seq, seller, "SELLER_PAYABLE", "CREDIT", gross - fee - reserve, at));
            entries.add(entry(++seq, seller, "PLATFORM_FEE", "CREDIT", fee, at));
            entries.add(entry(++seq, seller, "SELLER_RESERVE", "CREDIT", reserve, at));
        }
        return entries;
    }

    static SettlementEntryEventResponse.Entry entry(long seq, UUID seller, String account, String side, long amount, Instant at) {
        // 항목 id 는 seq 에서 만든다: 같은 seq 는 같은 항목(재전달), 다른 seq 는 다른 항목.
        UUID id = new UUID(0x018f000000007000L, 0x8000000000000000L | seq);
        return new SettlementEntryEventResponse.Entry(seq, 1_000 + seq / 4, id, seller, UUID.randomUUID(), account,
                side, amount, at, at.plusMillis(5));
    }
}
