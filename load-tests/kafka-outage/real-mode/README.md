# real 모드 재현기 (EXP-143)

- 상세: [EXP-143](../../../docs/03-experiments/EXP-143-kafka-real-mode-repro.md), EXP-091

- 참조: [RelayOrderRepro.java](../RelayOrderRepro.java) — relay 전송 루프의 메모리 흉내
- 이 디렉터리의 재현기: 다른 층의 측정
- 대상: 운영 클래스 `KafkaReservationEventPublisher`와 producer 설정 `ReservationEventConfiguration`의 실제 인스턴스화
- 재현 범위: 메모리 이벤트 로그와 relay의 cursor lease 루프
- 제외: PostgreSQL, 앱 JVM

`RealPublisherRepro.java`의 역할 구분:

| 하는 일 | 그대로 쓰는 것 |
| --- | --- |
| 이벤트 로그(cursor, 0.2초 poll, 묶음 500, lease 30초, replica 2대) | lease 규칙은 `ReservationEventScheduler`와 동일 |
| 실제 publisher 호출(`publish(List<ReservationEvent>)`) | `KafkaReservationEventPublisher` 클래스 그대로 |
| producer 설정 | `ReservationEventConfiguration.reservationEventProducerFactory(...)` 그대로 |
| broker 장애 | `docker pause`/`unpause` 또는 `docker kill` + `start` |

| 하지 않는 일 | 차이 |
| --- | --- |
| PostgreSQL 이벤트 로그, DB 트랜잭션, DB cursor | 메모리 `List`로 대체. lease 경합은 앱 2대와 같은 규칙이지만 DB 락 아님 |
| 앱 기동, 스프링 컨텍스트 | publisher 생성자 직접 생성 |
| 토픽 밖 계약(소비자 적용) | 토픽 기록 순서만 측정 |

## 팔(arm)별 클래스패스 구성

- `after`: 현재 체크아웃의 `:Atlas-application:bootJar` 클래스, #660 수정(덩어리 전송) 적용
- `before`: `FIX_COMMIT`(#660)의 **부모** 커밋에서 `KafkaReservationEventPublisher`와 `ReservationEventConfiguration` 소스 추출
  - 배치: 같은 클래스 이름으로 클래스패스 선두
- 실행 시작 줄: 실제 로드 클래스의 정체 출력(`CHUNK_BYTES=true|false`, `batch.size`, `linger.ms`)
- 기대값: `before`는 `CHUNK_BYTES=false`, `batch.size=null`(기본 16KB), `linger.ms=5`
- `after`: `CHUNK_BYTES=true`, `batch.size=131072`, `linger.ms=1000`

## DB 읽기 지연과 호스트 부하 (선택)

- 이 재현기의 claim: 메모리 복사 → 실제 relay의 PostgreSQL page 읽기(ms 단위, 지터)보다 빠름
- 두 차이의 조건 재현: 아래 변수

- `CLAIM_LATENCY_MS=a,b`: claim마다 a~b ms 지연
  - 표본 분포: `a + (b-a)u^2`(u 균등)
  - 중앙값 `a+0.25(b-a)`, p95 `a+0.9(b-a)`
  - `1,5` 예: 중앙값 2 ms, p95 5 ms(20만 회 모의: 평균 2.30, 중앙값 2, p95 5)
- `CLAIM_FIXED_MS=5`: 고정 5 ms
- `KAFKA_CLIENTS_JAR=<경로>`: 다른 `kafka-clients` jar를 클래스패스 맨 앞에 배치(예: 4.1.2)
  - 실행 시작 줄: 실제 로드 버전을 `clients=`로 출력
- `SEND_TRACE=1`: publisher 유지, `KafkaTemplate.send` 호출 간 최대 간격(ms)을 `attempts-<arm>.tsv`의 `max_send_gap_ms`에 기록
  - 판정: 이 값이 키의 v1, v2 분리에 필요한 간격 미만이면 부분 만료 경쟁 불가
- `CPU_STRESS=18`: `yes` 스피너 18개로 호스트 load1 상승(원 캠페인의 공유 호스트 부하 20~30 흉내)
  - 규칙상 오염 조건 → 결과에 `load1` 병기, 원래 조건과 구분

## 실행

```sh
# 한 팔, 한 라운드(브로커 새로 기동, 라운드 끝에 제거). Docker와 JDK 25 toolchain이 필요하다.
ARM=before ROUND=sweep1 TRIALS=8 PAUSE_SCHEDULE="10,15,18,20,22,25" \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=after  ROUND=sweep1 TRIALS=8 PAUSE_SCHEDULE="10,15,18,20,22,25" \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# kill 변이: 같은 부하에서 docker kill 뒤 20초 있다 start
ARM=before ROUND=kill1 TRIALS=8 PHASES=2 FAULT_MODE=kill PAUSE_S=20 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# DB claim 지연 + 높은 호스트 부하(오염 조건)
ARM=before ROUND=dbdelay1 TRIALS=8 PHASES=3 CLAIM_LATENCY_MS=1,5 CPU_STRESS=18 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
```

- 부하 조건(기본값): 초당 20 workflow, workflow마다 v1과 1초 뒤 v2(시행당 이벤트 2,000)
- 묶음 500, replica 2, 토픽 파티션 3
- 복제 1, 장애는 부하 10초 뒤 시작
- `PAUSE_SCHEDULE`: 단계마다 다른 장애 길이 → 한 라운드에서 pause 길이 훑기

- 출력(저장소 밖, `OUT`)
  - `steps-<arm>.tsv`: `trial, phase, condition, violations, duplicates, lost, events, passed`
  - `attempts-<arm>.tsv`: 시도별 replica / 시도 번호 / 레코드 수 / 성공·실패 / 시작 시각 / 소요(ms)
  - `draws-<arm>.txt`: 위반 단계의 파티션별 `eventSeq` 감소 구간과 위반 키 전달 순서
  - `run-<arm>.json`: 실행 조건, 시작·종료 load1, 단계별 pause 시각(`pause_at_ms`, `unpause_at_ms`, `pause_ms`), 단계별 relay lag 최대(`max_relay_lag_events`), 단계 표, 합계
  - `summary-<arm>.txt`, `stdout-<arm>-<round>.log`
- 호스트 부하: 스크립트의 시작과 단계별 `load1` 출력, `run-<arm>.json`의 시작과 종료 값. 원 캠페인(EXP-091 `real`, load1 20~30)과의 비교에 이 값을 함께 기록, 맞지 않은 실행은 별도 조건 표기

## 판정

- 위반: 같은 키(workflowId)의 높은 버전 레코드가 낮은 버전의 **첫 전달**보다 작은 offset
  - 집계: 토픽을 파티션, offset 순서로 읽어 카운트(파티션 안 순서 = broker 기록 순서)
- 단계(step): 시행 하나가 겪은 장애 한 번
  - 서로 다른 토픽, producer지만 같은 broker와 같은 장애 시각 공유 → 독립 단위는 시행과 라운드 사이
  - 라운드 단위 집계 병기
- `before`가 0이면 재현 실패
  - 같은 라운드에서 장애 길이를 바꿔도 0이면 그 조건 집합의 상한(3/n)만 주장
