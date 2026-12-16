# ADR-0193 저수준 통신 프로토콜과 전송 계층 선택

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [ADR-0192](ADR-0192-infra-data-structures-and-protocol-boundaries.md), [ADR-0059](ADR-0059-independent-inventory-location-service.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [ADR-0129](ADR-0129-async-reservation-202-polling-contract.md), [ADR-0163](ADR-0163-service-split-scoring-and-saga-pattern.md), [ADR-0170](ADR-0170-saga-pattern-recheck-3broker.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327)
- 관련 실험: [EXP-214](../../03-experiments/EXP-214-low-level-communication-protocol-evaluation.md)

## 문제 정의

- 지금까지 프로토콜 점검은 HTTP API, Kafka, Redis RESP, PostgreSQL wire, SMTP 같은 사용 중인 경로의 설정과 실패 모드에 집중했고, HTTP/2·gRPC·Unix domain socket·WebSocket/SSE·AMQP/MQTT·QUIC 같은 전송·직렬화 후보를 왜 쓰지 않는지와 전환 조건을 수치로 남기지 않았다.
- order coordinator에서 분리 location 서비스로 가는 동기 호출은 HTTP/JSON 한 경로이며, location 서버는 HTTP/1.1만 받고 JDK client도 HTTP/1.1로 고정돼 있었다. 이 경로는 예약 1건의 본문이 작지만 300/s에서 p95 25~28ms, 앱 CPU 평균 71~84%가 관측됐다.
- gRPC를 도입할지 판단하려면 현재 wire 크기, 프로토콜 스택 CPU 비중, 병목 위치, 실패·운영 비용을 같은 표에서 비교해야 한다. 내부 호출 하나를 gRPC로 바꾸는 일은 payload 감소만으로 정당화되지 않는다.

## 5W1H

| 항목 | 내용 |
|---|---|
| Who | 주 호출자는 `Atlas-application`의 order coordinator이고, 상대는 `Atlas-inventory-location`이다. 외부 buyer/seller와 브라우저는 동기 location 호출에 참여하지 않는다. |
| What | 전송은 HTTP/1.1 또는 HTTP/2 h2c, 직렬화는 기존 JSON, 후보는 gRPC/Protobuf, streaming, 다른 IPC/메시지 프로토콜이다. idempotency key, service token, connect/read timeout, 재시도·circuit, 오류 분류는 기존 계약을 유지한다. |
| When | 이번 변경에서는 location 서버의 h2c(HTTP/2 cleartext) 기본 지원과 JDK client의 HTTP/2 협상을 도입한다. gRPC 전환은 아래 트리거를 실제 측정에서 만족할 때만 후속으로 한다. |
| Where | Compose 내부 네트워크의 order coordinator → location 서비스 경계다. nginx 공개 edge, 브라우저 API, Kafka event 경로는 이번 결정 범위가 아니다. |
| Why | 예약 1건 요청 본문은 141B, 응답 본문은 465B에 불과하고 요청 전체도 헤더 포함 545B다. JFR 스택에서 `HttpLocationClient` 비중은 5.2%, 503은 전부 load shedding이었고, 검토한 p95 차이는 2.62ms로 host load 변동 폭보다 작았다. payload·프로토콜 스택이 아니라 위치 DB·호출 timeout·host load가 우선 병목이다. |
| How | location 서버에 `server.http2.enabled`를 열고 JDK client가 h2c를 협상하게 한다. gRPC가 필요해질 때는 proto3 IDL, metadata token/idempotency/deadline, status mapping, dual-run/canary, rollback을 포함한 한 경로 전환으로 설계한다. |

## 결정

### 1. 내부 location HTTP/2 h2c 지원

- `Atlas-inventory-location`의 `application.yml`에 `server.http2.enabled: ${INVENTORY_LOCATION_HTTP2_ENABLED:true}`를 둔다. 내부 서비스는 TLS 종단이 없으므로 Tomcat 11의 h2c를 사용하고, HTTP/1.1 client는 기존대로 통신한다.
- `RemoteLocationClient`의 `jdk` 경로는 `HttpClient.Version.HTTP_2`로 만든다. Java HttpClient는 서버가 HTTP/2를 지원하지 않으면 HTTP/1.1로 폴백한다. `simple` 경로는 HttpURLConnection HTTP/1.1을 유지하고 기본값도 `simple`을 유지한다.
- 공개 edge(Tomcat·nginx)와 Kafka·Redis·PostgreSQL·SMTP 경로는 이번 변경에서 건드리지 않는다. HTTP/2는 유지보수 가능한 내부 wire 실험이고, gRPC/Protobuf로 바로 넘어가기 전에 HTTP/2 자체의 효과를 분리하기 위한 것이다.
- 검증은 실제 Tomcat 11의 `/actuator/health`를 JDK HttpClient `HTTP_2`로 호출해 `response.version() == HTTP_2`를 확인하는 `InventoryLocationHttp2Test`와 token 경로 probe에서 h2c 협상을 확인한다.

### 2. gRPC·Protobuf는 지금 도입하지 않는다

- 현재 측정에서 gRPC가 줄일 수 있는 범위는 JSON 직렬화와 HTTP/1.1 헤더·프레이밍이고, JFR 스택 기준 `HttpLocationClient` 5.2% 전체가 아니다. 예약 1건 기준 본문을 proto3 필드로 계산하면 요청 47~87B, 응답 220~300B로 JSON 141B/465B보다 220~339B 작지만, 300/s에서 이 차이는 약 66~102KB/s다.
- gRPC는 `.proto` 계약, protobuf Gradle plugin, 별도 Netty 포트 또는 servlet HTTP/2 설정, 상태 코드·deadline 변환, 디버깅 도구를 추가한다. Spring Boot 4.1은 gRPC 서버 starter와 protobuf plugin을 공식 지원하지만, 이 프로젝트의 한 내부 호출에서 얻는 이득보다 운영 표면이 커진다.
- 다음 중 하나가 실험에서 확인될 때 gRPC를 재검토한다.
  - location 호출이 JSON/HTTP 스택에서 p99 또는 CPU의 주 원인이고, 위치 DB와 host load를 분리했을 때 `HttpLocationClient` 스택 비중이 15% 이상으로 재현된다.
  - 한 요청의 item 수 증가 등으로 본문이 4KiB를 넘거나, streaming·양방향 통신·다언어 client가 실제 계약 요구가 된다.
  - HTTP/2 h2c를 켠 뒤에도 HTTP/1.1 대비 이득이 없고, wire 크기·직렬화 비용이 병목으로 남는다.

### 3. gRPC 전환 설계(도입 시 실행할 방법)

- `atlas.inventory.location.v1.LocationInventory`에 `Reserve`, `Cancel`, `Claim`, `Release`, `Restore`, `Restock`, `GetReservation`, `AvailableStock`, `SetStock`, `GetStock`의 unary RPC를 둔다. 기존 HTTP 경로는 전환 기간 동안 병행 유지한다.
- `X-Atlas-Service-Token`은 gRPC metadata `x-atlas-service-token`으로, `Idempotency-Key`는 `idempotency-key` metadata로 옮긴다. 요청 ID와 deadline은 gRPC deadline으로 전파하고, 서버는 남은 deadline을 벗어난 DB 작업을 시작하지 않는다.
- HTTP 상태·provider code는 서버에서 기존 `LocationClientException.Failure`로 매핑한다. 예: 재시도 가능한 5xx/429/timeout은 `RETRYABLE_UNKNOWN`, 재고 부족·잘못된 요청은 `DEFINITIVE_REJECTION`, 인증 실패·없는 endpoint는 `PERMANENT`를 유지한다.
- `ManagedChannel`은 재사용하고, 호출별로 채널을 만들지 않는다. 서버는 Netty gRPC 또는 servlet h2c 중 하나를 선택하되, 현재 Tomcat h2c 경로를 이미 검증했으므로 같은 포트에서 병행할 수 있는 servlet 구성을 우선한다.
- 배포는 location 인스턴스별 dual-stack → order의 read path 일부 canary → 전체 전환 순서로 하고, 문제가 생기면 `RemoteLocationClient`의 property로 HTTP/JSON으로 되돌린다. 이 설계는 gRPC 도입 결정 전에는 코드 0건이다.

### 4. 다른 저수준·대체 프로토콜 판정

| 후보 | 사용 경계 | 기대 이득 | 비용·위험 | 판정 |
|---|---|---|---|---|
| HTTP/2 h2c + JSON | 내부 location 동기 호출 | 연결 다중화·헤더 압축, 기존 JSON 계약 유지 | Tomcat·클라이언트 설정, HTTP/2 stream 흐름 관측 필요 | 채택(서버 지원, JDK client 선택) |
| gRPC + Protobuf | 내부 location 동기 호출 | 작은 이진 본문, 강한 계약, deadline·streaming | 코드 생성·별도 서버 옵션·binary 디버깅·운영 표면 | 미도입, 트리거 충족 시 |
| HTTP/2 h2(TLS) | 공개 edge 또는 외부 서비스 | 브라우저·edge 다중화 | TLS 인증서·nginx·개발환경 비용 | 범위 밖, edge TLS 도입 시 |
| Unix domain socket | 같은 host/pod 프로세스 | loopback TCP 제거 | 현재 Compose는 컨테이너 간 네트워크라 적용 불가, 이식성 저하 | 미도입, 동일 pod 배치 시 |
| WebSocket/SSE | buyer 상태 push | polling 제거 | 연결 수명·재연결·프록시·인증 상태 관리 | 미도입, UI push 요구와 연결 예산 확인 후 |
| AMQP/MQTT | 비동기 메시징 | 큐·구독·QoS | Kafka의 로그 보존·재처리·DLQ·partition 순서를 대체 못함 | 미도입 |
| QUIC/HTTP3/WebTransport | 공개 edge·실시간 | UDP 기반 전송 | 프록시·TLS·운영·클라이언트 호환성 | 미도입, 공개 edge 측정 후 |
| raw TCP/사설 binary | 내부 어디든 | 최소 프레이밍 | 보안·프록시·관측·버전 호환 비용 | 미도입 |

## 개선 전후

| 항목 | 개선 전 | 개선 후 | 검증 |
|---|---:|---:|---|
| location 서버 HTTP/2 h2c 설정 | 0 | 1 (`server.http2.enabled=true`) | `InventoryLocationHttp2Test` |
| JDK location client version | HTTP/1.1 | HTTP/2 협상 | `RemoteLocationClientTest`, `InventoryLocationHttp2Test` |
| h2c 협상 테스트 | 0 | 2 context token probe + 1 통합 | 실제 Tomcat 11, Colima 통과 |
| 예약 1건 요청 본문 | 141B JSON | 47~87B proto3 필드 계산 | 일회성 DTO 직렬화 측정 |
| 예약 1건 응답 본문 | 465B JSON | 220~300B proto3 필드 계산 | 일회성 DTO 직렬화 측정 |
| gRPC 도입 | 0 | 0(보류) | 트리거 조건은 실험 결과 참조 |

## 검증과 한계

- 이번 변경의 검증 범위는 코드·설정·Tomcat h2c 협상·기존 location client 계약이다. h2c를 켠 뒤의 throughput·p95 변화는 새 부하 실험 0건이며, 기존 EXP-170/171의 HTTP/1.1 수치를 gRPC나 HTTP/2 성능으로 해석하지 않는다.
- gRPC는 실제 타입·IDL·런타임 benchmark를 수행하지 않았고, 47~87B/220~300B는 제안 schema의 protobuf wire field 계산이다. Java gRPC runtime과 HTTP/2 헤더·frame 오버헤드는 포함하지 않는다.
- 현재 수치는 예약 1건·단일 SKU sample이며, 다품목·대용량 응답에서는 gRPC/HTTP2 이득이 달라질 수 있다. 바뀌면 같은 EXP-170 조건으로 재측정한다.
- 외부 비교 근거는 [Microsoft gRPC vs HTTP APIs](https://learn.microsoft.com/en-us/aspnet/core/grpc/comparison), [gRPC Performance Best Practices](https://grpc.io/docs/guides/performance), [Spring Boot 4.1 Embedded Web Servers](https://docs.spring.io/spring-boot/4.1/how-to/webserver.html), [Spring Boot gRPC](https://docs.spring.io/spring-boot/reference/io/grpc.html)를 사용했다.
