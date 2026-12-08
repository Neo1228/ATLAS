# EXP-111: 원장 무결성, 역할 분리, 백업 복원 측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 상태: 완료(PostgreSQL 18.6/단일 호스트/비용 n = 5~8/복원 훈련 n = 1/시험·변이 포함)
- 가설·반증 조건: 첫 측정 전 커밋 `504cae77`으로 고정
- 사전 등록 정정 1건(외래 키): 첫 비용 측정 전 기록
- 미실시: 실제 PayPal 대조, 호스트 유실 보호(이유는 `한계`)
- 날짜: 2026-11-27
- 관련 이슈: [#714](https://github.com/Neo1228/ATLAS/issues/714)
- 관련 실험: [EXP-022](EXP-022-settlement-app-write-cost.md), [EXP-045](EXP-045-settlement-balance-index.md), [EXP-109](EXP-109-resilience-reapproach.md) 후속 R1
- 관련 결정: [ADR-0052](../02-decisions/adr/ADR-0052-settlement-fee-reserve-payout.md), [ADR-0100](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md), D-179

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | settlement journal/entry |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | No rate/VU; cost tests n=5-8 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제 한 문장

- 대상: `settlement_journal`, `settlement_entry`
- DB 미거절: UPDATE/DELETE/TRUNCATE, 차변·대변 불일치 분개, 분개 없는 항목
- 현재 트리거 14개 중 원장 대상 0개
- `settlement_entry` 외래 키 부재(사전 등록 서술, 뒤 정정 참조)
- 역할: 앱·마이그레이션 동일 계정, 앱 침해 시 원장 수정 경로
- 공백: 점검 질의·복원 절차 부재
- 결과: 결함·수동 SQL의 금액 오류를 우연한 발견 전까지 인지 불가

## 코드 읽기 결과(기준 `origin/main` 8b621e3e)

- 원장 쓰기 경로: `SettlementJournalRepository`, `SettlementPayoutServiceImpl.recordPayoutJournal`
- 순서: 한 `@Transactional` 안에서 분개 행 선행, 항목 행 후행
- 운영 코드의 원장 `UPDATE`/`DELETE`: 0건
- 균형 정의: 고전 복식부기와 다름, 6개 계정에 방향(DEBIT, CREDIT)·양수 금액 기록
- 계정 6개: `PSP_CLEARING`/`SELLER_PAYABLE`/`SELLER_RESERVE`/`PLATFORM_FEE`/`PLATFORM_PAYOUT_FEE`/`PLATFORM_PAYOUT_FX_ROUNDING`
- 방향 제약: `PLATFORM_FEE` CREDIT만, 지급 수수료·환율 반올림 DEBIT만(CHECK `settlement_entry_account_side`)
- capture: `PSP_CLEARING` 차변 = 판매자 지급분 + 수수료 + 보류
- 환불: `PSP_CLEARING` 대변 = `SELLER_RESERVE` 차변 + `SELLER_PAYABLE` 차변
- 지급: `PSP_CLEARING` 대변 = 지급액 + 환율 반올림 + 제공자 수수료
- 구조: 분개마다 차변 합 = 대변 합인 닫힌 형태
- 강제 수단: 불변식 제약·트리거 0개
- 분개 종류: `settlement_journal_owner_xor` CHECK가 capture, checkout, refund, payout 넷으로 구분
- 정정용 종류: 0종
- `PLATFORM_FEE` DEBIT 불가 → 수수료 상쇄 역분개 행 생성 불가(가설 H9)
- 원장 변경 시험: 3개 클래스 `@BeforeEach` 각 3문장
- 대상 클래스: `SettlementDbFailureAtomicityIntegrationTest`, `SettlementFeeReservePayoutIntegrationTest`, `SettlementPayoutFailureRetryIntegrationTest`
- 원시 SQL 삽입 시험: `SettlementDbFailureAtomicityIntegrationTest`, `SellerStatementIndexIntegrationTest`(항목 없는 분개 생성)
- 영향: 지연 균형 가드 후보의 위 시험 파손 가능성
- 마이그레이션 `GRANT`/`REVOKE`/`CREATE ROLE`: 0건
- 기본 구성: 앱·Flyway 같은 데이터소스 계정(`atlas`)
- EXP-109 R1: Flyway의 URL `options`(statement_timeout) 상속 확인, 해법 `spring.flyway.url`/`user` 제안

## 측정 방법 (사전 등록)

- 공통: PostgreSQL 18.6 Testcontainers·임시 컨테이너, V1~V6(가드 후보는 시험 암 DDL) 적용, JDK 25
- 비용: 호스트 잠금(`measure-lock.sh`) 구간 한정, run마다 잠금 상태(load1, 다른 라벨 컨테이너) 기록
- 오염 기준: load1 > 12 또는 다른 라벨 스택 → 머리 수치 제외
- 정합성: 부하 무관, `nice`로 하나씩 실행
- 1) 불변식 질의 세트(읽기 전용): I1~I9
- I1: 분개별 차변 합 = 대변 합
- I2: 분개·판매자별 균형
- I3: 항목 없는 분개
- I4: 분개 없는 항목
- I5: capture 분개의 수수료·보류 스냅샷 열 = 해당 계정 항목
- I6: 지급 분개 = 지급 행(금액, 환율 반올림, 수수료, 상태 CONFIRMED 단 한 건)
- I7: 환불 예약(POSTED) = 환불 분개 1:1
- I8: checkout 분개의 `settlement_seller_allocation` 합 = 분개 총액
- I9: 같은 (분개, 계정, 판매자) 중복 부재(고유 인덱스 기선점, 확인용)
- 데이터: 실제 서비스 경로(capture/checkout capture/전액 환불/부분 환불 2회/보류 소진 환불/지급 요청/확정/실패 재시도)
- 음성 대조군: 위반 하나씩 주입, 해당 질의만 포착 여부 확인
- 가드 후보(암): A0 현재(V6)/A1 추가 전용/A2 외래 키/A3 지연 균형(항목)/A4 지연 균형(분개)
- 조합: A5 = A1+A2+A4, A6 = A1+A2+A3+A4
- A1: UPDATE·DELETE 행 트리거 + TRUNCATE 문 트리거, 원장 3개 테이블
- A2: `settlement_entry`·`settlement_seller_allocation` → `settlement_journal`
- A3: 항목 `AFTER INSERT`, 항목 단위
- A4: 분개 `AFTER INSERT`, 분개마다, 항목 ≥ 1 포함
- 부하: pgbench 사용자 스크립트(컨테이너 안), W1 capture 모양(분개 1 + 항목 4, 한 transaction)
- W3: checkout 3 판매자(분개 1 + 항목 12 + 할당 3)
- 동시성: c=1(지연), c=4(처리량)
- 절차: 암마다 새 데이터베이스(템플릿 복사), 암 순서 run마다 혼합, run당 12 s, n = 5
- 지표: transaction 수, 지연 평균, p50, p95(`-l` 로그)
- WAL: `pg_current_wal_lsn` 차이 ÷ transaction 수 = 분개당 WAL 바이트
- 측정 전 `CHECKPOINT`
- 역할 분리: 런타임 `atlas_runtime`(비소유, LOGIN) / 소유 역할(Flyway) 분리
- 회수: 원장 3개 테이블의 UPDATE, DELETE, TRUNCATE
- 시험: 거절 SQLSTATE, 소유자 마이그레이션 성공, 런타임 트리거 비활성화 거절
- 기존 원장 통합 시험: 제한 역할 실행(데이터소스 사용자만 바꾼 사본, 삭제 3곳은 소유 계정 연결 대체)
- 백업·복원: 실제 흐름 데이터 + 규모 증식(분개 20만 건)
- 측정: `pg_dump -Fc` 크기·시간, `pg_restore` 시간, `pg_basebackup` + WAL 아카이브 + `recovery_target_time` PITR 복원 시간
- 복원 뒤: 불변식 질의, 사고(삭제 문장) 주입 후 직전 시각 복원
- 기존 데이터 적용 안전성: 위반 행 DB에 트리거·외래 키 적용, 거절/통과 구분
- 점검: 사전 점검 질의의 위반 지목 여부

## 가설과 반증 조건 (측정 실행 전 등록)

- 판정: 비용은 n = 5 중앙값 대 A0 중앙값, 정합성은 건수 0과 SQLSTATE

| # | 가설 | 반증 조건 | 지표 |
|---|---|---|---|
| H1 | 정상 흐름 데이터에서 I1~I9 모두 0건 | 한 질의라도 1건 이상 | 질의별 위반 건수 |
| H1n | 주입 위반은 의도한 질의가 포착, 정상 데이터 0건 | 미포착 또는 기준선 1건 이상 | 주입별 포착 질의·건수 |
| H2 | A0는 항목 UPDATE/DELETE, 불균형 commit, 분개 없는 항목 INSERT 모두 성공 | 넷 중 하나라도 DB 거절 | 문장별 성공 여부 |
| H3a | A1은 UPDATE/DELETE/TRUNCATE 6문장 거절, 정상 INSERT 통과 | 하나라도 통과, 기존 시험 새 실패 | 문장별 SQLSTATE·시험 결과 |
| H3b | A4(와 A3)는 불균형/항목 없는 분개 commit 거절, 정상 흐름 통과 | 불균형 commit 통과, 거짓 거절 1건 이상 | commit 결과·흐름 수 |
| H3c | A2는 분개 없는 항목 INSERT 거절 | 통과 | SQLSTATE |
| H4 | 삽입 비용 증가 작음: p50 ≤ 25%·≤ 0.3 ms, WAL ≤ 10% | n = 5 중앙값이 임계 초과 | p50/p95/처리량/WAL |
| H5 | 제한 역할에서 앱 완전 동작, 변경 4종은 42501 거절 | 시험 실패 1건 이상, 거절 4종 중 통과 | 시험 수/실패 수/SQLSTATE |
| H6 | Flyway 연결 분리 시 앱 URL `statement_timeout=1500`에서도 3 s 마이그레이션 성공 | 취소(기각) | 마이그레이션 결과 |
| H7 | 덤프·PITR 복원 뒤 행 수 동일, I1~I9 0건 | 행 수 불일치, 위반 1건 이상 | 행 수/질의 결과 |
| H8 | 위반 데이터에서도 `CREATE TRIGGER` 성공, 외래 키 `VALIDATE`는 위반 행 실패 | 트리거 실패, 사전 점검 미포착 | 적용 결과·질의 건수 |
| H9 | 현재 CHECK로 `PLATFORM_FEE` DEBIT 역분개 생성 불가 | DEBIT 행 성공 | SQLSTATE |

- H4 부가: A1은 INSERT에서 미발동 → 0 근접
- H4 부가: 행마다 도는 A3 > 분개마다 도는 A4
- H4 판정: 임계 초과 암은 초과 판정, A3 ≤ A4면 "A3가 더 크다" 기각
- H5 상세: 삭제 3곳 대체 외 0 실패, 변경 4종은 42501 거절
- H8 상세: `CREATE TRIGGER`는 기존 행 미검사, 사전 점검은 두 위반 모두 지목
- H9 상세: 정정 경로는 CHECK 변경 대상

## 대안

- A0 유지(탐지, 거절 수단 없음), 근거는 H2의 "현재 거절 0"
- 주기 점검만(탐지 전용, 쓰기 비용 0, 거절 없음), 질의 비용 측정 대상
- 역할 분리만(소유자 우회 가능), 트리거만(소유자 비활성화 가능)
- 두 수단은 상호 빈틈 보완 → 조합 비교
- 범위 밖: 이벤트 소싱, 외부 원장 서비스(TigerBeetle 등)
- 이유: 별도 시스템 도입, 단일 PostgreSQL 결정과 충돌

## 한계 (실행 전에 알고 있는 것)

- 단일 호스트, Colima VM, Apple Silicon
- 지연 절댓값은 맥락용, 결론은 상대 증가·건수
- 비용: pgbench SQL 모양 재현, 앱 전체 경로(HTTP, 잠금 경합)는 EXP-022 하네스 몫
- 외부 PayPal 대사: Sandbox 보고서 부재 → 복원 후 대사 절차는 기존 복구 작업 상태 읽기 기반 문서
- 실제 PayPal 대조 미실시(Live gate LG-1 대기, D-170)

## 사전 등록 정정 (2026-11-27, 첫 비용 측정 전)

- 정정: "`settlement_entry`에 외래 키 없음"은 오류
- V1이 `settlement_entry.journal_id`·`settlement_seller_allocation.journal_id` 외래 키 기보유
- 외래 키 이름: `settlement_entry_journal_id_fkey`, `settlement_seller_allocation_journal_id_fkey`
- 근거: V1~V6 적용 DB의 `pg_constraint` 조회
- 결과: H3c(A2)는 측정 없이 참, A2 암 미생성
- 측정 암: A5 = A1+A4, A6 = A1+A3+A4(사전 등록 A5·A6에서 A2 제외)
- 이슈 #714 본문도 같은 오류 수정
- 실제 구현 가드(V7): A6(추가 전용 + 분개 지연 균형 + 항목 지연 균형)
- 이유: `해석` 절

## 결과

- 공통: PostgreSQL 18.6(`postgres:18.6`, Colima VM)
- V1~V6: 저장소 마이그레이션 파일을 `psql`로 순서 적용(H2, H8, 비용, 복원)
- 시험(IT): Flyway 적용, JDK 25

### 현재 스키마(A0)가 받아들이는 것 (H2, H9)

- 조건: 앱 계정(소유자)으로 V6 스키마에 정상 분개 1건(항목 4개) 삽입 후 실행
- n = 문장당 1회(결정적)

| 문장 | 결과 |
|---|---|
| `UPDATE settlement_entry SET amount_won = 9000 WHERE account_code = 'SELLER_PAYABLE'` | 성공(1행) |
| `DELETE FROM settlement_entry WHERE account_code = 'PLATFORM_FEE'` | 성공(1행) |
| 분개 1건 + 차변 항목 하나만 넣고 commit(불균형 분개) | 성공(commit됨) |
| 존재하지 않는 `journal_id`로 항목 INSERT | **거절**(V1 외래 키 `settlement_entry_journal_id_fkey`) |
| `TRUNCATE settlement_entry` | 성공(분개 2건, 항목 0건이 남음) |
| `PLATFORM_FEE`에 `DEBIT` 항목 INSERT | 거절(CHECK `settlement_entry_account_side`) |

- H2 판정: 반증 조건("넷 중 하나라도 거절") 성립 → **참 아님**
- 이유: 분개 없는 항목은 V1 외래 키가 차단
- 나머지 셋(항목 수정, 항목 삭제, 불균형 commit)·TRUNCATE: 오류 없이 성공
- 결과: 원장이 조용히 틀어진 채 잔존
- H9: 참, 수수료 상쇄 `DEBIT` 행은 현재 CHECK로 생성 불가

### 불변식 점검 질의 (H1, H1n)

- 질의 소유: `atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql` 한 파일, 9개 점검(읽기 전용)
- 균형 정의: 고전 복식부기 아님, 이 모델의 계정·방향 규칙
- capture: `PSP_CLEARING` 차변 = `SELLER_PAYABLE` 대변 + `PLATFORM_FEE` 대변 + `SELLER_RESERVE` 대변
- 환불: `PSP_CLEARING` 대변 = `SELLER_RESERVE` 차변 + `SELLER_PAYABLE` 차변
- 지급: `PSP_CLEARING` 대변 = `SELLER_PAYABLE` 차변 + 환율 반올림 차변 + 제공자 수수료 차변
- 데이터: 서비스 API만 사용(`SettlementLedgerAuditIntegrationTest`)
- capture 3건(보류, 수수료 10%), checkout 1건(판매자 2명)
- 환불: 보류 소진 1건, 부분 1건, 예약 후 해제 1건
- 지급: 환율 반올림 11·제공자 수수료 25의 확정 1건, 미확정 요청 1건
- 결과: 분개 7건, 항목 29건

| 점검 | 정상 흐름 위반 건수 | 주입한 위반(트랜잭션 안에서 `session_replication_role = replica`로 트리거, 외래 키를 건너뛰고 넣은 뒤 롤백) | 잡은 점검과 건수 |
|---|---|---|---|
| `JOURNAL_UNBALANCED` | 0 | capture 분개의 `SELLER_PAYABLE` 항목 +1원 | `JOURNAL_UNBALANCED` 1, `SELLER_UNBALANCED` 1 |
| `SELLER_UNBALANCED` | 0 | checkout 분개에서 판매자 A 항목 +100, 판매자 B 항목 -100(분개 합은 그대로) | `SELLER_UNBALANCED` 2(분개 단위 점검은 0) |
| `JOURNAL_WITHOUT_ENTRIES` | 0 | 항목 없는 분개 | `JOURNAL_WITHOUT_ENTRIES` 1, `CAPTURE_SPLIT_MISMATCH` 1 |
| `ENTRY_WITHOUT_JOURNAL` | 0 | 분개 없는 항목(외래 키 우회) | `ENTRY_WITHOUT_JOURNAL` 1, `JOURNAL_UNBALANCED` 1, `SELLER_UNBALANCED` 1 |
| `CAPTURE_SPLIT_MISMATCH` | 0 | capture 분개 `fee_amount_won` +1 | `CAPTURE_SPLIT_MISMATCH` 1 |
| `REFUND_CLEARING_MISMATCH` | 0 | 환불 분개 `gross_amount_won` +1 | `REFUND_CLEARING_MISMATCH` 1, `REFUND_RESERVATION_MISMATCH` 1 |
| `REFUND_RESERVATION_MISMATCH` | 0 | 예약 상태 `POSTED`를 `RELEASED`로 | `REFUND_RESERVATION_MISMATCH` 1 |
| `CHECKOUT_ALLOCATION_MISMATCH` | 0 | 판매자 할당 +1 | `CHECKOUT_ALLOCATION_MISMATCH` 1 |
| `PAYOUT_JOURNAL_MISMATCH` | 0 | 확정 지급의 `provider_fee_won` +1 | `PAYOUT_JOURNAL_MISMATCH` 1 |

- H1: 참(9개 점검 모두 0건, 실제 흐름 버그 미발견)
- H1n: 참(주입 9종 모두 의도한 점검 포착, 롤백 뒤 기준선 0)
- 중복 포착 이유: 위반 중첩
- `SELLER_UNBALANCED` 단독 포착 위반: 판매자 간 상쇄 → 분개 단위 점검만으로 부족
- 점검 제외: 판매자 지급 가능 잔액 음수 불변식
- 이유: 지급 뒤 환불 시 음수가 설계, 지표 `settlement.payout.negativepayablesellercount` 기존재
- 시험: `successfulRefundAfterDispatchedPayoutSurfacesNegativePayableCreditExposure`

### 위반이 있는 기존 데이터에 V7을 적용하면 (H8)

- 준비: V6 스키마에 합성 원장 적재(분개 2,221건/항목 8,480건), 위반 2건 주입
- 위반: 항목 금액 +1원 분개 1건, 항목 없는 분개 1건
- 사전 점검 지목: `JOURNAL_UNBALANCED` 1, `SELLER_UNBALANCED` 1, `JOURNAL_WITHOUT_ENTRIES` 1, `CAPTURE_SPLIT_MISMATCH` 1
- V7 적용: 성공(기존 행 미검사, 0.5~1.3 s)
- 적용 뒤: 같은 위반 잔존, 해당 분개 항목 수정은 `settlement_ledger_is_append-only` 거절
- 새 불균형 분개: commit에서 `settlement_journal_unbalanced` 거절
- 정정: 소유 계정이 한 트랜잭션에서 트리거 해제, 수정, 재설정, 성공(`UPDATE 1`)
- 정정 뒤 점검: 항목 없는 분개 2건만 잔존
- 트리거 상태: 분개·항목 테이블 6개 모두 `tgenabled = O`
- H8: 참(트리거 생성은 기존 위반 무관, 사전 점검이 위반 지목)
- 외래 키 `VALIDATE`: 외래 키 기존재로 해당 0건
- 잠금: `ALTER TABLE ... DISABLE TRIGGER`·`CREATE TRIGGER` 모두 `SHARE ROW EXCLUSIVE`(`pg_locks` 확인)
- 영향: 조회 무영향, 쓰기는 commit까지 대기

### 가드 비용 (H4)

- 조건: 컨테이너 하나(`postgres:18.6`), `pgbench -n -f <워크로드> -c C -j C -T T -l`
- 암마다 새 데이터베이스(템플릿 복사), 암 순서 run마다 혼합, 호스트 잠금 아래
- 표 포함: 행 210개 중 깨끗한 행 112개(전후 `measure-lock.sh status` load1 ≤ 12, 다른 라벨 컨테이너 없음)
- 깨끗한 행 load1: 2.3~8.9
- 첫 실행(T = 12 s, 예열 3 s): 90행 중 10행만 깨끗
- 제외 사유: 다른 에이전트 스택·load1 최대 90과 중첩
- 잠금 구간 재충전: T = 6 s, 예열 2 s
- 변화 기준: 같은 칸 A0 중앙값 대비
- 처리량 [최소, 최대]: 깨끗한 run 범위

#### W1 capture 모양(분개 1·항목 4), c = 1

| 암 | n(깨끗/전체) | 처리량 tx/s 중앙값 [최소, 최대] | 변화 | p50 ms | 변화 | p95 ms | 변화 | WAL B/분개(LSN 차) | 변화 |
|---|---|---|---|---|---|---|---|---|---|
| A0 현재(V6) | 6/13 | 2193 [1895, 2490] | +0.0% | 0.410 | +0.0% (+0.000 ms) | 0.673 | +0.0% | 2359 | +0.0% |
| A1 추가 전용 | 6/13 | 2269 [2072, 2351] | +3.4% | 0.410 | +0.1% (+0.001 ms) | 0.601 | -10.8% | 3077 | +30.4% |
| A3 균형(항목) | 6/13 | 2139 [1534, 2197] | -2.4% | 0.439 | +7.1% (+0.029 ms) | 0.611 | -9.3% | 2670 | +13.2% |
| A4 균형(분개) | 6/13 | 2082 [1556, 2248] | -5.1% | 0.419 | +2.3% (+0.010 ms) | 0.792 | +17.5% | 2389 | +1.3% |
| A5 = A1 + A4 | 6/13 | 2192 [1984, 2476] | -0.0% | 0.417 | +1.8% (+0.008 ms) | 0.627 | -6.8% | 2343 | -0.7% |
| A6 = A1 + A3 + A4(V7) | 6/13 | 2035 [1624, 2279] | -7.2% | 0.452 | +10.1% (+0.042 ms) | 0.690 | +2.4% | 2341 | -0.8% |

#### W12 checkout 3판매자(분개 1·항목 12), c = 1

| 암 | n(깨끗/전체) | 처리량 tx/s 중앙값 [최소, 최대] | 변화 | p50 ms | 변화 | p95 ms | 변화 | WAL B/분개(LSN 차) | 변화 |
|---|---|---|---|---|---|---|---|---|---|
| A0 현재(V6) | 8/12 | 837 [702, 1144] | +0.0% | 0.912 | +0.0% (+0.000 ms) | 2.204 | +0.0% | 5839 | +0.0% |
| A1 추가 전용 | 8/12 | 1091 [777, 1125] | +30.4% | 0.859 | -5.9% (-0.053 ms) | 1.213 | -45.0% | 5812 | -0.5% |
| A3 균형(항목) | 8/12 | 939 [778, 1016] | +12.2% | 0.962 | +5.5% (+0.050 ms) | 1.680 | -23.8% | 5827 | -0.2% |
| A4 균형(분개) | 7/12 | 1056 [902, 1104] | +26.2% | 0.895 | -1.9% (-0.017 ms) | 1.248 | -43.4% | 5812 | -0.5% |
| A5 = A1 + A4 | 7/12 | 1042 [859, 1090] | +24.5% | 0.887 | -2.7% (-0.025 ms) | 1.350 | -38.7% | 5812 | -0.5% |
| A6 = A1 + A3 + A4(V7) | 8/12 | 946 [775, 998] | +13.0% | 0.972 | +6.6% (+0.060 ms) | 1.488 | -32.5% | 6095 | +4.4% |

#### W1 capture 모양, c = 4

| 암 | n(깨끗/전체) | 처리량 tx/s 중앙값 [최소, 최대] | 변화 | p50 ms | 변화 | p95 ms | 변화 | WAL B/분개(LSN 차) | 변화 |
|---|---|---|---|---|---|---|---|---|---|
| A0 현재(V6) | 5/10 | 5412 [4675, 6393] | +0.0% | 0.668 | +0.0% (+0.000 ms) | 1.173 | +0.0% | 2363 | +0.0% |
| A1 추가 전용 | 5/10 | 6164 [4572, 6312] | +13.9% | 0.594 | -11.1% (-0.074 ms) | 0.986 | -15.9% | 2364 | +0.0% |
| A3 균형(항목) | 5/10 | 5309 [4893, 5916] | -1.9% | 0.670 | +0.3% (+0.002 ms) | 1.210 | +3.2% | 2702 | +14.3% |
| A4 균형(분개) | 5/10 | 5716 [4862, 6102] | +5.6% | 0.632 | -5.4% (-0.036 ms) | 1.053 | -10.2% | 2363 | -0.0% |
| A5 = A1 + A4 | 5/10 | 5412 [4334, 5744] | -0.0% | 0.651 | -2.5% (-0.017 ms) | 1.213 | +3.4% | 2363 | +0.0% |
| A6 = A1 + A3 + A4(V7) | 5/10 | 5560 [4150, 5963] | +2.7% | 0.650 | -2.7% (-0.018 ms) | 1.107 | -5.6% | 2360 | -0.1% |

#### 판정(사전 등록 임계: p50 증가 ≤ 25%이고 ≤ 0.3 ms)

| 암 | 판정 |
|---|---|
| A1 추가 전용 | 임계 이내(세 칸 모두) |
| A3 균형(항목) | 임계 이내(세 칸 모두) |
| A4 균형(분개) | 임계 이내(세 칸 모두) |
| A5 = A1 + A4 | 임계 이내(세 칸 모두) |
| A6 = A1 + A3 + A4(V7) | 임계 이내(세 칸 모두) |

- A3 대 A4(p50 중앙값): W1c1 0.439 대 0.419, W12c1 0.962 대 0.895, W1c4 0.670 대 0.632 ms
- 판정: 세 칸 모두 A3 > A4(가설 참)

#### 원인 추적: 트리거가 얼마나 도는가

- 조건: A6(V7) + `track_functions = 'all'`, 20,000 transaction(`pg_stat_user_functions`, n = 1)
- W1: 함수 100,000회, 호출당 0.0064 ms(합 638 ms) → 분개당 5회 × 0.0064 = 0.032 ms
- W1 측정 A6 p50 증가: +0.042 ms(+10.1%)
- W12: 함수 260,000회, 호출당 0.0068 ms(합 1776 ms) → 분개당 13회 × 0.0068 = 0.088 ms
- W12 측정 A6 p50 증가: +0.060 ms(+6.6%)
- 추가 전용 함수 `reject_settlement_ledger_mutation()`: INSERT 전용 부하에서 미호출(통계 부재)
- 균형 점검 SELECT 단발 `EXPLAIN (ANALYZE, BUFFERS)`: 0.129 ms(첫 실행, 호출당 값보다 큼)
- 실행 계획: `settlement_entry_account_seller_once`(분개 ID 선두 열) 비트맵 인덱스 스캔(`Buffers: shared hit=4`)
- 계획 시간: 첫 호출 한 번, PL/pgSQL 재사용
- 비용 구조: 분개당 함수 호출 1(분개 트리거) + 항목 수(항목 트리거)회, 호출마다 인덱스 1회
- WAL 쓰기: 0

#### 분개당 WAL W1(FPI 제외, 10,000 transaction)

| 암 | n | 레코드/분개 중앙값 | 비FPI B/분개 중앙값 |
|---|---|---|---|
| A0 | 3 | 23.17 | 2308 |
| A1 | 3 | 23.17 | 2306 |
| A3 | 3 | 23.20 | 2309 |
| A4 | 3 | 23.20 | 2309 |
| A5 | 3 | 23.20 | 2309 |
| A6 | 3 | 23.17 | 2308 |

#### 분개당 WAL W12(FPI 제외, 5,000 transaction)

| 암 | n | 레코드/분개 중앙값 | 비FPI B/분개 중앙값 |
|---|---|---|---|
| A0 | 3 | 55.58 | 5746 |
| A1 | 3 | 55.51 | 5740 |
| A3 | 3 | 55.51 | 5740 |
| A4 | 3 | 55.51 | 5740 |
| A5 | 3 | 55.57 | 5745 |
| A6 | 3 | 55.51 | 5740 |

- 표 위 LSN 차 WAL 열: `CHECKPOINT` 직후라 FPI 혼입, run마다 변동 큼
- A1 +30%: 이 잡음
- FPI 제외 WAL: 암 무관 동일
- W1: 2306~2309 B/분개(레코드 23.2)
- W12: 5740~5746 B/분개(레코드 55.5)
- 이유: 균형 점검은 읽기 전용, 추가 전용 트리거는 INSERT 미발동 → WAL 비용 0
- H4 WAL 조건: 참

### V7 가드가 막는 것과 막지 않는 것 (H3a, H3b, H3c)

- 시험: `SettlementLedgerGuardIntegrationTest`(Flyway V1~V7, Testcontainers PostgreSQL 18.6, 시험 8개, 모두 통과)

| 시도 | 결과 |
|---|---|
| `settlement_entry`, `settlement_journal`의 `UPDATE`, `DELETE`, `TRUNCATE settlement_entry`, `TRUNCATE settlement_seller_allocation`, `TRUNCATE settlement_journal CASCADE`, `settlement_seller_allocation`의 `UPDATE`, `DELETE` | 모두 `settlement_ledger_is_append-only`로 거절, 행 수 그대로 |
| 일반 `TRUNCATE settlement_journal` | PostgreSQL이 외래 키 때문에 트리거 전에 거절(`cannot truncate a table referenced in a foreign key constraint`, 두 번째 방어선) |
| 분개 + 항목 둘(차변 500, 대변 499)을 한 transaction에서 commit | commit에서 `settlement_journal_unbalanced`(SQLSTATE 23000)로 거절, 분개 0건 잔존 |
| 항목 없는 분개 commit | 같은 오류로 거절 |
| commit된 균형 분개에 대변 항목 1원을 나중 transaction에서 추가 | 항목 지연 균형 트리거가 거절(분개 트리거만으로는 불가한 경우) |
| 정상 capture, 같은 capture 재생(`ON CONFLICT DO NOTHING`), 환불 예약, 게시 | 거절 없이 commit, 점검 0건 |

- H3a: 참(6종 문장 모두 거절, 정상 흐름 거짓 거절 0)
- H3b: 참(불균형·항목 없는 분개 거절, 거짓 거절 0)
- H3c: 사전 등록 정정대로 V1 외래 키가 이미 참
- 기존 시험 영향: V7 적용 후 `com.atlas.settlement.*`, `com.atlas.schema.*`, 새 시험 4개 → 22개 클래스 128개 시험 0 실패(Gradle 3분 38초)
- 원장 비우기 `DELETE FROM ...` 3문장 × 3클래스는 추가 전용 트리거가 차단
- 대상 클래스: `SettlementDbFailureAtomicityIntegrationTest`, `SettlementFeeReservePayoutIntegrationTest`, `SettlementPayoutFailureRetryIntegrationTest`
- 최소 변경: 세 문장 → `LedgerTestReset.clearLedger(jdbc)` 한 호출(EXP-116에서 `AppendOnlyTestReset`으로 개명)
- 내부: 한 연결에서 `SET session_replication_role = replica`로 트리거 우회, 자식부터 삭제, `DEFAULT` 복귀
- 적용 범위: 슈퍼유저 연결 시험 컨테이너 한정, 운영 코드 미사용
- 원칙: 가드 불변, 시험 연결만 우회
- 예상 밖 실패 3개: `killingBackendDuringPayoutConfirmLeavesStateAndLedgerConsistent`
- 나머지 2개: `replayingAfterConnectionLossProducesExactlyOneJournal`, `repeatedPayoutConfirmationKeepsOneJournalPerPayout`
- 소속: `SettlementDbFailureAtomicityIntegrationTest`, 오류 `DataIntegrityViolationException`, 줄 142, 246
- 원인: 원시 SQL이 분개를 먼저 autocommit, 항목을 다음 문장에 삽입 → 지연 균형 트리거가 첫 commit 거절
- 서비스 흐름: 항상 한 transaction이라 동일 문제 미발생
- 최소 변경: `postCapture` 도우미가 분개·항목을 한 `TransactionTemplate`에 삽입
- 재생 시험: 재시도 INSERT가 분개·두 항목을 한 transaction에서 `ON CONFLICT` 삽입
- 시험 의도 보존: 재생은 분개 1건만 잔존, 확정 후 중복 분개 부재
- 변경 후: 4개 시험 모두 통과(`SettlementDbFailureAtomicityIntegrationTest` 4/4)
- 무영향: `SellerStatementIndexIntegrationTest`, `PayoutStoreIntegrationTest`는 V1만 적용 스키마 사용

### 런타임 역할 분리 (H5, H6)

- 시험: `SettlementLedgerRoleSeparationIntegrationTest`(시험 3개, 모두 통과)
- 절차: `scripts/db/runtime-role.sql`을 마이그레이션 전·첫 기동 뒤 2회 실행
- 데이터소스: `atlas_runtime`, Flyway: 소유 계정(`spring.flyway.url/user/password`)

| 확인 | 결과 |
|---|---|
| `current_user` 확인, 서비스 API로 전체 흐름 실행 | `atlas_runtime`으로 끝까지 성공, 분개 3건, 지급 `CONFIRMED` |
| 런타임 역할의 원장 변경·DDL 12문장(아래 목록) | 12문장 모두 SQLSTATE `42501`, 항목 수 그대로 |
| 이전에 잘못 부여된 `UPDATE`, `DELETE`, `TRUNCATE`를 스크립트 재실행이 회수 | 재실행 뒤 거절(멱등 수렴) |
| 데이터소스 URL에 `statement_timeout=1500`을 주고 Flyway에 3 s `pg_sleep` 마이그레이션(V99) | 성공(`flyway_schema_history`에 7과 99), 런타임 연결 `SHOW statement_timeout` = 1500ms, 공개 테이블 소유자는 `atlas` |

- 역할 시험 흐름: capture/환불 예약/게시/지급 요청/승인/전송
- 확정 조건: 환율 반올림 11, 수수료 25

- 거절 12문장: 원장 `UPDATE`/`DELETE` 6문장, `TRUNCATE`, `ALTER TABLE ... DISABLE TRIGGER`
- 이어서: `DROP TRIGGER`, `SET session_replication_role = replica`, `UPDATE flyway_schema_history`, `CREATE TABLE`
- H6: 참(Flyway 전용 연결은 앱 URL 옵션 미상속)
- EXP-109 R1: "상속" 관측(1.5 s 한도로 3 s 마이그레이션 취소, n=1), 이 시험이 해법 확인(n=1, 결정적)
- 제한 역할 기존 시험: 13개 클래스 157개 시험 0 실패
- 시험 뒤 점검: 157개 시점 중 위반 2개
- 첫 실행(시험 안 DDL까지 런타임 연결): DDL(`CREATE FUNCTION/TRIGGER`, `ALTER TABLE ... DISABLE TRIGGER`) 권한 거절(`BadSqlGrammarException`)로 5개 시험 실패
- 실패 시험: `PayoutOperatorMakerCheckerIntegrationTest.withTheRuleDisabledTheSameOperatorFlowSucceeds`
- 실패 시험: `SettlementLedgerIntegrationTest.failedSecondEntryRollsBackOrderAndLedgerThenReconciliationRetries`
- 실패 시험: `BuyerFlowIntegrationTest.fulfillmentInsertFailureRollsBackCapturedOrderAndInventoryThenReconciles`
- 실패 시험: `OrderRefundLifecycleIntegrationTest.settlementFailureRollsBackRefundStateInventoryAndReversalBeforeRetry`
- 실패 시험: `OrderRefundLifecycleIntegrationTest.settlementFailureRollsBackRefundFinalizationAndRetainsPreparedInspectionForRetry`
- 첫 실행 2회 중 1회: 중간 종료로 전체 클래스 실행 전 중단
- DDL 18줄(4개 클래스)만 소유 계정 연결로 교체한 사본: 13개 클래스 모두 통과
- 결론: 앱 DML 경로는 런타임 역할로 완전 동작, 실패는 시험의 DDL 장애 주입 방식 한정
- 의도된 거절: 런타임 역할의 트리거 생성 불가

### 변이 확인(가드·스크립트·점검 보호 여부)

- 절차: 변이마다 파일 1개 변경, 대상 시험 클래스 실행, 실패 시험 기록, 원본 복원
- 복원 확인: `git status`로 해당 경로 무변경 확인
- 연쇄 실패: 같은 컨테이너 공유 → 변이 위반을 뒤 도는 전역 점검 시험이 보고
- 표 **의도한 시험**: 변이를 지목하는 시험, 나머지는 연쇄 실패

| 변이 | 대상 시험 | 의도한 시험(실패함) | 연쇄 실패 |
|---|---|---|---|
| M1 `settlement_entry_append_only` 트리거 삭제 | Guard | `ledgerRowsCannotBeUpdatedDeletedOrTruncated` | 롤백 절차, 정정 절차, 정상 흐름 점검 |
| M2 `settlement_entry_no_truncate` 삭제 | Guard | `ledgerRowsCannotBeUpdatedDeletedOrTruncated` | 정정 절차, 정상 흐름 점검 |
| M3 분개 지연 균형 트리거 삭제 | Guard | `journalWithoutEntriesIsRejectedAtCommit` | 정정 절차, 정상 흐름 점검 |
| M4 항목 지연 균형 트리거 삭제 | Guard | `entryAddedLaterThatUnbalancesACommittedJournalIsRejected` | 정정 절차, 정상 흐름 점검 |
| M5 함수에서 `debit_total <> credit_total` 검사 삭제 | Guard | `unbalancedJournalIsRejectedAtCommitAndLeavesNothing`, `entryAddedLater...` | 정정 절차, 정상 흐름 점검 |
| M6 `settlement_seller_allocation_append_only` 삭제 | Guard | `sellerAllocationRowsAreAppendOnlyToo` | 정상 흐름 점검 |
| M7 `runtime-role.sql`의 원장 `UPDATE`, `DELETE` 회수 삭제 | RoleSeparation | `runtimeRoleCannotMutateTheLedgerOrDisableItsGuards` | 0건 |
| M8 `runtime-role.sql`의 `TRUNCATE` 회수 삭제 | RoleSeparation | 첫 실행 **생존**(0 실패) | 스크립트가 `TRUNCATE`를 처음부터 미부여 → 회수 중복 |
| M9 롤백 스크립트에서 `settlement_entry_append_only` DROP 삭제 | Guard | `documentedRollbackScriptRestoresThePreV7Behavior` | 0건 |
| M10 점검 질의에서 수수료 스냅샷 비교 삭제 | Audit | `injectedViolationsAreCaughtByTheIntendedCheck` | 0건 |

- M8 원인: `TRUNCATE` 회수 중복 → 시험에 권한 회수 검증 추가, 재실행에서 실패 1개로 사망
- M8 재실행(시험 보강 뒤): 실패 1개
- 첫 실행 사망 변이: 10개 중 9개

### 백업·복원 훈련 (H7)

- 합성 원장: 분개 222,000건 규모와 V7 적용 상태(생성기 N = 200,000, `삭제한 파일의 내용`)
- 훈련 n = 1(결정적 정합성), 시간은 호스트 잠금 아래 값, 맥락용
- 행 수 순서: 분개, 항목, 지급, 환불 예약

| 항목 | 값 |
|---|---|
| 행 수 | 222000/848000/2000/20000 |
| 데이터베이스 크기 | 294 MB |
| 생성 시간, 채운 원장에 V7 적용 시간 | 11.15 s, 0.11 s(행 미독, H8 2천 분개 DB는 psql 시작 포함 0.5~1.3 s) |
| 불변식 점검 9개 전체 시간(`psql -f`, n = 5) | 중앙값 2.1 s [1.9, 2.4] |
| `pg_dump -Fc` 시간, 크기 | 3.45 s, 65 MB |
| `pg_restore -j 1` / `-j 4` 시간 | 3.85 s / 2.41 s |
| 복원 뒤 행 수(j1, j4), 항목 해시 | 222000/848000/2000/20000 두 번; 원본과 동일(1b3d855d) |
| 복원 뒤 트리거 수, 점검 | 22개(원본과 같음), 점검 9개 모두 0 |

- 점검 질의별 시간(한 번): JOURNAL_UNBALANCED 306 ms, SELLER_UNBALANCED 223 ms
- 이어서: JOURNAL_WITHOUT_ENTRIES 84 ms, ENTRY_WITHOUT_JOURNAL 68 ms
- 이어서: CAPTURE_SPLIT_MISMATCH 1,197 ms
- 이어서: REFUND_CLEARING_MISMATCH 100 ms, REFUND_RESERVATION_MISMATCH 27 ms
- 이어서: CHECKOUT_ALLOCATION_MISMATCH 56 ms, PAYOUT_JOURNAL_MISMATCH 20 ms
- 최장 항목: capture 스냅샷 대조(분개마다 항목 합 LATERAL)

#### WAL 아카이브 + 시점 복구(PITR)

| 항목 | 값 |
|---|---|
| 기본 백업 시간, 크기(`pg_basebackup -X stream`) | 2.77 s, 333 MB(데이터베이스 294 MB) |
| 기준 이후 쓰기 | 26263 건(W1, c = 2, 10 s) |
| 기준 시각의 행 수(분개/항목)와 항목 해시 | 248263/953052, e52735b9 |
| 사고(`session_replication_role = replica`로 항목 삭제) 뒤 행 수 | 248263/922789, 점검 3종 각 30,263 |
| 아카이브 | WAL 파일 50개(784 MB), `pg_stat_archiver` 성공/실패 50/0 |
| 복원(컨테이너 시작 → 승격) 시간 | 4.21 s |
| 복원 뒤 행 수, 항목 해시 | 248263/953052; 기준과 동일 |
| 복원 뒤 점검 | 점검 9개 모두 0 |

- 사고 뒤 점검 3종: JOURNAL_UNBALANCED 30,263
- 이어서: SELLER_UNBALANCED 30,263, CAPTURE_SPLIT_MISMATCH 30,263

복원 로그(발췌):

```text
recovery stopping before commit of transaction 27463, time 2026-11-27 01:48:24.172088+00
redo done at 0/309FB9C8 system usage: CPU: user: 0.28 s, system: 0.42 s, elapsed: 1.42 s
archive recovery complete
```

#### 방식별 주장 가능 목표(로컬 단일 호스트 기준)

| 방식 | RPO | RTO(복원 자체) | 근거와 한계 |
|---|---|---|---|
| 현재(백업 없음) | 볼륨 유실 시 전부 | 재구축(데이터 없음) | 코드, 문서에 백업, `archive_command` 0건 |
| 야간 `pg_dump` | 덤프 주기(예: 24 h) + 덤프 시간 | 복원 시간 위 표 + 점검 시간 + 앱 기동 | 복원 정합성 n = 1, 복원 뒤 PayPal 대조는 사람 시간 및 운영 게이트(Live gate LG-1, 실제 대조 자격과 승인 요건) |
| WAL 아카이브 + PITR | `archive_timeout`(60 s) + 복사 지연, 아카이브가 별도 저장소일 때만 호스트 유실 보호 | 위 표의 복원 시간(기준 이후 WAL 길이에 비례하는 재생 포함) | 훈련의 아카이브는 같은 VM 볼륨이라 논리 오류(사고 직전 복원)만 증명, n = 1 |
| 동기 복제 | 0(이론) | 승격 수 초(이론) | 설계상 제외(단일 호스트 범위 밖, 이론값만 제시·수치 주장 없음) |

### 정정 경로: break-glass와 역분개 시제품

- 정정 경로 2가지 중 앞의 것만 출시
- break-glass(출시): 소유 계정이 한 트랜잭션에서 `ALTER TABLE ... DISABLE TRIGGER`, 수정, `ENABLE TRIGGER`
- 시험: `SettlementLedgerGuardIntegrationTest.ownerCorrectsAnEntryInOneTransactionAndTheGuardIsBackAfterCommit`
- 확인: 항목 2건·분개 스냅샷 수정, 트리거 2개 재점등(`tgenabled = O`), 같은 항목 `UPDATE` 재거절, 점검 0건
- H8 SQL 훈련: 같은 절차로 위반 분개 정정
- 한계: 정정 이력 DB 미기록, `DISABLE TRIGGER`가 `SHARE ROW EXCLUSIVE` 획득 → commit까지 쓰기 대기
- 역분개 분개(미출시): V7 스키마 시제품, 원 분개 항목 방향 반전 분개를 같은 transaction에 삽입
- 결과 (a): 현재 스키마는 정정 분개 거절(`settlement_journal_owner_xor`가 capture, checkout, 환불, 지급 넷 고정)
- 결과 (b): `reverses_journal_id` 열 + CHECK 2개(`owner_xor`, `settlement_entry_account_side`의 `PLATFORM_FEE` 방향) 변경 시 삽입 성공, 균형 트리거 통과
- 결과 (c): 순잔액 0(`PLATFORM_FEE`/`PSP_CLEARING`/`SELLER_PAYABLE`/`SELLER_RESERVE`), 점검 9개 0건
- 결과 (d): 명세 capture 분기(`source_refund_id`/`checkout_id`/`source_payout_id` 모두 NULL)가 정정 분개를 capture로 계산
- 증상: `captured` 10,000 대신 20,000
- 필요 변경: 스키마 + 명세 질의 2곳(`sellerStatementRows`, `sellerStatementTotals`) + 점검 질의 + 운영자 API
- 결론: 이번 범위(DB 가드) 초과, 재검토 조건은 결정 절

### 사전 등록 규칙 평가

| # | 판정 | 근거 |
|---|---|---|
| H1 | 참 | 분개 7, 항목 29에서 9개 0, 제한 역할 157시점 중 155개 0, 2개는 합성 데이터 1건 |
| H1n | 참 | 주입 9종 의도 점검 포착, 기준선 0 |
| H2 | 반증 | 5종 중 분개 없는 항목 INSERT는 V1 외래 키 거절(나머지 4종 성공) |
| H3a | 참 | 거절 6종, 거짓 거절 0, 기존 시험은 삭제 3곳 외 `SettlementDbFailureAtomicityIntegrationTest` 3개 수정 |
| H3b | 참 | 불균형·항목 없는 분개 거절, 거짓 거절 0 |
| H3c | 참(측정 전) | V1 외래 키 기존재 |
| H4 | 참(세 칸, 암 5종 p50 ≤ 25%·≤ 0.3 ms, A6 +10.1%/+6.6%/-2.7%) | 비용 절 |
| H5 | 참 | 역할 시험 3개 통과, 12문장 42501, 기존 13클래스 157시험 0 실패, 시점 2개 위반 |
| H6 | 참 | Flyway 전용 연결 3 s 마이그레이션 성공(앱 `statement_timeout` 1.5 s), n = 1 |
| H7 | 참 | 덤프/PITR 복원 항목 해시 일치 True, 행 수/해시 일치, 점검 0건 |
| H8 | 참 | 위반 데이터 V7 적용 성공, 사전 점검 위반 지목 |
| H9 | 참 | `PLATFORM_FEE` `DEBIT` 거절 |

### 해석

- **핵심: "지금 깨짐"이 아니라 "깨져도 모름"**
- 현재 스키마: 항목 수정, 삭제, `TRUNCATE`, 불균형 commit 수용(H2)
- 서비스 흐름 데이터: 위반 0(H1, 분개 7건 점검 9개 0)
- 제한 역할 기존 시험 점검: 위반은 시험 도우미 합성 데이터 2건뿐
- 실제 버그: 미발견
- 가드 성격: 미래 버그·수동 SQL 대비 보험
- **추가 전용(A1)은 무비용에 가까움**: INSERT에서 트리거 함수 미호출(`pg_stat_user_functions` 부재)
- 측정 차이: +0.1%(+0.001 ms), -5.9%(-0.053 ms), -11.1%(-0.074 ms) → 잡음 범위
- **균형 지연 트리거 비용 = 호출 수 × 호출당 인덱스 1회**
- V7(A6) p50: W1 0.452 ms(+10.1%, +0.042 ms), 처리량 -7.2%
- W12 0.972 ms(+6.6%, +0.060 ms), 처리량 +13.0%
- W1 c=4 0.650 ms(-2.7%, -0.018 ms), 처리량 +2.7%
- 판정: 임계(≤ 25%, ≤ 0.3 ms) 이내(`가드 비용` 판정 표), WAL 레코드 암 무관 동일
- **A4만으로 부족, A3 필요 사례(변이 M4)**: commit된 분개에 후속 항목 추가로 불균형
- 반대: A3만으로 항목 없는 분개 차단 불가(변이 M3) → 둘 다 유지
- **예상 밖**: 지연 균형이 분개·항목 동일 transaction 강제 → 원시 SQL autocommit 도우미 3개 실패(서비스 흐름 무영향)
- 후속: 도우미 수정
- **역할 분리는 코드 변경 없이 가능**: 런타임 역할 DML만으로 앱 완전 동작(역할 시험 3개, 기존 157개 중 시험 안 DDL 외 0 실패)
- Flyway: `spring.flyway.url/user/password`로 소유 계정 사용(EXP-109 R1 해법)
- 한계: 소유 계정 `DISABLE TRIGGER` 차단 불가 → break-glass는 소유 계정 권한
- **복원은 절차로 증명**: 덤프와 PITR 모두 항목 해시와 점검 일치
- 시간/RPO/RTO는 `백업·복원 훈련` 표
- 한계: 같은 VM 아카이브는 호스트 유실 보호 미증명

## 결정 (ADR-0100, D-179)

1. V7(추가 전용 + 분개·항목 지연 균형) **기본 켜짐** 출시
   - 근거: H3(거절, 거짓 거절 0), H4(임계 이내), 기존 시험 통과
   - 추가 근거: 변이 9/10(첫 실행), 롤백 스크립트·시험
2. 불변식 점검·Micrometer 게이지 **옵트인**(기본 꺼짐) 출시
   - 점검 시간(22.2만 분개, n = 5) 중앙값 2.1 s
3. 런타임 역할 분리: 스크립트·시험 출시, **활성화는 배포 결정**(옵트인)
4. 정정: break-glass, **역분개 분개 미도입**(시제품 증거)
5. 백업과 복원: 절차·목표 표, 가정 목표 RPO ≤ 24 h(야간 `pg_dump`)
   - RTO ≤ 30분(22.2만 분개 복원 2.41 s 여유), WAL 아카이브 미도입·재검토 조건 등재

- 롤백(V7): 소유 계정으로 `scripts/db/rollback/V7__undo_settlement_ledger_guards.sql`
- 시험·변이 M9가 스크립트 보호
- 적용 순서/정정/역할/복원 절차: `docs/operations-guide.md`의 "원장 무결성, 런타임 역할, 백업과 복원" 절

재검토 조건(숫자 또는 사건):

| 대상 | 조건 |
|---|---|
| V7 비용 | 분개 INSERT p50이 25% 또는 0.3 ms 초과, 분개당 항목 50개 초과 → A3 제거·A4 유지 |
| 불균형 버그 영향 | 균형 위반으로 정산 transaction 롤백, `payment_recovery_job` `NEEDS_REVIEW` 상승 1회 이상 → 원인 수정·ADR 위험 갱신 |
| 점검 | 운영 위반 1건 이상 또는 점검 시간 15 s 초과(30 s의 50%) → 재결정 |
| 정정 | break-glass 분기당 1회 이상 → 역분개 기능 설계(스키마/명세 질의 2곳/점검/API) |
| 역할 분리 | 앱 외부 입력 SQL 조립 경로 또는 DB 접속 운영자 2명 이상 → 기본 켜짐 전환 |
| 백업 | PayPal live 시작 전 또는 분개 200만건 초과 → 복원 시간 재산정, 백업 방식 재결정 |

- 점검 현황: 합성 22.2만 분개 2.1 s
- 백업 재검토 대상: WAL 아카이브, pgBackRest

## 한계

- 단일 호스트(Apple Silicon, Colima VM, 다른 에이전트 공유)
- 비용: pgbench SQL 모양 재현, 앱 전체 경로(HTTP, 판매자 잠금 경합, Hikari) 아님
- 지연 절댓값 맥락용, 결론은 상대 증가·건수
- 비용 표: 깨끗한 행만 포함(전후 load1 ≤ 12, 다른 라벨 컨테이너 없음)
- 처음 90행 중 80행은 다른 에이전트 스택 중첩으로 오염 제외, 잠금 구간 재충전
- 칸마다 n 표기
- 합성 원장: 실제 분포 아님(총액 10,000~14,900원/판매자 200명/분개당 항목 4개)
- 점검 시간: 크기 2점(2.2천, 22.2만 분개)만 존재, 선형성은 `추가 검증`(#714, 3점 이상 크기)
- 복원 훈련 WAL 아카이브: 같은 VM Docker 볼륨
- 증명 범위: 절차, 시간, 논리 오류 직전 복원
- 미증명: 호스트·디스크 유실 보호
- 전제: 별도 저장소 아카이브
- PayPal 대조 절차: 기존 복구 상태·대사 기능 기반 제안, 실제 대조 미실시(Live gate LG-1, D-170)
- `운영 게이트`: 지급이 복원 시각 전후에 걸친 경우 PayPal 쪽 멱등 동작(Live gate LG-1)
- 소유 계정: 전 시험 슈퍼유저(Testcontainers 기본)
- 미시험: 운영 비슈퍼유저 소유 계정의 V7 적용(`CREATE FUNCTION`, `CREATE TRIGGER`)
- 미시험: `ALTER TABLE ... DISABLE TRIGGER`(테이블 소유자)
- `compose.yaml` 앱 기동 역할 분리 미실시
- 설정 문서화: Testcontainers 구성과 같은 환경 변수
- 범위 밖: 이벤트 소싱, 외부 원장 서비스(TigerBeetle 등), 동기 복제
- 동기 복제 RPO 0: 설계상 제외(단일 호스트 범위 밖, 이론값만 제시·수치 주장 없음)

## 주장 표

| 주장 | 확신도 | 근거 |
|---|---|---|
| 현재(V6) 스키마는 항목 수정, 삭제, 불균형 commit, `TRUNCATE` 미거절 | confirmed(문장당 n = 1, 결정적) | 현재 스키마(A0) 절 |
| 분개 없는 항목은 V1 외래 키가 이미 거절(사전 등록 반대 서술은 오류) | confirmed(n = 1) | 사전 등록 정정 |
| 서비스 흐름 원장(분개 7, 항목 29)은 점검 9개 충족 | confirmed(n = 1 데이터 집합, 흐름 6종) | 불변식 점검 절 |
| 주입 위반 9종 모두 의도한 점검 포착 | confirmed(9/9) | 불변식 점검 절 |
| V7은 수정, 삭제, `TRUNCATE`, 불균형 commit 거절, 정상 흐름 통과 | confirmed(시험 8개, 기존 128개 0 실패, 변이 9/10 첫 실행) | V7 가드 절 |
| V7 비용 임계 이내(A6 p50: W1 +10.1%, W12 +6.6%, c=4 -2.7%) | local-only(단일 호스트, 칸마다 깨끗한 n 참조) | 가드 비용 절 |
| 제한 런타임 역할로 앱 완전 동작, 원장 수정·DDL 거절 | confirmed(시험 3개 + 기존 157개, 시험 안 DDL만 소유 연결) | 역할 분리 절 |
| Flyway 전용 연결은 앱 URL 옵션 미상속 | confirmed(n = 1, 결정적) | 역할 분리 절 |
| 덤프/PITR 복원 뒤 항목 해시/점검 일치 | confirmed(각 n = 1) | 백업·복원 절 |
| RPO ≤ 60 s(`archive_timeout`), RTO(복원 자체) 표 값 | local-only(같은 VM 볼륨, n = 1) | 백업·복원 절 |
| 복원 뒤 PayPal 대조 절차의 실제 데이터 정합 | not confirmed(Live gate LG-1, 문서·기존 상태 기반 제안) | 운영 가이드 |
| 역분개 정정 분개 DB 가능 | confirmed(SQL 시제품)/미출시(명세 질의가 capture로 계산) | 정정 경로 절 |
| 합성 22.2만 분개 점검 2.1 s | local-only(합성 분포, 크기 2점) | 백업·복원 절 |

## 삭제한 파일의 내용

- 구동 파일: 1회성, 저장소 미등재(`experiment-artifacts`), 이력에도 부재(미커밋)
- 아래: 재현에 필요한 전부
- 저장소 등재분: 운영 파일(`V7`, `ledger-audit.sql`, `runtime-role.sql`, 롤백 스크립트)
- 등재 시험: `SettlementLedger*IntegrationTest`, `LedgerAuditMetricsIntegrationTest`

### 비용 측정 구동기(`bench`)

- 템플릿 DB `tpl`: 컨테이너 하나(`postgres:18.6`)에 V1~V6 적용
- run마다 `CREATE DATABASE <암> TEMPLATE tpl` → 암 DDL 적용
- A1: 함수 `reject_settlement_ledger_mutation()`, 세 테이블 행 트리거(`BEFORE DELETE OR UPDATE`)·문 트리거(`BEFORE TRUNCATE`) 6개
- A3: 함수 `assert_settlement_journal_balanced()`, `settlement_entry`의 `AFTER INSERT ... DEFERRABLE INITIALLY DEFERRED` 제약 트리거
- A4: 같은 함수, `settlement_journal`의 같은 제약 트리거
- A5 = A1 + A4, A6 = A1 + A3 + A4
- run 절차: `CHECKPOINT`, 3 s 예열(`pgbench -n -f <워크로드> -c C -j C -T 3`), `CHECKPOINT`, `pg_current_wal_lsn()` 기록
- 본 측정: `pgbench -n -f <워크로드> -c C -j C -T <T> -l --log-prefix`(컨테이너 안) → `pg_current_wal_lsn()` 기록
- 지표: 처리량 = 로그 줄 수 ÷ T, p50/p95 = 로그 3번째 열(μs) 백분위, 분개당 WAL = `pg_wal_lsn_diff` ÷ 줄 수
- 암 순서: run마다 시드 고정 난수 혼합
- 잠금 기록: run 직전·직후 `measure-lock.sh status`(load1, 다른 라벨 컨테이너)
- 초기 run 1~5(T = 12 s, 예열 3 s): 다른 라벨 스택 중첩, 깨끗한 10행만 유지
- 잠금 구간 run 6부터: T = 6 s, 예열 2 s
- 보충: W1(c = 1) run 30~33, W12(c = 1) run 40~41(잠금 구간 앞부분 오염)
- 깨끗한 run 기준: 전후 load1 ≤ 12, 다른 라벨 컨테이너 부재
- W1 한 transaction: `BEGIN; INSERT INTO settlement_journal (source_order_id, source_attempt_id, seller_id, currency, gross_amount_won, recorded_at, fee_amount_won, reserve_amount_won, fee_rate_bps, reserve_rate_bps) VALUES (gen_random_uuid(), gen_random_uuid(), <판매자>, 'KRW', 10000, now(), 1000, 1000, 1000, 1000) RETURNING journal_id \gset`
- W1 이어서: `settlement_entry` 4건 INSERT, `COMMIT;`
- W1 항목 4건: `PSP_CLEARING` 차변 10000, `SELLER_PAYABLE` 대변 8000, `PLATFORM_FEE` 대변 1000, `SELLER_RESERVE` 대변 1000
- W12: 총액 30000 분개 1건 + 판매자 3명 × 4건(항목 12건)
- WAL 고정 건수: `CHECKPOINT` 뒤 `pgbench -n -f <워크로드> -c 1 -j 1 -t 10000`(W12 5000)
- WAL 측정: 시작 LSN과 끝 LSN 사이 `pg_get_wal_stats`(`CREATE EXTENSION pg_walinspect`)로 레코드 수/크기/FPI 크기를 분개 수로 나눔
- 초기 `pg_stat_wal` 방식 폐기: autovacuum 등 다른 WAL 혼입, run마다 레코드 수 변동(A6 한 run 분개당 33.9)

### 합성 원장 생성기(`gen_ledger.sql`)와 복원 훈련

- 판매자 200명, capture 분개 N건
- 항목 4개: W1 분배, 총액 10,000 + (g mod 50) × 100원/수수료/보류 10%
- 환불: 10번째마다 1건(2,000원/예약 `POSTED`/항목 2개: `PSP_CLEARING` 대변, `SELLER_PAYABLE` 차변)
- 지급: N/100건 확정 + 지급 분개(항목 4개: 환율 반올림 5, 제공자 수수료 12)
- 순서: V6 스키마 적재 → V7 적용(서로 다른 문장 commit 시 지연 균형 트리거 거절)
- N = 200,000
- 결과: 분개 222,000건, 항목 약 848,000건
- 덤프: `pg_dump -U atlas -Fc -f drill.dump drill`
- 복원: `pg_restore -U atlas -d restored -j 1|4 --no-owner drill.dump`
- 복원 뒤: `ledger-audit.sql`
- PITR 설정: `archive_mode=on`, `archive_command='test ! -f /archive/%f && cp %p /archive/%f'`, `archive_timeout=60`
- 기준: 합성 데이터 적재·V7 적용 → `pg_basebackup -D /base/data -Fp -X stream -c fast`
- 기준 이후: `pgbench`(W1, c=2, 10 s)로 분개 추가, 기준 시각·행 수 기록
- 사고: 3 s 뒤 `SET LOCAL session_replication_role = replica; DELETE FROM settlement_entry WHERE account_code = 'PLATFORM_FEE' AND amount_won = 1000;`
- 아카이브: `pg_switch_wal()` → 서버 정지
- 복원: 베이스 백업 사본 + `recovery.signal`, `restore_command = 'cp /archive/%f %p'`, `recovery_target_time = '<기준 시각>'`, `recovery_target_action = 'promote'`
- 측정: 새 컨테이너 시작 → 승격(`pg_is_in_recovery()` 거짓)까지 시간

### 기타 일회성 구동

- 변이 구동기: 표의 변이 10개 적용, `fullcheck.sh`로 대상 시험 클래스 실행, 실패 시험 기록, 파일 복원
- 제한 역할 실행기: 기존 시험 클래스 13개의 `spring.datasource.username/password`를 런타임 역할로, `spring.flyway.url/user/password`를 소유 계정으로 변경
- 속성 등록 직전·첫 시험 전 `runtime-role.sql` 실행(회수 적용)
- 시험마다 종료 후 `ledger-audit.sql` 실행, 위반 건수 출력(저장소 밖 작업 사본 한정 패치)
- 원장 비우기 시험 3곳: 슈퍼유저 연결 `session_replication_role = replica` 동일 방식
- 트리거 함수 통계(`trackfn`): A6 DB에 `ALTER DATABASE ... SET track_functions = 'all'`, W1·W12를 `-c 1 -t 20000`으로 실행
- 판독: `pg_stat_user_functions`(호출 수, 총 시간, 호출당 시간), 항목 4개 분개 균형 점검 SELECT의 `EXPLAIN (ANALYZE, BUFFERS)`
- 위반 데이터 적용 훈련(H8): 합성 원장(N = 2,000) + 위반 2건
- 순서: 사전 점검/V7 적용/수정 시도/새 불균형 분개/break-glass 정정/정정 뒤 점검
- 정정 분개 시제품(`rev`): V7 스키마 + `reverses_journal_id uuid UNIQUE REFERENCES settlement_journal` 열
- 시제품 변경: `settlement_journal_owner_xor`·`settlement_entry_account_side` CHECK 완화, 원 분개 항목 방향 반전 분개를 같은 transaction에 삽입

## 검증 상태

- 스키마 가드 / 역할 분리: `측정` — V7 시험 8개, 기존 128개 0 실패, 변이 9/10
- 가드 비용: `측정` — A6 p50 W1 +10.1%, W12 +6.6%, c=4 -2.7%(단일 호스트)
- 백업 / 복원: `측정` — 덤프와 PITR 복원 각 n=1, RPO ≤ 60 s
- 호스트 및 디스크 유실, 동기 복제 RPO/RTO: `설계상 제외` — 단일 호스트와 같은 VM 볼륨, 동기 복제는 범위 밖 이론값만 제시
- 복원 뒤 PayPal 대조: `운영 게이트` — Live gate LG-1, 실제 대조 자격과 승인 요건
