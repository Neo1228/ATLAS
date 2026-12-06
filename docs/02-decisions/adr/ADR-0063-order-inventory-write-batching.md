# ADR-0063: 주문 재고 lease-fenced batching

- 상태: Accepted — 구현, 통합 검증 완료
- 날짜: 2026-11-22
- 결정 ID: [D-126](../../00-governance/decision-log.md#d-126)
- 관련 결정: [ADR-0046](ADR-0046-order-payment-transactional-outbox.md)(외부 결과와 owner 적용의 분리), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)(order inventory reservation workflow)
- 측정: [EXP-053](../../03-experiments/EXP-053-inventory-location-failure-load.md)(coordinator 병목 분해), [EXP-058](../../03-experiments/EXP-058-order-reservation-submit-capacity.md)(submit service-level probe)

## 문제

- 측정 출처: [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)의 분산 coordinator 처리량([EXP-053](../../03-experiments/EXP-053-inventory-location-failure-load.md) 병목 분해)
- 입력 조건: 같은 1,000 order/s × 30초, 변형당 1회
- 원격 inventory를 즉시 응답 stub으로 교체한 조건: 완료 처리율 343.9 workflow/s 포화
- 변형 중 최고값: 470.9 workflow/s(변형 5종 범위 311.7–470.9)
- order당 `pg_stat_database` transaction 진단값: 수정 전 7.79, 수정 후 7.86
- 요구: 외부 호출의 transaction 밖 배치 원칙 유지와 order DB commit 횟수 감소
- 보존 계약: 기존 lease token fencing, location idempotency

## 결정

1. `LocationReservationService.submit` 적용 범위
   - durable workflow intent 생성/replay와 첫 lease claim: 한 짧은 local transaction에서 실행
   - remote inventory HTTP 요청: transaction commit 뒤에만 시작
2. 새로 claim한 workflow의 모든 location command가 `PENDING`인 조건
   - coordinator: 각 remote 결과를 메모리에 수집
   - 모든 remote 호출: DB transaction 밖에서 실행
3. remote 결과 수집 후 한 local transaction에서 lease-token 조건 확인
   - location command 전이와 parent workflow 상태 동시 저장
   - 어느 location write나 parent write라도 lease fencing 조건 불충족 시 transaction 전체 rollback
4. 원격 호출 결과가 확정 실패, 재시도 가능 실패, 예약 만료인 경우
   - 이미 알려진 location 결과와 workflow 전이: 같은 local transaction에서 기록
   - 필요한 보상 호출: transaction 밖에서 실행
5. 취소, process crash, lease loss 뒤 원격 상태 확정 불가 시: 기존 workflow와 같은 location idempotency key로 재시도
   - 취소 lease fencing 선적용 시 예전 worker의 buffered 결과 commit 배제
   - durable cancellation recovery: 원격 tombstone으로 마무리
6. 일부 location 상태가 이미 durable한 기존/복구 workflow: 기존 incremental processing 경로 유지
   - 여러 workflow를 한 transaction에 섞는 cross-workflow batch: 추가 배제
7. recovery worker 기본 batch/cadence와 동시성: 이 변경만으로 조정 배제
   - 1,000 order/s 목표: 여전히 미달. 운영 용량과 SLO 주장 배제

## 대안과 trade-off

| 대안 | 결과 |
|---|---|
| Remote HTTP 호출 전체를 DB transaction 안에 수행 | connection/transaction 점유, 원격 성공 뒤 rollback 불일치 |
| Location마다 독립 transaction으로 즉시 저장 | 복구는 단순하나 기존 DB commit 비용 감소 미확보. fresh all-pending 경로에서 대체 |
| 여러 workflow 결과를 하나의 공통 transaction으로 묶기 | 개별 lease 만료와 부분 실패의 격리, rollback 범위 복잡으로 제외 |
| Broker/outbox로 coordinator 결과 저장을 비동기화 | 같은 DB 상태 전이를 다른 consumer로 이동. 실측 병목 제거 근거 부족으로 보류 |

## 검증과 한계

- 측정 조건: [EXP-058](../../03-experiments/EXP-058-order-reservation-submit-capacity.md)의 PostgreSQL 18.6 Testcontainers, MockWebServer 단일 host 비교
- 규모: workflow 1,000개/cell, 변경 전 1회, 변경 후 2회 중 최근값
- `xact_commits / workflow` 진단값(concurrency 1, 2, 4, 8)
  - 변경 전: 6.811/6.795/6.724/5.902
  - 변경 후: 3.959/3.919/3.604/3.602
- 처리량(같은 concurrency 순서)
  - 변경 전: 52.19/96.18/172.00/339.44 workflow/s
  - 변경 후: 59.03/113.77/199.73/358.84 workflow/s(+5.7–18.3%)
- 한계: 실행별 측정치. 일반 개선률 보장 배제
- concurrency 32 1회 실행
  - 처리량: 528.99 workflow/s(합성 목표 1,000 workflow/s의 52.9%)
  - p95 95.49 ms, p99 109.212 ms
  - 목표 미달
  - probe `추가 검증`(EXP-058): public HTTP ingress, 실제 inventory DB/network, multi-process replica
- test 수 시점 구분
  - 재번호와 테스트 정리 전 실행: `./gradlew clean check --no-build-cache --rerun-tasks`
  - 결과: 전체 604 tests, failure/error 0, opt-in capacity probe 2건 skipped 통과
  - 실행 시점: 2026-11-23 정리 이전. 정확한 실행일 미기록
  - 같은 실행 통과: coordinator, 원격 checkout 통합 test, Frankfurter provider test
  - `604`: 당시 기준선. 현재 값 아님
  - 이후 저장소에서 제거한 과거 harness이자 test(현재 test 아님): opt-in capacity probe 2건, `OrderInventoryReservationConfigurationTest`
  - 제거한 probe 클래스: `OrderInventoryReservationSubmitCapacityProbeTest`, `OrderInventoryRecoveryCapacityProbeTest`
  - 2026-11-23 no-cache `clean check` 현재 값: 전체 746 tests, skipped/failure/error 0([ADR-0058](ADR-0058-distributed-fulfillment-stage-one-baseline.md) 검증 절)
  - 604와 746: 코드 구성 차이로 비교 배제
  - 제거한 submit probe 6개 concurrency cell([EXP-058](../../03-experiments/EXP-058-order-reservation-submit-capacity.md))과 recovery probe 24개 two-location cell([EXP-056](../../03-experiments/EXP-056-order-inventory-recovery-capacity.md)): 당시 모두 성공

## 재검토 조건

- 같은 조건 반복 실험에서 commit 증가 확인 또는 p95/p99, queue age의 예상 외 악화
- 실제 다중 process/replica 실험에서 remote idempotency와 cancellation fence의 복구 보장 실패
- 1,000 order/s 목표 재승인 조건
  - public API부터 order DB, inventory DB까지 고정 자원 end-to-end workload 실행
  - 병목 분리 대상: DB statement/lock, connection wait, remote latency
  - 위 분리를 포함한 근거 확보

## 검증 상태

- batching 처리량: `측정`(EXP-053 / EXP-058, PostgreSQL 18.6 Testcontainers, MockWebServer 단일 host)
- concurrency 32: `측정`(528.99 workflow/s, 합성 목표 1,000의 52.9%, 1회)
- 개선률 일반화: `가정`(실행별 측정치, concurrency 32 1회)
- public ingress, 실제 inventory DB, multi-process replica: `추가 검증`(EXP-058 probe 확장)
- 1,000 order/s 재승인: `운영 게이트`(end-to-end 고정 자원 workload)
