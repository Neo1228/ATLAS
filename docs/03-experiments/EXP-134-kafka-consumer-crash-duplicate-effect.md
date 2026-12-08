# EXP-134: Kafka SIGKILL 중복 효과

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: ✓ 완료
- 날짜: 2026-11-30
- 관련:
  - [#806](https://github.com/Neo1228/ATLAS/issues/806)
  - [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0076](../02-decisions/adr/ADR-0076-reference-consumer-in-tests-only.md)
  - [EXP-082](EXP-082-event-consumer-contract.md), [EXP-089](EXP-089-kafka-outage-repeated.md)
  - [EXP-091](EXP-091-kafka-first-delivery-order.md), [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md)

**결론: `dedupe` arm 중복 효과 0건(재전달 20건, 건너뜀 5건), `nodedupe` 대조군 중복 5건. 멱등 키가 효과 중복을 제거.**

## 문제

소비자가 부수 효과를 DB에 커밋한 뒤 Kafka offset 커밋 전에 SIGKILL로 죽으면, 같은 그룹의 재시작은 커밋하지 못한 구간을 다시 읽는 조건. 그때 부수 효과가 한 번만 적용되는가, 아니면 중복되는가

## 계약

- [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md) 20행: relay는 lease를 선점하고 짧은 읽기 트랜잭션으로 읽은 뒤 **트랜잭션 없이** Kafka로 전송
- cursor는 같은 lease일 때만 전진하고, 전송 실패 시 cursor를 그대로 두어 재시도로 전달
- 중복은 consumer가 `event-id`(`workflowId:aggregateVersion`) 헤더로 필터
- [ADR-0076](../02-decisions/adr/ADR-0076-reference-consumer-in-tests-only.md) 16행: `ReservationEventReferenceConsumer`의 적용은 `(workflowId, aggregateVersion)`마다 한 번이고, 적용 표시와 부수 효과는 한 트랜잭션이며, offset commit은 적용 뒤에 별도 수행(at-least-once)
- 즉 relay의 at-least-once 전달과 소비자의 멱등 적용을 합쳐 효과의 exactly-once를 구성. 이 실험은 그 소비자 쪽 전제, 특히 "효과 커밋 완료 → offset 커밋 없음" 구간을 고정

## 측정 조건

- 하네스: `load-tests/kafka-crash/run-kafka-crash.sh`. 프로브 `load-tests/kafka-crash/KafkaCrashProbe.java`는 `ReservationEventReferenceConsumer.apply`의 트랜잭션을 그대로 옮긴 테스트 전용 구현
  - 중복 제거 표시, 단조 상태, 부수 효과를 한 PostgreSQL 트랜잭션에 쓰고 offset은 별도 커밋
- 스택: `load-tests/kafka-outage/compose.yaml`에서 `order-postgres`와 `kafka`만 기동
- relay와 application JVM은 미기동, 토픽 계약(key=`workflowId`, `event-id` 헤더, `schemaVersion=1`)에 맞춰 프로브가 직접 N건 발행
- relay 쪽 손실, 중복, 순서는 EXP-089/091/100의 범위
- 입력: N=20, K=5, 파티션 1개, 반복 1회
  - 첫 소비자는 효과 5건을 각각 커밋한 뒤 마커를 쓰고 commit 없이 대기
  - 하네스가 마커를 보고 `docker kill --signal=KILL`로 종료 → 같은 그룹으로 재시작해 끝까지 읽고 commit
- 판정 집계 항목:
  - 효과 테이블 행 수, `(workflow_id, aggregate_version)` distinct 수, 중복 행 수
  - 그룹의 committed offset, 컨테이너 exit code
  - offset@kill이 비어 있지 않거나 효과@kill이 5가 아니면 그 실행은 이 항목을 재현하지 못한 것
- arm:
  - `dedupe`: 참조 소비자 계약(표시+상태+효과 한 트랜잭션). 기대 중복 0
  - `nodedupe`: 표시도 단조 가드도 없는 소비자, 기대 중복 K=5, 0 중복 결과의 계측 가능성을 보이는 음성 대조군
- 호스트: 측정 잠금 아래 실행. 시작/끝 load1과 다른 `atlasexp` 스택 유무를 arm마다 기록
  - `dedupe`: load1 5.68 → 5.56, 다른 실행 중 스택 0건
  - `nodedupe`: load1 5.56 → 6.18, 다른 실행 중 스택 0건

## 결과

| arm | events | effects@kill | effects after restart | unique | duplicate effects | max copies | restart read | dedupe skipped | offset@kill | offset@end | exit |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: |
| `dedupe` | 20 | 5 | 20 | 20 | **0** | 1 | 20 | 5 | 미커밋(0) | 20 | 137 |
| `nodedupe` | 20 | 5 | 25 | 20 | **5** | 2 | 20 | 0 | 미커밋(0) | 20 | 137 |

### kill 지점

| 시점 | 관측 | `dedupe` | `nodedupe` |
| --- | --- | ---: | ---: |
| 효과 K건 커밋 뒤 | `reservation_event_effect` 행 | 5 | 5 |
| offset 커밋 전 | 그룹 committed offset | 미커밋(0) | 미커밋(0) |
| SIGKILL | 컨테이너 exit code | 137 | 137 |
| 같은 그룹 재시작 | 다시 읽은 레코드 | 20 | 20 |
| 재시작 적용 | 새 효과 / 건너뜀 중복 | 15 / 5 | 20 / 0 |

### 해석

- `dedupe` arm은 효과 5건을 커밋한 뒤 offset 커밋 없이 종료, 재시작이 20건을 다시 읽었지만 중복 효과 0건. 재전달된 5건은 `(workflowId, aggregateVersion)` 표시와 충돌해 건너뛰었고, 남은 15건만 새 효과 생성
- `nodedupe` 대조군은 같은 kill 지점에서 중복 효과 5건 생성. 이 값이 K=5와 일치해야 "0 중복"이 계측 부재가 아니라 실제 부재라는 증거
- 따라서 이 조건에서 at-least-once 전달은 소비자의 멱등 키가 있을 때 효과 중복 0
  - offset 커밋을 효과 커밋과 분리한 것 자체가 exactly-once를 주지 않는 구조
  - 중복 차단은 같은 트랜잭션의 표시와 효과, 그리고 그 표시를 재전달에서 다시 보는 구조

## 판단

**at-least-once 재전달에서 멱등 키가 효과 중복 0건(dedupe), 키 없으면 중복 K=5건(nodedupe).**

## 한계

- 소비자는 제품 구현이 아니라 `ReservationEventReferenceConsumer.apply`를 옮긴 테스트 전용 프로브, 운영 소비자 0건(ADR-0076)
- 정본 테스트로 승격하려면 참조 소비자를 별도 프로세스로 띄우는 테스트 진입점 배치
- 단일 파티션 / 소비자 1개 / N=20 / 반복 1회. 다중 파티션 리밸런스 / 소비자 2대 / 긴 broker 장애 / 대량 재전달은 범위 밖
- 효과가 DB 밖(HTTP, 다른 저장소)이면 표시와 효과를 한 트랜잭션에 결합 불가
- 그 경우 재전달 window K만큼 중복 가능성이 있고, 효과 쪽 키로 따로 멱등성 보장
- 이 실험은 그 경우를 증명 범위 밖
- relay를 거치지 않고 토픽에 직접 발행. relay의 손실, 중복, 첫 전달 순서는 EXP-089/091/100의 범위
- 시간 값은 판정에 미사용. 결론은 행 수와 offset, exit code

## 재현

```sh
load-tests/kafka-crash/run-kafka-crash.sh
```

원자료와 실행별 출력은 저장소 미커밋. 집계값의 정본은 위 표
