# ADR-0193 저수준 통신 프로토콜과 전송 계층 선택

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [ADR-0192](ADR-0192-infra-data-structures-and-protocol-boundaries.md), [ADR-0059](ADR-0059-independent-inventory-location-service.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [ADR-0129](ADR-0129-async-reservation-202-polling-contract.md), [ADR-0163](ADR-0163-service-split-scoring-and-saga-pattern.md), [ADR-0170](ADR-0170-saga-pattern-recheck-3broker.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327)
- 관련 실험: [EXP-214](../../03-experiments/EXP-214-low-level-communication-protocol-evaluation.md)

## 문제 정의

- 기존 프로토콜 점검 범위: HTTP API, Kafka, Redis RESP, PostgreSQL wire, SMTP의 설정과 실패 모드
- 저수준 후보(HTTP/2, gRPC, Unix domain socket, WebSocket/SSE, AMQP/MQTT, QUIC)의 미도입 근거와 전환 조건 수치 0건
- order coordinator → inventory-location 동기 호출: HTTP/JSON 1경로
- location 서버 HTTP/1.1 고정, JDK client HTTP/1.1 고정
- 기존 조건: 300/s p95 25~28ms, EXP-170 앱 CPU 평균 73~76%, EXP-171 앱 CPU 평균 71~84%
- gRPC 판단 기준: wire 크기, 프로토콜 스택 CPU, 병목 위치, 실패·운영 비용 비교
- 실무 병목 후보: endpoint별 HttpClient 생성, h2c 업그레이드 첫 POST 본문 크기, 연결당 HTTP/2 stream 실행 상한, proxy 경유 h2c 업그레이드, 위치 DB와 timeout

## 5W1H

| 항목 | 내용 |
|---|---|
| Who | 주 호출자 `Atlas-application` order coordinator, 상대 `Atlas-inventory-location`, 동기 location 호출의 buyer/seller/브라우저 참여 0건 |
| What | 전송(HTTP/1.1, HTTP/2 h2c), 직렬화(JSON, Protobuf 후보), gRPC/streaming/IPC/메시지 후보, idempotency key, service token, timeout, 재시도, circuit, 오류 분류는 기존 계약 유지 |
| When | 이번 변경: location 서버 h2c 기본 지원과 Tomcat h2c 상한 정렬, JDK client HTTP/2 협상, endpoint 공유 request factory, gRPC 전환은 아래 트리거 충족 시 후속 |
| Where | Compose 내부 네트워크 order coordinator → location 서비스 경계, nginx 공개 edge와 브라우저 API와 Kafka event 경로는 범위 밖 |
| Why | 예약 1건 요청 본문 141B, 응답 본문 465B, 요청 전체 545B(헤더 포함), `HttpLocationClient` JFR 스택 5.2%, 503 전부 load shedding, 300/s p95 차이 2.62ms(host load 변동과 겹침), 위치 DB 단독 분리 측정 0건, EXP-157 admitted `SocketTimeoutException` 623/1,000 |
| How | location 서버 `server.http2.enabled` 활성화, Tomcat `maxSavePostSize`와 `maxConcurrentStreamExecution` 정렬, JDK client h2c 협상, 공유 factory 1개, gRPC 필요 시 proto3 IDL과 metadata/deadline/status mapping, dual-run/canary, rollback 포함한 한 경로 전환 |

## 결정

### 1. 내부 location HTTP/2 h2c 지원

- location `application.yml`: `server.http2.enabled: ${INVENTORY_LOCATION_HTTP2_ENABLED:true}`
- 내부 서비스 TLS 종단 0건: Tomcat 11 h2c 사용, HTTP/1.1 client 기존 통신 유지
- h2c 업그레이드 첫 POST 본문 버퍼: `inventory.http2.max-save-post-size` 기본 2,097,152B, Tomcat 기본 4096B는 6KB 본문에서 413 재현, 수정 뒤 200 확인
- 연결당 stream 실행 상한: `inventory.http2.max-concurrent-stream-execution` 기본 40, Tomcat 기본 20은 40 thread location 서버의 한 HTTP/2 연결에서 thread 활용 상한, Tomcat `maxConcurrentStreams` 기본 100 유지
- `RemoteLocationClient` `jdk` 경로: 단일 `ClientHttpRequestFactory`와 `HttpClient`를 모든 location endpoint가 공유, 서버 미지원 시 HTTP/1.1 폴백
- 공유 factory 측정: endpoint 20개와 MockWebServer 조건에서 `HttpClient` selector/worker thread 70개 → 4개, 신규 부하 실험 0건
- `simple` 경로: HttpURLConnection HTTP/1.1 유지, 기본값 `simple` 유지
- 공개 edge, Kafka, Redis, PostgreSQL, SMTP 변경 0건
- proxy 경유 h2c: [JDK-8285972](https://bugs.openjdk.org/browse/JDK-8285972) 기준 Java HttpClient가 proxy를 거치는 h2c에서 upgrade header를 보내지 않고 HTTP/1.1로 동작, 내부 proxy 경유 시 HTTP/1.1 폴백 전제
- HTTP/2 효과 분리 뒤 gRPC 검토: HTTP/2와 gRPC 동시 도입 금지
- 검증: 실제 Tomcat 11 `/actuator/health` GET, 토큰 포함 6000B PUT, connector 설정 2MiB와 stream 40 확인 (`InventoryLocationHttp2Test`), token 경로 probe는 HTTP/1.1 경로 검증 유지

### 2. gRPC·Protobuf 미도입

- 현재 gRPC 절감 범위: JSON 직렬화와 HTTP/1.1 헤더, 프레이밍에 한정, JFR `HttpLocationClient` 5.2% 전체 아님
- 예약 1건 본문: JSON 요청 141B, 응답 465B, proto3 필드 계산 요청 47~87B, 응답 220~300B, 절감 219~339B
- 300/s 절감: 66~102KB/s, 2,000/s 절감: 438~678KB/s
- gRPC 비용: `.proto` 계약, protobuf Gradle plugin, 별도 Netty 포트 또는 servlet HTTP/2 설정, 상태 코드와 deadline 변환, 디버깅 도구
- Spring Boot 4.1 gRPC 서버 starter와 protobuf plugin 공식 지원, 현재 단일 내부 호출 이득 대비 운영 표면 큼
- gRPC load balancing 외부 근거: Microsoft gRPC 성능 문서에 channel 재사용, 연결당 concurrent stream 상한, L4 load balancer의 HTTP/2 연결 고정 문제 기록
- 재검토 트리거 1: 위치 DB와 host load 분리 조건에서 `HttpLocationClient` 스택 CPU 비중 15% 이상 재현
- 재검토 트리거 2: 요청 item 증가로 본문 4KiB 초과, streaming/양방향/다언어 client 계약 요구
- 재검토 트리거 3: HTTP/2 h2c 적용 뒤에도 HTTP/1.1 대비 이득 0건, wire/직렬화 병목 잔존

### 3. gRPC 전환 설계(도입 시 실행)

- 서비스 `atlas.inventory.location.v1.LocationInventory`: unary RPC 10개(`Reserve`, `Cancel`, `Claim`, `Release`, `Restore`, `Restock`, `GetReservation`, `AvailableStock`, `SetStock`, `GetStock`)
- 인증과 멱등성: `X-Atlas-Service-Token` → `x-atlas-service-token` metadata, `Idempotency-Key` → `idempotency-key` metadata
- deadline: 요청 deadline 전파, 서버 남은 deadline 초과 DB 작업 시작 금지
- 오류 mapping: 5xx/429/timeout → `RETRYABLE_UNKNOWN`, 재고 부족과 잘못된 요청 → `DEFINITIVE_REJECTION`, 인증 실패와 endpoint 부재 → `PERMANENT`
- 채널: `ManagedChannel` 재사용, 호출별 생성 금지, 연결당 stream 한도 포화 시 channel pool 검토
- 서버: Netty gRPC 또는 servlet h2c, 현재 Tomcat h2c 검증 결과에 따라 같은 포트 병행 가능한 servlet 우선
- 배포: location 인스턴스별 dual-stack → order read path 일부 canary → 전체 전환, rollback은 `RemoteLocationClient` property로 HTTP/JSON 복귀
- gRPC 도입 결정 전 코드 변경 0건

### 4. 다른 저수준·대체 프로토콜 판정

| 후보 | 사용 경계 | 기대 이득 | 비용·위험 | 판정 |
|---|---|---|---|---|
| HTTP/2 h2c + JSON | 내부 location 동기 호출 | 연결 다중화, 헤더 압축, 기존 JSON 계약 유지 | Tomcat과 client 설정, HTTP/2 stream 관측 필요 | 채택(서버 지원, JDK client 선택) |
| gRPC + Protobuf | 내부 location 동기 호출 | 작은 이진 본문, 강한 계약, deadline과 streaming | 코드 생성, 별도 서버 옵션, binary 디버깅, 운영 표면 | 미도입, 트리거 충족 시 |
| HTTP/2 h2(TLS) | 공개 edge 또는 외부 서비스 | 브라우저와 edge 다중화 | TLS 인증서, nginx, 개발환경 비용 | 범위 밖, edge TLS 도입 시 |
| Unix domain socket | 동일 host/pod 프로세스 | loopback TCP 제거 | Compose 컨테이너 간 네트워크 적용 불가, 이식성 저하 | 미도입, 동일 pod 배치 시 |
| WebSocket/SSE | buyer 상태 push | polling 제거 | 연결 수명, 재연결, 프록시, 인증 상태 관리 | 미도입, UI push 요구와 연결 예산 확인 후 |
| AMQP/MQTT | 비동기 메시징 | 큐, 구독, QoS | Kafka의 로그 보존, 재처리, DLQ, partition 순서 대체 불가 | 미도입 |
| QUIC/HTTP3/WebTransport | 공개 edge와 실시간 | UDP 기반 전송 | 프록시, TLS, 운영, 클라이언트 호환성 | 미도입, 공개 edge 측정 후 |
| raw TCP/사설 binary | 내부 어디든 | 최소 프레이밍 | 보안, 프록시, 관측, 버전 호환 비용 | 미도입 |

## 실패 경로

- h2c 업그레이드 첫 POST가 2MiB 초과: Tomcat 413, 현 API item 수 상한 0건, 한도 초과 요청은 실패
- HTTP/2 연결당 stream 100 초과: Tomcat `STREAM_REFUSED`, 연결당 실행 stream 40 초과는 대기
- proxy 경유 h2c: upgrade header 미전송과 HTTP/1.1 폴백, HTTP/2 협상 보장 0건
- client read timeout 2초: Tomcat HTTP/2 `streamReadTimeout` 20초와 별개, client abort 뒤 서버 작업 지속
- location endpoint 추가: 공유 factory 1개, endpoint별 connection pool은 HttpClient origin 단위로 유지

## 개선 전후

| 항목 | 개선 전 | 개선 후 | 검증 |
|---|---:|---:|---|
| location 서버 HTTP/2 h2c 설정 | 0 | 1 (`server.http2.enabled=true`) | `InventoryLocationHttp2Test` |
| Tomcat `maxSavePostSize` | 4096B(6KB POST 413) | 2,097,152B(6KB POST 200) | `InventoryLocationHttp2Test` |
| Tomcat `maxConcurrentStreamExecution` | 20 | 40(thread 설정) | `InventoryLocationHttp2Test` |
| JDK location client version | HTTP/1.1 | HTTP/2 협상 | `RemoteLocationClientTest`, `InventoryLocationHttp2Test` |
| endpoint 20개 JDK client thread | 70 | 4 | 일회성 MockWebServer probe |
| h2c 협상 테스트 | 0 | 4 | 실제 Tomcat 11, Colima 통과 |
| 예약 1건 요청 본문 | 141B JSON | 47~87B proto3 필드 계산 | 일회성 DTO 직렬화 측정 |
| 예약 1건 응답 본문 | 465B JSON | 220~300B proto3 필드 계산 | 일회성 DTO 직렬화 측정 |
| gRPC 도입 | 0 | 0(보류) | 트리거 조건은 실험 결과 참조 |

## 검증과 한계

- 검증 범위: 코드, 설정, Tomcat h2c GET과 6KB PUT, connector 한도, 기존 location client 계약
- h2c throughput과 p95 변화: 새 부하 실험 0건, 기존 EXP-170/171 HTTP/1.1 수치의 gRPC/HTTP2 성능 해석 금지
- 위치 DB 병목: EXP-148/157/170/171에서 DB 단독 분리 측정 0건, `SocketTimeoutException` 623/1,000과 timeout 경로만 확인
- gRPC: 실제 타입, IDL, runtime benchmark 0건, 47~87B/220~300B는 제안 schema protobuf wire field 계산, Java gRPC runtime과 HTTP/2 헤더/frame 오버헤드 미포함
- 현재 수치: 예약 1건과 단일 SKU sample, 다품목과 대용량 응답에서 재측정
- 외부 비교 근거: [Microsoft gRPC vs HTTP APIs](https://learn.microsoft.com/en-us/aspnet/core/grpc/comparison), [Microsoft gRPC Performance Best Practices](https://learn.microsoft.com/en-us/aspnet/core/grpc/performance), [gRPC Performance Best Practices](https://grpc.io/docs/guides/performance), [Spring Boot 4.1 Embedded Web Servers](https://docs.spring.io/spring-boot/4.1/how-to/webserver.html), [Spring Boot gRPC](https://docs.spring.io/spring-boot/reference/io/grpc.html), [Tomcat 11 HTTP/2 Upgrade Protocol](https://tomcat.apache.org/tomcat-11.0-doc/config/http2.html), [JDK-8285972](https://bugs.openjdk.org/browse/JDK-8285972)
