# EXP-065: 동시 claim과 cancel의 상태 어긋남

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `12 threads`, S/P `-`

- 질문: 같은 주문 workflow에 claim 1건과 cancel 2건(중복 포함)이 동시에 도착해도 상태와 예약이 어긋나지 않고 재고가 한 번만 움직이는가?
- 상태: 탐색 실험. [EXP-064](EXP-064-location-fault-convergence.md)와 같은 메모리 location 모델 사용, 코드 동작 변경 0건
- 날짜: 2026-11-23
- 관련: [ADR-0064](../02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md), [EXP-064](EXP-064-location-fault-convergence.md), 테스트 `LocationFaultConvergenceIntegrationTest.concurrentClaimAndCancelOnTheSameWorkflowNeverDiverge`

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | - |
| VU/thread | 12 threads |
| duration | - |
| dataset | 40 orders; 2 locations |
| 공식 | 공식 미적용 (rate 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Concurrency assertions only; no rate |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 왜 했는가

- 기존 테스트: claim 뒤 취소, 중복 취소의 순차 확인만
- 기존 테스트 범위: claim 뒤 취소, 중복 취소의 순차 확인까지
- location은 claim된 재고의 cancel을 `INVALID_STATE`로 거절
- claim 선승 시 coordinator의 restore 전환, 재고 복원 필수

질문: 이 경로의 동시성 정합성

## 방법

- 주문 40건 사전 `RESERVED` 생성
- workflow마다 `claim` 1건, `cancel` 2건을 12개 스레드로 동시 전송
- 호출 순서는 seed 7로 혼합 고정
- 실행 조건: 장애 없음, 장애 폭풍 동시 주입(EXP-064와 같은 확률)
- 확인 항목:
  - 예외 누출 0
  - 진행 중 workflow 0
  - 주문과 location 어긋남 0
  - 주인 없는 예약 0
  - 재고 보존
  - `CANCELLED` workflow: 어느 location에도 예약 0
  - `CLAIMED` workflow: 두 location 모두 `CLAIMED`

## 결과

| 조건 | 최종 상태 | claim이 먼저 이겨 `CLAIMED` 응답을 받은 workflow | 어긋남 | 주인 없는 예약 | 남은 재고 보유 |
| --- | --- | --- | --- | --- | --- |
| 무장애 | `CANCELLED` 40 | 11 (5회 모두 11) | 0 | 0 | 0 |
| 장애 폭풍 | `CANCELLED` 40 | 6~8 (5회) | 0 | 0 | 0 |

5회 반복 전부 통과

## 해석과 한계

- claim 선승 뒤에도 cancel의 재고 복원, 40건 모두 `CANCELLED` 수렴
- claim 우선 경로 restore 보상의 이 경쟁 동작 확인
- **장애 없는 경우의 11은 타이밍 다양성 증거 아님**
- 호출 순서 seed 고정, 동일 조건으로 5회 모두 11
- 스레드 타이밍이 매번 달랐다고 단정 불가
- 장애를 섞은 경우의 6~8 변동만 타이밍과 장애 영향이 섞인 값
- 이 테스트는 cancel이 항상 두 번 들어오므로 끝은 항상 `CANCELLED`
- cancel이 없는 경로(`CLAIMED`로 끝나는 동시성)와 claim 응답 유실 뒤 재시도는 이 실험 범위 밖
- `CLAIMED` 분기 단언: `설계상 제외`(이 입력은 cancel이 항상 두 번 들어와 끝이 `CANCELLED`)
- location은 메모리 모델, 실제 서비스 행 잠금 동작은 `가정`(코드 독해 수준)
- 새 결함 미발견, 결함 부재의 증거 아님

## 재현

```sh
./gradlew :atlas-application:test --tests 'com.atlas.order.LocationFaultConvergenceIntegrationTest'
```

## 검증 상태

- 동시 claim / cancel 수렴: `측정`(5회 반복, 40건 전건 `CANCELLED`)
- 장애 혼재 타이밍 변동: `측정`(6~8 변동, 타이밍과 장애 영향 혼재)
- `CLAIMED` 종료 분기, claim 응답 유실 재시도: `설계상 제외`(이 입력 / 하네스 범위 밖)
- 실제 서비스 행 잠금 동작: `가정`(메모리 모델, 코드 독해 수준)
