# ADR-0098: PayPal 호출 스레드 bulkhead 옵트인

- 상태: Accepted(사용자 승인 전 에이전트 제안; 승인 여부는 확인하지 못함, 결정 로그 D-176)
- 날짜: 2026-11-26
- 관련 결정: [ADR-0055](ADR-0055-extreme-load-boundaries-and-infra-gates.md)(서킷 브레이커: 점진 복구 없는 도입 금지), [ADR-0075](ADR-0075-keep-payment-in-process.md)
- 관련 결정: [ADR-0030](ADR-0030-paypal-currency-boundary.md)(UNKNOWN 복구)
- 근거: [EXP-108](../../03-experiments/EXP-108-dependency-slowness-thread-saturation.md), 이슈 [#696](https://github.com/Neo1228/ATLAS/issues/696)

## 문제

- 요청 스레드: PayPal과 위치 서비스의 동기 대기
  - PayPal 지연 시 묶이는 스레드 수 = 느린 호출 도착률 × 지연(Little의 법칙), Tomcat 스레드 40개 포화 도달
  - 포화 시 PayPal 미사용 요청까지 지연
- 저장소 breaker: `RedisStockAdmissionControl`의 최소 2초 breaker 1개뿐, 외부 의존성 동시 호출 상한 부재
- 결정 대상: 증거로 정당화되는 보호 장치(breaker, bulkhead, read timeout 단축)
- 결정 대상: 새 dependency(Resilience4j) 필요성

## 결정

- PayPal 호출 한정 **요청 스레드 동시 호출 상한** 옵트인, 기본값 상한 부재(이전 동작)

- 설정: `atlas.payment.paypal.bulkhead.max-concurrent-calls`(환경 변수 `ATLAS_PAYPAL_BULKHEAD_MAX_CONCURRENT_CALLS`), 기본 0(상한 없음)
  - 켤 때: Tomcat 최대 스레드(40) 미만 값(20~30), 20과 30 모두 측정(EXP-108)
- 구현: 결제 모듈 소유 `PayPalCallBulkhead`(`provider.paypal`, 약 50줄), `Semaphore.tryAcquire()`로 요청 스레드 호출만 계수
  - `PayPalRestClient`의 모든 HTTP 호출 경유
  - 대상: 주문 생성/조회/authorize/capture/void/refund 조회/실행/webhook 검증
  - 거절 수: 생성자 `Runnable` 훅 통지, `atlas-application`의 `PayPalCallBulkheadConfiguration`이 Micrometer 계수기 연결
  - 결제 모듈의 Micrometer 의존 회피(`ModuleBoundaryTest` 결제 모듈 허용 의존성 미확장)
- 요청 스레드 판별: `RequestContextHolder.getRequestAttributes() != null`(서블릿 요청 처리 중에만 값 존재)
  - 복구 worker 등 스케줄러 스레드: 미계수, 미거절(상한의 worker 차단 시 UNKNOWN 복구 중단)
- 거절: 상한 초과 시 대기 없이, 전송 전 `PayPalBusyException`
  - `PayPalUnavailableException` 하위 형식, 기존 처리(`PAYMENT_PROVIDER_UNAVAILABLE`, 결제 시도 `UNKNOWN`, 구매자 응답 503) 경유
  - 호출 전 거절: PayPal 미도달(확정 미전송), `UNKNOWN`의 같은 `PayPal-Request-Id` 재시도 중복 capture 0(PostgreSQL 시험 `rejectedCaptureSendsNothingAndTheRetryCapturesExactlyOnce`)
- 관측: Micrometer 계수기 `atlas.payment.paypal.bulkhead.rejected`(application 모듈 등록)
- 직접 구현 이유: 필요 요소 = 세마포어 1개와 계수기 1개
  - Resilience4j `Bulkhead`: 동일 기능이나 새 dependency와 설정 체계 추가
  - 호환 조합: Spring Boot 4.1.2, 확인 대상
- 판별 로직: 어차피 직접 구현
  - breaker 미도입, Resilience4j 나머지(상태 기계, 슬라이딩 window) 미사용
  - 새 외부 dependency 0(Micrometer는 application 모듈 기존 의존, 결제 모듈 미사용)
- 미도입: breaker(점진 복구 포함), read timeout 변경, 위치 서비스 상한(아래 표, EXP-108)

## 근거 (EXP-108, 단일 호스트, 칸당 n=3)

| 측정 | 값 |
|---|---|
| 지연 10초, 느린 호출 4/s(λ, h = 40) | 묶인 스레드 평균 39.5~39.7(`jcmd`), busy 40, 카탈로그 D = 0(3/3) |
| 지연 10초, 8/s(λ, h = 80) | busy 40, 정상 구간 카탈로그 188~189건 전부 저하(D = 1.0, 3/3), p95 14.4초 |
| 위치 서비스 읽기 상한 2초, 40/s(λ, h = 80) | busy 40, D = 0.985~1.0(3/3) |
| 상한 20(8/s × 10초) | busy 20~21, D = 0(3/3), 카탈로그 p95 7~8 ms, PayPal 도달 137~138건 |
| 상한 30 | busy 30~32, D = 0(3/3) |
| 읽기 상한 3초(같은 입력) | busy 25~26, D = 0(3/3), 느린 호출 321건 전부 PayPal 도달 후 3초 절단 |
| 느린 호출 비율 breaker(단순) | 첫 열림 11.1초, 그 전 busy 40, 장애 구간 D = 0.22(3/3) |
| 느린 호출 비율 breaker(점진 복구) | 첫 열림 11.1초, 그 전 busy 40, D = 0.22(3/3), 장애 시작 40초 내 열림 3회 |

## 대안과 버린 이유

| 대안 | 버린 이유 |
|---|---|
| 느린 호출 비율 breaker(`slowCallDurationThreshold`, `slowCallRateThreshold`) | 읽기 상한(10초)보다 늦은 첫 판단. 8/s에서 40개가 5초에 busy 40(6/6), 22% 대 0% |
| 점진 복구 breaker(ADR-0055의 33/67/100%) | 첫 열림 지연 동일, 장애 구간 3회 열림, busy 최댓값 40 동일, 복잡도만 증가 |
| 읽기 상한 3초 하향 | 포화 차단(8/s, h = 24)이나 문턱 14/s(40/3) 이동. `UNKNOWN`과 복구 증가(EXP-050) |
| Resilience4j 도입 | 위 "직접 구현한 이유". 새 dependency와 호환 확인 대비 필요 기능 세마포어 1개 |
| 기본값 켬(예: 30) | `운영 게이트`: 평상시 동시 호출 수와 지연은 운영 텔레메트리 필요, 재검토 조건 1 충족 전 기본값 0 유지 |
| 위치 서비스 동일 상한 | 결함 측정(40/s에서 D ≈ 1.0), 호출별 순차와 의미 상이, 거절 경로와 상태 영향 별도 검증 |
| 미조치 | **기각.** 8/s × 10초에서 PayPal 미사용 요청 전부 저하, 3/3 반복 측정 |

- 읽기 상한 3초 하향의 비용: 정상 3~10초 응답 절단

## 결과와 한계

- 재검토 조건(하나라도 측정 확인 시)
  1. 운영 `tomcat.threads.busy` 35 이상 10초 초과 유지, PayPal p95 3초 이상 → 상한 on(권장 20~30)
  2. 상한 on 뒤 `atlas.payment.paypal.bulkhead.rejected` 평상시 호출의 0.5% 초과 → 상한 상향
  3. 위치 호출의 요청 스레드 점유 시간이 읽기 상한(2초) 근접, 도착률 20/s 초과 → 위치 상한 도입(두 번째 사본, 공유 위치 결정)
  4. PayPal 지연 3초 초과 장기 지속 운영 데이터 → breaker 재비교(점진 복구 필수, ADR-0055)
- 한계: 가짜 PayPal의 용량 제한 부재, breaker 대상 되돌아온 폭주 진동 미생성
  - 웹훅 검증 경로 대표 사용, 구매자 `POST /payment` 부하 미경유(같은 `PayPalRestClient`)
  - 호스트 공유, 시간 값은 맥락
  - 위치 서비스 40/s 한 점만 측정(20/s 범위 밖: 예산)
- 사용자 승인: `운영 게이트`, 에이전트 제안, 승인 전 기본값 0 유지

## 실패 경로와 되돌리기

- 기본값 0: `Semaphore` 미생성, 호출 그대로 위임(이전 동작)
- 상한 on 뒤 문제: 설정 0 복원
- 코드 복원: 이 PR revert(스키마, API 변경 부재)

## 검증 상태

- 스레드 포화 / 카탈로그 저하: `측정`, EXP-108 단일 호스트, 칸당 n=3
- 상한 20 / 30 효과: `측정`, busy 20~32, D=0 3/3
- 거절 경로 중복 capture: `측정`, PostgreSQL 시험 1건
- 운영 동시 호출 수 / 지연 분포: `운영 게이트`, 재검토 조건 1 충족 전 기본값 0
- 가짜 PayPal 용량 / 웹훅 경로: `설계상 제외`, EXP-108 가짜 서비스
