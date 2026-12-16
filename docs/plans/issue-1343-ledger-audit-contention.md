# 여러 서버의 원장 점검이 거래 지연과 이상 탐지에 미치는 영향 검증

Refs #1343 | [제안 원문](https://github.com/Neo1228/ATLAS/issues/1343) | 2026-12-16

로컬 계획과 후속 검증 기록이다.

**기준선:** `main`의 `5d9d63ac27686c341274003c651ff2b2214ff9a0`. 모든 경로는 이 worktree 루트 기준이다. 현행 코드, 과거 실험은 사실로 적었다. **신규 데이터 분포, 자원, 목표치, 표본, 시간, 예시 금액은 전부 추정**이다. 실행 전에 아래 절차대로 보정하고 수치가 바뀌면 사유와 이전 값을 남긴다.

**첫 작업:** `SettlementLedgerAuditIntegrationTest`의 정상 흐름을 재현해 정확히 18개 이름과 건수를 고정한다. 이어서 **이미 결제 결과를 받은 주문 한 건과 환불 한 건**을 실제 서비스로 확정하고 원장까지 대조한다. 두 검증을 통과하기 전에는 대량 데이터를 만들지 않는다.

## 구현 후 정정과 검증 상태

[EXP-228](../03-experiments/EXP-228-ledger-audit-contention.md): T5에서 게이지 등록이 실패한 직후 5번 값 1과 성공 시각 0이 함께 나타났다. 임시 결과가 드러나지 않도록 불변 결과와 성공 세대를 사용했다.

자식 JVM에는 전용 클래스와 수기 정답, 앱 주 실행 경로와 AssertJ만 싣는다. 전체 시험 클래스 경로를 넘기지 않아 다른 통합 시험의 설정과 빈이 따라오지 않는다.

**단위 시험:** 새 Java 6건과 Python 6건이 각각 세 차례 통과했고 정산 20건과 모듈 소유권 검사 15건도 통과했다. 이 단계에는 실제 DB에서 주문과 원장을 대조하거나 지연을 측정한 결과가 없었다.

**실제 DB 소형 검증:** Flyway를 적용한 PostgreSQL 18.6에 분개 1,000건을 준비한 뒤 매입 및 환불을 각각 1건 확정하고 커밋과 재고를 대조했다. 원본 SQL 18개가 끝난 후 메트릭 게시에 넘기는 결과 하나를 빼도 이전 세대와 전체 값이 유지됐으며, 재실행 후 새 세대에 매입 총액 위반 1건이 나타났다. [EXP-228의 실제 DB와 GUI 증거](../03-experiments/EXP-228-ledger-audit-contention.md#실제-db와-gui-증거)에는 검증 명령과 실제 표본을 기록했다.

**실행 전제:** 다른 작업의 Testcontainers가 끝난 뒤 측정 잠금을 확보하고 `guard issue1343`가 0으로 종료했는지 확인한다. 전용 자원을 확인한 뒤에만 `ATLAS_AUDIT_1343_DEDICATED=1`을 지정하며, 실제 기본 주기를 시험할 때는 `ATLAS_AUDIT_1343_LONG=1`도 지정한다.

아래는 계획 수립 시점의 근거와 목표이며, 거래 간섭 판정과 C/D 채택은 보류한다. JUnit XML은 후속 Gradle 실행 전에 따로 보관한다.

## 목적

**문제:** 여러 서버가 동시에 장부 전체를 대조하면 구매자의 결제와 환불 확정이 늦어지거나, 점검이 끝나지 않아 담당자가 이상을 놓칠 위험이 있다.

점검을 끄면 거래는 빨라 보이지만 마지막 정상 결과가 낡는다. 한 서버만 맡기면 나머지는 조용해져도 담당자가 중단된 시간에는 아무도 이상을 찾지 못할 위험이 생긴다. 목표는 같은 거래량에서 **확정 지연과 탐지 공백을 함께 제한**하는 가장 단순한 운영 방식을 찾는 것이다.

**정상 성공 조건(이슈 제안, 추정):** 분개 2.2만, 22.2만, 100만 건과 앱 1, 2, 4대의 교차 조건에서 전체 점검 p95 ≤ 15초를 목표로 한다. 무점검과 비교한 점검 중 및 직후의 p99 악화 목표는 결제 확정과 환불 각각 ≤ 10%이며, 완료율과 실패 및 누락을 함께 판정한다. 운영 보장값은 아니다.

**정합성 조건:** 같은 데이터 시점에서 18개 이름, 건수가 독립 실행 및 수기 기대값과 일치해야 한다. 누락, 오탐, 중복 효과, 실패를 정상으로 표시하는 건 모두 0건이다. 장애 해소 뒤 다음 주기 안에 완전한 새 결과를 확인한다.

**범위 밖(Non-goals):** 분개 수정, 자동 보정, 지급 규칙, 환율, 요금 변경, 전체 주문 API 처리량 주장, 외부 결제 승인, 환불 요청, 실제 계정, 운영 DB 접근, 운영 서버 재기동, #1336의 connection pool 크기 최적화, 다른 작업 스케줄러의 동시 튜닝. 검출 실패를 감추기 위한 검사 축소, 활성 인스턴스 임의 제외도 하지 않는다.

## 근거와 설계

### 사실(Fact)

#### 거래 결과 대조

**근거:** [FR-003·Q-006·FR-017·BR-017·INV-014·FR-019·BR-019](../01-requirements/requirements-index.md), [용량 프로필](../01-requirements/capacity-profiles.md)

결제·환불 결과와 원장 기록을 대조해야 한다. 요청 도착과 실제 처리는 다르다.

단순 응답 수 대신 원천 거래별 확정 건수와 금액, 중복 분개를 확인한다. 합성 부하를 운영 규모로 부르지 않는다.

#### 쓰기 가드와 사후 의미 점검

**근거:** [D-179·D-258·D-261](../00-governance/decision-log.md), [ADR-0100](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md), [ADR-0162](../02-decisions/adr/ADR-0162-refund-cap-db-guard.md), [V7](../../Atlas-application/src/main/resources/db/migration/V7__settlement_ledger_append_only_and_balance_guard.sql), [V40](../../Atlas-application/src/main/resources/db/migration/V40__payment_refund_cap_guard.sql)

추가 전용·대차 균형과 매입액 초과 환불 방지는 쓰기 때의 방어선이다. 점검은 다른 의미 오류도 사후에 읽는다.

가드를 둔 채 거래시킨다. 정산 대변·차변이 일치해도 매입 총액과 청산액의 일치까지 보장하지는 않는다.

#### 원본 SQL 확인

**근거:** [18개 원본 SQL](../../Atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql), [SettlementLedgerAuditRepository.java](../../Atlas-settlement/src/main/java/com/atlas/settlement/repository/SettlementLedgerAuditRepository.java) 31–53행

`loadChecks`가 주석 행을 거르고 세미콜론으로 나눈다. `audit()`가 각 문장에 `JdbcTemplate.queryForObject`를 순서대로 호출한다.

자바에 질의 사본을 만들지 않는다. 옛 주석의 9개가 아니라 파일의 이름, 순서, 해시를 검증한다. 총시간에는 각 연결 획득과 결과 변환도 포함한다.

#### 조회 시점과 건수 해석

**근거:** [SettlementLedgerAuditServiceImpl.java](../../Atlas-settlement/src/main/java/com/atlas/settlement/service/impl/SettlementLedgerAuditServiceImpl.java), [LedgerAuditResponse.java](../../Atlas-settlement/src/main/java/com/atlas/settlement/dto/response/LedgerAuditResponse.java)

기본 호출에서는 전체 조회가 한 읽기 시점에 묶이지 않는다. `checkedAt`은 결과를 얻은 뒤의 앱 시각이고 `totalViolations`는 항목별 건수의 합이다.

기본 격리가 READ COMMITTED여도 18개가 같은 시점이라는 보장은 없다. 합계를 고유 사건 수로 해석하지 않는다.

#### 기존 점검 결과 게시

**근거:** [LedgerAuditMetrics.java](../../Atlas-application/src/main/java/com/atlas/application/service/ledger/LedgerAuditMetrics.java) 25–59행, [SchedulingConfiguration.java](../../Atlas-application/src/main/java/com/atlas/application/config/SchedulingConfiguration.java)

`refresh()`는 고정 지연 방식이다. 별도 실행기 지정 없이 기본 스케줄러를 쓴다. `audits.audit()`가 성공하면 각 게이지를 순서대로 쓰고 마지막에 완료 시각을 초 단위로 넣는다. `RuntimeException`은 실패 카운터를 올리고 삼킨다.

첫 성공 전 시각은 0이며 점검 게이지가 없더라도 이상 0건을 뜻하지 않는다. 9번째 SQL 실패는 이전 결과를 남긴다. 단, **게이지 등록·갱신 중** 예외나 수집 경합은 별개의 경로다. 메서드가 돌아왔다는 사실만으로 성공 처리하지 않는다.

#### 설정과 실행 예산

**근거:** [application.yml](../../Atlas-application/src/main/resources/application.yml) 데이터소스와 412–418행, [운영 가이드](../operations-guide.md) 921–939행

`ATLAS_SETTLEMENT_LEDGER_AUDIT_ENABLED=false`, `ATLAS_SETTLEMENT_LEDGER_AUDIT_INITIAL_DELAY=PT1M`, `ATLAS_SETTLEMENT_LEDGER_AUDIT_POLL_INTERVAL=PT1H`가 기본이다. 기본 URL의 `statement_timeout`은 문장당 30초다.

전체에 30초 제한이 걸린 것이 아니다. 실행시간 + 고정 지연 + 큐 대기가 다음 시작까지 걸린다. 테스트 URL의 실제 값은 매 노드에서 확인한다.

#### 판매자 잔액 마감

**근거:** [ADR-0104](../02-decisions/adr/ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md), [V10](../../Atlas-application/src/main/resources/db/migration/V10__seller_ledger_history_bounded_reads.sql), [SettlementBalanceCheckpointService.java](../../Atlas-settlement/src/main/java/com/atlas/settlement/service/SettlementBalanceCheckpointService.java)

잔액 마감은 커서보다 작은 항목을 접는다. 감사의 `BALANCE_CHECKPOINT_DRIFT`는 해당 범위와 판매자별 합을 대조한다.

커서 0인 빈 비교가 되지 않도록 사전 `foldOnce` 후 커서와 분포를 맞춘다. 마감 배치 부하는 주 실험과 분리한다.

**이전 실험이 답하지 못한 것.** [EXP-111](../03-experiments/EXP-111-ledger-integrity-durability.md) 434–448, 559–565행은 222,000분개, 848,000항목에서 당시 9개 단독 조회 5회 중앙값 2.1초(1.9~2.4초)를 기록했다. `CAPTURE_SPLIT_MISMATCH` 1,197ms는 단일 관찰이다. 15초는 재검토 신호였지 현행 p95 측정치가 아니다. [EXP-179](../03-experiments/EXP-179-refund-money-invariants.md) 125–131행은 소량 데이터에서 환불 초과 37건, 수량 10건, 잔차 20건과 다른 15개 0건을 확인했다. [EXP-204](../03-experiments/EXP-204-financial-integrity-dashboard.md)는 [의미 오류 예시](../../load-tests/evidence/seed.domain-integrity.sql)를 화면에서 확인했다. 어느 실험도 동시 거래 지연의 근거는 아니다.

### 가정(Assumption)과 기각 조건

#### H1 동시 읽기 간섭

여러 서버의 전체 읽기가 한 구간에 몰리면 공유 버퍼, CPU, 디스크나 풀에서 거래 대기가 늘어난다는 가설이다. 5번 질의의 과거 비용은 단서일 뿐이다.

동일 입력의 무점검 A와 중첩 B에서 거래 p99와 완료율, 연결 획득 시간, DB 읽기, 임시 블록, CPU, 18개 검사 시간을 같은 축에서 비교한다. 지연 차이가 없으면 간섭 주장을 기각하고 읽기 증가만으로 거래 장애를 판정하지 않는다.

#### H2 시차 분산과 재중첩

첫 실행 시차를 주면 최대 동시 읽기 수가 줄어도 총 읽기량은 그대로다. 고정 지연과 재배포로 다시 겹칠 가능성은 따로 확인한다.

B가 기준을 넘을 때만 C에서 주기 전체 읽기량, 최대 중첩 수, 재시작 뒤 위상 차이를 측정한다. 정상 구간만 통과하면 채택하지 않는다.

#### H3 단일 실행자 인수

한 실행자만 읽으면 중복은 줄지만 종료 후 인수 지연이나 예전 결과 재발행이 늘어날 위험이 있다.

D의 실제 시작자 수, 종료 시점부터 인수까지, 마지막 정상 결과 나이, 낡은 쓰기 거부를 C와 비교한다. 한 건이라도 새 결과가 퇴행하거나 회복 기한을 넘기면 제외한다.

#### H4 부분 게시

실패 시 0건 게이지가 남거나 수집 시점이 엇갈리면 실패를 정상으로 오인할 위험이 있다.

이전 값이 0인 경우와 양수인 경우 각각 중간 SQL 실패, 게이지 갱신 중단, 같은 초 재시도를 주입한다. 이전 결과, 마지막 정상 시각, 실행 로그, 수집 결과 네 가지를 비교한다.

#### H5 읽기 시점 차이

정상 거래 중 결과 변화가 성능과 무관한 읽기 시점 차이 때문인지 구분해야 한다.

같은 데이터에서 정지, 기본 격리, 고정 스냅샷을 분리한다. 커밋 경계가 불분명하면 오탐도 성공도 선언하지 말고 고정 시점으로 다시 재현한다.

### 대안과 선택 순서

#### 1. A 대조군과 B 현행 유지

**A는 무점검 대조군, B는 현재 방식이다.** B가 모든 필수 조건을 통과하면 그대로 유지한다. 기본 꺼짐을 바꾸지 않는다. 이 경우 새 테이블, 선점, 스케줄링 코드는 비용에 비해 얻는 것이 없다.

#### 2. C 시작 시각 분산

**C는 기존 설정의 시작 시각만 분산한다.** 선택 비용이 가장 작다. 인스턴스 번호 `i=0..N-1`마다 최초 지연을 `기본 지연 + i × 주기 / N`으로 준다. 공통 기준시각에 맞춘 경우와 롤링 기동 시 상대 지연만 둔 경우를 구분한다. 쿼리 자체가 너무 길거나 여러 번 재배포해서 다시 겹치면 부족하다.

#### 3. D 단일 실행 및 결과 공유

**D는 시점별 단일 실행자와 결과 공유다.** 총 읽기 자체가 문제이고 C가 부족할 때만 운영 후보로 삼는다. 별도 조정 저장소 대신 같은 DB의 짧은 선점·게시 트랜잭션을 먼저 시험한다. 보유자 사망, 중복 선점, 읽기 실패, 구버전 공존의 비용까지 포함해 판단한다. 한 서버만 켜고 나머지를 끄는 안은 인수와 결과 공유가 없어 버린다.

#### 4. 단독 점검 비용 분리

**1대에서도 느리면 조정이 해답이 아니다.** 가장 큰 질의의 실행 계획과 읽은 행, 통계, 인덱스, 임시 파일을 먼저 남긴다. 이 이슈의 산출물은 기준 미달의 경계와 후속 질의 실험이며, 임의로 검사 중단, 제한 완화, 샘플링, 새 인덱스를 섞지 않는다.

## 변경 범위와 단계별 구현

아래의 `T`는 `Atlas-application/src/test/java/com/atlas`, `R`은 `Atlas-application/src/test/resources/ledger-audit-contention`, `S`는 `Atlas-settlement/src/main/java/com/atlas/settlement`다. `신규`는 다음 단계에 만들 파일이지 현재 존재하는 파일이 아니다. 계획 작성 시점에는 저장소 코드와 데이터에 아무 변경도 하지 않는다.

### 1. 탐지 기준 고정

기존 [SettlementLedgerAuditIntegrationTest.java](../../Atlas-application/src/test/java/com/atlas/settlement/SettlementLedgerAuditIntegrationTest.java) `seedFlows` 82행, `flowDataSatisfiesEveryInvariant` 142행, `injectedViolationsAreCaughtByTheIntendedCheck` 170행 이후를 확장한다. 정상 매입, 일부, 해제 환불 예약, 지급 확정과 대기, 두 판매자 배분을 유지한다. 기존 활성 시험값인 수수료, 보류 각각 1,000bp를 별도 기록한다. 앱 기본 요율과 같다고 가정하지 않는다.

**정답 대조:** `T/settlement/LedgerAuditOracle.java`의 `assertVector(expected, observed)`와 `readRaw(Connection)`.

**정답 형식:** `R/expected-vectors.json`에 사례별 `check`, `violations`, `reason`을 기록한다. 정상과 각 주입 사례 모두 0건을 포함한 18항목이다.

**검증 기준:** 검사 이름 18개와 순서를 확인하고 음수와 누락, 중복을 거부한다. `containsKey`나 합계만 비교하면 교차 검출이나 오탐을 놓치므로 Map 변환 전에 개별 건수를 대조한다.

**백색 상자 시험:** 기존 테스트의 주입은 세션 한정 설정과 `setRollbackOnly`를 쓴다. 같은 트랜잭션의 연결에서 서비스와 독립 JDBC 해석기가 원본 파일을 읽어 비교하고 반드시 롤백한다. 외부 JVM에는 그 변경이 보이지 않는다. 주입 및 교차 검출의 기대값은 행 변경 전후 금액과 연결 관계로 계산하고, 서비스 출력을 그대로 정답 파일로 복사하지 않는다. 실행 후 깨끗한 벡터를 다시 확인한다. 가드를 우회한 주입을 영구 저장하거나 거래 시험에서 사용하지 않는다.

**다중 JVM 시험:** 일반 가드가 켜진 별도 일회용 DB에 [예시](../../load-tests/evidence/seed.domain-integrity.sql)의 시나리오 2만 재현한다. 총 2원, 청산 차변 1원, 수수료 대변 1원, 분개 수수료 0원, 새 고유 원천 ID로 정상적으로 커밋한다. `CAPTURE_SPLIT_MISMATCH=1`, 나머지 17개 0이 정답이다. 시나리오 1의 별도 환불 자료는 섞지 않는다. 쓰기를 멈춘 뒤 각 노드의 `refresh`와 다른 연결의 읽기 전용 단일 스냅샷을 대조한다. 기본 동작을 시험하려고 앱 쪽 격리를 임의로 바꾸지 않는다.

**독립성의 한계:** 같은 SQL을 두 방식으로 실행하면 구분하는 것은 누락이나 매핑, 표시 오류에 한정된다. 별도 기대 벡터가 의미 오류를 잡는다. 쓰기 중 경계 시험에서는 신규 `LedgerAuditOracle`이 동일 스냅샷에서 읽는 진단군만 `REPEATABLE READ READ ONLY`로 열고 첫 조회 전 `pg_export_snapshot()`과 `SET TRANSACTION SNAPSHOT`으로 다른 진단 연결과 공유한다. 두 연결을 같은 DB에 두고 발급 트랜잭션은 가져오기가 끝날 때까지 유지한다. 이 비용은 주 성능군에서 뺀다. 동시 변경 중 기본 결과와 나중에 실행한 독립 질의가 다르다는 이유만으로 검출 실패를 선언하지 않는다.

#### 분개와 판매자 균형

**원본 순번과 이름:** 1 `JOURNAL_UNBALANCED`, 2 `SELLER_UNBALANCED`, 3 `JOURNAL_WITHOUT_ENTRIES`, 4 `ENTRY_WITHOUT_JOURNAL`

단일 측 금액 차이, 서로 다른 판매자에게 한쪽 배정, 항목 없는 분개, 부모 없는 항목을 각각 기존 격리 시험 안에서 주입한다. 분개별, 분개와 판매자 쌍별 합, 부모, 자식 개수를 따로 센다.

#### 매입과 환불 및 지급 대조

**원본 순번과 이름:** 5 `CAPTURE_SPLIT_MISMATCH`, 6 `REFUND_CLEARING_MISMATCH`, 7 `REFUND_RESERVATION_MISMATCH`, 8 `CHECKOUT_ALLOCATION_MISMATCH`, 9 `PAYOUT_JOURNAL_MISMATCH`

각각 총액, 수수료, 보류, 청산 대변, POSTED와 원천 환불 연결, 판매자 배분 총합, 지급 확정과 환율 반올림, 제공자 수수료 포함 청산액을 원천 행에서 다시 계산한다.

#### 판매자 배분과 마감

**원본 순번과 이름:** 10 `ENTRY_SELLER_OUTSIDE_JOURNAL`, 11 `ALLOCATION_RECORDED_AT_MISMATCH`, 12 `BALANCE_CHECKPOINT_DRIFT`

분개 및 배분 밖 판매자, 배분과 분개의 기록 시각 차이, 마감 잔액 +1원을 각각 주입한다. 마감 커서 바로 직전과 같은 번호를 구분한다.

#### 환불 요청과 제공자 작업

**원본 순번과 이름:** 13 `ORDER_REFUND_PAYMENT_JOURNAL_MISMATCH`, 14 `PAYMENT_REFUND_EXCEEDS_CAPTURE`, 15 `ORDER_ITEM_REFUND_QUANTITY_EXCEEDS`

완료 요청의 원천 환불 ID, 판매자, 원화, 실패 제외 작업과 제공자 조정의 원화, 센트 순합, 항목별 잔량을 별도 대조한다. `CREDIT_BACK`은 차감한다.

#### 환불 잔차와 원천 금액

**원본 순번과 이름:** 16 `ORDER_REFUND_AMOUNT_RESIDUE`, 17 `ORDER_REFUND_PAYMENT_AMOUNT_MISMATCH`, 18 `CAPTURE_JOURNAL_ATTEMPT_AMOUNT_MISMATCH`

전량 환불 뒤 할인 반영 줄 합계의 잔차, 실패가 아닌 주문 환불과 결제 작업 금액 차이, 매입 분개와 확정 시도 금액 차이를 나눠 센다. 전량과 1개 잔존, 정확 일치와 1원 차이를 쌍으로 둔다.

### 2. 합성 거래와 실제 확정 경계

#### 1. 반복 입력 계약

신규 `T/settlement/LedgerAuditDataset.java`와 `R/seed.sql`, `R/verify.sql`을 작성한다. `Dataset(seed, journalCount, sellers, distribution, inputDigest)`와 `Job(seq, kind, dueOffsetNanos, orderId, attemptId, operationId, refundId)`로 동일한 입력을 재생한다. 기본 seed `13430001`(추정), ID는 `seed:kind:index`로 결정한다. 통화, 비율, 기준 시각, 입력 파일 SHA-256, 행 수, 합계, 서버 버전을 manifest에 남긴다.

#### 2. 서비스 작성 자료와 생성 자료 대조

[SettlementServiceImpl.java](../../Atlas-settlement/src/main/java/com/atlas/settlement/service/impl/SettlementServiceImpl.java) `recordCapture`, `recordCheckoutCapture`, `reserveRefund`, `recordRefund` 및 [SettlementPostingRequest.java](../../Atlas-settlement/src/main/java/com/atlas/settlement/dto/request/SettlementPostingRequest.java)를 작은 정답 집합으로 쓴다. 대규모 생성기는 동일 분개, 항목, 원천 행을 일괄 입력하되 첫 100건(추정)의 계정별 금액, 제약, 항목 수, 판매자별 합이 서비스와 같은지 대조한다. [기존 거래 생성기](../../load-tests/settlement/ledger-driver/README.md)는 판매자별 읽기 자료로만 참고한다. [다른 규모 시드](../../load-tests/db-scale/seed/13-settlement_journal.sql)를 깨끗한 대조군으로 쓰지 않는다.

#### 3. 행 수와 판매자 분포

시작 크기는 **`settlement_journal`의 커밋된 행 수**다. 예열 후 정확히 22,000, 222,000, 1,000,000건이 되도록 입력을 만든다. 판매자 100명, 단독 매입 80%, 두 판매자 배분 10%, 기록된 부분 환불 9%, 확정 지급 1%(추정). 단독 매입 예시 10,000원, 부분 환불 1,000원, 선행 매입을 가진 판매자만 지급한다. 과거 자료에도 실제 `payment_attempt`, `payment_refund_operation`, `order_refund_request`, 항목, 배분, 예약을 연결해 뒤 6개 검사가 빈 조인을 읽지 않게 한다. 분개 외 항목 수, 검사별 조인 표본 수, 판매자 분포를 함께 남긴다.

#### 4. 마감 커서 준비

커서 합산은 [마감 서비스](../../Atlas-settlement/src/main/java/com/atlas/settlement/service/SettlementBalanceCheckpointService.java) `foldOnce(10000, Duration.ofMinutes(5))`(배치 추정)로 진행한다. 사전 자료의 시각·경계를 미리 맞추고 `false` 반환만 보지 말고 `settlement_balance_checkpoint_cursor.entry_id` 아래 실제 행 수와 `cursorLagSeconds()`를 확인한다. 마감 안 된 최신 항목 비율을 각 쌍에서 맞춘 뒤 `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_ENABLED=false`로 주 비교를 한다. 기본값 true로 되돌린 별도 민감도 시험의 결과는 합치지 않는다.

#### 5. 거래 도착과 예열

동적 거래는 확정만 남은 주문과 환불을 1:1로 준비한다. 판매자와 상품은 고르게 섞고 같은 ID를 재사용하지 않는다. 재시도군과 한 판매자 집중군만 예외다. 예열은 같은 앱의 별도 주문으로 실행한다. 시험 직전 **이미 반영된 예열 건까지** 목표 행 수에 넣고, 새 거래에 필요한 선행 매입은 기존 80% 안에서 할당한다. 원본과 대조군의 초기 상태 해시가 다르면 폐기한다.

#### 6. 결제 호출 금지

[실제 제공자 경계](../../load-tests/REAL_PROVIDER.md)를 지킨다. 외부 요청을 보내거나 결제 대역으로 부하, 장애 시험하지 않는다. 네트워크를 시험 DB와 루프백 제어 채널로 제한한다. 자식이 외부 자격 증명, 운영 URL을 상속하지 않게 한다. 미확정 입력이나 외부 호출 시도가 한 번이라도 있으면 중단한다. 이 실험은 **결제 결과가 저장된 이후의 내부 확정 비용**만 잰다.

#### 매입 확정

[OrderServiceImpl.java](../../Atlas-order/src/main/java/com/atlas/order/service/impl/OrderServiceImpl.java) 266–299, 466–508행. 상위 checkout 없는 캠페인 주문, 유효한 구매자, 입장권, 재고 보류, `PAYMENT_PENDING`, 저장된 `CAPTURED`와 확정 금액을 준비해 `reconcilePayment(orderId, key)`를 호출한다.

`applyPayment` 커밋 후 `PAID`, 보류 재고 1회 귀속, `settlement_journal.source_attempt_id`당 매입 1건, 원화·항목 합 일치. 재시도도 같은 주문과 같은 키를 쓴다.

#### 환불 확정

[OrderRefundServiceImpl.java](../../Atlas-order/src/main/java/com/atlas/order/service/impl/OrderRefundServiceImpl.java) 462–466, 490–518행, [ADR-0116](../02-decisions/adr/ADR-0116-chargeback-credit-back-refund-race-and-dispute-hold-read-cost.md). 기결제 주문, 허용 수량, 금액이 맞는 예약, 결제 환불 작업 `COMPLETED`와 주문 환불 `PENDING`을 준비하고 `reconcilePayPalRefund(paymentOperationId)`를 호출한다.

`finalizeRefund`와 `refundLedger.apply` 후에는 주문 환불 상태가 `COMPLETED`, 예약이 `POSTED`이고 `source_refund_id = order_refund_request.refund_id`인 분개가 1건 있어야 한다. 원천 ID는 결제 작업 ID가 아니며 재입고 시점은 별도로 추적한다.

#### 원인 분리용

위 두 거래가 느릴 때만 별도 데이터에서 정산 서비스의 기록, 예약, 기록 순서를 직접 호출한다.

주문 잠금과 정산 읽기를 분리하는 진단이다. 이 수치를 결제·환불 완료 지연으로 대체하지 않는다.

### 3. 실행과 관측 장치

신규 `T/settlement/LedgerAuditContentionIntegrationTest.java`가 격리 자원 수명, 데이터 복제, 프로세스 동기화, 드라이버, 결과 판정을 소유한다. [SharedPostgresContainer.java](../../Atlas-application/src/test/java/com/atlas/support/SharedPostgresContainer.java)는 같은 JVM의 DB 서버를 공유하므로 짧은 회귀에만 쓴다. 부하 실험은 별도 `postgres:18.6` 일회용 컨테이너로 분리한다. Flyway를 한 번 적용한 시험 사본만 쓰며, DB 이름과 컨테이너 ID, 생성자 표식이 일치하지 않으면 시작하지 않는다. 운영 URL과 기존 볼륨은 사용하지 않는다.

신규 `T/settlement/LedgerAuditNode.java`에 `main`과 로컬 명령 `READY / START / REFRESH / SCRAPE / STOP`을 둔다. [Atlas-application/build.gradle](../../Atlas-application/build.gradle)의 `tasks.named('test')`에서 계획한 `atlas.audit.test.classpath=sourceSets.test.runtimeClasspath.asPath` 전달은 구현 단계에서 전용 클래스 경로로 바꿨다. 자식은 같은 JDK의 `java -cp`로 실행한다. 별도 프로세스 ID, 풀, 기본 스케줄러, 하나의 시험 DB, 한 번의 마이그레이션을 확인한다. 테스트 전용 제어 채널은 외부 포트나 앱 API를 추가하지 않는다.

부모의 시스템 프로퍼티는 자식에 자동 전파되지 않는다. 부모가 절대 경로로 받은 main 설정 디렉터리 `Atlas-application/src/main/resources/`를 자식의 `spring.config.location`에 `file:` URI로 명시한다. [시험 설정](../../Atlas-application/src/test/resources/application.yml)이 앱 기본값을 가리지 않는지 확인한다. 합성 JWT 서명 키, 격리 DB 접속값, `server.address=127.0.0.1`, `server.port=0`, `atlas.payment.provider=disabled`, `atlas.order-inventory-reservation.enabled=false`, `atlas.settlement.projection.enabled=false`, `atlas.catalog.search-read-pool.enabled=false`, `atlas.catalog.search-read-model.enabled=false`를 자식별로 명시한다. Hikari 주 풀의 실제 `maximumPoolSize=10`과 추가 풀 없음, 예약·제공자 상태를 확인한 뒤 READY로 전환한다.

수동 A/B는 둘 다 `atlas.scheduling.enabled=false`로 두되 `atlas.settlement.ledger-audit.enabled`는 A에서 false, B에서 true여야 한다. A의 감사 빈 부재와 B의 빈 존재를 단언한다. 예약 실행 비교는 `atlas.scheduling.enabled=true`에서 실제 예약을 사용하고 원치 않는 만료, 결제 복구, 재입고가 실험 전 입력을 처리하지 않는지 매회 확인한다. 의도하지 않은 작업이 발생하면 설정을 고쳐 재측정한다.

`T/settlement/LedgerAuditProbe.java`(신규)는 이미 의존하는 `datasource-proxy` 또는 시험용 DataSource 래퍼로 `getConnection` 대기, SQL 시작, 종료, 오류 상태, 커밋, `refresh` 시작, 완료, 결과 게이지를 기록한다. 감사 스레드가 원본 질의를 실행하는 경우만 목차와 연결한다. 매입, 환불의 풀 대기와 분리한다. 계측을 끈 짧은 A/A 비교에서 관측 비용을 보고하고, 절대 차이가 판정 폭에 가까우면 샘플링을 조정한 후 전군을 다시 잰다.

기존 [LedgerAuditMetricsIntegrationTest.java](../../Atlas-application/src/test/java/com/atlas/application/service/ledger/LedgerAuditMetricsIntegrationTest.java) `gaugesStayZeroForFlowDataAndRaiseOnlyTheViolatedCheck`를 바탕으로 신규 `T/application/service/ledger/LedgerAuditFailureIntegrationTest.java`를 만든다. 장애 단위 시험의 자동 시작은 PT24H로 미룬다. 주 비교의 수동 호출군은 양쪽 모두 `atlas.scheduling.enabled=false`로 다른 예약 작업도 끄고 시험용 신호로만 구동한다. **예약 실행 시험은 별도**로 실제 `@Scheduled` 경로를 사용한다. 수동 호출과 예약 호출을 동시에 허용하지 않는다.

`R/analysis.py`(신규)는 표준 라이브러리로 manifest와 JSONL을 읽어 누락, 중복, 불완전 회차부터 거른다. 쌍별 표, 질의별 시간표, 거래 도착/완료와 감사 겹침을 겹쳐 그린 SVG, 미결 내역과 판정 이유를 남긴다. `runId`, `node`, `ordinal`은 실험 파일에서만 연결한다. 운영 메트릭에는 거래 ID, 판매자, 실행 ID를 라벨로 추가하지 않는다.

### 시각화: 거래와 점검을 같은 시간축에서 비교

`t0`는 모든 앱이 준비된 뒤 부모가 정한 공통 기준이다. `t1`은 마지막 실제 감사 종료, `t2`는 직후 구간 끝이다. 무점검 쌍은 같은 `t0`에 빈 신호를 받고 B의 상대 시각을 그대로 적용한다. 먼저 실행한 쪽을 기준으로 구간을 임의로 자르지 않는다.

```mermaid
sequenceDiagram
    participant H as 실험 제어기
    participant O as 주문·환불 확정
    participant J1 as 점검 앱 1
    participant J2 as 점검 앱 2..N
    participant DB as 격리 원장
    participant M as 결과 수집
    H->>O: 같은 도착표 재생, 예열 제외
    H->>J1: t0, B에서만 동시 시작
    H->>J2: t0, C에서는 지연
    par 거래
        O->>DB: 저장된 매입·환불 확정
        DB-->>O: 커밋 또는 실패
        O-->>M: 예정 시각부터의 지연과 결과
    and 첫 점검
        J1->>DB: 1..18 순차 조회
        DB-->>J1: 완전한 결과
        J1-->>M: 18개 건수와 성공 시각
    and 다른 실행자
        J2->>DB: 1..9, 시험에서 시간 초과 주입
        DB-->>J2: 쿼리 취소
        J2-->>M: 실패 증가, 이전 완료 시각 유지
    end
    H->>M: t1부터 t2까지 밀린 거래와 연결 대기 기록
    H->>J2: 장애 해소, 다음 실행 확인
    J2-->>M: 새 18개 결과와 확인 가능한 세대
```

## 측정 계획

### 기준선과 요인 통제

#### 빌드

같은 시험 코드가 들어간 하나의 SHA에서 A/B와 C의 설정만 바꾼다. D를 구현하면 D 비활성 B를 같은 SHA에서 다시 돌린다. 기준 커밋, 테스트 변경 차이, SQL SHA-256, JDK 25 세부 버전, PostgreSQL 이미지 digest, 호스트·시각대를 기록한다.

다른 커밋, 스키마, JVM 플래그나 #1336 조정 전후를 섞지 않는다.

#### 자원

[EXP-144](../03-experiments/EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md)를 참고한 시작안은 DB 4 CPU·6 GiB, `shared_buffers=2GB`, `track_io_timing=on`이다. 앱별 `-Xms512m -Xmx1g`, 총 프로세스 CPU 한도와 호스트 여유를 기록한다.

공유 CPU 제한, 메모리 압박, 다른 부하, 동시 GC, 체크포인트, 자동 청소를 수집한다. 한도를 확보하지 못하면 규모별 예비 시험만 보고한다. 앱 대수가 다른 군을 한 표본으로 합치지 않는다.

#### 연결·시간

각 앱 `ATLAS_DB_POOL_MAX=10`, `ATLAS_DB_CONNECTION_TIMEOUT_MS=500`, `lock_timeout=5s`, `statement_timeout=30s`, `idle_in_transaction_session_timeout=60s`를 양군에서 고정한다. 시험 URL에 원본 옵션을 유지하고 `SHOW`와 실제 풀 메트릭으로 확인한다.

1/2/4대 총 앱 상한은 10/20/40이다. 측정·관리 연결 포함 상한과 DB 예약분을 기록한다. #1336 채택 시 그 예산으로 **쌍 전체**를 다시 시작한다. 풀을 키워 느린 군만 구제하지 않는다.

#### 입력

9개 규모, 대수 조합마다 총 40건/초(매입, 환불 각 20건/초)에서 예비 시험한다. 무점검 1대 각 규모에서 누락 없이 안정적인 도착률의 최솟값의 60%로 공통 도착률을 확정하고 본시험 전에 잠근다.

앱 수가 늘어도 총량은 그대로다. 매초 종류를 교차하고 노드 분배는 종류별 순환한다. 대기열이 넘쳐도 다음 요청을 늦춰 숨기지 말고 예정, 발행, 거부를 모두 기록한다.

#### 변동 통제

같은 정렬, 통계, 실행 계획 조건의 복제 DB를 각 시행에 할당한다. 실제 시작/끝 행 수, 카디널리티와 분포 해시를 남긴다. 별도 통계 수집 후 같은 예열을 적용한다.

시드가 다르거나 수집 누락, 시계 보정 실패, 구버전 혼입이면 양쪽을 재실행한다. 시험 대상의 진짜 시간 초과, 풀 포화, 부하로 인한 실패는 제외하지 않는다.

### 시행 순서와 판정 계산

#### 1. 독립 실행

쓰기 없는 복제본마다 18개 이름과 건수를 대조한다. 이후 `EXPLAIN (ANALYZE, BUFFERS, SETTINGS, FORMAT JSON)`은 별도 진단 복제본에서 각 원본 문장에 한 번씩 붙인다. 예상/실제 행, loops, 순차·인덱스 접근, shared hit/read, temp, 정렬, 병렬 작업자를 저장한다. 예열된 계획 측정값을 본시험의 실행시간으로 쓰지 않는다.

#### 2. 짧은 효과 검증

각 셀에서 A/A 후 AB, BA, AB, BA, AB, BA의 6쌍 이상을 시행한다(이슈 최소 5쌍). 한 쌍 안에 독립 초기 상태로 되돌린 시행 4회씩을 넣어 **각 셀, 조건에서 24개의 실행 구간**을 확보한다. 한 시각에 4대가 돌아도 독립 시행 4회로 세지 않는다. 같은 쌍에서는 입력 파일과 seed를 고정하고 쌍 번호만으로 다음 seed를 정한다.

#### 3. 예열과 구간

별도 연습 30초 뒤 측정 도착표를 시작한다. `t0` 전 5초를 기준 구간, B의 최초 실제 시작부터 마지막 종료까지를 중첩 구간, 이후 15초를 직후 구간으로 한다. 수동 A, B 비교에서만 `t0` 뒤 60초간 동일한 입력을 보낸 뒤 신규 입력을 멈추고 30초간 밀린 거래를 추적한다. 60초를 초과한 점검은 실패, 미완료로 남기고 긴 관측 전용 쌍을 재설계한다. 이 내부 관찰 경계를 DB의 30초 제한으로 오인하지 않는다.

#### 4. 중첩 검증

주 실험은 자식별 첫 SQL 진입 편차 50ms 이하와 N대 실제 수행 구간의 공통 교집합을 요구한다(1대는 제외). 원래의 중첩 실패율도 남긴다. 기동 지연이 원인이면 따로 분류해 같은 입력을 재시도한다. 자연 스케줄러가 밀려 발생한 불일치는 운영 결과에서 제외하지 않는다. 중첩 수 0~N별로 시간과 거래 수를 기록한다. 추가로 고정 `[t0, t0+15초)`와 전 구간을 비교해 긴 실패 구간을 제거하는 편향을 점검한다.

#### 5. 표본 부족

거래 종류, 셀, 조건, 구간별 완료 표본 최소 1,000건(추정)을 요구한다. 소규모에서 실제 중첩 구간이 너무 짧으면 6쌍 단위로 동일하게 양군을 24쌍까지 추가한다. 필요한 쌍 수는 예비 시험의 `1000 / (종류별 도착률 × 실제 구간 초 × 4)`를 올림해 미리 기록한다. 부족하면 p99 판정은 **불충분**이다. 짧은 구간에 인위적인 대기 시간을 넣거나 서로 다른 규모를 합치지 않는다.

#### 6. 대안 비교

간섭이 확인되면 같은 셀에서 A/B/C와 필요 시 D를 순환 순서로 비교한다. C, D는 별도 예약 실행에서 최초 지연 1분, 주기 60초(추정 단축)로 먼저 검증한다. 위상 간격보다 오래 걸리는 경우와 재배포를 포함한다. 한 주기 내 서로 겹치지 않은 실행까지 전부 집계해 총 읽기량을 비교한다. 후보 채택 전에는 장시간 `recovery` 모드에서만 실제 기본 PT1H와 PT1M으로 정상, 실패 후 다음 실행을 확인한다. 이때는 작은 고정 자료로 거래 없이 주기, 인수, 검출만 보고, 60초 거래 시험 결과와 합치지 않는다. 단축 시험만으로 한 시간 동작을 보장하지 않는다.

#### 7. 지연과 완료

`예정 도착 → 큐 수락 → 서비스 시작 → DB 커밋 → 응답 → 후행 확인`을 분리한다. 주 지연은 예정 도착부터 해당 거래의 최종 확정 커밋까지다. 서비스 반환 직전에 연결 래퍼가 기록한 커밋과 별도 검증 쿼리를 맞춘다. 다중 트랜잭션은 원장·주문 상태가 같이 확정된 커밋을 선택한다. 검증용 대량 조회는 측정 종료 후에만 수행한다. `완료율 = 추적 종료까지 원천 ID별 불변식을 충족한 수 / 예정된 고유 원천 수`다. 중복 요청은 별도 분모를 공개한다.

#### 8. 통계와 판정

원시 표본 정렬 뒤 `ceil(q × n)`번째 값으로 p95, p99를 구한다. 인스턴스별 p99의 평균을 쓰지 않는다. 각 셀, 종류, 구간에서 `100 × (p99_B / p99_A - 1)`과 쌍별 차이, 해당 구간 완료/실패/미해결 수를 낸다. 독립 단위인 쌍을 복원추출해 10,000회(추정, 고정 seed) 양군 p99를 다시 계산하고 95% 구간을 붙인다. 상한이 10%를 넘고 하한이 이하면 불확실, 하한이 넘으면 간섭, 상한이 이하면 통과 후보로 판정한다. 시계 해상도 이하, 0분모는 보류한다.

#### 9. 동시 조건

정상군은 모든 예정 거래 완료, 추가 실패, 유실 0건을 우선 요구한다(추정). 거래 시간 초과를 지연 표본에서 지워 통과시키지 않는다. 시간이 확인되지 않은 표본 수와 컷오프 하한을 함께 남긴다. 점검은 각 노드별, 시행별 가장 느린 완료시간의 p95도 ≤ 15초여야 한다. SQL 타임아웃, 결과 불일치, 완료 없는 회차가 하나라도 있으면 지연과 별개로 실패다. **B가 충분하다는 결과도 유효한 완료**다.

## 실패 경로와 검증 사례

각 사례는 깨끗한 자기 DB에서 시작한다. 표의 주입은 통합 시험에서만 허용한다. 회복 기준시각 `th`는 시험 장치가 장애를 제거하고 별도 연결로 정상 읽기를 확인한 시각이다. `P`는 해당 시험의 예약 간격이다. **목표는 `th + P`까지 18개 모두 다시 게시**하는 것이다. 고정 지연이므로 실패 직후 장애가 풀리면 다음 자연 실행이 이미 기한을 넘겼는지 확인한다. 이때 다음 시작·완료 두 시각과 초과량을 그대로 보고한다. 실패를 통과로 바꾸려고 주기 끝을 미루지 않는다.

### T1 정상

**입력:** 깨끗한 자료 → 전체 실행 → 같은 자료 재실행 → 결제·환불 각 1건 확정 뒤 재실행 순서로 시험한다.

**기대 결과:** 매회 18개 모두 0, 쓰기는 원래 거래에서만 발생한다.

**관찰:** 검사별 벡터, 분개 전후 수·금액, 완료 시각과 성공 회차 ID를 대조한다.

### T2 의미 오류

**입력:** 정상 수집 → 2원/1원 차이 커밋 → 다음 회차 → 동일 자료 재조회 순서로 시험한다.

**기대 결과:** 5번만 1이다. N대가 같은 건을 보고해도 사건 수는 N이 아니다.

**관찰:** 독립 결과, 노드별 양수, 첫 관측·경보까지 지연을 확인한다. 실제 원장은 수정하지 않는다.

### T3 순서 역전

**입력:** 4번 종료 시 장벽 → 의미 오류 커밋 → 5번 재개, 다음에는 5번 직후 커밋 → 새 회차 순서로 시험한다.

**기대 결과:** 기본 격리의 5번 시작 시점에 따라 그 회차는 1 또는 0이다. 변화가 끝난 다음 완전 회차는 반드시 1이다.

**관찰:** 5번 시작·커밋 순서와 고정 스냅샷 결과를 함께 남긴다. 서로 다른 시각의 결과를 한 시점 판정에 섞지 않는다.

### T4 시간 초과

**입력:** 이전 성공 → 감사 전용 시험 연결의 9번째 질의에만 지연을 주입해 문장 제한 초과 → 제거 → 재실행 순서로 시험한다.

**기대 결과:** SQLSTATE `57014`와 실패 1 증가, 10~18번 미실행, 이전 벡터와 완료 시각 보존. 정상 거래의 제한은 그대로다.

**관찰:** 시험 전용 연결에서 실제 30초 초과 1회, 그 외에는 별도 세션 100ms/지연 250ms(추정)로 검증한다. 풀 반환 전에 설정을 원복하거나 해당 시험 연결을 폐기한다.

### T5 부분 게시

**입력:** 정상 벡터 저장 → 양수 결과 생성 → 5번째 게이지 이후 수집·예외 → 다음 성공 순서로 시험한다.

**기대 결과:** 성공하지 않은 회차를 새 완전 결과로 표시하면 안 된다. 이전 시각에 새 일부 값이 섞이는지 검출한다.

**관찰:** 시험 MeterRegistry에서 새 게이지 등록 실패와 이미 등록된 게이지 갱신 사이 수집을 분리한다. 혼합이 보이면 게시 대안을 평가한다.

### T6 재시도·중복

**입력:** 같은 주문·환불을 각각 2개 노드에서 동시에 재시도 → 한쪽의 응답만 분실 → 같은 ID로 재조회 → 점검 순서로 시험한다.

**기대 결과:** 결제 시도와 주문 환불 ID별 최종 분개 각각 1개, 합계 불변이다. 중복 원천을 수익이나 두 개의 완료로 세지 않는다.

**관찰:** 요청 횟수, 처음 완료, 충돌, 재조회, 분개 수, 18개 결과. 결과가 불명일 때 새 거래, 새 환불을 만들지 않는다.

### T7 자원 고갈

**입력:** 시험 풀의 연결을 차지한 상태로 `refresh` 시작 → 500ms 획득 제한 경과 → 연결 해제 순서로 시험한다.

**기대 결과:** 연결 실패와 SQL 실패를 분리한다. 지난 성공 시각이 전진하지 않고 회복 후 새 결과가 있어야 한다.

**관찰:** 대기 깊이, 획득 시간, 타임아웃, 복구시간. 거래군에서 발생한 동일 실패도 유효한 간섭 증거다.

### T8 실행자 종료

**입력:** 9번 진입 또는 18번 종료와 게시 사이에 해당 시험 자식만 종료 → 동일 DB에 새 노드 기동 → 다음 실행 순서로 시험한다.

**기대 결과:** 게시 전 중단을 성공으로 세지 않는다. B/C의 재기동 노드는 첫 성공 전 모름 상태, D에서는 이전 완전 결과와 인수자가 식별되어야 한다.

**관찰:** 마지막 성공 나이, 프로세스 생존, 잔류 쿼리, 연결 수, 인수, 재게시 시각. 다른 앱과 공유 중인 DB를 재시작하지 않는다.

### T9 주기·재배포

**입력:** 설정된 기한 직전과 동일 시점, 직후(시험 시계 ±1ms, 추정)에 다시 기동하고 순차 및 동시 재배포에서 긴 점검을 유도한다.

**기대 결과:** 같은 앱의 고정 지연은 종료 뒤부터 계산하지만 B/C에서 다른 앱과 겹치는지는 별도로 확인한다. D의 이전 실행자는 새 결과를 덮지 못한다.

**관찰:** 실제 기동 편차, 고정 지연, 공통 중첩 구간, 실패 후 최초 정상 완료를 비교한다.

### T10 대량·편향

**입력:** 100만 분개, 4대, 동일 총량 → 별도 민감도에서 한 판매자에게 50%(추정) 집중 → 마감 배치 포함 재수행 순서로 시험한다.

**기대 결과:** 균등 입력 결과와 분리한다. 잔액 마감 직전·같은 커서의 항목 중복 합산, 거래 누락, 잔액 이상 0건이 목표다.

**관찰:** 판매자 잠금, 커서 지연, 쿼리별 temp read/write, 거래 종류별 p99·완료율, 마감 진행 여부를 확인한다.

### T11 신선도 경계

**입력:** 시각 0, 시계 역행, 같은 초 연속 성공, 실패 → 정상 노드 한 대와 낡은 한 대 → 수집 대상 소실 순서로 시험한다.

**기대 결과:** 기록 없음과 이상 0건을 구분한다. 낡은 양수 경보를 새 정상값 한 개로 해제하지 않는다.

**관찰:** 인스턴스별 나이, 성공 세대, `up`과 시계 오차, 알림 단위 시험. 시간 역행은 유효한 새 시각으로 보정하지 않는다.

### T12 재시도 폭주

**입력:** 주기 직전·직후 장애 제거 → 모든 노드 회복 → 같은 회차 신호 중복 전달 순서로 시험한다.

**기대 결과:** 병렬 재시도로 정상 거래를 굶기지 않는다. D에서는 유효한 게시자가 하나이고 실패를 새 성공으로 치환하지 않는다.

**관찰:** `th` 이후 시작·완료, 중복 시작과 취소 수, 미회복 노드 수, 원천별 최종 결과를 남긴다.

### 문제가 확인된 경우에만 바꿀 파일과 계약

**A/B, C 전제:** 프로덕션 API, DTO, 스키마, SQL, 마이그레이션 변경 없음. C는 인스턴스별 기존 초기 지연값만 시험용 프로필에 지정한다. 단순한 실패 후 자연 대기가 기한을 넘기면 `LedgerAuditMetrics.java`에서 로컬 중복 실행을 막고 한 번만 앞당기는 대안을 따로 비교한다. 예비값은 첫 실패 5~10초 분산 후 1회(추정)이며, 진행 중, 상시 장애, 명시적 비활성 상태에서는 겹치거나 무한 재시도하지 않는다. 이 변경의 효과를 C와 합치지 않는다.

**T5에서 혼합 게시가 관찰될 때:** `LedgerAuditMetrics.java`는 18개 중복, 누락을 검사하고 완성된 불변 `Snapshot(generation, checkedAt, findings)`만 교체하는 방식을 먼저 시험한다. 게이지 하나씩 읽는 수집은 참조 하나를 교체해도 한 수집 전체의 원자성을 보장하지 않는다. 한 번 읽은 스냅샷으로 한 번의 수집 결과를 만드는 수집기 또는 전후 세대 불일치를 거부하는 경로를 함께 검증한다. 게시 실패 전후에 정상 시각, 벡터, 상태의 조합을 검사한다.

**D의 격리 시제품:** 신규 `S/service/SettlementLedgerAuditRunService.java`, `S/service/impl/SettlementLedgerAuditRunServiceImpl.java`, `S/repository/SettlementLedgerAuditRunRepository.java`에 `tryClaim(slot)`, `publish(claim, report)`, `latestComplete()`를 둔다. 앱은 서비스에만 의존한다. 신규 `Atlas-application/src/main/resources/db/migration/V<next>__settlement_ledger_audit_head.sql` 후보에 `settlement_ledger_audit_head` 단일 키, 실행 슬롯, 증가 세대, 임의 토큰, 기한, 마지막 성공 세대, 시각, 18개 결과 JSON을 둔다. [소유권](../../config/module-table-ownership.txt) 34행 `app settlement settlement_*` 범위를 확인하고 신규 이름을 소유권 시험에 포함한다. 버전 번호는 병합 직전 중복 검사 후 배정한다. 임시 실험은 시험 전용 스키마만 쓴다.

**D 실행 계약:** 신규 설정안 `atlas.settlement.ledger-audit.mode=per-instance`를 기본으로 두고 `single`만 선점한다. DB 시각으로 해당 슬롯의 성공 없음과 소유 기한 만료를 조건으로 세대를 올려 짧게 커밋한다. 18개 조회 동안 선점 행 잠금은 유지하지 않는다. 간격 5초, 점유 30초, 갱신 10초(모두 추정)를 시작값으로 한다. 중간 갱신은 같은 세대, 토큰과 유효 기한에서만 허용하고 전체 실행 예산을 넘으면 연장하지 않는다. 남은 기한이 부족한 SQL은 새로 시작하지 않는다. 확인 실패나 소유권 상실 시 중단하고 실패로 남긴다.

**D 게시, 인수:** `slot + generation + token`이 같고 `lease_until > DB 현재 시각`인 소유자만 한 트랜잭션으로 완전한 결과, 시각, 성공 세대를 바꾼다. 완료와 동시에 선점을 끝낸다. 갱신 행 0개면 폐기하고 최신값을 읽는다. 슬롯 경계가 넘어도 미완료 전임자와 동시 선점하지 않는다. 새 소유자가 완료한 뒤 전임자의 응답이 늦게 돌아오는 시험을 둔다. 게시 직후 응답 분실은 해당 세대를 조회하며 같은 회차를 다시 게시하지 않는다. 모든 노드는 마지막 성공 시각을 그대로 읽고, 읽은 현재 시각을 성공 시각으로 쓰지 않는다. **읽기 자체가 언제나 한 번이라는 보장은 없다.** 중복 읽기 횟수와 유효한 게시 횟수를 분리한다.

## 관측·알림과 복구

타이밍은 프로세스 안에서 단조 시계, 프로세스 간에는 부모의 왕복 보정값과 DB 시각을 함께 쓴다. 노드별 보정 오차가 시작 허용폭보다 크면 중첩 시험을 다시 한다. `checkedAt` 기준 나이와 실제 첫 질의 시점 기준 나이를 모두 낸다. 실행시간이 긴 경우 완료 시각만 보면 읽은 데이터의 나이를 과소평가한다.

**수집:** `pg_stat_database`의 `blks_read/hit`, `temp_bytes`, 교착 변화, 가능할 때 `pg_stat_statements`의 질의별 호출, 실행시간, shared/temp 블록 증분, `pg_stat_activity` 대기 이벤트, 풀 active/pending/timeout, 프로세스 CPU, RSS, GC, 호스트 디스크 읽기를 수집한다. DB 블록 읽기와 물리 디스크 읽기는 같은 값이 아니다. 공유 통계를 초기화하지 말고 시작/끝 차이와 리셋 시각을 남긴다. 클라이언트 기록과 서버 집계가 다르면 호출 취소, 연결 실패를 먼저 대조한다.

기존 `settlement_ledger_audit_violations{check}`는 [대시보드](../../grafana/dashboards/atlas-domain-integrity.json)처럼 같은 DB별 최댓값을 본다. 인스턴스 합계는 중복이다. `settlement_ledger_audit_lastrunepochseconds`의 최댓값은 군 전체의 최신 성공이고 각 인스턴스의 나이와 다르다. `settlement_ledger_audit_refreshfailures_total` 증가, 성공 전 0, 시계열 없음, 노드 종료를 분리한다. 운영 가이드의 7,200초는 예시이지 보장이나 검증된 경보가 아니다.

[alerts.yml](../../observability/alerts.yml)과 [alerts.test.yml](../../observability/alerts.test.yml)에는 활성 대상에만 해당하는 알림안을 검증한다. 첫 실행 유예 뒤 무결과, `증가한 실패 수 > 0`, 정상 시각 `>0`인데 나이가 두 주기를 넘음, 양수 발견, 활성 대상 전체 소실을 따로 검증한다. 명시적 비활성은 경보 대상에서 제외한다. 생존 신호와 별도의 기대 대상 목록 없이는 모든 지표가 사라진 원인은 미확정이다.

**로그, 트레이스:** `runStarted → query[ordinal] → completed/failed → published/skipped`의 이전, 다음 성공 시각과 SQLSTATE를 기록한다. 거래는 `scheduled → admitted → finalize → committed → verified`를 연결한다. 실패 시 예외 분류와 재시도 여부, 지연 구간만 남기고 원문 SQL 인자, 민감 결제 식별자는 기록하지 않는다.

**복구:** 지연이 기준을 넘으면 새 시험 신호부터 중단하고 진행 중 거래를 대조한다. 점검 실패는 과거 정상, 마지막 시도, 현재 모름을 나눠 표시한다. 검출 시 자동 수정하지 말고 읽기 전용 사본에서 같은 파일로 재검증하고 운영 가이드의 조사 경로로 넘긴다. 롤백은 마지막 검증된 인스턴스별 초기 지연, 간격, 활성값을 복구한다. 원래 꺼져 있었다면 다시 끈 사실과 탐지 공백 담당자를 기록한다.

D 롤백은 신규 선점을 막고 실행 종료·기한 경과를 확인한 뒤 이전 세대의 게시 거절을 시험한다. 설정을 `per-instance`로 통일하고 새 18개 정상 결과를 확인한다. 혼합 버전 중에는 D로 전환하지 않는다. 부가 테이블은 즉시 제거하지 않고 구버전 동작과 감사 이력을 보존한다. 원장이나 기존 커서, 거래를 되감지 않는다.

## 실행 순서와 증거

아래 **후속 실행 명령**은 JDK 25와 Docker를 준비한 뒤 worktree 루트에서 실행한다. 계획 단계에서는 아래 기존 클래스와 태스크를 실행하지 않았으며, `bootJar`는 앱을 빌드할 뿐 기동하지 않는다.

```sh
unset ATLAS_TEST_SHARD ATLAS_DB_URL REAL_SANDBOX_OPT_IN PAYPAL_BASE_URL PAYPAL_CLIENT_ID PAYPAL_CLIENT_SECRET PAYPAL_WEBHOOK_ID BOK_ECOS_API_KEY ATLAS_PAYPAL_CAPTURE_BASE_URL
export ATLAS_TEST_FORKS=1
git rev-parse HEAD
java -version
docker version
./gradlew :Atlas-settlement:classes :Atlas-application:bootJar
./gradlew :Atlas-settlement:test --tests 'com.atlas.settlement.service.impl.SettlementPolicyTest' --tests 'com.atlas.settlement.service.impl.SettlementServiceImplTest'
./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.settlement.SettlementLedgerAuditIntegrationTest' --tests 'com.atlas.settlement.SettlementLedgerGuardIntegrationTest' --tests 'com.atlas.settlement.SettlementConcurrentLedgerInvariantIntegrationTest' --tests 'com.atlas.application.service.ledger.LedgerAuditMetricsIntegrationTest'
```

**신규 시험 구현 후에만** 같은 셸에서 아래를 쓴다. `ATLAS_AUDIT_1343_OUT`이 없으면 장시간 시험은 실행하지 않는다. `ATLAS_AUDIT_1343_MODE`는 `smoke`(확정 두 건, 정답 대조), `matrix`(A/B 9셀), `recovery`(T3~T12의 기한, 장애), `alternatives`(경합이 확인된 셀의 C/D)만 받는다. 누락, 오탈자는 실패시키고 skipped는 통과로 세지 않는다.

```sh
set -e
: "${ATLAS_LOCAL:?저장소의 로컬 산출물 루트 지정}"
out="$ATLAS_LOCAL/out/issue-1343/$(git rev-parse --short HEAD)-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$out"
./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.application.service.ledger.LedgerAuditFailureIntegrationTest'
for mode in smoke matrix recovery; do
  ATLAS_AUDIT_1343_OUT="$out/$mode" ATLAS_AUDIT_1343_MODE="$mode" ./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.settlement.LedgerAuditContentionIntegrationTest'
done
python3 Atlas-application/src/test/resources/ledger-audit-contention/analysis.py --root "$out" --seed 13430001
./gradlew :Atlas-application:test --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.ModuleBoundaryTest'
```

분석기가 간섭 판정과 재현 가능한 입력 manifest를 남기고 대안 시험 장치까지 갖췄을 때만 시행한다. 알림안을 바꾼 경우 [기존 검사 스크립트](../../observability/test-alert-rules.sh)를 사용한다.

```sh
ATLAS_AUDIT_1343_OUT="$out/alternatives" ATLAS_AUDIT_1343_MODE=alternatives ./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.settlement.LedgerAuditContentionIntegrationTest'
python3 Atlas-application/src/test/resources/ledger-audit-contention/analysis.py --root "$out" --seed 13430001
docker image inspect prom/prometheus:v3.5.0 >/dev/null && bash observability/test-alert-rules.sh
```

모드별 `manifest.json`, `inputs.sha256`, `audit.jsonl`, `transactions.jsonl`, `vectors.csv`, `db-before-after.json`, `plans/*.json`, `timeline.svg`, `decision.md`와 JUnit XML을 남긴다. 다음 Gradle 실행이 보고서를 덮기 전 시험 장치가 모드별 사본을 보관한다. 모드마다 실제 표본 수, 무효 사유, 재시도, 실패 로그, 누락된 환경값을 적는다.

후속 `docs/03-experiments/EXP-<next>-ledger-audit-contention.md`에는 가설과 반증, 쌍별 분포, 최대 중첩, 최신성과 거래 지연의 시간축, 실패 전후 18개 결과, 인계 시간, 남은 한계와 채택/기각 근거를 적는다. `docs/operations-guide.md`에 활성화 전 점검, 임계값, 장애 판독, 이전 설정 복귀 순서를 반영한다. 결정이 바뀌면 새 ADR 후보 및 결정 로그를 연결한다. EXP, ADR, Flyway 번호를 미리 확정하지 않는다. [PR 근거 서식](../../.github/PULL_REQUEST_TEMPLATE.md)에 맞춰 재현 가능한 결과만 추린다.

## 추적·위험·미결 질문

**선행, 후행:** #714는 단독 점검과 쓰기 가드, #848, PR #849는 판매자별 읽기 비용, #346은 만료, 복구 중복이다. 이번 대상은 전체 18개 점검의 동시성과 탐지 연속성이다. #1327과 무관하다. #1336은 연결 상한만 공유한다. 먼저 합쳐야 하는 변경은 없으며, 기준이 바뀌면 변경 후 전군을 다시 비교한다. #1337, #1342의 시험 JVM 실행 방식은 재사용 후보지만 승인이나 제공자 대역, 재배포 거래를 부하 입력으로 쓰지 않는다. #1334 등 다른 부하 실험과 같은 호스트에서 동시에 측정하지 않는다.

**난이도, 주요 위험:** 상. 작은 데이터는 중첩 표본이 부족하고 큰 데이터에서는 디스크, 캐시 상태가 순서 효과를 만든다. 쌍별 원자료와 관측 구간을 공개한다. 미리 급격한 성장률이 예상되는 작은 셀은 시작/끝 크기와 `Δ분개 / 시작 분개`를 남기고 짧은 동일 구간으로 교차 확인한다. 지연에 유리하도록 도착률이나 점검 수를 한 군에서만 낮추지 않는다.

**미결(Open question) 1:** 장애 해소부터 한 주기 안의 완료가 필수인가, 다음 예약 실행의 완료가 필수인가? 승인 전에는 전자를 적용하고 후자도 별도로 보고한다. 요구가 바뀌면 재시도 복잡도를 다시 평가한다.

**미결 2:** 앱별 최신성이 필요한가, 군 전체 마지막 정상 결과와 담당자 이력으로 충분한가? 둘 다 수집하고 운영자가 어떤 경보를 확인하는지 정하기 전에는 D를 기본값으로 두지 않는다.

**미결 3:** 실서비스의 판매자 쏠림, 환불 비율, 도착률, 가용 DB 자원은 얼마인가? 이번 합성 자료는 이 질문의 답을 주지 않는다. 운영 자료 없이도 우선 균등과 편향을 분리해 열화가 시작되는 구간을 제시하고 외삽하지 않는다.

## 완료 조건

- [ ] 18개 이름, 순서, 건수 및 수기 기대 벡터, 커밋된 의미 오류와 롤백 주입의 가시성 차이를 검증
- [ ] 정상, 경계, 장애, 동시성 T1~T12, 원천 거래별 단일 분개, 금액, 재고 결과와 미해결 건을 대조
- [ ] 9셀의 유효 교차 쌍, 기준 SHA, 장치, 입력 해시, 실제 겹침과 예열 제외 구간, 거래별 지연, 완료율, 풀 대기, DB 읽기, 검사별, 전체 시간과 마지막 성공 나이를 제시
- [ ] 장애 전후 결과, 첫 성공 전, 시계열 소실, 중복 재시도, 재시작, 회복 기한을 검증. 미측정, 불충분, 기준 미달은 성공 판정 제외
- [ ] B 유지 또는 C/D 채택, 기각 이유, 쿼리 후속 과제와 이전 설정 복귀의 검증 증거를 EXP, 운영 가이드에 연결. 불필요한 조정 기능은 미도입

## RDD 기록

**이력서 한 줄 초안:** 장부 점검이 결제와 환불 확정 및 이상 탐지를 늦출 위험을 분석하고, 분개 규모와 서버 수별로 거래 지연 및 검사 18개의 비용을 대조해 회복 조건까지 충족하는 최소 방식을 선택한다. 현행 방식, 시차 분산, 단일 실행을 비교한다. 추정 목표는 전체 점검 p95 15초 이내, 거래 p99 악화 10% 이내, 검출 누락과 오탐 0건이며 실제 성과는 아직 측정하지 않았다.

### 1. 지표 선택 근거

과거 단독 조회 중앙값이 2.1초였는데 왜 거래 확정 시각, 최장 실행자, 마지막 성공 나이까지 쟀는가?

### 2. 대안별 차이

초기 지연만 달리했을 때와 한 번에 한 서버만 실행할 때 총 읽기량, 최대 중첩, 운영 복잡도가 어떻게 달라지는가?

### 3. 장애 시 이전 결과

9번째 조회가 실패하거나 18번째 조회 뒤 담당자가 종료됐을 때 이전 정상 결과와 새 이상 0건을 어떻게 구분하고 언제 인수하는가?
