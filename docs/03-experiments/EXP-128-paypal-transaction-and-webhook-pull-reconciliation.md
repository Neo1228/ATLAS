# EXP-128: PayPal 거래 대조와 누락 webhook 복구

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `20,000 captures/day`, VU `VU 미해당: 20,000 captures/day`, S/P `-`

- 상태: 사전 등록과 구현 완료, 규칙·스키마 시험 확인, 아래 "검사 상태"에 실행 명령과 결과 기록
- host-timed 측정과 실제 PayPal 호출 지연, quota는 `설계상 제외`
- 날짜: 2026-11-30
- Issue: [#797](https://github.com/Neo1228/ATLAS/issues/797)
- 결정: [ADR-0119](../02-decisions/adr/ADR-0119-provider-truth-reconciliation-and-pull.md), D-208/D-209
- 선행:
  - [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md)
  - [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md)
  - [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md)
  - [ADR-0111](../02-decisions/adr/ADR-0111-provider-originated-refunds-and-disputes.md)
  - [EXP-118](EXP-118-multi-instance-assumption-audit.md)
  - [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md)

## 시나리오와 사실/가정

- 시나리오 가정: 하루 PayPal capture 20,000건, webhook loss 0.1%, app instance 2대
- 0.1%는 계획 입력이며 관측값 아님
- 누락 예상: `20,000 × 0.001 = 20건/일`

| 입력 | 값 | 근거/한계 |
|---|---:|---|
| captures/day | 20,000 | 시나리오 가정 |
| webhook-loss rate | 0.1% | 시나리오 가정, 실측 미실시 |
| 누락 예상 | 20/일 | 곱셈 결과 |
| app instances | 2 | 시나리오 가정 |
| Transaction Search page size | 최대 500 | PayPal 공식 OpenAPI |
| Disputes page size / page | 최대 50 / 50 | PayPal 공식 OpenAPI |
| Transaction Search 날짜 범위 | 최대 31일 | PayPal 공식 OpenAPI |
| Disputes update-time 검색 범위 | 최근 180일 | PayPal 공식 OpenAPI |

## 호출량 모델

- `R` = Transaction Search가 반환하는 총 거래 행 수
- `D` = 검색 cursor 구간의 변경 dispute 수
- `U` = provider refund ID가 알려진 PENDING/UNKNOWN 로컬 refund 수
- Disputes 목록은 전체 상세 사실을 주지 않음 — 변경 dispute별 details GET 계수

```text
C_daily = ceil(R / 500) + ceil(D / 50) + D + U + retry_calls
```

- 20,000행 전부 capture 가정 시 Transaction Search 최소 `ceil(20,000/500) = 40` 페이지 호출/일
- 실제 `R`은 40 초과 사례 — 다른 거래 포함
- 2개 instance가 같은 batch를 독립 실행하면 해당 부분만 80회/일, DB lease 공유 시 정상 run의 provider 호출 40회/일
- 계획 입력 20건이 서로 다른 dispute면 `D=20` — 목록 1페이지와 details 20회 추가, 다른 열린 거래 0이면 61회/일
- 20건이 모두 ID가 알려진 미확정 refund면 20 GET 추가로 60회/일
- 평균 각각 0.00071과 0.00069 provider request/s
- burst latency/quota 측정이나 PayPal quota 검증 아님
- `D`/`U`, retries, 거래 행 수 변경 시 공식 재계산

- Disputes API `page` 상한 1–50
- cursor 구간 2,500건 초과 시 page 50 뒤 `next` 존재 — cursor 전진 없이 실패/운영 확인
- 180일 초과 dispute cursor gap도 자동 skip 없이 정지
- transaction date 범위는 1일 단위 처리로 31일 제한 이하 유지

## 사전 등록 가설과 반증 조건

| ID | 가설 | 검증 방법 | 반증 조건 |
|---|---|---|---|
| H1 | 2 app instance의 due job 단일 소유 | PostgreSQL 독립 worker 2개 barrier 동시 claim; winner 1, loser 1 | 둘 다 claim 성공 |
| H2 | lease 만료 시 이전 holder의 cursor 전진 불가 | 재claim 순서 고정; stale token row 0, current token row 1 | stale token의 cursor 쓰기 또는 새 token 실패 |
| H3 | 전체 page와 item 성공 뒤에만 cursor 전진 | page 1 성공 후 다음 call 실패; checkpoint 불변 | 실패 경로 cursor 변경 또는 마지막 page 전 완료 |
| H4 | 동일 facts replay 효과 1회, changed hash는 새 관측 | 동일 hash replay 2회, changed hash 처리, webhook event-ID 미사용 확인 | replay마다 효과 반복, terminal 상태 복원, event ID 삽입 |
| H5 | P1-1은 discrepancy 분류만, payment/ledger mutation 0 | 읽기 전용 의존만 주입, 쓰기 경로 0 | 자동 posting/state write 발견 |
| H6 | refund GET은 알려진 provider ID로만, 자동 복구 0 | API call capture와 상태별 통합 테스트 | ID 없는 검색, 새 refund, mismatch 적용 |

## 공식 API와 내부 사실

- `.omp/scripts/fetch-doc.py`로 아래 공식 PayPal 자료와 OpenAPI JSON 확인
- [Transaction Search API](https://developer.paypal.com/api/transaction-search/v1/): `GET /v1/reporting/transactions`
  - RFC3339 `start_date`/`end_date` 필수; range 최대 31일; `fields=transaction_info`; `page_size` 최대 500
  - `transaction_details[].transaction_info`의 provider transaction facts 조회
- [Disputes API](https://developer.paypal.com/api/customer-disputes/v1/): `GET /v1/customer/disputes`와 `/v1/customer/disputes/{id}` 엔드포인트
  - `update_time_after/before`는 180일 이내; page/page_size 최대 50
  - `next_page_token`은 deprecated; `page` 사용, 다음 page는 HATEOAS `rel=next` 링크 확인
  - details: dispute update time, outcome, disputed seller transaction
- [ADR-0026 D-085/D-087](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md): Balance CSV `Record ID`와 Orders/Payments resource ID의 universal crosswalk는 PayPal 문서 보증 아님
  - 정확한 동일 ID도 amount/currency/status/parent facts와 함께 검증
  - fuzzy, amount-only, client/top-level order ID 연결 금지
- [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md)와 [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md): database conditional update, `SKIP LOCKED`, lease/token fencing, idempotency는 기존 다중 instance 패턴
- [ADR-0111](../02-decisions/adr/ADR-0111-provider-originated-refunds-and-disputes.md): 분쟁 outcome은 은행/PayPal 돈 이동의 증명 아님; 기존 dispute state machine이 금전 경계

## PostgreSQL과 대안 인프라의 정량 비교

| 선택 | 시나리오 요청량 | 일관성/fencing | 운영비/장애 양상 | 판정 |
|---|---|---|---|---|
| PostgreSQL checkpoint + lease + observation key | 기본 40 pages/day; 추가 `ceil(D/50)+D+U`; 2 instances 중 winner만 호출 | DB lease와 token renew; observation/effect 동일 tx; stale 전진 불가 | 기존 DB; 만료 시 재수행; 전체 성공 뒤 cursor 전진; fail closed | 채택 후보; 병목 측정 전 추가 infra 0 |
| Redis distributed lock/cache | PayPal 호출 감소 0; lock 2회/job; fencing 추가; DB cursor 필요 | Redis lock만으로 DB fencing 불가; token 확인 중복; Redis 장애 시 작업 중단 | dependency와 lease, token lifecycle 추가; 경합/병목 계수 0 | ADR-0053 외부 lock gate 미충족; 기각 |
| Kafka/RabbitMQ | 최소 40 page event/day(0.00046 msg/s); API 호출 동일 | dual-write/outbox; dedupe/offset/DLQ 필요; checkpoint 대체 0 | topic/lag 운영비; broker 장애 복잡도; fan-out 요구 0 | ADR-0053 broker gate 미충족; 기각 |
| 새 scheduler/lock 서비스 | provider request 수 동일; 2 worker 상태/lease call 별도 | DB cursor/event atomicity 위한 DB fencing 필요 | 새 서비스의 배포, 가용성, 알림, secret 비용; 금액 견적 0 | 기각 |

- 표의 호출 수는 scenario arithmetic이며 이 브랜치의 실측 성능 주장 아님
- ADR-0053/EXP-041의 FX cache cold window: 2 replica에서 2 provider calls/60초(약 0.033/s) 기록
- 해당 경로의 quota/고부하 동작은 `설계상 제외`
- ADR-0053 broker 재검토 기준: 가장 오래된 due job의 15분간 60초 초과와 DB queue/lock 원인 측정
- 외부 lock 기준: 두 instance same-owner 대기와 latency budget/connection occupancy 악화의 A/B 확인
- 현재 P1 poll은 40 API pages/day, 계산상 0.00046 request/s 평균의 저빈도 batch
- 실제 API response latency/DB contention 측정 아님
- 해당 신규 작업의 gate 통과 주장 0

## 검증 상태

- `측정`: 이 브랜치 `clean check`(`6b2f9ad2`) 227 test classes / 1,381 tests, 실패 0
- `측정`: `*Reconciliation*` 27건과 `:atlas-payment` 재실행 통과
- `가정`: 하루 capture 20,000건, webhook loss 0.1%, app 2대는 계획 입력이며 관측값 아님
- `설계상 제외`: 실제 PayPal 호출 지연과 quota, host-timed 부하, 근거는 40 pages/day 저빈도 batch 계산
- `추가 검증`: host-timed 측정과 PostgreSQL contention 실측, Issue #797 후속
