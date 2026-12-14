# EXP-089: Kafka broker 장애 10종 반복에서 relay의 이벤트 무손실·키별 순서 보존 여부

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `20 workflows/s (~40 events/s)`, VU `VU 미해당: producer 1, consumer group 1`, S/P `-`

- 질문: [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md)의 relay(`ReservationEventWorker` → `KafkaReservationEventPublisher`)에서 broker 중단/사망/지연 조건의 이벤트 무손실, 키(workflowId)별 순서 보존, 중복 건수와 발생 조건, broker 복구 뒤 밀린 이벤트의 전달 완료 여부
- 상태: 탐색 완료, #644 첫 전달 역행의 producer/broker mechanism은 [EXP-091](EXP-091-kafka-first-delivery-order.md)의 broker dump 규명, 실제 앱 경로는 [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md)의 별도 측정
- 날짜: 2026-11-25
- 관련: [ADR-0082](../02-decisions/adr/ADR-0082-relay-batch-size-and-producer-log.md), [EXP-072](EXP-072-kafka-outage-relay.md)(n=1, 하네스 미공개), [EXP-078](EXP-078-relay-lease-length.md)(lease 길이), [EXP-082](EXP-082-event-consumer-contract.md)(소비자 참조 구현), [EXP-085](EXP-085-fault-injection-repeated.md)(같은 구조의 하네스), [EXP-068](EXP-068-stage-evidence-map.md)(6단계 표), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), 이슈 [#638](https://github.com/Neo1228/ATLAS/issues/638)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 20 workflows/s (~40 events/s) |
| VU/thread | VU 미해당: producer 1, consumer group 1 |
| duration | 10s + outage + 20s |
| dataset | workflow v1/v2; 3 partitions |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | n=5; 10-minute outage excluded |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- 이벤트 누락, 키별 순서, 중복: `측정`(조건 10종 × n=5, stop/kill -9/pause/지연/손실, 누락 0)
- batch 크기 전후 중복: `측정`(각 n=5, 순열 검정, 다중비교 보정 미적용 → 탐색 신호)
- 첫 전달 순서 역행 원인: `추가 검증`([#644](https://github.com/Neo1228/ATLAS/issues/644), EXP-091 broker dump / EXP-100 실제 스택)
- 10분 이상 outage / application restart: `설계상 제외`(V1 startup/lease recovery 범위 밖, 재검토 조건 명시)
- broker replication/failover / `min.insync.replicas`: `설계상 제외`(KRaft 단일 노드 RF=1)
- 소비자 그룹 리밸런스: `설계상 제외`(EXP-082가 파티션 2개 / 소비자 2개로 별도 확인)

## 왜 했는가

- 측정 완료: 네트워크 delay2s/delay6s/loss25%, 3-partition topic, pause45s(send-timeout 10s, lease 30s 초과)
- `설계상 제외`: 10분 outage, burst-loss, broker replication/failover, Kafka+DB 동시 장애, application restart(단일-node suite). 근거는 아래 실행 범위 밖 결정과 재검토 조건
- EXP-105 decision/revisit triggers: 아래 절

## 가설 (실행 전에 적음)

- 판정 지표: 전부 개수와 불변식
- 시간 값(소진 시간): 공유 머신이라 맥락 정보, 판정 제외

- **H1 누락 0**: 모든 조건·모든 실행의 이벤트 로그 테이블 `(workflow_id, aggregate_version)` 전부 토픽 존재. 근거: cursor는 모든 broker ack(`acks=all`) 뒤에만 전진, `KafkaReservationEventPublisher.publish`의 `allOf(...).get(timeout)` 통과 시에만 `advanceFenced` 호출
- **H2 키별 순서 보존**: 각 workflowId의 첫 전달 기준 `aggregateVersion` 엄격 증가(위반 0). 파티션 3개·동일 키는 동일 파티션. 중복 재전달의 높은 버전 뒤 낮은 버전 재적재("역행 재전달")는 H2 위반 아님, 별도 집계([EXP-072](EXP-072-kafka-outage-relay.md) 44건)
- **H3 중복 가능성과 조건별 분기**:
  - 대조군: 0
  - `stop`·`kill -9`: 요청의 broker 미도달로 중복 0 또는 극소([EXP-072](EXP-072-kafka-outage-relay.md) 0). 반증 가능성: 중단 직전 요청의 broker 기록과 ack 유실 시 중복 발생
  - `pause`: 응답만 정지, send-timeout(10초) 이하(8초) 0, 초과(20, 45초) 1건 이상
  - 상한(느슨한 추정): 한 이벤트 사본 수는 `1 +` 그 이벤트 묶음의 실패 횟수 이하, 한 실행 중복 합계는 그 실행 이벤트 수(=모든 이벤트 1회 추가) 이하. 상한 위반은 relay의 동일 묶음 반복 전송이라는 발견으로 기록
- **H4 회복 수렴**: broker 복구 뒤 90초 안 cursor의 로그 끝(최대 `event_seq`) 도달과 lag 0. application 2대 생존으로 lease(30초)의 회복 방해 0(실패 묶음 즉시 `releaseLease`). 가정 오류 시 lease 초과 지연 관찰
- **H5 장애 중 cursor 정지**: broker 도달 불가 구간(장애 시작 2초 뒤부터 복구까지)의 cursor 무이동. 이동은 ack 없는 cursor 전진의 증거. 네트워크 지연·손실 조건은 broker 도달이므로 검사 대상 아님
- **H6 네트워크 지연/손실**: 응답 2초 지연 조건은 모든 묶음의 send-timeout 내 완료로 중복 0. 6초 지연(producer `request.timeout.ms` 5초 초과)은 전송 실패/재시도로 중복 발생, 누락 0. 손실 25%는 속도 저하만, 누락 0
- **H7 이벤트 생산 무영향**: 이벤트는 workflow 상태와 같은 트랜잭션의 DB 적재로 broker 장애와 무관한 목표 개수 생산(producer의 broker 비의존)

## 조건

고정 입력(아래 값은 실행 전 확정):

| 항목 | 값 |
| --- | --- |
| 스택 | order PostgreSQL 1개(`postgres:18.6`), Kafka 1대(`apache/kafka:3.9.1`, KRaft 단일 노드, 토픽 파티션 3개, 복제 1개), relay를 켠 application 2대(같은 jar, 같은 cursor lease를 경쟁) |
| relay 설정 | 기본값 그대로: batch-size 500, poll-interval 0.2초, send-timeout PT10S, lease-duration PT30S |
| 생산 | 초당 20 workflow 고정 속도. workflow마다 `PENDING` insert(v1)와 약 1초 뒤 `RESERVED` update(v2)로 이벤트 2건 |
| 장애 시점 | 부하 시작 10초 뒤. 부하 길이 = 10초 + 장애 길이 + 20초(최소 40초) |
| 반복 | 조건마다 n=5. 조건마다 스택을 새로 띄우고 같은 스택에서 5회 반복(각 회는 새 workflow 집합으로 구분) |

| 조건 | 장애 |
| --- | --- |
| `control` | 미적용 |
| `stop10` | `docker stop`, 10초 뒤 `docker start` |
| `kill10` | `docker kill`(SIGKILL), 10초 뒤 `docker start` |
| `pause8` | `docker pause` 8초(send-timeout 10초보다 짧음) 뒤 `unpause` |
| `pause20` | `docker pause` 20초(send-timeout보다 길고 lease 30초보다 짧음) |
| `pause45` | `docker pause` 45초(send-timeout과 lease보다 김) |
| `kill45` | `docker kill`, 45초 뒤 `docker start`(send-timeout과 lease보다 긴 연결 거부) |
| `delay2s` | broker 컨테이너 송신 쪽에 `tc netem delay 2000ms 500ms`를 20초 |
| `delay6s` | `tc netem delay 6000ms 500ms`를 20초(producer `request.timeout.ms` 5초보다 큼) |
| `loss25` | `tc netem loss 25%`를 20초 |

## 감사 방법

- 실행마다 이벤트 로그 테이블에서 이 실행 workflow의 `(workflow_id, aggregate_version)` 집합 읽기, 토픽 처음부터 끝까지 읽어 대조
- 대조 항목: 누락(DB 존재/토픽 부재), 예상 밖 메시지(토픽 존재/DB 부재), 중복(동일 키/버전 2회 이상), 키별 첫 전달 버전 역행(H2), 역행 재전달(정보용), 이벤트 로그 최대 `event_seq`와 cursor, 1초 간격 cursor, lag 표본 기반 H5/소진 시간 확인

## 하네스

- 경로: `load-tests/kafka-outage/`의 `run-kafka-outage.sh`(실행), `compose.yaml`(스택), `event_producer.py`(고정 속도 이벤트 생산), `outage_audit.py`(표본, 감사, 요약)
- 조건마다 새 compose 프로젝트(컨테이너, 네트워크, 볼륨 모두 `atlasexp=f3` 라벨) 생성, 같은 스택 5회 반복 뒤 삭제
- producer: HTTP·location 서비스 미경유, order DB에 workflow 직접 insert
- 이벤트: DB trigger(`order_inventory_record_workflow_event`)의 같은 트랜잭션 적재로 relay 이벤트 원천 동일, relay·Kafka 경로 무변경
- 범위 제외: 예약 HTTP 요청의 broker 장애 영향(EXP-072 담당)은 재측정 0건
- 네트워크 지연·손실: broker 컨테이너 namespace의 일회용 sidecar(`pumba-alpine-nettools`)에서 `tc netem` 적용

## 결과 1: 조건 10종 × n=5 (batch 500, 기본 설정)

| 조건 | n | 통과 | 생산 이벤트(실행당) | 토픽의 고유 이벤트 | 누락(합) | 중복 최소 / 중앙 / 최대 | 최대 사본 수 | 첫 전달 순서 위반(합) | 높은 버전 뒤 재전달 최소 / 중앙 / 최대 | 장애 중 cursor 이동(최대) | 복구 뒤 소진 s 최소 / 중앙 / 최대 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `control` | 5 | 5 | 1600 | 1600 / 1600 / 1600 | 0 | 0 / 0 / 0 | 1 | 0 | 0 / 0 / 0 | 0 | 0.6 / 1.3 / 1.5 |
| `stop10` | 5 | 5 | 1600 | 1600 / 1600 / 1600 | 0 | 0 / 0 / 8 | 2 | 0 | 0 / 0 / 0 | 0 | 0.6 / 0.8 / 1 |
| `kill10` | 5 | 5 | 1600 | 1600 / 1600 / 1600 | 0 | 0 / 0 / 0 | 1 | 0 | 0 / 0 / 0 | 0 | 0.7 / 0.9 / 1.6 |
| `pause8` | 5 | 5 | 1600 | 1600 / 1600 / 1600 | 0 | 0 / 0 / 0 | 1 | 0 | 0 / 0 / 0 | 0 | 0.5 / 0.7 / 1 |
| `pause20` | 5 | 5 | 2000 | 2000 / 2000 / 2000 | 0 | 156 / 316 / 385 | 3 | 0 | 55 / 135 / 169 | 0 | 0.5 / 0.5 / 0.5 |
| `pause45` | 5 | 5 | 3000 | 3000 / 3000 / 3000 | 0 | 151 / 234 / 256 | 3 | 0 | 55 / 95 / 108 | 0 | 0.5 / 0.9 / 1.4 |
| `kill45` | 5 | 5 | 3000 | 3000 / 3000 / 3000 | 0 | 0 / 0 / 0 | 1 | 0 | 0 / 0 / 0 | 0 | 0.5 / 0.6 / 1.2 |
| `delay2s` | 5 | 5 | 2000 | 2000 / 2000 / 2000 | 0 | 0 / 0 / 221 | 2 | 0 | 0 / 0 / 90 | 0 | 1.3 / 2.2 / 2.4 |
| `delay6s` | 5 | 5 | 2000 | 2000 / 2000 / 2000 | 0 | 3 / 39 / 130 | 3 | 0 | 0 / 0 / 40 | 0 | 0.7 / 1 / 2.7 |
| `loss25` | 5 | 5 | 2000 | 2000 / 2000 / 2000 | 0 | 0 / 0 / 0 | 1 | 0 | 0 / 0 / 0 | 0 | 0.5 / 0.6 / 0.8 |

- 검증 통과 기준: 누락 0, 예상 밖 메시지 0, 첫 전달 순서 위반 0, 키의 단일 파티션 존재, 토픽 전체 읽기, cursor의 로그 끝 도달, cursor 역행 0, 장애 중 cursor 이동 0. 모든 실행의 `event-id` 헤더, payload `eventId`는 `workflowId:aggregateVersion`과 일치
- 같은 스택 DB의 이전 실행 이벤트: 감사는 실행의 `idempotency_key` 접두사로 이 실행 workflow만 대조, 모든 실행의 DB 이벤트 전체 토픽 존재 여부는 별도 확인(누락 0)
- `kill`/`stop`: 요청의 broker 미도달로 중복 거의 0(`stop10`의 8건은 5회 중 1회). `pause`: 연결 유지/응답만 정지, send-timeout(10초) 초과 시 한 묶음 기록 뒤 실패 처리로 동일 묶음 재전송. `pause8`(시간 내) 5회 모두 0, `pause20`/`pause45` 5회 모두 151~385건
- 실행 결과: `delay6s` 5/5에서 3~130 duplicates; `delay2s` 5회 중 2회에서 161, 221 duplicates. 지연 2초 condition의 500ms jitter로 인한 producer request timeout 5초 초과 원인 설명은 아래 `EXP-105 종결 결과` jitter 0/500ms A/B로 검증
- 복구 뒤 소진 시간: 0.5~2.7초(맥락용). lease(30초)의 회복 방해 실행 0

## 결과 2: 발견 — 첫 전달의 순서 역행 3건

- `first_delivery_violations` 0 초과 실행 3건(모두 `pause20`, 누락 0)
- 증거(수치): 아래 "삭제한 파일의 내용" 절
- 형태: 같은 workflow의 v2가 v1 첫 전달보다 앞선 offset(중복 재전달 아님)
- 파티션 0의 offset 133~157에서 seq 387~415 다음 seq 764~798(416~763 건너뜀), offset 158에서 seq 387부터 재시작해 끝까지 전달

- 3건 모두 새 스택 `pause20`의 **첫 실행(run-1)**. 중복 발생 실행 90건 중 첫 실행 19건에서 3건, 나머지 71건에서 0건(Fisher 정확 검정 양쪽 p≈0.008, 사후 발견 패턴이라 탐색 수준). 조건 10종 × n=5 표(50회)와 전후 비교, 최종 실행 50회의 위반 0, 위반은 개발 중 실행과 보조 실행 39회 중 3건
- A/B(`pause20`, 원래 코드 8회, `batch.size` 증가 4회): 원래 코드 0/8, 변경 쪽 1/4 위반. 따라서 **이 변경의 위반 제거 결론 불가**. 원인의 큰 줄기는 이후 [EXP-091](EXP-091-kafka-first-delivery-order.md)의 segment dump 규명
- 영향: 소비자의 `aggregateVersion` 적용 순서 정렬(ADR-0067 한계 절, [EXP-082](EXP-082-event-consumer-contract.md)의 참조 소비자) 시 상태 역행 0, 누락 0. 이 실험의 H2(키별 첫 전달 순서)는 **일부 틀림**

## 결과 3: 설정을 바꾼 전후 (batch 크기와 producer 로그)

- 근거: [결정(D-148, ADR-0082)](../02-decisions/adr/ADR-0082-relay-batch-size-and-producer-log.md)의 두 변경 측정
- 조건: 같은 하네스/같은 호스트/n=5, 실행 시각 차이로 호스트 부하 동일성 미보장

| 조건과 설정 | n | 통과 | 누락(합) | 중복 최소 / 중앙 / 최대 | 첫 전달 순서 위반(합) | 앱 로그 줄 수 최소 / 중앙 / 최대 | 레코드별 producer ERROR 줄 최소 / 중앙 / 최대 | 소진 s 최소 / 중앙 / 최대 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `pause20` 전: batch 500 | 5 | 5 | 0 | 4 / 226 / 320 | 0 | 303 / 813 / 1725 | 4 / 191 / 420 | 0.5 / 0.5 / 0.7 |
| `pause20` 중간: batch 100 | 5 | 5 | 0 | 10 / 74 / 110 | 0 | 81 / 463 / 715 | 10 / 104 / 108 | 0.6 / 0.6 / 1 |
| `pause20` 후: batch 100, producer 로그 끔 | 5 | 5 | 0 | 4 / 104 / 108 | 0 | 28 / 34 / 274 | 0 / 0 / 0 | 0.5 / 0.7 / 0.7 |
| `pause45` 전: batch 500 | 5 | 5 | 0 | 73 / 232 / 249 | 0 | 1725 / 1801 / 2003 | 414 / 426 / 426 | 0.5 / 1.2 / 2.3 |
| `pause45` 중간: batch 100 | 5 | 5 | 0 | 84 / 108 / 135 | 0 | 501 / 518 / 1799 | 110 / 110 / 371 | 0.6 / 1.7 / 2.7 |
| `pause45` 후: batch 100, producer 로그 끔 | 5 | 5 | 0 | 24 / 108 / 108 | 0 | 55 / 57 / 311 | 0 / 0 / 0 | 0.5 / 0.6 / 1 |
| `delay6s` 후: batch 100, producer 로그 끔 | 5 | 5 | 0 | 108 / 108 / 110 | 0 | 31 / 32 / 285 | 0 / 0 / 0 | 0.6 / 0.7 / 1.4 |
| `delay2s` 후: batch 100, producer 로그 끔 | 5 | 5 | 0 | 0 / 0 / 0 | 0 | 0 / 0 / 244 | 0 / 0 / 0 | 0.6 / 0.8 / 1.1 |
| `control` 후: batch 100, producer 로그 끔 | 5 | 5 | 0 | 0 / 0 / 0 | 0 | 0 / 0 / 244 | 0 / 0 / 0 | 0.6 / 0.6 / 0.8 |
| `kill45` 후: batch 100, producer 로그 끔 | 5 | 5 | 0 | 0 / 0 / 0 | 0 | 1368 / 2370 / 2409 | 0 / 0 / 0 | 0.6 / 0.6 / 1.4 |

- 중복 상한: 한 묶음 실패 시 그 묶음 전체 재전송. batch 100의 `pause`·`delay6s` 중복 최대 108~110은 batch 크기(100) 근접, batch 500의 최대 385. `pause20` 중복 평균 181(batch 500) → 71.8(100)(순열 검정 단측 p=0.048), `pause45` 202.4 → 104.4(p=0.024). 두 검정 모두 n=5 대 5, 다중 비교 보정 미적용
- **이득 없는 곳**: `delay6s` 중앙값 39(batch 500) → 108(batch 100)로 **증가**(각 n=5, 검정 없음). 묶음 축소 시 시한 초과 묶음 빈도 증가 추정, `설계상 제외`(요청 단위 trace 부재, 원인 규명 범위 밖). batch 100의 전 조건 중복 감소 아님. 누락·순서는 모든 설정 동일(누락 0, 위반 0)
- 로그: producer 기본 `LoggingProducerListener`는 실패 레코드마다 payload 포함 ERROR 기록. `pause45` 앱 로그 batch 500 중앙 1,801줄(레코드별 ERROR 426줄), batch 100 518줄(110줄), listener 비활성 뒤 57줄(0줄). 실패는 publisher 예외, relay 실패 counter, 1분 1회 WARN으로 계속 노출. `kill45`는 listener 비활성에도 로그 1,368~2,409줄(Kafka client 자체 연결 실패 로그라 이 변경으로 미감소)
- 소진 시간: 설정 무관(0.5~2.7초, 맥락용)

## 가설 대조

| 가설 | 결과 |
| --- | --- |
| H1 누락 0 | 일치. 조건 10종 50회와 전후 비교, 최종 실행 합계 100회 누락 0(이벤트 22만 건 대조) |
| H2 키별 첫 전달 순서 | 일부 불일치. 위 100회 위반 0, 별도 39회 중 3건 위반(결과 2) |
| H3 중복은 조건에 따라 갈림 | 대체로 일치: 대조군 0, `kill`, `stop` 거의 0, `pause8` 0, `pause20/45` 151~385. 사본 수 최대 3, 한 실행 중복은 이벤트 수 이하 |
| H4 회복은 수렴 | 일치. 모든 실행의 90초 내(0.5~2.7초) 소진 |
| H5 장애 중 cursor 정지 | 일치. `stop`, `kill`, `pause` 모든 실행 이동 0 |
| H6 네트워크 | 일부 불일치: `delay2s` 5회 중 2회 중복(예측 0). `delay6s` 중복과 `loss25` 누락 0은 일치 |
| H7 생산 영향 0 | 일치. 모든 실행의 DB 이벤트 수 계획 동일(producer broker 비의존) |

## 편차

- 계획의 relay 설정 변경 0건, 데이터의 중복·로그가 설정 변경 지목(D-148)으로 전후 별도 측정
- 첫 전후 실행의 compose `RELAY_BATCH_SIZE` 기본값 500 직접 주입으로 애플리케이션 기본값 변경을 가림. 그 실행(중단 포함 15회 안팎) 폐기, compose 값 미지정 시 애플리케이션 기본값 사용으로 수정 후 재실행(`relay-env.txt`에 실제 값 기록)
- `batch.size` 변경: 가설 미지지로 rollback
- 보조 증폭 실행: 원래 코드 8회, 변경 4회에서 중단(예산)
- 생산: 계획한 초당 20 workflow, producer 틱 지연 최대 0.083초

## 이 결과가 증명하는 것과 아닌 것

- 증명: 이 스택/조건에서 broker `stop`, `kill -9`, `pause`, 지연, 손실, send-timeout/lease 초과 중단(45초)의 100회에서 이벤트 누락 0, 장애 중 cursor 정지, 복구 뒤 수렴. 중복은 `pause`/큰 지연에서 발생, batch 크기가 1회 실패의 중복 상한 결정
- 증명하지 못한 것:
  - 첫 전달 순서 역행의 원인(발견 1건). 낮은 버전의 높은 버전 뒤 도착이 아니라 높은 버전의 선행 첫 전달 형태이므로 `aggregateVersion` 미사용 소비자는 영향
  - 단일 broker 단일 노드·복제 1개. broker 장애 시 리더 선출, `min.insync.replicas`, `acks=all`의 의미 있는 시험 불가
  - 단일 호스트/공유 Docker VM/다른 실험 동시 실행. 시간 값은 맥락용, 판단은 개수/불변식
  - 소비자 그룹 리밸런스: 이 실험 범위 밖([EXP-082](EXP-082-event-consumer-contract.md)가 파티션 2개, 소비자 2개로 확인)
  - 장기 중단(10분 이상) 중 로그 증가/DB 부하, 장애 중 application 재시작, Kafka/DB 동시 장애: `설계상 제외`(V1 startup/lease recovery 범위 밖)
  - 예약 HTTP 응답: 이 실험 범위 밖(EXP-072가 응답 무영향 확인)
  - delay2s duplicate: jitter A/B 결과로 판정. `delay6s`의 batch 100 중앙값 증가 이유는 batch 단위 시한·retry 횟수 분리 측정 부재, 결정: causal mechanism은 범위 밖, batch 100은 이 조건에서 미채택, 대안은 request별 send/timeout trace, 재검토 조건은 운영의 delay6s급 요청 timeout 또는 batch 100 중복 증가 1건 관측 시 trace 추가
  - 중복 감소 검정: n=5 대 5, 순열 검정, 다중비교 보정 미적용. 이 수치는 탐색 신호로만 유지. 결정: 운영 기본 batch 100 유지(통계적 유의성 주장 없음), 재검토 조건은 같은 조건 n≥20/arm 사전 등록 비교 필요 시 재검정

## 재현

```sh
./gradlew :atlas-application:bootJar   # Colima 등 Docker VM이 jar 경로를 읽을 수 있어야 한다
CONDITIONS="pause20" RUNS=5 load-tests/kafka-outage/run-kafka-outage.sh
```

- 산출물: Git 제외 로컬 디렉터리의 `kafka-outage/<시각>/<조건>/run-<n>/`(git 제외)의 `result.json`, `samples.csv`, `topic-run.tsv`, 적용 로그 발췌, `summary.md` 요약
- 리소스 삭제: 실행 종료 시 compose 프로젝트 라벨 삭제, 실행 후 `atlasexp=f3` 라벨의 컨테이너/볼륨/네트워크 0개 확인
- 호스트 부하(`uptime` load average): 실행 전 13.5(첫 캠페인)에서 5.0(마지막)까지 변동

## 후속 제안(적용하지 않음)

- [#644](https://github.com/Neo1228/ATLAS/issues/644)의 원인 규명: 위반 실행의 producer 로그 수준 상향과 idempotent producer epoch 증가(`ProducerId set to 0 with epoch`)·offset 순서 대조. 새 스택 첫 실행 한정 이유(콜드 producer?)는 `acks`, `max.in.flight.requests.per.connection=1`로 확인
- 장기 중단·broker 재시작 중 application 재시작의 같은 하네스 조건 추가

## 삭제한 파일의 내용

- 삭제: [EXP-091](EXP-091-kafka-first-delivery-order.md)의 PR이 `EXP-089-evidence/` 파일 4개(JSON 3, txt 1, 합 약 2.6KB)를 저장소에서 제거
- 이유: 결과 파일의 저장소 비보관 방침, 증거 값은 아래 표로 이전
- 조건: 위반 3건 모두 `pause20`(부하 10초 뒤 broker `docker pause` 20초), relay 묶음 기본값(batch 500 이상, send-timeout PT10S, lease PT30S), workflow 1,000개(이벤트 2,000건) 열 의미: 토픽 사본 = 토픽에 실린 메시지 수, 고유 = `(workflowId, aggregateVersion)` 종류 수, 중복 = 사본 − 고유, 위반 = 키별 첫 전달 순서 위반 수(`outage_audit.py`의 `first_delivery_violations`), 높은 버전 뒤 재전달 = 이미 높은 버전을 받은 키에 낮은 버전이 다시 실린 수. 모든 실행에서 누락 0, 예상 밖 메시지 0, 파티션 변경 0, 최종 lag 0, 판정 `passed=false`(위반 때문)

| 증거 | run_id | 조건 | 토픽 사본 / 고유 | 중복 | 중복 키 / 최대 사본 | 위반 | 높은 버전 뒤 재전달 | 최대 lag | 장애 길이(s) | 소진(s) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 위반 1 | `48a03f73` | batch 500 | 2,358 / 2,000 | 358 | 206 / 2 | 20 | 172 | 1,256 | 20.2 | 0.8 |
| 위반 2 | `8d5c714f` | batch 500, producer 로그 끔 | 2,070 / 2,000 | 70 | 62 / 3 | 15 | 15 | 802 | 20.1 | 0.8 |
| 위반 3 | `92ebe50d` | batch 2,000, producer `batch.size` 상향 | 2,262 / 2,000 | 262 | 163 / 3 | 14 | 111 | 808 | 20.1 | 0.5 |

위반 2(`8d5c714f`)의 파티션 0을 offset 순서로 읽었을 때 `eventSeq`가 오름차순으로 이어지는 구간(총 695건, 구간 3개):

| 구간 | offset | eventSeq 범위 | 건수 |
| --- | --- | --- | --- |
| 1 | 0~132 | 10~392 | 133 |
| 2 | 133~157 | 387~798 | 25 |
| 3 | 158~694 | 387~2000 | 537 |

- 구간 2: 387~415와 764~798만 포함, 416~763 부재
- 구간 3: 387부터 재시작해 끝까지 포함
- 구간 경계: 이슈 #644의 설명과 동일, 원인은 [EXP-091](EXP-091-kafka-first-delivery-order.md)의 규명

## EXP-105 종결 결과

- 재실행 표기: 아래 "delay2s 지터 A/B"는 이 에이전트의 직접 실행
- 그 밖의 범위 결정 문장: 코드·설정 열람 기반 결정, 새 실행 0건

### 실행 범위 밖 결정과 재검토 조건

- 실행: topic 3 partitions, replication factor 1; `control`, stop/kill/pause, delay2s/delay6s/loss25 각 n=5; `pause45`는 send-timeout PT10S·lease PT30S 초과
- 정정: “다중 파티션 제외” 철회, 3개 partition의 workflows 분산과 partition 내부 키별 order 평가
- 결정: 10분 이상 outage·application restart는 V1 startup/lease recovery scope 밖
  - 대안: compose condition `pause600`/app restart, 공유 host·90s drain limit로 이번 표본 제외
  - 재검토 조건: production outage SLO 10분 이상 또는 outage 중 app restart의 운영 시나리오 편입 시 해당 조건 n≥3 실행
- 결정: broker replication/failover·`min.insync.replicas`는 KRaft single-node RF=1에서 시험 불가, PostgreSQL 장애 동시 주입 0건
  - 대안: 3-node broker/PG fault matrix
  - 재검토 조건: production replication factor ≥3 또는 broker failover requirement 확정 시 3-broker suite 재실행
- 결정: 이 harness는 DB trigger 직접 입력으로 HTTP/Location-service response 미포함, HTTP 경로 회귀 주장 배제
  - 대안: HTTP-level test
  - 재검토 조건: 주문 API의 Kafka outage response 운영 계약 추가 시 end-to-end case 추가
- 실행(유형 1): H6의 delay2s 지터 기전은 아래 "delay2s 지터 A/B"에서 반증(지터 0에서도 동일 비율 중복)
  - 다른 지터 분포·6s delay의 원인: 요청 단위 trace 부재로 범위 밖(결정, 대안: request별 send/timeout trace)
  - 재검토 조건: delay6s batch 크기 효과의 운영 재현 또는 delay2s `first_delivery_violations` 1건 이상 시 trace 수집
- 무변경/음성 대조와 `segments` 경로: 직접 broker synthetic-order 주입에서 주입 위반 10/10 검출, 정상 키 0, 실제 스택 실행 35+회의 `segments` 호출. 결정: 이 docs/parameter-only 변경에 `segments` 별도 단위 테스트 불필요. 재검토 조건: direct-injection detector의 1 case 미검출 또는 향후 분류의 topic audit 불일치

### delay2s 지터 A/B (G15, 실행함)

- 가설(EXP-105 사전 등록 G15): 지터 500 ms의 produce 요청 `request.timeout.ms` 5초 초과가 delay2s 중복의 원인
- 반증 조건: 지터 0에서도 동일 중복

- 방법: 수정 전 코드(EXP-089 당시 relay) jar, 같은 compose, `delay2s` 조건(`tc netem delay 2000ms`, 지터 0 또는 500 ms), 블록당 5회, 블록 순서 지터 0, 500, 500, 0(교차)
- 하네스 변경: `NETEM_JITTER_MS` 매개변수 추가(기본 500, 원래 동작)
- 적용 확인: 블록마다 첫 실행의 `tc qdisc show`에 `delay 2s`(지터 0)·`delay 2s 500ms`(지터 500)
- 부하: 초당 20 workflow, 이벤트 2,000건/회, 호스트 load 18~36(맥락, 결론은 개수 기준)

| 지터 | 회 수 | 중복이 있는 회 | 그 회의 중복 건수 | 최대 사본 | 누락 | 첫 전달 위반 | 판정 `passed` |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 0 ms | 10 | 4 | 164, 166, 168, 248 | 2 | 0 | 0 | 10/10 |
| 500 ms | 10 | 6 | 156, 159, 176, 178, 244, 264 | 2 | 0 | 0 | 10/10 |

- 중복 발생 회 비율: 4/10 대 6/10, 양측 Fisher 정확 검정 p = 0.66
- 판정: 지터 0의 중복 발생으로 가설 반증, 중복 건수 규모(150~270)도 두 팔 동일
- 진술 범위: 중복 원인의 지터 배제까지, 2초 고정 지연의 중복 생성 기전(요청 단위 재전송 여부)은 요청별 trace 부재로 미주장(결정, 대안: request별 send/timeout trace, 재검토 조건은 위 범위 결정과 동일)
- 유지: 누락 0, 첫 전달 위반 0, `passed` 20/20회

- 원자료(`result.json`, `samples.csv`, 앱 로그): 저장소 미반영(규칙은 `삭제한 파일의 내용` 절과 동일)
- 집계 열: `result.json`의 `duplicates`, `max_copies`, `lost`, `first_delivery_violations`, `passed`
