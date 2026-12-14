# EXP-085: 장애 주입 조건별 5회 반복과 예약 불변식 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `40/s`, VU `64 threads`, S/P `P2/S3`

- 질문
  - [EXP-070](EXP-070-real-stack-fault-injection.md) 감사 불변식(응답받은 예약 유실 0, order 대 location 수 일치, 중복 예약 없음)의 조건별 유지 여부
  - 조건: PostgreSQL 서버 재시작, 크래시 복구, application CPU, 메모리 압박
  - location 서버 `kill` 재실행 시 결과 변동 폭
- 상태: 탐색 실험, 조건별 n=5(추가 2조건 포함 9개 조건, 45회)
  - **가설은 실행 전에 기록**, 해당 커밋의 git 이력 잔존
  - 커밋: `wip(experiment): 장애 주입 하네스 초안과 EXP-085 가설을 실행 전에 기록한다`
  - 하네스: `load-tests/fault-injection/` 반영
- 날짜: 2026-11-25
- 관련 실험
  - [EXP-068](EXP-068-stage-evidence-map.md)(8단계 표 A1, A2)
  - [EXP-070](EXP-070-real-stack-fault-injection.md), [EXP-071](EXP-071-production-like-fault-injection.md)
  - [EXP-066](EXP-066-db-outage-convergence.md), [EXP-072](EXP-072-kafka-outage-relay.md)
- 관련 문서: [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md)
- 관련 식별자: D-144

## 배경

- [EXP-068](EXP-068-stage-evidence-map.md)의 8단계 장애 주입 표 지적 2건
  - (A1) "PostgreSQL 서버 재시작(WAL 재생)", "CPU, 메모리 스트레스" `추가 검증`(EXP-068에 실행 기록 없음)
  - (A2) EXP-066/070/071/072의 조건별 n=1, 실행 도구 미반영 → 저장소만으로 재현 불가
- n=1의 한계: "이 조건의 1회 성공"만 확인, 실행 간 변동(같은 조건의 클라이언트 응답 분포)은 `설계상 제외`(측정 범위 밖)

## 가설

- 판정 기준: 아래 불변식 중 1회라도 위반 시 해당 가설 오류, 증거 보존 후 원인 추적

- H1 (핵심): 8개 조건(대조군 포함, "조건" 표의 앞 8개)의 모든 실행 조건 만족
  - (a) 응답(200, 201, 202) 예약 유실 0
  - (b) order 대 location 수 일치
  - (c) 중복 예약 0
  - (d) 90초 내 모든 workflow 종결
- H2 (`docker restart`): PostgreSQL 컨테이너 이미지의 `SIGINT`(fast shutdown) 정지 → 종료 시 체크포인트 기록, 시작 로그 `redo starts at` **부재**
  - "재시작"의 WAL 재생 미발생
  - WAL 재생 근거는 아래 `kill`, `crash` 조건 담당
- H3 (컨테이너 `kill`, postmaster SIGKILL): 재시작 5회 모두 `not properly shut down`, `redo starts at`, `redo done at` 로그 기록
  - 실제 WAL 재생 발생
  - 클라이언트 `201` 수신 예약의 재시작 후 잔존 5회
  - 클라이언트 응답 = EXP-070 n=1 값(`201` 280, `500` 4, `503` 276)과 같은 형태, `503` 수백 건
- H4 (`crash`, WAL writer SIGKILL): postmaster의 컨테이너 유지 + 모든 backend 재기동
  - 로그 `redo starts at` 기록
  - 장애 구간 응답 오류 < `kill`(EXP-071 n=1: `500` 11, `503` 9)
- H5 (application CPU 압박): 불변식 유지
  - 요청 일부의 시간 초과(상태 0), `5xx` 종결 가능, DB 도달 요청 정리
  - 처리 지연 증가
- H6 (application 메모리 한도 64MiB 아래까지 충전): 대부분 OOM 없이 통과(`restart_count` 0), 불변식 유지
  - JVM 증가분으로 일부 실행 OOM 종결 가능, 예측 분기
- H7 (application 메모리 한도 128MiB 초과 충전): 커널의 JVM OOM kill + compose 재시작 정책 재기동
  - 5회 모두 `restart_count`≥1, `oom_killed` true
  - 진행 중 요청의 상태 0, `5xx` 종결
  - order DB 커밋 workflow의 복구 worker 완료, 불변식 유지
- H8 (location B 서버 `kill` 반복): 5회 모두 560건 `RESERVED` 수렴
  - 클라이언트 `201`/`202` 비율 = EXP-070 n=1(`201` 205, `202` 355)과 같은 방향
  - 실행마다 수십 건 변동
- H9 (대조군, 장애 없음): 5회 모두 `201` 560건, 불변식 전체 유지
- H10 (복구 지연): order DB `kill`, `restart` 시 EXP-070의 DNS 부정 캐시(10초) 영향
  - DB 복구 후 첫 `201`까지 8초 이상 소요

## 조건

- 하네스
  - `load-tests/fault-injection/run-fault-injection.sh`(실행), `compose.yaml`(스택)
  - `reservation_load.py`(부하), `audit_invariants.py`(감사, 요약)
- 동작: 단일 명령 실행, 종료 시 프로젝트(컨테이너, 네트워크, 볼륨) 삭제
- 스택(실행마다 신규 기동)
  - application JVM 1개(2 CPU, 1 GiB 한도, `-XX:MaxRAMPercentage=60`)
  - inventory-location JVM 2개(창고 A, B)
  - PostgreSQL 18.6 3개(order 1, 창고별 1), mailpit
  - 이미지: `eclipse-temurin:25-jre`, `postgres:18.6`
  - jar: 2026-11-25 `origin/main`(`fdbc106b`) `bootJar`
  - 결제 `disabled`, 복구 worker 기본값(poll 1초, lease 30초)
- 부하
  - 요청당 주문 1건, 창고 A SKU 2개, 창고 B SKU 1개(EXP-070과 같은 모양)
  - 초당 40건 14초 일정 속도(총 560건), 클라이언트 스레드 64개, 요청 시간 초과 15초, **재시도 배제**
  - 실행 전 같은 스택에 초당 20건 5초 워밍업(다른 SKU)
- 장애: 부하 시작 3초 뒤 주입, 지속 시간 기본 6초(`FAULT_FOR`)
- 감사(DB 직접 집계, 이 실행 생성 행만)
  - (a) 200, 201, 202 응답 요청의 종료 시 order DB `RESERVED` 부재 = 유실
  - (b) order `RESERVED` workflow 수 = 창고 A 예약 수 = 창고 B 예약 수 = 세 SKU reserved 수량
  - (c) order workflow, 각 창고의 `order_id` 중복 0, 예약 항목 수량 ≠ 1 행 0
  - (d) 90초 내 미종결 상태 0: `PENDING`/`RETRY_PENDING`/`COMPENSATING`/`COMPENSATION_REQUIRED`/`CANCEL_PENDING`
- 장애 종류:

| 조건 | 주입 방법 | 비고 |
| --- | --- | --- |
| none | 무주입 | 대조군 |
| order-db-restart | `docker restart -t 10`(order DB) | 정상 종료 후 시작 |
| order-db-kill | `docker kill`(postmaster SIGKILL), 6초 뒤 `docker start` | 크래시 복구 |
| order-db-crash | WAL writer 프로세스만 `kill -9`, postmaster의 backend 재기동 | 컨테이너 유지 |
| app-cpu | application cgroup 내 CPU 바쁜 루프 6개, 6초 | 가설 H5 |
| app-memory | application cgroup 내 `/dev/shm` 한도 대비 약 64 MiB 부족(504~512 MB), 6초 | 가설 H6 |
| app-oom | 동일 방법, 한도 약 128 MiB 초과(694~705 MB), 6초 | 가설 H7 |
| location-b-kill | `docker kill`(location B JVM), 6초 뒤 `docker start` | EXP-070 반복 |
| app-cpu-throttle | `docker update --cpus 0.2`(CFS 하드 한도) 6초, 이후 `--cpus 2` 복구 | **실행 뒤 추가**(편차 1) |
| order-db-kill, 즉시 시작 | `docker kill` 직후 `docker start`(`FAULT_FOR=0`) | **실행 뒤 추가**(H10 확인) |

- 호스트: Apple 실리콘 Mac, Colima Docker VM(8 CPU, 약 13 GB)
  - **같은 VM의 다른 에이전트 Gradle, Testcontainers, compose 스택 동시 실행**
  - 본 실행 40회의 전후 스냅샷 80개 호스트 1분 load average 3.4~10.6(중앙값 5.7)
  - 시간 값은 맥락용, 결론은 개수, 불변식
- 실행 순서
  - 1~8번째 조건: 각 5회 연속, 무작위화 배제
  - 1~4번째: location-b-kill, none, app-oom, order-db-restart
  - 5~8번째: order-db-kill, order-db-crash, app-cpu, app-memory
  - 이후 app-cpu-throttle, order-db-kill 즉시 시작
  - 본 실행 전 조건별 n=1 시험 실행 1회, 집계 제외(편차 2)

## 결과(각 n=5, 요청 560건)

### 불변식

| 조건 | n | 유실 0 | 수 일치 | 중복 0 | 수렴 | 4개 모두 |
| --- | --- | --- | --- | --- | --- | --- |
| none | 5 | 5 | 5 | 5 | 5 | 5 |
| order-db-restart | 5 | 5 | 5 | 5 | 5 | 5 |
| order-db-kill | 5 | 5 | 5 | 5 | 5 | 5 |
| order-db-crash | 5 | 5 | 5 | 5 | 5 | 5 |
| app-cpu | 5 | 5 | 5 | 5 | 5 | 5 |
| app-memory | 5 | 5 | 5 | 5 | 5 | 5 |
| app-oom | 5 | 5 | 5 | 5 | 5 | 5 |
| location-b-kill | 5 | 5 | 5 | 5 | 5 | 5 |
| app-cpu-throttle(추가) | 5 | 5 | 5 | 5 | 5 | 5 |
| order-db-kill 즉시 시작(추가) | 5 | 5 | 5 | 5 | 5 | 5 |

- 45회 전체 네 불변식 유지, 위반 0건

### 클라이언트 응답: 실행 5회 최소/중앙값/최대, 요청 수

| 조건 | 201 | 202 | 500 | 503 | 상태 0(응답 없음) | 응답은 실패인데 DB는 `RESERVED` |
| --- | --- | --- | --- | --- | --- | --- |
| none | 560 / 560 / 560 | 0 | 0 | 0 | 0 | 0 |
| order-db-restart | 524 / 533 / 534 | 0 | 2 / 5 / 6 | 20 / 23 / 30 | 0 | 0 / 1 / 1 |
| order-db-kill | 287 / 290 / 291 | 0 | 4 / 5 / 5 | 264 / 265 / 269 | 0 | 0 / 0 / 1 |
| order-db-crash | 554 / 555 / 556 | 0 | 4 / 5 / 6 | 0 | 0 | 0 / 0 / 1 |
| app-cpu | 560 / 560 / 560 | 0 | 0 | 0 | 0 | 0 |
| app-memory | 560 / 560 / 560 | 0 | 0 | 0 | 0 | 0 |
| app-oom | 148 / 150 / 166 | 0 | 0 | 0 | 394 / 410 / 412 | 0 / 1 / 1 |
| location-b-kill | 135 / 136 / 139 | 421 / 424 / 425 | 0 | 0 | 0 | 0 |
| app-cpu-throttle(추가) | 474 / 489 / 501 | 0 | 0 | 59 / 71 / 86 | 0 | 20 / 32 / 38 |
| order-db-kill 즉시 시작(추가) | 534 / 536 / 537 | 0 | 3 / 5 / 5 | 18 / 19 / 22 | 0 | 0 / 0 / 1 |

- "응답은 실패인데 DB는 `RESERVED`" = 클라이언트 200, 201, 202 외(5xx, 시간 초과) 응답 + order DB `RESERVED` workflow 잔존 요청 수
  - 위반 아님(응답을 받지 못한 요청의 실제 성공)
  - 같은 key 재요청 재생 여부 = 이 하네스 재시도 부재로 `설계상 제외`
- 응답 `201`, `202` 중 `RESERVED` 미잔존 요청 = 45회 모두 0건

### 장애 발생 증거와 복구 시간

| 조건 | order DB 로그 `not properly shut down` | `redo starts at` | application 재시작 | 커널 OOM 이벤트 |
| --- | --- | --- | --- | --- |
| order-db-restart | 0/5 | 0/5 | 0/5 | 0/5 |
| order-db-kill | 5/5 | 5/5 | 0/5 | 0/5 |
| order-db-kill 즉시 시작 | 5/5 | 5/5 | 0/5 | 0/5 |
| order-db-crash | 5/5 | 5/5 | 0/5 | 0/5 |
| app-oom | 0/5 | 0/5 | 5/5 | 5/5 |
| 나머지 | 0 | 0 | 0 | 0 |

- 크래시 복구 지표(`redo starts at`/`redo done at`): `kill` 5회, 즉시 시작 `kill` 5회, `crash` 5회 로그 전체 기록
  - `docker restart` 5회 = 정상 종료 시작, WAL 재생 0(H2 그대로)
- DB 재개방 후 첫 `201`(각 n=5, 시작 명령 반환 시각 기준)
  - `restart` 0.40~0.50초
  - `kill`(6초 뒤 시작) 0.45~0.54초
  - `kill`(즉시 시작) 0.31~0.38초
  - 마지막 오류 응답 = 그 뒤 1.1초 내 종료
- **수렴 시간(부하 종료 후 모든 workflow 종료까지, 맥락용)**
  - 대부분 0.4~0.6초
  - `restart` 3/5, `crash` 1/5, `app-oom` 3/5, 즉시 시작 `kill` 2/5 = 19.5~21.4초
  - `app-cpu-throttle` 5/5 = 24.8~25.5초
  - `location-b-kill` 9.7~14.3초(location JVM 기동 포함)
  - location 제외 15초 이상 14회 = 모두 "응답은 실패인데 DB는 `RESERVED`" 요청 1건 이상(throttle 20~38건)
  - 반대로 해당 요청 존재 + 0.4~0.6초 수렴 실행 = 6초 `kill`에 2회 → 관계는 필요조건 방향, 충분조건 아님
- 20초 꼬리: 서버 무응답 요청 workflow의 lease(`lease-duration` PT30S) 해제 후 복구 worker 처리 시점(부하 시작 후 약 33초)과 일치
- lease 만료 시각 직접 측정값 없음 → **가정 기반 설명**

## 가설 대조

| 가설 | 결과 |
| --- | --- |
| H1 불변식 유지 | 맞음, 45회 모두 위반 0 |
| H2 restart는 WAL 재생 부재 | 맞음, 5/5 `redo starts` 부재 |
| H3 kill은 WAL 재생, 응답 형태는 EXP-070과 동일 | 맞음, 5/5 재생, 수치는 아래 |
| H4 crash는 kill보다 오류 소수 | 대체로 맞음, 수치는 아래 |
| H5 CPU 압박은 시간 초과, `5xx` 가능 | **틀림(조건 약함)**, 수치는 아래 |
| H6 메모리 한도 근처는 OOM 0 | 맞음, 5/5 OOM 0, 지연 변화 0(최대 0.04~0.26초) |
| H7 한도 초과는 OOM kill과 재시작 | 맞음, 5/5 커널 OOM 이벤트, 컨테이너 재시작, 약 10초 연결 거절(상태 0) |
| H8 location B kill 반복은 수십 건 흔들림 | **틀림**, 수치는 아래 |
| H9 대조군 | 맞음, 5/5 `201` 560 |
| H10 DNS 부정 캐시 10초 지연 | **틀림**, 수치는 아래 |

- H3: `201` 287~291 / `500` 4~5 / `503` 264~269 = EXP-070 n=1(280, 4, 276) 범위
- H4: `500` 4~6, `503` 0; EXP-071 n=1 `500` 11, `503` 9보다 적은 수; 하네스 차이, 이유 미규명
- H5: 560건 전체 `201`, 최대 지연 0.19~0.59초; 바쁜 루프 6개의 JVM 기아 미달성 → 하드 한도 조건 추가
- H8: `201` 135~139, `202` 421~425, 5회 변동 4건 이내
- H8 차이: EXP-070 n=1(`201` 205, `202` 355) 대비 약 70건 = 반복 편차 아닌 설정 차이(아래)
- H10: `restart`, `kill`(6초 뒤), `kill`(즉시) 모두 DB 재개방 후 0.3~0.5초 첫 `201`; EXP-070의 10초 지연 = 이 하네스 미재현, 이유 미규명(아래)

### 설명이 필요한 차이

- **location B 응답 형태의 EXP-070 대비 `202` 다수**
  - `docker start` 반환 후 location JVM 기동 5.1~10.5초(location B 로그 `Started ... in`, 10회) 추가
  - 실제 중단 6초가 아닌 약 11~16초(수렴 = 장애 종료 후 13.8~17.8초)
  - EXP-070의 미기록 조건(자원 한도 없음, 기동 시간) 차이 추정, 이 실행으로 미분리
- **EXP-070의 10초 지연 미재현**: 후보 2개
  - (가) 이 하네스의 compose 서비스 이름 접속은 같으나 해당 실험의 `networkaddress.cache.negative.ttl`, 재시작 타이밍 조건 미기록으로 동일성 확인 불가
  - (나) 해당 지연의 그 실험 스택 Docker DNS 동작 의존
  - 구분, 소멸 여부 확인 불가; EXP-070 결론 미번복, "이 하네스 미재현"만 기록

### 하네스의 위반 검출

- 시험 실행(집계 제외) 중 하네스 오류로 location B 미재시작 실행 1회
  - 감사 `lost` 421, 수 불일치, 미수렴 보고(시험 실행 1회, 의도 음성 대조군 아닌 우연)
- 의도적 불변식 파괴 음성 대조군 미생성 → "감사가 위반을 놓치지 않는다"의 근거 = 이 1건뿐

## 편차

1. `app-cpu`의 무효과(H5) → 실행 뒤 `app-cpu-throttle` 추가, 사전 가설 부재
   - 결과: `503` 59~86건, 요청 최대 지연 3.3~4.1초, 응답 실패 + DB `RESERVED` 요청 20~38건, 불변식 유지
   - 같은 이유로 `order-db-kill` 즉시 시작도 H10 확인용 실행 뒤 추가
2. 본 실행 전 조건별 n=1 시험 실행 1회
   - 하네스 오류 3개 수정: 컨테이너 조회의 종료 컨테이너 제외(`docker compose ps -a` 변경)
   - OOM 판정의 재시작 정책 `State.OOMKilled` 소거 → `docker events` 변경
   - 정상 종료 후 수렴 시간 측정의 환경 스냅샷 시간 혼입
   - 시험 결과 집계 제외
3. 조건별 5회 연속 실행 → 시간대 효과(공유 머신 부하 변동)의 조건 혼입, 무작위화 배제
4. EXP-070과의 차이
   - 컨테이너 자원 한도(application 2 CPU, 1 GiB 등)
   - location의 `restart` 정책 없는 러너 시작
   - application만 `restart: unless-stopped`
   - Python 부하 생성기(EXP-070 도구 미공개), 매 실행 신규 스택

## 이 결과가 증명하는 것과 아닌 것

- 증명(이 스택, 이 조건, 조건별 n=5)
  - 장애 9종, 대조군의 응답 예약 유실, order 대 location 불일치, 중복 예약 0건
  - PostgreSQL SIGKILL, 크래시 복구 후 클라이언트 `201` 예약 전체 잔존
  - `kill` 5회 287~291건, 즉시 시작 `kill` 5회 534~537건, `crash` 5회 554~556건
  - application 커널 OOM 사망 시 order DB 커밋 workflow 전체 완료
- 미증명
  - n=5의 희소 경쟁 검출 한계: "0/5"의 5% 미만 위반율 배제 불가(5회 전체 통과 확률 = 위반율 p 13%에서도 약 50%)
  - 컨테이너 SIGKILL의 커널 기록 데이터 무손실
  - fsync 설정, 정전, VM 디스크 캐시 유실, WAL 손상 = `설계상 제외`
  - "커밋 행 잔존" = 프로세스 크래시 한정
  - 단일 호스트 단일 Docker VM, 다른 작업과 자원 공유; 시간 값 일반화 배제
  - 장애 구간 6초(application OOM 재시작 약 10초) < lease 30초; lease 초과 중단 = EXP-066 메모리 모델 결과만 근거
  - `추가 검증` 항목
    - Kafka 중단(EXP-072 n=1 유지), 디스크 가득 참, 네트워크 분리, 지연
    - 손실(EXP-070, 071 n=1 유지), application 다중, 로드 밸런서
    - 장애 중 재시도(같은 idempotency key 재생), relay 보유 application kill
  - CPU 압박: "바쁜 루프" 무효과, "하드 한도 0.2 CPU"만 유효; 실제 운영 이웃 간섭과 동일시 배제

## 용량 가정

- 프로필: `P2` / `S3` 등록; 주장 대상은 RPS가 아니라 장애 조건별 불변식, 실제 app 2 CPU/1 GiB, location 2대, PostgreSQL 3개
- 실제 조건: 40/s×14초=560 요청, 클라이언트 스레드 64, 재시도 배제, 부하 시작 3초 뒤 6초 장애 주입; 2,000/s offered `S3`와 별개
- 실측: 조건 9개×n=5(45회); 네 불변식(응답 예약 유실 0 / order 대 location 수 일치 / 중복 0 / 90초 수렴) 위반 0
- 산정: 부하량 `40 × 14 = 560 요청`; `P2` 노드 / 2,000/s 산정 미적용, 결론 단위는 개수와 불변식
- 신뢰도: 측정(조건별 n=5); 누락 가정: 단일 호스트 load 3.4–10.6, 같은 VM의 다른 에이전트 부하 미분리
- 상세: [capacity-claim-register#exp-085](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 검증 상태

- 조건별 불변식: `측정`(9개 조건×n=5, 45회, 요청 560건)
- 클라이언트 응답 분포 / 복구 시간: `측정`(조건별 5회 최소/중앙값/최대)
- lease 만료 시각과 20초 꼬리: `가정`(lease PT30S, 복구 worker poll 1초)
- 희소 위반율, 커널 데이터 무손실, WAL 손상: `설계상 제외`(fsync, 정전, VM 디스크 캐시 범위 밖)
- Kafka 중단, 네트워크 분리, 같은 key 재생: `추가 검증`(EXP-072, 하네스 후속 항목)

## 재현

```bash
./gradlew :atlas-application:bootJar :atlas-inventory-location:bootJar
FAULTS="order-db-kill app-oom" RUNS=5 load-tests/fault-injection/run-fault-injection.sh
```

- 결과 경로: Git 제외 로컬 디렉터리의 `fault-injection/<시각>/<조건>/run-<n>/`(git 무시)
  - 파일: `requests.jsonl`, `result.json`, `meta.json`, 컨테이너 로그
  - 추가: 실행 전후 `uptime`, `docker stats` 요약
  - 종료 시 조건별 표 출력
- jar 경로: Docker VM 판독 불가 경로(예: `$TMPDIR`) 빌드 시 `APP_JAR`, `LOCATION_JAR`로 판독 가능 경로 제공
- 확인 범위: Docker 1대

## 후속 제안

- 이 하네스 기준 반복 항목
  - Kafka 중단, 네트워크 분리, lease 초과 중단
  - application 2대, 같은 idempotency key 재요청
- 20초 꼬리 원인(lease 만료)의 복구 worker 로그, workflow `lease_until` 조회 직접 확인
- EXP-070 DNS 부정 캐시 10초 지연 조건의 `networkaddress.cache.negative.ttl` 변경 반복으로 규명
