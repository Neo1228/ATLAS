# ADR-0064: 주문 재고 recovery lease 직전 부여와 연장

- 상태: Accepted — 구현, 통합 검증 완료
- 날짜: 2026-11-22
- 결정 ID: [D-127](../../00-governance/decision-log.md#d-127)
- 관련 결정: [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)(order inventory reservation workflow), [ADR-0062](ADR-0062-order-recovery-backlog-observability.md)(recovery backlog age 관측)
- 측정: [EXP-056](../../03-experiments/EXP-056-order-inventory-recovery-capacity.md)(backlog 처리량), [EXP-059](../../03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md)(two-JVM correctness smoke)

## 문제

- 기존 recovery poll 방식
  - claim: 최대 100개 workflow, 한 transaction
  - lease: 모두 같은 30초 `lease_until` 부여
  - 처리: 부여 뒤 순차 실행
- inventory HTTP read timeout: 기본 2초, 호출 위치에 따라 6초까지 설정
- 느린 원격 응답 연속: 아직 시작하지 않은 workflow lease의 처리 대기 중 만료
- 다른 replica의 재claim: 두 worker가 같은 idempotency key로 원격 요청 전송
- 결과: backoff와 `max-attempts` 소모. lease 획득 횟수가 업무 처리 시도 횟수처럼 증가
- Token fencing: 오래된 결과의 DB 반영 차단
- fencing 한계: 이미 발행된 원격 호출과 불필요한 attempt 증가는 복구 불가
- poll 내 due 조회: 매번 현재 시각 기준 반복
  - 새로 예약된 짧은 backoff retry: 같은 poll에서 즉시 재선택
  - 결과: 연속 실패의 빠른 소모

## 결정

1. `recoverDue(batchSize)`: poll 시작 시 `dueThrough` cutoff 1회 고정
   - `batchSize`: poll당 처리 상한. 사전 claim 수 아님
2. Repository: `FOR UPDATE SKIP LOCKED` 포함 atomic CTE update로 due workflow 1개만 claim
   - Coordinator: claim 직후 외부 호출 수행 뒤 다음 workflow claim
   - 각 workflow lease: remote work 실제 시작 직전 생성
   - 효과: 순차 batch 후속 작업의 대기 중 만료 배제
3. `next_attempt_at`이 poll 시작 cutoff보다 뒤인 workflow: 같은 poll에서 재선택 배제
   - Backoff에 따라 다음 scheduler poll에서 재시도
4. `WorkLease`: lease expiry 함께 보유
   - Remote call 전 lease 잔여 시간 절반 이하: 동일 workflow/token과 아직 유효한 lease 조건으로 `lease_until`만 연장
   - Token 교체 또는 lease 만료: 연장 배제, 원격 호출 중단
   - 만료 token: 재사용 배제
5. Application startup: `lease-duration / 2`가 inventory connect timeout + read timeout + 1초 safety margin보다 긴지 검증
   - 원격 호출: 계속 transaction 밖에서 실행
6. Worker thread 수, scheduler cadence, batch 기본값: 변경 배제
   - claim의 workflow별 transaction 분리: 대량 backlog에서 DB claim commit 비용 증가 여지
   - 용량 변화: [EXP-056](../../03-experiments/EXP-056-order-inventory-recovery-capacity.md)로 재측정. 1,000 order/s 운영 목표 달성 주장 배제

## 대안과 trade-off

| 대안 | 결과 |
|---|---|
| 같은 expiry로 전체 batch를 계속 claim | batch 대기 시간 동안 lease 만료 가능으로 제외 |
| lease 기간을 `batchSize × timeout`만큼 늘림 | takeover 200초(100×2초), 600초(100×6초), 30초 lease의 6.7–20배 |
| bulk claim 뒤 전체 batch를 병렬 executor로 처리 | bounded concurrency와 shutdown, backpressure 계약 추가. 도입 근거 부족 |
| 한 workflow씩 atomic claim 후 즉시 처리 | claim transaction 증가, lease와 remote 시작 일치, 재실행 배제, 현재 선택 |

## 검증과 한계

- 검증 대상: `LocationReservationServiceIntegrationTest`(PostgreSQL integration, 2026-11-23 no-cache 실행 15건 통과)
- `recoveryClaimsEachWorkflowImmediatelyBeforeProcessing`: batch 첫 workflow의 원격 응답 대기 중 후속 workflow lease/attempt 사전 부여 배제 검증
- `retryDoesNotStealAnActiveWorkflowLease`, `expiredLeaseCannotBeRenewedByItsOldToken`: 다른 poller 처리 중 오래된 poller의 중복 remote call 배제 검증
- 시점별 기준선(현재 값 아님)
  - 통과 4개 test: `LocationReservationServiceIntegrationTest` 15건, `AccountAuthenticationIntegrationTest` 12건, `FrankfurterExchangeRateProviderTest` 2건, 제거된 `OrderInventoryReservationConfigurationTest` 2건
  - full uncached 실행: `./gradlew clean check --no-build-cache --rerun-tasks`, 총 604 tests, failure/error 0, opt-in capacity probe 2건 skipped
  - 실행 시점: 2026-11-23 정리 이전. 정확한 실행일 미기록
  - 이후 제거한 과거 harness/test(현재 test 아님): `OrderInventoryReservationConfigurationTest`, opt-in capacity probe 2건
  - 제거한 probe 클래스: `OrderInventoryReservationSubmitCapacityProbeTest`, `OrderInventoryRecoveryCapacityProbeTest`
  - 2026-11-23 no-cache `clean check` 현재 값: 전체 746 tests, skipped/failure/error 0
  - 같은 실행 통과: `LocationReservationServiceIntegrationTest` 15건, `AccountAuthenticationIntegrationTest` 12건, `FrankfurterExchangeRateProviderTest` 1건([ADR-0058](ADR-0058-distributed-fulfillment-stage-one-baseline.md) 검증 절)
  - 제거한 recovery probe [EXP-056](../../03-experiments/EXP-056-order-inventory-recovery-capacity.md) 24개 cell: 당시 모두 `RESERVED` 종료
- [EXP-056](../../03-experiments/EXP-056-order-inventory-recovery-capacity.md) matrix
  - 조건: one-run two-location finite backlog matrix, cell당 1회, backlog 1,000 workflow
  - 최고 775.00 workflow/s(poller object 32개, batch 50): 합성 1,000 workflow/s의 77.5%, 미달
  - 환경: 같은 JVM, 즉시 성공 MockWebServer, tight-loop polling
  - 미포함: 실제 scheduler cadence, public ingress, inventory DB latency, multi-process capacity
  - 별도 25-workflow two-JVM correctness smoke(1회): [EXP-059](../../03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md) 기록. 처리량 근거 아님

## 재검토 조건

- 실제 다중 replica에서 `lease_until` 만료와 claim 경쟁 발생 시 관측 항목
  - DB lock wait, lease-loss 횟수, duplicate remote requests, attempt-count 상승
- claim transaction의 새 병목 확인 시 비교 변경 대상
  - worker per-poll budget, bounded parallelism, claim batch size
  - 비교 조건: 같은 고정 자원과 지연 분포
- 처리량만을 이유로 긴 lease나 무제한 병렬화 도입 배제
