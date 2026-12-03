# ADR-0119: PayPal 대조와 누락 webhook pull 복구

- 상태: Accepted(에이전트 결정, 사용자 승인 기록 미확인)
- 날짜: 2026-11-30
- 이슈: [#797](https://github.com/Neo1228/ATLAS/issues/797)
- 관련 결정: D-208, D-209
  - [ADR-0026](ADR-0026-paypal-sandbox-payments.md): Balance CSV `Record ID` 범용 crosswalk 0건, fuzzy/amount-only 금지
  - [ADR-0032](ADR-0032-paypal-webhook-retry-queue.md): PostgreSQL lease 큐
  - [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md)
  - [ADR-0053](ADR-0053-shared-infra-adoption-gates.md): broker, 외부 lock 도입 gate
  - [ADR-0107](ADR-0107-multi-instance-shared-state-guards.md): 조건부 UPDATE, lease token fencing
  - [ADR-0111](ADR-0111-provider-originated-refunds-and-disputes.md): provider 시작 환불, 분쟁의 금전 경계
- 실험: [EXP-128](../../03-experiments/EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md), 시나리오와 호출량 산정, host 측정 미실시
- 근거 브랜치: `fix/797-paypal-reconciliation`
  - worker와 service: `PayPalReconciliationWorker`, `PayPalTransactionReconciliationService`, `PayPalPullReconciliationServiceImpl`
  - repository와 client: `PayPalReconciliationCheckpointRepository`, `PaymentProviderPullObservationRepository`, `PayPalRestClient`
  - 시험: `PayPalTransactionReconciliationServiceTest`, `PayPalReconciliationWorkerTest`
  - 시험: `PayPalReconciliationCheckpointRepositoryIntegrationTest`, `PayPalRestClientReconciliationTest`(이 세션 미실행)

## 문제

- 원 제목 요지: PayPal provider 사실은 정확한 ID로만 읽기 대조, 누락 webhook은 공유 DB lease 아래 pull 복구
- 원 제목 요지: 대조 결과 원장 자동 posting 금지
- webhook 수신 대상: PayPal capture, refund, dispute 사실
- webhook 재시도: ADR-0032, 최종 유실 여지
- provider 시작 환불과 분쟁: 우리 요청 밖, webhook이 유일한 입구(ADR-0111)
- 유실률 0.1% 가정: 하루 20,000 capture에서 20건 누락
- 누락 영향: 주문, 환불 상태, 정산 원장 미반영
  - 결과: 결제 완료와 주문 미결의 불일치
  - 결과: 판매자 몫 오차 잔존
- 잘못된 대조 위험: fuzzy, 금액만 비교, 상위 order ID 재사용 시 타 주문 상태 변경
- 자동 posting 위험: 사람 확인 대상 차이의 코드 임의 보충
- 2 instance 같은 날짜 window 동시 실행: provider 호출 2배
  - 위험: 늦게 끝난 쪽의 처리 완료 사실 재적용

## 확인한 사실

| 사실 | 출처 |
|---|---|
| Transaction Search: `GET /v1/reporting/transactions`, `start_date`/`end_date` 필수, 최대 31일, `page_size` 최대 500 | [PayPal Transaction Search API](https://developer.paypal.com/api/transaction-search/v1/), `PayPalRestClient.java:171-190` |
| Disputes: `GET /v1/customer/disputes`, `update_time_after/before` 180일 이내, `page`/`page_size` 각 50 이하 | [PayPal Disputes API](https://developer.paypal.com/api/customer-disputes/v1/), `PayPalRestClient.java:205-243` |
| Disputes 목록: 상세 사실 미제공, dispute별 details 호출 필수 | `PayPalRestClient.java:205-243` |
| 환불: `refund_id` 단건 조회로 status, amount, currency 확보 | `PayPalRestClient.java:254-258` |
| Balance CSV `Record ID`와 Orders/Payments resource ID: 범용 crosswalk 미보장 | ADR-0026 D-085/D-087 |
| 같은 ID라도 amount/currency/status 동시 확인 | ADR-0026 D-085/D-087 |
| fuzzy, amount-only, 상위 order ID 연결 금지 | ADR-0026 D-085/D-087 |
| 다중 instance 공유 상태 방어: 조건부 UPDATE, lease token fencing, 멱등 키 | ADR-0032, ADR-0107 |
| 분쟁 outcome: 금전 이동 증거 미해당, 기존 dispute state machine이 금전 경계 | ADR-0111 |
| 일일 거래 대조: provider 행을 `MATCHED`/`UNMATCHED`/`MISMATCH` 분류, 로그만 기록 | `PayPalTransactionReconciliationService.java:43-110` |
| 일일 거래 대조: payment, ledger 쓰기 경로 0건 | `PayPalTransactionReconciliationService.java:43-110` |
| checkpoint claim: `lease_until` 공백 또는 만료 + `last_completed_at` 24시간 초과 시 성공 | `PayPalReconciliationCheckpointRepository.java:15-72` |
| checkpoint lease 60초, `complete`는 token 일치와 미만료 조건 | `PayPalReconciliationCheckpointRepository.java:15-72` |
| pull 관측: `(resource_type, provider_resource_id, facts_hash)` unique, `ON CONFLICT DO NOTHING` 삽입 | `PaymentProviderPullObservationRepository.java:18-27` |
| pull 관측: webhook event-ID 테이블 미사용 | `ProviderAdjustmentRecorder.java:174-181` |
| 2 instance, 공유 lease 부재: 40회/일 → 80회/일 | EXP-128 호출량 모델 |

## 결정

1. **일일 거래 대조: 읽기 전용**
   - worker: UTC 하루를 Transaction Search로 전량 읽기
     - `start` = 마지막 성공 시각 또는 어제 00:00
     - `end = start + 1일`
   - provider 행마다 `MATCHED`/`UNMATCHED`/`MISMATCH`와 사유 기록(`PayPalReconciliationWorker.java:65-100`)
   - payment, refund, ledger 행 변경 0건
   - 차이: WARN 로그 최대 100건, 나머지는 건수 요약
   - 자동 posting과 상태 전이: 0건
2. **연결: 정확한 provider ID만**
   - 후보 정확히 1건일 때만 비교
   - 후보 0건: `UNMATCHED: EXACT_PROVIDER_ID_MAPPING_NOT_FOUND`
   - 후보 2건 이상: `MISMATCH: AMBIGUOUS_EXACT_PROVIDER_ID`
   - 페이지 간 같은 provider ID 중복: `MISMATCH: DUPLICATE_PROVIDER_TRANSACTION_ID`
   - 금액만 같거나 이름이 유사한 행 연결: 0건
   - `MATCHED` 조건: confirmed 상태, amount minor unit, currency 일치
     - 추가 조건: ledger source ID의 정산 분개 실재(`PayPalTransactionReconciliationService.java:93-110`)
3. **누락 webhook 복구: pull만, 정확한 ID와 사실 일치**
   - Disputes: 최근 179일 window, `update_time_after/before` 목록(겹침 5분), dispute별 details 조회
     - 응답 `dispute_id`와 요청 ID 불일치: 실패
     - page 50 초과 또는 50페이지 뒤 `hasMore`: cursor 미전진, 중단
   - Refunds: 로컬 `PENDING`/`UNKNOWN` + provider refund ID 기지 환불만 단건 조회
     - ID 공백 또는 응답 ID 불일치: 건너뜀
     - provider amount/currency와 로컬 값 불일치: 미적용(`PayPalPullReconciliationServiceImpl.java:55-85`)
   - 적용: 기존 도메인 경로 그대로
     - 완료와 실패 환불: `OrderRefundService.reconcilePayPalRefund`
     - 분쟁: `ProviderAdjustmentRecorder`, `applyProviderAdjustment`
     - webhook 수신과 같은 불변식, 같은 분개, 새 posting 규칙 0건
   - 연결 capture 부재 또는 사실 불일치 분쟁: `REVIEW`(`ProviderAdjustmentRecorder.java:183-186`)
4. **pull 관측 멱등성: webhook event ID와 분리**
   - `payment_provider_pull_observation`에 `(resource_type, provider_resource_id, facts_hash)` 기록
   - 같은 facts hash 재적용: 효과 0회
   - facts hash: 64자리 소문자 hex만 허용
   - pull 경로: webhook event-ID 테이블 미삽입, event ID 합성 0건(`ProviderAdjustmentRecorder.java:174-181`)
   - 같은 자원 facts 변경: 새 관측 생성
     - terminal 상태(`COMPLETED`, `FAILED`) 되살림 0건(`PayPalPullReconciliationServiceImpl.java:68-72`)
5. **실행 소유권: 공유 DB lease와 checkpoint**
   - JVM scheduler: 전역 상태 미소유
   - claim: `INSERT ... ON CONFLICT DO UPDATE ... WHERE lease 만료 AND last_completed_at < now - 24시간`
   - lease 60초: 페이지와 dispute마다 renew
   - `complete`: 조건부 UPDATE 한 문장
     - 조건: `WHERE job_key = ? AND lease_token = ? AND lease_until > CURRENT_TIMESTAMP`
     - 기록: cursor(`last_successful_at`) 전진과 lease 해제(`PayPalReconciliationCheckpointRepository.java:15-72`)
   - 이전 holder token: cursor 기록 불가
   - 실패: `release`만, cursor 유지
6. **cursor 전진: 윈도우 모든 페이지와 항목의 성공 뒤**
   - Transaction Search: `hasMore` false까지
   - Disputes: page cap과 ID 일치 통과까지
   - refund: 잔여 후보 0건까지
   - 거래 대조: 일별 윈도우 종료마다 `advance`로 `last_successful_at` 전진(`PayPalTransactionReconciliationService.java:43-58`)
     - 실행당 최대 31개 윈도우
   - 잔여 윈도우 0건: `complete`로 lease 종료(`PayPalReconciliationWorker.java:125-198`)
   - fail closed: page 계약 위반, dispute ID 불일치, 50페이지 초과, 179일 초과 cursor gap
     - page 계약 위반: page 번호 불일치 또는 page size 500 불일치
7. **job 키 2개**
   - 거래 대조: `paypal-transactions-daily`
   - 분쟁과 환불: `paypal-disputes-refunds`
   - job별 checkpoint 분리: 한쪽 실패의 다른 쪽 cursor 차단 0건
8. **설정 경계: 기존 유지**
   - worker 빈: `atlas.payment.provider=paypal`일 때만 등록
   - 설정 키 추가: 0건
   - 스키마 객체: `payment_provider_reconciliation_checkpoint`, `payment_provider_pull_observation`
   - 두 객체 생성: V23 마이그레이션

## 호출량 산정

- 시나리오 입력: 하루 capture 20,000건, webhook loss 0.1%, app instance 2대
- 0.1%: 계획 입력, 관측값 미해당
- 누락 예상: `20,000 × 0.001 = 20건/일`
- `R`: Transaction Search 반환 총 거래 행 수
- `D`: cursor 구간 변경 dispute 수
- `U`: provider refund ID 기지 PENDING/UNKNOWN 로컬 환불 수
- 일일 provider 호출: 아래 식

```text
C_daily = ceil(R / 500) + ceil(D / 50) + D + U + retry_calls
```

- `R = 20,000`(모두 capture 가정): Transaction Search `ceil(20,000/500) = 40` 페이지/일
- 공유 lease 부재: 2 instance 각자 실행으로 80회/일
- 결정 5의 lease: 정상 run 40회/일, 다른 instance는 claim 실패로 호출 0회
- 20건이 서로 다른 dispute: `D = 20`, 목록 1페이지 + details 20회 = 61회/일
- 20건이 모두 기지 refund ID: `U = 20`, 60회/일
- 61회/일: 평균 `61 / 86,400 ≈ 0.00071` request/s
- 60회/일: `≈ 0.00069` request/s
- 40페이지/일: `≈ 0.00046` request/s
- 위 값: 산술 평균, burst latency와 PayPal quota 검증 범위 밖
- `D`, `U`, 재시도, 실제 거래 행 수 변경: 같은 식 재계산

## 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| ID 일치 + confirmed + amount/currency + ledger source | crosswalk 미보장(ADR-0026), 틀린 연결의 타 주문 상태 변경 | ✓ 채택(결정 2) |
| ID 일치 + confirmed + amount/currency + ledger source(계속) | 애매한 경우 `UNMATCHED`/`MISMATCH` 잔존, 사람 판단 가능 | ✓ 채택(결정 2) |
| fuzzy, amount-only, 상위 order ID 추정 | 금액 동일 타 주문 다수, 상위 order ID와 capture ID 불일치, 원장 오염 | ✗ 기각(ADR-0026 D-085/D-087) |
| 대조 결과 원장 자동 posting | 대조 목적은 차이 발견, 임의 해소는 범위 밖 | ✗ 기각(결정 1) |
| 대조 결과 원장 자동 posting(계속) | 금액과 소유자 판단은 운영자 검토와 기존 도메인 경로 소관 | ✗ 기각(결정 1) |
| 누락 webhook에 event ID 합성·재사용 | event ID는 PayPal 제공 사실의 식별자, 합성 ID는 재전송 dedupe 오염 | ✗ 기각(결정 4) |
| 누락 webhook에 event ID 합성·재사용(계속) | 감사 추적 오염, pull 관측의 webhook 처리 오인 유발 | ✗ 기각(결정 4) |
| PostgreSQL checkpoint + 60초 lease + token fencing | 추가 인프라 0건, 2 instance 중 1대만 실행 | ✓ 채택(결정 5) |
| PostgreSQL checkpoint + 60초 lease + token fencing(계속) | stale owner의 cursor 기록 불가, provider 호출은 transaction 밖 | ✓ 채택(결정 5) |
| PostgreSQL checkpoint + 60초 lease + token fencing(계속) | lease renew만 DB, 이 경로 병목 측정 0건 | ✓ 채택(결정 5) |
| Redis distributed lock | PayPal 호출량 감소 0건, 40+ pages/day 유지 | ✗ 기각 |
| Redis distributed lock(계속) | DB commit과 cursor fence 불가, DB token 검사 중복 구현 | ✗ 기각 |
| Redis distributed lock(계속) | Redis 장애 시 DB 정상에도 중단, ADR-0053 외부 lock gate 미통과 | ✗ 기각 |
| Redis distributed lock(계속) | gate 조건: 2대 이상 same-owner 대기·커넥션 점유 악화 A/B 확인 | ✗ 기각 |
| Kafka/RabbitMQ 대조 이벤트 발행 | 페이지 이벤트 하루 40건 수준(가정 평균 0.00046 msg/s) | ✗ 기각 |
| Kafka/RabbitMQ 대조 이벤트 발행(계속) | provider 호출 불변, DB→broker dual-write 필요 | ✗ 기각 |
| Kafka/RabbitMQ 대조 이벤트 발행(계속) | consumer dedupe/offset/replay/DLQ 필요 | ✗ 기각 |
| Kafka/RabbitMQ 대조 이벤트 발행(계속) | polling checkpoint 대체 불가, ADR-0053 broker gate 미통과 | ✗ 기각 |
| Kafka/RabbitMQ 대조 이벤트 발행(계속) | gate 조건: due job 15분간 60초 초과 + DB 큐/락 원인 | ✗ 기각 |
| 새 scheduler/lock 서비스 | provider request 수 동일, 2 worker 상태와 lease 추가 관리 | ✗ 기각 |
| 새 scheduler/lock 서비스(계속) | cursor/관측 원자성에 DB fencing 필요, 비용 견적과 계측 자료 0건 | ✗ 기각 |
| JVM 로컬 scheduler 1 instance 가정 | 배포, 재시작, 확장에서 instance 수 보장 불가 | ✗ 기각 |
| JVM 로컬 scheduler 1 instance 가정(계속) | 2대 시 같은 window 2회 실행(80 pages/day), 저장소는 다중 instance 전제(ADR-0107) | ✗ 기각 |

- ADR-0053 gate 문구와 lease 패턴 근거: `ADR-0053:21-22,76-95`
- 이 ADR: 새 인프라 도입 주장 0건

## 검증 상태와 한계

- 코드와 시험: 전체 `clean check` 검증(호스트 측정 lock 아래, no-cache)
- 미실시: host-timed 부하 측정, PayPal 실호출 지연, quota 측정, PostgreSQL 경합 실측
  - 시나리오 수치: 계획 입력
- 스키마 객체 2개 생성: `V23__payment_provider_reconciliation_checkpoint_and_pull_observation.sql`
  - V23 적용 뒤: 기동과 통합 시험이 같은 스키마 조회
  - V23 이전 상태의 새 jar: Flyway가 V23 적용, 별도 수동 작업 0건
- 거래 대조 차이: 로그만 기록
  - 운영자 조회 표와 metric: 미구현
- 거래 대조 따라잡기: 실행 1회 최대 31일(일별 윈도우마다 `advance`)
  - 31일 초과 공백: 다음 실행(24시간 뒤)으로 이월
  - checkpoint 부재 시 시작점: 어제 00:00 UTC, 그 이전 이력 대조 0건
- 20,000 captures/day와 0.1% loss: 계획 입력
  - 실제 webhook 유실률, PayPal 응답 지연, quota: 미측정
- pull 복구 도메인 경로: webhook과 동일, 완료 환불 원장 반영
  - 의미: "누락 webhook을 되돌린다", 대조 결과 새 분개 생성과 구분

## 롤백

- worker 빈과 두 scheduler 제거: 대조와 pull 복구 중단
  - payment/ledger 코드 경로 불변, webhook 처리 영향 0건
- 새 테이블 2개: worker 없이 잔존 여지
  - 관측 이력은 감사 자료, 삭제 0건
  - 재가동: checkpoint 마지막 성공 시각부터 재개
- 설정 스위치: 별도 0건
  - 차단 방법: `atlas.payment.provider`를 paypal 외 값으로 설정, 빈 등록 차단

## 재검토 조건

- 트리거: webhook 유실률 0.1% 가정과 큰 차이(예: 1% 이상)
- 트리거: PayPal quota/응답 지연 측정, 일일 호출 burst 문제
  - 조치: window 크기, 호출 시각, 재시도 정책 재결정
- 트리거: 하루 provider 행 100,000건 초과, 200페이지 이상
- 트리거: 한 run이 60초 lease renew만으로 미종료
  - 조치: 1일 window의 소구간 분할 또는 배치 크기 조정
- 트리거: 변경 dispute 2,500건(50페이지) 초과
- 트리거: 179일 초과 cursor gap 실발생
  - 조치: Disputes API 대체 경로 또는 별도 backfill 절차 검토
- 트리거: 2대 이상에서 같은 window same-owner 대기 관측
- 트리거: latency 예산 초과, 커넥션 점유 악화의 A/B 확인
  - 조치: ADR-0053 외부 lock gate 재검토(현재 전제: DB lease 충분)
- 트리거: 가장 오래된 due 작업이 15분간 60초 초과
- 트리거: 원인이 PostgreSQL 큐 폴링/락으로 측정
  - 조치: ADR-0053 broker gate 재검토
- 트리거: 운영자의 대조 차이 조회·처리 화면 또는 표 요구
  - 조치: discrepancy 영속화와 검토 흐름 추가
  - 현황: 로그 100건 제한
- 트리거: pull 적용 환불·분쟁의 webhook과 다른 결과
- 트리거: 같은 사실의 2회 반영 사례 관측
  - 조치: 관측 키와 도메인 경로 경계 재검토
- 트리거: checkpoint 31일 초과 지연, 한 실행 미수렴
- 트리거: 따라잡기의 운영 부담화
  - 조치: 실행당 window 수 확대 또는 별도 backfill
