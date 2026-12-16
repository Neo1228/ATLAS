# 프로토콜·통신 경계 점검표

ATLAS의 외부 서비스와 분리 JVM, 내부 프로세스 사이 통신을 프로토콜별로 정리한 표이며 근거는 [ADR-0192](adr/ADR-0192-infra-data-structures-and-protocol-boundaries.md), [ADR-0193](adr/ADR-0193-low-level-communication-protocols.md), [ADR-0194](adr/ADR-0194-http-request-total-deadline.md), [EXP-213](../03-experiments/EXP-213-infra-data-structures-and-protocol-verification.md), [EXP-214](../03-experiments/EXP-214-low-level-communication-protocol-evaluation.md), ADR-0195와 [EXP-216](../03-experiments/EXP-216-upstream-retry-after.md) 추가, 장애 격리 결정은 [ADR-0196](adr/ADR-0196-failure-propagation-isolation.md), 후속 후보는 [#1327](https://github.com/Neo1228/ATLAS/issues/1327)

## 적용 현황

| 프로토콜 / 경계 | 현재 보강 | 검증 | 남은 후속 후보 |
|---|---|---|---|
| HTTP API (Tomcat) | graceful shutdown, 압축, 429/503 `Retry-After`, 정규화 bulkhead path와 cache header | `PlatformConfigurationTest`, `PayoutRecipientCipherTest` | 요청 단위 total deadline |
| HTTP edge cache (nginx) | origin connect 2초, read/write 15초, upstream keepalive, cache bypass header | `nginx -t` | 실트래픽 timeout 분포 |
| PayPal OAuth/REST | HTTPS와 host 검증, connect 2초/read 10초, `PayPal-Request-Id`, bulkhead, 3xx 실패 | PayPal 테스트 | 업스트림 `Retry-After` 해석 |
| PayPal webhook | 헤더 shape, HTTPS PayPal host, 15분 시간창, 1MiB 본문검증, DLQ header와 partition 통일 | `PayPalWebhookControllerTest`, `NotificationEventConfigurationTest` | 서명 replay 캐시, cert 체인 로컬 검증 |
| 내부 location HTTP | idempotency key, 요청 전체 deadline(connect/read), bulkhead, circuit 옵션, token 정규화 path, Tomcat h2c와 JDK client HTTP/2 협상, h2c POST 2MiB 버퍼와 stream 실행 40, 공유 request factory | `StockAdmissionGateTest`, `InternalApiTokenPathBypassTest`, `InventoryLocationHttp2Test`, `RemoteLocationClientTest` | callback 전송 직전 DNS 재검증과 IP pinning, gRPC trigger 측정 |
| LLM HTTP | connect/read timeout, failover 금지 규칙, circuit 동시성 보호, 429 `Retry-After` 해석과 5초 상한 | `ChatCompletionServiceImplTest`, `OpenAiChatClientTest` | 429 외 상태 코드 `Retry-After` 연동 |
| Kafka event protocol | acks=all, idempotence, `lz4`, linger/timeout, `max.poll.interval.ms`, DLQ 원본 partition, `dlq-original-*`, 14일 retention | `KafkaProducerConfigurationTest`, `NotificationEventConfigurationTest`, `SettlementEntryEventConsumerTest` | DLQ operator cursor 페이지, HA init 전체 topic |
| Redis RESP | command/connect timeout, TTL·삭제, version NX, bad payload 격리, 실패 연결 폐기 | Redis 4종 테스트 | Redis Cluster hash tag |
| PostgreSQL wire | statement/lock/idle timeout, `tcpKeepAlive`, `connectTimeout=2`, `reWriteBatchedInserts`, pool 예산 | `SyncReplicationCancelGuardTest`, `PlatformConfigurationTest` | 보조 datasource URL 옵션 통일 |
| SMTP | connect/read/write 5초, auth/starttls/ssl/quitwait, inbox lease 2분 | `PlatformConfigurationTest`, 알림 통합 테스트 | 실제 TLS 587 relay 검증 |
| 예약 callback HTTP | 공인 IP URL 검증, 3xx 실패, full jitter, retry budget, JDK HttpClient HTTP/1.1 전체 deadline | `ReservationWebhookSchedulerTest` | DNS 재검증, terminal state별 이벤트, HMAC·stable occurredAt |

## 저수준 전송·직렬화 판정

[ADR-0193](adr/ADR-0193-low-level-communication-protocols.md): HTTP/JSON 위 HTTP/2 h2c 선행, gRPC와 Protobuf는 측정 트리거 충족 전 미도입

- 내부 location 예약 1건: JSON 요청 본문 141B, 응답 본문 465B, 요청 전체 545B(헤더 포함)
- 제안 proto3 필드 계산: 요청 47~87B, 응답 220~300B
- `HttpLocationClient` JFR 스택 비중: 5.2~5.9%
- Tomcat h2c 첫 POST 6KB: 수정 전 413, maxSavePostSize 2MiB 수정 후 200
- Tomcat HTTP/2 stream 실행 한도: 기본 20, thread 40에 맞춰 40
- endpoint 20개 JDK client thread: 70 → 4
- 300/s p95 차이: 2.62ms, host load 변동과 겹침
- 503 전부 load shedding

| 후보 | 5W1H 요약 | 현재 판정 |
|---|---|---|
| HTTP/2 h2c + JSON | order coordinator → location 내부 경계, 기존 계약 유지, Tomcat 11 `server.http2.enabled`와 JDK client HTTP/2 협상 | 채택 |
| gRPC + Protobuf | 같은 내부 경계, 본문 219~339B 절감, deadline과 streaming 후보, 코드 생성, 별도 서버 옵션, binary 디버깅 비용 | 보류, ADR-0193 트리거 충족 시 |
| HTTP/2 h2(TLS) | 공개 edge 또는 외부 서비스, TLS 인증서와 nginx 비용 | 범위 밖 |
| Unix domain socket | 동일 host/pod 프로세스, 현재 Compose 컨테이너 간 네트워크 적용 불가 | 보류 |
| WebSocket/SSE | buyer 상태 push, 현재 202 polling 계약(ADR-0129) 충분 | 보류 |
| AMQP/MQTT | 비동기 메시징, Kafka 로그 보존, 재처리, DLQ, partition 순서 대체 불가 | 미도입 |
| QUIC/HTTP3/WebTransport | 공개 edge와 실시간, UDP, TLS, 프록시 운영 비용 | 보류 |
| raw TCP/사설 binary | 내부 어디든, 보안, 프록시, 관측, 버전 호환 비용 | 미도입 |

## 점검 기준

- 호출자와 프로토콜과 상대의 실패 모드를 함께 점검
- HTTP 상태 코드만 아니라 redirect, timeout, body 크기, header 계약 확인
- 내부 통신도 신뢰 경계이며 서비스 토큰 경로는 컨테이너 정규화 경로 기준
- 메시지 계약은 생산자, 소비자, 운영자 도구의 header와 partition 규칙 일치 필수
- timeout은 TCP connect와 command/read, lease, consumer `max.poll.interval`, caller 대기 시간을 서로 넘지 않게 설정
- 개선 전후는 문자열과 설정, 테스트 수로 측정. 예: compression 적용 0에서 6, `.dlq` retention 0에서 4, nginx timeout 0에서 3, checkout datasource 0에서 7
