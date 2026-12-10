# ADR-0166: 온라인 마이그레이션 잠금 안전성 — 직접 lint 채택, 트랜잭션 밖 실행, NOT VALID/VALIDATE

- 상태: Accepted
- 날짜: 2026-12-10
- 관련 결정: [ADR-0058](ADR-0058-distributed-fulfillment-stage-one-baseline.md), [ADR-0100](ADR-0100-settlement-ledger-guards.md), [ADR-0116](ADR-0116-chargeback-credit-back-refund-race-and-dispute-hold-read-cost.md)
- 근거: [EXP-188](../../03-experiments/EXP-188-online-migration-lock-safety.md)
- 추적: [Issue #1233](https://github.com/Neo1228/ATLAS/issues/1233)

## 문제

| 항목 | 측정 전 상태 |
|---|---|
| V39 사고 | `CREATE INDEX`를 `CONCURRENTLY` 없이 Flyway 트랜잭션 안에서 실행, 작은 표라 증상 0건 |
| 번호 충돌 사고 | 두 PR이 같은 Flyway 번호를 받아 병합 뒤 CI 실패(ADR-0058의 V62~V74 재번호와 같은 부류) |
| CI 검사 | 마이그레이션이 트래픽을 막는지 판정하는 검사 0건, 기준 문서 0건 |
| 실측 결과 | V14 46.2s 동안 `product` 읽기·쓰기 전부 차단, V4 5.2~10.5s, V33 0.69s. V10은 부하 아래에서 2 run 모두 교착(40P01)으로 실패 |
| CONCURRENTLY | Flyway 11.20.3 기본 트랜잭션 advisory lock 아래에서 `CREATE INDEX CONCURRENTLY`가 30초 넘게 정지(virtualxid 대기) |

## 결정

1. **직접 작성 lint 채택**(`scripts/db/migration-lint.py`, backend-ci `migration-lint` job)
   - 규칙: `create-index`, `add-constraint`, `add-unique`, `alter-column-type`, `add-column-rewrite`, `set-not-null`, `bulk-dml`, `multi-table-lock`, `validate-same-tx`, `concurrency-config`, `mixed-concurrently`, Flyway 번호(중복, 기준 브랜치 최댓값보다 작음, 열린 PR의 같은 번호)
   - 허용 주석: `-- migration-lint: allow <규칙> -- <사유>`(사유 필수)
   - squawk 기각. 기본 실행 33파일 1,260건으로 오탐 다수, V21 bulk DML 누락, Flyway 번호와 열린 PR 미지원(측정: squawk 27파일 대 직접 lint 21파일, V21만 차집합)
2. **Flyway `postgresql.transactional-lock: false`**
   - 근거: 기본값에서 `CREATE INDEX CONCURRENTLY` 파일이 30초 뒤에도 virtualxid 대기. false에서 같은 파일 2초 종료(팔 A1/B1 대 A2/B2)
   - 세션 advisory lock도 migrate 동안 유지되어 다중 인스턴스 기동 직렬화는 그대로
   - 고정: `FlywayConcurrentMigrationIntegrationTest`가 `application.yml` 값을 읽어 30초 안에 migrate가 끝나고 인덱스가 valid인지 확인
3. **CONCURRENTLY 파일은 파일 하나에 문장 하나**
   - Flyway 11.20.3은 `CONCURRENTLY` 문장을 트랜잭션 밖에서 실행. 같은 파일에 다른 문장이 있으면 `Detected both transactional and non-transactional statements`(25001)로 거부
   - `.sql.conf`의 `executeInTransaction=false` 불필요(측정: conf 유무 차이 0)
   - lint `mixed-concurrently`가 혼합 파일 차단
4. **제약은 `NOT VALID` + 별도 마이그레이션의 `VALIDATE`**
   - 측정: `ADD CONSTRAINT CHECK` 281ms/5 op → `NOT VALID` + 다음 트랜잭션 `VALIDATE` 14ms/0 op
   - 같은 파일(트랜잭션) 안의 `VALIDATE`는 `ACCESS EXCLUSIVE` 연장(151ms, 원본의 54%). 이득 일부 잔존하나 계획에서 제외. lint `validate-same-tx`가 같은 파일 조합을 경고
   - `SET NOT NULL`은 검증된 `CHECK (col IS NOT NULL)`이 있으면 scan 생략(296ms/5 op → 8ms/0 op). PG18 `ADD CONSTRAINT ... NOT NULL ... NOT VALID`도 7ms/0 op
5. **`lock_timeout` 가드**
   - DDL은 긴 읽기 뒤에서 13.18s 대기, 그 표의 후속 질의 781건 적체. 세션 `lock_timeout=2s`, 파일 첫 줄 `SET LOCAL lock_timeout`, Flyway `initSql` 모두 1.95~1.98s에 55P03으로 중단, 차단 112건으로 감소
   - 마이그레이션 연결에 `lock_timeout` 설정. `statement_timeout=30000`(앱 URL 기본값)은 46초짜리 V14를 31.9s에 취소해 마이그레이션 영구 실패 — 긴 마이그레이션은 statement_timeout 상향 또는 분할
6. **V10 교착은 전진 수정만**
   - V10은 `settlement_seller_allocation` 선잠금, `settlement_entry` 후잠금. 앱 원장 트랜잭션 순서(entry → item → allocation)와 반대라 교착이 결정적
   - 재정렬 변형은 교착 0건, 12,290ms(원본 무부하 11.8초와 같은 시간대)
   - 이미 적용된 V10 수정 금지(이력, 체크섬). 새 파일은 앱 잠금 순서 준수, V10 재실행 상황(신규 환경, 복원)은 부하 정지 창에서 실행. lint `multi-table-lock`이 같은 모양을 경고

## 대안과 trade-off

| 대안 | 판단 |
|---|---|
| squawk 도입 | 핵심 규칙은 겹치지만 V21 bulk DML 누락, Flyway 번호 불가, 기본 오탐 1,260건. CI 비용은 직접 lint 쪽이 낮은 값(0.28s 대 1.0s) |
| 체크리스트만 | PR마다 사람이 판정, 번호 충돌은 병합 뒤에 발견 |
| `ALTER TABLE`을 전부 수동 승인 | 차단 시간과 잠금 순서 자동 차단 0건, 승인 판단 근거 미기록 |
| V10 재작성 마이그레이션 | 기존 환경 효과 0건. 신규 환경에서만 유효, 그 환경은 재구성 시 순서 변경 |
| `.sql.conf` executeInTransaction=false | 불필요(측정). 파일을 나누는 규칙으로 대체 |
| 마이그레이션 전용 무중단 도구(pgroll 등) | 범위 밖. 재검토 조건 참조 |

## 측정

- V14: exec 46,175ms, 최대 읽기 46,192ms, 쓰기 46,286ms, 임계 초과 1,863 op, `product` AE 46,169ms
- V4: exec 5,161ms(A3)/10,537ms(A1), 읽기≈쓰기(5,118/5,124, 10,527/10,579)
- V20: 읽기 39ms, 쓰기 1,431ms. V20 모양 `CONCURRENTLY`: 읽기 10ms, 쓰기 21ms, 빌드 1.07배
- V33: exec 688ms, AE 701ms(실행 시간의 102%), 읽기 675ms·쓰기 664ms
- V22: 281ms/5 op → NOT VALID 별도 14ms/0 op
- V10: 교착 2 run, 재시도 29회 동일, 재정렬 0건
- 실행 환경, 게이트, n은 [EXP-188](../../03-experiments/EXP-188-online-migration-lock-safety.md) 결과 절

## 결과

- backend-ci `migration-lint` job이 PR마다 실행(`--base HEAD^1 --open-prs`). 병합된 V1~V40 감사에서 23파일 61건
- lint 단위 테스트 38건 통과, `FlywayConcurrentMigrationIntegrationTest`로 설정 고정
- 남은 위험: lint는 정적 판정이라 실제 행 수와 인덱스 크기 미반영. `multi-table-lock`은 경고 수준, V10 외 교착 시험 0건

## 재검토 조건

- Flyway 13 계열로 올릴 때: advisory lock 기본값과 `CONCURRENTLY` 실행 방식 재측정
- PostgreSQL 주 버전을 올릴 때: `ADD CONSTRAINT ... NOT NULL ... NOT VALID`, fast default, `CREATE INDEX CONCURRENTLY` 대기 동작 재측정
- lint 오탐이 PR 5건 중 1건을 넘거나 `-- migration-lint: allow`가 10건을 넘을 때: 규칙 또는 도구 재검토
- 마이그레이션 파일이 50줄을 넘거나 표 1,000만행 이상에서 V33급 파일이 나올 때: pgroll 같은 무중단 도구 검토
- V10 같은 다중 표 `ACCESS EXCLUSIVE` 파일이 다시 필요할 때: 표별 분리 또는 앱 잠금 순서 개편 검토
