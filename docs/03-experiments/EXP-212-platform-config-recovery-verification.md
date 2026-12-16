# EXP-212 플랫폼 설정·관측·복구 경로 검증

- 상태: 검증 완료
- 날짜: 2026-12-16
- 관련: [ADR-0191](../02-decisions/adr/ADR-0191-platform-config-recovery-and-observability.md), [#1322](https://github.com/Neo1228/ATLAS/issues/1322)

## 문제 정의

- 로컬 Compose 공개 URL과 계정 메일 링크 URL 불일치
- Compose stop 유예가 Spring graceful shutdown보다 짧음
- 알림 outbox의 더 새로운 요청이 대기 중일 때 오래된 이벤트 차단 누락
- Catalog Redis cache command timeout·실패 연결 재사용
- Prometheus에 base Compose에 없는 PgBouncer exporter target과 DB를 보지 않는 readiness

## 개선 전 상태

- `application.yml`의 메일 공개 URL은 `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL:http://localhost:8080`; Compose는 `ATLAS_PUBLIC_BASE_URL=http://127.0.0.1:18080`만 전달.
- Compose `application`에 `stop_grace_period` 0건. Docker 기본 stop timeout 10초, 앱 graceful 상한 30초.
- `AccountRepository.replaceActionTokenForRequest`가 `account_action_token`의 최신 `requested_at`만 조회. outbox pending 행의 `requested_at` 미포함.
- `CatalogCacheConfiguration`이 `RedisClient.create(String)`를 쓰고 timeout을 설정하지 않음. `RedisCatalogReadCache` 예외 시 connection을 닫거나 비우지 않음.
- `observability/prometheus.yml`에 `pgbouncer-exporter:9127` job 존재, 해당 서비스는 Compose에 0건(ADR-0072 기록).
- `application-observability.yml` readiness group 설정 0건.

## 변경

- `atlas.account.mail.public-base-url`를 `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL` → `ATLAS_PUBLIC_BASE_URL` → `http://localhost:8080` 순 fallback으로 변경하고 `atlas.account.mail.from`을 명시 매핑.
- `compose.yaml` application에 `stop_grace_period: 45s` 추가.
- `AccountRepository.replaceActionTokenForRequest`가 token 테이블과 `account_notification_outbox` pending `requested_at`의 최대값을 비교.
- `atlas.catalog.cache.command-timeout`(기본 `PT0.2S`) 추가, Lettuce URI timeout 적용, Redis 예외 시 연결을 닫아 재연결.
- `observability/prometheus.yml`에서 pgbouncer job 제거, readiness group에 `readinessState,db` 추가.

## 개선 후 검증

| 검증 | 명령/위치 | 결과 |
|---|---|---|
| 메일 URL fallback | `MailPublicUrlConfigurationTest` | `ATLAS_PUBLIC_BASE_URL=http://127.0.0.1:18080`만 있을 때 메일 URL이 같은 값으로 해석 |
| readiness·cache timeout 설정 | `PlatformConfigurationTest` | readiness `readinessState,db`, cache timeout `PT0.2S` 확인 |
| env 변수 도달 | `ConfigEnvVarReachabilityTest` | 통과 |
| Redis 재연결 | `RedisCatalogReadCacheTest` | 실패 시 connection close, 1초 circuit 뒤 두 번째 connect 확인 |
| pending 요청 skip | `AccountNotificationOutboxIntegrationTest.pendingNewerRequestSkipsOlderNotificationEvent` | 오래된 이벤트 `skipped`, 새 outbox 요청은 1통 전달 |
| 알림 회귀 | 같은 integration test의 stale replay·31분 지연 링크 | 통과 |
| Compose 문법 | `docker compose config -q` | 통과 |
| Prometheus 설정 | `promtool check config /etc/prometheus/prometheus.yml` | 설정 성공, 33 rules |

실행 명령:

```sh
DOCKER_HOST=unix:///Users/mz01-juwannam/.colima/default/docker.sock \
TESTCONTAINERS_RYUK_DISABLED=true \
JAVA_HOME=/opt/homebrew/opt/openjdk@25 \
./gradlew :Atlas-application:test \
  --tests 'com.atlas.application.config.MailPublicUrlConfigurationTest' \
  --tests 'com.atlas.application.config.PlatformConfigurationTest' \
  --tests 'com.atlas.application.config.ConfigEnvVarReachabilityTest' \
  --tests 'com.atlas.application.provider.catalog.RedisCatalogReadCacheTest' \
  --tests 'com.atlas.account.AccountNotificationOutboxIntegrationTest' --console=plain
docker compose config -q
docker run --rm --entrypoint promtool -v "$PWD/observability:/etc/prometheus:ro" \
  prom/prometheus:v3.5.0 check config /etc/prometheus/prometheus.yml
```

## 한계

- 부하·장애 주입 재측정이 아니라 설정·복구 계약 테스트다.
- 실제 Docker stop 중 in-flight 손실 0과 Redis 장애 복구 시간 분포는 별도 운영/부하 실측 대상이다.
- PgBouncer exporter는 base scrape config에서 제외했다. 풀러 overlay는 이 저장소에 0건이며 운영에서 도입할 때 별도 exporter·scrape 설정이 필요하다.

### Compose 메일 환경 변수 경계 검증

이전 YAML 단위 테스트는 환경 변수를 Spring에 직접 주입해 Compose가 컨테이너 환경을 전달하는지 검증하지 못했다.

```sh
docker compose --profile observability config --format json | jq -r '.services.application.environment | [.ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL,.ATLAS_ACCOUNT_MAIL_FROM] | @tsv'
# default: http://127.0.0.1:18080  no-reply@localhost
# 공개 URL만: http://127.0.0.1:19090  no-reply@localhost
# 전용 override: https://mail.example.test  no-reply@example.test
# 빈 문자열 + 공개 URL: http://127.0.0.1:19090  no-reply@localhost
```

`ConfigEnvVarReachabilityTest.composeApplicationForwardsAccountMailOverridesWithNonblankFallback`이 Compose environment 전달과 fallback 문법을 고정한다.
