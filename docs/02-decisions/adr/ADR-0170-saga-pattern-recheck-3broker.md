# ADR-0170: saga 패턴 3 broker 재판정, DB 오케스트레이션 유지와 재검토 트리거 갱신

- 상태: Accepted
- 날짜: 2026-12-11
- 관련 결정: [ADR-0163](ADR-0163-service-split-scoring-and-saga-pattern.md), [ADR-0160](ADR-0160-capacity-model-and-saga-boundaries.md), [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0143](ADR-0143-kafka-ha-and-buffer.md)
- 관련 실험: [EXP-192](../../03-experiments/EXP-192-choreography-3broker-recheck.md), [EXP-183](../../03-experiments/EXP-183-saga-pattern-and-service-split-study.md)
- 추적: [Issue #1253](https://github.com/Neo1228/ATLAS/issues/1253), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)

## 문제

- ADR-0163 결정 4(saga는 (a) DB 오케스트레이션 유지)의 근거 EXP-183은 broker 1대, partition 3, replication factor 1, 한 컨테이너 안의 서비스 process에서 측정
- 3 broker(replication factor 3, min.insync.replicas 2, partition 12), 서비스별 컨테이너와 PostgreSQL, 같은 consumer group의 instance 2개에서 같은 결론이 유지되는지 측정 이력 0건
- 가설(#1253): partition key를 orderId로 고정하면 순서 역전이 사라지고 (c) choreography의 stuck·중복이 (a) 수준으로 내려감

## 결정

1. **ADR-0163 결정 4 유지**: saga는 (a) DB 오케스트레이션. 대체 결정 0건. 근거는 EXP-192 단계 1의 유효 20 run, 증거 창 추가 9 run, C1 재판정이며 `✓ 결정(가정)`(셀당 n이 목표 3 미달, 호스트 오염 20/20)
2. **패턴 변경 판정 규칙 3개가 분산 구성에서도 모두 불성립**
   - 규칙 1((a)의 위반 0건이 아닌 지점에서 대안이 0): (a) 6 run 전부 stuck 0, 중복 0, 불일치 0이라 불성립
   - 규칙 2(대안 `T_conv` p95가 (a)보다 50% 이상 짧고 위반 0): 같은 주입 쌍에서 X3 (a) 10.4 s 대 (c) 40.8 s, (d) 125.5 s, X9 (a) 10.6 s 대 (c) 21.1 s, (d) 26.6 s로 모두 (a)가 짧아 불성립
   - 규칙 3(한 경계의 consumer 3개 이상): `@KafkaListener` 0개, fanout 1이라 불성립
3. **(c) choreography key=orderId는 X3, X7, X9, X8b, X11의 11 run에서 불변식 위반 0건이지만 X7r(모든 메시지 지연 재전달) 1 run에서 `notify` 중복 1,144건**. `notify`에 자연 키가 없고 (c)에 inbox가 없기 때문이며 임의 key (c0)도 1,140건으로 같아 key 고정의 중복 감소 효과 0건. 가설의 "stuck·중복이 (a) 수준"은 X7(첫 메시지만)에서만 성립. 지연(`T_conv` p95 (a)의 2.0~3.9배)도 +50% 목표를 넘어 도입 `✗`
4. **(d) outbox+inbox는 X3 1 run에서 stuck 520**(120 s 뒤 비종료, 원인 확정 불가, 같은 조건 재실행 2 run은 0). 영구 stuck인지 느린 수렴인지 `drain_s` 없이는 구분 불가이므로 `✗`로 두고 재검토 조건에 `drain_s` 재측정을 추가. X7r에서는 (d) key=orderId 0건, 임의 key (d0) 중복 6건(n=1): (d)의 inbox는 확인과 삽입이 분리돼 있어 key 고정이 필요 조건일 가능성(분리 확인 0건)
5. **C1(saga 서비스별 DB 분리 시 transaction 공유 0건)은 reservation만 성립**: payment cross FK 2, 공유 transaction 모양 6(`CheckoutPaymentServiceImpl.applyPaymentResult`가 inventory, payment, settlement를 한 transaction에서 호출), ledger(settlement) cross FK 6, 모양 4. payment와 ledger의 서비스 분리는 분산 transaction을 요구해 새 플랫폼 금지 전제와 충돌하므로 ADR-0163 결정 2(C1 필요 조건) 유지
6. 재검토 트리거 갱신(아래 표)

## 재검토 트리거 (수치)

| 항목 | EXP-192 현재값 | 재검토 트리거 |
|---|---|---|
| (c) 도입 | X7r `notify` 중복 1,144건, 그 외 11 run 위반 0건, `T_conv` p95 (a)의 2.0~3.9배 | 셀당 n=3으로 X3, X7, X9, X8b, X11, X6, X7r, burst 300/s 60 s에서 위반 0건이고 `T_conv` p95가 같은 주입 (a)의 1.5배 이내 |
| (d) 도입 | X3 stuck 520(1 run) | `run.py run --patterns d --scenarios X3 --reps 3` 3 run 모두 stuck 0이고 `drain_s` 기록 |
| key=orderId 인과 | (c) 차이 0(1,144 대 1,140), (d) 0 대 6(n=1) | (d0) X7r n=3에서 중복 1건 이상이 2 run 이상 재현되면 key=orderId를 (d)의 필수 조건으로 기록 |
| C1(payment) | cross FK 2, 모양 6 | cross FK 0이고 모양 0(ADR-0163 K6 트리거와 같음) |
| C1(ledger=settlement) | cross FK 6, 모양 4 | cross FK 0이고 모양 0(ADR-0163 K1 트리거와 같음) |
| 소비 경계 | consumer fanout 1 | 경계 하나의 consumer 3개 이상(ADR-0163과 동일) |

## 대안

| 대안 | 기각 이유 |
|---|---|
| (a)를 (c) choreography로 교체 | X7r `notify` 중복 1,144건, `T_conv` p95가 (a)의 2.0~3.9배이고 규칙 2 불성립 |
| (a)를 (d)로 교체 | X3 stuck 520(원인 확정 불가)과 `T_conv` p95 (a)의 2.5~12.1배 |
| payment, ledger 서비스 분리 후 choreography | C1 불성립(cross FK 2와 6, 공유 모양 6과 4) |

## 결과

- 코드 변경 0건(운영 코드). 하네스만 확장: `load-tests/saga-patterns/saga.py`의 환경 변수(기본값은 EXP-183과 동일), `load-tests/event-platform/d-choreography-recheck/`
- `ModuleBoundaryTest` 영향 0건

## 한계

- 합성 단계 서비스(Python), 단일 노트북, 다른 에이전트와 호스트 공유로 유효 20 run 모두 시작 load 게이트 초과(VM load1 6.4~29.5, host load1 16.9~41.0): 지연 절대값은 맥락용이며 결론은 건수와 불변식
- 목표 54 run 중 20 run(셀당 n 1~3)과 증거 창 추가 9 run. burst, X6, 대조군 base·X7은 실행 0건이며 X7r은 각 1 run. EXP-192 범위 밖 결정 표에 재검토 조건 기록
- GUI 증거(Jaeger trace 3, Kafka UI 2, Grafana 4)는 EXP-192 "GUI 증거와 추가 run" 절
- m1.2(공유 transaction 모양)는 재수집 0건이고 EXP-183 값을 인용(`atlas-*/src/main` 변경 0건, `tx-static` 값 동일)
