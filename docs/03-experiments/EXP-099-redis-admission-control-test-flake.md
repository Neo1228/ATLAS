# EXP-099: Redis 입장 게이트 테스트 간헐 실패 원인

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문
  - 로컬 전체 `clean check`(헤드 `7655f063`)에서 `RedisStockAdmissionControlTest.releaseReturnsQuantityOnceAndConfirmedAdmissionsAreNeverReturned` 1회 실패, CI 미실패
  - 원인 및 결함 소재(테스트 결함/운영 코드 결함) 판별
- 상태
  - 로컬 기전 재현 및 #668 이후 GitHub Actions read-only 관찰 완료
  - 원 사건(7655f063)의 정확한 예외는 원 로그 소실로 재구성 불가
  - 결정과 재검토 조건은 아래
  - 가설·통제는 측정 전 커밋, 사전등록 뒤 H6~H9 추가
- 날짜: 2026-11-25
- 관련: [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [EXP-063](EXP-063-redis-gate-failopen-and-paired-rerun.md), [점검표](experiment-checklist.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 250-400 per arm; 43 CI runs |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Flake reproduction; no offered rate |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- 로컬 기전: `측정`(조건당 n=250~400, 탐침 실패 770건 전부 `fail_open`>0)
- CI 관찰: `측정`(#668 이후 43 run 중 Redis 6회, `FAILED` 0, 95% 상한 39.3%)
- 원 사건(7655f063) 예외 클래스: `설계상 제외`(원 XML / 로그 부재, 원인 귀속 범위 밖)
- `clean check` 전체 재실행: `설계상 제외`(약 24분, 운영 코드 무변경)
- CI 재판정: `운영 게이트`(Redis class 100회 또는 `FAILED` 1건, 현재 6/100)

## 문제

- 요구: `./gradlew clean check`의 재현 가능한 통과
- 영향: 간헐 실패 시 병합 전 검증에서 자기 변경 여부 판별 불가
- 대상: 1인 운영자와 에이전트 여러 명
- 빈도: 1회, 로컬 24분 전체 빌드 내부
- 확인 사실
  - 실패 지점: 테스트 파일 101행 `assertThat(gate.admit("c", one)).isFalse()`
  - 메시지: "Expecting value to be false but was true"
  - 코드 이력: 테스트 파일·운영 클래스 모두 `4e3c883b` 1커밋, 이번 실패 이전 무변경
- 결정: 원 실행 load, 예외 클래스, 컨테이너 상태, 빌드 로그·XML 미보관 → 원인 귀속 범위 밖
- 대안: 당시 raw log 복구, 로컬 원자료 부재로 실행 불가
- 재검토 조건: 같은 assertion 재발 시 아래 동시 보존
  - XML `system-out`의 `Admission gate unavailable` WARN과 예외 클래스
  - `fail_open` meter, Redis command latency, `uptime`/Docker state

가설 출발점

- fail-open: `RedisStockAdmissionControl.admit`의 Redis `RuntimeException` 시 거절 대신 **통과(true)**, 2초 Redis 회피 (코드 주석, ADR-0066)
- 테스트 timeout: `gate()` 200ms
- 예상 경로: `a`/`b`/`c` 중 1회 200ms 초과 또는 연결 실패 후 `c`=true → 101행 실패

## 가설과 반증 조건

| ID | 가설 | 지표 | 사전 예측 | 반증 조건 | 결정 영향 |
| --- | --- | --- | --- | --- | --- |
| H1 | Redis 명령·첫 연결 핸드셰이크 200ms 초과 → fail-open | 실패율, `fail_open`, WARN 클래스, 지연 | 자연 부하 0~1%, n=200이면 0건 가능 | `fail_open`=0, WARN 부재 또는 30초 조건 동일 실패율 | timeout 의존 테스트 수정, 운영 200ms 유지 |
| H2 | 반환·승인 실제 경쟁 또는 Lua 논리 결함 | `fail_open` 0 실패 | 0건 | `fail_open`≥1인 실패 전부 | 운영 결함 시 ADR-0094 및 회귀 테스트 |
| H3 | 고정 key 충돌·이전 실행 잔여 상태 | 동일 컨테이너 2연속 결과 | 통과 | 2연속 재생 전부 통과 | 재사용 설정 부재 |
| H4 | 컨테이너 준비 순서·첫 호출 연결 실패 | WARN 클래스, 실행 순서 | 0건 | `RedisConnectionException` 실패 0건 | retry 미추가 |
| H5 | 이웃 클래스 동일 JVM CPU·GC 경쟁 | 팔별 실패율, 지연 p99 | 단독 조건과 동일 | 이웃 조건 실패율 ≤ 단독, 분포 불변 | shard 구성 유지 |

- H1 상세: 실패는 Redis 명령 또는 첫 연결 핸드셰이크가 200ms를 넘겨 `RedisCommandTimeoutException`이 나고 fail-open으로 `true`가 된 것, 호스트 부하가 원인
- H1 반증: 실패 run의 `fail_open` 0·WARN 부재, 또는 같은 환경에서 timeout 30초 조건과 200ms 조건의 동일 실패율
- H1 예측: 자연 부하(load1 약 5/11코어)에서 200ms 조건 실패율 0~1%, n=200이면 0건 가능, 호출 지연 최댓값과 200ms의 여유는 측정
- H1 결정: 확정 시 모의 지연 없이 timeout을 키우고 `fail_open`을 단정, 운영 기본값 200ms는 EXP-063 근거로 유지
- H2 반증: 관측 실패가 모두 `fail_open`≥1이면 H2는 그 실패를 설명하지 못하므로 기각, 실패 0건이면 실패율 상한만 확보
- H2 예측: 0건(단일 스레드 순차 호출, Lua 스크립트는 Redis에서 원자적)
- H2 결정: `fail_open` 0 실패 1건이면 운영 결함으로 보고 ADR-0094와 회귀 테스트로 운영 코드 수정
- H3 반증: 같은 Redis에서 시나리오 2연속 재생에도 단정 전부 통과, 컨테이너는 클래스마다 신규 기동, 재사용 설정 부재
- H3 예측: 통과(재생 때 `c`는 이미 `0` 기록, 결과 `false`)
- H3 결정: 기각 시 변경 0건
- H4 반증: WARN 예외 클래스가 `RedisConnectionException`인 실패 0건, 또는 실패가 첫 테스트가 아닌 곳에서만 발생
- H4 예측: 0건
- H4 결정: 컨테이너 미준비 원인으로 기각, WARN `RedisConnectionException`은 `ConnectedEvent` 뒤 연결 초기화 timeout, 추가 retry 미채택
- H4 재검토: 재발 시 WARN 시각과 container healthy/connected timestamp를 XML·Docker inspect로 보존
- H5 반증: 이웃을 붙인 조건의 실패율이 단독 조건 이하이고 호출 지연 분포도 이동미실시
- H5 예측: 단독 조건과 동일(0~1%)
- H5 결정: 기각 시 shard 구성 유지

- H1·H4: 둘 다 fail-open 경로, 예외 클래스로 구분
- H2: fail-open 없는 실패라 H1과 배타적

## 통제

- 무변경 통제: 실제 테스트 클래스(수정 0건)를 조건 A로 반복, 탐침 복사본의 timeout 200ms 조건이 A와 같은 결과여야 탐침 신뢰
- 음성 통제: 탐침 명령 timeout 1ms
  - 기대: 같은 101행 단정과 `fail_open`>0으로 거의 모든 run 실패
  - 실패 0이면 0건 결과를 "재현 안 됨"으로 사용 불가
- 같은 환경 전후: 조건은 라운드마다 `A, B, C, ...` 교대 실행, 호스트 부하 변화의 한 조건 집중 방지, 라운드마다 `load average` 기록
- 표본: 팔마다 새 JVM·새 컨테이너, n ≥ 200, 0건이면 세 번의 법칙 상한 3/n(n=200이면 1.5%), 결론은 건수와 불변식(`fail_open` 유무)만 사용
- 교란 요인 기록: 호스트 load average, 형제 에이전트 부하 실험, Docker 컨테이너 수, 프로브 복사본과 실제 클래스 차이

## 사전 등록 이후 추가(관찰 기반 가설, 측정 전 커밋)

첫 탐침 실행(n=3, 자연 부하) 관찰 2건

- Lettuce `CommandListener` 측정 Redis 명령 지연 1~3ms, 200ms 대비 낮은 수준
- 클래스 첫 실행 테스트가 이 `release...` 테스트, 그 첫 `admit()` 전체(연결 포함) 약 170~300ms
- 위 관찰로 아래 가설 추가, 두 가설의 조건은 이 절 작성 시점 실행 전, 결과 2·3에서 측정

| ID | 가설 | 반증 조건 | 지표 | 사전 예측 | 결정 영향 |
| --- | --- | --- | --- | --- | --- |
| H6 | 호스트/JVM 전체 200ms 이상 정지(GC/CPU 기아)로 명령 timeout 선행 만료 | GC 정지 <100ms, 실패 0건, 또는 CPU 기아 지연 <200ms, 실패 0건 | 팔별 실패율, GC 정지, 지연 상위 | 두 조건 0건 | H1 원인이 정지임을 입증, timeout 의존 제거 근거 |
| H7 | 첫 `admit()` 지연은 연결 수립(Netty·DNS)이며 timeout 구간 밖 | timeout 30ms 조건 `probe30`의 첫 테스트 실패 | 팔별(30ms) 실패율, 첫 admit 지연 | 30ms 조건 0건, 음성 통제(1ms)만 실패 | 기각 시 연결 시간이 timeout에 포함, H1/H4 설명 변경 |

- H6 상세: 오래 사는 테스트 JVM(512MB 힙, 앞선 클래스 수십 개)에서만 발생 가능성
- H6 결정: 1건이라도 나오면 H1의 구체적 원인이 정지임을 입증, 테스트 timeout 의존 제거 근거
- H7 근거: H7 커밋 전 이미 실행 중인 예비 실행 n=3에서 T=50, 100, 150ms 전부 통과

## 사전 등록 이후 추가 2(본 루프 결과 뒤, 측정 전 커밋)

- 시점: 본 루프(조건 4개, 조건당 n=250) 종료 뒤 작성, 본 루프 집계는 결과 절
- 관찰: timeout 30ms 조건 실패 12건 중 10건이 `release...` 테스트 `c` 단정
- WARN 클래스: `RedisCommandTimeoutException`이 아닌 `RedisConnectionException`, `fail_open`=3(`a`~`c` 전부 통과)
- 의미: H7(연결은 timeout 구간 밖)과 모순
- 연결 단계 측정 루프 `P3Connect`(콜드 JVM마다 `connect()` 1회·첫 EVAL 1회)는 이 절 커밋 몇 분 전 시작, 이 결과는 사전 등록 검증이 아닌 사후 가설 검증

| ID | 가설 | 반증 조건 | 지표 | 예측 | 결정 영향 |
| --- | --- | --- | --- | --- | --- |
| H8 | 첫 연결 초기화(HELLO)가 timeout 안에 끝나지 않음 → fail-open·2초 breaker | 초기화 시간 >30ms 비율이 T=30 조건 실패 비율(4.8%)과 95% 구간 밖 불일치 | 팔별 connect 실패율, 초기화 시간 분포, 예외 문구 | 초기화 >30ms 비율 = T=30 실패 비율 4.8%, T=200은 n=400에서 0건 | 일치 시 기전 확정, T=200 0건은 원 실패의 꼬리 가능성만 |
| H9 | CPU 기아(nice 15 JVM, hog 22개) T=200 초기화 timeout | 초기화 최댓값 <200ms, T=200 실패 0건 | T=200 실패율, 초기화 p99/max | 초기화 상승, 200ms 미만(미정) | 실패 시 원 실패 계열의 CPU 기아 재현, 테스트 timeout 분리 |

- H8 상세: T가 작을수록 빈발
- H8 판정 근거: 초기화 시간은 `ConnectedEvent`에서 `ConnectionActivatedEvent`까지
- H9 비고: 예측 항목은 "모르겠다"로 기록

## 대안

| 대안 | 기각 또는 채택 기준 |
| --- | --- |
| 아무것도 미실시 | N회 재현 0·원인 미확정 시 결론, 운영 코드 추측 변경 배제 |
| 테스트 `@RepeatedTest`·재시도 | 원인 은폐, `test-hygiene` 금지, 미채택 |
| 테스트 명령 timeout 증가 | H1 확정 시만 채택, `unreachableRedisFallsThroughInsteadOfRejectingOrders`는 200ms 유지 |
| 운영 `command-timeout` 기본값 증가 | EXP-063의 200ms 유지 지지, 운영 경로 신규 자료 부재, 미채택 |

## 사전 부검

- 루프의 호스트 부하 미생성·0건 시 "H1 기각"이 아니라 "재현 실패, 상한 x%"로 기록, H1 가능성은 지연 분포로 별도 서술
- 탐침 복사본과 실제 테스트 차이로 결과가 갈릴 수 있어 무변경 통제 유지
- 컨테이너 수 상한 6과 형제 에이전트 Docker 사용 범위 내 순차 실행, 동시 컨테이너 1개
- 되돌리기: 테스트만 바꾸는 PR이면 커밋 되돌리기로 종료, 별도 worktree에서 이 PR 커밋 rollback과 변경 전 상태의 `cmp` 일치 확인

## 방법

- 실행 단위: 새 JVM(`-Xmx512m`, Gradle 테스트 worker 기본 힙과 동일)
  - 실행기: JUnit Platform Launcher로 클래스 1회 실행
  - 컨테이너: 클래스마다 Testcontainers가 `redis:7.4-alpine` 신규 기동
- Gradle 미경유라 CI shard 필터 미사용, shard 팔만 `atlas.test.shard=1/4` 필터 적용(Redis 테스트는 가중치표 기준 shard 1/4 배정)
- 조건
  - `real`: 수정 전 실제 테스트 클래스, 변경 0건
  - `probe200`: 같은 소스 복사본에 계측 추가, timeout 200ms
  - 계측: 명령 지연 `CommandListener`, 호출별 지연, `fail_open` 카운터, timeout 시스템 속성
  - `probe30`: timeout 30ms
  - `neg1`: timeout 1ms, 음성 통제
  - 실행 순서: 라운드마다 `real, probe200, probe30, neg1` 교대
- 연결 단계: 운영 설정 클래스 `RedisStockAdmissionControlConfiguration`로 클라이언트 생성
  - 측정: 콜드 JVM마다 `connect()` 1회, 첫 `EVAL` 1회
  - 핸드셰이크: `ConnectedEvent`→`ConnectionActivatedEvent`
  - timeout: 30/200/10000ms 교대
- CPU 기아: 이 JVM만 `nice -n 15`, 같은 시간 `nice -n 5` `yes` 22개
- 원칙: 다른 프로세스(`nice 0`) 방해 없이 유휴 CPU만 사용
- 실측: load1 중앙값 약 110~200(계획 약 100 초과)
- 판정 규칙: 한 run의 어떤 테스트라도 실패하면 그 run 실패
- 원인 귀속: 탐침 조건은 `fail_open` 카운터, 실제 클래스는 WARN 줄(`unreachable...` 테스트의 `RedisConnectionException` 1줄 제외, 그 밖의 `RedisConnectionException`·`RedisCommandTimeoutException` 줄이 fail-open 증거)

## 결과 1: 자연 부하·콜드 JVM (조건당 n=250)

- 조건: load1 중앙값 10.0, 최대 16.7

| 조건 | run 실패 | 실패한 테스트(건) | `fail_open` 0인 실패 |
| --- | --- | --- | --- |
| `real` (수정 전 실제 클래스) | **0/250** (세 번의 법칙 상한 1.2%) | - | 미해당 |
| `probe200` (무변경 통제) | **0/250** | - | 미해당 |
| `probe30` | 12/250 (4.8%) | release 10, concurrent 2, manySkus 1 | 0 |
| `neg1` (음성 통제) | 250/250 | release 247, concurrent 250, manySkus 250 | 0 |

- 음성 통제 반응: `neg1` release 실패 247건 전부 이번 실패와 같은 101행 단정
  - 단정: `assertThat(admit("c", ...)).isFalse()`
  - 메시지: "Expecting value to be false but was true"
  - `fail_open`=3(`a`, `b`, `c` 전부 통과)
- `neg1` 나머지 3 run의 release 통과 이유는 확정 불가(원 구동기·원자료 부재)
- 탐침 복사본과 실제 클래스 결과 동일(둘 다 0/250)
- 해석: 계측의 결과 영향 0건(건수 기준, 실제 클래스 지연 분포는 `설계상 제외`, 탐침은 Lettuce `CommandListener` 값)
- 탐침 조건 실패 테스트 770건(이 절 `probe30` 13 + `neg1` 747, 결과 3 `probe200` 10)
- 판정: 전부 해당 테스트 `fail_open`>0, `fail_open`=0 실패 0건
- `probe30` 실패 12 run 중 release 10 run의 WARN은 `RedisConnectionException`
  - 원인: 연결 초기화 timeout(결과 2)
  - 나머지 2 run(concurrent, manySkus): `RedisCommandTimeoutException`
- 지연 여유(`probe200`, n=250): Redis 명령 지연(Lettuce `CommandListener`, 1ms 단위)
  - run별 최댓값: p50 7ms, p99 23ms, 최댓값 99ms
  - 분모: 테스트 인스턴스 1,500개
- 지연 여유 상세: 200ms 이상 0건, 100ms 이상 0건
- 첫 테스트 `admit()` 1회 최대 시간(연결 포함): p50 207ms, p99 458ms, 최댓값 474ms
- 해석: 200ms 초과 빈발에도 통과, 연결 시간 자체는 timeout 밖(결과 2)

## 결과 2: 연결 초기화의 timeout 구간 포함 (n=400)

- 조건: load1 중앙값 8.9

| timeout | 첫 호출 실패 | 실패 내용 | 핸드셰이크 ms p50 / p95 / p99 / 최댓값 | 핸드셰이크 ≥30ms / ≥50ms / ≥100ms |
| --- | --- | --- | --- | --- |
| 30ms | 15/400 (3.75%, Wilson 95% 2.3~6.1%) | 초기화 timeout 9, 명령 timeout 6 | 22 / 34 / 46 / 67 | 45 / 2 / 0 |
| 200ms (운영 기본값) | **0/400** (상한 0.75%) | - | 21 / 37 / 46 / 60 | 59 / 3 / 0 |
| 10000ms | 0/400 | - | 21 / 37 / 46 / 73 | 74 / 2 / 0 |

- `connect()` 전체: p50 257~261ms, 최댓값 500~568ms(Netty, DNS 리졸버 초기화 포함), timeout 200ms에서도 실패 0
- 해석: 연결 전체가 아니라 연결 직후 핸드셰이크 구간만 timeout 적용
- 첫 `EVAL`: p50 6ms, 최댓값 24ms(timeout 10000 조건)
- 실행 판정: handshake >30ms 비율 11–19%, 30ms-arm fail rate 3.75%로 사전 예측 불일치
- 결정: handshake elapsed만으로 H8 failure rate 설명 불가
- 대안: Lettuce timeout interval 계측
- 재검토 조건: 같은 arm에서 ≥20 timeout failures와 interval coverage 확보

## 결과 3: CPU 기아 (load1 110~200)

| 측정 | 조건 | 실패 | 비고 |
| --- | --- | --- | --- |
| 연결 단계 (콜드 JVM) | timeout 200ms | 2/40 | 초기화 1, 명령 1, p50 82, p99 234, max 234ms |
| 연결 단계 | timeout 30ms | 33/41 (80%) | 핸드셰이크 p50 55ms |
| 연결 단계 | timeout 10000ms | 0/41 | 핸드셰이크 p50 81, 최댓값 248ms |
| 클래스 단독 | `real` (수정 전) | **6/45 run** | release 101행 2, concurrent 84행 2, manySkus 163행 3 |
| 클래스 단독 | `probe200` | 8/45 run | release 5(`fail_open`>0), 그 밖 5 |

- 101행 실패 2 run의 WARN `RedisConnectionException` 2줄
  - 1줄: `unreachable` 테스트 몫
  - 1줄: release 테스트 첫 연결
- 수정 전 실제 클래스: CPU 기아에서 이번 실패와 같은 101행 단정 실패
  - 메시지: "Expecting value to be false but was true"
  - WARN: fail-open 증거(연결 초기화 timeout)
- 같은 부하에서 concurrent·manySkus 테스트도 같은 이유로 실패
  - 이유: 명령 timeout 뒤 breaker 2초 동안 전부 통과
  - 이번 로컬 실패에서는 미실패

## 결과 4: 지연 주입과 변이 확인 (결정적 조건)

- 수정: `RedisStockAdmissionControlTest.gate()`의 명령 timeout 200ms → 30초, 코드 변경은 이 줄과 주석뿐
- 비교: 같은 환경에서 변경 전 소스와 수정 소스 교대 실행

| 조건 | 변경 전(timeout 200ms) | 수정(timeout 30초) |
| --- | --- | --- |
| TCP 첫 바이트 300ms 지연, 복사본, n=10 | **10/10 run 실패**(release 10, concurrent 10, manySkus 10) | 0/10 (테스트 40/40 통과) |
| 0.4초 pause/0.15초 unpause, 변이 사본(30초→200ms), n=12 | **12/12 run 실패**(release 4, concurrent 7, manySkus 12) | 0/12 |
| CPU 기아 (결과 3과 같은 조건), 교대 n=60 | 3/60 (manySkus 3, release 1) | 0/60 (상한 5%) |

- 변이 절차: 수정 파일을 `$TMPDIR`에 백업, `Duration.ofSeconds(30)`→`Duration.ofMillis(200)` 사본 컴파일로 위 조건 실패 확인
- 복원 확인: 작업 파일과 백업의 바이트 단위 `cmp` 일치, 변이는 사본에만 적용
- 변경 전 소스 조건 합: CPU 기아 `real` 6/45 + `orig` 3/60 = 9/105
- 비교: 수정 0/60, 단측 Fisher 정확 검정 p=0.015
- 합산 주의: 두 조건은 서로 다른 시간대 측정이라 참고용, 같은 라운드 교대 쌍(3/60 대 0/60)만의 p=0.12로 유의성 미확보
- 결정적 팔: 지연 주입 10/10 대 0/10, pause 12/12 대 0/12가 수정 효과를 입증
- H3 통제: 같은 Redis 컨테이너에 `release...` 시나리오를 `@RepeatedTest(3)`로 연속 3번 재생, 3/3 통과
- 컨테이너 재사용: 저장소 `testcontainers.reuse.enable` 부재, 사용자 `testcontainers.properties` 부재

## 결과 5: shard JVM (이웃 클래스, n=12)

- `atlas.test.shard=1/4` 필터 12 run, 48/48 Redis 테스트 통과, `ModuleBoundaryTest`는 매 run 실패
- 별도 `P3Run` 재현: 실험 runner classpath의 `RedisStockAdmissionControlProbe`가 ArchUnit production package rule 위반 76건
- 대조: probe classpath 제외 시 7/7 규칙 통과
- 결정: 실험 runner classpath artifact로 종결, 재검토 조건은 정상 Gradle `ModuleBoundaryTest` failure 1건

## 가설 판정

| ID | 판정 | 근거 |
| --- | --- | --- |
| H1 | 기전 재현, 원 사건 귀속은 범위 밖 | 탐침 770 failures 전부 `fail_open`>0, CPU 기아 `real` 6/45, 원 사건 exception·XML 소실 |
| H2 | 이 표본에서 운영 결함 증거 부재 | `fail_open`=0 실패 0건 |
| H3 | 기각 | 같은 컨테이너 3회 연속 재생 3/3 통과, 재사용 설정 부재, `c` decision `0` |
| H4 | 제어 timeout 경로와 원 사건 분리 종결 | WARN `RedisConnectionException`, `ConnectedEvent` 뒤 초기화 timeout, 원 사건 readiness timestamp 부재 |
| H5 | 효과 미입증, shard 변경 0건 | shard JVM Redis 0/48, standalone 0/250, 작은 표본 |
| H6 | GC 원인 미지지, CPU 기아 경로 재현 | GC max 20.7ms(n=12), CPU 기아 동일 fail-open |
| H7 | **기각** | 30ms 조건 12/250 실패, 9건이 `Connection initialization timed out after 30 millisecond(s)`, 사전 예측 0건 불일치 |
| H8 | 정량 연관성 미입증 | init timeout 9/15, handshake 11–19% 대 fail 3.75%, 나머지 6/15 |
| H9 | **확인** | 연결 단계 2/40, 클래스 6/45, 핸드셰이크 최댓값 234~248ms, 사전 예측 불일치 |

- H1 재검토: 재발 시 XML `system-out` WARN exception, `fail_open`, latency, host load 동시 보존
- H2 대안: Redis 정상 응답 후 Lua decision trace, 재검토 조건 `fail_open`=0 assertion failure 1건
- H4 대안: 재발 시 `docker inspect` healthy timestamp와 first connection event 비교
- H4 재검토 조건: WARN의 healthy/ConnectedEvent 이전 발생 1건
- H5 재검토: 이웃 class 조건 Redis failure 1건 또는 CI Redis class 100회 도달
- H6 재검토: Redis 호출과 겹친 GC pause ≥100ms 또는 재발 XML의 GC pause correlation
- H8 대안: Lettuce timeout 구간 계측, 재검토 조건 동일 arm에서 ≥20 timeout failures 수집과 계측 구간 확인

## 결정

- **테스트만 수정**: `RedisStockAdmissionControlTest.gate()` 명령 timeout 200ms → 30초
- 검증 대상: 승인, 반환, 확정 논리와 SKU 시드, timeout은 대상 아님
- 운영 `command-timeout` 기본값 200ms 유지: EXP-063의 유지 지지, 운영 fail-open은 설계 의도(ADR-0066)
- `unreachableRedisFallsThroughInsteadOfRejectingOrders`도 같은 `gate()` 사용으로 timeout 30초, 영향 0건
- WARN 근거: 이 테스트는 매번 `RedisConnectionException`(연결 거부), timeout 대기 부재(`probe200` 250/250, WARN 250줄, `RedisCommandTimeoutException` 0건)
- 운영 의미: 부팅 직후 첫 요청이 CPU 극빈곤 호스트에서 연결 초기화 timeout이면 fail-open(PostgreSQL 경로) 처리 경로
- 근거: 설계 허용 동작이라 코드 무변경
- 하한 자료: 콜드 핸드셰이크 p99 46ms, `command-timeout` 축소 검토자의 하한 참고
- 원 사건 귀속: 7655f063 failure의 동일 기전 귀속은 범위 밖, 당시 log·XML 미보존
- 원 사건 대안: 원 artifact 복구(현재 부재)
- 원 사건 재검토: 같은 failure 1회 재발 시 XML `system-out` WARN exception, `fail_open`, command latency, host load 동시 보존

## 주장 표

| 주장 | 증거 | 확신도 |
| --- | --- | --- |
| 이 테스트의 101행 실패 경로: Redis timeout → fail-open → `c` `true` | 음성 통제 247/250, `probe30` 10건, 지연 주입 10/10, pause 변이 12/12, 모두 `fail_open`>0 | 확인 |
| 수정 전 실제 클래스가 CPU 기아에서 같은 단정 실패 | `real` 6/45 run(101행 2건), 같은 부하 `orig` 3/60 | 확인(로컬 단일 호스트) |
| 자연 부하에서 수정 전 실제 클래스 실패율 | 0/250, 상한 1.2% | 확인(0건, 상한만) |
| 원 로컬 실패의 기전 귀속 | 같은 assertion fail-open 재현, 7655f063 로그 소실 | 범위 밖, 기전 가능성만 |
| 연결 초기화(핸드셰이크)의 timeout 구간 포함 | 콜드 JVM p99 46ms, CPU 기아 최대 약 250ms | 확인(로컬) |
| 수정(30초)의 실패 경로 제거 | 지연 주입 0/10(대조 10/10), pause 0/12(변이 12/12), CPU 기아 0/60 | 확인, CPU 기아 쌍 비교 p=0.12 |
| 운영 코드 결함 배제 | 실패 770건 전부 `fail_open` 설명, `fail_open`=0 failure 0건 | 이 표본 증거 부재, 부재 증명 아님 |
| GC 정지 원인 | Redis interval 중 pause max 20.7ms(n=12) | 현재 표본 미지지 |
| #668 merge 뒤 CI Redis 테스트 실패 | `CLASSTIME` 3회, `FAILED` 0, 상한 63.2% | 재확인 12 runs, 6회, 0/6, 상한 39.3% |
| 실험 runner `ModuleBoundaryTest` 실패 원인 | 1/7 rule, 76 violations, 대조 7/7 | classpath artifact로 종결 |

- 원 로컬 실패 기전 상세: 같은 기전 재현은 원인 가능성 입증
- 재검토 조건: 재발 시 XML WARN exception class, `fail_open`, command latency, host load 보존
- CI 추가 관찰: 2026-11-26T03:30Z 재수집
  - 모집단: 병합 뒤 Backend CI 12 runs, shard job 24개
  - 결과: Redis class 6회, `FAILED` 0(정확 95% 상한 39.3%)
- CI 판정: 실패율 실제 값 미주장, 재검토 조건은 Redis class 실행 누적 100회(상한 약 3%) 또는 Redis `FAILED`/fail-open WARN 1건
- 누적 현황
  - 전체 43 run(성공 42, 취소 1), Redis class 16회
  - `FAILED` 0, 상한 17.1%
- runner 판정 상세: runner가 `com.atlas.application.service.impl.RedisStockAdmissionControlProbe`를 production class로 import한 classpath artifact

## 전체 검증

- 수정 뒤 `./gradlew clean check` 전체(리베이스 직전 헤드): 성공, 테스트 1,104건 실패 0(XML 186개)
- 수정 전 같은 헤드 전체 실행 미실시: 원 실패는 `7655f063`의 24분 전체 빌드, 그 로그에 예외 클래스 부재

## 되돌리기

- 코드 변경은 테스트 파일 한 줄과 주석
- 절차: 별도 worktree에서 이 PR의 테스트 커밋 `git revert`, `origin/main` 같은 파일과 `cmp` 바이트 단위 비교
- 결과: 일치, `cmp` 출력 부재, 임시 worktree 삭제

## 삭제한 파일의 내용

- 범위: 실험 구동 스크립트와 원자료(run별 JSON 줄, 로그)는 저장소 미업로드, 아래가 방법과 집계 전부
- 실행기: `junit-platform-launcher`로 클래스 1개를 `Launcher.execute`하는 약 40줄 `main`(기본 패키지)
- 출력: 테스트마다 `이름|상태|ms|예외 메시지`, 끝에 `System.exit(0)`
- 실행 명령: `java -Xmx512m -Dp3.timeoutMs=<ms> -cp <classes>:<Gradle test runtimeClasspath> P3Run <팔> <클래스>`
- classpath: 임시 Gradle init script로 `sourceSets.test.runtimeClasspath.asPath`를 파일에 기록
- 탐침 복사본 변형
  - 클래스 이름 변경
  - `Duration.ofMillis(200)` → `Duration.ofMillis(Long.getLong("p3.timeoutMs", 200L))`
  - 컨테이너 라벨 `atlasexp=p3`
  - `gate.admit(`을 호출 시간 측정 정적 메서드로 변경
  - `RedisClient.addListener(CommandListener)`로 명령 지연 기록
  - `SimpleMeterRegistry` 수집, `@AfterEach`에서 `fail_open` 카운터 출력
  - 로직(단정, 시나리오) 무변경
- 지연 주입 프록시: 서버→클라이언트 첫 바이트를 300ms 늦추는 `ServerSocket` 기반 TCP 프록시 약 40줄, 테스트의 `"redis://" + REDIS.getHost() + ":" + REDIS.getFirstMappedPort()`만 프록시 주소로 변경한 복사본
- pause 주입: 테스트 컨테이너(라벨 `org.testcontainers=true`, 이미지 `redis:7.4-alpine`)에 `docker exec redis-cli info clients`의 `connected_clients` ≥2일 때만 `docker pause`, 0.4초 뒤 `docker unpause`, 0.15초 휴지 반복
- pause 선행 조건: 연결 전 pause 시 컨테이너 시작 대기 실패(`ContainerLaunchException`), 첫 시도(변이 15건 실패) 폐기
- 집계: run마다 한 줄 JSON을 저장소 밖 임시 폴더에 축적
  - 필드 1: 조건, 라운드, load1
  - 필드 2: 테스트별 상태, 메시지, WARN 예외 클래스 건수
  - 팔별 집계: 위 표
- 팔별 n: 표에 기록
- 루프 소요
  - 본 루프 1,000 run 약 55분, 연결 단계 1,200 run 약 13분
  - CPU 기아 연결 단계 약 20분, 클래스 단독 90 run 약 35분
  - 수정 비교 120 run 약 40분, shard 12 run 약 29분
- 컨테이너: 순차 실행으로 동시 Testcontainers 컨테이너 1개
  - 대조용: 직접 기동 `atlasexp=p3` 라벨 Redis 1개
  - 종료 뒤: 라벨 `atlasexp=p3` 컨테이너 0개, `redis:7.4-alpine` 컨테이너 0개
- 컨테이너 확인 한계: Testcontainers 기동 컨테이너는 라벨 부착 불가(탐침 복사본 제외) → 이미지로 확인
- 교란 요인: 같은 호스트 다른 에이전트 부하 실험(load1 5~16, CPU 기아 구간 최대 약 240)
- 호스트 스왑: 8GB 중 약 6.9GB(측정 시작 1회)
- 완화: 본 루프 1,000 run 연속 55분을 라운드마다 조건 교대로 실행해 시간대 영향 분산

## EXP-105 종결 결과

- 재실행 표기: 아래 CI 관찰의 2026-11-25 값은 이전 에이전트 보고
- 재확인 값: 2026-11-26T03:30Z, 병합 뒤 12 runs, Redis class 6회, `FAILED` 0
- 기록 위치: 주장 표와 재현 명령 문단

### CI 관찰 (#668 이후, read-only)

- 병합: PR #668, origin/main `b071a963`, 2026-11-25 16:35:45Z
- 실행: `gh api repos/Neo1228/ATLAS/actions/workflows/<Backend-CI-ID>/runs?per_page=100&page=<n>`로 Backend CI 기록 2026-11-02~11-25 1,083 workflow runs 확인
- 비교 모집단: 완료된 `push` on `main`과 `pull_request` 이벤트
- 병합 전: 884 runs, 919 attempts(성공 783, 실패 82, 취소 19)
- 병합 뒤: 6 runs/6 attempts(3 main push, 3 PR), 6/6 성공
- 해석 한계: 워크플로 수준 집계, Redis 단위 실패율로 해석 배제
- 실행 방법: job endpoint `gh api repos/Neo1228/ATLAS/actions/runs/<run-id>/attempts/<attempt>/jobs?per_page=100`으로 completed Application test shard jobs 집계
- 로그 저장: `gh api --allow-escape-sequences repos/Neo1228/ATLAS/actions/jobs/<job-id>/logs`로 log body 저장·검색
- redirect 주의: GET은 download redirect 추적을 위해 `--allow-escape-sequences` 사용, 로그 GET 응답 HTTP 200
- shard attempts: 성공·실패 820개(전 808, 후 12), `CLASSTIME ... RedisStockAdmissionControlTest` 확인 class execution 전 141회, 후 3회
- `FAILED` line: 전 0/141(95% rule-of-three 상한 2.13%, exact 2.10%), 후 0/3(근사 상한 100%, exact 63.2%)
- 후 관찰 한계: CI failure rate 정밀 추정 불가한 작은 표본
- 실패 shard attempt 13개: 전부 병합 전, Redis `FAILED` 0
- 실패 내역: 로그 명시 7건(BuyerFlow 1, PayPal 1, LocationFault 5), 6건은 `prometheus-metrics` dependency download 실패
- 집계 원칙: 다른 test/job 실패를 Redis failure로 미집계
- 재현 명령(읽기 전용)
  - `gh api repos/Neo1228/ATLAS/actions/workflows/<Backend-CI-ID>/runs?per_page=100&page=<n>`
  - run attempt마다 `gh api repos/Neo1228/ATLAS/actions/runs/<run-id>/attempts/<attempt>/jobs?per_page=100`
  - shard log는 `gh api --allow-escape-sequences repos/Neo1228/ATLAS/actions/jobs/<job-id>/logs`
- 집계 열: run event/branch/conclusion/attempt
- 집계 열: shard job conclusion, `CLASSTIME` class-name hit, `FAILED` test-name hit
- 결정: CI의 #668 이후 Redis test failure 0/3 관찰, 테스트별 실패율 실제 값 미확정
- 대안: 관찰 횟수 증가
- 재검토 조건: Redis class execution 100회 또는 그 전 Redis test `FAILED`/fail-open WARN 1건 시 재판정
- 2026-11-26T03:30Z 재수집(읽기 전용 `gh api`, 같은 방법), 0/6의 95% 정확 상한 1−0.05^(1/6)=39.3%
  - 모집단: 병합 뒤 Backend CI 12 runs, shard job 24개
  - 결과: Redis class 6회(전부 `Application tests (1/4)`, success), `FAILED` 0/6, 상한 39.3%
- 진행 속도: 6/100에서 정지, 약 12시간에 6회 속도면 100회까지 약 7일 추가(6회/11시간 산술, 예측 아님)
- 로그 캡처: post-#668 successful jobs는 `if: failure()` upload step이 실행되지 않아 XML artifact 부재
- 실패 job artifact: retention 7일, XML `system-out`에 WARN 포함(artifact GET 200, 포함 XML 33개 중 WARN 포함 15개)
- local test XML: `Admission gate unavailable ... RedisConnectionException` 1행 확인
- #668 변경: test timeout 200ms→30초, exception logging/capture 신규 추가 부재
- 기존 logging: production WARN과 XML `system-out`이 이미 예외 클래스와 함께 기록
- 원 사건 한계: 7655f063 실행 XML·log 부재, 당시 exception class 복구 불가
- 결정: 원 사건은 같은 fail-open 기전 가능성 재현, 그 기전으로 미확정
- 대안: 사건 재발 시 artifact 보존
- 재검토 조건: 해당 assertion 재발 1회에서 아래를 같은 run에 수집
  - WARN exception class, `fail_open` meter
  - command latency, host load

### ModuleBoundaryTest runner 원인

- 실행: 문서 launcher 접근으로 `java -Xmx512m -cp "<probe classes>:<Gradle test runtimeClasspath>" P3Run shard com.atlas.ModuleBoundaryTest`
- 결과: 7개 rule 중 6개 성공, `dependenciesRespectLayeredModulePackages` 1개 실패(exit 0은 experiment runner `System.exit(0)`)
- 원인: `ClassFileImporter.importPackages("com.atlas")`가 probe directory의 `RedisStockAdmissionControlProbe`를 test source가 아닌 production package에서 읽기
- 위반: `@Testcontainers`, `GenericContainer`, AssertJ/JUnit dependency 등 76 architecture violations
- 대조: probe classes directory 제외 같은 7-rule class 실행 7/7 success
- 결정: 실험 runner classpath artifact, CI/Gradle 구조 테스트 실패 아님
- 원인, 대안, 재검토 trigger: 위 claim과 동일

## 재실행 결과 (2026-11-26, #707)

- 이슈: [Issue #707](https://github.com/Neo1228/ATLAS/issues/707)

- 대상: 주장 표 중 로컬 전용 항목
- 변이: 커밋된 시험 파일 한 줄(`Duration.ofSeconds(30)`→`Duration.ofMillis(200)`), 복원 뒤 `cmp` 일치
- Gradle: `--no-build-cache cleanTest`, 통과·실패만 확인이라 호스트 부하 무관

| 주장 | 다시 실행한 것 | 관측(n) | 판정 |
| --- | --- | --- | --- |
| CI 12 run, Redis 6회, `FAILED` 0 | read-only로 #668 이후 run과 로그 재집계 | 12 run(push 6), 6회, 0, 상한 39.3%, 전체 43 run, 16회 | 재현 ✓ |
| pause 팔: 변이 12/12, 수정 0/12 | 연결 뒤 0.4초 pause/0.15초 unpause, 1실행 1~2주기 | 변이 4/6, 수정 0/6, 정지 없는 변이 4/4(n=1) | 방향 재현 ✓, Fisher p=0.030, 비율 미재현 |
| 지연 10/10 대 0/10, CPU 기아 3/60, 6/45 대 0/60, 자연 0/250 | 원 구동기(`P3Run`, TCP 지연 프록시, pause 스크립트)와 원자료 | 재실행 불가, 구동기 저장소 미업로드, `$TMPDIR` `find $TMPDIR -name 'P3Run*'` 결과 0, 250회 루프 예산 밖 | 재현 불가(구동기·원자료 부재), 확신도 유지 |
| `clean check` 1,104 테스트 0 실패 | 전체 빌드 | 재실행 안 함, 운영 코드 무변경, 약 24분 빌드 | `설계상 제외`(운영 코드 무변경, 약 24분 빌드, 근거 유지) |

- 문장 정정: 주장 표의 "pause 변이 12/12"와 "pause 0/12 (변이 12/12)"는 원래 측정 값, 구동기 부재
- 재시도 값: n=6에서 4/6, 같은 변이의 다른 구동기 결과라 합산 배제
