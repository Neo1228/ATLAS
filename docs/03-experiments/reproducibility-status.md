# 대표 실험 재현성 현황

- 상태: ✓ 감사와 문서화 완료(2026-12-01 등급 갱신)
  - 이 PR에서도 Docker, Gradle 및 k6 미실행, 수치 미재측정
  - 등급은 이 문서 갱신 시점(2026-12-01)의 저장소와 검증 기록 기준
- 목적: 각 대표 수치의 재현 등급 구분 — **clone 후 문서 명령으로** 재측정 가능 / 판정과 정확성만 재현 가능 / 재현 불가. 면접과 리뷰에서 "이 숫자 어떻게 다시 확인하나"에 바로 답할 문서
- 방법: 정적 판정
  - `git ls-files`, `git rev-list --all --objects` 및 `git cat-file`, 상대 링크 검사, 스크립트와 원자료 존재 확인
  - Docker, Gradle 및 k6 미실행
- 원자료 커밋 정책: [실험 체크리스트](experiment-checklist.md) 기준에 따라 원본 덤프 미커밋. 이 문서는 "무엇이 커밋되어 있는가"만 기록

## 등급

| 등급 | 뜻 |
|---|---|
| A | clone + 문서 명령으로 핵심 수치 재현 |
| B | clone + 문서 명령으로 **정확성과 판정** 재현, 성능 수치는 하네스 부재로 재측정만 가능 |
| B+ | B 중 구동 스크립트와 SQL의 저장소 이관으로 재측정 경로 문서화. 원자료와 fixture 부재로 문서… |
| C | 스크립트와 원자료의 저장소 부재로 수치 재현 불가 |
| D | 문서 명령 자체의 실패 |

표 상세:

**B+** — 뜻

B 중 구동 스크립트와 SQL의 저장소 이관으로 재측정 경로 문서화.
원자료와 fixture 부재로 문서 수치 재계산 불가

## 대표 실험 9개

| 측정 주제 | 대표 실험 | 등급 | 근거 |
|---|---|---|---|
| 원장 증분 집계(9.7M행, 937.6→1.3 ms) | 링크 상세 | B(정확성) / B(9.7M 재구성과 방향) / A−(392k 방향) | 링크 상세 |
| MVCC 체크포인트 경계 | EXP-115 | B | `SellerLedgerBoundedReadIntegrationTest`의… |
| 검색 tiering 및 조기 종료 | [EXP-126](EXP-126-product-search-common-gram-top-tier.md) | B+ | 링크 상세 |
| 결제 멱등과 캡처 claim | 링크 상세 | B− | claim 시험 커밋. 문서의 provider 호출 수 원자료 부재 |
| 다중 인스턴스 2-JVM 계수 | [EXP-118](EXP-118-multi-instance-assumption-audit.md) | B | 링크 상세 |
| 로그인 풀 붕괴 | [EXP-051](EXP-051-login-herd-connection-nesting.md) | B− | 링크 상세 |
| Kafka 첫 전달 순서 | [EXP-091](EXP-091-kafka-first-delivery-order.md) | B | 재현기와 실 스택 스크립트 커밋. #836에서 원래 부하 조건의 `none` 모드 재시도가 108… |
| 동기 복제 손실과 정족수 | 링크 상세 | B | 링크 상세 |
| 분산 재고(분할 출고) | [EXP-054](EXP-054-location-split-allocation.md) | A− | 분할 출고 시험 커밋. 문서의 gradle 명령 패키지명 오류는 이 문서 작업에서 수정 |

표 상세:

**원장 증분 집계(9.7M행, 937.6→1.3 ms)** — 대표 실험

[EXP-115](EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md), [EXP-114](EXP-114-seller-statement-projection-and-transition-signals.md), [EXP-144](EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md)

**원장 증분 집계(9.7M행, 937.6→1.3 ms)** — 근거

마감 경계와 첫 쓰기 xid 틈은 `SellerLedgerBoundedReadIntegrationTest`
마감 불일치 탐지는 `SettlementLedgerAuditIntegrationTest`의 `BALANCE_CHECKPOINT_DRIFT`가 검증.
2026-12-01에 판매자 락 안 환불 분개 구동기를 [`load-tests/settlement/ledger-driver/`](../../load-tests/settlement/ledger-driver/README.md)로 다시 써서 392k 판매자에서 before/after 방향 재현(EXP-144).

같은 구동기의 `SCALE=9.7m`으로 항목 9, 699, 928행 재생성, 1m 판매자에서 버퍼 138
571(원 138, 633)과 방향 재현.
p50은 263~614 ms로 원 937.6 ms와 상이.

9.7M 원 측정 구동기(`run_cell.sh`, `check_e.sql`, `cleanup.sql`, `restore_e.sql`)는 여전히 이력에 부재

**MVCC 체크포인트 경계** — 근거

`SellerLedgerBoundedReadIntegrationTest`의 `foldNeverPassesAnUncommittedEntryOfAWriterUnd
erAnotherRole`와 `anEntryThatIsItsTransactionsFirstWriteHasItsXidBeforeItsIdClock`가 경계와 첫
 쓰기 xid 틈을 검증

**검색 tiering 및 조기 종료** — 근거

비교 변형 SQL(A0, A1, A1F, A2과 B1000) 및 측정 함수(`bench.sql`) 및 현재 S를 [`load-tests/catalog-search/variants/`](../../load-tests/catalog-search/variants/README.md)로 이관.
`S.sql`은 `extract-S.py`로 현재 `ProductRepository.searchPublic`에서 추출.
질의 fixture 생성(`fixture-load.sql`), `bench_variant` 등록 스크립트와 320표본 원자료 부재로 문서 수치 재계산 불가

**결제 멱등과 캡처 claim** — 대표 실험

[EXP-129](EXP-129-payment-provider-phase-claim-multi-instance.md), [EXP-119](EXP-119-paypal-request-id-retention.md)

**다중 인스턴스 2-JVM 계수** — 근거

인증 버스트, 크래시와 비용, 결제 경합, RR 프록시
JWT, PayPal stub 8개를 [`load-tests/multi-instance/auth/`](../../load-tests/multi-instance/auth/README.md)로 이관(원본 이관, 이 PR 미실행).
실행에는 미이관 `app.sh`, `paypal.env` 및 `cpu.py` 필요, 113/112 같은 2-JVM 호출 수 원자료는 저장소에 부재.

스크립트 재측정만 가능

**로그인 풀 붕괴** — 근거

시나리오를 [`load-tests/login-herd.js`](../../load-tests/login-herd.js)로 재작성(이 PR 미실행).
문서의 성공 수와 p50/p95 검증용 원자료 부재.
중첩 연결 원인은 `LoginConnectionPoolIntegrationTest` 2건이 검증

**Kafka 첫 전달 순서** — 대표 실험

[EXP-091](EXP-091-kafka-first-delivery-order.md), [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md)

**Kafka 첫 전달 순서** — 근거

재현기와 실 스택 스크립트 커밋.
이슈 #836에서 원래 부하 조건의 `none` 모드 재시도가 108 시행-phase 위반 0(95% 상한 2.8%) 기록
재현기 단순화로 원 관측 미재현 원인은 문서가 구분.

`real` 모드 구동 스크립트와 260,925 분모 생성 분석 스크립트는 이력에 부재로 재계산 불가

**동기 복제 손실과 정족수** — 대표 실험

[EXP-117](EXP-117-distributed-upgrade-candidates-reproduction.md)

**동기 복제 손실과 정족수** — 근거

C4 하네스를 [`load-tests/replication/`](../../load-tests/replication/README.md)으로 이관.
결정 가드 시험 커밋

**분산 재고(분할 출고)** — 대표 실험

[EXP-054](EXP-054-location-split-allocation.md), [EXP-127](EXP-127-multi-account-low-stock-hoarding-mitigations.md)

## 이번 작업에서 고친 것

- EXP-054의 `com.atlas.order.service.LocationAllocationPolicyTest` → `com.atlas.order.service.impl.LocationAllocationPolicyTest`(실제 선언 패키지)
- 2026-12-01: EXP-115의 판매자 락 안 환불 분개 구동기를 [`load-tests/settlement/ledger-driver/`](../../load-tests/settlement/ledger-driver/README.md)로 다시 써서 392k 판매자에서 before/after 방향과 버퍼 수 측정([EXP-144](EXP-144-exp-115-ledger-driver-rewrite-and-392k-direction.md)). 9.7M 값은 미재측정
- EXP-117 C4 하네스의 저장소 이관과 경로의 환경 변수화
  - 실행 명령은 `load-tests/replication/README.md` 참조
  - 이 PR 미재측정
- EXP-051의 조건으로 `load-tests/login-herd.js` 재작성, EXP-051에서 링크. **이 PR 미실행**, 문서에 없는 값은 스크립트의 `ASSUMPTIONS`에 기록
- 2026-12-01: EXP-118 하네스 8개를 [`load-tests/multi-instance/auth/`](../../load-tests/multi-instance/auth/README.md)로 이관
  - 하드코딩 경로를 `ATLAS_REPO` 및 `ATLAS_MIA_OUT`로 변경, 앱 기동과 DB 준비(`app.sh` 및 `paypal.env`)와 `cpu.py`는 미이관
  - **이 PR 미실행**
- 2026-12-01: EXP-123과 EXP-126 변형 SQL(A0/A1/A1F/A2/B1000)과 `bench.sql`을 [`load-tests/catalog-search/variants/`](../../load-tests/catalog-search/variants/README.md)로 이관, 현재 S를 `extract-S.py`로 추출해 `S.sql`로 고정. 측정 fixture 및 등록 스크립트는 이관 범위 밖
- 2026-12-01: EXP-091과 EXP-100 행에 #836의 `none` 모드 재시도 0/108과 미재현 원인 구분 반영. 등급은 B 유지

## 남은 격차와 가장 작은 수정

| 우선 | 격차 | 가장 작은 수정 | 비용 |
|---:|---|---|---:|
| 1 | EXP-115 9.7M의 시간 값(937.6 ms)은 호스트, 계획과 캐시에 민감해 같은 값으로 미재현(이… | 배경 분개 mix(checkout, refund 및 payout)를 EXP-114와 동일하게 만들어 원… | 3~4시간 |
| 2 | EXP-051 시나리오는 재작성했지만 실행과 원자료 부재 | 같은 조건에서 한 번 실행해 k6 summary JSON 기록, 표와 일치 여부 비교 | 1시간 |
| 3 | EXP-118 실행에 필요한 `app.sh`, `paypal.env` 및 `cpu.py`가 저장소에 부재 | 세 파일을 `load-tests/multi-instance/auth/`로 이관, 내부 경로를… | 1시간 |
| 4 | Kafka 260,925 분모 재계산 불가, `real` 모드 구동 스크립트도 부재 | 재현 가능한 `13/179 vs 0/179`만 주장, 260,925 제외 | 10분 |
| 5 | EXP-126 질의 fixture(`fixture-load.sql`)와 `bench_variant` 등록… | 두 파일을 `load-tests/catalog-search/variants/`로 이관, README 명령의… | 1시간 |

표 상세:

**1** — 격차

EXP-115 9.7M의 시간 값(937.6 ms)은 호스트, 계획과 캐시에 민감해 같은 값으로 미재현(이 호스트 263~614 ms).
읽는 양(버퍼)과 방향은 재현

**1** — 가장 작은 수정

배경 분개 mix(checkout, refund 및 payout)를 EXP-114와 동일하게 만들어 원 표와 계획 일치

**3** — 가장 작은 수정

세 파일을 `load-tests/multi-instance/auth/`로 이관, 내부 경로를 `ATLAS_MIA_OUT`로 변경

**5** — 격차

EXP-126 질의 fixture(`fixture-load.sql`)와 `bench_variant` 등록 스크립트 부재

**5** — 가장 작은 수정

두 파일을 `load-tests/catalog-search/variants/`로 이관, README 명령의 실행 가능화

## 한계

- 정적 확인이라 "명령이 실제로 성공하는지"는 실행으로 미확인. EXP-054의 오류는 패키지 선언으로 확정
- 2026-12-01 이관본은 `python3 -m py_compile`로 문법만 확인, Docker, 앱과 DB가 필요한 실행은 미실행
- 외부 이슈와 PR 링크는 미확인. 이 감사에서 확인한 상대 경로 링크에는 dead link 부재
- 수치가 없는 B등급은 "다시 잴 수 있다"는 뜻이지 "같은 값이 나온다"는 보장 밖
