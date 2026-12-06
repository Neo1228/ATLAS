# ADR-0084: Checkout TTL과 capture 목표

- 상태: 채택(제안 PR, 병합은 통합 담당)
  - 아래 p50/p95/p99와 처리량: **측정값이 아닌 목표(가정)**
- 날짜: 2026-11-25
- 관련: [ADR-0047](ADR-0047-abandoned-approval-deadline.md); [ADR-0083](ADR-0083-admission-operational-values-and-lock-failure.md); [EXP-033](../../03-experiments/EXP-033-remote-capacity-matrix.md); [EXP-037](../../03-experiments/EXP-037-tiny-node-to-scale-out.md); [EXP-038](../../03-experiments/EXP-038-scale-out-limits-and-infra.md); [EXP-085](../../03-experiments/EXP-085-fault-injection-repeated.md); [EXP-086](../../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md); [EXP-090](../../03-experiments/EXP-090-admission-lock-failure-and-tombstone-size.md)
- 추적: [Q-004](../../01-requirements/requirements-index.md#assumptions-and-open-questions); [Q-008](../../01-requirements/requirements-index.md#assumptions-and-open-questions); [D-151](../../00-governance/decision-log.md); [D-152](../../00-governance/decision-log.md); [Issue #641](https://github.com/Neo1228/ATLAS/issues/641)

## 문제

- D-030: checkout 10분을 "운영 TTL 아님"으로 규정
- Q-008: 부하 profile을 "SLO 해석 금지"로 규정
- 결과: 값 변경 판단 기준선(목표) 부재
- 배경: 실측 buyer 분포 부재로 기준선까지 부재한 상태 지속
- 이 ADR: **목표를 가정으로 명시**, 이후 실측의 목표 초과·미달 시 변경 기준 설정

## 사실 (라벨)

| 사실 라벨 | 출처 | 증거 |
|---|---|---|
| checkout window `PT10M`, approval TTL `PT30M`, 복구 window 24시간 | 설정 읽기 | `application.yml`, EXP-086 |
| authorization 29일 유효, capture 3일 honor 권장 | 문서·Sandbox 측정 | EXP-086 |
| 10분과 30분 window: honor 미사용 | 코드 읽기 | EXP-086 |
| 로컬 합성 AUTHORIZE-capture 지연 분포 | **`추가 검증`**(`load-tests/paypal-real-fault/`) | — |
| EXP-033 원격 4 vCPU/15.6 GiB, 앱 1대 | 측정(원격 러너) | EXP-033 |
| EXP-037 Apple Silicon, Docker VM 8 CPU/13.5 GiB | 측정(개발 머신) | EXP-037 |
| EXP-038 replica 3, 풀 5, 스텁 결제 | 측정, 스텁 PayPal | EXP-038 |
| EXP-085 앱 1, location 2, PostgreSQL 3, 40 req/s 14초 | 측정(공유 Docker VM) | EXP-085 |
| 한 Seller-SKU join 약 70/s, p99 1.36초, 최대 1.89초(풀 10) | 측정(공유 호스트) | EXP-090 |

- 복구 window: 재시도 8회, 최대 backoff 15분
- Sandbox `expiration_time`: 생성 + 29일(n=3)
- 24시간 복구 window: honor 3일보다 약 48시간 짧음, 절대 상한 증명 미실시
- **EXP-033**
  - 세션 2.78/11.12/44.48/s, HTTP 약 8.3/33/130 RPS
  - 세션 p95 57/41/37 ms, p99 71/69/118 ms, 오류 0
  - 44.48/s: 드롭 26/5,338(0.49%)
- **EXP-037**
  - 앱 1 vCPU: 20 it/s p95 791 ms, 드롭 2.1%
  - 2 vCPU: 20 it/s p95 7 ms, 드롭 0%
  - 2 vCPU: 40 it/s p95 76 ms, 드롭 0.5%
  - 앱 3 replica: 80 it/s p95 8 ms, 드롭 0%
- **EXP-038**: 체크아웃 p95 122 ms(PgBouncer 없이), 25.7 ms(PgBouncer, 결제 활성)
  - 결제 제출 p95 20~40.3 ms
- **EXP-085**
  - DB 재시작 뒤 첫 201까지 0.31~0.54초
  - 응답 유실 요청의 수렴 꼬리 19.5~21.4초, lease 30초와 일치(직접 측정 아님)
  - 응답받은 예약 유실 0

## 결정

### 1. 시간 값 (Q-004)

| 값 | 결정 | 근거, 가정 |
|---|---|---|
| checkout hold TTL | **10분 유지**(`atlas.checkout-window`, 연장 없음) | EXP-086: 10분 만료가 포기 slot의 34~76% |
| approval TTL | **30분 유지** | authorization 생성 전 구간이라 honor 무관(코드 읽기) |
| 결과 불명 복구 window | **24시간 유지**, honor 3일 대비 **마진 48시간** | 마진 24시간 미만 설정 금지 |
| authorization 마진 | 29일 대비 최대 24시간 소비, 마진 **28일**(승인 전 40분 소비 0) | 계산(EXP-086:486,495) |

- window 변경 실험, 포기 시 즉시 반환 경로: `가정`(변경 근거 부재 시 유지)
- 변경 근거 부재 시 유지가 최단순
- 현재 지위: "테스트 window"가 아닌 **V1 운영 값(가정)**
- T2 p95 약 80초(가정 모형)의 7.5배
- 절대 상한: 미증명
- capture: authorize 후 72시간 안을 운영 목표로 설정(아래)

### 2. AUTHORIZE → capture 목표

| 지표 | 목표 | 경계 정의 |
|---|---|---|
| 정상 경로 AUTHORIZE 제출 → capture 확정 지연 p50 / p95 / p99 | **2초 / 5초 / 10초** | 같은 요청 흐름 안, Sandbox·Live 왕복 포함, 현재 측정 미실시 |
| capture 확정 비율(승인 완료 buyer 기준, 결과 불명 복구 포함) | 24시간 안 **99.9%** | 나머지는 `NEEDS_REVIEW`(운영자) |
| `NEEDS_REVIEW` 운영자 처리 시한 | authorize 후 **48시간** 안 | honor 3일에서 24시간 여유, 코드 강제 아님 |
| 오류 예산 | 5xx, 시간 초과 **0.5%**(30일) | 아래 3절과 같은 값 |

- 같은 요청 흐름: `continueCapture`
- EXP-038 스텁 왕복: 14.6 ms
- 목표 성격: Sandbox 측정 0건 기반 가정
- 지연 실측 시점(첫 Sandbox/Live 판매, `load-tests/paypal-real-fault/`) → 목표를 측정값 + 여유로 교체

### 3. 단일 노드 데모 부하 계약 (Q-008, 가정)

- **범위**: 앱 1대(2 vCPU/2 GiB 이상) + PostgreSQL 1대, 단일 호스트, PayPal Sandbox
  - 운영 용량 약속 아님

| 항목 | 목표(가정) | 연결된 측정 |
|---|---|---|
| 지속 처리량 | **전체 도메인 세션 10/s(약 60 HTTP RPS)** | EXP-033 44.48 세션/s(130 RPS), 오류 0, 드롭 0.49% |
| 버스트 | 3배(30/s) 60초 | EXP-037 2 vCPU의 40 it/s 120초 견딤, 드롭 0.5% |
| 읽기 p95 / p99 | **100 ms / 300 ms** | EXP-038 목록 13, 검색 9, 상세 6 ms(p95, 측정) |
| 쓰기(checkout) p95 / p99 | **300 ms / 1,000 ms** | EXP-038 p95 122 ms와 25.7 ms, 둘 다 스텁 결제 |
| 결제 제출 p95 | **1.5초**(실제 PayPal 왕복 포함) | 스텁 40.3 ms ≠ PayPal 지연(EXP-038 명시) |
| 한 Seller-SKU join | **50/s**, p99 2초 | EXP-090 약 70/s, p99 1.36초(공유 호스트) |
| 오류 예산 | **0.5%**(5xx, 시간 초과, 드롭, 30일) | EXP-033 드롭 0.49%는 한계 부근이라 목표 하한 하향 배제 |
| 불변식 | oversell 0, 응답받은 예약 유실 0, 중복 예약 0 | EXP-085 45회 모두 0, EXP-086 154회 모두 0 |
| 장애 복구 | DB 재시작 뒤 **5초 안** 첫 정상 응답, 응답 유실 요청의 수렴 **60초 안** | EXP-085 0.31~0.54초, 꼬리 19.5~25.5초(조건별 n=5, 공유 VM) |

- EXP-037 2 vCPU: 40 it/s에서 드롭 0.5%
- 목표 = 측정 최댓값의 약 1/4, 근거: 공유 호스트와 계획된 여유 반영 **판단**
- 측정 호스트 상이(원격 4 vCPU 러너, Apple Silicon Docker VM 8 CPU, 공유) → 목표는 단일 수치 연결 아님
- 어느 행도 단일 노드 데모에서 목표값 재측정 미실시

## 바꿀 조건과 되돌리기

| 결정 | 바꿀 조건 | 되돌리기 |
|---|---|---|
| checkout 10분 | 포기율이 높아 접수가 재고 80% 미만(ADR-0083), 또는 즉시 반환 경로 도입 | 설정 `atlas.checkout-window`(코드 변경 없음) |
| AUTHORIZE-capture 목표 | 첫 Sandbox/Live 지연 측정이 p99 10초 초과 | 문서 값만 변경 |
| 부하 계약 | 단일 노드 데모에서 목표값 재측정 실패, 또는 실제 트래픽 관측 | 문서 값만 변경, 불변식 행 불변 |

## 후속 작업 단위

1. `load-tests/`에서 위 목표 세션률로 단일 노드 1회 재측정, EXP 기록(목표의 측정 상회 여부 확인)
2. Sandbox AUTHORIZE→capture 지연 n≥30 재측정, 이후 2절 목표 갱신
3. 코드와 설정 변경 0건(문서 전용)

## 외부 기준과 격차

- REF-129 Google SRE: N+2 프로비저닝, 계획·비계획 장애 동시 대응
- REF-127 Google SRE: SLO·error budget 기반 overload 판단
- 현재 Q-008: 오류 예산 0.5%, 읽기 p95/p99 100/300ms, checkout 300/1,000ms, 결제 제출 p95 1.5초
- 격차: error budget burn rate와 용량 결정·load shedding의 연결 0
- 목표: burn rate 2 초과 시 증설보다 shed·기능 저하 우선, capacity 변경 승인에 burn rate 포함

## 근거 보강

- 주장: checkout 10분 / approval 30분 유지, AUTHORIZE→capture p50/p95/p99 2/5/10초와 단일 노드 10 세션/s를 목표(가정)로 고정
- 측정 환경/표본: Sandbox expiration n=3, capture 지연 n=0, EXP-085 공유 Docker VM 조건별 n=5, EXP-033 원격 4 vCPU / EXP-037 Apple Silicon 8 CPU / EXP-038 replica 3 스텁
- 가정: 지속 10 세션/s = 약 60 RPS, 버스트 3배 60초, 오류 예산 0.5%/30일, 30일 요청량 미정으로 절대 오류 건수 미산정
- 공식/재계산: `10 세션/s × 6 요청 = 60 RPS`(본문 "약 60 RPS"의 역산); capture 마진 `29일 − 24시간 = 28일`; 복구 24시간은 honor 72시간보다 48시간 부족; 쓰기 p95 목표 300 ms는 EXP-038 122 ms의 2.46배, 읽기 p95 100 ms는 13/9/6 ms의 7.7~16.7배
- 신뢰도/한계: 목표(가정)이며 단일 노드 목표값 재측정 0회, Sandbox/Live AUTHORIZE-capture 표본 0건, 측정 호스트 상이(원격 러너 / 개발 머신 / 공유 VM)
- 정본: [capacity-model](../capacity-model.md) §2 / §11, [external-capacity-review](../external-capacity-review.md) §4.6, [capacity-claim-register](../capacity-claim-register.md) ADR-0084 등록 행 부재

## 검증 상태

- 정정: 기존 `27일 23시간 20분` 표기를 `28일`로 교체(승인 전 40분은 authorization 밖이라 소비 0)

- SLO / 부하 계약 수치: `가정`(목표), 측정값 아님
- AUTHORIZE-capture 지연 분포: `추가 검증`(`load-tests/paypal-real-fault/`)
- 기존 인용 측정: EXP-033/037/038/085/090 조건에 한정
- window 변경 / 즉시 반환 경로: `가정`, 변경 근거 부재 시 유지
- 운영 달성: `운영 게이트`, 첫 Sandbox/Live 판매 측정 전 달성 표기 금지
