# EXP-090: 잠금 실패 예외와 ticket 행 크기

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `30 threads`, S/P `-`

> 정리 안내: Part A 실행 파일(`load-tests/admission-lock-probe/`)은 저장소 오염 방지 목적으로 삭제
>
> - 동작·실행 방법: 이 문서 끝 "삭제한 파일의 내용" 절
> - 파일 복원: 커밋 `546d8002` 이후 이력

**상태:** 로컬 합성 측정, 운영 부하/SLA 근거 아님, 값은 맥락 전용

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | - |
| VU/thread | 30 threads |
| duration | 12.8s |
| dataset | 900 joins; 50k tickets |
| 공식 | 공식 미적용 (rate 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Shared-host lock probe; observed ~70/s |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- [ADR-0083](../02-decisions/adr/ADR-0083-admission-operational-values-and-lock-failure.md) 결정 대상: `lock_timeout` 값, 잠금 실패 응답, tombstone 정리 여부
- 필요 지식: 세 가지

1. PostgreSQL 잠금 대기 초과(55P03)·교착(40P01)의 Spring 예외와 현재 HTTP 응답
2. 한 Seller-SKU join 집중 시 지연, `lock_timeout`의 정상 경합 503 방지 하한
3. `admission_ticket` 행 1개의 인덱스 포함 바이트, 정리 문장 소요

- 예상(코드 읽기 기준, `가정`)
  - `AccountAuthenticationIntegrationTest`: JdbcTemplate 경로 55P03을 `UncategorizedSQLException`으로 단정 → JPA 경로와 예외 종류 상이
  - `GlobalExceptionHandler`: 잠금 계열 예외 처리 부재(`git grep` `Lock`, `Deadlock` 0건) → 둘 다 500

## 환경과 방법

- 호스트: macOS 27.2.1 arm64, Colima Docker VM(8 CPU)
  - 동시 실행: 다른 에이전트의 Gradle·Testcontainers
  - load average 14.2, 15.4, 13.5 — 1분/5분/15분, 문서 작성 시점 기준
  - 기준 시점: 문서 작성 시점, 측정 순간 아님
  - 해석: 시간 값은 맥락, 결론은 종류·개수
- 스택: PostgreSQL 18.6(Testcontainers, docker, image 기본 설정)
  - 앱: 실제 `AdmissionServiceImpl`, `CampaignServiceImpl`, JPA, JdbcTemplate
  - Hikari: `application.yml` 기본(풀 10, connection-timeout 500 ms)
- Part A
  - `load-tests/admission-lock-probe/run.sh`: harness(`AdmissionLockProbeExperiment.java`)를 test 소스에 임시 복사/실행/삭제(아래 절)
  - 실행 횟수 1회, 예외 종류 n=1, 지연 표본은 아래 표
  - 일반 `check` 미포함
- Part B
  - `EXP-090-admission-lock-failure-and-tombstone-size.sql`을 `postgres:18.6` 컨테이너(image 기본 설정)에서 3회 실행
  - 매번 테이블 신규 생성

## 결과 A: 잠금 실패 예외(n=1)

| 상황 | Spring 예외 | SQLState | 현재 HTTP 응답(코드 읽기, 변경 전) |
|---|---|---|---|
| JdbcTemplate 경로 `lock_timeout` (`QueueRepository.lockCounter`, join 안) | `UncategorizedSQLException` | 55P03 | 500 INTERNAL_ERROR (`handleUnexpected`) |
| JPA 경로 `lock_timeout` (`CampaignService.close`의 `findWithWriteLock`) | `CannotAcquireLockException`(cause `LockTimeoutException`) | 55P03 | 500 |
| 교착(두 Seller-SKU counter를 반대 순서로 잠금) | 한 트랜잭션은 성공, 다른 하나는 `PessimisticLockingFailureException` | 40P01 | 500 |
| `statement_timeout` | `QueryTimeoutException` | 57014 | 503 + Retry-After (이미 매핑됨) |

- 변경 전 응답: `GlobalExceptionHandler` 코드 읽기 기준
  - 실제 HTTP 재현 미실시
  - 변경 후: `LockFailureMappingIntegrationTest`가 실제 PostgreSQL 예외로 503 확인(변경 전 핸들러 실패 여부는 PR 본문)
- 교착: PostgreSQL의 한쪽 중단(`deadlock_timeout` 기본 1초, 실제 중단 소요는 `가정`)
- `join`이 타 연결 잠금 대기로 막힌 경우: `lock_timeout` 500 ms 절단까지 750 ms(n=1, 트랜잭션 시작·롤백 포함)

## 결과 A: 한 Seller-SKU join 지연(공유 호스트)

| 호출 방식 | 표본 | p50 | p95 | p99 | 최대 | 완료율 |
|---|---:|---:|---:|---:|---:|---:|
| 직렬 1 스레드 | 300 | 41.9 ms | 125.3 ms | 194.6 ms | 386.2 ms | — |
| 동시 10 스레드 × 30 | 300 | 253.5 ms | 715.4 ms | 998.5 ms | 1,435.6 ms | 전체 9.4 s, 약 32/s |
| 동시 30 스레드 × 30 | 900 | 350.4 ms | 853.2 ms | 1,363.9 ms | 1,885.6 ms | 전체 12.8 s, 약 70/s |

- 세 실행 오류 0건(join 예외 0)
- 동시 호출 지연: Hikari 풀(10개) 대기 + 한 Seller-SKU counter 행 잠금 대기 혼재, 미분리(결정)
  - 이유: 수치는 `lock_timeout` 하한 결정 전용, 분해해도 결정 불변
  - EXP-092 12회 재측정(G9): 동시 30 스레드 오류 전부 풀 대기(`CannotCreateTransactionException`), `lock_timeout` 오류 0건 → 풀 대기 주도 간접 근거
  - 대안: Hikari `pendingThreads`, `usage` 메트릭 + `pg_locks` 대기 시간 동시 기록
  - 재검토: 운영 join p99 2초 초과 또는 풀 대기 시간이 연결 사용 시간의 50% 초과 시
- 직렬 p50 41.9 ms: 공유 호스트 부하 + 매 join 만료 검사/counter 잠금/삽입 혼재, 원인별 분해 미실시(결정)
  - 이유: 시간 값, 호스트 부하가 폭 생성(EXP-092 G8: 동일 코드 실행 간 폭 200% 이상)
  - 대안: 전용 호스트 `pg_stat_statements` 문장별 평균 시간 분해
  - 재검토: 저부하 전용 호스트에서 직렬 p50 20 ms 미만 안정 확인 시

## 결과 B: ticket 크기와 정리 비용(n=3, 1,000,000행)

| 항목 | 값 | 비고 |
|---|---:|---|
| heap | 215,580,672 B | 3회 동일 |
| 인덱스 4개(PK, `(campaign_id, idempotency_key)` UNIQUE, `(seller_id, sku_id, sequence)` UNIQUE, 만료 부분 인덱스) | 256.9~257.1 MB | |
| 행당 합계 | 472.6~472.8 B | heap 215.6 B + 인덱스 약 257 B |
| 30일 넘고 주문이 가리키지 않는 EXPIRED, CHECKOUT_FAILED | 450,059~450,064행 | 30일 초과·주문 미참조 |
| A: 새 인덱스 없이 batch 500 삭제(정리할 행이 있을 때) | 4.7~19.4 ms | PK(`ticket_id`) 순서 최고령 행 우선, 3,537 buffer |
| C: 부분 인덱스 `(created_at, ticket_id) WHERE status IN (EXPIRED, CHECKOUT_FAILED)`, 정리할 행이 있을 때 | 1.3~7.3 ms | 인덱스 35 MB |
| D: 부분 인덱스 있음, 정리할 행이 없는 정상 상태 | 0.37~10.3 ms | 10~20 buffer |
| B: 새 인덱스 없음, 정리할 행이 없는 정상 상태 | 1,426~1,822 ms | 549,934행 전부 필터 폐기, 24,272~27,995 buffer read |

- 합성 입력: 상태 분포 80% EXPIRED, 10% FAILED, 10% SUBMITTED, 시각 60일 균등
  - 운영 분포: 외부 입력 필요(위 한계 절)
- `purchase_order_stub`: 실제 `purchase_order`의 `ticket_id UNIQUE`(FK 없음)와 같은 모양 5만 행 모의 테이블
  - 실제 `purchase_order` 사용 측정 아님
- 초판: 동일 트랜잭션 내 후보 삭제·즉시 측정
  - dead tuple 포함 → 정상 상태 비용 0.64~1.5초 부풀림
  - 현재 판: 삭제 커밋 + `VACUUM` 후 측정(오류·수정 문서 기록)

## 해석과 한계

- **예외 두 갈래(측정)**
  - 55P03: JdbcTemplate `UncategorizedSQLException`, JPA `CannotAcquireLockException`
  - SQLState 기반 분류 부재 시 한쪽 누락
- **한 Seller-SKU join 처리량 상한 약 70/s**(이 호스트, 풀 10, 30 호출자)
  - 최대 지연 1.9초 = `lock_timeout` 하한 근거
  - 2초: 측정 최댓값 근접, 정상 경합 절단 소지
  - 5초: 약 2.6배
- **행 크기 약 473 B(측정)**
  - 1 GiB = 약 227만 행
  - EXP-086 주 격자 구매자 300명의 ticket 300~645건/판매 곱 → 대략 3,500~7,500번 판매(곱셈, 실측 운영 값 아님)
- **정리 문장: 새 인덱스 부재 시 정상 상태마다 표 전체 스캔(측정)**
  - 550k행 1.4~1.8초
  - 행 수 비례 외삽 미실시
- 한계
  - 단일 호스트, 공유 VM, Colima 기본 디스크
  - 합성 데이터(실제 ticket 상태 분포 아님)
    - 결정: 합성 분포 유지
    - 필요 외부 입력: 운영 `admission_ticket` 상태별 행 수, `created_at` 분포
    - V1 근거: 행당 크기(약 473 B)만
    - 재검토: 운영 DB 30일 초과 종료 상태 ticket 비율이 합성 가정(약 45%)과 20%p 초과 차이 시
  - 교착: 테스트 생성 두 행 교착 1종
  - Flyway·`lock_timeout` 상호작용: 아래 "EXP-105 종결 결과" G11에서 앱 2대 동시 기동
  - 원자료 저장소 미보관(EXP-033 동일 정책)
  - 표 = 정본

## 검증 상태

- `측정`: 결과 A n=1, `lock_timeout` 500 ms 절단 750 ms, `join` p50 41.9 ms(n=300)
- `측정`: ticket 행 크기 약 473 B, 1 GiB 약 227만 행
- `계산`: 550k행 정리 1.4~1.8초, 한 Seller-SKU 처리량 상한 약 70/s
- `가정`: 합성 ticket 상태 분포(종료 상태 약 45%), 운영 `admission_ticket` 분포는 `운영 게이트`
- `설계상 제외`: 단일 호스트, 공유 VM, 합성 데이터, 행 수 비례 외삽

## 재현

- Part A `load-tests/admission-lock-probe/`: 삭제
  - 실행 전 커밋 `546d8002` 이후 이력에서 복원(동작은 문서 끝 "삭제한 파일의 내용")
- Part B: 저장소 `.sql` 그대로 실행

```sh
# Part A (Testcontainers, 약 1~2분)
load-tests/admission-lock-probe/run.sh $TMPDIR/atlas-...
# Part B (컨테이너에는 label을 붙이고 끝나면 지운다)
docker run --rm -d --label atlasexp=g1 -e POSTGRES_PASSWORD=x --name g1-pg postgres:18.6
docker exec -i g1-pg psql -U postgres -v ON_ERROR_STOP=1 < docs/03-experiments/EXP-090-admission-lock-failure-and-tombstone-size.sql
docker rm -f g1-pg
```

## 삭제한 파일의 내용

- 이 절: 저장소에서 삭제한 Part A 하네스 동작의 문서 이관, 본문과 구분
- 목적: 잠금 실패 예외 종류 + 한 Seller-SKU join 지연 측정(EXP-090 Part A)
- 구성
  - PostgreSQL 18.6 컨테이너를 Testcontainers로 기동
  - harness(`AdmissionLockProbeExperiment.java`): `check` 미포함 목적, `run.sh`가 `atlas-application/src/test/java/com/atlas/experiment/`에 임시 복사/실행/삭제
- 실행: `./gradlew --no-daemon --no-build-cache :atlas-application:cleanTest :atlas-application:test --tests 'com.atlas.experiment.AdmissionLockProbeExperiment'`(JDK 25, `DOCKER_HOST` 필요)
  - 출력: 환경 변수 `PROBE_OUT`, 기본 `$TMPDIR/atlas-...`
- 결과 수치·표본 수: 본문 표 정본

## EXP-105 종결 결과

- 재실행 표기
  - G11: 이 에이전트 직접 실행
  - 컨테이너·볼륨: `atlasexp=t5db` 라벨, 종료 시 삭제
  - 도구 설치 0건(PostgreSQL 18.6 이미지, 기존 앱 jar)
  - 원자료(앱 로그, psql 출력): 저장소 미반영, 집계는 아래 표 전체

### G11: 두 앱 동시 기동과 Flyway 잠금

- 가설(G11): 두 인스턴스의 동일 빈 DB 동시 기동에도 Flyway advisory lock의 마이그레이션 직렬화 → 둘 다 기동, `flyway_schema_history` 한 벌
- 반증 조건: 한쪽 기동 실패, 이력 중복, 실패 행 유무
- 방법
  - 컨테이너 `postgres:18.6` 1개, 반복마다 새 데이터베이스
  - 앱 jar(`origin/main`의 `bootJar`) 2개 프로세스 동시 시작
  - 연결 URL 옵션: `options=-c statement_timeout=30000 -c lock_timeout=5000`(운영 동일 값)
  - 서로 다른 포트, `ATLAS_JWT_ALLOW_EPHEMERAL_KEY=true`
- 측정 항목
  - 두 앱 로그의 `Started AtlasApplication` 여부
  - 종료 후 `flyway_schema_history` 행 수/최대 `installed_rank`/실패 행 수
  - 로그의 `Migrating schema` 건수
  - 잠금 오류 문구(`55P03`, `lock timeout`, `advisory lock`) 건수

| 반복 | 앱 A 기동 | 앱 B 기동 | 이력 행 수 / 최대 rank / 실패 행 | `Migrating schema` 로그(A/B) | 잠금 오류 문구(A/B) |
| --- | --- | --- | --- | --- | --- |
| 1 | 성공 | 성공 | 5 / 5 / 0 | 5 / 0 | 0 / 0 |
| 2 | 성공 | 성공 | 5 / 5 / 0 | 0 / 5 | 0 / 0 |
| 3 | 성공 | 성공 | 5 / 5 / 0 | 5 / 0 | 0 / 0 |
| 4 | 성공 | 성공 | 5 / 5 / 0 | 0 / 5 | 0 / 0 |
| 5 | 성공 | 성공 | 5 / 5 / 0 | 5 / 0 | 0 / 0 |

- 결과
  - 5/5 반복 두 앱 기동, 이력 5행(V1~V5), 실패 0
  - 마이그레이션 로그: 매번 한 앱만(A 3회, B 2회)
  - 앱 A 선시작에도 B 마이그레이션 반복 존재 → 잠금 획득 주체 비고정
  - 잠금 관련 오류 문구 0건
  - 가설 반증 0/5, 상한 3/5 = 60%, 표본 부족
  - `pg_stat_activity` advisory lock 대기 관측: 3초 동안 0.1초 간격 30표본, 대기 세션 0
  - 표본 window 3초 < 앱 기동 시간 → 대기 순간 포착 실패 소지
  - 대체 근거: "한 앱만 마이그레이션" 로그 사실
  - 앱 종료 코드: 하네스의 자식 프로세스 `wait` 실패로 미기록(스크립트 결함, 판정 제외)
- 음성 대조(`lock_timeout=5000`의 Flyway 파손 가능성)
  - 조건: 이력 표 보유 DB, 타 세션의 `flyway_schema_history` `ACCESS EXCLUSIVE` 잠금 20초 보유(`pg_locks` 보유 1건 확인), 이후 앱 기동
  - 결과: 앱 5초 뒤 `canceling statement due to lock timeout`(SQLState 55P03), `flywayInitializer` 단계 기동 실패, 잠금 오류 문구 9줄(n=1, 결정적)
  - 의미: 검출기 증명, Flyway `lock_timeout`의 실제 기동 실패 생성
- 결정(유형 2): 운영 설정 `lock_timeout=5000` 유지
  - 이유: 이력 표 5초 초과 잠금 정상 경로 = 두 앱 동시 기동(위 표)이 아닌 수동 DDL뿐
  - 해당 경우 기동 실패 > 잘못된 상태 기동
  - 대안: Flyway 연결만 `lock_timeout` 0
  - 재검토: 운영 배포 55P03 기동 실패 1회 또는 마이그레이션 중 동시 기동 필요 배포 방식 발생 시
