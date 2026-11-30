# EXP-128: PayPal 거래/원장 일일 대조와 누락 webhook pull 복구

- 상태: 사전 등록과 구현 완료. 규칙·스키마는 시험으로 확인했고, 아래 "검증 상태"에 실행한 명령과 결과를 적었다. host-timed 측정과 실제 PayPal 호출 지연·quota는 미실행이다.
- 날짜: 2026-11-30
- Issue: [#797](https://github.com/Neo1228/ATLAS/issues/797)
- 결정: [ADR-0119](../02-decisions/adr/ADR-0119-provider-truth-reconciliation-and-pull.md), D-208/D-209
- 선행: [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md), [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md), [ADR-0111](../02-decisions/adr/ADR-0111-provider-originated-refunds-and-disputes.md), [EXP-118](EXP-118-multi-instance-assumption-audit.md), [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md)

## 시나리오와 사실/가정

**시나리오 가정:** 하루 PayPal capture 20,000건, webhook loss 0.1%, app instance 2대. 0.1%는 계획 입력이지 관측값이 아니다. 그러므로 누락 예상은 `20,000 × 0.001 = 20건/일`이다.

| 입력 | 값 | 근거/한계 |
|---|---:|---|
| captures/day | 20,000 | 시나리오 가정 |
| webhook-loss rate | 0.1% | 시나리오 가정, 실측하지 않음 |
| 누락 예상 | 20/일 | 곱셈 결과 |
| app instances | 2 | 시나리오 가정 |
| Transaction Search page size | 최대 500 | PayPal 공식 OpenAPI: `page_size` 최대 500 |
| Disputes page size / page | 최대 50 / 50 | PayPal 공식 OpenAPI: `page_size` 및 `page` 최대 50 |
| Transaction Search 날짜 범위 | 최대 31일 | PayPal 공식 OpenAPI |
| Disputes update-time 검색 범위 | 최근 180일 | PayPal 공식 OpenAPI |

## 호출량 모델

`R` = Transaction Search가 반환하는 총 거래 행 수, `D` = 검색 cursor 구간의 변경 dispute 수, `U` = provider refund ID가 이미 알려진 PENDING/UNKNOWN 로컬 refund 수라고 둔다. Disputes 목록은 전체 상세 사실을 주지 않으므로 변경 dispute별 details GET을 센다.

```text
C_daily = ceil(R / 500) + ceil(D / 50) + D + U + retry_calls
```

20,000행이 모두 capture라고 가정할 때 Transaction Search는 최소 `ceil(20,000/500) = 40` 페이지 호출/일이다. 실제 `R`에는 다른 거래가 포함될 수 있어 40보다 클 수 있다. 2개 instance가 같은 batch를 독립 실행하면 이 부분만 80회/일이지만, DB lease를 공유하면 정상 run의 provider 호출은 40회/일이다. 계획 입력의 20건이 모두 서로 다른 dispute라면 `D=20`, 목록 1페이지와 details 20회가 추가되어 다른 열린 거래가 없을 때 61회/일이다. 20건이 모두 ID가 알려진 미확정 refund라면 20 GET 추가로 60회/일이다. 이는 평균 각각 0.00071 및 0.00069 provider request/s이며, burst latency/quota 측정이나 PayPal quota 검증이 아니다. `D`/`U`, retries, 거래 행 수가 달라지면 공식으로 다시 계산한다.

Disputes API는 `page`를 1–50으로 제한한다. 한 cursor 구간이 2,500건을 넘으면 page 50 뒤에도 `next`가 있는 상태이므로 cursor를 전진시키지 않고 실패/운영 확인한다. API가 지원하는 180일보다 오래된 dispute cursor gap도 자동으로 건너뛰지 않고 멈춘다. transaction date 범위는 1일 단위로 처리하여 31일 제한 아래 둔다.

## 사전 등록 가설과 반증 조건

| ID | 가설 | 검증 방법 | 반증 조건 |
|---|---|---|---|
| H1 | 2 app instance는 동일한 due reconciliation job을 한 번만 소유한다 | PostgreSQL에서 독립 repository/worker 두 개의 barrier 동시 claim; 1 winner, 1 loser | 둘 다 claim 성공 |
| H2 | expired lease의 이전 holder는 cursor를 전진시키지 못하고 현재 token holder만 성공 완료한다 | PostgreSQL에서 lease 만료·재claim 순서를 고정, stale token complete 0 row / current token 1 row | stale token이 cursor를 쓰거나 새 token이 완료할 수 없음 |
| H3 | cursor는 provider pagination 전체 및 각 reconciliation item 처리가 성공한 뒤에만 전진한다 | 페이지 1 성공, 다음 page/provider call 실패; checkpoint cursor 불변. 전체 페이지 성공은 cursor 갱신 | 실패 경로에서 cursor가 바뀌거나 마지막 페이지 전 완료 |
| H4 | 같은 dispute/refund pull facts replay는 observation unique key로 효과 1회, 다른 사실 hash는 새 관측이지만 기존 terminal/status 불변식을 넘지 않는다 | 동일 hash replay 2회, changed hash 처리, webhook event-ID 테이블 미사용 확인 | replay마다 효과 반복, changed snapshot이 terminal 상태를 되살림, pull이 webhook event ID를 삽입 |
| H5 | P1-1은 provider/payment/journal discrepancy를 분류할 뿐 어떠한 payment/ledger mutation도 수행하지 않는다 | 읽기 전용 서비스 의존만 주입(쓰기 경로 없음)으로 확인 | 자동 posting/state write 발견 |
| H6 | pending/unknown refund은 알려진 provider refund ID로만 GET하고, 빈 ID나 mismatch는 자동 복구하지 않는다 | API call capture + pending/unknown 상태별 통합 테스트 | ID 없이 provider 검색, 새 refund operation, amount/currency mismatch 적용 |

## 공식 API와 내부 사실

`.omp/scripts/fetch-doc.py`로 다음 공식 PayPal 자료와 OpenAPI JSON을 열어 확인했다.

- [Transaction Search API](https://developer.paypal.com/api/transaction-search/v1/): `GET /v1/reporting/transactions`; RFC3339 `start_date`/`end_date` 필수; range 최대 31일; `fields=transaction_info`; `page_size` 최대 500. `transaction_details[].transaction_info`의 provider transaction facts를 읽는다.
- [Disputes API](https://developer.paypal.com/api/customer-disputes/v1/): `GET /v1/customer/disputes` 및 `/v1/customer/disputes/{id}`; `update_time_after/before`는 180일 이내; page/page_size 최대 50. `next_page_token`은 deprecated이고 `page`를 사용하며 다음 페이지는 HATEOAS `rel=next` 링크로 확인한다. details에는 dispute update time, outcome, disputed seller transaction이 있다.
- [ADR-0026 D-085/D-087](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md): Balance CSV `Record ID`와 Orders/Payments resource ID의 universal crosswalk를 PayPal 문서가 보장하지 않는다. 정확한 동일 ID도 amount/currency/status/parent facts와 함께 검증; fuzzy, amount-only, client/top-level order ID 연결 금지.
- [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md)와 [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md): database conditional update, `SKIP LOCKED`, lease/token fencing, idempotency가 기존 다중 instance 패턴.
- [ADR-0111](../02-decisions/adr/ADR-0111-provider-originated-refunds-and-disputes.md): 분쟁 outcome은 그 자체로 은행/PayPal 돈 이동을 증명하지 않으며 기존 dispute state machine이 금전 경계다.

## PostgreSQL과 대안 인프라의 정량 비교

| 선택 | 시나리오 요청량 | 일관성/fencing | 운영비/장애 양상 | 판정 |
|---|---|---|---|---|
| PostgreSQL shared checkpoint + lease + pull-observation unique key | 기본 40 Transaction Search pages/day; 추가 `ceil(D/50)+D+U`; 2 instances 모두 claim을 시도해도 winner만 provider call | DB clock lease, token 조건부 renew/complete, observation insert와 domain effect를 같은 DB transaction. 중복 read는 가능하지만 stale owner는 cursor를 쓸 수 없고 동일 facts는 1회 적용 | 기존 DB만 필요. lease가 만료되면 다음 instance가 재수행; cursor는 전체 성공 뒤만 전진. DB 장애 시 fail closed. 새 migration/table과 retention/보존 설계는 필요 | 채택 후보. 이 경로의 병목 측정 없이 추가 infra 도입 안 함 |
| Redis distributed lock/cache | PayPal 호출량을 줄이지 않음(동일 40+...), 최소 2 lock attempts/job/run; renewal/fencing 추가. DB cursor/observation은 여전히 필요 | Redis lock 단독으로 DB commit/cursor를 fencing 못 함; DB에 token 확인을 중복 구현해야 함. Redis 장애면 DB가 정상이어도 작업 중단 | Redis 이미 존재하나 dependency, lease expiry, network partition, token lifecycle 추가. 실제 reconciliation 경합/DB 병목 계수 없음 | ADR-0053 외부 lock gate 미충족. 기각 |
| Kafka/RabbitMQ | 최소 40 page event/day (가정상 평균 0.00046 msg/s) + dispute/refund 결과; PayPal API 호출은 그대로 | DB→broker dual-write/outbox 필요; consumer dedupe/offset/replay/DLQ 필요. polling checkpoint를 대체하지 않음 | topic/partition/retention/lag/consumer 운영비와 broker 장애/재처리 복잡도. 독립 fan-out subscriber 요구 없음 | ADR-0053 broker gate 미충족. 기각 |
| 새 scheduler/lock 서비스 | provider request 수는 동일; 2 worker 상태/lease call 별도 | 여전히 DB cursor/event atomicity를 위해 DB fencing이 필요 | 새 서비스의 배포·가용성·알림·secret 등 비용. 비용 금액은 견적/계측 자료가 없어 미정 | 기각 |

이 표의 호출 수는 scenario arithmetic이며 이 브랜치의 실측 성능 주장이 아니다. 기존 근거: ADR-0053/EXP-041의 FX cache cold window는 2 replica에서 2 provider calls/60초(약 0.033/s)로 기록됐고, 그 경로의 quota/고부하 동작은 측정되지 않았다. ADR-0053이 정한 broker 재검토 기준은 가장 오래된 due job이 15분간 60초 초과이며 DB queue/lock이 원인임이 측정될 때이고, 외부 lock 기준은 두 instance same-owner 대기와 latency budget/connection occupancy 악화가 A/B로 확인될 때다. 현재 P1 poll은 40 API pages/day 계산상 0.00046 request/s 평균인 저빈도 batch이지만, 이는 실제 API response latency/DB contention 측정이 아니다. 해당 신규 작업이 이 gate를 통과했다는 주장은 하지 않는다.

## 검사 상태

- host-timed 측정: 미실행. 부모가 측정 lock을 소유 중이므로 실행하지 않는다.
- PostgreSQL contention/호출량 실측: 미실행.
- 테스트: 이 브랜치에서 실행해 통과를 확인했다. `:atlas-application:test --tests '*Reconciliation*'` 27건(기존 잔액 보고서 시험 포함) 0 failures, `:atlas-payment:test --rerun-tasks --tests '*Reconciliation*'` 통과, 전체 `clean check`(no-cache, 호스트 잠금, `6b2f9ad2`) 227 test classes·1,381 tests·fail 0. 호출 지연·PayPal quota·PostgreSQL 경합의 host-timed 측정은 하지 않았고, 20,000건/일과 유실률 0.1%는 계획 입력이다.
- 원자료/실행 log: 저장소에 추가하지 않고 저장소 밖에만 둔다.
