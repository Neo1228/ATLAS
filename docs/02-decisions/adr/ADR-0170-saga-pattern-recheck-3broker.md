# ADR-0170: saga 재판정, DB 오케스트레이션 유지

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
   - 교정 환경 재이행(#1255, cpuset 분리, 메모리 한도, 부하 워밍업 적용): burst 지연 p95 (a) 96.7 s(n=1) 대 (c) 18.3~19.6 s(3 run), (d) 59.2~72.0 s(3 run)이고 (c), (d) 모두 stuck 0이라 규칙 2((나))가 burst 셀에서 (c)에 한해 성립한다고 판단했으나 이 판단은 #1259 재이행에서 철회(아래 항목), (c)의 X6, X7r `notify` 중복은 재측정 0건(앞 절 값 유지)이고 (a) burst가 n=1이라 결정 4 변경은 보류(규칙 밖 판단)
   - #1259 재이행(교정 환경 61 run, 같은 ρ 비교와 (c2) 변형): 포화 처리율 μ는 (a) 109.4/104.1, (c) 233.5, (c2) 222.2/150.9, (d) 255.5 saga/s라 앞 절 burst 300/s는 (a)가 ρ 2.7(포화), (c) ρ 1.3이었고, 같은 ρ=0.5 Poisson 도착에서 지연 p95는 (a) 0.092~0.097 s, (c) 0.510~0.570 s, (c2) 0.465~1.303 s, (d) 1.140~2.071 s로 (a)가 가장 짧아(비 (c)/(a) 중앙값 5.98, (c2)/(a) 11.43) 앞 절 "(c)가 (a)보다 80% 짧다"(지연 p95가 (a)의 0.19~0.20배)는 포화 차이의 인공물로 철회, 규칙 2(대안 `T_conv` p95가 (a)보다 50% 이상 짧고 위반 0)는 같은 ρ 비교(✗)와 (c2) X3 `T_conv` p95 (a)의 2.89배(✗) 때문에 불성립
   - (c2)(inbox + notify 자연 키, Azure Idempotent Consumer 패턴)는 X6, X7r, X3, X9 16 run 모두 중복 0, stuck 0, 불일치 0이고 (c) 대조 4 run은 중복 1,129~1,141 saga로 재현, 두 변경(inbox, notify 키)을 한 번에 넣어 어느 쪽 효과인지 분리 0건이며 중복 `notify`는 (c) 자체의 한계가 아니라 inbox와 자연 키가 없는 구현 구성의 한계
   - clean 재측정: (c) X7r 3 run 중복 1,128~1,139건 대 (c0) 1,128~1,149건(중앙값 차이 0.8%)이라 key 무관 확정, (c) X6도 3 run 1,132~1,145건, burst에서 (c) 3 run 중 2 run이 수렴 대기 180 s 만료 시점에 stuck 1건 이상
4. **(d) outbox+inbox는 단계 1의 X3 1 run에서 stuck 520**(시작 VM load1 26.3). clean 창 재측정(#1255, 시작 load1 8 미만)에서 (d) X3 3 run 모두 stuck 0이고 부하 포화 증거는 burst: (c) stuck 583, 7,015는 `drain_s` 185 s, 202 s에 수렴(느린 수렴), (d) 17,070은 완료 913건에서 정체. X3 stuck 520은 재현 0건이며 영구 결함 근거 0건이므로 부하 포화로 판단하나, burst의 (d) stuck 때문에 (d)는 `✗` 유지. 교정 환경 재이행(#1255)에서는 (d) burst 3 run 모두 stuck 0, X3 3 run stuck 0으로 이 `✗`의 burst 근거가 재현 0건이 됐으며 (d)의 판정은 규칙 1(단계 1 모든 셀 충족)에 따라 `✗` 유지이고 나머지 셀을 교정 환경에서 재측정할 때 다시 판정 X7r에서 (d) key=orderId 3 run 모두 0건, 임의 key (d0) 3 run 모두 중복 3, 2, 3건: key=orderId는 (d)의 필수 조건(효과 크기 작음, 충분 조건은 (d) 3 run 0건에 한정)
5. **C1(saga 서비스별 DB 분리 시 transaction 공유 0건)은 reservation만 성립**: payment cross FK 2, 공유 transaction 모양 6(`CheckoutPaymentServiceImpl.applyPaymentResult`가 inventory, payment, settlement를 한 transaction에서 호출), ledger(settlement) cross FK 6, 모양 4. payment와 ledger의 서비스 분리는 분산 transaction을 요구해 새 플랫폼 금지 전제와 충돌하므로 ADR-0163 결정 2(C1 필요 조건) 유지
6. 재검토 트리거 갱신(아래 표)

## saga 용어 정의 (#1259)

- 이 ADR의 "(a) DB 오케스트레이션"의 본체: 다단계 durable workflow(process manager, 영속 상태로 다음 단계를 정하는 관리자)
- saga 보상: 외부 PayPal과 교차 DB location 경계에 한정. 단일 app DB 구간(`CheckoutPaymentServiceImpl.java:517` `applyPaymentResult`)은 로컬 ACID
- 결정 5의 "공유 transaction 모양"은 이 로컬 ACID 구간을 서비스별 DB로 가상 분리하면 분산 transaction이 필요해지는 정도의 측정이며 현재 코드의 saga 여부 판정이 아님
- 정의 본문, 경계 파일:줄 표, 외부 근거 표: [ADR-0163 saga 용어 정의](ADR-0163-service-split-scoring-and-saga-pattern.md#saga-용어-정의-1259)
- 과거 문서와 디렉터리, 파일명의 "saga"는 개명 0건(historical)

## 재검토 트리거 (수치)

| 항목 | EXP-192 현재값 | 재검토 트리거 |
|---|---|---|
| (c) 도입 | X7r, X6 `notify` 중복 1,128~1,145건(앞 절 환경 6 run)과 #1259 교정 환경 대조 4 run 1,129~1,141건, 같은 ρ=0.5에서 지연 p95가 (a)의 5.98배((c2)는 11.43배), (c2) X3 `T_conv` p95가 (a)의 2.89배, (c2) 16 run은 위반 0 | (c2)가 같은 ρ=0.5에서 지연 p95 (a)의 0.5배 이하이고 X3, X9 `T_conv` p95가 (a)의 1.5배 이내(consumer group 재배정 대기 10 s가 X3의 지배 요인으로 추정되므로 `session.timeout.ms` 단축 시험 선행), 위반 0건 |
| (d) 도입 | X3 clean 3 run stuck 0(앞 520건 run은 load1 26), 교정 환경 재이행 burst 3 run stuck 0(앞 절 burst 2 run 중 1 run stuck 17,070), X3 3 run stuck 0, 지연 p95 (a)의 0.61~0.74배 | 트리거 "burst n=3 모두 stuck 0" 충족(재이행 3/3). 남은 조건: 단계 1 나머지 셀(X8b, X11, X9, base)을 교정 환경에서 같은 규칙으로 재측정해 모두 위반 0이고 `T_conv` p95가 같은 주입 (a)의 1.5배 이내 |
| key=orderId 인과 | (c) 중앙값 1,129 대 (c0) 1,138(무관), (d) 0/0/0 대 (d0) 3/2/3(앞 절), 교정 환경 재이행 (d) 0/0/0/0 대 (d0) 2/2/0/1(n=4, Fisher 양측 p=0.143, 필수 조건 유지하나 통계 확정은 아님) | (d0) X7r 중복이 0으로 돌아오면 재검토 |
| C1(payment) | cross FK 2, 모양 6 | cross FK 0이고 모양 0(ADR-0163 K6 트리거와 같음) |
| C1(ledger=settlement) | cross FK 6, 모양 4 | cross FK 0이고 모양 0(ADR-0163 K1 트리거와 같음) |
| 소비 경계 | consumer fanout 1 | 경계 하나의 consumer 3개 이상(ADR-0163과 동일) |

## 대안

| 대안 | 기각 이유 |
|---|---|
| (a)를 (c) choreography로 교체 | X7r `notify` 중복 1,144건(inbox와 notify 키를 넣은 (c2)는 0건), `T_conv` p95가 (a)의 2.0~3.9배, 같은 ρ=0.5 지연 p95가 (a)의 5.98배((c2) 11.43배)이고 규칙 2 불성립 |
| (a)를 (d)로 교체 | X3 stuck 520(원인 확정 불가)과 `T_conv` p95 (a)의 2.5~12.1배 |
| payment, ledger 서비스 분리 후 choreography | C1 불성립(cross FK 2와 6, 공유 모양 6과 4) |

## 결과

- 코드 변경 0건(운영 코드). 하네스만 확장: `load-tests/saga-patterns/saga.py`의 환경 변수(기본값은 EXP-183과 동일), `load-tests/event-platform/d-choreography-recheck/`
- `ModuleBoundaryTest` 영향 0건

## 한계

- 재측정(#1255): 유효 32 run(계획 51, 시작 load1 8 미만), 실행 0건 20건(base 4셀 등)과 burst (d) n=2는 EXP-192 재측정 결과 절
- 합성 단계 서비스(Python), 단일 노트북, 다른 에이전트와 호스트 공유로 유효 20 run 모두 시작 load 게이트 초과(VM load1 6.4~29.5, host load1 16.9~41.0): 지연 절대값은 맥락용이며 결론은 건수와 불변식
- 목표 54 run 중 20 run(셀당 n 1~3)과 증거 창 추가 9 run, burst, X6, 대조군 base와 X7은 실행 0건, X7r은 각 1 run, EXP-192 범위 밖 결정 표에 재검토 조건 기록
- #1259 재이행: 61 run 전부 게이트 CLEAN, (c2) 포화 처리율 재현성 32.1% 차이, 같은 ρ 비교는 λ가 패턴마다 다르고 같은 절대 도착률 비교(`abs`) 실행 0건, payment와 ledger를 합친 변형 (am)은 X3 실행 0건과 ledger 거절 경로 0건 가정, 호스트 load1이 8 이상으로 시작한 run이 29건
- GUI 증거(Jaeger trace 3, Kafka UI 2, Grafana 4)는 EXP-192 "GUI 증거와 추가 run" 절
- 교정 환경 재이행(#1255): 18 run, 코드 수정 0건. 환경 교정 항목을 한 번에 바꿨으므로 burst stuck 감소와 지연 단축의 원인 분리 0건, (a) burst n=1, 호스트 load1은 18 run 중 11 run이 시작 때 8 이상(README 시작 게이트는 호스트 load1을 기록만)
- m1.2(공유 transaction 모양)는 재수집 0건이고 EXP-183 값을 인용(`atlas-*/src/main` 변경 0건, `tx-static` 값 동일)
