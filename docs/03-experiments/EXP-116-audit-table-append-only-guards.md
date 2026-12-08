# EXP-116: 추가 전용 감사 테이블 운영 변경 사용처와 DB 가드

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `pgbench c=1/8`, S/P `P2/S1`

- 상태: ✓ 완료(PostgreSQL 18.6, 단일 호스트, 비용은 칸마다 깨끗한 쌍 5~6개)
  - 가설·반증 조건: 첫 시간 측정 전 커밋(이 브랜치의 첫 커밋)
  - 깨끗한 run 조건 수정, 두 번째 시도 규칙: 각각 그 측정 전 커밋
- 날짜: 2026-11-27
- 관련: [#720](https://github.com/Neo1228/ATLAS/issues/720)
  - [EXP-113](EXP-113-account-notification-delivery-and-audit-stream.md)(#718, 전수 조사에서 발견)
  - [EXP-111](EXP-111-ledger-integrity-durability.md)(V7 가드와 비용 임계)
  - [ADR-0100](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md), [ADR-0105](../02-decisions/adr/ADR-0105-audit-table-append-only-guards.md)
  - D-184, INV-006

## 문제 한 문장

- 대상: 요구사항·ADR이 추가 전용(append-only)이라 쓰는 감사, 이벤트 테이블 일부
- 결함: DB가 UPDATE, DELETE, TRUNCATE 미차단
- 결과: 결함·수동 SQL의 감사 행 변경 시 탐지 불가

## 측정 전 조사: 테이블별 운영 변경 사용처

시간 측정 아님, 기준 `origin/main` 57e6ccd7

- 대상: 문서가 추가 전용, 불변, 감사 행이라 쓰는 테이블 전부
  - 문서: 요구사항, ADR, 결정 로그, 운영 가이드
- 선별: `docs/`에서 `append-only|추가 전용|immutable|감사 행` 검색, 테이블 대응
- `atlas-inventory-location`(독립 실행 모듈) 마이그레이션 4개: 그런 서술·트리거 0
- 사용처 집계 범위: 운영 코드(`atlas-*/src/main/**`, 마이그레이션 제외)
- JPA 엔터티: 0개(`@Entity|@Table(` 0건) → SQL 문자열이 유일한 쓰기 경로
- 여러 줄 문자열 포함: 파일 전체 정규식 `\b(UPDATE|DELETE\s+FROM|TRUNCATE(\s+TABLE)?)\s+(ONLY\s+)?<테이블>\b`
- 교차 확인: 한 줄 검색 `git grep -hPi '<같은 정규식>' -- 'atlas-*/src/main/**' ':!**/db/migration/**' | wc -l`
  - 16개 테이블 모두 같은 수
- upsert(`INSERT ... ON CONFLICT ... DO UPDATE`): 운영 코드 13줄, 모두 대상 밖 테이블(`order_inventory_event_cursor`, `seller_payout_profile` 등)
- CASCADE 외래 키: 대상 테이블을 부모로 두는 `ON DELETE|UPDATE CASCADE|SET NULL` 0개
  - 마이그레이션의 21개 모두 다른 테이블
- 잠금 질의: 대상 테이블 `FOR UPDATE|SHARE` 0
  - 대상 테이블을 읽는 파일의 잠금 4건: `inventory_pool`, `paypal_webhook_retry`, `payment_recovery_job` 두 건에 적용

| 테이블 | 추가 전용 문서 | V10까지의 가드: 행 UPDATE, DELETE / TRUNCATE | 운영 UPDATE | 운영 DELETE | 운영 TRUNCATE | 시험 정리 DELETE | 처리 |
|---|---|---|---|---|---|---|---|
| `settlement_journal`, `settlement_entry`, `settlement_seller_allocation` | ADR-0011, ADR-0100 | V7 / V7 | 0 | 0 | 0 | `LedgerTestReset` 경유 | ✓ 그대로 |
| `domain_audit_event` | ADR-0102 | V9 / V9 | 0 | 0 | 0 | 0 | ✓ 런타임 역할 회수 목록에 추가(누락) |
| `paypal_balance_report_run`, `_row`, `_disposition` | ADR-0033 | V1 / V1 | 0 | 0 | 0 | 0 | ✓ 런타임 역할 회수 목록에 추가 |
| `paypal_webhook_retry_attempt_history` | D-116(append-only 이력), ADR-0032 | V1(`CLAIMED`에서 종결로 1회 허용) / V1 | 4 | 0 | 0 | 0 | ✓ 가드 유지, 문서 수정 |
| `inventory_transfer` | ADR-0017 | V1 / 부재 | 0 | 0 | 0 | 0 | ✓ V11 TRUNCATE 가드 |
| `paypal_webhook_retry_operator_audit` | ADR-0032(#279 감사 기반 재큐), ADR-0102 | V1 / 부재 | 0 | 0 | 0 | 0 | ✓ V11 TRUNCATE 가드 |
| `inventory_capacity_adjustment` | ADR-0014, INV-006 | 부재 / 부재 | 0 | 0 | 0 | 0 | ✓ V11 가드 |
| `seller_payout_profile_action` | ADR-0078, ADR-0092 | 부재(V5 INSERT 분리 트리거만) / 부재 | 0 | 0 | 0 | 0 | ✓ V11 가드 |
| `settlement_payout_operator_action` | ADR-0078, ADR-0092 | 부재(V5 INSERT 분리 트리거만) / 부재 | 0 | 0 | 0 | 2 | ✓ V11 가드 |
| `account_suspension_action` | ADR-0102(감사 원본) | 부재 / 부재 | 0 | 0 | 0 | 0 | ✓ V11 가드 |
| `payment_recovery_operator_action` | ADR-0102(감사 원본) | 부재 / 부재 | 0 | 0 | 0 | 4 | ✓ V11 가드 |
| `order_inventory_event` | ADR-0067(append-only 이벤트 로그) | 부재 / 부재 | 0 | 0 | 0 | 0 | ✓ V11 가드 |

- 운영 UPDATE 4건: 모두 `PayPalWebhookRetryRepository`의 시도 이력 종결(`outcome`, `finished_at` 기록)
  - V1 트리거 허용: 유일한 전이
  - 결론: 이 테이블은 "추가 전용"이 아니라 "한 번 종결되는 이력" → 문서 수정
  - 결정 로그 D-116: 소급 수정 부재, D-184와 ADR-0032에 정정
- 시험 정리 DELETE 6건(위 두 테이블): 가드 존재 시 행이 있으면 실패
  - 이동: 원장과 같은 시험 전용 경로(`session_replication_role = replica`)
  - 개명: `LedgerTestReset` → `AppendOnlyTestReset`

## 대안

| 안 | 내용 | 판단 |
|---|---|---|
| A0 현재 | 문서만 추가 전용 | 결함, 수동 SQL 변경 미탐지(문제 그대로) |
| A1 V7과 같은 트리거 | 행 `BEFORE UPDATE OR DELETE` + 문장 `BEFORE TRUNCATE` | 사용처 0건 테이블 채택 후보, 비용은 H4·H5 판정 |
| A2 런타임 역할 권한 회수만 | `scripts/db/runtime-role.sql`의 `REVOKE UPDATE, DELETE` 목록 | 옵트인(역할 분리 배포 한정), 소유 계정·수동 SQL 미차단, A1과 병행 |
| A3 문서 표현만 수정 | 가드 없이 "추가 전용" 삭제 | 사용처 있는 테이블 한정 |

- A1 세부: 슈퍼유저, 소유 계정도 거절
  - 우회: `DISABLE TRIGGER`, `session_replication_role`
- A2 근거: ADR-0100과 같은 짝

## 측정 방법 (H4·H5)

- 환경: Colima VM 위 `postgres:18.6` 컨테이너 1개(라벨 `atlasexp=audit720`), 같은 컨테이너 안의 `pgbench`
- DB: V1~V11 SQL 순차 적용
- 칸: 표 2개(`order_inventory_event`, `inventory_capacity_adjustment`) × 동시성 c = 1, 8 × 암 2개
- 암: 무 = 그 표의 V11 트리거 2개 `DROP TRIGGER`(V11 이전 상태), 유 = V11과 같은 `CREATE TRIGGER`
  - 같은 DB, 같은 window, run마다 전환
- `order_inventory_event` 선정: 운영 최다 가드 대상
  - 근거: 예약 workflow 상태 전이마다 V1 트리거 1행, 주문마다 여러 행
  - 문장: V1 `order_inventory_record_workflow_event()` INSERT와 같은 꼴
  - 값: `workflow_id`마다 `MAX(aggregate_version) + 1`, `workflow_id = gen_random_uuid()`
- `inventory_capacity_adjustment` 선정: EXP-113 H21과 같은 `CapacityAdjustmentRepository.record` CTE
  - 내용: `inventory_pool` UPDATE + 조정 INSERT
  - 값: `sku_id = 'sku-' || :client_id`, 멱등 키 `gen_random_uuid()::text`, delta 1
  - 재고 풀 16행: 준비 단계 `session_replication_role = replica`, 측정 문장은 기본 모드
- run: 3초 데우기(버림) → `CHECKPOINT`
- 이후 LSN 기록
- 측정: `pgbench -n -M prepared -c <c> -j <c> -T 10 --log` → LSN 기록
- 지표: 로그 3열(마이크로초)의 중앙값, 99번째 값, 처리량, LSN 차이 ÷ 처리 건수(WAL B/건)
- 순서: 라운드 홀수 무→유
  - 짝수 유→무
  - 라운드 안 표, c 순서는 고정
- 깨끗한 run 조건
  - run 시작 `load1 ≤ 12`
  - 다른 태그의 라벨 컨테이너 존재 시 run 직전 `docker stats --no-stream` 1회에서 그 컨테이너 CPU 모두 5% 미만
  - 실패 트랜잭션 0
- 깨끗한 run 조건 수정(첫 시간 측정 전): 첫 등록의 "다른 태그의 라벨 컨테이너 부재"을 위 조건으로 교체
  - 이유: 다른 에이전트 컨테이너가 쉬는 채로 떠 있어도 모든 run 폐기
- 쌍 판정: 한 칸에서 같은 라운드 두 암 모두 깨끗해야 그 라운드 쌍 사용
- 중지: 깨끗한 쌍이 칸마다 3개까지 최대 6라운드
  - 6라운드 내 3개 미달: 그 칸 미판정, 그대로 기록
- 잠금: 시간 측정 전체 `measure-lock.sh acquire audit720 40`
- 두 번째 시도(2026-11-28 00:30, 첫 시도 결과 확인 뒤·두 번째 시도 전 커밋)
  - 첫 시도: 라운드 1~6, 2026-11-27 23:55~2026-11-28 00:11, 48 run
    - 전 run `load1` 12.56~25.31, 조건 위반 → 판정 제외
  - 원인: 다른 에이전트의 Gradle 시험과 부하 컨테이너가 같은 호스트
  - 재실행: 같은 규칙, 라운드 7~12
  - 변경 1: run 앞 `load1 ≤ 12`까지 최대 10분 대기
    - 대기는 판정 규칙 불변, 10분 경과 시 그대로 실행·오염 기록
  - 변경 2: 잠금 만료 방지용 3라운드씩 잠금 분리
  - 미달 시: 그 칸 미판정

## 가설과 반증 조건

| ID | 가설 | 반증 조건 |
|---|---|---|
| H1 | V11 가드 추가 8개 테이블의 운영 UPDATE, DELETE, TRUNCATE, upsert 0건 | 1건 이상(가드 대신 문서 수정) |
| H2 | V11 뒤 8개 테이블의 UPDATE, DELETE, TRUNCATE 거절(`P0001`), 행 수 불변 | 하나라도 성공 또는 다른 SQLSTATE |
| H3 | 전체 `clean check`가 V11, 역할 회수 목록, 시험 정리 경로 변경만으로 통과 | 실패 1건 이상 |
| H4 | `order_inventory_event` INSERT p50 증가 ≤ 25%이고 ≤ 0.3 ms, c = 1·8 | 어느 c에서든 25% 또는 0.3 ms 초과 |
| H5 | `inventory_capacity_adjustment` 조정 CTE도 H4와 같은 임계 | H4와 동일(그 표는 A2만) |
| H6 | 변이 4종 각각 시험 검출 | 변이 삽입 후에도 해당 시험 통과 |

- H2 상세: 행이 있는 8개 테이블에서 슈퍼유저 연결도 동일
- H4 상세: p50 증가 = 유 − 무, 깨끗한 쌍의 암별 p50 중앙값
- H4 임계: V7 임계와 동일, c = 1과 c = 8 모두 적용
  - 예상: 행 트리거는 INSERT 미발동 → 차이 0 근사
  - 초과 시: 그 표는 트리거 제외, A2만
- H6 변이: M1 V11 한 테이블 행 트리거 삭제, M2 한 테이블 TRUNCATE 트리거 삭제
  - M3 역할 스크립트 회수 목록 한 테이블 삭제, M4 롤백 스크립트 `DROP TRIGGER` 1줄 삭제
- p99, WAL B/건: 맥락만, 판정 제외(EXP-111과 같은 규칙)

## 결과

### 조건

- 호스트: Apple M3 Pro(`Mac15,6`), Colima VM aarch64 8 vCPU, 13 GiB
  - `postgres:18.6` 컨테이너 1개와 그 안의 `pgbench`
- 측정 DB: V1~V11 순차 적용, 측정 뒤 컨테이너 `-v` 삭제
- 첫 시도(라운드 1~6, 2026-11-27 23:55~2026-11-28 00:11, 48 run)
  - 전 run `load1` 12.56~25.31(중앙값 19.70), 조건 위반
  - 원인: 다른 에이전트 부하 컨테이너(CPU 최대 118.7%)와 Gradle 시험이 같은 호스트
  - 처리: 등록대로 판정 제외
  - 참고 p50 중앙값(같은 window, 암별)
    - 이벤트 로그: c = 1 0.654 / 0.683 ms, c = 8 1.058 / 1.656 ms
    - 재고 조정: c = 1 0.795 / 0.703 ms, c = 8 2.467 / 2.849 ms
  - run 사이 범위 > 차이(예: 재고 조정 c = 8 무 1.056~13.790 ms)
- 두 번째 시도(라운드 7~12, 2026-11-28 00:38~00:51, 48 run)
  - 잠금 `audit720` 아래 3라운드씩 2회, 잠금 시 `measure-lock.sh status` 라벨 컨테이너는 `audit720` 1개
  - 48 run 중 46 깨끗
  - 오염 2 run: 라운드 11 이벤트 로그 c = 1 유, 라운드 12 이벤트 로그 c = 8 무
    - 원인: run 도중 뜬 다른 라벨 컨테이너 CPU 5.8%, 15.1%
  - 실패 트랜잭션: 96 run 모두 0

### 쓰기 비용 (H4·H5, 두 번째 시도의 깨끗한 쌍)

암별 p50은 깨끗한 쌍의 run별 p50 중앙값, 차이는 유 − 무

| 표 | c | 깨끗한 쌍(라운드) | p50 무 / 유 ms | p50 차이 | p99 무 / 유 ms | tps 무 / 유 | WAL B/건 무 / 유 | load1 | 판정(≤ 25%이고 ≤ 0.3 ms) |
|---|---|---|---|---|---|---|---|---|---|
| `order_inventory_event` | 1 | 5(7, 8, 9, 10, 12) | 0.171 / 0.170 | -0.001 ms(-0.6%) | 0.778 / 0.839 | 4,763 / 4,662 | 2,495 / 2,879 | 5.31~7.91 | ✓ 임계 안 |
| `order_inventory_event` | 8 | 5(7, 8, 9, 10, 11) | 0.369 / 0.373 | +0.004 ms(+1.1%) | 1.926 / 1.590 | 16,901 / 17,272 | 972 / 1,068 | 5.34~9.90 | ✓ 임계 안 |
| `inventory_capacity_adjustment` | 1 | 6(7~12) | 0.207 / 0.205 | -0.002 ms(-1.0%) | 0.916 / 0.761 | 3,903 / 4,092 | 2,651 / 2,044 | 6.81~11.96 | ✓ 임계 안 |
| `inventory_capacity_adjustment` | 8 | 6(7~12) | 0.483 / 0.446 | -0.038 ms(-7.8%) | 3.818 / 2.167 | 11,485 / 14,769 | 2,346 / 1,825 | 6.02~11.11 | ✓ 임계 안 |

- 엄격 적용(라운드 7~9만, 등록 "쌍 3개 도달 시 중지") 시 p50 차이
  - 이벤트 로그: c = 1 +0.000 ms(+0.0%), c = 8 -0.041 ms(-11.1%)
  - 재고 조정: c = 1 +0.002 ms(+1.1%), c = 8 -0.034 ms(-7.9%)
  - 판정은 동일
- 라운드 10~12: 3라운드씩 잠금 분리로 이미 실행 → 함께 기록
- 차이 부호: 칸마다 상이, 크기 < run 사이 흩어짐
- 근거: 행 단위 `UPDATE OR DELETE` 트리거와 `TRUNCATE` 트리거는 INSERT 미발동 → 구분되는 비용 0
- p99, WAL B/건: 등록대로 맥락
  - WAL: run 앞 `CHECKPOINT` 뒤 첫 수정 페이지의 전체 페이지 쓰기 혼입 → run마다 변동
- 한계: DB 단독 쓰기(HTTP, 앱 시간 부재), 단일 호스트, 10초 run
- 재고 조정 문장: 앱 바인드 변수 대신 상수(`-M prepared`라 계획 1회 생성)

run별 값(두 번째 시도, 같은 라운드의 두 암)

| 라운드 | 표 | c | 무 p50 / p99 ms | 유 p50 / p99 ms | 무 / 유 tps | load1(무 / 유) | 상태 |
|---|---|---|---|---|---|---|---|
| 7 | 이벤트 로그 | 1 | 0.150 / 0.587 | 0.145 / 0.590 | 5,403 / 5,839 | 5.31 / 5.35 | 깨끗 |
| 8 | 이벤트 로그 | 1 | 0.142 / 0.456 | 0.150 / 0.604 | 6,189 / 5,661 | 6.22 / 6.41 | 깨끗 |
| 9 | 이벤트 로그 | 1 | 0.171 / 0.808 | 0.284 / 1.683 | 4,678 / 2,612 | 7.31 / 7.91 | 깨끗 |
| 10 | 이벤트 로그 | 1 | 0.173 / 1.226 | 0.170 / 0.839 | 4,151 / 4,662 | 6.25 / 6.07 | 깨끗 |
| 11 | 이벤트 로그 | 1 | 0.242 / 1.381 | 0.176 / 0.699 | 3,020 / 4,768 | 9.07 / 10.78 | 오염(유 다른 컨테이너 CPU 5.8%) |
| 12 | 이벤트 로그 | 1 | 0.172 / 0.778 | 0.203 / 1.233 | 4,763 / 3,566 | 7.25 / 7.33 | 깨끗 |
| 7 | 이벤트 로그 | 8 | 0.340 / 1.851 | 0.373 / 2.670 | 18,077 / 15,217 | 5.34 / 5.84 | 깨끗 |
| 8 | 이벤트 로그 | 8 | 0.369 / 1.981 | 0.319 / 0.921 | 16,901 / 22,140 | 6.68 / 6.21 | 깨끗 |
| 9 | 이벤트 로그 | 8 | 0.491 / 1.870 | 0.328 / 1.218 | 14,310 / 20,617 | 7.41 / 8.70 | 깨끗 |
| 10 | 이벤트 로그 | 8 | 0.643 / 4.226 | 0.577 / 3.543 | 9,496 / 11,024 | 6.68 / 6.16 | 깨끗 |
| 11 | 이벤트 로그 | 8 | 0.362 / 1.926 | 0.393 / 1.590 | 17,906 / 17,272 | 9.90 / 8.35 | 깨끗 |
| 12 | 이벤트 로그 | 8 | 0.432 / 2.195 | 0.927 / 11.000 | 14,686 / 5,388 | 10.10 / 6.94 | 오염(무 다른 컨테이너 CPU 15.1%) |
| 7 | 재고 조정 | 1 | 0.183 / 0.802 | 0.185 / 0.713 | 4,397 / 4,301 | 7.24 / 7.29 | 깨끗 |
| 8 | 재고 조정 | 1 | 0.179 / 0.538 | 0.182 / 0.548 | 4,943 / 4,843 | 6.83 / 6.89 | 깨끗 |
| 9 | 재고 조정 | 1 | 0.224 / 1.031 | 0.208 / 0.658 | 3,410 / 4,149 | 7.51 / 7.50 | 깨끗 |
| 10 | 재고 조정 | 1 | 0.428 / 2.620 | 0.339 / 1.665 | 1,855 / 2,300 | 8.01 / 7.74 | 깨끗 |
| 11 | 재고 조정 | 1 | 0.190 / 0.600 | 0.206 / 0.809 | 4,633 / 4,035 | 7.58 / 6.81 | 깨끗 |
| 12 | 재고 조정 | 1 | 0.669 / 9.269 | 0.204 / 2.117 | 884 / 3,005 | 11.96 / 9.93 | 깨끗 |
| 7 | 재고 조정 | 8 | 0.380 / 1.540 | 0.386 / 1.435 | 17,969 / 17,781 | 6.69 / 6.49 | 깨끗 |
| 8 | 재고 조정 | 8 | 0.428 / 1.557 | 0.394 / 1.619 | 16,370 / 17,344 | 6.99 / 6.92 | 깨끗 |
| 9 | 재고 조정 | 8 | 0.708 / 4.330 | 0.452 / 2.716 | 8,859 / 13,596 | 6.38 / 6.02 | 깨끗 |
| 10 | 재고 조정 | 8 | 0.714 / 6.068 | 0.875 / 7.087 | 7,769 / 6,372 | 9.60 / 8.38 | 깨끗 |
| 11 | 재고 조정 | 8 | 0.506 / 3.306 | 0.439 / 1.478 | 11,894 / 15,942 | 6.17 / 6.72 | 깨끗 |
| 12 | 재고 조정 | 8 | 0.460 / 5.364 | 0.677 / 4.704 | 11,076 / 8,661 | 10.69 / 11.11 | 깨끗 |

### 거절 (H2)과 고치기 전 실패

- `AuditAppendOnlyGuardIntegrationTest`(새 시험 2개)
  - 8개 테이블 각각 1행 삽입, 기본 모드 슈퍼유저 연결
  - `UPDATE`, `DELETE`, `TRUNCATE` 24문장 모두 SQLSTATE `P0001` 거절, 행 수 1 유지
  - 롤백 스크립트: 한 트랜잭션에서 V11 테이블 6개의 DELETE 허용
  - 유지: V1 행 가드 2개, TRUNCATE 가드는 제거
  - 트랜잭션 rollback: 가드와 행 그대로
- `SettlementLedgerRoleSeparationIntegrationTest` 1개 추가
  - 역할 스크립트 적용 런타임 역할: 감사·이벤트 12개 INSERT 권한 존재, UPDATE 권한 부재
  - `DELETE`, `TRUNCATE`: SQLSTATE `42501`
  - 같은 클래스 기존 시험: capture부터 확정까지 완주
    - 포함 단계: 환불, 지급 요청, 승인
  - 감사 INSERT 경로: 전체 검사의 기존 시험 커버(이 흐름은 감사 테이블 미사용)
- 고치기 전: V11 파일 제외, 역할 스크립트 `origin/main` 판, 같은 시험
  - `AuditAppendOnlyGuardIntegrationTest` 2개 중 2개 실패
  - `SettlementLedgerRoleSeparationIntegrationTest` 4개 중 1개(새 시험) 실패(`Expecting code to raise a throwable`)
- rollback: 세 클래스(`DomainAuditEventIntegrationTest` 포함) 8개 모두 통과
- 운영 가이드 확인 질의: 측정 DB 14행, 모두 `O`

### 변이 확인 (H6)

- 방식: 변이마다 파일 1개 `perl` 수정, 해당 시험 클래스만 실행, `git checkout` 복원

| 변이 | 결과 |
|---|---|
| M1 V11에서 `order_inventory_event_append_only` 행 트리거 삭제 | `everyGuardedTableRejectsUpdateDeleteAndTruncate` 실패(2개 중 1개) |
| M2 V11에서 `inventory_transfer_no_truncate` 삭제 | 같은 시험 실패(2개 중 1개) |
| M3 역할 스크립트 회수 목록에서 `payment_recovery_operator_action` 삭제 | `runtimeRoleCannotUpdateOrDeleteAppendOnlyAuditTables` 실패(4개 중 1개) |
| M4 롤백 스크립트에서 `inventory_capacity_adjustment_append_only`의 `DROP TRIGGER` 삭제 | `documentedRollbackScriptRemovesOnlyTheV11Guards` 실패(2개 중 1개) |

- M3 첫 실행: 변이 정규식의 줄 끝 공백으로 파일 미변경(해시 동일) → 폐기, 정규식 수정 후 재실행
- M4 잔여 트리거가 함수를 붙잡아 `DROP FUNCTION` 실패

### 전체 검사 (H3)

- 명령: `./gradlew clean check`(JDK 25, 잠금 `audit720-full` 아래, 커밋 29bc9994)
- 코드·마이그레이션: 이 PR의 마지막 커밋과 동일, 이후 커밋은 문서뿐
- 결과: `BUILD SUCCESSFUL in 8m 50s`
- 시험: 결과 XML 203개, 시험 1,189개, 실패 0
- `:atlas-application:test`: 실제 실행
- 다른 모듈 `test`: 입력 불변으로 빌드 캐시(`FROM-CACHE`)

## 가설 판정 요약

| ID | 판정 | 근거 |
|---|---|---|
| H1 | ✓ 참 | 8개 테이블 운영 UPDATE, DELETE, TRUNCATE, upsert 0건(조사 표) |
| H2 | ✓ 참 | 24문장 `P0001`, 행 수 그대로, 고치기 전 실패 확인 |
| H3 | ✓ 참 | 전체 검사 시험 1,189개 실패 0(시험 정리 경로 6건만 이동) |
| H4 | ✓ 참 | `order_inventory_event` p50 차이 c = 1 -0.6%(-0.001 ms), c = 8 +1.1%(+0.004 ms) |
| H5 | ✓ 참 | 재고 조정 p50 차이 c = 1 -1.0%(-0.002 ms), c = 8 -7.8%(-0.038 ms) |
| H6 | ✓ 참 | 변이 4개 모두 해당 시험 검출 |

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 문서가 추가 전용이라 쓰는 테이블 중 8개는 운영 코드가 미수정 | 정규식 전수 검색과 `git grep` 교차 확인 0건, JPA 0개, CASCADE 외래 키 0개 | 상(결정론적 카운트) |
| V11 뒤 8개 테이블의 변경은 슈퍼유저도 `P0001` 거절 | PostgreSQL 통합 시험 24문장, 변이 M1, M2 | 상 |
| 가드는 INSERT 비용을 측정 가능한 만큼 미증가 | 두 번째 시도 깨끗한 쌍 5~6개, 네 칸 모두 \|p50 차이\| ≤ 7.8%, ≤ 0.038 ms | 중(단일 호스트, DB 단독, 첫 시도 오염 폐기) |
| `paypal_webhook_retry_attempt_history`는 1회 종결되는 이력 | 운영 UPDATE 4건 모두 종결, V1 트리거의 허용 전이 | 상 |
| 런타임 역할은 감사·이벤트 12개를 미수정 | 역할 시험 `42501`, 변이 M3 | 상(역할 분리 배포 한정) |

## 삭제한 파일의 내용

- 측정·변이 구동 스크립트: `bench.py`, `analyze.py`, `mut.sh`, 사용처 집계 `count.py`
- 원자료: `results.tsv`
- 위 파일: 미커밋, 방법과 모든 매개변수는 "측정 방법"과 이 절
- 측정 문장(이벤트 로그)

```sql
WITH k AS (SELECT gen_random_uuid() AS w)
INSERT INTO order_inventory_event (workflow_id, order_id, aggregate_version, event_type, last_error_code)
SELECT k.w, k.w, COALESCE(MAX(e.aggregate_version), 0) + 1, 'RESERVATION_RESERVED', NULL
FROM k LEFT JOIN order_inventory_event e ON e.workflow_id = k.w GROUP BY k.w;
```

- 측정 문장(재고 조정): `CapacityAdjustmentRepository.record`의 CTE
  - 값: delta = 1, `seller_id`·`location_id` 고정 UUID, `sku_id = 'sku-' || :client_id`
  - 추가: 멱등 키 `gen_random_uuid()::text`, 사유 `'bench'`
  - 재고 풀: `sku-0`~`sku-15` 16행(`session_replication_role = replica`로 준비)
- 암 전환
  - 무: `DROP TRIGGER IF EXISTS <표>_append_only ON <표>; DROP TRIGGER IF EXISTS <표>_no_truncate ON <표>;`
  - 유: 같은 두 줄 뒤 V11과 같은 `CREATE TRIGGER` 두 문장
  - 전환마다 `pg_trigger`의 트리거 수(0 또는 2) 확인
- run: `pgbench -n -M prepared -c <c> -j <c> -T 3`(데우기, 버림) → `CHECKPOINT`
  - 이어서 `pg_current_wal_lsn()` 기록
  - 측정: `pgbench -n -M prepared -c <c> -j <c> -T 10 --log --log-prefix=<id>` → `pg_wal_lsn_diff`
  - p50, p99: 로그 3열(마이크로초) 정렬 중앙값과 `floor(0.99 n)`번째 값
- 오염 판정 입력
  - run 직전 호스트 `sysctl -n vm.loadavg` 첫 값
  - `docker ps --filter label=atlasexp` 중 태그 `audit720` 외 컨테이너의 `docker stats --no-stream` CPU 최댓값
  - pgbench의 `number of failed transactions`

## 용량 가정

- 프로필: `P2` / `S1` 등록; 실제 측정은 Colima VM aarch64 8 vCPU/13 GiB 단일 `postgres:18.6` 컨테이너 + 동일 컨테이너 `pgbench`, c=1 / 8, 3초 데우기 + 10초, 깨끗한 쌍 5~6
- `P2` 노드 스펙(app 4 CPU / 2,000/s / k6) 미적용; 수치는 행 단위 INSERT 비용, HTTP 계층 / `S1` 요청률 아님
- 실측: `order_inventory_event` p50 0.171/0.170 ms(c=1), 0.369/0.373 ms(c=8), tps 4,763/4,662 / 16,901/17,272; `inventory_capacity_adjustment` p50 0.207/0.205 ms(c=1), 0.483/0.446 ms(c=8)
- 산정: 가드 비용 `p50 유 − 무 = -0.001 ms(-0.6%)`(c=1), `+0.004 ms(+1.1%)`(c=8); `S1` 0.116 TPS × 0.17 ms ≈ 2×10⁻⁵ 사용률 → 감사 1행/주문 조건에서 병목 아님(추정)
- 신뢰도: 측정(pgbench, 46/48 깨끗); 누락 가정: HTTP 계층, 지속 fsync 부하, `S1` 감사 쓰기 비중, 테이블 간 동시 쓰기
- 상세: [capacity-claim-register](../02-decisions/capacity-claim-register.md#5-문서별-등록)
