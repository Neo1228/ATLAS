# EXP-213 인프라 데이터 구조·프로토콜 검증

- 상태: 검증 완료(단위, 설정, 일부 통합, 전체 CI 대기)
- 날짜: 2026-12-16
- 관련: [ADR-0192](../02-decisions/adr/ADR-0192-infra-data-structures-and-protocol-boundaries.md), [프로토콜·통신 경계](../02-decisions/protocol-communication-boundaries.md), [#1326](https://github.com/Neo1228/ATLAS/issues/1326)

## 문제 정의

- Admission pending key TTL 10분과 TTL 없는 0 키
- Catalog cache version evict 후 1 복원, 깨진 JSON 연결 close, `SETEX` 초 절단
- 전역 gate 연결 재사용과 breaker open 중 release 호출
- Kafka producer 압축·bounded timeout 0건, DLQ 14일 retention topic 미반영
- Notification concurrency 감사 listener 중복 적용, `max.poll.interval.ms` 미설정
- nginx origin 기본 60초, JDBC `tcpKeepAlive`·`connectTimeout` 누락
- PostgreSQL 조회 인덱스 누락 5개, 동일 정의 중복 인덱스 2개
- PayPal webhook 원격 검증 전 로컬 검증 0건, Payouts 모든 4xx definitive 분류
- LLM circuit 비동기화 상태, 내부 bulkhead 원본 URI 비교

## 개선 전 상태

- `StockAdmissionGate`: `PEXPIRE pend ARGV[1]`(decision TTL), `SET pend '0'` TTL 0건
- `RedisCatalogReadCache.version()`: `SET VERSION_KEY "1"`, bad JSON catch의 `failConnection`
- `RedisGlobalConcurrencyGate`와 `RedisAdFrequencyCap`: `openBreaker` 연결 정리 0건, release breaker 무시
- Kafka producer `compression.type` 0건, `EventDeadLetterPublisher` timeout 0건
- `NotificationEventConsumer.onAudit` 별도 concurrency 0건, `MAX_POLL_INTERVAL_MS_CONFIG` 0건
- PayPal webhook controller local validation 0건

## 변경 후 상태

- Admission pending TTL은 stock TTL, 0 이하 삭제
- Catalog cache version `SET NX` ms epoch, bad payload key 삭제·연결 유지, `PSETEX` ms
- Global/ad gate 실패 연결 폐기, breaker open 중 release skip
- Redis 4개 client TCP connect timeout 적용
- Kafka producer 6곳 `lz4`, DLQ timeout 5초 경계, relay linger 상한
- `.dlq` topic 14일 retention, notification DLQ 원본 partition·`dlq-original-*` header
- Consumer 3종 `max.poll.interval.ms` 5분, inbox lease 2분, audit concurrency 분리
- SMTP auth/starttls/ssl/quitwait 옵션 추가
- PayPal webhook 로컬 검증, Payouts 4xx 분류, settlement 필드 검증
- Bulkhead 정규화 path, LLM circuit 동시성, 503 `Retry-After`
- Callback 빈 header 정규화와 3xx 실패 처리 규칙
- nginx timeout 3종, JDBC `tcpKeepAlive`, `connectTimeout=2`, `reWriteBatchedInserts`
- `V67` 인덱스 추가 5·삭제 2, Grafana checkout explicit datasource

## 검증과 결과

| 검증 | 명령 | 결과 |
|---|---|---|
| Redis admission TTL·삭제 | `./gradlew :Atlas-application:test --tests '...StockAdmissionGateTest'` | 11 tests 통과 |
| Catalog cache | `--tests '...RedisCatalogReadCacheTest'` | 7 tests 통과 |
| Global/ad gate | `--tests '...RedisGlobalConcurrencyGateTest' --tests '...RedisAdFrequencyCapTest'` | 재연결 test 포함 통과 |
| Redis connect timeout | `--tests '...RedisConnectionOptionsTest'` | 3 client 일치 |
| Kafka producer | `--tests '...KafkaProducerConfigurationTest' --tests '...EventDeadLetterProducerConfigurationTest'` | 통과 |
| Kafka, SMTP, DLQ | `--tests '...NotificationEventConfigurationTest' --tests '...PlatformConfigurationTest'` | 통과 |
| 정산과 PayPal | `--tests '...SettlementEntryEventConsumerTest' --tests '...PayPalWebhookControllerTest' --tests '...SettlementProjectionKafkaIntegrationTest'` | 통과 |
| Payouts | `:Atlas-payment:test --tests '...PayPalPayoutsRestClientTest'` | 통과 |
| 내부 경로·경계 | `--tests '...PayoutRecipientCipherTest' --tests 'com.atlas.PackageLayoutRulesTest' --tests 'com.atlas.ModuleBoundaryTest'` | 통과 |
| 통합 3종 | `AccountNotificationOutboxIntegrationTest`, `ProductChangeEventConsumerIntegrationTest`, `NotificationEventKafkaIntegrationTest` | Colima 통과 |
| Migration lint | `python3 scripts/db/migration-lint.py --audit 2>&1 \| grep V67` | 지적 0건, 전체 61건은 기존 migration |
| Compose | `docker compose config -q` | 통과 |
| nginx | `envsubst` 후 `nginx -t` | syntax ok |
| Grafana datasource | `jq -r '.panels[]\|.datasource.uid' grafana/dashboards/atlas-checkout.json` | `atlas-prometheus` 7개 |
| 문서 lint | markdownlint 변경 문서 | 0 issues |
| Checkstyle | application, payment, ai main/test | 통과 |

## 개선 전후 측정

| 항목 | 개선 전 | 개선 후 | 근거 |
|---|---:|---:|---|
| Kafka producer compression 설정 | 0 | 6 | `rg -l COMPRESSION_TYPE_CONFIG` |
| `.dlq` retention 14일 compose | 0 | 4 | `rg -l 1209600000` |
| nginx origin timeout | 0 | 3 | template |
| Redis TCP connect timeout client | 0/4 | 4/4 | `RedisConnectionOptionsTest` |
| Kafka consumer max poll interval | 0/3 | 3/3 | consumer config |
| SMTP protocol 옵션 | 3 | 7 | application.yml |
| 알림 inbox lease 기본 | 30초 | 2분 | application.yml |
| JDBC keepalive 기본·compose | 1 | 2 | application.yml, compose.yaml |
| JDBC connectTimeout 기본·compose | 0 | 2 | application.yml, compose.yaml |
| Grafana checkout explicit datasource | 0/7 | 7/7 | jq |
| V67 인덱스 추가·삭제 | 0/0 | 5/2 | migration |
| 문서 hot SKU 잔존 | 68줄 | 8줄 | `rg` |

## 한계

- 실제 Kafka broker 압축 후 배치 크기와 처리량은 측정 범위 밖이며 새 부하 실험 수치 0건
- 실제 Redis restart 시간 분포는 측정 범위 밖
- nginx timeout은 운영 응답 분포 실측 대신 애플리케이션 read timeout과 연결 정리 기준 가정
- V67 대형 운영 표 실제 실행 시간은 별도 측정 대상
- 기존 배포 topic retention 변경은 `--create --if-not-exists`로 미적용이며 `kafka-configs.sh --alter` 필수
- [프로토콜·통신 경계](../02-decisions/protocol-communication-boundaries.md) 후속 후보는 [#1327](https://github.com/Neo1228/ATLAS/issues/1327) 추적
