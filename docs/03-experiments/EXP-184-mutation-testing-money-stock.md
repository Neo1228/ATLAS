# EXP-184: 돈·재고 불변식 테스트의 mutation testing

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `N/A: 요청 부하 없음(PIT는 테스트 실행)`, VU `PIT threads 2`, S/P `N/A`

- 상태: 측정 완료(1차). 2차(PostgreSQL 통합 시험 포함)는 실행 실패, 아래 결과 절 참조
- 날짜: 2026-12-10
- 관련:
  - [#1235](https://github.com/Neo1228/ATLAS/issues/1235)
  - [EXP-179](EXP-179-refund-money-invariants.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md), [ADR-0162](../02-decisions/adr/ADR-0162-refund-cap-db-guard.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | N/A: 요청 트래픽 없는 테스트 품질 측정 |
| rate | N/A: 부하 생성기 0개. 변수는 mutant 수와 테스트 실행 시간 |
| VU/thread | PIT minion thread 2, Gradle test fork 1 |
| duration | 모듈별 PIT 실행 시간(초), 사전 등록 예산은 모듈 10분, 1차 전체 30분 |
| dataset | 운영 코드 클래스 약 15개(아래 범위 표), 호스트 JDK 25 |
| 공식 | `score = KILLED+TIMED_OUT / (KILLED+TIMED_OUT+SURVIVED+NO_COVERAGE)`, 동치 제외 점수는 분모에서 동치 판정 mutant 제외 |
| 판정 | 아래 "임계값과 판정 규칙" |
| 한계 | mutant 수가 작은 클래스는 점수 한 칸이 크게 움직임. 단일 호스트 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제

- 돈·재고 불변식에는 PostgreSQL 통합 시험과 [EXP-179](EXP-179-refund-money-invariants.md) hazard 시험이 있으나, **시험이 틀린 구현을 잡는지**는 측정한 적 0건
- 커버리지가 보증하는 범위: 코드 실행 여부
  - 결과 단정 여부는 보증 대상 밖
  - 이 저장소의 커버리지 gate: 의도적 미설정(AGENTS.md)
- 질문: 가장 위험한 순수, 상태 로직에 변이(seeded fault)를 심으면 몇 개가 살아남는가
  - 생존자는 동치, 미검증 분기, 약한 단정 중 무엇인가
  - 돈, 재고 의미를 가진 생존자를 죽이는 시험을 쓰면 점수가 얼마나 오르는가

### 사전 등록 시점에 알고 있던 것

- 시험 수(`git ls-tree` 기준 `src/test` Java 파일): atlas-application 212, atlas-payment 22, atlas-order 20, atlas-settlement 9, atlas-admission 4, atlas-inventory-location 5, atlas-inventory 3
- 모듈 안 빠른 시험이 이름으로 가리키는 클래스(`grep -w`, 모듈 시험 수 / application 시험 수): FxConversionService 7/6, OrderItem 7/1, OrderRefundServiceImpl 4/0, CartCheckoutServiceImpl.AllocationPolicy 1/1, SettlementPolicy 2/1, PayoutFxServiceImpl 3/4, SettlementServiceImpl 1/0, InventoryServiceImpl 1/0, AdmissionServiceImpl 1/3, PaymentRefunds 1/3, InventoryReservationServiceImpl 0/0
- `CartCheckoutServiceImpl.allocateCouponDiscount`(쿠폰 할인 배분, `private static`)는 이름으로 가리키는 시험 0건
- PIT 실행 가능성은 범위 밖 클래스(`AdmissionLimits`)로만 확인했고 점수는 사전 등록 대상이 아님(방법 절)

## 방법과 도구

### PIT 실행 방법 (측정 전 확인한 사실)

- `info.solidsoft.pitest` Gradle plugin 1.19.0 + PIT 1.30.2 + `pitest-junit5-plugin` 1.2.3의 Gradle 9.8.2, JDK 25 toolchain 실행 확인(`AdmissionLimits` 41 mutant, 9초)
- 저장소 `build.gradle`에 plugin을 넣지 않고 **init script**(`config/pitest/pitest.init.gradle`)로만 연결
  - 일반 `build`/`check`는 이 파일을 읽지 않으므로 CI 시간과 의존 해석에 영향 0건
  - Docker 컨테이너 우회와 호스트 설치는 불필요(plugin·PIT jar는 Gradle 의존 캐시로 내려받음)
- 첫 시도 함정: `targetTests` 미지정이면 mutant 14개를 만들고도 `Ran 0 tests`로 끝남(모든 mutant가 `NO_COVERAGE`로 보임). init script가 `targetTests=com.atlas.*`를 기본으로 지정
- mutator 그룹 `STRONGER` = DEFAULTS(Conditionals Boundary, Increments, Invert Negatives, Math, Negate Conditionals, Void Method Calls, Empty/False/True/Null/Primitive returns) + Remove Conditionals(EQUAL_ELSE) + Experimental Switch. 출처: [pitest.org mutators](https://pitest.org/quickstart/mutators/)
- 타임아웃: `timeoutConstInMillis=8000`, `timeoutFactor=2.0`. 빠른 시험 클래스에서 무한 루프 mutant를 `TIMED_OUT`(= 검출)으로 집계
- 클래스 안 일부 메서드(예: `CartCheckoutServiceImpl.allocateCouponDiscount`)만 볼 때는 PIT XML의 `mutatedMethod`로 메서드별 점수를 따로 집계(대형 오케스트레이션 클래스 전체 점수의 희석 방지)

### 1차 / 2차

| 차수 | 시험 | 대상 |
|---|---|---|
| 1차 | 모듈 안 빠른 시험(Testcontainers 시험 `excludedTestClasses`로 제외) | 아래 범위 표 전체 |
| 2차 | SQL·트랜잭션 경계에 로직이 있는 클래스에 한해 선택한 PostgreSQL 통합 시험 포함 | 1차에서 시험이 없어 `NO_COVERAGE`가 지배한 클래스 중 1~2개 |

## 범위 (위험 × 시험 가능성으로 선택)

| 코드 | 모듈 | 클래스(메서드) | 지키는 불변식 | 핵심 |
|---|---|---|---|---|
| M1 | payment | `FxConversionService` | KRW→USD 센트 반올림, 부분 환불 센트 합 = capture 센트 | 예 |
| M2 | order | `OrderItem` | 라인 합계, 수량 환불 금액의 합 = 라인 합계, 쿠폰 배분 가드 | 예 |
| M3 | order | `CartCheckoutServiceImpl.allocateCouponDiscount` | 쿠폰 할인 배분 합 = 할인 총액, 모든 단위가 양수 환불 가능 | 예 |
| M4 | settlement | `SettlementPolicy` | fee + reserve + seller = gross, 버림 | 예 |
| M5 | settlement | `PayoutFxServiceImpl` | payout 센트 올림, 반올림 비용 한도 1% | 예 |
| S1 | order | `CartCheckoutServiceImpl.AllocationPolicy` | 재고 배분 합 = 요구 수량, 분할은 필요할 때만 | 예 |
| O1 | order | `OrderRefundServiceImpl` | 환불 기록 합, 환불 대상 라인 금액 | 오케스트레이션 |
| O2 | order | `LocationRestockServiceImpl` | 환불 후 재고 복원량 | 오케스트레이션 |
| O3 | payment | `PaymentRefunds` | 누적 환불 센트 계산 호출, 환불 합계 가드 | 오케스트레이션 |
| O4 | settlement | `SettlementServiceImpl` | 원장 분개 금액 | 오케스트레이션 |
| O5 | inventory | `InventoryServiceImpl` | 예약, 해제, 이동 재고 산술 | 오케스트레이션 |
| O6 | admission | `AdmissionServiceImpl` | 구매 자격, 슬롯 수 | 오케스트레이션 |
| O7 | inventory-location | `InventoryReservationServiceImpl` | 예약, claim, release 재고 산술 | 오케스트레이션(2차 후보) |

- 핵심: 순수 계산 위주라 단위 수준 단정이 가능한 클래스(M1~M5, S1). 점수 임계값의 적용 대상
- 오케스트레이션: mock 위에서 저장소 호출을 엮는 클래스. VOID_METHOD_CALLS mutant가 많아 클래스 점수는 비교용, 임계값은 돈·재고 의미 생존자 처리에 적용

## 가설과 예측 (측정 전 고정, 결과 확인 뒤 변경 0건)

### H1: 빠른 시험만으로 얻은 점수의 편차

- P1: 범위 13개 중 1차 점수 70% 미만 클래스(또는 M3 메서드) ≥ 1개
- P1b: 1차 점수 70% 미만 클래스는 오케스트레이션 O1~O7 안에서 ≥ 4개. 이유: SQL이 로직을 가져가고 mock 시험이 호출 존재만 확인
- P1c: 핵심 M1, M2, M4, M5, S1의 1차 점수는 각각 ≥ 80%. 이유: 전용 단위 시험(EXP-179 이후 FX 시험 포함)이 해당 클래스를 직접 호출
- P1d: M3(쿠폰 할인 배분)의 1차 점수는 < 50%. 이유: 이름으로 가리키는 시험 0건, 간접 경로(`CheckoutBehaviorTest`)뿐

### H2: 생존자의 지배적 종류는 경계 조건

- P2: 핵심 집합의 생존자 중 Conditionals Boundary, Negate Conditionals, Remove Conditionals가 ≥ 50%
- P2b: 핵심 집합 생존자 중 동치로 판정하는 비율 ≤ 25%
- P2c: 핵심 집합 생존자 분류에서 "약한 단정"(줄은 지났으나 mutant 생존)이 "미검증 분기"(NO_COVERAGE)보다 다수

### H3: 진짜 결함 발견 건수

- P3: mutant가 진짜 결함(도달 불가 코드, 잘못된 동작)을 드러내는 건수는 0~1건. 0건이어도 실패가 아님(양의 결과: 시험이 건전하다는 증거)

### H4: 목표 시험으로 임계값에 도달

- P4: 핵심 집합 각 클래스의 2차 점수(동치 제외 분모) ≥ 85%
- P4b: 추가하는 시험 메서드는 총 ≤ 25개, 추가 시험 1개당 사망 mutant 중앙값 ≥ 2. 기계적 시험 증가 0건
- P4c: 추가·수정한 시험이 모듈 `test` 시간에 더하는 시간 < 5초/모듈

### H5: 비용

- P5: 1차 전체(모듈 6개) PIT 합계 ≤ 30분, 모듈당 ≤ 10분(thread 2, 호스트 load1 < 12 · VM load1 < 4 조건)
- P5b: 운영 결정 — 정기 job은 "범위 클래스를 건드리는 커밋이 최근 30일에 ≥ 10건이고 합계 실행 시간 ≤ 20분"일 때만 도입. 그렇지 않으면 수동 스크립트(`config/pitest/`)만 둠

## 임계값과 판정 규칙 (측정 전 고정)

| 항목 | 기준 |
|---|---|
| T1 | 범위 클래스 중 1차 점수 < 70% 클래스 ≥ 1개(= 빠른 시험이 틀린 구현을 놓치는 증거) |
| T2 | 핵심 M1~M5, S1의 최종 점수(동치 제외) ≥ 85%. 동치 제외는 mutant마다 서면 근거 필요 |
| T3 | 오케스트레이션 클래스: 돈, 재고 의미 생존자는 모두 (a) 시험으로 사살, (b) SQL, 통합 경계 소관이라 2차로 이관, (c) 동치 판정 — 셋 중 하나로 종결 |
| T4 | 1차 라운드에서 mutant 분류표와 점수를 먼저 기록하고, 그 후 시험을 씀. 사후에 예측·임계값을 고치지 않고 어긋나면 "예측과 다름"으로 기록 |
| T5 | 진짜 결함 발견 시 회귀 시험은 고치기 전 코드에서 실패하고 고친 코드에서 통과함을 둘 다 실행 |

### 분류 정의

| 분류 | 정의 | 조치 |
|---|---|---|
| 동치 | 어떤 입력에서도 관찰 가능한 동작이 동일. 대수적 논증 또는 경계값 전수 확인을 문서에 기록 | 제외 |
| 미검증 분기 | `NO_COVERAGE`, 또는 mutant가 바꾼 분기까지 도달하는 시험 0건 | 불변식 단정 시험 추가 |
| 약한 단정 | 시험이 줄을 지나지만 결과를 단정하지 않거나 경계값을 안 줌 | 경계 입력과 불변식 단정으로 보강 |
| 구현 결합 | 살아남은 이유가 호출 횟수·순서 mock 단정 위주 시험이 지키는 로직이 아니라서 | 시험 삭제 또는 동작 단정으로 대체(test-hygiene) |

## 시험 정리 원칙

- 새 시험은 불변식 단정(합 = 총액, 단조성, 경계값). 호출 횟수, SQL 문자열, mock 순서 단정 0건
- 새 시험이 기존 시험과 같은 mutant를 죽이면 새 시험 작성 생략, 중복이면 기존 쪽 축소
- 구현에 묶인 시험은 삭제 전 근거(어떤 동작이 그 시험에만 의존하는지)를 확인

## CI 편입 대안 (결정은 결과 후)

| 대안 | 비용 | 판정 기준 |
|---|---|---|
| 미도입 | 0 | 점수가 높고 범위 클래스 변경이 드묾 |
| nightly workflow | 실행 시간 × 30일 CI 분 | P5b 조건 충족 |
| 수동 스크립트 | 사람이 돌릴 때만 | 기본값. PR마다 도는 CI 분 추가 0건은 모든 대안에서 유지 |

## 시각화

- GUI: N/A
  - 시계열이나 상호작용 UI 산출물 0건
  - PIT HTML 리포트는 시험 코드 산출 HTML이라 증거로 미사용
  - 증거는 EXP 안의 전후 점수 표와 mutant 분류표
- PIT·CI 실행 시간이 의미 있는 시계열이 되면 Grafana로 재평가. 시계열 조작 0건

## 범위 밖

- 저장소 전체 점수, 커버리지 gate 도입, PIT를 `check`에 연결
- 외부 상용 mutator(arcmutate)
- aiops 모듈, 프런트엔드

## 환경 기록 (측정마다)

- 호스트 load1, VM load1(`colima ssh -- uptime`), aiops 컨테이너 수, `measure-lock.sh` 보유 여부, PIT/plugin/JDK 버전을 결과 절에 기록

## 결과

### 실행 조건

| 항목 | 값 |
|---|---|
| 코드 기준 | `origin/main` 7ba314b9(운영 코드 변경 0건) + 이 문서 |
| 도구 | PIT 1.30.2, gradle-pitest-plugin 1.19.0, pitest-junit5-plugin 1.2.3, mutator `STRONGER`, thread 2 |
| 실행 환경 | JDK 25.0.5.1 (Homebrew openjdk@25), Gradle 9.8.2 |
| 실행 방법 | `config/pitest/run.sh <범위> base 2`(범위마다 `measure-lock.sh` 잠금) |
| 부하 | 범위 시작 시점 host load1 3.49~6.38, VM load1 0.57~2.74, aiops 컨테이너 0개 |
| 시험 | 모듈 안 빠른 시험(1차). `inventory-location`은 Testcontainers 시험 2개 제외 |

### 표 1. 1차 기준선(before): 빠른 시험만

mutant 상태 집계는 PIT `mutations.xml`에서 `config/pitest/report.py`로 계산. 점수 = 검출(KILLED+TIMED_OUT) / (검출 + 생존 + 미커버). 미커버 = 어떤 빠른 시험도 그 줄을 지나지 않음

| 코드 | 대상 | mutant | 검출 | 생존 | 미커버 | 점수 |
|---|---|---:|---:|---:|---:|---:|
| M1 | FxConversionService | 25 | 17 | 8 | 0 | 68.0% |
| M2 | OrderItem | 57 | 36 | 21 | 0 | 63.2% |
| M3 | CartCheckoutServiceImpl.allocateCouponDiscount (메서드) | 20 | 0 | 0 | 20 | 0.0% |
| M4 | SettlementPolicy | 37 | 23 | 12 | 2 | 62.2% |
| M5 | PayoutFxServiceImpl | 38 | 17 | 21 | 0 | 44.7% |
| S1 | CartCheckoutServiceImpl.AllocationPolicy | 26 | 23 | 3 | 0 | 88.5% |
| O1 | OrderRefundServiceImpl | 334 | 113 | 92 | 129 | 33.8% |
| O2 | LocationRestockServiceImpl | 105 | 27 | 25 | 53 | 25.7% |
| O3 | PaymentRefunds | 185 | 1 | 1 | 183 | 0.5% |
| O4 | SettlementServiceImpl | 177 | 85 | 55 | 37 | 48.0% |
| O5 | InventoryServiceImpl | 268 | 37 | 41 | 190 | 13.8% |
| O6 | AdmissionServiceImpl | 330 | 73 | 95 | 162 | 22.1% |
| O7 | InventoryReservationServiceImpl | 202 | 0 | 0 | 202 | 0.0% |

- M3은 `CartCheckoutServiceImpl` 전체 점수가 아니라 `allocateCouponDiscount` 메서드의 mutant 20개만 센 값. 클래스 전체는 mutant 297개 중 4개 검출(1.3%)
- 실행 시간(PIT + Gradle, 데몬 예열 상태): 범위 13개 합계 168초, 최대 `admission` 88초(시험 안의 `Thread.sleep` 2.1초가 mutant마다 반복). 나머지는 3~14초

### 기준선 예측 판정

| 예측 | 판정 | 근거 |
|---|---|---|
| P1 (< 70% 클래스 ≥ 1) | 예측과 일치 | 13개 중 12개가 70% 미만(S1 88.5%만 이상) |
| P1b (오케스트레이션 O1~O7 중 < 70% ≥ 4개) | 예측과 일치 | 7개 전부 70% 미만(0.0~48.0%) |
| P1c (핵심 M1, M2, M4, M5, S1 각각 ≥ 80%) | 예측과 다름 | S1만 통과(88.5%). M1 68.0%, M2 63.2%, M4 62.2%, M5 44.7% |
| P1d (M3 < 50%) | 예측과 일치 | 0.0%(20/20 미커버) |
| P5 (합계 ≤ 30분, 모듈당 ≤ 10분) | 예측과 일치 | 합계 168초, 최대 88초 |

- P1c의 가정("전용 단위 시험이 있으면 핵심 순수 클래스는 80% 이상")은 기각. 전용 시험이 있는 M1, M2, M4, M5가 44.7~68.0%
- 같은 데이터에서 눈에 띄는 점(사전 등록 밖 관찰): M2 `OrderItem`에는 환불 합 = 줄 합계를 12 × 5종 × 모든 할인 전수 검사(10만 건 이상)하는 시험이 있는데도 63.2%. 전수 시험의 보호 대상은 `refundAmountWon` 산술이고, 생존 21개는 생성자·인자 가드 18개와 getter 3개(산술 줄 생존 0건)

### 표 2. 핵심 클래스(M1~M5, S1) 시험 보강 전후

핵심 6개의 보강 시험은 1회만 추가했고 그 뒤 핵심 시험은 변경 0건. 아래 점수는 전부 같은 시험 집합의 값

| 코드 | 대상 | 전 mutant | 전 점수 | 후 mutant | 후 점수 | 남은 생존 | 동치 판정 | 동치 제외 점수 |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| M1 | FxConversionService | 25 | 68.0% | 25 | 100.0% | 0 | 0 | 100.0% |
| M2 | OrderItem | 57 | 63.2% | 57 | 87.7% | 7 | 6 | 98.0% |
| M3 | allocateCouponDiscount (메서드) | 20 | 0.0% | 20 | 90.0% | 2 | 2 | 100.0% |
| M4 | SettlementPolicy | 37 | 62.2% | 37 | 89.2% | 4 | 4 | 100.0% |
| M5 | PayoutFxServiceImpl | 38 | 44.7% | 38 | 86.8% | 5 | 5 | 100.0% |
| S1 | CartCheckoutServiceImpl.AllocationPolicy | 26 | 88.5% | 26 | 100.0% | 0 | 0 | 100.0% |

- 전 점수는 표 1 값. 후 점수는 `config/pitest/run.sh`로 재측정한 `mutations.xml` 값
- M2의 동치 제외 점수 98.0% = 50 / (50 + 1). 남은 1개는 getter(`productName`)로, getter는 시험 대상이 아니라는 AGENTS.md 기준에 따라 미추가

### 표 3. 핵심 클래스 생존자 분류와 근거

동치 판정은 "어떤 입력에서도 관찰 가능한 동작(결과, 예외 종류)이 같음"을 대수 논증과 수치 확인으로 보인 것만. 메시지 문자열만 다른 경우는 동치로 셈(메시지를 단정하면 구현 결합)

| mutant 위치 | 개수 | 분류 | 근거 |
|---|---:|---|---|
| OrderItem:58 `quantity <= 0 \|\| unitPriceWon <= 0` 경계·조건 제거 | 4 | 동치(중복 가드) | 수량 또는 단가가 0 이하이면 줄 총액 ≤ 0이라 바로 아래 `couponDiscountWon >= grossAmountWon`이 같은 `IllegalArgumentException`을 던짐 |
| OrderItem:62 `couponDiscountWon >= grossAmountWon` 경계·조건 제거 | 2 | 동치(중복 가드) | 할인 ≥ 줄 총액이면 `ceil(할인/수량) ≥ 단가`라 65~67행의 단위 환불 가드가 같은 예외를 던짐 |
| OrderItem:85 `productName()` 빈 문자열 반환 | 1 | getter | 시험 미추가 대상(AGENTS.md) |
| CartCheckoutServiceImpl:537 `discountAmountWon >= subtotalWon` 경계·조건 제거 | 2 | 동치(도달 불가 + 중복 가드) | 호출부(430행)가 할인 ≥ 대상 소계를 먼저 거절하고, 설령 들어와도 569행 단위 환불 가드가 `OrderException`(INVALID_REQUEST)을 던짐 |
| SettlementPolicy:30, :33 `rateBps > 10_000` 조건 제거 | 2 | 동치(중복 가드) | 개별 요율 > 10,000 bps이면 다른 요율 ≥ 0이라 37행 합계 가드가 같은 예외를 던짐. 음수 쪽(`< 0`)은 시험으로 사살 |
| SettlementPolicy:66 `seller < 0` 조건 제거 | 1 | 동치(도달 불가) | 내림 두 번의 합은 `gross × (fee+reserve)/10,000 ≤ gross`. 요율 격자 `fee 0~10,000 × reserve 0~(10,000−fee) × gross 7종`에서 위반 0건 |
| SettlementPolicy:74 `rateBps == 0` 단축 제거 | 1 | 동치(최적화) | 요율 0이면 BigDecimal 곱·나눗셈도 0 |
| PayoutFxServiceImpl:18 `amountWon <= 0` 경계·조건 제거 | 2 | 동치(중복 가드) | 0원 입력은 `usdCents = 0`으로 26행에서 같은 예외 |
| PayoutFxServiceImpl:26 `usdCents <= 0` 경계·조건 제거 | 2 | 동치(도달 불가) | 18행을 통과한 양수 입력의 `ceil(원 × 100 / 환율) ≥ 1`. 환율 47종 × 금액 3,300종(총 155,053건)에서 `usdCents ≤ 0` 0건 |
| PayoutFxServiceImpl:29 `roundingExpenseWon < 0` 조건 제거 | 1 | 동치(도달 불가) | `usdCents ≥ 원 × 100 / 환율`이라 `ceil(usdCents × 환율 / 100) ≥ 원`. 같은 155,053건에서 음수 0건 |

- 동치로 판정한 mutant 17개 전부가 **방어 코드**(도달 불가이거나 다른 가드와 중복)
  - 이 가드들은 정책·입력 검증이 깨질 때를 대비한 이중 장치이며 결함이 아님
  - 삭제는 이 PR 범위 밖(mutation 점수를 위한 코드 삭제 0건)
- "약한 단정"(줄은 지나가나 결과를 단정하지 않음)과 "미검증 분기"(`NO_COVERAGE`)는 보강 전 기준으로: M1, M2, M4, M5, S1의 전 생존 mutant 67개 중 `NO_COVERAGE`는 M4 getter 2개뿐
  - 나머지 65개는 줄을 지나지만 경계값, 0값, 음수, null 입력을 주지 않아 살아남은 약한 단정
  - M3은 20개 전부 `NO_COVERAGE`

### 표 4. 오케스트레이션 클래스(O1~O7) 전후

시험 보강은 핵심 클래스 뒤에 환불, 재고, admission 경계 단정을 추가한 1회. 시험 파일 증설 0건

| 코드 | 대상 | mutant | 전 점수 | 후 점수 | 후 생존 | 후 미커버 |
|---|---|---:|---:|---:|---:|---:|
| O1 | OrderRefundServiceImpl | 334 | 33.8% | 40.7% | 74 | 124 |
| O2 | LocationRestockServiceImpl | 105 | 25.7% | 63.8% | 29 | 9 |
| O3 | PaymentRefunds | 185 | 0.5% | 16.2% | 32 | 123 |
| O4 | SettlementServiceImpl | 177 | 48.0% | 62.1% | 52 | 15 |
| O5 | InventoryServiceImpl | 268 | 13.8% | 42.9% | 51 | 102 |
| O6 | AdmissionServiceImpl | 330 | 22.1% | 46.1% | 78 | 100 |
| O7 | InventoryReservationServiceImpl | 202 | 0.0% | 0.0% | 0 | 202 |

- 7개 클래스 모두 점수가 올랐으나(O7만 0.0% 그대로) 85%에는 한참 못 미침
  - 후 생존, 미커버의 대부분은 `VOID_METHOD_CALLS`(저장소, 정산 호출 제거), 반환값 치환, 조건 제거로, mock 기반 시험이 "그 호출이 있었는가"를 단정하는 층
  - 이 층을 점수만 보고 채우면 호출 횟수, 순서 mock 단정이 늘고 AGENTS.md의 "구현 세부에 묶인 검증"으로 변질
  - 그래서 사전 등록의 T3 방침(돈, 재고 의미 생존자만 종결)에 따라 호출 제거, 반환값 mutant는 종결 대상에서 제외
- 돈, 재고 산술 의미의 생존자(MathMutator, 경계)만 추려 분류. 후 상태 기준 남은 것:

| 위치 | 상태 | 분류 | 근거 |
|---|---|---|---|
| OrderRefundServiceImpl:209 `retryAttempts + 1` | 미커버 | 미검증 분기(2차 이관) | 재시도 회차 키 산술. `inspectedReturnRequest`는 반품 검수 SQL 경로라 통합 시험 소관 |
| OrderRefundServiceImpl:255 `item.quantity() - alreadyRefunded` | 미커버 | 미검증 분기(2차 이관) | 운영자 환불 대상 수량. 동일 |
| OrderRefundServiceImpl:222, 420, 615 경계 | 생존 | 약한 단정 | 운영자 신원 길이(128), 닫힌 반품 점유 수량 경계(`previouslyClaimed > quantity`)는 경계 입력 시험 부재. 420행은 정확히 한도까지 요청하는 시험이 필요하며 SQL 소관의 점유 계산과 함께 이관 |
| PaymentRefunds:182, 183 `provider 잔액 ≤ 0` | 생존 | 동치(메시지만 다름) | 잔액이 소진되면 192행 `providerRefundAmount <= 0` 가드가 같은 `INVALID_REQUEST`를 던짐 |
| PaymentRefunds:124, 314 | 생존·미커버 | 입력 가드 | 0원 환불은 시험으로 거절 확인. 해당 경계 mutant는 `amountWon <= 0`을 `< 0`으로 바꾸어도 0원이 192행의 0센트 가드로 같은 예외를 받아 동치 |
| LocationRestockServiceImpl:199 backoff 상한 경계 | 생존 | 동치 | `delay > maxBackoff`일 때만 maxBackoff, 같으면 같은 값 |
| InventoryServiceImpl:65, 77 `priority < 0` | 미커버 | 약한 단정(미추가) | 위치 CRUD는 재고 보존과 무관한 관리 입력 |
| AdmissionServiceImpl:82, 490, 510 | 생존 | 약한 단정·시간 경계 | 정책 K 범위, 만료 sweep 시간 예산 산술. 시계 의존 단정은 test-hygiene 기준으로 미추가 |
| SettlementServiceImpl:105 | 생존 | 동치 | 배분 합계 가드는 108~126행의 합계 비교와 겹침 |

- 위 분류 중 동치 판정 근거를 코드로 재현해 확인한 것은 PaymentRefunds:182~183(0센트 가드)뿐이며 나머지는 코드 읽기 기반(확신도 중)
- **진짜 결함 0건**
  - 도달 불가 방어 가드 17개는 결함이 아님
  - 따라서 코드 수정과 회귀 시험 0건(T5 해당 없음)

### 2차 실행(PostgreSQL 통합 시험 포함) 시도

- 범위 `inventory-location-it`(`InventoryReservationServiceImpl` + `InventoryReservationIntegrationTest`)를 `DOCKER_HOST`를 Colima 소켓으로 맞춰 실행
- 결과: PIT가 "1 tests did not pass without mutation when calculating line coverage"로 중단
  - mutant 0개 평가
  - 이 구성의 2차 점수 확보 실패
- 원인 미확정
  - 로그만으로는 컨테이너 기동 실패, PIT가 만드는 별도 JVM의 시험 격리, 시험 순서 중 무엇인지 구분 불가
  - 측정 잠금 대기가 약 2시간이라 재시도 불가
- 결과적으로 O7(재고 location 서비스 예약 산술)은 이 실험에서 0.0%로 남은 상태. 재시도 조건: 위 원인 파악 후 `config/pitest/run.sh it`로 재실행

### 예측 판정

| 예측 | 판정 | 근거 |
|---|---|---|
| P1, P1b, P1d | 예측과 일치 | 표 1 |
| P1c | 예측과 다름 | 기준선에서 S1만 80% 이상 |
| P2 (조건류 ≥ 50%) | 예측과 일치 | 핵심 집합 기준선 생존, 미커버 87개 중 조건, 경계류 75개(86%) |
| P2b (동치 ≤ 25%) | 예측과 일치 | 동치 17 / 87 = 19.5% |
| P2c (약한 단정 > 미검증 분기) | 예측과 일치 | 65 대 22 |
| P3 (진짜 결함 0~1) | 예측과 일치 | 0건 |
| P4 (핵심 6개 후 ≥ 85%) | 예측과 일치 | 동치 제외 전과 무관하게 원점수도 86.8~100.0% |
| P4b (시험 ≤ 25개, mutant 사살 중앙값 ≥ 2) | 예측과 다름 | 추가한 시험 메서드 43개(삭제 0개). 사살 중앙값은 미측정 |
| P4c (모듈 시험 시간 증가 < 5초) | 예측과 일치 | 새 시험 클래스별 시험 시간 0.7~1.8초 |
| P5, P5b | 예측과 일치 | 아래 비용 |
| T1, T2 | 통과 | |
| T3 (오케스트레이션 돈, 재고 생존자 종결) | 미충족 | 위 표 중 약한 단정, 미검증 분기를 닫지 못하고 2차 이관만 함(2차 실행 실패). 재검토 조건: 2차 실행 원인 파악 |

- P4b의 시험 43개 중 삭제한 시험 0개: 기존 시험 중 구현 세부에 묶여 지우라는 근거(중복, 불안정, 구현 결합)를 찾은 것 0건

### 비용과 CI 결정

| 항목 | 값 |
|---|---|
| 1차 기준선 PIT 합계(범위 13개) | 168초(최대 `admission` 88초) |
| 후 재측정 합계 | 약 160초(최대 `admission` 61초). 같은 범위 13개 |
| PIT가 모듈 테스트에 더하는 시간 | 0초(`build`, `check`가 PIT를 읽지 않음) |
| 새 시험이 `check`에 더하는 시간 | 클래스당 0.7~1.8초 |
| 범위 클래스를 건드린 커밋 | 최근 30일 18건 / 전체 99건(`git log`, 범위 클래스 13개) |

- 결정: **주 1회 + 수동 + 이 하네스 변경 PR에서만 도는 non-blocking workflow**(`.github/workflows/mutation-testing.yml`)
  - P5b 기준(커밋 ≥ 10건/30일, 합계 ≤ 20분) 충족
  - 대안 비교: 미도입(점수가 회귀해도 알 길이 없음), nightly(30일에 18건 변경이라 매일은 낭비), 수동만(잊힘)
  - PR마다 도는 CI 분 추가 0건
- 최소 점수 게이트(`scopes.txt`의 최소 점수 열)는 비워 둠: 임의 기준을 주장하지 않는다는 AGENTS.md 기준
  - 현재는 보고만 하고 값은 아티팩트로 남김
  - 재검토 조건: 핵심 6개가 5주 연속 85% 이상이면 해당 열에 85를 채움
- CI 실제 실행(GitHub `ubuntu-latest`, PR #1239의 workflow run): job 4분 12초(설정 캐시 읽기 전용, 범위 13개, 통과). 로컬 합계 약 160초보다 느린 것은 콜드 Gradle 의존 해석과 러너 CPU 차이로 추정(미분해)

## 시각화 결과

- GUI: N/A
  - 시계열이나 상호작용 UI 산출물 0건
  - PIT HTML 리포트는 시험 코드 산출 HTML이라 증거로 미사용
  - 증거는 이 문서의 전후 점수 표(표 1~4)와 생존자 분류(표 3)

## 한계와 재현

- 후 재측정 조건: host load1 5.20, VM load1 0.78, aiops 0개, 측정 잠금 보유 상태. 시간 값은 맥락용이고 결론은 mutant 수와 점수
- 점수는 PIT 1.30.2 `STRONGER` 기준이며 mutator를 바꾸면 값이 바뀜. `TIMED_OUT`은 검출로 집계
- 동치 판정 중 코드 읽기만으로 한 것은 확신도 중. 수치 격자로 확인한 것은 PayoutFxServiceImpl:26·29(155,053건)와 SettlementPolicy:66
- 재현: `config/pitest/run.sh all <태그>`(범위 13개). 원자료(`mutations.xml`)는 저장소 밖(`/tmp`, 각 모듈 `build/`)에 두고 커밋 대상에서 제외(experiment-artifacts)
- 삭제한 파일 0개
  - 증거 폴더 0개
  - 시험 파일: 추가 2개(`CartCheckoutCouponAllocationTest`, `PaymentRefundsTest`), 수정 10개
