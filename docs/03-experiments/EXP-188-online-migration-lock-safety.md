# EXP-188: Flyway 마이그레이션의 온라인 안전성

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `N/A(잠금 실험, 합성 480 ops/s 고정)`, VU `28 connections`, S/P `-`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: ✓ 완료(측정 2 run + 조건 12개, 미측정 3항목은 결과 절에 이유 기록). 예측 수정 0건
- 날짜: 2026-12-10
- 관련:
  - [#1233](https://github.com/Neo1228/ATLAS/issues/1233)
  - [EXP-109](EXP-109-resilience-reapproach.md), [EXP-111](EXP-111-ledger-integrity-durability.md), [EXP-178](EXP-178-hot-table-query-plans-at-scale.md)

## 문제

- 데이터가 쌓인 운영 DB에 Flyway 마이그레이션을 적용하면 쓰기 또는 읽기 트래픽을 막는가
  - 막는 원인 후보: `ACCESS EXCLUSIVE`, 긴 `SHARE` 잠금, 표 재작성, 검증 scan
- 저장소에는 이를 판정하는 기준도, 막는 CI 검사도 0건
- 실제 사고 2건
  - V39가 `CREATE INDEX`를 `CONCURRENTLY` 없이 Flyway 트랜잭션 안에서 실행(작은 표라 증상 0건)
  - 두 PR이 같은 Flyway 번호를 받아 CI 실패(과거 [ADR-0058](../02-decisions/adr/ADR-0058-distributed-fulfillment-stage-one-baseline.md)의 V62~V74 재번호도 같은 부류)
- 이 문서가 답하는 질문
  - V1~V40 중 어느 파일이 얼마나 오래 무엇을 막는가
  - 막는 시간은 문장 하나의 잠금 수준으로 설명되는가, 파일 전체(트랜잭션 하나)로 설명되는가
  - `lock_timeout`과 `NOT VALID` + `VALIDATE`가 어디까지 줄이는가
  - 롤백 스크립트는 채워진 DB에서 왕복(적용, 롤백, 재적용)이 되는가
  - 다음 위험 마이그레이션을 CI가 막는 범위

## 범위 밖

- Flyway 외 도구(Liquibase, sqitch, pgroll)로의 교체
- 운영 배포 파이프라인(blue/green, 롤링) 변경
- `atlas-inventory-location` 모듈 마이그레이션의 실측(정적 분류만 포함, 같은 기제)
- 복제 지연과 WAL 부피(별도 질문)

## 정적 감사: 파일 단위 사전 예측

PostgreSQL 18 [ALTER TABLE](https://www.postgresql.org/docs/18/sql-altertable.html), [CREATE INDEX](https://www.postgresql.org/docs/18/sql-createindex.html), [Explicit Locking](https://www.postgresql.org/docs/18/explicit-locking.html) 기준으로 읽은 예측이며 측정 전에 고정했다

### 판정 기호

| 기호 | 의미 | 근거 |
|---|---|---|
| M | 메타데이터만 바꾸거나 새 객체만 만듦. 잠금은 ms 단위 | `ADD COLUMN`(기본값 없음 또는 상수 기본값, PG 11 이상 fast default), `DROP NOT NULL`, `CREATE TABLE`, `CREATE TRIGGER`(`SHARE ROW EXCLUSIVE`, scan 0) |
| W | 쓰기를 막고 읽기는 허용. 지속 시간이 행 수에 비례 | 비동시 `CREATE INDEX`는 `SHARE` 잠금 |
| X | 읽기·쓰기 모두 차단. 지속 시간이 행 수에 비례 | `ACCESS EXCLUSIVE` 아래 scan(`ADD CONSTRAINT CHECK`, `SET NOT NULL`), 재작성(`GENERATED ... STORED`), 인덱스 빌드(`ADD UNIQUE`), 행 갱신(`UPDATE`) |

### 파일 전체로 합산한다는 규칙(핵심 가설)

- Flyway는 파일 하나를 트랜잭션 하나로 실행하고 `ACCESS EXCLUSIVE`는 커밋까지 유지
- 따라서 맨 앞의 `ADD COLUMN`(ms)이 뒤의 `CREATE INDEX`(수 초)를 `SHARE`가 아니라 `ACCESS EXCLUSIVE` 구간으로 바꿈
- 문장 하나씩 읽으면 W로 보이는 파일이 파일 전체로는 X
- 이 규칙으로 V4, V25, V26, V30, V33, V38은 W가 아니라 X로 분류

### 표 규모(시드 기준)와 파일별 예측

- 규모 H: 시드 100k행 이상 또는 성장하는 표, 규모 S: 설정·운영 보조 표
- 같은 표를 더 읽는 파일은 같은 표 규모 사용

| 버전 | 대상(시드 행 수) | 핵심 문장 | 예측 |
|---|---|---|---|
| V2 | 운영자 action 표 2개(S) | `ADD CONSTRAINT CHECK` 2개 | X(S) |
| V3 | `payment_attempt`(1M) | `ADD COLUMN` nullable | M |
| V4 | `admission_ticket`(1M) | `ADD COLUMN` → `UPDATE ... FROM purchase_order` → `CREATE INDEX` 2개 | X(H) |
| V5 | 신규 표, 운영자 action 표(S) | `CREATE TRIGGER`, 신규 표 FK(`user_account`에 `SHARE ROW EXCLUSIVE`) | M |
| V6 | `refresh_token_family` | `ADD COLUMN`, 함수 교체 | M |
| V7 | 원장 3개(1M, 2M, 1M) | `CREATE TRIGGER` 8개(scan 0) | M |
| V8 | 대기열 표 2개(S) | 부분 `CREATE INDEX` 2개 | W(S) |
| V9 | 신규 표, 감사 표 6개 | `CREATE TRIGGER` | M |
| V10 | `settlement_seller_allocation`(1M) | `ADD COLUMN` → trigger 비활성 → 전체 `UPDATE ... FROM journal` → `SET NOT NULL`(scan) → `CREATE INDEX` → `DROP INDEX` | X(H), 이 중 최악 후보 |
| V11 | 감사 표 8개 | `CREATE TRIGGER` | M |
| V12 | `payment_recovery_job`(200k) | `ADD COLUMN` 상수 기본값 + `ADD CONSTRAINT CHECK`(scan) | X(H) |
| V14 | `product`(100k) | `GENERATED ALWAYS AS (...) STORED` 2개(전체 재작성, 행마다 정규식 함수) + GIN | X(H) |
| V15 | `order_return`(50k) | `ADD COLUMN` + `ADD CONSTRAINT CHECK` 2개 | X(S) |
| V16 | 신규 표 | FK(`payment_attempt`에 `SHARE ROW EXCLUSIVE`) | M |
| V18 | `payment_provider_adjustment` | `DROP`/`ADD CONSTRAINT CHECK` 4개 + `UPDATE` + `CREATE INDEX` | X(S) |
| V19 | `settlement_journal`(1M), 조정 표 | `ADD COLUMN` + `DROP`/`ADD CONSTRAINT CHECK`(scan 1M) + 유일 인덱스 | X(H) |
| V20 | `order_item`(1M) | `CREATE INDEX` 단독 | W(H) |
| V21 | 지급 outbox(50k) | `ADD COLUMN` + `UPDATE` | X(S) |
| V22 | `payment_attempt`(1M) | `ADD COLUMN` 2개 + `ADD CONSTRAINT CHECK`(scan 1M) | X(H) |
| V23 | 신규 표 2개 | `CREATE TABLE` | M |
| V24 | `payment_provider_adjustment` | `DROP NOT NULL` 2개 | M |
| V25 | `admission_ticket`(1M), 정책 표 | `DROP NOT NULL` → 유일 부분 `CREATE UNIQUE INDEX`(빌드가 `ACCESS EXCLUSIVE` 안) | X(H) |
| V26 | `buyer_checkout`(700k) | `ADD COLUMN` 2개 → 부분 `CREATE INDEX` | X(H) |
| V27 | 워크플로 표, 신규 표 | `ADD COLUMN`, FK | M |
| V28 | `settlement_payout`(50k) | `DROP CONSTRAINT` → `ADD CONSTRAINT UNIQUE`(빌드) | X(S) |
| V29 | `user_account`(100k) | `ADD COLUMN` | M |
| V30 | `buyer_checkout`(700k) | `DROP INDEX`(`ACCESS EXCLUSIVE`) → `CREATE INDEX` | X(H) |
| V31 | 신규 표 | `CREATE TABLE` | M |
| V32 | 격리 표(S) | `ADD COLUMN` 2개 | M |
| V33 | `admission_ticket`(1M) | `ADD COLUMN` 상수 기본값 + `ADD CONSTRAINT CHECK`(scan) + `CREATE INDEX` 3개 | X(H) |
| V34 | `buyer_checkout`(700k) | `ADD COLUMN` | M |
| V35 | 신규 표 | `CREATE TABLE`, 인덱스 | M |
| V36 | 신규 표 3개 | `CREATE TABLE` | M |
| V37 | `seller_coupon`(S) | `ADD COLUMN` 4개 + `ADD CONSTRAINT CHECK` 3개 | X(S) |
| V38 | `order_refund_request_item`(150k) | `ADD COLUMN` → `CREATE INDEX` | X(H) |
| V39 | `payment_refund_operation`(100k), `order_refund_request`(100k) | 부분 `CREATE INDEX` 2개 | W(H) |
| V40 | `payment_refund_operation`(100k), `payment_provider_adjustment` | `CREATE CONSTRAINT TRIGGER` 3개 | M |

- 집계(위 표의 기호를 센 값): 37개 파일(V13, V17은 없음) 중 M 17, W 3(V8, V20, V39), X 17
- X 17개 중 규모 H는 11개(V4, V10, V12, V14, V19, V22, V25, V26, V30, V33, V38)
- 잠금 큐 위험은 위 기호와 별개: `ALTER TABLE`은 짧아도 같은 표의 긴 트랜잭션 뒤에서 대기하고, 후속 질의 전부가 그 뒤에 적체
- `atlas-inventory-location` 모듈: V2(`DROP`/`ADD CONSTRAINT CHECK`, `inventory_reservation`), V3(`ADD COLUMN` → 전체 `UPDATE` → `SET NOT NULL` → 기본 키 교체, 표 2개)는 X(H)이고 같은 기제. V4는 M

## 가설과 예측

### 판정 임계

- 차단 = 시드 위 고정률 부하에서 한 질의의 예정 시작 시각 기준 지연이 `max(200ms, 기준선 p99의 10배)` 이상
- 기준선 = 마이그레이션 직전 60초 정상 부하의 질의 클래스별 p99
- 지속 시간 = `flyway_schema_history.execution_time`(서버 쪽 `installed_on` 시각과 함께 창을 정함)

### H1: 정적 분류와 측정의 일치

- 예측 H1a: 차단 집합 B(위 임계)가 아래 10개를 모두 포함: V4, V10, V14, V19, V20, V22, V25, V26, V30, V33
- 예측 H1b: M 17개(V3, V5, V6, V7, V9, V11, V16, V23, V24, V27, V29, V31, V32, V34, V35, V36, V40)는 모두 차단 0건
- 예측 H1c: 대상 표가 200k행 이하인 X와 W(V2, V8, V12, V15, V18, V21, V28, V37, V38, V39)는 시드 규모에서 임계 미만(200k행 이하의 scan·빌드가 200ms를 넘기지 않음)
  - 경계 사례: V26, V30(700k행, 부분 인덱스 빌드 약 0.1~0.4초)은 임계 근처라 한쪽으로 단정하지 않고 B 포함 여부를 그대로 기록(포함 시 H1a 지지, 제외 시 두 파일만 H1a 부분 기각)
- 기각 조건: M 파일 하나라도 차단하면 H1b 기각(분류표 오류로 기록)

### H2: 파일 단위 합산(읽기까지 막는다)

- 예측 H2a: V33, V38, V26, V25, V4(앞에 `ALTER TABLE`이 있는 파일)에서 읽기 질의 클래스의 최대 지연이 쓰기 클래스의 80% 이상
- 예측 H2b: V20(단독 `CREATE INDEX`)에서는 읽기 클래스 최대 지연이 기준선 p99의 3배 이하이면서 쓰기 클래스는 임계 이상
- 예측 H2c: `pg_locks` 표본에서 V33의 `ACCESS EXCLUSIVE` 보유 시간이 파일 실행 시간의 90% 이상
- 기각 조건: V33에서 읽기 지연이 쓰기의 50% 미만이면 합산 규칙 기각

### H3: 시간 예측(자릿수)

| 파일 | 예상 실행 시간 |
|---|---|
| V10 | 5~60초 |
| V14 | 10~120초 |
| V4 | 3~40초 |
| V33 | 2~10초 |
| V19, V22 | 0.3~3초 |
| V25, V20 | 1~6초 |

- 판정: 관측이 범위 안이면 지지, 밖이면 방향(과소/과대)과 배율을 기록
- V10과 V14 중 하나라도 30초를 넘으면, 앱 URL을 상속한 연결(`statement_timeout=30000`)에서는 57014로 취소되고 이전 버전에 머무름(예측)

### H4: lock_timeout 가드와 잠금 큐

- 장면: 표 하나를 읽는 긴 트랜잭션(15초)이 있고, 그 뒤에 메타데이터만 바꾸는 `ADD COLUMN`(V3 모양)이 도착
- 예측 H4a: 가드 없음 — DDL은 15초 동안 기다리고 그 표의 모든 후속 질의가 줄을 서서 차단 시간이 긴 트랜잭션 남은 시간에 비례(DDL 자체는 50ms 미만)
- 예측 H4b: `lock_timeout=2s` — 차단이 2초 + 1초 이내로 끝나고 DDL은 55P03으로 실패, 이력 행 0건
- 예측 H4c: 앱 URL 옵션(`lock_timeout=5000`)은 `spring.flyway.url`을 쓰는 연결에 미상속([EXP-111](EXP-111-ledger-integrity-durability.md) H6), 별도 연결의 Flyway 기본값은 가드 0개

### H5: NOT VALID + VALIDATE 대 일반 제약

- 예측 H5a: V22의 `CHECK`를 `NOT VALID`로 추가하고 `VALIDATE CONSTRAINT`를 따로 실행하면 차단 최대가 100ms 미만, 원 V22(scan 중 `ACCESS EXCLUSIVE`)는 임계 이상
- 예측 H5b: `order_item.product_name`처럼 값이 이미 다 있는 열에서 `SET NOT NULL`은 scan 시간만큼 차단, 검증된 `CHECK (col IS NOT NULL)`이 먼저 있으면 scan을 건너뛰어 차단 50ms 미만
- 예측 H5c: PG 18의 `ADD CONSTRAINT ... NOT NULL ... NOT VALID`도 H5b와 같은 효과(PostgreSQL 18.6에서 직접 확인)
- 대가: `NOT VALID` + `VALIDATE`는 전체 소요 시간이 같거나 조금 길고 문장이 늘어남

### H6: 롤백 왕복

- 대상: `scripts/db/rollback`의 V7, V10, V11, V39, V40
- 예측 H6a: 5개 모두 채워진 DB에서 ON_ERROR_STOP 아래 성공, 롤백 후 재적용 뒤 `pg_dump --schema-only`(public 스키마) 차이 0줄
- 예측 H6b: V10 롤백(`CREATE INDEX` + `DROP COLUMN`)은 쓰기를 막고 V10 재적용은 최초 적용과 같은 시간대(0.7~1.5배)
- 예측 H6c: V39 롤백은 `DROP INDEX`의 `ACCESS EXCLUSIVE`를 짧게 잡고 차단 100ms 미만(인덱스 작음)
- 기각 조건: 한 스크립트라도 실패하거나 재적용 뒤 스키마 차이가 있으면 결함으로 기록하고 수정

### H7: CI lint

- 예측 H7a: 아래 규칙의 lint가 H1의 차단 집합 B 중 `CREATE INDEX`, `ADD CONSTRAINT`, `SET NOT NULL`, `ALTER COLUMN TYPE`, 재작성 열 추가를 쓰는 파일을 모두 지적(재현율 100%)
- 예측 H7b: M 17개에는 지적 0건
- 예측 H7c: 이미 병합된 V1~V40에서 지적하는 파일 수 ≥ 정적 X·W 20개(`CREATE TRIGGER`와 신규 표 안의 문장은 지적 제외)
- 규칙
  - `CREATE INDEX`를 `CONCURRENTLY` 없이 기존 표에 만들면 위반(같은 파일에서 만든 표는 제외)
  - `ADD CONSTRAINT CHECK`·`FOREIGN KEY`를 `NOT VALID` 없이 기존 표에 추가하면 위반
  - `ALTER COLUMN TYPE` 위반
  - `SET NOT NULL`을 같은 파일의 검증된 `CHECK (col IS NOT NULL)` 없이 쓰면 위반
  - 기존 표에 `GENERATED ... STORED` 또는 휘발성 기본값 열을 추가하면 위반
  - Flyway 번호: 파일 안 중복, 기준 브랜치 최댓값보다 작은 번호, 열린 PR의 같은 번호
- 허용 주석: `-- migration-lint: allow <규칙> -- <사유>` (사유 필수)
- 대안 비교(squawk, 직접 작성, 체크리스트만)는 같은 V1~V40에 돌려 지적 수와 재현율로 비교

### H8: CONCURRENTLY 대체

- 예측 H8a: V20 모양의 `CREATE INDEX CONCURRENTLY`는 부하 최대 지연이 기준선 p99의 3배 이하(차단 0건)
- 예측 H8b: 빌드 시간은 비동시 빌드의 1.5~4배
- 실패 경로: `CONCURRENTLY` 빌드가 중간에 실패하면 `INVALID` 인덱스가 남음, 재시도 파일은 `DROP INDEX IF EXISTS` 후 생성해야 함
- Flyway는 `CONCURRENTLY`를 트랜잭션 밖에서만 실행: `.sql.conf`의 `executeInTransaction=false`가 Flyway 11.20.3 OSS와 Spring Boot에서 동작하는지 확인

### H9: Flyway 번호 오류의 실패 양상

- 예측: 같은 번호 파일 2개와 이미 적용된 번호보다 작은 새 파일 모두 Flyway가 `validate` 단계에서 거부하고 DB 변경 0건
- 이 실패는 PR 단독 CI에는 안 보임(각 PR은 단독으로 통과) → 병합 뒤 또는 두 번째 PR rebase 때 발견
- lint가 PR 시점에 열린 PR 목록과 비교하면 병합 전에 발견

## 방법

### 시드

- Docker `postgres:18.6`(CPU 3, `shared_buffers=1GB`, `max_wal_size=8GB`), 저장소의 실제 Flyway V1 스키마 위에 SQL `generate_series` 결정적 적재, FK·trigger는 적재 세션에서만 `session_replication_role=replica`
- 행 수: `payment_attempt` 1,000,000, `order_item` 1,000,000, `settlement_journal` 1,000,000, `settlement_entry` 2,000,000, `settlement_seller_allocation` 1,000,000, `admission_ticket` 1,000,000, `buyer_checkout` 700,000, `purchase_order` 300,000, `product` 100,000, `payment_recovery_job` 200,000, `payment_refund_operation` 100,000, `order_refund_request` 100,000, `order_refund_request_item` 150,000, `settlement_payout` 50,000, `settlement_payout_dispatch_outbox` 50,000, `order_return` 50,000, `user_account` 100,000
- DB 크기 2,811 MB, 템플릿 DB로 보관해 런마다 같은 데이터로 rollback
- V16 이후에 `payment_provider_adjustment` 100,000행 적재(표가 V16에서 생김)

### 부하

- 표 12개 × (읽기 1, 쓰기 1) = 클래스 24개, 클래스당 20 ops/s 열린 모델(예정 시작 시각 기준 지연, coordinated omission 없음), 합계 480 ops/s, 연결 24개 + 표본 수집 연결
- 읽기: 기본 키 점 조회. 쓰기: `UPDATE ... SET col = col`(관계 잠금은 `ROW EXCLUSIVE`로 INSERT와 같음) + 원장 한 클래스는 분개, 항목 2개, 배분을 한 트랜잭션에 INSERT(V7, V40 trigger를 실제로 지남)
- 표본: 100ms마다 `pg_stat_activity`(wait_event_type=Lock)와 `pg_locks`(마이그레이션 세션의 잠금 모드와 대기 세션의 `pg_blocking_pids`)

### 적용

- `flyway/flyway:11`(11.20.3 OSS) 컨테이너로 `-target=N migrate`를 하나씩, 연결 `ApplicationName=flyway-migrate`
- 가드 대비: 같은 마이그레이션을 `options=-c lock_timeout=5000 -c statement_timeout=30000`(앱 URL 기본값)과 무가드로 각각 적용
- 데이터 상태: 마이그레이션마다 템플릿에서 복원하지 않고 V2→V40 순서로 연속 적용(운영과 같은 순서), 필요한 비교(NOT VALID 변형, H4, H8)는 템플릿에서 복원한 별도 DB

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | 마이그레이션 적용 중 고정률 읽기·쓰기 |
| rate | 480 ops/s(클래스 24개 × 20 ops/s) 열린 모델 |
| VU/thread | 24 부하 연결 + 표본 수집 1 + Flyway 1 + exporter 1 = 28 connections |
| duration | 마이그레이션 직전 60초 기준선 + 적용 + 직후 30초 |
| dataset | 위 시드(2,811 MB, 1M급 `payment_attempt`) |
| 공식 | 차단 지연 = 완료 시각 − 예정 시작 시각, 임계 `max(200ms, 기준선 p99 × 10)` |
| 한계 | 단일 노트북 Docker, PostgreSQL 단일 노드, 앱 계층 없음(SQL 수준), 복제와 vacuum 영향 제외 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 판정 규칙

- 예측은 측정 뒤 수정 금지, 불일치는 결과 절에 "예측 불일치"로 기록
- 시간(ms)은 호스트 맥락용, 판정은 차단 여부와 잠금 모드와 건수
- 호스트 load1, VM load1, `aiops-*` 컨테이너 수를 런마다 기록하고 기준(VM < 4, 호스트 < 12) 초과 런은 오염으로 표시

## 사전 등록 추가 (2026-12-10, 해당 측정 전 등록)

- 정적 분류 자체 점검: V5에는 기존 표(`settlement_payout_operator_action`)에 비동시 `CREATE UNIQUE INDEX`가 있어 위 표의 M 대신 W(S)가 정답
  - 표는 고치지 않고 결과 절에 예측 불일치로 기록(M 17개 → 16개, W 3개 → 4개)
  - lint 구현 중 문장 단위로 다시 읽다가 발견한 항목이며 측정 데이터는 보기 전
- 이 추가 가설의 측정 시작 시점: 본 절을 push한 뒤

### H5d: 같은 트랜잭션 안의 NOT VALID + VALIDATE

- 근거: `NOT VALID`의 `ALTER TABLE`이 쥔 `ACCESS EXCLUSIVE`는 커밋까지 유지되므로, 같은 Flyway 파일(트랜잭션 하나)의 `VALIDATE CONSTRAINT` scan은 그 잠금 안에서 실행
- 예측 H5d1: V22를 `NOT VALID` + 같은 파일의 `VALIDATE`로 바꾼 변형의 차단 최대가 원 V22의 80% 이상(이점 소멸)
- 예측 H5d2: `NOT VALID`와 `VALIDATE`를 파일 두 개로 나누면 차단 최대 100ms 미만(H5a)
- lint 규칙 `validate-same-tx`의 근거

### H6d: 롤백 뒤 재적용 순서

- 예측 H6d1: V7, V10, V11, V39 롤백 뒤 기본 설정 `migrate`(outOfOrder=false)는 더 높은 번호가 이미 적용돼 있어 `Detected resolved migration not applied`로 거부, V40(최고 번호)만 재적용 성공
- 예측 H6d2: `-outOfOrder=true`로는 5개 모두 재적용되고 스키마 덤프 차이 0줄
- 예측 H6d3: 높은 번호부터 거꾸로(V40 → V39 → V11 → V10 → V7) 롤백하면 이력이 V38 이하가 되지 않음(V12~V38은 롤백 스크립트 0건), 따라서 기본 설정 재적용은 V7, V10, V11에서 불가
- 롤백 스크립트 머리말의 "같은 이미지가 V7을 적용" 문장의 성립 조건을 확인하는 측정

### H4d: 가드를 거는 위치

- 예측 H4d1: Flyway 연결의 `initSql`(`SET lock_timeout='2s'`)과 파일 첫 줄 `SET LOCAL lock_timeout`은 H4b와 같은 결과(55P03, 차단 3초 이내)
- 예측 H4d2: 앱 URL을 상속한 연결의 `statement_timeout=30000`은 30초를 넘는 마이그레이션(H3)을 취소해 재시도로도 통과 불가
  - 취소는 안전(트랜잭션 DDL이라 이전 버전 유지), 단 마이그레이션 자체가 영구 실패

### H11: 트랜잭션 밖 실행

- 예측 H11a: `CREATE INDEX CONCURRENTLY`를 담은 일반 파일은 Flyway에서 `25001`(트랜잭션 블록 안)로 실패하고 이력 0건
- 예측 H11b: 같은 이름의 `.sql.conf`에 `executeInTransaction=false`를 두면 성공
- 예측 H11c: Spring Boot 내장 Flyway(같은 core)도 classpath `db/migration`의 `.sql.conf`를 인식, 통합 시험으로 확인

### H12: squawk 비교

- 예측: [squawk](https://squawkhq.com/)는 V1~V40의 `CREATE INDEX`와 `ADD CONSTRAINT` 부류를 직접 작성한 lint와 같은 파일에서 지적하고, Flyway 번호 규칙(중복, 순서, 열린 PR)은 지적 불가
- 비용 비교 항목: 설치와 버전 고정, CI 시간, 허용 주석 문법, 오탐 수, Flyway `.sql.conf` 인식 여부

## 사전 등록 추가 2 (2026-12-10, 1차 측정 중 관측 뒤 등록)

- 경위: 연속 적용 1차 run(A1)에서 V2~V9는 정상 적용, V10이 29번 시도 29번 모두 교착(40P01)으로 실패
  - 이 관측은 사전 등록에 없었으므로 **사후 가설**로 표기. V2~V9 측정값은 예측과 독립
  - 교착 상세: 마이그레이션이 `settlement_seller_allocation`에 `ACCESS EXCLUSIVE`를 쥔 채 25초 가까이 `UPDATE`를 돌린 뒤, 마지막 문장에서 `settlement_entry`의 `ACCESS EXCLUSIVE`를 요청
  - 부하의 원장 트랜잭션(분개 → 항목 → 배분 순서로 INSERT)은 항목에 `ROW EXCLUSIVE`를 쥔 채 배분 INSERT에서 마이그레이션을 기다림
  - 1차 run의 V11 이후 값은 V10 실패 재시도의 반복이라 폐기(하네스 결함), 2차 run(A2)에서 V10 실패 시 부하를 멈추고 단독 적용해 V11 이후를 측정
- 가설 H13(교착): 한 마이그레이션 파일이 기존 표 둘 이상을 `ACCESS EXCLUSIVE`로 건드리고 그 표들을 앱이 한 트랜잭션에서 건드리면, 표를 잠그는 순서가 앱과 다를 때 교착이 결정적
  - 예측 H13a: 2차 run의 V10(부하 아래)도 교착으로 실패하고 DDL 쪽이 희생자(`deadlock_timeout` 1초 뒤 40P01, 이력 0건)
  - 예측 H13b: V10의 `settlement_entry` 문장을 맨 앞으로 옮긴 변형(앱의 잠금 순서와 같게)은 교착 없이 성공, 단 원장 쓰기는 파일 실행 시간만큼 차단
  - 예측 H13c: 교착 후 DB 상태는 V9 그대로(트랜잭션 DDL이라 부분 적용 0건)이며 재시도해도 같은 결과(결정적)
  - 기각 조건: V10 변형이 교착하면 순서 가설 기각
- 가설 H14: lint 규칙 `multi-table-lock`(한 파일이 기존 표 2개 이상의 `ALTER TABLE`)이 V1~V40에서 지적하는 파일은 V2, V10, V19, V25, V33 등이며, V10 외에는 부하 아래 교착 시험 0건이므로 "교착 가능성"이지 "교착 확정"이 아님(경고 수준 규칙으로 구현)

## 결과

### 측정 환경과 게이트

- 단일 노트북(arm64), colima VM 안 Docker `postgres:18.6`(CPU 3, `shared_buffers=1GB`), 시드 2,811 MB
- 부하: 클래스 24개 × 20 ops/s = 480 ops/s, 부하 연결 24 + 표본 1 + Flyway 1 + exporter 1 = 28 connections
- `aiops-*` 컨테이너: 전 런 0개(정지 상태 유지). 다른 실험 스택(`scale-obs-*`, `atlas-scale-pg`)은 일부 상주
- 런별 게이트(시작 시각의 load averages)

| 런 | 시각(UTC) | 호스트 load1 | VM load1 | 게이트(VM<4, 호스트<12) |
|---|---|---|---|---|
| run1(A1, 재시도 폐기) | 19:44 | 6.13 | 2.84 | 통과, 측정 중 상승 |
| run2(A2, 본 측정) | 20:18 | 8.47 | 10.80 | VM 초과, 종료 시 1.60 |
| passB(statement_timeout) | 20:28 | 2.66 | 1.47 | 통과 |
| H4/H5/H8(h45) | 21:12 | 2.90 | 0.37 | 통과 |
| V2~V9(A3) | 21:39 | 2.39 | 0.06 | 통과 |
| V10 재정렬(v10var) | 21:45 | 1.90 | 0.07 | 통과 |

- 위반 기록: A2 시작 VM load1 10.80으로 기준 초과. A2 값은 오염 표시하고, A3, h45, v10var와 교차 확인한 항목만 판정에 사용
- n: 파일별 A1 1회 + A2 1회, V2~V9는 A3에서 1회 추가(V4는 2회), V10은 부하 2회 + 무부하 1회 + 재정렬 1회, H4/H5/H8/H6 팔별 1회
- 판정 임계: 클래스별 `max(200ms, 10 × 기준선 p99)`. 기준선 p99 최대 9.9ms(A2), 11.2ms(A3), 중앙값 4.2~5.2ms
- 기준선 창: 마이그레이션 시작 25초 전부터 첫 마이그레이션 1초 전

### 측정 결함과 처리

- run1(A1)에서 V10이 교착으로 실패한 뒤 V11~V40 target이 전부 V10을 다시 실행해 29회 연속 40P01. V11 이후 값은 폐기하고 A2에서 V10 실패 시 부하를 멈춘 뒤 V10을 단독 적용하고 V11 이후를 측정
- A2 V10 구간의 지연 최대 14.4s는 교착으로 쌓인 대기이고 V10 자신의 잠금 보유와 구분되지 않음 → V10은 "실패"로만 기록
- V10 무부하 적용(11.8s) 동안 부하를 멈췄으므로 그 구간 지연은 해석에서 제외
- 롤백 스키마 덤프 비교에서 재적용에 성공한 V40도 4줄 차이가 남음 → `pg_dump` 비교 잡음. "차이 0줄" 조건은 V10 외 판정에서 제외
- V4가 A1 10.5s, A3 5.1s로 2배 차이. 같은 시드·같은 문장이며 페이지 캐시와 부하 위치 차이로 기록(판정은 차단 여부와 잠금 모드)
- V40 팔에서 부하 쪽 `IntegrityConstraintViolation` 1건. V40은 `CREATE CONSTRAINT TRIGGER`만 추가하고 측정 중 부하 트랜잭션과 제약 검사가 겹친 것으로, 차단 판정과 무관

### 파일별 측정

- A2 run(V2~V9는 A3 run). exec는 `flyway_schema_history.execution_time`, 최대값은 완료 시각 기준 창 안의 지연
- AE는 마이그레이션 세션이 쥔 `ACCESS EXCLUSIVE` 최장 연속 표본(100ms 간격, 표본 오차 ±100ms)

| 버전 | 예측 | exec ms | 최대 읽기 ms | 최대 쓰기 ms | 임계 초과 op | AE 보유(표) |
|---|---|---|---|---|---|---|
| V2 | X(S) | 12 | 5 | 24 | 0 | - |
| V3 | M | 7 | 3 | 8 | 0 | - |
| V4 | X(H) | 5,161(A3) / 10,537(A1) | 5,118 / 10,527 | 5,124 / 10,579 | 201 / 424 | admission_ticket 5,219 / 10,545 |
| V5 | M→W(사전 등록) | 20 | 3 | 7 | 0 | - |
| V6 | M | 8 | 4 | 7 | 0 | refresh_token_family 100 |
| V7 | M | 15 / 28 | 6 / 77 | 8 / 224 | 0 / 11 | - |
| V8 | W(S) | 110 / 226 | 9 / 14 | 95 / 205 | 0 / 1 | - |
| V9 | M | 18 | 7 | 19 | 0 | - |
| V10 | X(H) | 교착 실패(40P01) | 14,444 | 14,438 | 801 | settlement_seller_allocation 14,383 |
| V10 무부하 | - | 11,779 / 12,225 | 0 | 0 | 0 | - |
| V10 재정렬 | - | 12,290 | 12,290 | 12,331 | 832 | entry·allocation 각 12,268 |
| V11 | M | 15 / 22 | 7 / 12 | 48 / 36 | 0 | - |
| V12 | X(H) | 84 / 74 | 55 / 54 | 52 / 76 | 0 | payment_recovery_job 100 |
| V14 | X(H) | 46,175 | 46,192 | 46,286 | 1,863 | product 46,169 |
| V15 | X(S) | 23 | 9 | 8 | 0 | order_return 100 |
| V16 | M | 11 | 4 | 6 | 0 | - |
| V18 | X(S) | 248 | 243 | 207 | 2 | payment_provider_adjustment 201 |
| V19 | X(H) | 596 | 590 | 555 | 29 | adjustment 604, settlement_journal 503 |
| V20 | W(H) | 1,432 | 39 | 1,431 | 26 | - |
| V21 | X(S) | 762 | 733 | 763 | 23 | outbox 703 |
| V22 | X(H) | 431 | 405 | 413 | 14 | payment_attempt 401 |
| V23 | M | 10 | 8 | 12 | 0 | - |
| V24 | M | 6 | 5 | 9 | 0 | - |
| V25 | X(H) | 681 | 643 | 682 | 21 | admission_ticket·policy 각 703 |
| V26 | X(H) | 179 | 174 | 169 | 0 | buyer_checkout 200 |
| V27 | M | 19 | 8 | 26 | 0 | - |
| V28 | X(S) | 62 | 32 | 50 | 0 | settlement_payout 100 |
| V29 | M | 5 | 38 | 38 | 0 | - |
| V30 | X(H) | 78 | 55 | 67 | 0 | buyer_checkout 100 |
| V31 | M | 8 | 7 | 13 | 0 | - |
| V32 | M | 4 | 5 | 11 | 0 | - |
| V33 | X(H) | 688 | 675 | 664 | 20 | admission_ticket·counter 각 701 |
| V34 | M | 5 | 5 | 10 | 0 | - |
| V35 | M | 8 | 8 | 11 | 0 | - |
| V36 | M | 18 | 43 | 84 | 0 | - |
| V37 | X(S) | 9 | 12 | 19 | 0 | - |
| V38 | X(H) | 64 | 24 | 62 | 0 | order_refund_request_item 100 |
| V39 | W(H) | 65 | 8 | 53 | 0 | - |
| V40 | M | 12 | 5 | 12 | 0 | - |

- V10, V11, V12, V14, V15의 A1 창 값은 폐기(측정 결함 절). 표의 V11 이후는 A2, V2~V9는 A3

### 가드와 대안 조건

| 조건 | 조건 | 결과 |
|---|---|---|
| H4-A0 | 긴 읽기 15s, DDL 0건 | 최대 읽기 23ms, 최대 쓰기 27ms |
| H4-A1 | 같은 읽기 + 무가드 `ADD COLUMN` | DDL 대기 13.18s, 최대 읽기 12,942ms, 쓰기 12,944ms, 임계 초과 781 op |
| H4-A2 | 세션 `lock_timeout=2s` | 1.96s에 55P03, 최대 읽기 1,996ms, 쓰기 2,018ms, 112 op |
| H4-A3 | 파일 첫 줄 `SET LOCAL lock_timeout` | 1.98s에 55P03, 최대 1,980/1,984ms |
| H4-A5 | Flyway `initSql` | Flyway rc=1, 1.95s에 55P03, 최대 1,953/1,983ms |
| H4-A6 | 읽기 없는 `ADD COLUMN` | 0.15s, 5/7ms |
| H5-P | V22 원본 `ADD CONSTRAINT CHECK` | 281ms, 최대 281/260ms, 5 op |
| H5-S | `NOT VALID` + 같은 파일 `VALIDATE` | 151ms, 151/180ms, 0 op, AE 100ms |
| H5-T | `NOT VALID` + 다음 트랜잭션 `VALIDATE` | 14ms + 별도 15ms, 0 op |
| H5-N1 | `SET NOT NULL` 단독 | 296ms, 5 op, AE 401ms |
| H5-N2 | 검증된 `CHECK (col IS NOT NULL)` 뒤 `SET NOT NULL` | 8ms, 0 op |
| H5-N3 | PG18 `ADD CONSTRAINT ... NOT NULL ... NOT VALID` | 7ms, 0 op |
| H8-I1 | `CREATE INDEX`(order_item 1M) | 빌드 1,160ms, 최대 쓰기 950ms, 16 op |
| H8-I2 | `CREATE INDEX CONCURRENTLY` | 빌드 1,240ms, 최대 읽기 10ms, 쓰기 21ms, 0 op |
| H6-V39 롤백 | `DROP INDEX` 2개 | 190ms, 최대 5/9ms |
| H6-V10 롤백 | `CREATE INDEX` + `DROP COLUMN` | 1,280ms, 최대 995/1,005ms, 39 op, 교착 1건 |
| H6-V7/V11/V40 롤백 | trigger 삭제 등 | 190~220ms, 최대 읽기 21ms 이하 |

### 판정

- 지지 = 방향, 크기, 기전 일치 / 기각 = 예측과 반대 또는 기전 불일치 / 부분 = 일부 조건만 충족

| 가설 | 판정 | 근거 숫자 |
|---|---|---|
| H1a 차단 집합 10개 포함 | 부분 지지(8/10) | V4, V10, V14, V19, V20, V22, V25, V33 포함. V26(0 op)·V30(0 op) 제외 |
| H1b M 16개 차단 0 | 기각 | V7이 run1에서 224ms 11 op(trigger 생성 `SHARE ROW EXCLUSIVE`가 쓰기와 충돌). A3는 0 op |
| H1c 20만행 이하 X, W 임계 미만 | 기각 | V21 733ms 23 op, V18 243ms 2 op. V2, V8, V12, V15, V28, V37, V38, V39는 0 op |
| H2a 파일 앞 ALTER면 읽기도 막힘 | 부분 지지(4/5) | V4 99.9%, V25 94%, V26 103%, V33 102%. V38 39%(24/62ms) |
| H2b 단독 인덱스는 읽기 3배 이하 | 기각(절대값 작음) | V20 읽기 39ms는 기준선 p99 5ms의 약 7.5배. 쓰기 1,431ms |
| H2c V33 AE가 실행 시간의 90% 이상 | 지지 | AE 701ms / exec 688ms |
| H3 실행 시간 자릿수 | 부분 지지(6/8) | V10 11.8~12.3s(5~60), V14 46.2s(10~120), V4 5.2~10.5s(3~40), V19 0.60s, V22 0.43s, V20 1.43s. V33 0.69s(예측 2~10), V25 0.68s(1~6)는 과대 예측 |
| H3 파생: 30s 초과는 57014 | 지지 | passB V14가 31.9s에 취소(57014), 이력 0, rc=1 |
| H4a 무가드 DDL이 긴 읽기 뒤 대기 | 지지 | DDL 13.18s 대기, 뒤 질의 781 op 차단 |
| H4b lock_timeout=2s | 지지 | 1.96s에 55P03, 차단 112 op, 이력 0 |
| H4c 앱 URL 옵션 미상속 | 미측정 | 이 실험에서 분리 측정 0건. EXP-111 H6 결과를 전제로만 사용 |
| H4d1 initSql·SET LOCAL 위치 | 지지 | 둘 다 1.95~1.98s에 55P03 |
| H4d2 statement_timeout 30s가 긴 마이그레이션 취소 | 지지 | V14 46.2s가 31.9s에 취소, 재시도로 통과 불가 |
| H5a NOT VALID + 별도 VALIDATE | 지지 | 281ms/5 op → 14ms/0 op |
| H5b 검증된 CHECK 뒤 SET NOT NULL | 지지 | 296ms/5 op → 8ms/0 op |
| H5c PG18 NOT NULL NOT VALID | 지지 | 7ms/0 op |
| H5d1 같은 트랜잭션 NOT VALID + VALIDATE는 이점 소멸 | 기각 | 151ms는 원본 281ms의 54%(예측 80% 이상). 차단 op는 5→0 |
| H5d2 두 파일로 나눈 NOT VALID/VALIDATE | 지지 | 14ms, 0 op |
| H6a 5개 롤백 성공 + 재적용 스키마 차이 0 | 기각 | 롤백 5/5 rc=0. 재적용은 V40만 기본 설정 성공, V10은 교착 실패. 재적용 성공한 V40도 덤프 4줄 차이(잡음) |
| H6b V10 롤백·재적용 시간대 | 부분 지지 | 롤백 995/1,005ms 차단, 재적용 12.3s(최초 11.8s의 1.04배), 부하 아래 재적용은 교착 |
| H6c V39 롤백 100ms 미만 | 지지 | 최대 5ms/9ms |
| H6d1 기본 설정 재적용은 V40만 성공 | 지지 | V40 rc=0, V39, V11, V10, V7 rc=1(`not applied`) |
| H6d2 outOfOrder는 5개 모두 | 부분 지지(4/5) | V40(대상 아님), V39, V11, V7 rc=0, V10 rc=1 교착 |
| H6d3 역순 롤백 뒤 기본 재적용 불가 | 지지 | 이력은 V38 이하 유지 |
| H7a lint가 차단 집합 10개를 모두 지적 | 지지 | audit 지적에 V4, V10, V14, V19, V20, V22, V25, V26, V30, V33 포함 |
| H7b M 16개 지적 0 | 지지 | audit에서 M 파일 지적 0건 |
| H7c 지적 파일 20개 이상 | 지지 | atlas-application 21파일 61건, inventory 2파일 포함 23파일 |
| H8a CONCURRENTLY는 차단 0 | 지지 | 읽기 10ms, 쓰기 21ms, 0 op |
| H8b 빌드 1.5~4배 | 기각 | 1.24s / 1.16s = 1.07배 |
| H8 실패 경로(INVALID 인덱스 잔존) | 미측정 | 이 실험에서 중단 유도 0건 |
| H9 Flyway 번호 오류 거부 | 부분 지지 | lint 단위 테스트로 규칙 고정(38건 통과), Flyway 자체 거부는 이 실험에서 재현 0건 |
| H11a CONCURRENTLY 일반 파일은 25001로 실패 | 기각 | Flyway 11.20.3은 일반 파일도 트랜잭션 밖에서 실행(25001 없음). 대신 기본 트랜잭션 advisory lock에서 30s 넘게 정지(A1/B1) |
| H11b `.sql.conf` executeInTransaction=false 필요 | 기각 | A2/B2(transactional-lock=false) 모두 2s에 성공, conf 유무 차이 0 |
| H11c Spring Boot 내장 Flyway도 동작 | 지지 | `FlywayConcurrentMigrationIntegrationTest` 통과(아래 코드 변경) |
| H12 squawk가 같은 파일 지적 | 부분 지지 | 핵심 규칙(인덱스, 제약, NOT NULL) 집합은 27파일로 직접 lint 21파일을 포함하되 V21 bulk DML 누락. 기본 실행은 33파일 1,260건으로 오탐 다수 |
| H12 Flyway 번호 규칙 불가 | 지지 | squawk는 파일 번호와 열린 PR 미지원 |
| H13a V10 부하 아래 교착 | 지지 | run2 40P01, run1 재시도 29회 모두 40P01 |
| H13b entry 먼저 재정렬은 교착 0 | 지지 | rc=0, 12,290ms, 원장 쓰기 12.3s 차단 |
| H13c 교착 뒤 V9 유지·재시도 결정적 | 지지 | 이력 0건, `current version 9`, 재시도 동일 결과 |
| H14 multi-table-lock 지적 집합 | 지지 | V2, V10, V19, V25, V33 + inventory V3. 부하 교착 시험은 V10만 |

### squawk 비교(H12)

- 측정: `npx squawk-cli@1.0.0 atlas-application/.../migration/*.sql` 1회, 같은 호스트
- 기본 실행: 33파일 1,260건. 스타일 규칙(`prefer-robust-stmts` 450, `prefer-text-field` 222)이 대부분
- 이 실험의 규칙에 대응하는 핵심 규칙(`require-concurrent-index-creation`, `constraint-missing-not-valid`, `adding-foreign-key-constraint`, `disallowed-unique-constraint`, `adding-not-nullable-field`, `adding-field-with-default`, `require-concurrent-index-deletion`, `ban-drop-not-null`): 27파일
- 직접 lint: 21파일 61건. 차집합은 V21(bulk DML) 하나이고, squawk 쪽 추가 12파일은 V1, V6, V9, V16, V23, V24, V27, V31, V32, V34, V35, V36(대부분 스타일 인접 규칙)
- 실행 시간: squawk 1.0s(npx 기동 포함), 직접 lint 0.28s. 둘 다 Flyway `.sql.conf` 미해석, SQL만 해석
- 결론: 직접 lint 유지. squawk의 누락(V21 bulk DML)과 Flyway 번호 미지원이 이 저장소의 두 사고 유형(긴 `UPDATE`, 번호 충돌) 미포함

### V10 교착과 전진 수정

- 관측: V10은 `settlement_seller_allocation`의 `ACCESS EXCLUSIVE`를 쥔 채 `UPDATE`를 12초 가까이 실행한 뒤 마지막 문장에서 `settlement_entry` 잠금
- 앱 원장 트랜잭션은 `settlement_entry` → `settlement_item` → `settlement_seller_allocation` 순서의 `ROW EXCLUSIVE` 보유. 두 순서가 반대라 교착이 결정적
- 재정렬 측정: `settlement_entry` 문장을 맨 앞으로 옮긴 V10 변형은 교착 0건, 12,290ms, 원장 쓰기 12.3s 차단. 순서 변경으로 교착 0건, 차단 시간 동일
- 이미 적용된 V10은 수정 금지(운영 `flyway_schema_history` 이력과 체크섬). 대신
  - lint `multi-table-lock`이 같은 모양(V2, V10, V19, V25, V33, inventory V3)을 PR 단계에서 경고
  - 새 마이그레이션은 표를 잠그는 순서를 앱 트랜잭션 순서(entry → item → allocation)와 일치
  - V10이 다시 실행되는 상황(신규 환경, 백업 복원)은 부하 정지 창에서 실행. 무부하 11.8초, 부하 아래 2 run 모두 실패
  - 롤백 뒤 재적용도 동일. 롤백 1.0s 차단, 부하 아래 재적용 교착
- 후속 수정(코드 아님): V10 재작성 마이그레이션 0건. 재작성은 새 환경에서만 유효, 기존 환경 효과 0건

### 증거(Grafana)

- 실행 조건: PostgreSQL 18.6 컨테이너 `omig-pg`, 읽기·쓰기 혼합 워크로드 상시 실행, V14는 `product`에 `ACCESS EXCLUSIVE` 45초 점유, H4-A1은 무가드 `ADD COLUMN`
- 대시보드 `omig`(online migration), 포트 13190, 패널 1600×720, 창은 데이터 표본의 첫~마지막 시각에 맞춤(빈 구간 0)
- V14 창(05:22:00–05:22:45 KST): 패널 1 `Lock 대기 세션 수 (표 잠금을 기다리는 질의, 5s 표본)`
  - 창 전체가 대기 2로 평평한 계단: `product`의 `ACCESS EXCLUSIVE` 45초 동안 2개 질의가 표 잠금을 기다린 값
  - 같은 구간 V14 exec 46,175ms와 일치, 원 지표 `mig_lock_waiting_sessions`
  - 캡처: `evidence/pr-1242/exp188-v14-locks-v2.png`, sha256 `cf0ec2249fa21cf6fda5ab06a789d26156ec3a386aee383c111bcf8e73cb83e0`
- H4-A1 창(06:14:41–06:15:00 KST): 패널 2 `워크로드 최장 대기 (ms, 30s 최대)`
  - 06:15:00에 12.7s 세로 spike(진행 중 최장 대기), 보조 선 `완료 질의 최대 지연`은 20ms 이하 유지
  - 차단이 대기 중인 요청에만 쌓이고 완료 요청 지연은 정상이라는 뜻, 측정된 DDL 대기 13.18s와 일치
  - 원 지표 `mig_wl_inflight_max_age_ms` 최대 10,050ms
  - 캡처: `evidence/pr-1242/h4-a1-v3.png`, sha256 `7cac96c15e6b94856223383ab257b4eeb378d8df28b44ee5a2fd567f8a70121d`
- 패널 2의 첫 선은 표본이 15초 간격이라 순간값 패널에서 10초 대기가 사라져 `max_over_time(...[30s])`로 교체(원 지표 값 동일), 두 번째 선은 원 지표 그대로
- exporter 계열 `omig_blocked_*` 지표는 V14 구간에 표본 공백(50s)과 값 0을 기록해 증거에서 제외

### 한계

- 단일 노트북, 단일 PostgreSQL 노드, 앱 계층 미포함(SQL 수준 부하). 복제 지연, vacuum, WAL 부피 제외
- 페이지 캐시: 시드가 VM 메모리에 warm인 상태. 콜드 캐시 측정 0건
- 파일별 n=1(A2), V4는 2회에서 2배 차이. 시간 값은 자릿수 판정에만 사용
- A2 시작 VM load1 10.80으로 게이트 초과. A2 단독 의존 항목(V14 46.2s, V20 1.43s, V33 등)은 A3·h45와 값이 일치하는 범위에서만 인용
- 부하 질의는 PK 점 조회와 `UPDATE ... SET col = col`(실제 앱 질의와 차이). 차단 여부·잠금 모드 판정 영향 적음, 지연 절대값에는 영향
- `statement_timeout=30000`, `lock_timeout=5000`, `idle_in_transaction_session_timeout=60000`은 앱 URL 기본값
- Flyway 11.20.3 OSS, PostgreSQL 18.6에 한정. Flyway 13 계열의 advisory lock 기본값은 확인 0건
