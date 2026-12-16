# ADR-0192 인프라 데이터 구조와 프로토콜 경계

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [ADR-0159](ADR-0159-global-load-shedding-concurrency.md), [ADR-0167](ADR-0167-settlement-projection-event-driven.md), [ADR-0168](ADR-0168-catalog-search-read-model-event-sync.md), [ADR-0169](ADR-0169-notification-kafka-consumer-group.md), [ADR-0185](ADR-0185-event-dlq-shared-fx-and-expiry-cursor.md), [#1326](https://github.com/Neo1228/ATLAS/issues/1326)

## 문제 정의

- Redis 기능별 키 TTL, 연결 재사용, payload 오류 처리 계약 불일치
- Admission gate pending key의 decision TTL(10분) 사용, 0 이하에서 TTL 없는 `SET 0` 생성
- Catalog cache version key evict 뒤 `1` 복원, 깨진 JSON의 공유 연결 close, `SETEX` 초 단위 절단
- Kafka producer 압축과 DLQ timeout 상한 0건, `.dlq` topic 72시간 기본 보관
- Notification listener factory concurrency의 감사 listener 중복 적용 가능성
- nginx origin 기본 60초 대기, Compose JDBC `tcpKeepAlive` 누락
- PostgreSQL 조회 인덱스 누락 5개, 동일 정의 중복 인덱스 2개

## 결정

### Redis

- Admission pending TTL은 stock TTL(기본 5초), `DECRBY` 결과 0 이하에서 `DEL`
- Catalog cache version은 `SET NX` 밀리초 epoch, evict 후에도 이전 v1 항목 미복원
- Catalog cache 값 파싱 실패는 key 삭제·연결 유지, 쓰기는 `PSETEX` ms TTL, 하한 1ms
- Redis 실패 시 전역 gate와 ad frequency cap 연결 폐기, breaker open 중 release 건너뜀
- Standalone command timeout은 연결 유지, Sentinel 전환과 연결 오류는 재연결
- 4개 client의 TCP connect timeout은 command timeout과 동일

### Kafka

- Relay producer 4종, DLQ publisher, operator producer에 `compression.type=lz4`
- Reservation과 settlement relay linger는 `min(1000ms, send-timeout/4)`
- DLQ producer delivery/request/max.block timeout은 호출자 대기 5초 안
- `infra/kafka-ha`와 event-platform topic-init의 `.dlq` topic은 원본 partition, `retention.ms=1209600000`
- Notification consumer는 `audit-concurrency` 분리(기본 1), `max.poll.interval.ms` 명시(기본 5분)
- DLQ operator `allowed-topics` 기본값에 알림·감사 topic 포함
- Notification DLQ는 원본 partition과 `dlq-original-topic/partition/offset` header 보존 규칙

### 프로토콜과 저장 구조

- SMTP는 기존 timeout에 `auth`, `starttls.enable`, `ssl.enable`, `quitwait` 추가
- 알림 inbox lease 기본값은 DB `statement_timeout`과 SMTP 최악 시간을 덮는 2분
- 정산 이벤트 `schemaVersion`과 `kind` 누락·타입 오류는 DLQ 대상 요청 오류, 알 수 없는 정수 version과 kind는 기존 정지 규칙 따름
- PayPal webhook controller는 원격 검증 전에 인증 알고리즘, HTTPS PayPal cert host, transmission time 15분, 본문 1MiB 검증
- PayPal Payouts 401/403/404/408/409는 `DEFINITIVE_NO_SEND` 제외, 400/422만 definitive
- 내부 예약 bulkhead는 원본 URI 대신 정규화 servlet path 사용
- LLM circuit breaker는 `ConcurrentHashMap`과 메서드 동기화 사용
- 503 결제 공급자·비서 오류에 `Retry-After` header 추가
- 예약 callback 빈 header는 callback 미지정으로 정규화하고 3xx는 전달 실패 처리 규칙
- nginx edge cache에 origin connect 2초, read/write 15초 timeout
- Compose JDBC URL에 `reWriteBatchedInserts`, `tcpKeepAlive`, `connectTimeout=2`
- `V67` migration은 event_inbox 부분 인덱스와 감사 cursor 복합 인덱스, CLICK 부분 인덱스와 Seller 캠페인 인덱스 추가, 중복 인덱스 2개 삭제
- Grafana checkout panel datasource `atlas-prometheus` 명시, 인기 상품 dashboard 제목과 incident 설명 용어 정리

## 개선 전후

| 대상 | 개선 전 | 개선 후 | 검증 |
|---|---|---|---|
| admission pending | TTL 10분, TTL 없는 0 키 | stock TTL, 0 이하 삭제 | `StockAdmissionGateTest` |
| catalog version | evict 뒤 1 복원 | `SET NX` ms epoch | `RedisCatalogReadCacheTest` |
| catalog bad JSON | 공유 연결 close | key 삭제·연결 유지 | `RedisCatalogReadCacheTest` |
| catalog TTL | `SETEX` 초 절단 | `PSETEX` ms, 하한 1ms | `RedisCatalogReadCacheTest` |
| Redis 오류 | 끊긴 연결 재사용 | 연결 폐기와 breaker release skip | gate 테스트 |
| Redis connect | 기본 10초 | command timeout 동일 | `RedisConnectionOptionsTest` |
| Kafka 압축 | 0곳 | 6곳 `lz4` | producer 설정 테스트 |
| Kafka producer timeout | 기본 120초 | DLQ 5초 경계 | producer 설정 테스트 |
| DLQ retention | 72시간 기본 | `.dlq` 14일 명시 | compose diff |
| Kafka poll interval | 미설정 | 3 consumer 5분 | config 테스트 |
| SMTP·lease | timeout 3개, lease 30초 | 옵션 7개, lease 2분 | `PlatformConfigurationTest` |
| PayPal webhook | 로컬 검증 0건 | alg, host, time, body 검증 | `PayPalWebhookControllerTest` |
| PayPal Payouts | 모든 4xx definitive | 400/422만 definitive | `PayPalPayoutsRestClientTest` |
| nginx origin | 기본 60초 | connect 2초, read/write 15초 | `nginx -t` |
| PG 조회 인덱스 | 누락 5, 중복 2 | V67 추가 5와 삭제 2 | migration lint |

## 한계

- 코드, 설정, 계약과 단위 테스트 검증 범위이며 새 부하·장애 실험 수치 0건
- Kafka 압축 이득과 nginx timeout 적정값은 운영 트래픽 분포에서 재측정 대상
- Redis gate는 Testcontainers와 mock 재연결 시험 범위, 실제 restart 시간 분포는 별도 측정 대상
- V67 대형 운영 표 index 생성 시간은 별도 측정 대상, 기존 배포 topic retention 변경은 `kafka-configs.sh --alter` 절차 필수
- PayPal webhook replay 캐시, callback DNS 재검증, outbound base URL HTTPS 강제, DLQ operator 페이지 cursor, Kafka HA 전체 topic init, 보조 datasource URL 통일은 [#1327](https://github.com/Neo1228/ATLAS/issues/1327) 후속 후보
