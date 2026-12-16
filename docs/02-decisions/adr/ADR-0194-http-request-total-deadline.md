# ADR-0194 HTTP 요청 전체 deadline

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [ADR-0193](ADR-0193-low-level-communication-protocols.md), [ADR-0192](ADR-0192-infra-data-structures-and-protocol-boundaries.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327)
- 관련 실험: [EXP-215](../../03-experiments/EXP-215-http-request-total-deadline.md)

## 문제 정의

- `SimpleClientHttpRequestFactory`의 `readTimeout`은 소켓에서 다음 read까지의 시간, 요청 전체 deadline 아님
- 응답 헤더나 본문을 조금씩 보내면 각 read가 timeout 안에 들어와 요청 전체 시간이 deadline 초과
- `RemoteLocationClient` 기본 `simple` 경로와 `ReservationWebhookScheduler`의 Simple factory 사용
- 위치 호출 스레드와 webhook worker의 read timeout 초과 점유 가능성
- 위치 호출 기존 JFR `HttpLocationClient` 스택 5.2~5.9%, admitted `SocketTimeoutException` 623/1,000
- 느린 trickle 응답의 per-read timeout 우회 경로 확인 대상

## 결정

- `RemoteLocationClient`와 `ReservationWebhookScheduler`의 `SimpleClientHttpRequestFactory` 제거, `JdkClientHttpRequestFactory` 사용
- `simple` 값: JDK `HttpClient` HTTP/1.1, `jdk` 값: JDK `HttpClient` HTTP/2 h2c 협상, HTTP/2 미지원 서버는 HTTP/1.1 폴백
- `read-timeout`: connect 뒤 응답 헤더와 본문을 포함한 요청 전체 deadline, 위치 호출 2초와 reservation webhook 기본 3초 유지
- 선택 대안 기각: `SimpleClientHttpRequestFactory` 상속과 별도 timer의 `HttpURLConnection.disconnect` 호출은 연결 추적과 race 처리 필요, Spring 7 `JdkClientHttpRequest.TimeoutHandler`가 total timeout 제공
- `ReservationWebhookScheduler` claim lease 산식 `connectTimeout + readTimeout + 2초` 유지, read timeout의 전체 상한 전환으로 이전 산식보다 보수적
- reservation webhook POST redirect 미추적 계약 유지: JDK HttpClient 기본 정책 NEVER, 3xx는 기존처럼 2xx 검사 실패

## 5W1H

| 항목 | 내용 |
|---|---|
| Who | order coordinator `RemoteLocationClient`, reservation webhook worker |
| What | HTTP 요청 전체 deadline, factory 교체, slow trickle 응답 차단 |
| When | 응답이 read timeout 안에 조금씩 도착하지만 전체 요청이 deadline을 넘는 경우 |
| Where | location 내부 HTTP 호출와 예약 terminal callback HTTP |
| Why | simple read timeout 250ms 조건에서 2바이트/100ms trickle 응답 899ms 성공, JDK total deadline은 simple 349ms와 jdk 252ms 실패 |
| How | 두 클래스 `JdkClientHttpRequestFactory` 사용, `simple` HTTP/1.1, `jdk` HTTP/2 h2c, 기존 `read-timeout` 속성 total deadline 적용 |

## 개선 전후

| 항목 | 개선 전 | 개선 후 | 검증 |
|---|---:|---:|---|
| 위치 client `simple` slow trickle(250ms deadline) | 899ms 성공 | 349ms 실패 | 일회성 MockWebServer probe |
| 위치 client `jdk` slow trickle(250ms deadline) | 252ms 실패 | 252ms 실패 | 기존 JDK factory 유지 |
| slow trickle 응답 테스트 | 0 | 2(simple, jdk) | `RemoteLocationClientTest` |
| reservation webhook factory | SimpleClientHttpRequestFactory | JDK HttpClient HTTP/1.1 | `ReservationWebhookSchedulerTest` |
| 요청 전체 deadline 보장 경로 | location jdk만 | location simple/jdk와 reservation webhook | 코드, 테스트 |

## 실패 경로

- 응답 헤더 지연과 본문 trickle 모두 `read-timeout` 안 실패, 위치 호출 `RETRYABLE_UNKNOWN`/`INVENTORY_UNAVAILABLE` 분류
- connection timeout과 request deadline 별도, `JdkClientHttpRequestFactory` 안 동작
- webhook timeout 뒤 full jitter retry, retry budget 소진 시 defer, 8회 실패 시 dead
- webhook HTTP/1.1 고정, callback 서버 HTTP/2 지원 여부와 무관한 기존 계약 유지

## 검증과 한계

- `RemoteLocationClientTest` slow trickle test simple/jdk 모두 실패 확인
- `ReservationWebhookSchedulerTest` 기존 전달, retry, dead, defer 검증 유지
- 새 부하 실험 0건, 실제 운영 callback 응답 분포의 trickle 비율 미측정
- per-read timeout의 total deadline 전환 영향은 응답 헤더와 본문 전체 시간 기준, connect timeout은 별도
