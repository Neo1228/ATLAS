# EXP-244: 100만 항목 rollback과 broker kill

## 질문

- 100만 원장 항목이 있는 DB에서도 rollback 6종과 재적용이 행을 보존하는가
- Kafka 3 broker KRaft에서 broker 하나를 `kill -9`한 뒤 20초 만에 다시 띄우면 환불이 중복 없이 수렴하는가

## 변경

- `FlywayRollbackReapplyIntegrationTest.rollbackReapplyKeepsManyLedgerRows`가 환경 변수 `ATLAS_ROLLBACK_JOURNALS`로 journal 수를 받도록 설정. 기본값은 50,000(entry 100,000), 100만 entry 실행은 500,000으로 지정
- `load-tests/paypal-real-load/load-flow.mjs`와 `run-local.sh`에 `KAFKA_KILL=1` 추가: 정지 집합 컨테이너를 `docker stop -t 0` 대신 `docker kill`로 정지하고 같은 시점에 `docker start`로 다시 띄움. fault 이벤트 이름은 `fault:broker-killed`와 `fault:broker-started`, `brokerFault` 값은 `kill`
- `KAFKA_KILL=1`은 `KAFKA_BROKERS=3`에서만 허용

## 결과

- 통합 시험 기본값(100,000 entry): `rollbackReapplyKeepsManyLedgerRows` 1.806초, `everyRollbackScriptIsReappliedOnSameApplicationSettings` 2.737초, build 포함 40초, 통과
- 통합 시험 100만 entry(`ATLAS_ROLLBACK_JOURNALS=500000 --rerun-tasks`): 메서드 31.742초, build 포함 1분 6초, 통과. 행 수 유지, rollback 6종 재적용 성공 6건, `settlement_entry_event` 표 확인
- 실제 PayPal Sandbox `kafka` phase, 결과 디렉터리 `.local/out/exp233/20261219-140216`:
  - 서버: KRaft broker 3대, 복제 계수 3, `min.insync.replicas=2`, 활성 controller node 3
  - 정지 대상: non-controller broker 1대, `fault:broker-killed` 뒤 20,283 ms 만에 `docker start`, ISR 복귀에 5,007 ms
  - 주문 6건 전부 `PAID`, process `DONE`, capture 중복 0
  - 장애 wave 환불 2건: API 200, 재시도 없이 수렴, kill 뒤 25,825 ms(재기동 5,139 ms와 5,206 ms 뒤)에 `COMPLETED/DONE`
  - 환불 outbox 4행 `DONE`, 결과 outbox 4행 `DONE`, `attempts` 최대 1과 2 이상 행 0
  - DLQ 0, consumer group lag 0, inbox `DONE` 4행씩, topic event-id 중복 0, shadow finding 0
  - 검증 15/15 통과
  - 시작 load1 14.44, 최대 16.47, run 구간 05:02:17부터 05:03:57까지

## 한계

- 100만 entry 시험은 기본 CI에 넣지 않고 환경 변수로만 돌림. CI 비용을 31초 늘리지 않기 위한 선택, 기본 CI는 10만 entry
- 100만 entry 시험 1회, index 팽창과 VACUUM 뒤 상태는 실행 0건
- Kafka kill은 non-controller broker 1대 20초 정지 1회, controller broker kill과 broker 2대 kill은 [EXP-245](EXP-245-kafka-controller-and-two-broker-kill.md)에서 관찰, 디스크 정지와 격리된 네트워크는 실행 0건
- 시작 load1 14.44는 clean window 기준 8 초과, 시간 값은 맥락용
- broker kill 중 broker 간 네트워크 단절과 장기 정지 뒤 lease 만료는 실행 0건
