# ADR-0088: Admission live 상한과 정리

- 상태: 채택(제안 PR, 병합은 통합 담당)
  - 값 기반: 운영 규모와 구매자 행동 미지의 **가정**
  - 재결정 조건: 아래 "바꿀 조건" 발생
- 날짜: 2026-11-25
- 관련: [ADR-0083](ADR-0083-admission-operational-values-and-lock-failure.md), [EXP-079](../../03-experiments/EXP-079-expiry-sweep-bound.md), [EXP-090](../../03-experiments/EXP-090-admission-lock-failure-and-tombstone-size.md), [EXP-092](../../03-experiments/EXP-092-admission-tombstone-purge-and-live-ticket.md)
- 추적: [Q-003](../../01-requirements/requirements-index.md#assumptions-and-open-questions), [D-158](../../00-governance/decision-log.md), [Issue #648](https://github.com/Neo1228/ATLAS/issues/648)

## 검증 상태

- 정리 문장 인덱스 효과: `측정`(5,000,000행 101,247 → 3~4 buffer, EXP-092 H1)
- live 검사: `측정`(종료 500,000개 1~2 buffer H5, 16 스레드 200/200 live 1개 H7)
- 규칙 지연 비용: `가정`(H6 대조군 폭 48%, p50/p99 미결정)
- `SKIP LOCKED` 다중 인스턴스: `측정`(20회 0건, 상한 15%)
- 보존 30일, batch 500: `가정`(운영 규모, 재요청 기간 미지, 바꿀 조건 명시)
- 큰 운영 DB V4 적용 시간: `설계상 제외`(5M행 합성 값만 보유)

## 문제

- ADR-0083의 미구현 결정 2건: tombstone 정리 값, Seller-SKU당 구매자 ticket 1개 규칙
- 유예 이유
  - 주문 조회의 ticket 참조 → status만 보고 삭제 시 `TICKET_NOT_FOUND` 위험
  - counter 잠금 안 buyer 집계 비용 측정 0건(H6 대조군 폭 48%)
- 그 사이 ticket 크기 약 473 B로 증가, 같은 구매자의 Idempotency-Key 변경 동시 join 시 다중 생성
- 측정: 구매자 16 스레드 동시 join 200/200회 모두 ticket 2개 이상(EXP-092 H7)

## 사실 (라벨: 측정 / 코드 / 가정)

1. **[코드 읽기]** 주문 조회는 CAMPAIGN 주문마다 `admission.find` 호출(`OrderServiceImpl`), 주문은 영구 보존이라 window 대상 아님. `purchase_order.ticket_id`는 UNIQUE이고 FK가 있으며 주문은 `startCheckout`에서 생성
2. **[측정]** 정리 문장: 인덱스 없으면 정상 상태마다 표 전체 스캔
   - 5,000,000행에서 101,247 buffer(1.1~3.1초)
   - 조건 인덱스 시 3~4 buffer(EXP-092 H1)
3. **[측정]** `status`만 조건인 인덱스: 주문이 가리켜 영구 미삭제인 오래된 행(P) 누적에 비례한 읽기, P=100,000에서 500,780 buffer. `checkout_started_at IS NULL` 조건 추가 시 P와 무관하게 3 buffer(H2)
4. **[측정]** live 검사 문장: 인덱스 있으면 종료 ticket 500,000개에서도 1~2 buffer, 없으면 14,624 buffer(H5)
5. **[측정]** 잠금 안 검사: 한 구매자 16 스레드 동시 join 200/200회 live 1개로 종료(나머지 409). 규칙 없으면 200/200회 live≥2(H7)
6. **[측정, 판단 불가]** 규칙의 지연(p50, p99) 추가 비율: 대조군 폭 48%로 미결정(H6)
   - 정리 실행 시 지연도 동일(H11)

## 대안

| 대안 | 결론 | 이유 |
|---|---|---|
| 정리 미실시 | 기각 | 표 무한 증가, live 규칙 경쟁 재현, 가장 강한 반론은 규모 소형이나 경쟁은 이미 재현 |
| 보존 기간만으로 보호 | 기각 | 주문이 영구라 기간만으로 불안전 |
| soft-delete 표시, archive 테이블 | 기각 | 표 미감소 또는 같은 조회 문제 |
| anti-join만 | 기각 | P에 비례(H2) |
| anti-join + keyset cursor | 기각 | 위치 기억 상태 필요(AGENTS.md: 숨은 mutable state 금지) |
| **anti-join + `checkout_started_at` + 조건 인덱스** | **채택** | 3 buffer, 상태 없음, 열 하나 |
| live 규칙: DB 유일 부분 인덱스 | 기각 | 기존 중복 시 마이그레이션 실패(H8), 위반 500, 성능 이점은 H6 판단 불가 |
| **live 규칙: counter 잠금 안 검사 + 부분 인덱스** | **채택** | 경쟁 차단(H7), 문장 1~2 buffer(H5) |

## 결정

| # | 값 | 결정 | 위치와 상태 |
|---|---|---|---|
| 1 | 정리 대상 | `EXPIRED`, `CHECKOUT_FAILED`, `checkout_started_at` NULL, retention 초과, 주문 미참조 | `QueueRepository.purgeTombstones`, 통합 테스트 |
| 2 | 보존(retention) | **P30D**(생성 시각 기준), 하한 1일(워커 검증) | `atlas.admission.tombstone.retention`, **가정** |
| 3 | 실행 주기 | 초기 지연 PT5M, 간격 PT10M | `purge-initial-delay`, `purge-interval`, **가정** |
| 4 | batch | 500, 상한 5,000(범위 밖 기동 실패) | `purge-batch-size`, **가정** |
| 5 | 끄기 | `atlas.admission.tombstone.purge-enabled=false` | 기본 켬, 삭제 복구 불가 |
| 6 | 다중 인스턴스 | `FOR UPDATE SKIP LOCKED` 한 문장, 별도 lease 미사용 | H10 20/20(상한 15%, 약한 증거) |
| 7 | 위치 | 서비스 `atlas-admission`, 워커 `atlas-application`, `purchase_order`는 SQL 참조만 | ModuleBoundaryTest 통과 |
| 8 | live ticket 상한 | **1**(Seller-SKU와 구매자별 live), 초과 join 409 `LIVE_TICKET_LIMIT_REACHED`, 0은 끔 | `atlas.admission.max-live-tickets-per-buyer` |
| 9 | live 검사 위치 | counter 잠금 안, 순번 증가 전 | `AdmissionServiceImpl.join`, 변이 검출 |
| 10 | 스키마(V4) | `checkout_started_at` 열 + backfill, 부분 인덱스 2개, 제약 0건 | `V4__admission_ticket_tombstone_and_live_indexes.sql` |

- **"live"로 세는 상태**: `WAITING`, `CHECKOUT_ACTIVE`, `CHECKOUT_STARTED`(slot 보유 또는 대기 ticket)
- 결제 제출(`CHECKOUT_SUBMITTED`), 만료·실패(`EXPIRED`, `CHECKOUT_FAILED`) 후에는 live 아님 → 같은 Seller-SKU 재join 허용
- 결과: "앞선 주문의 결제 미해결 중 같은 SKU 재구매" 정상 흐름 미차단
  - 처리: 첫 주문 결제 제출 후 두 번째 ticket 수령
- **기존 테스트 하나의 변경(의도)**
  - 대상: `BuyerFlowIntegrationTest.buyerCannotStartAnotherPaymentWhileAnEarlierCampaignAttemptIsUnresolved`
  - 기존 전제: 같은 구매자의 같은 Campaign ticket 2개 **동시** 보유(join 2회 후 checkout 2회)
  - 새 규칙: Idempotency-Key만 바꾼 다중 ticket과 slot 생성 패턴 차단 → 두 번째 join 409
  - 테스트 목적 유지: "미해결 결제 존재 시 두 번째 결제 거절"
  - 조정: 두 번째 join을 첫 결제 제출 뒤로 이동, 단정 유지
  - 규칙 약화: 미적용
  - 제품 이유: 한 구매자의 SKU당 ticket 1개가 방어 요점(ADR-0083 12번)
  - 정상 구매자: 결제 제출 즉시 재대기 허용
  - 영향: 같은 SKU 두 번째 구매는 첫 결제 제출 후 두 번째 ticket
- 보존 30일 = idempotency key 유효 기간: 삭제 뒤 같은 Idempotency-Key 재요청 시 새 ticket 생성
  - 클라이언트 계약(문서) 항목

## 검증

- `AdmissionTombstonePurgeIntegrationTest` 2건
  - 오래된 종료 ticket만 삭제, 주문 참조와 `checkout_started_at` 보유 ticket 유지
  - 최근 ticket과 live ticket 유지, batch 상한 준수
- `AdmissionLiveTicketIntegrationTest` 3건: 동시 join live 1개, 멱등 replay 비거절, 이전 ticket 종료 후 재join 허용
- `AdmissionLimitsDefaultsTest`: 운영 `application.yml`과 코드 기본값 일치
- 테스트 추가·확장, 삭제 0건
- 변이 7건 모두 테스트 실패, 복원 일치(EXP-092)
  - 항목(정리): `NOT EXISTS`, `checkout_started_at` 조건, batch 상한, 상태 조건
  - 항목(규칙): retention 방향 제거·반전, live 검사 끄기, 검사 잠금 앞 이동
- 되돌리기 시연: 속성 끄면 정리 중지, V4 적용 DB에서 이전 jar 기동(EXP-092, n=1)

## 한계와 되돌리기

| 값 | 가정 | 바꿀 조건 | 되돌리기 |
|---|---|---|---|
| 보존 30일, 10분 간격, batch 500 | 운영 규모와 재요청 기간 미지 | 표 1 GiB 도달, 정리 1회 1초 초과, 지연 재요청 30일 초과 | 속성 `ATLAS_ADMISSION_TOMBSTONE_*`, 끄기 `PURGE_ENABLED=false`, 지운 행 복구 불가 |
| live ticket 1개 | 정상 구매자는 한 Seller-SKU에 ticket 하나 | 409 `LIVE_TICKET_LIMIT_REACHED` 비율 상승, 실제 재진입 패턴 상이 | `ATLAS_ADMISSION_MAX_LIVE_TICKETS_PER_BUYER=0` 또는 2 이상 |
| 규칙의 지연 비용 | `가정`(H6 대조군 폭 48%, p50/p99 미결정) | 운영 join p99, 503 비율 상승 | 위 속성 0 |
| `SKIP LOCKED` 다중 인스턴스 안전 | 20회 0건(상한 15%) | 중복 삭제, 오류 관찰 | `PURGE_ENABLED=false` 후 인스턴스만 기동 |

- 확인하지 못한 것
  - H6, H11
  - H11 오류 1건의 원인
  - 실제 `purchase_order` 쓰기 경로와 정리의 동시 실행 상태
  - 큰 운영 DB의 V4 적용 시간(5M행 합성 값만 보유)
- `checkout_started_at` 열은 `startCheckout`이 기록
- 마이그레이션 전 시작 checkout은 backfill이 채움, 미채움은 `NOT EXISTS`가 정확성 유지, 읽기만 증가
