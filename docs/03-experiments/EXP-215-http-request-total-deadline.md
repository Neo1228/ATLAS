# EXP-215 HTTP 요청 전체 deadline 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — 합성 slow trickle 단위 검증, 새 부하 run 0건
- 상태: 검증 완료(단위, MockWebServer, 기존 webhook 테스트)
- 날짜: 2026-12-16
- 관련: [ADR-0194](../02-decisions/adr/ADR-0194-http-request-total-deadline.md), [프로토콜·통신 경계](../02-decisions/protocol-communication-boundaries.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327)

## 문제 정의

- `SimpleClientHttpRequestFactory`의 `readTimeout`은 요청 전체 deadline이 아닌 소켓 read 사이 timeout
- `RemoteLocationClient` `simple` 경로와 `ReservationWebhookScheduler`의 해당 factory 사용
- 응답이 read timeout 안에 조금씩 도착하면 전체 요청이 deadline을 넘겨도 성공

## 조건

- MockWebServer 응답: HTTP 200, JSON `{"available":1}`, `throttleBody(2, 100, MILLISECONDS)`
- `RemoteLocationClient` `connect-timeout=1s`, `read-timeout=250ms`
- HTTP client 값: `simple`, `jdk`
- slow trickle 측정: 일회성 JUnit, 테스트 코드는 `RemoteLocationClientTest`에 simple/jdk parameterized test 추가
- webhook: `ReservationWebhookSchedulerTest` 기존 전달, retry, dead, defer 검증
- 환경: JDK 25, Spring Boot 4.1.2, 로컬, measure-lock 미사용(부하 run 0건)

## 결과

### 1. slow trickle 응답

| 단계 | client | 결과 | 경과 |
|---|---|---:|---:|
| 수정 전 | simple(HttpURLConnection) | 성공 available=1 | 899ms |
| 수정 전 | jdk(JDK HttpClient) | 실패 INVENTORY_UNAVAILABLE | 261ms |
| 수정 후 | simple(JDK HttpClient HTTP/1.1) | 실패 INVENTORY_UNAVAILABLE | 349ms |
| 수정 후 | jdk(JDK HttpClient HTTP/2) | 실패 INVENTORY_UNAVAILABLE | 252ms |

- read timeout 250ms보다 짧은 100ms 간격으로 2바이트씩 보내 simple read timeout을 피한 뒤 전체 899ms 성공이 수정 전 증거
- 수정 후 두 client 모두 첫 250ms deadline 경계에서 실패, 요청 전체 상한 확인
- 349ms와 252ms는 로컬 실행 편차, 899ms 성공 대비 deadline 적용만 판정

### 2. 변경 대상

- `RemoteLocationClient`: `SimpleClientHttpRequestFactory` 제거, `simple` JDK HttpClient HTTP/1.1, `jdk` JDK HttpClient HTTP/2 h2c
- `ReservationWebhookScheduler`: JDK HttpClient HTTP/1.1와 `JdkClientHttpRequestFactory`
- `application.yml`: `location.http-client` 주석과 `read-timeout` 전체 deadline 의미 갱신
- `ReservationWebhookScheduler` claim lease: connect + read + 2초 * claimSize 유지, read total deadline 전환으로 이전보다 보수적

## GUI

![deadline-evidence](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1330/deadline-evidence.png)

- 일회성 `DeadlineEvidenceTest`로 기존 SimpleClientHttpRequestFactory와 수정 후 simple/jdk client를 실행한 terminal 캡처
- 1600x200, sha256 `681a2d6792cb95f112f68beae5c8fce26d3cc33c0e7964c3214c30fc51d04745`, 2026-12-16 UTC
- 생성 명령: `vhs` terminal 녹화, `ffmpeg -sseof -0.5` 최종 frame PNG 추출, `crop=1600:200:0:0`
- Grafana 캡처 0건: 부하 실험 0건의 단위 timeout 검증이며 Grafana 패널 지표 0건, 실제 Gradle 테스트 출력 terminal 캡처로 대체

## 검증

| 검증 | 명령 | 결과 |
|---|---|---|
| slow trickle total deadline | `./gradlew :Atlas-application:test --tests '*RemoteLocationClientTest'` | simple/jdk parameterized 포함 통과 |
| reservation webhook | `./gradlew :Atlas-application:test --tests '*ReservationWebhookSchedulerTest'` | 통과 |
| checkstyle | `:Atlas-application:checkstyleMain :Atlas-application:checkstyleTest` | 통과 |
| 문서 lint | markdownlint 변경 문서 | 통과 |

## 개선 전후

| 항목 | 개선 전 | 개선 후 | 근거 |
|---|---:|---:|---|
| slow trickle 250ms deadline 성공 | simple 899ms 성공 | simple/jdk 250ms 경계 실패 | MockWebServer probe, 단위 test |
| SimpleClientHttpRequestFactory 사용 | 2곳 | 0곳 | `rg` |
| 전체 deadline 적용 경로 | location jdk만 | location simple/jdk와 reservation webhook | 코드, 단위 test |
| slow trickle 테스트 | 0 | 2(simple, jdk) | `RemoteLocationClientTest` |

## 한계

- 새 부하 실험 0건, 실제 운영 location과 callback 응답의 trickle 분포 미측정
- HTTP/2 h2c 처리량과 p95 개선은 이 EXP 범위 밖
- `simple` 값 이름은 호환성 유지, 구현은 JDK HttpClient HTTP/1.1
- webhook 재시도 예산과 backoff 기존 값 유지, timeout 후 retry 동작은 기존 테스트 범위로 검증
