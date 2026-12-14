# ADR-0100: 원장 추가 전용·균형 가드와 옵트인 점검

- 상태: Accepted(사용자 승인 전 에이전트 제안; 승인 여부는 확인하지 못함, 결정 로그 D-179, `운영 게이트`)
- 날짜: 2026-11-27
- 관련 결정: [ADR-0052](ADR-0052-settlement-fee-reserve-payout.md)(수수료, 보류, 지급 원장)
- 관련 결정: [ADR-0099](ADR-0099-location-call-bulkhead-opt-in.md)(옵트인 기본값 규칙), D-170(Live gate LG-1)
- 근거: [EXP-111](../../03-experiments/EXP-111-ledger-integrity-durability.md), 이슈 [#714](https://github.com/Neo1228/ATLAS/issues/714), [EXP-109](../../03-experiments/EXP-109-resilience-reapproach.md) 후속 R1

## 문제

- 원장(`settlement_journal`/`settlement_entry`/`settlement_seller_allocation`): DB의 항목 수정, 삭제, `TRUNCATE`, 차변≠대변 분개 commit 오류 없는 수용
  - EXP-111 H2: 문장 5종 중 4종 성공, 분개 없는 항목만 V1 외래 키 거절
- 앱과 마이그레이션의 단일 계정 사용: 앱 침해 시 같은 동작 가능, 위반 점검과 백업, 복원 절차 부재
- 실제 서비스 흐름 데이터의 위반: 0건(H1)
- 문제의 성격: 현재 깨진 데이터가 아니라, 위반의 무탐지와 무차단 구조

## 결정

1. **마이그레이션 V7 기본 켜짐 출시**
   - 세 원장 테이블의 `UPDATE`, `DELETE`, `TRUNCATE`: 트리거 거절(V1 PayPal 보고서 reject 트리거와 같은 패턴)
   - 분개 트랜잭션 commit: 항목 1건 이상, 차변 합 = 대변 합(`DEFERRABLE INITIALLY DEFERRED` 제약 트리거: 분개 INSERT 1개, 항목 INSERT 1개)
   - 기존 행: 미검사
2. **불변식 점검 옵트인 출시**
   - `ledger-audit.sql`(읽기 전용 9개 점검), 앱이 `atlas.settlement.ledger-audit.enabled=true`(기본 `false`)일 때 주기(기본 `PT1H`) 실행, `settlement.ledger.audit.violations{check}` 게이지 노출
   - 같은 파일: 운영자 `psql -f` 사용
3. **런타임 역할 분리: 스크립트와 시험 출시, 기본 off 유지(옵트인으로 켜짐)**
   - `scripts/db/runtime-role.sql`: DML만 가진 `atlas_runtime` 생성, Flyway는 `spring.flyway.url/user/password` 소유 계정으로 실행
   - 코드 변경과 새 설정 키: 부재
4. **정정: 소유 계정 break-glass(한 트랜잭션 내 트리거 off, 수정, on), 역분개 분개 미생성**
   - 절차와 시험 보유, 근거 EXP-111 시제품
5. **백업, 복원: 절차와 목표 표 문서화, 자동화 미적용**
   - RPO/RTO: `✓ 결정(가정)`

- 기본값 규칙
  - V7: 유효 쓰기 통과, 무효 쓰기(수정, 삭제, 불균형)만 거절
  - 동작 변경: 서비스 흐름 아닌 위반 한정(H1, H3: 서비스 흐름 거짓 거절 0)
  - 점검: 원장 전체 판독 비용, 기본 꺼짐
  - 역할 분리: 배포 구성(계정, 비밀) 필요, 옵트인

## 근거(EXP-111, 단일 호스트, PostgreSQL 18.6)

| 측정 | 값 |
|---|---|
| 현재 스키마가 받아들이는 위반(H2) | 수정, 삭제, 불균형 commit, `TRUNCATE` 4종 성공(n = 1), 분개 없는 항목만 V1 외래 키 거절 |
| 서비스 흐름 데이터 점검(H1, H1n) | 분개 7, 항목 29에서 점검 9개 모두 0, 주입 9종 9/9 검출 |
| V7 거절(H3) | 시험 8개 통과: 6종 문장 거절, 불균형과 항목 없는 분개 commit 거절, 거짓 거절 0 |
| V7 비용(H4, 깨끗한 run, 단일 호스트) | W1 +10.1%(+0.042 ms), W12 +6.6%(+0.060 ms), c = 4 -2.7% |
| 변이(시험의 가드 보호) | 10개 중 첫 실행 9개 사망, 생존 1개(M8)는 시험 보강 뒤 사망 |
| 런타임 역할(H5, H6) | 시험 3개 통과, 12문장 42501, Flyway 전용 연결의 URL `statement_timeout` 미상속 |
| 복원(H7) | 덤프 `pg_restore -j 4` 2.41 s, 덤프 65 MB, PITR 승격 4.21 s, 점검 2.1 s |
| 위험 | 균형 위반 버그: 정산 transaction 전체 rollback(이전 조용한 commit), `NEEDS_REVIEW` 상향 |

- V7 시험 도우미 수정: 삭제 3곳, 분개 우선 commit 3개
- 기존 시험 128개: 실패 0
- 기존 시험 157개 중 시험 내 DDL만 소유 연결 대상
- V7 비용 상세: p50 증가 기준, c = 4 증가폭 -0.018 ms, 호출당 `pg_stat_user_functions` 값은 EXP-111, WAL 레코드 암과 무관
- 복원 상세: 항목 해시 일치 True
- 위험 상세: 기존 시험 `settlementFailureRollsBack...`가 같은 롤백 경로 확인

## 대안과 기각 사유

| 대안 | 기각, 채택 이유 |
|---|---|
| 미조치(현재) | 기각. 수정, 삭제, 불균형 commit의 DB 수용(H2), 탐지 수단 부재 |
| 주기 점검만(탐지 전용) | 단독 기각. 쓰기 비용 0, 거절 부재로 위반 잔존. 가드와 이중 겹으로 옵트인 채택 |
| 역할 분리(REVOKE)만 | 단독 기각. 소유 계정 수정 가능, 앱 소유 계정 구성에 보호 부재. V7과 이중 방어 채택 |
| 추가 전용 트리거만 | 단독 기각. 소유자의 `DISABLE TRIGGER` 우회(의도한 break-glass), 불균형 미차단. 역할 분리가 폐쇄 |
| 분개 단위 균형 트리거(A4)만 | 기각. commit된 균형 분개에 후속 항목 추가 시 불균형 미차단(변이 M4). 항목 트리거(A3) 병행 |
| 역분개 분개 기능 | 보류. 스키마, 명세 질의 2곳, 점검, 운영자 API 동시 변경 필요 |
| 이벤트 소싱, 외부 원장 서비스 | 범위 밖. 별도 시스템 도입, 단일 PostgreSQL 결정과 충돌 |
| 동기 복제, HA | `설계상 제외`. RPO 0 미주장, 단일 호스트 범위 |
| pgBackRest, WAL-G | `pg_basebackup` + `archive_command`로 절차와 복원 시간 증명. 도구 도입은 분개 200만건 재검토에서 비용 비교 |

- 주기 점검의 H1n 주입: 전부 `session_replication_role = replica` 우회, 소유 계정 우회 위반 포착
- 역할 분리 대상: 소유 계정(Flyway, 운영자)
- 분개 단위 균형 트리거의 비용: 근거 절 표
- 역분개 시제품: 명세 합계의 정정 분개 capture 계수(20,000 대 10,000) 확인, 재검토 조건 포함

## 롤백

- V7: `scripts/db/rollback/V7__undo_settlement_ledger_guards.sql` 소유 계정 실행(트리거 8개와 함수 2개 삭제, 데이터 미변경, 마지막 줄이 `flyway_schema_history` V7 행 삭제)
  - 시험 `documentedRollbackScriptRestoresThePreV7Behavior`: 실행 뒤 수정과 불균형 commit 재가능 확인
  - 변이 M9: 스크립트 한 줄 누락 시 시험 실패
  - 앱 V7 이전 이미지 복귀 시: Flyway 11 기본 `ignoreMigrationPatterns=*:future`가 V7 이력을 경고로 간주
- 점검: `ATLAS_SETTLEMENT_LEDGER_AUDIT_ENABLED=false`(기본)
- 역할 분리: 앱 계정의 소유 계정 복귀, `SPRING_FLYWAY_*` 삭제, `DROP OWNED BY atlas_runtime; DROP ROLE atlas_runtime;`

## 재검토 조건

| 대상 | 조건 |
|---|---|
| V7 비용 | 운영 p50 25% 또는 0.3 ms 초과 증가, 항목 50개 초과 흐름 → A3 제거, A4만 유지 |
| 불균형 버그의 영향 | 정산 transaction rollback, `payment_recovery_job`의 `NEEDS_REVIEW` 상향 1회 이상 → 원인 수정, 위험 항목 갱신 |
| 점검 | 운영 위반 1건 이상, 점검 15 s 초과 → 주기와 증분 점검 재결정 |
| 정정 | break-glass 분기당 1회 이상 → 역분개 기능 설계 |
| 역할 분리 | 앱의 외부 입력 SQL 조립 경로, DB 접속 운영자 2명 이상 → 기본 켜짐 전환 |
| 백업 | PayPal live 결제 전, 분개 200만건 초과 → 복원 시간과 pgBackRest 재검토 |

- 점검 한도: `statement_timeout` 30 s의 50% = 15 s, 현재 합성 22.2만 분개 2.1 s
- 역분개 기능 범위: 스키마, 명세 질의 2곳, 점검, 운영자 API
- 백업 도구: WAL 아카이브와 pgBackRest

## 검증 상태

- 스키마 가드 / 역할 분리: `측정`(EXP-111, V7 시험 8개, 기존 128개 0 실패, 변이 9/10)
- 가드 비용: `측정`(EXP-111, A6 p50 W1 +10.1%, W12 +6.6%, c=4 -2.7%)
- 동기 복제, HA, RPO: `설계상 제외`(단일 호스트, RPO 0 미주장)
- 복원 뒤 PayPal 대조: `운영 게이트`(Live gate LG-1, 실제 대조 자격)
- 사용자 승인: `운영 게이트`(제안 단계)
