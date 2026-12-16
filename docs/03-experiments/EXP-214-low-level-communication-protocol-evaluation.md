# EXP-214 저수준 통신 프로토콜 판정 근거

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — 기존 location 실험 `300/s`, VU `max 500`, S/P `S3/P2`; 이번 측정은 wire 크기와 프로토콜 협상이며 새 부하 run 0건
- 상태: 검증 완료(코드·설정·실제 Tomcat h2c 협상·기존 수치 재사용)
- 날짜: 2026-12-16
- 관련: [ADR-0193](../02-decisions/adr/ADR-0193-low-level-communication-protocols.md), [ADR-0192](../02-decisions/adr/ADR-0192-infra-data-structures-and-protocol-boundaries.md), [프로토콜·통신 경계](../02-decisions/protocol-communication-boundaries.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327)
- 선행 측정: [EXP-168](EXP-168-location-http-client-ab.md), [EXP-170](EXP-170-location-http-client-prewarmed-randomized.md), [EXP-171](EXP-171-host-load-503-profile.md), [EXP-157](EXP-157-hot-sku-multi-sku-jfr.md), [EXP-148](EXP-148-hot-sku-cpu-profile.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S3/P2(기존 location 실험 재사용) |
| rate | 300/s |
| VU/thread | max 500 |
| duration | 60s(기존 EXP-170/171); 이번 EXP는 부하 run 없음 |
| dataset | app 1; PG 1; location 1(기존 EXP-170/171) |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | 프로토콜 도입 전후 판정은 ADR-0193 트리거 참조 |
| 한계 | gRPC runtime benchmark 0건, HTTP/2 h2c throughput 0건, 본문 크기 단일 SKU 1 item |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md), EXP-168/170/171/157/148 |

## 질문

1. order → inventory-location 내부 호출의 실제 JSON wire 크기는 얼마인가
2. 이 호출에서 프로토콜 스택이 병목인지, 위치 DB·timeout·host load가 병목인지 기존 JFR·부하 수치로 분리되는가
3. HTTP/2 h2c를 내부 location 서버와 JDK client에 켤 수 있고 실제로 협상되는가
4. gRPC·Protobuf로 바꾸면 얻는 본문 감소는 얼마이며, 지금 도입할 근거가 있는가
5. Unix domain socket, WebSocket/SSE, AMQP/MQTT, QUIC, raw TCP는 현재 경계에서 어떤 판정인가

## 조건과 측정 방법

- 부하 수치: 새로 실행하지 않고 EXP-148/157/170/171의 동일 내부 location 경로 조건을 인용했다.
- JSON 본문 크기: `LocationRequest`·`LocationResponse` DTO를 Jackson 3.1.7 `JsonMapper`로 직렬화하는 일회성 JUnit으로 실제 필드명·객체 구조를 측정했다. sample UUID는 36자, SKU `sku-a`, 수량 1, 예약 상태는 실제 enum `RESERVED`를 사용했다.
- 요청 전체 크기: `RemoteLocationClient`의 `simple` 경로로 `MockWebServer`에 예약 요청을 보내 `RecordedRequest`의 start line·헤더·본문 바이트를 합산했다. 서비스 토큰은 32바이트, idempotency key는 `order-<UUID>:<LOCATION>` 형식이다.
- protobuf 크기: 제안 proto3 schema의 각 필드를 varint·length-delimited wire 형식으로 계산한 값이다. UUID를 string으로 둔 경우와 16바이트 bytes로 둔 경우를 모두 계산했다. Java gRPC runtime·HTTP/2 헤더·frame 오버헤드는 포함하지 않는다.
- h2c: 실제 Tomcat 11을 띄우는 `InventoryLocationHttp2Test`와 `InventoryLocationTokenPathBypassTest`의 root/non-root context에서 JDK `HttpClient.Version.HTTP_2`로 요청하고 `HttpResponse.version()`을 확인했다.
- 환경: JDK 25, Spring Boot 4.1.2, Colima Docker socket, measure-lock 미사용(새 부하 실행 0건).

## 결과

### 1. 실제 JSON wire 크기

| 대상 | 본문 바이트 | 비고 |
|---|---:|---|
| `reserve` 요청(1 item) | 141 | `orderId`, `items[{sellerId,skuId,quantity}]` |
| `reserve` 요청 전체 | 545 | HTTP/1.1 `simple` client, 헤더 404 + 본문 141 |
| `reserve` 응답(1 item) | 465 | `reservationId`, 등 9개 필드 |
| `availability` 응답 | 150 | `fulfillmentLocationId`, `sellerId`, `skuId`, `available` |
| `stock` 응답 | 200 | `initialCapacity`, `available`, `reserved`, `claimed` |
| `restock` 요청(1 item) | 92 | `items`만 포함 |
| `cancel` 요청 | 50 | `orderId`만 포함 |
| `stock` 요청 | 77 | `sellerId`, `initialCapacity` |

- 300/s 예약 1건/왕복의 JSON 본문 합계는 606B이고, 요청 전체 기준 1건은 545B + 응답 헤더(서버 구현에 따라 수십~수백 B)다. 300/s에서 요청 전체만 대략 160KB/s 수준이며, 2,000/s여도 약 1.1MB/s다.
- 요청 raw 예시: `POST /internal/v1/fulfillment-locations/<uuid>/reservations HTTP/1.1`, `X-Atlas-Service-Token`, `Idempotency-Key`, `Content-Type: application/json`, `Transfer-Encoding: chunked` 헤더가 포함됐다.

### 2. 제안 proto3 필드 크기 계산

제안 schema는 현재 JSON 필드와 같은 필드를 unary RPC로 옮긴다고 가정했다.

| 대상 | JSON 본문 | proto3(UUID string) | proto3(UUID bytes) | 절감 |
|---|---:|---:|---:|---:|
| `reserve` 요청(1 item) | 141B | 87B | 47B | 54~94B |
| `reserve` 응답(1 item) | 465B | 300B | 220B | 165~245B |
| `availability` 응답 | 150B | 87B | 47B | 63~103B |

- 예약 1건 요청+응답 본문 기준 JSON 606B, proto3 267~387B, 절감 219~339B다.
- 300/s에서 이 절감은 65.7~101.7KB/s(약 0.53~0.81Mbps)이고, 2,000/s에서 438~678KB/s다. 본문 크기 감소만으로는 현재 p95·CPU 병목을 설명하지 못한다.

### 3. 기존 부하·JFR에서 본 병목 위치

| 근거 | 값 | 해석 |
|---|---:|---|
| EXP-157 `HttpLocationClient` 스택 비중 | 5.2% | JSON/HTTP client 경로 전체가 차지하는 상한 |
| EXP-148 `HttpLocationClient.reserve` 스택 비중 | 5.9% | 동일 경로의 다른 조건 |
| EXP-157 admitted `SocketTimeoutException` | 623/1,000 (62.3%) | 위치 호출 p99·dropped와 timeout이 주 원인 |
| EXP-170 simple/jdk p95 median | 27.76 / 25.14ms | 차이 2.62ms, arm 변동 10ms 이상과 겹침 |
| EXP-170 앱 CPU 평균/최대 | 71~84% / 113~151% | 프로토콜 교체 전 앱 CPU 압박 존재 |
| EXP-171 503 | 전 arm `503 = critical shed delta` | 503은 load shedding이지 HTTP client 오류 아님 |

- gRPC가 줄일 수 있는 것은 5.2~5.9% 스택의 일부(JSON 직렬화·HTTP 헤더)이며, 위치 DB·row lock·호출 timeout·host load를 줄이지 않는다.
- HTTP/2 자체의 multiplexing·binary framing은 JSON을 유지하면서 켤 수 있으므로, gRPC/Protobuf 전에 h2c로 전송 계층 효과를 분리하는 순서가 비용 대비 합리적이다.

### 4. h2c 협상 검증

- `Atlas-inventory-location`의 `application.yml`에 `server.http2.enabled: ${INVENTORY_LOCATION_HTTP2_ENABLED:true}` 추가.
- `RemoteLocationClient`의 `jdk` client를 `HttpClient.Version.HTTP_2`로 변경. `simple` client는 HTTP/1.1 유지, 기본값 `simple` 유지.
- `InventoryLocationHttp2Test`가 실제 Tomcat 11의 `/actuator/health`를 JDK HTTP/2 client로 호출해 200과 `HTTP_2`를 확인했다.
- `InventoryLocationTokenPathBypassTest`의 Root/NonRootContextPathTest가 같은 Tomcat에서 h2c 협상을 확인했다.
- `RemoteLocationClientTest`·`RemoteLocationClientCellGuardTest`가 simple/jdk 두 client의 기존 계약과 bulkhead를 계속 통과했다.
- 외부 근거: Spring Boot 4.1 Embedded Web Servers 문서는 Tomcat 11이 `h2c`와 `h2`를 기본 지원하고 `server.http2.enabled`로 켠다고 기록한다. Java HttpClient 문서는 서버가 HTTP/2를 지원하지 않으면 HTTP/1.1로 자동 폴백한다고 기록한다.

### 5. 저수준 후보 판정

| 후보 | 판정 | 근거 |
|---|---|---|
| HTTP/2 h2c + JSON | 채택 | 기존 JSON 계약 유지, Tomcat 11 지원, 실제 협상 테스트 통과 |
| gRPC + Protobuf | 보류 | 본문 절감 219~339B/예약, 스택 상한 5.2~5.9%, 운영·빌드 표면 증가. ADR-0193 트리거 충족 시 |
| HTTP/2 h2(TLS) | 범위 밖 | 내부 TLS 종단 0건, 공개 edge TLS 도입 시 재검토 |
| Unix domain socket | 보류 | Compose 컨테이너 간 네트워크에는 적용 불가, 동일 pod/host 배치 전제 필요 |
| WebSocket/SSE | 보류 | 현재 202 polling 계약(ADR-0129)으로 충분, UI push 요구 시 연결 예산과 함께 검토 |
| AMQP/MQTT | 기각 | Kafka의 로그 보존·재처리·DLQ·partition 순서를 대체 못함 |
| QUIC/HTTP3/WebTransport | 보류 | 공개 edge 지표 없음, UDP·TLS·프록시 운영 비용 |
| raw TCP/사설 binary | 기각 | 보안·프록시·관측·버전 호환 비용이 이득보다 큼 |

## 검증

| 검증 | 명령 | 결과 |
|---|---|---|
| h2c 통합 | `DOCKER_HOST=unix:///Users/mz01-juwannam/.colima/default/docker.sock ./gradlew --no-daemon :Atlas-inventory-location:test --tests '*InventoryLocationHttp2Test'` | 통과, 실제 Tomcat 11 `HTTP_2` |
| h2c/Tomcat token 경로 | `./gradlew :Atlas-inventory-location:test --tests '*RootContextPathTest' --tests '*NonRootContextPathTest'` | 통과 |
| location client 계약 | `./gradlew :Atlas-application:test --tests '*RemoteLocationClientTest' --tests '*RemoteLocationClientCellGuardTest'` | 통과 |
| 문서 lint | markdownlint 변경 문서 | 별도 최종 확인 |
| checkstyle | 변경 Java 포함 모듈 | 별도 최종 확인 |

## 개선 전후

| 항목 | 개선 전 | 개선 후 | 근거 |
|---|---:|---:|---|
| location 서버 HTTP/2 h2c 지원 | 0 | 1 | `server.http2.enabled` |
| JDK client HTTP version | HTTP/1.1 고정 | HTTP/2 협상 | `RemoteLocationClient` |
| h2c 프로토콜 테스트 | 0 | 3(통합 1, token context 2) | 실제 Tomcat |
| gRPC 도입 | 0 | 0(보류) | ADR-0193 트리거 |
| 예약 1건 JSON 본문(request+response) | 606B | 606B(변경 없음) | 일회성 DTO 측정 |
| 제안 proto3 본문 추정 | 606B | 267~387B | 필드 wire 계산, runtime 아님 |

## 한계

- 새 부하 실험 0건이다. HTTP/2 h2c의 처리량·p95 개선과 gRPC runtime 이득은 측정하지 않았고, 기존 EXP-170/171 수치를 새 프로토콜 성능으로 해석하지 않는다.
- JSON wire 크기는 단일 SKU 1 item 샘플이다. 다품목·대용량 응답과 압축 적용 여부에 따라 달라진다.
- proto3 크기는 제안 schema의 필드 계산이며 gRPC 프레임·헤더·직렬화 CPU·별도 포트 비용을 포함하지 않는다.
- h2c는 내부 location 서버와 JDK client 경로만 검증했다. 공개 edge와 nginx upstream은 HTTP/1.1 유지이며 HTTP/2 전환을 하지 않았다.
- gRPC 도입은 하지 않았으며, ADR-0193 trigger를 실제 부하·JFR로 만족할 때 별도 ADR/EXP로 진행한다.
