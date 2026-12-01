# ADR-0088: Admission live 상한과 정리

- 상태: 채택(제안 PR, 병합은 통합 담당). 값은 운영 규모와 구매자 행동을 모르는 **가정**이며 아래 "바꿀 조건"이 생기면 다시 정한다
- 날짜: 2026-11-25
- 관련: [ADR-0083](ADR-0083-admission-operational-values-and-lock-failure.md), [EXP-079](../../03-experiments/EXP-079-expiry-sweep-bound.md), [EXP-090](../../03-experiments/EXP-090-admission-lock-failure-and-tombstone-size.md), [EXP-092](../../03-experiments/EXP-092-admission-tombstone-purge-and-live-ticket.md)
- 추적: [Q-003](../../01-requirements/requirements-index.md#assumptions-and-open-questions), [D-158](../../00-governance/decision-log.md), [Issue #648](https://github.com/Neo1228/ATLAS/issues/648)

## 문제

ADR-0083은 종료된 ticket(tombstone)의 정리 값과 Seller-SKU당 구매자 live ticket 1개 규칙을 결정만 하고 구현하지 않았다. 이유는 두 항목이다.

- 주문 조회가 ticket을 읽어 status만 보고 지우면 `TICKET_NOT_FOUND` 위험
- counter 잠금 안 buyer 집계 비용은 미측정

그 사이 ticket은 행당 약 473 B로 증가했다. 같은 구매자가 Idempotency-Key만 바꿔 동시 join하면 ticket이 여러 개 생긴다. 측정: 한 구매자 16 스레드 동시 join 200/200회 모두 ticket 2개 이상(EXP-092 H7).

## 사실 (라벨: 측정 / 코드 읽기 / 가정)

1. **[코드 읽기]** 주문 조회는 CAMPAIGN 주문마다 `admission.find`를 부르고(`OrderServiceImpl`), 주문은 영구 보존이라 이 읽기의 시간 창에 끝이 없다. `purchase_order.ticket_id`는 UNIQUE이고 FK가 없다. 주문은 `startCheckout`과 같은 transaction에서 만들어진다.
2. **[측정]** 정리 문장은 인덱스가 없으면 정상 상태마다 표 전체를 읽는다: 5,000,000행에서 101,247 buffer(1.1~3.1초). 조건 인덱스가 있으면 3~4 buffer(EXP-092 H1).
3. **[측정]** `status`만 조건인 인덱스는 주문이 가리켜 영영 못 지우는 오래된 행(P)이 쌓이면 P에 비례해 읽는다: P=100,000에서 500,780 buffer. `checkout_started_at IS NULL` 조건을 더하면 P와 무관하게 3 buffer(H2).
4. **[측정]** live 검사 문장은 인덱스가 있으면 종료 ticket 500,000개에서도 1~2 buffer, 없으면 14,624 buffer(H5).
5. **[측정]** 검사를 counter 잠금 안에서 하면 한 구매자 16 스레드 동시 join이 200/200회 live 1개로 끝난다(나머지 409). 규칙이 없으면 200/200회 live≥2(H7).
6. **[측정, 판단 불가]** 규칙이 join 지연(p50, p99)에 더하는 비율은 대조군의 실행 간 폭이 48%라 정하지 못했다(H6). 정리 loop를 같이 돌릴 때의 join 지연도 동일(H11).

## 대안

| 대안 | 결론 | 이유 |
|---|---|---|
| 정리하지 않음 | 기각 | 표가 끝없이 늘고 live 규칙 경쟁이 재현됨(가장 강한 반론: 규모가 작다. 그러나 경쟁은 이미 재현) |
| 보존 기간만으로 보호 | 기각 | 주문이 영구라 기간으로 안전하지 않음 |
| soft-delete 표시, archive 테이블 | 기각 | 표가 줄지 않거나 같은 조회 문제를 가짐 |
| anti-join만 | 기각 | P에 비례(H2) |
| anti-join + keyset cursor | 기각 | 위치를 기억할 상태가 필요(AGENTS.md: 숨은 mutable state 금지) |
| **anti-join + `checkout_started_at` + 조건 인덱스** | **채택** | 3 buffer, 상태 없음, 열 하나 |
| live 규칙: DB 유일 부분 인덱스 | 기각 | 기존 중복이 있으면 마이그레이션 실패(H8), 위반이 500, 성능 이점은 H6이 판단 불가라 입증하지 못함 |
| **live 규칙: counter 잠금 안 검사 + 부분 인덱스** | **채택** | 경쟁을 막음(H7), 문장 1~2 buffer(H5) |

## 결정

| # | 값 | 결정 | 위치와 상태 |
|---|---|---|---|
| 1 | 정리 대상 | `EXPIRED`, `CHECKOUT_FAILED`, `checkout_started_at IS NULL`, 생성 시각이 retention보다 오래됨, 어떤 `purchase_order`도 가리키지 않음 | `QueueRepository.purgeTombstones`, 통합 테스트 |
| 2 | 보존(retention) | **P30D**(생성 시각 기준). 하한 1일(워커 검증) | `atlas.admission.tombstone.retention`. **가정** |
| 3 | 실행 주기 | 초기 지연 PT5M, 간격 PT10M | `purge-initial-delay`, `purge-interval`. EXP-079, `AuthThrottleMaintenanceWorker` 관례, **가정** |
| 4 | batch | 500, 상한 5,000(범위 밖이면 기동 실패) | `purge-batch-size`. ADR-0083이 미리 정한 값, **가정** |
| 5 | 끄기 | `atlas.admission.tombstone.purge-enabled=false` | 기본 켬. 삭제는 복구 불가라 끄기 옵션 제공 |
| 6 | 다중 인스턴스 | `FOR UPDATE SKIP LOCKED` 한 문장. 별도 lease 없음 | H10 20/20(상한 15%, 약한 증거) |
| 7 | 위치 | 서비스 `atlas-admission`, scheduler 워커 `atlas-application`(동일 위치), `purchase_order`는 SQL 참조만 | ModuleBoundaryTest 통과 |
| 8 | live ticket 상한 | **1**(Seller-SKU, 구매자별 live 상태), 초과 join은 409 `LIVE_TICKET_LIMIT_REACHED`, 0이면 끔 | `atlas.admission.max-live-tickets-per-buyer`. 멱등 replay는 검사 앞에서 반환 |
| 9 | live 검사 위치 | counter 잠금 안, 순번 증가 전 | `AdmissionServiceImpl.join`. 변이(검사를 잠금 앞으로)로 통합 테스트 실패 확인 |
| 10 | 스키마(V4) | `checkout_started_at` 열 + backfill, 부분 인덱스 2개. 제약 없음 | `V4__admission_ticket_tombstone_and_live_indexes.sql` |

**"live"로 세는 상태:** `WAITING`, `CHECKOUT_ACTIVE`, `CHECKOUT_STARTED`(slot 보유 또는 대기 ticket).

결제 제출(`CHECKOUT_SUBMITTED`), 만료·실패(`EXPIRED`, `CHECKOUT_FAILED`) 후에는 live가 아니므로 같은 Seller-SKU 재join 허용.

그래서 "앞선 주문의 결제 미해결 중 같은 SKU 재구매" 정상 흐름은 막지 않는다. 첫 주문 결제 제출 후 두 번째 ticket 수령으로 처리한다.

**기존 테스트 하나가 바뀌었다(의도한 변경).**

- `BuyerFlowIntegrationTest.buyerCannotStartAnotherPaymentWhileAnEarlierCampaignAttemptIsUnresolved`의 전제: 같은 구매자가 같은 Campaign에 두 ticket을 **동시에** 보유(join 두 번 뒤 checkout 두 번)
- 이 규칙이 막으려는 패턴(Idempotency-Key만 바꿔 ticket, slot 여러 개)이라 두 번째 join은 409
- 테스트 목적은 "미해결 결제가 있으면 두 번째 결제 거절"이므로 두 번째 join을 첫 결제 제출 뒤로 이동, 단정 유지
- 규칙 약화 미적용
- 제품 이유: 한 구매자가 한 번에 한 SKU의 slot 하나만 보유가 bot 방어 요점(ADR-0083 12번)
- 정상 구매자는 결제 제출 즉시 재대기 허용
- 영향: 같은 SKU 두 개 구매자는 첫 결제 제출 후 두 번째 ticket 수령

보존 30일은 "key 유효 기간"이기도 하다: 삭제 뒤 같은 Idempotency-Key로 재요청하면 새 ticket이 생긴다. 이 점은 클라이언트 계약(문서)이다.

## 검증

- `AdmissionTombstonePurgeIntegrationTest` 2건: 오래된 종료 ticket만 삭제, 주문 참조와 `checkout_started_at` 보유 ticket 유지
- 최근 ticket과 live ticket 유지, batch 상한 준수
- `AdmissionLiveTicketIntegrationTest` 3건: 동시 join live 1개, 멱등 replay 비거절, 이전 ticket 종료 후 재join 허용
- `AdmissionLimitsDefaultsTest`: 운영 `application.yml`과 코드 기본값 일치
- 테스트 추가·확장, 삭제 0건
- 변이 7건 모두 테스트 실패, 복원 일치(EXP-092)
- 변이 항목(정리): `NOT EXISTS`, `checkout_started_at` 조건, batch 상한, 상태 조건
- 변이 항목(규칙): retention 방향 제거·반전, live 검사 끄기, 검사 잠금 앞 이동
- 되돌리기 시연: 속성 끄면 정리 중지, V4 적용 DB에서 이전 jar 기동(EXP-092, n=1)

## 한계와 되돌리기

| 값 | 가정 | 바꿀 조건 | 되돌리기 |
|---|---|---|---|
| 보존 30일, 10분 간격, batch 500 | 운영 규모, 재요청 기간을 모름 | 표가 1 GiB에 이르거나 정리 1회가 1초를 넘음, 지연 재요청이 30일보다 길게 필요함 | 속성(`ATLAS_ADMISSION_TOMBSTONE_*`), 끄기는 `PURGE_ENABLED=false`. 지운 행은 복구되지 않음 |
| live ticket 1개 | 정상 구매자는 한 Seller-SKU에 ticket 하나 | 409 `LIVE_TICKET_LIMIT_REACHED` 비율이 높음, 실제 재진입 패턴이 다름 | `ATLAS_ADMISSION_MAX_LIVE_TICKETS_PER_BUYER=0` 또는 2 이상 |
| 규칙의 지연 비용 | **확인하지 못함** | 운영에서 join p99, 503 비율 증가 | 위 속성 0 |
| `SKIP LOCKED` 다중 인스턴스 안전 | 20회 0건(상한 15%) | 중복 삭제, 오류 관찰 | `PURGE_ENABLED=false` 후 한 인스턴스만 켬 |

- 확인하지 못한 것: H6, H11
- H11 오류 1건의 원인
- 실제 `purchase_order` 쓰기 경로와 정리의 동시 실행 상태
- 큰 운영 DB의 V4 적용 시간(5M행 합성 값만 보유)
- `checkout_started_at` 열은 `startCheckout`이 기록
- 마이그레이션 전 시작 checkout은 backfill이 채움, 미채움 시 `NOT EXISTS`가 정확성을 지키고 읽기만 증가
