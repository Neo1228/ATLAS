# ADR-0099: 위치 서비스 호출 스레드 상한 옵트인

- 상태: Accepted(에이전트 제안, 사용자 승인 2026-12-14, 결정 로그 D-177, `운영 게이트`)
- 날짜: 2026-11-27
- 관련 결정: [ADR-0098](ADR-0098-paypal-call-bulkhead-opt-in.md)(PayPal 호출 상한), [ADR-0055](ADR-0055-extreme-load-boundaries-and-infra-gates.md)(breaker: 점진 복구 없는 도입 금지)
- 관련 결정: [ADR-0084](ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md)(부하 계약)
- 근거: [EXP-109](../../03-experiments/EXP-109-resilience-reapproach.md), 이슈 [#706](https://github.com/Neo1228/ATLAS/issues/706)

## 문제

- 요청 스레드: 위치 서비스(`HttpLocationClient`, 연결 250 ms, 읽기 2 s) 동기 대기
  - 위치 서비스 지연 시 묶이는 스레드 수 = 호출 도착률 × 지연, Tomcat 스레드 40개 포화 시 위치 미사용 요청까지 지연
- EXP-108: 40/s에서만 측정, 20/s는 `추가 검증`(EXP-108 확장)

## 결정

- 위치 서비스 호출에 요청 스레드 동시 호출 상한 옵트인, 기본값 상한 부재(이전 동작)
- 설정: `atlas.order-inventory-reservation.bulkhead.max-concurrent-calls`(환경 변수 `ATLAS_ORDER_INVENTORY_RESERVATION_BULKHEAD_MAX_CONCURRENT_CALLS`), 기본 0
  - 켤 때: 평상시 도착률 × 평균 지연의 1.5배 이상, Tomcat 최대 스레드(40) 미만(권장 20)
- 구현: `HttpLocationClient` 같은 패키지의 `LocationCallBulkhead`(약 35줄), `Semaphore.tryAcquire()`로 요청 스레드와 복구 worker 호출을 함께 계수
  - `HttpLocationClient`의 모든 HTTP 호출 경유
    - 대상: 조회/예약/취소/claim/release/restore/restock
  - 요청·worker(`LocationReservationServiceImpl.recoverDue`, `LocationRestockServiceImpl`) 구분 없이 모든 호출이 같은 상한을 공유하고, worker도 상한 초과 시 같은 `RETRYABLE_UNKNOWN` 경로로 재시도
- 거절: 요청·worker 모두 상한 초과 시 대기 없이, 위치 서비스 전송 전 `LocationClientException(RETRYABLE_UNKNOWN, "INVENTORY_BUSY")`
  - 호출 쪽 읽기 시간 초과 수신과 같은 경로(같은 멱등 키 재시도, 복구 worker 수렴), 새 상태 부재
- 관측: Micrometer 계수기 `atlas.inventory.location.bulkhead.rejected`(`HttpLocationClient` 등록, 위치 호출 코드는 이미 application 모듈, 지표 의존 신규 부재)
- 공유하지 않는 이유: `PayPalCallBulkhead`(결제 모듈, 다른 예외 타입)와 `LocationCallBulkhead`(application 모듈)는 약 20줄 패턴의 두 번째 사본
  - 모듈 경계: 결제 모듈의 위치 예외 미인지, application의 결제 provider package-private 클래스 사용 불가
  - 모듈 경계: 공유에 새 모듈 간 의존 추가
  - 세 번째 사본 시 공유 위치 결정(패키지 구조 규칙)

## 근거(EXP-109, 위치 칸, 가짜 서비스 5 s, 단일 호스트)

- 조건: 가짜 위치 서비스 시간 5 s, 읽기 상한 2 s가 h, 단일 호스트

| 측정 | 값 |
|---|---|
| 위치 호출 10/s(λ, h = 20) | D = 0(3/3), 위치 POST p50 2.01 s |
| 위치 호출 20/s(λ, h = 40) | D = 0(3/3), 위치 POST p50 2.09 s |
| 위치 호출 40/s(λ, h = 80) | D = 1.0(3/3), 위치 POST p50 5.6 s, 카탈로그 p95 약 7 s |
| 위치 호출 30/s(λ, h = 60) | D = 0.990~0.993(3/3), 위치 POST p50 4.3 s |
| 상한 20, 40/s | D = 0(3/3), 가짜 서버 수신 210건(상한 없음 410건), p50 8~9 ms |
| 상한 20, 30/s | D = 0(3/3), 가짜 서버 수신 210건, p50 9 ms |
| 상한 20, 20/s | D = 0(3/3) |
| 상한 20, 장애 없음 40/s | D = 0(3/3), 계수기 0, 0, 0, 수신 4,574~4,666건(상한 없음 4,579~4,678건) |

- 장애 40/s 동일 상한: 거절 계수기 607, 608, 608, 거절 실측 확인
- 세션당 위치 호출 최소 3건(가용 조회, 예약, claim), ADR-0084 지속 10 세션/s = 위치 호출 30/s
- 읽기 상한(2 s)까지 무응답 시 λ, h = 60으로 포화 문턱(40) 초과, 30/s 칸 D ≈ 0.99 확인

## 대안과 버린 이유

| 대안 | 버린 이유 |
|---|---|
| 미조치 | 40/s에서 무관한 GET 전부 저하(D = 1.0, 3/3), 계약 도착률 산술이 문턱 초과 |
| 위치 호출 breaker | 완료 기반 breaker: 첫 열림 6~10 s, 포화 이후. 점진 복구 개선 부재(EXP-109) |
| 적응형 한도(AIMD) | PayPal 칸에서 정적 상한과 D 동일, 거절과 UNKNOWN 증가(EXP-109) |
| 읽기 상한(2 s) 추가 하향 | 정상 지연 짧음, 2 s 이미 적용. 추가 하향은 정상 호출 절단, 이번 `설계상 제외`(결정 범위 밖) |
| 기본값 켬 | 운영 위치 서비스 지연 `가정`(측정 없음), 기본 동작 변경 보류 |
| `PayPalCallBulkhead`와 한 클래스 공유 | 위 "공유하지 않는 이유" |

## 용량 가정

- 프로필: `P2` / `S2` — 결정 기준 프로필; bulkhead는 위치 호출 동시 상한, 기본값 0(상한 미적용)
- 문서 조건: 연결 250 ms / 읽기 2초, Tomcat 스레드 40, 세션당 위치 호출 최소 3건, ADR-0084 지속 10 세션/s = 위치 호출 30/s
- 실측(EXP-109, 가짜 서비스 5초, n=3/3): 30/s에서 포화 D 0.990~0.993 / p50 4.3초, 40/s D 1.0 / p50 5.6초 / 카탈로그 p95 약 7초; 상한 20에서 40/s D 0 / p50 8~9 ms / 수신 210건(상한 없음 410건)
- 산정: `L = λ × W = 30 × 2 = 60` in-flight > Tomcat 40 → 포화; 상한 20은 60의 1/3, Tomcat 40 미만; 평상시 도착률 × 평균 지연 × 1.5 이상 권장
- 신뢰도: 측정(단일 호스트, 가짜 서비스); 누락 가정: 운영 위치 지연, EXP-108 20/s `추가 검증`, 다중 인스턴스
- 상세: [capacity-claim-register](../capacity-claim-register.md#5-문서별-등록)

## 근거 보강

- 주장: 위치 호출 동시 상한을 기본 0(미적용) 옵트인으로 두고, 권장값 20으로 30/s 포화 차단
- 측정 환경/표본: EXP-109 bootJar / JVM `-Xmx1g`, 세션 8/s / 카탈로그 20/s 40초, 전체 칸 n=2~3(표 셀 3/3)
- 가정: 고정 5초 서비스 시간이 운영 지연 상한, 상한 초과 호출은 전송 전 거절로 재시도 비용 0
- 공식/재계산: W=2초 기준 in-flight 10/s 20 / 20/s 40 / 40/s 80, 20/s는 Tomcat 40과 일치 / 40/s는 2배; 상한 20은 Tomcat 40의 절반
- 신뢰도/한계: 20/s / 30/s 칸 거절 계수기 미수집, 표 셀 3/3과 전체 n=2~3의 혼재, 다중 인스턴스 상한 N배
- 정본: [capacity-model](../capacity-model.md) §3 / §11, [external-capacity-review](../external-capacity-review.md) §4.3, [capacity-claim-register](../capacity-claim-register.md) ADR-0099 행

## 결과와 한계

- 재검토 조건(하나라도 측정 확인 시)
  1. 운영 지표의 위치 호출 스레드 점유 시간이 읽기 상한(2 s) 근접, `tomcat.threads.busy` 35 이상 10 s 초과 유지 → 상한 on(권장 20)
  2. 상한 on 뒤 `atlas.inventory.location.bulkhead.rejected` 평상시 위치 호출의 0.5% 초과 → 상한 상향
  3. 위치 호출 도착률 20/s 초과, 평균 지연 1 s 초과 → 상한 on(30/s 포화 측정)
  4. `PayPalCallBulkhead` 패턴의 세 번째 사본 필요 → 공유 위치 결정
- 한계: 가짜 위치 서버(고정 서비스 시간)만 사용, 운영 위치 서비스 측정 불가, 위치 상한 칸 n = 3
  - 거절 계수기: 장애 없는 40/s(0)와 장애 40/s(607~608) 수집, 30/s 칸 미수집
- 사용자 승인: 2026-12-14 확인

## 실패 경로와 되돌리기

- 기본값 0: `Semaphore` 미생성, 호출 그대로 위임(이전 동작)
- 상한 on 뒤 문제: 설정 0 복원
- 코드 복원: 이 PR revert(스키마, API 변경 부재)

## 외부 기준과 격차

- REF-131 AWS load shedding: 초기 거절, 우선순위, 수용 작업 완료 보장
- REF-130 AWS: 의존성별 timeout·retry 상한, retry budget
- 현재: bulkhead는 opt-in, 기본 permit 0. route별 concurrency 한계와 `Retry-After` 0
- 격차: overload 시 queue가 무한정 늘고, polling, checkout, batch 우선순위 부재
- 목표: health/checkout/polling/batch 순 우선순위, concurrency 초과 시 즉시 503, 수용 요청 완료 보장

## 검증 상태

- bulkhead 거절 / 포화: `측정`(EXP-109, 가짜 서비스 5초, 표 셀 3/3)
- 20/s / 30/s 거절 계수기: `가정`, 수집 범위 밖
- 운영 위치 지연, 다중 인스턴스: `설계상 제외`, 가짜 서비스, 단일 호스트 범위
- EXP-108 20/s 칸: `추가 검증`
- 사용자 승인: 2026-12-14 확인, 기본값 0(꺼짐) 유지

## 후속 변경 (ADR-0142)

- 구현 class: `LocationCallBulkhead` → `RemoteLocationClient.CellGuard`
- 상한 단위: 전체 location 공유 → `locationId`별 분리
- 같은 설정 `max-concurrent-calls`를 cell별 상한으로 해석
- 계수기 이름 `atlas.inventory.location.bulkhead.rejected` 유지, `location` tag 추가
- cell circuit breaker는 별도 옵트인이며 기본 off: [ADR-0142](ADR-0142-location-cell-isolation.md)
