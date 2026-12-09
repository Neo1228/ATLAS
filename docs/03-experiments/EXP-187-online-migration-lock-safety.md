# EXP-187: Flyway 마이그레이션의 온라인 안전성

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `480 ops/s`, VU `28 connections`, S/P `-`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: 사전 등록(측정 0건), 결과와 판정은 측정 뒤 아래 절에 추가, 예측 수정 금지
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

PostgreSQL 18 [ALTER TABLE](https://www.postgresql.org/docs/18/sql-altertable.html), [CREATE INDEX](https://www.postgresql.org/docs/18/sql-createindex.html), [Explicit Locking](https://www.postgresql.org/docs/18/explicit-locking.html) 기준으로 읽은 예측이며 측정 전에 고정함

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
- DB 크기 2,811 MB, 템플릿 DB로 보관해 런마다 같은 데이터로 되돌림
- V16 이후에 `payment_provider_adjustment` 100,000행 적재(표가 V16에서 생김)

### 부하

- 표 12개 × (읽기 1, 쓰기 1) = 클래스 24개, 클래스당 20 ops/s 열린 모델(예정 시작 시각 기준 지연, coordinated omission 없음), 합계 480 ops/s, 연결 24개 + 표본 수집 연결
- 읽기: 기본 키 점 조회. 쓰기: `UPDATE ... SET col = col`(관계 잠금은 `ROW EXCLUSIVE`로 INSERT와 같음) + 원장 한 클래스는 분개·항목 2개·배분을 한 트랜잭션에 INSERT(V7·V40 trigger를 실제로 지남)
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
- 예측 H6d3: 높은 번호부터 거꾸로(V40 → V39 → V11 → V10 → V7) 롤백하면 이력이 V38 이하가 되지 않음(V12~V38은 롤백 스크립트 0건), 따라서 기본 설정 재적용은 V7·V10·V11에서 불가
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
