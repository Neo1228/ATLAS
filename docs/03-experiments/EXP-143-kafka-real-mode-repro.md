# EXP-143: 실제 publisher 클래스 재현기 재측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `20 workflows/s`, VU `VU 미해당: relay producer`, S/P `-`

- 질문: EXP-091 `real` 모드(운영 `KafkaReservationEventPublisher`, `ReservationEventConfiguration` 클래스 그대로 사용)를 저장소 산출물만으로 다시 실행 가능한가, 같은 조건에서 첫 전달 역행이 재현되는가, 수정 전후 차이는 무엇인가
- 상태: 완료(로컬)
- 날짜: 2026-12-01, 재실행 검증 2026-12-02
- 관련: [EXP-091](EXP-091-kafka-first-delivery-order.md), [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md), [ADR-0086](../02-decisions/adr/ADR-0086-relay-chunked-send-for-first-delivery-order.md), [ADR-0087](../02-decisions/adr/ADR-0087-consumer-contract-first-delivery-order-and-rebalance.md)
- 추적: [Issue #843](https://github.com/Neo1228/ATLAS/issues/843), [Issue #835](https://github.com/Neo1228/ATLAS/issues/835)
- 정본 수치: 운영 클래스 재현기 수정 전 11/144, 수정 후 0/144(EXP-091); 실제 스택 BEFORE 2/35, AFTER 0/35(EXP-100)
- 이 문서의 재실행 0/24와 0/48은 별도 조건: 정본 대체·합산 제외, 새 위반률 주장 0건
- 원자료: 저장소 미보관, 아래 명령으로 재생성

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 20 workflows/s |
| VU/thread | VU 미해당: relay producer |
| duration | - |
| dataset | 2,000 events per trial |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | No load duration/warmup stated |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 하네스와 재현 대상

- 배경: EXP-091 `real` 모드 구동 스크립트 저장소 부재로 "재실행 불가" 기록
- EXP-143: 구동 스크립트 작성, 같은 층 재측정
- 하네스: `load-tests/kafka-outage/real-mode/`(`RealPublisherRepro.java`, `run-real-mode.sh`)
- 재현 대상: 운영 publisher 클래스 호출(`publish(List<ReservationEvent>)`), 클래스 기반 producer 설정
- 재현 대상 세부: 메모리 이벤트 로그, 0.2초 poll, replica 2대
- 재현 대상 세부: lease 30초, 묶음 500
- 재현 대상 세부: 토픽 3 파티션, 복제 1, 초당 20 workflow(v1, 1초 뒤 v2)
- 미재현: PostgreSQL, 앱 JVM, DB cursor·lease 락
- 층 위치: EXP-100 본문 실제 스택(2/35) 아래, EXP-091 `none` 모드(relay 루프 수동 흉내) 위
- before 팔: `d6b4d4ed`(#660) 부모 커밋 두 클래스를 클래스패스 앞 배치
- after 팔: main bootJar 클래스
- 시작 줄 확인: 실제 로드 클래스·producer 설정 출력
- before 설정: `CHUNK_BYTES=false`, `batch.size` 미설정(기본 16KB), `linger.ms=5`
- after 설정: `CHUNK_BYTES=true`, `batch.size=131072`, `linger.ms=1000`

## 재실행 결과 (실제 publisher 클래스 재현기)

- broker: `apache/kafka:3.9.1` 단일 KRaft
- 호스트: load1 3~8(공유 호스트)
- 표본: 시행당 이벤트 2,000
- 시행-단계 정의: 시행 1개가 겪은 장애 1회
- `poll`: relay처럼 현재분(최대 500) 읽어 전송
- `full`: 500건 적립 시만 전송(relay 밀린 상태 묶음)

| 조건 | 조건 | 시행-단계 | 역행 단계 | 역행 키 | 중복 | 누락 | passed |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `pause20`, `poll` | before | 32 | **0** | 0 | 8,530 | 0 | 32/32 |
| `pause20`, `poll` | after | 24 | **0** | 0 | 480 | 0 | 24/24 |
| `pause20`, `full` | before | 16 | 0 | 0 | 4,000 | 0 | 16/16 |
| `kill20` | before | 16 | 0 | 0 | 0 | 0 | 무효 |
| 음성 대조군 v2→v1 주입 | — | 1 | 1 | 5 | 4 | 0 | 5건 검출 |

- `kill20` 상세: `docker kill` 후 20초 `docker start`, 장애 미발생(실패 시도 0, 중복 0)

- pause 스윕(before, `poll`, 조건마다 8 시행-단계)

| pause | 시행-단계 | 역행 | 중복 | 0건 95% 상한 |
| --- | --- | --- | --- | --- |
| 10 s | 8 | 0 | 64 | 37.5% |
| 15 s | 8 | 0 | 64 | 37.5% |
| 18 s | 8 | 0 | 54 | 37.5% |
| 20 s | 8 | 0 | 2,106 | 37.5% |
| 22 s | 8 | 0 | 3,370 | 37.5% |
| 25 s | 8 | 0 | 3,358 | 37.5% |

- 원래 조건 before 32: 역행 0, 95% 상한 3/32 = 9.4%
- 스윕 20초 8단계 합산 before 0/48: 상한 3/48 = 6.25%
- 미재현: 원 캠페인 2/35(5.7%), EXP-091 `real` 모드 11/144(7.6%)
- after 동일 조건 0: before 0으로 대조 미성립
- 검출기: 음성 대조군으로 확인
- after 중복(단계당 20, before 267): 덩어리 전송의 실패 시도 세분화 결과 추정
- 중복 감소 주장: 대조 아님, 수정 효과 미주장
- 10~18초: 실패 시도 거의 0(중복 54~64)
- 20~25초: 실패 증가(중복 2,000~3,400), 순서 역행 0
- 해석: 장애 = 전달 실패·재전송, "부분 만료" 경쟁 미발생
- 음성 대조군: 알려진 역행 5건 중 5건 검출, 위 0은 감사 미검출 아님

## DB claim 지연·고부하 사전 등록 (2026-12-01)

- 배경: 위 실행의 `claim` = 메모리 복사(마이크로초), 호스트 load1 3~8
- 가설: 비재현 원인 = claim 경로·호스트 부하
- 조건: claim 1~5 ms 지연(`u^2` 편향, 중앙값 2 ms, p95 5 ms)
- 조건: CPU 스피너 load1 20~30 상승
- 예상: `before` 조건 첫 전달 역행 1건 이상
- 반증 조건: `before` n=24 시행-단계 역행 0
- 표본: 8 시행 × 3 단계 = 24단계, 0이면 95% 상한 3/24 = 12.5%
- 검정력: 역행 비율 5.7~7.6%에서 1건 이상 확률 82~85%
- 0건 해석: "차이 미검출"·"차이 없음" 구분 불가, 예산 소진 시 0/48(상한 6.25%) 확장
- 판정: `before` ≥ 1이면 `after` 같은 조건 n=24 비교
- 라벨: "DB 지연, 고부하 조건 재현", "원래 20초 조건 재현" 아님 → "원래 조건 재현 아님"
- `before` 0이면 아래 차이 표 두 번째 차이 검사(실패) 기록
- 오염 표시: load1 ≥ 20 규칙상 오염 조건, 모든 행 단계별 load1 병기
- 집계: 원래 조건과 혼합 배제

## client 라이브러리 버전 차이 결과 (2026-12-01)

- 앱 jar `kafka-clients`: 4.2.2
- Gradle 캐시: 4.1.2
- 가설: batch 재배치·epoch 처리 버전 차이
- 실행: 4.1.2 클래스패스 맨 앞, `before` 조건, claim 지연·부하 주입 미적용

| 클라이언트 | 조건 | 시행-단계 | 역행 | 중복 | 누락 |
| --- | --- | ---: | ---: | ---: | ---: |
| `kafka-clients` 4.1.2 | `pause20`, 주입 미적용 | 24 | **0** | 6,316 | 0 |
| `kafka-clients` 4.2.2 (jar 기본) | `pause20`, 주입 미적용 | 32 | **0** | 8,530 | 0 |

- 버전 확인: 시작 줄 `clients=4.1.2`
- 4.1.2: 역행 0, 95% 상한 12.5%
- 결론: 클라이언트 버전 차이 = 비재현 원인 아님
- 합산: 0/56, 버전 상이 조건으로 원래 조건 상한은 4.2.2의 0/32(9.4%)

## DB 지연·고부하 조건 결과 (2026-12-01)

- 대상: 사전 등록 두 번째 차이 검사, `before`(수정 전 클래스)만
- 조건: claim 지연 + CPU 스피너 16개 부하

| 조건 | 시행-단계 | 역행 | 중복 | 누락 | 단계별 load1 | 실패 시도 | `send` 최대 간격 |
| --- | ---: | ---: | ---: | ---: | --- | ---: | --- |
| claim 1~5 ms(`u^2`, 중앙값 2 ms) | 24 | **0** | 10,044 | 0 | 38.98, 61.20, 72.00 | 48 | 최대 567 ms, 1 s 이상 0건 |
| claim 5 ms 고정 | 24 | **0** | 9,710 | 0 | 49.78, 71.80, 81.07 | 48 | 최대 1,092 ms, 1 s 이상 5건 |
| 합계 | 48 | **0** (상한 6.25%) | | 0 | | 96 | |

- 반증 조건(24단계 역행 0) 충족
- 가설 판정: "claim 경로·호스트 부하 = 비재현 원인" 지지 0건
- 라벨: "DB 지연, 고부하 조건 미재현", 원래 20초 조건 재현 아님
- 실패 시도: 두 조건 48건, 10.000~10.032초 종료(모든 batch 동시 만료)
- `send` 간격: 중앙값 0 ms, p95 0 ms
- 1초 이상 간격: 두 번째 조건만 5회, 역행 0
- 해석: 시도 내 v1·v2의 다른 만료 시각 batch 분할 경계 거의 미형성
- 부하 실제: 스피너 16개, load1 39~81(목표 초과)
- 집계: 공유 호스트 오염 조건, 원래 조건 0/32와 혼합 배제
- 남은 차이: PostgreSQL 읽기 트랜잭션·cursor 갱신, 앱 2대 JVM, 스케줄러, 실제 토픽 파티션별 batch 분포

## 실제 2/35·11/144와의 차이

- 차이 1 DB: 실제 relay의 PostgreSQL page 읽기·paging으로 시도 `send` 호출 분산, batch별 만료 시각 어긋남
- 차이 1 재현기: claim = 메모리 복사(마이크로초)
- 차이 1 시험: claim 지연 1~5 ms·5 ms 고정, before 0/48 미재현
- 차이 2 호스트 부하: EXP-091·EXP-100 캠페인 load average 20~30, 이 실행 3~8
- 차이 2 가설: append 지연으로 시도 내 batch 생성 시각 간격 확대, 부분 만료 경쟁 증가
- 차이 2 시험: CPU 스피너 load1 39~81, before 0/48 미재현
- 차이 3 구동 스크립트: EXP-091 `real` 모드 스크립트 저장소 부재
- 차이 3 결과: batch 모양·claim 주기 줄 단위 비교 불가
- 차이 3 한계: 11/144 반박·재현 주장 불가
- 결정: 이 재현기 주장 범위 = "실제 publisher 클래스, 원래 20초 조건 재실행 시 역행 0"
- 원 캠페인 재현 주장: EXP-100 본문(BEFORE 2/35)·EXP-091 `real`(11/144) 유지, 이 실행 대체 배제
- 재검토 조건: load average 20 이상 호스트 재실행
- 재검토 조건: DB page 읽기 지연 흉내 claim 간격 후 before 1건 이상 시 after 같은 조건 비교
- 원자료: 저장소 미보관(실행 출력 로컬, 아래 명령 재생성)

## 재실행 명령 (EXP-143)

```sh
# 클래스패스 준비: :Atlas-application:bootJar 한 번(JDK 25 toolchain). before 조건은 #660 부모 커밋 소스를 앞에 놓는다.
ARM=before ROUND=p20a TRIALS=8 PHASES=3 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=after  ROUND=p20a TRIALS=8 PHASES=3 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# pause 길이 스윕(한 라운드에서 단계마다 다른 길이)
ARM=before ROUND=sweep2 TRIALS=8 PAUSE_SCHEDULE="10,15,18,20,22,25" \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# 500건이 모일 때만 전송하는 묶음 모양
ARM=before ROUND=full20a TRIALS=8 PHASES=2 BATCH_MODE=full \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# 음성 대조군: 브로커에 v2 다음 v1을 5건 직접 주입해 감사가 5건을 세는지 확인
ARM=negctl ROUND=c1 TRIALS=1 PHASES=1 LOAD_SECONDS=10 NEG_KEYS=5 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# DB claim 지연(1~5 ms) + CPU 스피너 16개(오염 조건)
ARM=before ROUND=dbdelay1 TRIALS=8 PHASES=3 CLAIM_LATENCY_MS=1,5 CPU_STRESS=16 SEND_TRACE=1 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# 같은 조건의 고정 5 ms 변이
ARM=before ROUND=dbdelay2 TRIALS=8 PHASES=3 CLAIM_FIXED_MS=5 CPU_STRESS=16 SEND_TRACE=1 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
# 다른 kafka-clients(4.1.2)를 클래스패스 앞에 두고 원래 조건
ARM=before ROUND=cl412 TRIALS=8 PHASES=3 KAFKA_CLIENTS_JAR=<kafka-clients-4.1.2.jar 경로> SEND_TRACE=1 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
```

- 도구 캡처: [evidence 브랜치 `pr-660/`](https://github.com/Neo1228/ATLAS/tree/evidence/pr-660)
- 캡처 파일: `pr660-real-publisher.gif`, `steps-before.tsv`, `steps-after.tsv`
- 캡처 파일: `offset-dump.txt`, `dbdelay-summary.txt`(DB 지연, 고부하 조건의 단계별 표·시도 간격)

## 하네스 재실행 검증 (2026-12-02)

- 배경: #843 완료 기준 "원래 20초 조건 결과는 재현/미재현 표기와 무관하게 실행 출력과 일치" 확인
- 범위: 저장소에 커밋된 `load-tests/kafka-outage/real-mode/` 산출물만으로 클린 worktree에서 재실행
- 환경: `origin/main` worktree `test/843-real-mode-repro-verify`, JDK 25 `:Atlas-application:bootJar` 1회, Docker 29.5.2(Colima 8 CPU), `apache/kafka:3.9.1` 단일 KRaft
- 조건: 초당 20 workflow(v1, 1초 뒤 v2), 묶음 500, replica 2, 파티션 3, 복제 1, 부하 10초 뒤 `docker pause` 20초
- 호스트 잠금: `measure-lock.sh acquire exp843-real 40`, 실행 중 다른 `atlasexp` 라벨 컨테이너 0개, 종료 뒤 `release`
- 클래스 정체(시작 줄): before `CHUNK_BYTES=false producer={batch.size=null, linger.ms=5}`, after `CHUNK_BYTES=true producer={batch.size=131072, linger.ms=1000}`, `clients=4.2.2`
- 산출물: `run-<arm>.json`(조건, 시작과 종료 load1, 단계별 pause 시각과 길이, 단계별 relay lag 최대, 단계 표, 합계)

| 실행 | 조건 | 시행-단계 | 역행 단계 | 역행 키 | 중복 | 누락 | load1 1분(시작→종료) | 단계별 load1 | 0건 상한 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- | --- | ---: |
| `pause20`(`p20v2`) | before | 24 | 0 | 0 | 9,607 | 0 | 8.4→14.3 | 15.6, 13.0, 14.8 | 12.5% |
| `pause20`(`p20v2`) | after | 24 | 0 | 0 | 3,806 | 0 | 15.3→22.6 | 14.8, 16.6, 21.8 | 12.5% |
| `pause20`(`p20hi`) | before | 24 | 0 | 0 | 7,997 | 0 | 16.7→11.1 | 10.6, 10.1, 9.7 | 12.5% |
| 음성 대조군(`NEG_KEYS=5`) | after | 1 | 1 | 5 | 4 | 0 | 7.7→— | 9.2 | — |

- `p20v2`과 `p20hi`는 같은 조건, 실행 시각과 호스트 부하만 다름
- before 두 실행: 각 0/24, 합계 0/48, 실행당 상한 3/24 = 12.5%
- after 0/24: before가 0이라 수정 효과의 대조 미성립
- 음성 대조군: 알려진 역행 5키를 5/5 검출, 누락 0 → 감사와 토픽 읽기 동작
- 음성 대조군 종료 load1: JSON 이전 실행이라 미기록, 시작 줄 7.71과 단계 줄 9.16만 기록
- relay lag 최대(`max_relay_lag_events`): 20초 단계 before 828~906, after 826~858, 시행 하나가 쌓은 최대 미전송 이벤트 수
- lag 교차 확인: 스윕 10초 418, 15초 638, 18초 744, 20초 816, 22초 894, 25초 1,030, 초당 40 이벤트(v1과 v2)와 pause 길이의 곱과 같은 규모

| pause | 시행-단계 | 역행 | 중복 | load1 1분(단계) |
| --- | ---: | ---: | ---: | --- |
| 10 s | 8 | 0 | 52 | 11.3 |
| 15 s | 8 | 0 | 58 | 9.7 |
| 18 s | 8 | 0 | 58 | 8.7 |
| 20 s | 8 | 0 | 866 | 8.5 |
| 22 s | 8 | 0 | 3,358 | 5.0 |
| 25 s | 8 | 0 | 3,322 | 5.1 |

- 스윕 합계 0/48: 상한 3/48 = 6.25%, load1 5.0~11.3
- pause 타임라인: `pause_ms` 10,328~25,350(설정 10~25초), 20초 단계 20,270~20,923
- 중복 패턴: 10~18초 52~58, 22~25초 3,322~3,358
- 위 표의 이전 스윕(10~18초 54~64, 22초 3,370, 25초 3,358)과 같은 모양
- 20초 중복만 866 대 2,106으로 다름: 두 실행 모두 역행 0, 차이 크기 미주장

- 원 조건 load1 대조: 원 캠페인 `real` 20~30, 이번 before 실행 8~17
- `p20v2` after 3단계 21.8: 수정 후 조건 1단계만 구간에 닿음, before 조건은 구간 미달
- 공유 호스트 load1이 실행 중 5~22로 변해 before 팔로 20~30을 유지한 실행 0건
- 판정: 하네스 재실행 ✓, 원 조건 수치 재현 ✗(before 0/24, 스윕 0/48, load1 구간 미달)
- 새 위반률 주장 없음: 정본은 운영 클래스 11/144, 실제 스택 2/35 유지
- 별도 조건: EXP-100의 claim 지연·고부하 0/48(오염 조건), EXP-091 `none` 모드 0/108(load1 20~36)은 이 표와 합산 제외
- 차이 원인: 위 "실제 2/35·11/144와의 차이" 1~4 유지, 이번 실행은 여기에 before 조건 load1 8~17, n=24와 48(원 캠페인 144), DB와 앱 JVM 부재 추가
- GUI: 이 하네스는 broker와 consumer 콘솔 UI 미기동. 토픽과 오프셋은 감사 consumer와 `steps-<arm>.tsv`로 교차 확인, GUI 캡처 0건
- 원자료: 저장소 미보관, 아래 명령으로 재생성

### 재실행 검증 명령 (2026-12-02)

```sh
# JDK 25, 클린 worktree. jar는 한 번만 빌드한다.
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
./gradlew :Atlas-application:bootJar -x test --console=plain -q
bash .omp/scripts/measure-lock.sh acquire exp843-real 40

ARM=before ROUND=p20v2 TRIALS=8 PHASES=3 load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=after  ROUND=p20v2 TRIALS=8 PHASES=3 load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=before ROUND=p20hi TRIALS=8 PHASES=3 load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=before ROUND=sweepv TRIALS=8 PAUSE_SCHEDULE="10,15,18,20,22,25" \
  load-tests/kafka-outage/real-mode/run-real-mode.sh
ARM=negctl ROUND=c1 TRIALS=1 PHASES=1 LOAD_SECONDS=10 NEG_KEYS=5 \
  load-tests/kafka-outage/real-mode/run-real-mode.sh

bash .omp/scripts/measure-lock.sh release exp843-real
```

- 확인 절: 시작 줄 `publisher=` 값의 조건 일치 여부, `run-<arm>.json`의 `totals.steps`와 표 시행-단계의 일치 여부

## 근거 보강

- **주장/결정**: 저장소 산출물만으로 real 모드 재실행 가능, 원래 20초 조건에서 첫 전달 역행 0/24 / 0/48, 정본 11/144 / 2/35 대체 없음, 수정 효과 대조 미성립
- **측정 환경/표본**: `apache/kafka:3.9.1` 단일 KRaft, Docker 29.5.2(Colima 8 CPU), JDK 25 bootJar, 클린 worktree, measure lock; 시행당 이벤트 2,000, 8 시행 × 3 단계 = 24, pause 스윕 48, DB 지연 / 고부하 48, load1 5~22
- **가정**: claim = 메모리 복사(마이크로초), PostgreSQL / 앱 JVM / DB cursor / lease 락 미재현으로 층 위치는 EXP-100 아래; 원 캠페인 load1 20~30 미달, dbdelay 조건 load1 39~81은 오염 표시
- **공식/재계산**: 0/24 95% 상한 = 3/24 = 12.5%, 0/48 = 6.25%(rule of three); 검정력: 역행 비율 5.7~7.6%에서 24단계 1건 이상 확률 82~85%; relay lag 20초 816~906 ≈ 초당 40 이벤트 × 20초(800)
- **신뢰도/한계**: measured(로컬), 원 조건 수치 재현 실패, 원자료 저장소 미보관 / GUI 캡처 0건, 새 위반률 주장 0건; 남은 차이 = DB page 읽기, 앱 JVM 2대, 스케줄러, 파티션별 batch 분포
- **연결**: 시나리오 / 프로필 정의 [capacity-claim-register](../02-decisions/capacity-claim-register.md), 처리량 / 동시성 공식 [capacity-model](../02-decisions/capacity-model.md);

## 검증 상태

- 측정: before/after 각 0/24, pause 스윕 0/48, DB 지연과 고부하 0/48, 음성 대조군 5/5 검출
- 계산: 0/24 95% 상한 12.5%, 0/48 6.25%(rule of three), 검정력 82~85%
- 가정: claim = 메모리 복사, PostgreSQL, 앱 JVM, DB cursor 미재현
- 설계상 제외: 원 캠페인 load1 20~30, DB page 읽기, 앱 JVM 2대, 스케줄러
- 추가 검증: [#843](https://github.com/Neo1228/ATLAS/issues/843), [#835](https://github.com/Neo1228/ATLAS/issues/835), EXP-091, EXP-100
