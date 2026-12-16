# EXP-214 저수준 통신 프로토콜 판정 근거

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — 기존 location 실험 `300/s`, VU `max 500`, S/P `S3/P2`; 이번 측정 범위는 wire 크기, 프로토콜 협상, Tomcat h2c 한도와 client resource, 새 부하 run 0건
- 상태: 검증 완료(코드, 설정, 실제 Tomcat h2c, 한도 수정 전후, 기존 수치 재사용)
- 날짜: 2026-12-16
- 관련: [ADR-0193](../02-decisions/adr/ADR-0193-low-level-communication-protocols.md), [ADR-0192](../02-decisions/adr/ADR-0192-infra-data-structures-and-protocol-boundaries.md), [프로토콜·통신 경계](../02-decisions/protocol-communication-boundaries.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327)
- 선행 측정: [EXP-168](EXP-168-location-http-client-ab.md), [EXP-170](EXP-170-location-http-client-prewarmed-randomized.md), [EXP-171](EXP-171-host-load-503-profile.md), [EXP-157](EXP-157-hot-sku-multi-sku-jfr.md), [EXP-148](EXP-148-hot-sku-cpu-profile.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S3/P2(기존 location 실험 재사용) |
| rate | 300/s |
| VU/thread | max 500 |
| duration | 60s(기존 EXP-170/171), 이번 EXP 부하 run 0건 |
| dataset | app 1, PG 1, location 1(기존 EXP-170/171) |
| 공식 | 완료율 = completed / offered, drop = dropped / (completed + dropped) |
| 판정 | 프로토콜 도입 전후 판정은 ADR-0193 트리거 참조 |
| 한계 | gRPC runtime benchmark 0건, HTTP/2 h2c throughput 0건, 본문 크기 단일 SKU 1 item, 20 endpoint probe는 합성 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md), EXP-168/170/171/157/148 |

## 질문

1. order → inventory-location 내부 호출의 실제 JSON wire 크기
2. 이 호출에서 프로토콜 스택과 위치 DB, timeout, host load 병목 분리
3. HTTP/2 h2c 내부 location 서버와 JDK client 활성화 및 실제 협상 검증
4. h2c 업그레이드 첫 POST, 연결당 stream, endpoint별 client resource의 실무 병목과 수정 전후
5. gRPC·Protobuf 전환 시 본문 절감과 현재 도입 근거
6. Unix domain socket, WebSocket/SSE, AMQP/MQTT, QUIC, raw TCP의 현재 경계 판정

## 조건과 측정 방법

- 부하 수치: 새 실행 0건, EXP-148/157/170/171의 동일 내부 location 경로 조건 인용
- JSON 본문 크기: `LocationRequest`와 `LocationResponse` DTO를 Jackson 3.1.7 `JsonMapper`로 직렬화하는 일회성 JUnit으로 실측, sample UUID 36자, SKU `sku-a`, 수량 1, 예약 상태 `RESERVED`
- 요청 전체 크기: `RemoteLocationClient` `simple` 경로로 `MockWebServer`에 예약 요청을 보내 `RecordedRequest`의 start line, 헤더, 본문 바이트 합산, 서비스 토큰 32바이트, idempotency key `order-<UUID>:<LOCATION>`
- protobuf 크기: 제안 proto3 schema의 각 필드를 varint와 length-delimited wire 형식으로 계산, UUID string과 16바이트 bytes 두 경우, Java gRPC runtime과 HTTP/2 헤더/frame 오버헤드 미포함
- h2c: 실제 Tomcat 11을 띄우는 `InventoryLocationHttp2Test`에서 health GET, 토큰 포함 stock PUT(작은 본문과 6,000B 패딩), connector 설정 확인, JDK HttpClient `HTTP_2`
- h2c 한도 수정 전후: 수정 전 `server.http2.enabled=true`와 Tomcat 기본값에서 6,000B PUT 실행, 413 확인; 수정 후 `inventory.http2.max-save-post-size=2,097,152`, `max-concurrent-stream-execution=40`으로 재실행, 200과 connector 값 확인
- client resource: endpoint 20개를 같은 `MockWebServer`로 향하는 합성 설정, `http-client=jdk`, 각 endpoint에 순차 GET 1회, `Thread.getAllStackTraces()`에서 `HttpClient` 또는 `Selector` 이름 thread 수 측정; 수정 전 per-endpoint `HttpClient` 생성 코드와 수정 후 공유 factory 비교
- 환경: JDK 25, Spring Boot 4.1.2, Colima Docker socket, measure-lock 미사용(새 부하 실행 0건)

## 결과

### 1. 실제 JSON wire 크기

| 대상 | 본문 바이트 | 비고 |
|---|---:|---|
| `reserve` 요청(1 item) | 141 | `orderId`, `items[{sellerId,skuId,quantity}]` |
| `reserve` 요청 전체 | 545 | HTTP/1.1 `simple` client, 헤더 404 + 본문 141 |
| `reserve` 응답(1 item) | 465 | `reservationId` 등 9개 필드 |
| `availability` 응답 | 150 | `fulfillmentLocationId`, `sellerId`, `skuId`, `available` |
| `stock` 응답 | 200 | `initialCapacity`, `available`, `reserved`, `claimed` |
| `restock` 요청(1 item) | 92 | `items`만 포함 |
| `cancel` 요청 | 50 | `orderId`만 포함 |
| `stock` 요청 | 77 | `sellerId`, `initialCapacity` |

- 300/s 예약 1건 왕복 JSON 본문 합계 606B, 요청 전체 기준 1건 545B + 응답 헤더(서버 구현에 따라 수십~수백 B)
- 300/s 요청 전체만 약 160KB/s, 2,000/s 약 1.1MB/s
- 요청 raw 예시: `POST /internal/v1/fulfillment-locations/<uuid>/reservations HTTP/1.1`, `X-Atlas-Service-Token`, `Idempotency-Key`, `Content-Type: application/json`, `Transfer-Encoding: chunked` 헤더 포함

### 2. 제안 proto3 필드 크기 계산

제안 schema는 현재 JSON 필드와 같은 필드를 unary RPC로 옮기는 가정

| 대상 | JSON 본문 | proto3(UUID string) | proto3(UUID bytes) | 절감 |
|---|---:|---:|---:|---:|
| `reserve` 요청(1 item) | 141B | 87B | 47B | 54~94B |
| `reserve` 응답(1 item) | 465B | 300B | 220B | 165~245B |
| `availability` 응답 | 150B | 87B | 47B | 63~103B |

- 예약 1건 요청과 응답 본문 기준 JSON 606B, proto3 267~387B, 절감 219~339B
- 300/s 절감 65.7~101.7KB/s(약 0.53~0.81Mbps), 2,000/s 절감 438~678KB/s
- 본문 크기 감소만으로 현재 p95와 CPU 병목 설명 불가

### 3. 기존 부하·JFR 병목 위치

| 근거 | 값 | 해석 |
|---|---:|---|
| EXP-157 `HttpLocationClient` 스택 비중 | 5.2% | JSON/HTTP client 경로 전체 상한 |
| EXP-148 `HttpLocationClient.reserve` 스택 비중 | 5.9% | 동일 경로의 다른 조건 |
| EXP-157 admitted `SocketTimeoutException` | 623/1,000 (62.3%) | 위치 호출 p99와 dropped의 주 원인 |
| EXP-170 simple/jdk p95 median | 27.76 / 25.14ms | 차이 2.62ms, arm 변동 10ms 이상과 겹침 |
| EXP-170 앱 CPU 평균/최대 | 73~76% / 114~151% | 프로토콜 교체 전 앱 CPU 압박 |
| EXP-171 앱 CPU 평균/최대 | 71~84% / 113~130% | host load 상승 조건 |
| EXP-171 503 | 전 arm `503 = critical shed delta` | 503은 load shedding, HTTP client 오류 아님 |

- gRPC 절감 범위: 5.2~5.9% 스택의 JSON 직렬화와 HTTP 헤더 일부, 위치 DB, row lock, 호출 timeout, host load 원인 해소 0건
- 위치 DB 단독 분리 측정 0건: EXP-148/157/170/171은 DB, timeout, host load, generator 완전 분리 0건
- HTTP/2와 JSON 유지 h2c 선행: gRPC/Protobuf 전에 전송 계층 효과 분리

### 4. h2c 실무 한도 수정 전후

| 항목 | 수정 전 | 수정 후 | 근거 |
|---|---:|---:|---|
| Tomcat `maxSavePostSize` | 4096B | 2,097,152B | `Http2Protocol`과 connector 기본값, `InventoryLocationHttp2Test` |
| 6,000B PUT on cold h2c | 413 | 200 | 수정 전 실패 재현, 수정 후 통과 |
| Tomcat `maxConcurrentStreamExecution` | 20 | 40 | connector 확인, thread 설정 40과 정렬 |
| Tomcat `maxConcurrentStreams` | 100 | 100 | Tomcat 11 HTTP/2 문서 기본값 |
| Tomcat HTTP/2 `initialWindowSize` | 65535 | 65535 | Tomcat 11 HTTP/2 문서 기본값 |
| Tomcat HTTP/2 `streamReadTimeout` | 20,000ms | 20,000ms | Tomcat 11 HTTP/2 문서 기본값, client read timeout 2s와 별개 |

- h2c 업그레이드 첫 POST는 서버가 본문을 upgrade buffer에 복사한 뒤 HTTP/2 stream으로 전환, 기본 4096B에서 6,000B 요청이 413으로 실패
- Tomcat 기본 `maxConcurrentStreamExecution=20`은 한 HTTP/2 연결이 container thread pool 40개를 모두 쓰지 못하는 상한, 40으로 조정
- proxy 경유 h2c: JDK-8285972 기준 Java HttpClient가 proxy를 거치는 cleartext HTTP/2에서 upgrade header를 보내지 않고 HTTP/1.1로 동작, HTTP/2 협상 보장 0건
- Tomcat HTTP/2 `allowSchemeMismatch` 기본 false, 내부에는 TLS 종단 0건이라 scheme mismatch 경로 무관

### 5. endpoint 공유 HttpClient resource

| 조건 | 수정 전 | 수정 후 | 비고 |
|---|---:|---:|---|
| endpoint 20개 JDK client selector/worker thread | 70 | 4 | `HttpClient` 또는 `Selector` 이름 thread, MockWebServer 합성 probe |
| endpoint 20개 request factory | endpoint별 생성 | 1개 공유 | `RemoteLocationClient` 코드 경로 |
| 실제 부하 throughput 변화 | 0건 | 0건 | 이번 EXP 부하 run 0건 |

- 수정 전 `client()`가 endpoint마다 `requestFactory()`를 호출해 `HttpClient`와 selector/worker를 새로 생성
- 수정 후 constructor에서 만든 `ClientHttpRequestFactory` 하나를 모든 endpoint `RestClient`가 공유, connection pool은 HttpClient origin 단위로 유지
- 합성 probe는 thread 자원 수 측정이며 처리량·지연 개선 주장 아님

### 6. h2c 협상 검증

- `Atlas-inventory-location` `application.yml`: `server.http2.enabled: ${INVENTORY_LOCATION_HTTP2_ENABLED:true}` 추가
- `Atlas-inventory-location` `config/InventoryLocationServerConfiguration`: `TomcatConnectorCustomizer`로 `maxSavePostSize`와 `Http2Protocol.maxConcurrentStreamExecution` 설정
- `RemoteLocationClient` `jdk` client: `HttpClient.Version.HTTP_2` 변경, `simple` client HTTP/1.1 유지, 기본값 `simple` 유지
- `InventoryLocationHttp2Test`: health GET 200 `HTTP_2`, 토큰 포함 stock PUT 작은 본문 200 `HTTP_2`, 6,000B PUT 200 `HTTP_2`, connector 설정 2,097,152B와 stream 40 확인
- `InventoryLocationTokenPathBypassTest` Root/NonRootContextPathTest: 기존 HTTP/1.1 경로 검증 유지, h2c property 제거
- `RemoteLocationClientTest`와 `RemoteLocationClientCellGuardTest`: simple/jdk 두 client 기존 계약과 bulkhead 통과
- 외부 근거: Spring Boot 4.1 Embedded Web Servers 문서에 Tomcat 11의 `h2c`와 `h2` 기본 지원, `server.http2.enabled` 활성화 기록
- 외부 근거: Java HttpClient 문서에 서버 HTTP/2 미지원 시 HTTP/1.1 자동 폴백 기록
- 외부 근거: Tomcat 11 HTTP/2 Upgrade Protocol 문서에 `maxConcurrentStreams` 100, `maxConcurrentStreamExecution` 20, `initialWindowSize` 65535, `streamReadTimeout` 20000ms 기본값 기록

### 7. 저수준 후보 판정

| 후보 | 판정 | 근거 |
|---|---|---|
| HTTP/2 h2c + JSON | 채택 | 기존 JSON 계약 유지, Tomcat 11 지원, 실제 협상과 6KB POST 테스트 통과 |
| gRPC + Protobuf | 보류 | 본문 절감 219~339B/예약, 스택 상한 5.2~5.9%, 운영과 빌드 표면 증가, ADR-0193 트리거 충족 시 |
| HTTP/2 h2(TLS) | 범위 밖 | 내부 TLS 종단 0건, 공개 edge TLS 도입 시 재검토 |
| Unix domain socket | 보류 | Compose 컨테이너 간 네트워크 적용 불가, 동일 pod/host 배치 전제 |
| WebSocket/SSE | 보류 | 현재 202 polling 계약(ADR-0129) 충분, UI push 요구 시 연결 예산과 함께 검토 |
| AMQP/MQTT | 미도입 | Kafka의 로그 보존, 재처리, DLQ, partition 순서 대체 불가 |
| QUIC/HTTP3/WebTransport | 보류 | 공개 edge 지표 0건, UDP, TLS, 프록시 운영 비용 |
| raw TCP/사설 binary | 미도입 | 보안, 프록시, 관측, 버전 호환 비용 우위 |

## GUI

![h2c-evidence](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1329/h2c-evidence.png)

- 실제 location jar(18090)에 `curl --http2-prior-knowledge`와 `curl --http1.1`을 실행한 terminal 캡처
- 1400x300, sha256 `9b78c5046f2b63ee3dcded3050ed4dc84ecdf1a09e0a2baf86fb6d28f08a32ab`, 2026-12-16 04:42:25~04:42:31 UTC
- 생성 명령: `vhs` terminal 녹화, `ffmpeg -sseof -0.5` 최종 frame PNG 추출, `crop=1400:300:0:0`
- Grafana 캡처 0건: 이번 변경은 부하 실험 0건의 프로토콜 협상 검증이며 Grafana 패널에 protocol version tag 0건, 실제 Tomcat 응답 헤더 terminal 캡처로 대체

## 검증

| 검증 | 명령 | 결과 |
|---|---|---|
| h2c 통합 | `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock ./gradlew --no-daemon :Atlas-inventory-location:test --tests '*InventoryLocationHttp2Test'` | 4 tests 통과, 실제 Tomcat 11 `HTTP_2`, 6KB PUT 200 |
| h2c/Tomcat token 경로 | `./gradlew :Atlas-inventory-location:test --tests '*RootContextPathTest' --tests '*NonRootContextPathTest'` | 통과, HTTP/1.1 경로 검증 유지 |
| location client 계약 | `./gradlew :Atlas-application:test --tests '*RemoteLocationClientTest' --tests '*RemoteLocationClientCellGuardTest'` | 통과 |
| 문서 lint | markdownlint 변경 문서 | 최종 확인 |
| checkstyle | 변경 Java 포함 모듈 | 최종 확인 |

## 개선 전후

| 항목 | 개선 전 | 개선 후 | 근거 |
|---|---:|---:|---|
| location 서버 HTTP/2 h2c 지원 | 0 | 1 | `server.http2.enabled` |
| Tomcat h2c 첫 POST 본문 한도 | 4096B, 6KB 요청 413 | 2,097,152B, 6KB 요청 200 | `InventoryLocationHttp2Test` |
| Tomcat HTTP/2 stream 실행 한도 | 20 | 40 | connector 확인 |
| JDK client HTTP version | HTTP/1.1 고정 | HTTP/2 협상 | `RemoteLocationClient` |
| endpoint 20개 JDK client thread | 70 | 4 | 합성 probe |
| h2c 프로토콜 테스트 | 0 | 4 | 실제 Tomcat |
| gRPC 도입 | 0 | 0(보류) | ADR-0193 트리거 |
| 예약 1건 JSON 본문(request+response) | 606B | 606B(변경 없음) | 일회성 DTO 측정 |
| 제안 proto3 본문 추정 | 606B | 267~387B | 필드 wire 계산, runtime 아님 |

## 한계

- 새 부하 실험 0건, HTTP/2 h2c 처리량과 p95 개선, gRPC runtime 이득 미측정, 기존 EXP-170/171 수치의 새 프로토콜 성능 해석 금지
- JSON wire 크기: 단일 SKU 1 item sample, 다품목과 대용량 응답, 압축 적용 여부에 따라 변동
- proto3 크기: 제안 schema 필드 계산, gRPC 프레임, 헤더, 직렬화 CPU, 별도 포트 비용 미포함
- h2c: 내부 location 서버와 JDK client 경로만 검증, 공개 edge와 nginx upstream HTTP/1.1 유지, HTTP/2 전환 0건
- proxy 경유 h2c: JDK 버그 문서 기반 추정, 실제 proxy 경유 실험 0건
- 위치 DB 단독 병목: 별도 측정 0건, EXP-157 SocketTimeout과 timeout 경로만 근거
- gRPC: 미도입, ADR-0193 trigger를 실제 부하와 JFR로 만족할 때 별도 ADR/EXP 대상
