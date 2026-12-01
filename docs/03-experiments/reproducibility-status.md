# 대표 실험 재현성 현황

- 상태: ✓ 감사·문서화 완료(2026-12-01 등급 갱신). 이 PR도 Docker·Gradle·k6를 실행하지 않았고, 수치를 다시 재지 않았다. 등급은 이 문서 갱신 시점(2026-12-01)의 저장소·검증 기록 기준이다.
- 목적: 각 대표 수치가 **clone 후 문서의 명령으로** 다시 측정되는지, 아니면 판정·정확성만 재현되는지, 아니면 재현할 수 없는지를 구분해 적는다. 면접·리뷰에서 "이 숫자 어떻게 다시 확인하나"에 바로 답하기 위한 문서다.
- 방법: `git ls-files`, `git rev-list --all --objects`, `git cat-file`, 상대 링크 검사, 스크립트·원자료 존재 확인. Docker·Gradle·k6는 실행하지 않았다(정적 판정).
- 원자료 커밋 정책: [실험 체크리스트](experiment-checklist.md) 기준에 따라 원본 덤프는 커밋하지 않는다. 이 문서는 "무엇이 커밋되어 있는가"만 기록한다.

## 등급

| 등급 | 뜻 |
|---|---|
| A | clone + 문서 명령으로 핵심 수치가 재현된다 |
| B | clone + 문서 명령으로 **정확성·판정**은 재현되고, 성능 수치는 하네스 부재로 재측정만 가능하다 |
| B+ | B 중 구동 스크립트·SQL이 저장소로 이관돼 재측정 경로가 문서화됐으나, 원자료·fixture가 없어 문서 수치 재계산은 안 된다 |
| C | 스크립트와 원자료가 저장소에 없어 수치를 재현할 수 없다 |
| D | 문서에 적힌 명령 자체가 실패한다 |

## 대표 실험 9개

| 측정 주제 | 대표 실험 | 등급 | 근거 |
|---|---|---|---|
| 원장 증분 집계(9.7M행, 937.6→1.3 ms) | [EXP-115](EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md), [EXP-114](EXP-114-seller-statement-projection-and-transition-signals.md), [EXP-144](EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md) | B(정확성) / B(9.7M 재구성·방향) / A−(392k 방향) | 마감 경계·첫 쓰기 xid 틈은 `SellerLedgerBoundedReadIntegrationTest`, 마감 불일치 탐지는 `SettlementLedgerAuditIntegrationTest`의 `BALANCE_CHECKPOINT_DRIFT`가 검증한다. 2026-12-01에 판매자 락 안 환불 분개 구동기를 [`load-tests/settlement/ledger-driver/`](../../load-tests/settlement/ledger-driver/README.md)로 다시 써서 392k 판매자에서 before/after 방향을 재현했고(EXP-144), 같은 구동기의 `SCALE=9.7m`으로 항목 9,699,928행을 다시 만들어 1m 판매자에서 버퍼 138,571(원 138,633)과 방향을 재현했다. p50은 263~614 ms로 원 937.6 ms와 다르다. 9.7M 원 측정 구동기(`run_cell.sh`, `check_e.sql`, `cleanup.sql`, `restore_e.sql`)는 여전히 이력에 없다 |
| MVCC 체크포인트 경계 | EXP-115 | B | `SellerLedgerBoundedReadIntegrationTest`의 `foldNeverPassesAnUncommittedEntryOfAWriterUnderAnotherRole`와 `anEntryThatIsItsTransactionsFirstWriteHasItsXidBeforeItsIdClock`가 경계와 첫 쓰기 xid 틈을 검증한다 |
| 검색 tiering·조기 종료 | [EXP-126](EXP-126-product-search-common-gram-top-tier.md) | B+ | 비교 변형 SQL(A0·A1·A1F·A2·B1000)·측정 함수(`bench.sql`)·현재 S를 [`load-tests/catalog-search/variants/`](../../load-tests/catalog-search/variants/README.md)로 옮겼다. `S.sql`은 `extract-S.py`로 현재 `ProductRepository.searchPublic`에서 뽑는다. 질의 fixture 생성(`fixture-load.sql`)과 `bench_variant` 등록 스크립트, 320표본 원자료가 없어 문서 수치 재계산은 안 된다 |
| 결제 멱등·캡처 claim | [EXP-129](EXP-129-payment-provider-phase-claim-multi-instance.md), [EXP-119](EXP-119-paypal-request-id-retention.md) | B− | claim 시험은 커밋됨. 문서의 provider 호출 수 원자료는 없다 |
| 다중 인스턴스 2-JVM 계수 | [EXP-118](EXP-118-multi-instance-assumption-audit.md) | B | 인증 버스트·크래시·비용, 결제 경합, RR 프록시, JWT, PayPal stub 8개를 [`load-tests/multi-instance/auth/`](../../load-tests/multi-instance/auth/README.md)로 옮겼다(원본 이관, 이 PR에서 실행하지 않음). 실행에는 이관하지 않은 `app.sh`·`paypal.env`·`cpu.py`가 필요하고, 113/112 같은 2-JVM 호출 수 원자료는 저장소에 없다. 스크립트로 다시 재는 것만 가능하다 |
| 로그인 풀 붕괴 | [EXP-051](EXP-051-login-herd-connection-nesting.md) | B− | 시나리오를 [`load-tests/login-herd.js`](../../load-tests/login-herd.js)로 재작성했다(이 PR에서 실행하지 않음). 문서의 성공 수·p50/p95를 검증할 원자료는 없다. 중첩 연결 원인은 `LoginConnectionPoolIntegrationTest` 2건이 검증한다 |
| Kafka 첫 전달 순서 | [EXP-091](EXP-091-kafka-first-delivery-order.md), [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md) | B | 재현기와 실 스택 스크립트는 커밋됨. #836에서 원래 부하 조건의 `none` 모드 재시도가 108 시행-phase 위반 0(95% 상한 2.8%)을 기록했고, 재현기 단순화로 원 관측을 재현하지 못한 원인을 문서가 구분한다. `real` 모드 구동 스크립트와 260,925 분모를 만든 분석 스크립트는 이력에 없어 재계산 불가 |
| 동기 복제 손실·정족수 | [EXP-117](EXP-117-distributed-upgrade-candidates-reproduction.md) | B | C4 하네스를 [`load-tests/replication/`](../../load-tests/replication/README.md)으로 옮겼다. 결정 가드 시험은 커밋됨 |
| 분산 재고(분할 출고) | [EXP-054](EXP-054-location-split-allocation.md), [EXP-127](EXP-127-multi-account-low-stock-hoarding-mitigations.md) | A− | 분할 출고 시험이 커밋됨. 문서의 gradle 명령 패키지명 오류는 이 문서 작업에서 고쳤다 |

## 이번 작업에서 고친 것

- EXP-054의 `com.atlas.order.service.LocationAllocationPolicyTest` → `com.atlas.order.service.impl.LocationAllocationPolicyTest`(실제 선언 패키지).
- 2026-12-01: EXP-115의 판매자 락 안 환불 분개 구동기를 [`load-tests/settlement/ledger-driver/`](../../load-tests/settlement/ledger-driver/README.md)로 다시 써서 392k 판매자에서 before/after 방향과 버퍼 수를 쟀다([EXP-144](EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md)). 9.7M 값은 다시 재지 않았다.
- EXP-117 C4 하네스를 저장소로 옮기고 경로를 환경 변수로 바꿨다. 실행 명령은 `load-tests/replication/README.md`에 있다. 이 PR에서 다시 측정하지는 않았다.
- EXP-051의 조건으로 `load-tests/login-herd.js`를 재작성하고 EXP-051에서 링크했다. **이 PR에서 실행하지 않았고**, 문서에 없는 값은 스크립트의 `ASSUMPTIONS`에 적었다.
- 2026-12-01: EXP-118 하네스 8개를 [`load-tests/multi-instance/auth/`](../../load-tests/multi-instance/auth/README.md)로 옮겼다. 하드코딩 경로를 `ATLAS_REPO`·`ATLAS_MIA_OUT`로 바꿨고, 앱 기동·DB 준비(`app.sh`·`paypal.env`)와 `cpu.py`는 이관하지 않았다. **이 PR에서 실행하지 않았다.**
- 2026-12-01: EXP-123·EXP-126 변형 SQL(A0·A1·A1F·A2·B1000)과 `bench.sql`을 [`load-tests/catalog-search/variants/`](../../load-tests/catalog-search/variants/README.md)로 옮기고, 현재 S를 `extract-S.py`로 뽑아 `S.sql`로 고정했다. 측정 fixture·등록 스크립트는 이관 범위 밖이다.
- 2026-12-01: EXP-091·EXP-100 행에 #836의 `none` 모드 재시도 0/108과 미재현 원인 구분을 반영했다. 등급은 B 그대로다.

## 남은 격차와 가장 작은 수정

| 우선 | 격차 | 가장 작은 수정 | 비용 |
|---:|---|---|---:|
| 1 | EXP-115 9.7M의 시간 값(937.6 ms)은 호스트·계획·캐시에 민감해 같은 값으로 재현되지 않았다(이 호스트 263~614 ms). 읽는 양(버퍼)과 방향은 재현 | 배경 분개 mix(checkout·refund·payout)를 EXP-114와 같게 만들어 원 표·계획을 맞춘다 | 3~4시간 |
| 2 | EXP-051 시나리오는 재작성했지만 실행·원자료가 없다 | 같은 조건에서 한 번 실행해 k6 summary JSON을 남기고, 표와 같은지 비교 | 1시간 |
| 3 | EXP-118 실행에 필요한 `app.sh`·`paypal.env`·`cpu.py`가 저장소에 없다 | 세 파일을 `load-tests/multi-instance/auth/`로 옮기고 안의 경로를 `ATLAS_MIA_OUT`로 바꾼다 | 1시간 |
| 4 | Kafka 260,925 분모 재계산 불가, `real` 모드 구동 스크립트도 없다 | 재현 가능한 `13/179 vs 0/179`만 주장하고 260,925는 빼기 | 10분 |
| 5 | EXP-126 질의 fixture(`fixture-load.sql`)와 `bench_variant` 등록 스크립트가 없다 | 두 파일을 `load-tests/catalog-search/variants/`로 옮기고 README 명령을 실행 가능하게 만든다 | 1시간 |

## 한계

- 정적 확인이라 "명령이 실제로 성공하는지"는 실행으로 확인하지 않았다. EXP-054의 오류는 패키지 선언으로 확정했다.
- 2026-12-01 이관본은 `python3 -m py_compile`로 문법만 확인했고, Docker·앱·DB가 필요한 실행은 하지 않았다.
- 외부 이슈·PR 링크는 열어 확인하지 않았다. 이 감사에서 확인한 상대 경로 링크에는 dead link가 없었다.
- 수치가 없는 B등급은 "다시 잴 수 있다"는 뜻이지 "같은 값이 나온다"는 보장이 아니다.
