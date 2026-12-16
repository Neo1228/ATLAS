# ADR-0191: 플랫폼 설정·관측·복구 경로 부채 정비

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [ADR-0072](ADR-0072-infrastructure-inventory-and-assumptions.md), [ADR-0127](ADR-0127-config-keys-must-reach-settings-and-internal-values-are-constants.md), [ADR-0189](ADR-0189-scale-out-lifecycle-and-lease-durability.md), [ADR-0190](ADR-0190-domain-ordering-freshness-and-terminology.md), [도메인별 처리 순서와 조회 최신성](../domain-ordering-and-freshness.md), [EXP-212](../../03-experiments/EXP-212-platform-config-recovery-verification.md)
- 관련 결정: [D-285](../00-governance/decision-log.md)

## 문제 정의

1. Compose는 애플리케이션 호스트 포트를 `18080`으로 열고 `ATLAS_PUBLIC_BASE_URL=http://127.0.0.1:18080`을 넘기지만, 계정 메일 링크는 `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL`만 읽고 기본값 `http://localhost:8080`이었다. Compose로 가입·재설정 메일을 보내면 링크 포트가 실제 포트와 달랐다.
2. Spring graceful shutdown 상한은 30초, scheduler 종료 대기 상한은 10초인데 Compose 기본 stop 유예는 10초다. `docker compose stop` 중 정상 종료가 SIGKILL로 끊길 수 있었다.
3. 알림 토큰 순서 guard가 토큰 테이블의 최신 `requested_at`만 비교해, 더 새로운 요청이 outbox에 대기 중이고 아직 토큰을 발급하지 않은 동안에는 오래된 이벤트를 막지 못했다.
4. Catalog Redis read cache는 Lettuce command timeout을 지정하지 않아 Redis 지연 시 검색 요청 스레드가 기본 timeout까지 묶이고, 실패한 연결을 재사용해 장애 후 cache 복구가 지연될 수 있었다.
5. `observability/prometheus.yml`이 base Compose에 없는 `pgbouncer-exporter:9127`을 계속 scrape해 observability profile에 항상 down target을 만들었다. readiness probe도 `readinessState`만으로 DB 연결 불가 인스턴스를 제거하지 않았다.

## 개선 전후

| 대상 | 개선 전 | 개선 후 | 검증 |
|---|---|---|---|
| 계정 메일 링크 URL | `ATLAS_PUBLIC_BASE_URL`이 있어도 메일 기본값 `http://localhost:8080` | `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL` 미설정 시 `ATLAS_PUBLIC_BASE_URL` fallback; 발신자 주소도 yml에서 명시 매핑 | `MailPublicUrlConfigurationTest` |
| Compose shutdown 유예 | Docker 기본 10초, 앱 graceful 30초 | `application.stop_grace_period: 45s` | `docker compose config -q` |
| 알림 대기 요청 순서 | 최신 token 발급 후에만 오래된 이벤트 차단 | token 테이블 + outbox pending `requested_at`을 함께 비교 | `AccountNotificationOutboxIntegrationTest.pendingNewerRequestSkipsOlderNotificationEvent` |
| Catalog Redis 장애 대응 | timeout 없음, 실패 연결 재사용 | command timeout 기본 200ms, 실패 시 연결 해제 후 짧은 circuit 뒤 재연결 | `RedisCatalogReadCacheTest.redisFailureReconnectsAfterShortCircuitWindow` |
| Prometheus target | base에 없는 `pgbouncer-exporter` 항상 down | base config에서 제거, pooler overlay에서만 별도 추가 | `promtool check config` |
| readiness probe | `readinessState`만 포함 | `readinessState,db` 포함. DB 연결 불가 인스턴스는 트래픽 제거 | `PlatformConfigurationTest` |

## 결정

1. **메일 공개 URL은 배포 공개 URL에서 fallback**한다. 전용 변수 `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL`가 있으면 우선하고, 없으면 `ATLAS_PUBLIC_BASE_URL`을 쓴다. `.env.example`의 Compose 예시도 18080으로 맞춘다.
2. **Compose 종료 유예는 애플리케이션 graceful 상한보다 길게** 둔다. `stop_grace_period: 45s`로 SIGTERM 뒤 in-flight 요청과 scheduler 작업이 SIGKILL 전에 끝날 여유를 만든다.
3. **알림 요청 순서 비교는 발급된 토큰과 대기 중 outbox 요청을 모두 포함**한다. 같은 계정·목적의 더 새로운 요청이 대기 중이면 오래된 Kafka 이벤트는 새 토큰을 만들지 않는다.
4. **Redis cache는 요청 경로를 오래 붙잡지 않고 장애 뒤 재연결**한다. `atlas.catalog.cache.command-timeout`(기본 `PT0.2S`)을 설정하고 실패 시 연결을 닫아 circuit cooldown 뒤 새 연결을 만든다.
5. **관측 대상은 실제 Compose 서비스와 일치**시킨다. base Prometheus에서 존재하지 않는 PgBouncer exporter target을 제거하고, pooler 실험은 별도 설정으로 scrape한다. DB 장애 시 readiness가 false가 되도록 readiness group에 `db`를 포함한다.

## 대안과 한계

- 메일 URL을 Compose 환경 변수에만 고정하면 `bootRun`/다른 배포에서 다시 어긋난다. YAML fallback으로 두 경로를 함께 맞춘다.
- `stop_grace_period`를 무한정 늘리면 배포 중단 시간이 길어진다. 45초는 현재 graceful 30초와 scheduler 10초 합을 기준으로 한 상한이다.
- Redis timeout은 검색 cache 요청만 대상으로 짧게 잡는다. Redis가 느리면 cache miss/fallback으로 검색은 계속되고, 정상 복구는 다음 요청 또는 1초 circuit 이후 재시도한다.
- PgBouncer exporter는 삭제하지 않고 base config에서 분리했다. pooler overlay를 다시 운영할 때는 exporter 서비스와 scrape config를 함께 추가한다.
- 이번 작업은 설정·복구 계약 검증이며 새 부하 측정이 아니다. 실제 배포 중 SIGTERM 손실 0과 Redis 장애 복구 시간 분포는 운영 환경 실측 대상이다.

## 검증

- `MailPublicUrlConfigurationTest`, `PlatformConfigurationTest`, `ConfigEnvVarReachabilityTest`, `RedisCatalogReadCacheTest` 통과
- `AccountNotificationOutboxIntegrationTest` 통과: pending newer request skip, stale replay skip, 31분 지연 링크 재설정 성공
- `docker compose config -q` 통과
- `promtool check config` 통과(33 rules)
- 상세 실행 결과와 한계: [EXP-212](../../03-experiments/EXP-212-platform-config-recovery-verification.md)

### Compose 메일 override 전달 정정

- **문제 정의**: `application.yml`의 메일 URL fallback과 발신 주소는 동작했지만 Compose `application` environment가 두 변수를 컨테이너에 넘기지 않아 `.env.local` override가 무시됐다.
- **개선 전**: Compose environment에는 `ATLAS_PUBLIC_BASE_URL`만 있고 `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL`·`ATLAS_ACCOUNT_MAIL_FROM`은 없음.
- **개선 후**: 두 키를 전달한다. 전용 URL이 비면 `ATLAS_PUBLIC_BASE_URL`, 그것도 비면 `http://127.0.0.1:18080`을 사용하고 발신 주소가 비면 `no-reply@localhost`를 사용한다.
- **검증**: `docker compose --profile observability config --format json`으로 기본값, 공개 URL만 지정, 전용 override, 빈 문자열 4개 경우를 확인했다. 결과는 [EXP-212](../../03-experiments/EXP-212-platform-config-recovery-verification.md)에 기록.
