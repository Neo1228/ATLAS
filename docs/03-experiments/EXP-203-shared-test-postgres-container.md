# EXP-203 공유 PostgreSQL 테스트 컨테이너 검증

- 상태: 검증 완료
- 날짜: 2026-12-16
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [ADR-0182](../02-decisions/adr/ADR-0182-shared-test-postgres-container.md), [D-275](../00-governance/decision-log.md)
- 선행: [EXP-199](EXP-199-spring-resource-optimization.md), [EXP-075](EXP-075-test-shard-runtime-dependency-cache.md)

## 목적

- 통합 테스트 클래스마다 PostgreSQL 컨테이너를 새로 띄우던 비용을 JVM 단위 공유와 migration 템플릿 DB로 감소
- 클래스별 database clone의 schema·데이터 격리를 전체 `clean check`로 확인
- `coverageAuditCountsEntriesWrittenWhileTheTriggerWasOff`의 같은 millisecond UUIDv7 경계 flaky를 고정 `Clock`으로 제거

## 조건

- 대상: `Atlas-application` 테스트 119개 PostgreSQL 클래스 중 115개 전환, 특수 4개는 전용 컨테이너 유지
- 실행: `ATLAS_TEST_FORKS=2`, JDK 25, Docker PostgreSQL `postgres:18.6`
- 8개 표본: `AccountNotificationOutboxIntegrationTest`, `CatalogIntegrationTest`, `AccountOwnershipIntegrationTest`, `SettlementLedgerIntegrationTest`, `AdServingIntegrationTest`, `PayPalWebhookRetryReadModelIntegrationTest`, `BuyerProductReviewIntegrationTest`, `BaselineSchemaIntegrationTest`
- 표본 실행: `./gradlew --no-build-cache :Atlas-application:cleanTest :Atlas-application:test --tests ...`
- 전체 검증: `./gradlew clean check --console=plain`
- 컨테이너 시작 수 계측: `load-tests/evidence/postgres-start-counter.py`가 Docker start event를 node_exporter textfile collector metric으로 기록, Prometheus `node` job이 5초마다 scrape, Grafana `atlas-test-resource-evidence` panel 1이 `max(atlas_evidence_postgres_container_starts_total{image="postgres:18.6"})`를 표시

## 결과

### 8개 통합 테스트 표본

| 항목 | 수정 전(main) | 수정 후 | 차이 |
|---|---:|---:|---:|
| Gradle test task 실제 시간 | 31.81초 | 26.89초 | -4.92초(-15.5%) |
| postgres:18.6 컨테이너 시작 | 8 | 2 | -6(-75%) |
| 테스트 JVM fork 수 | 2 | 2 | 0 |

- 수정 전 8개 클래스가 각각 컨테이너를 시작해 8건
- 수정 후 2개 Gradle test worker JVM이 공유 컨테이너를 하나씩 시작해 2건
- 각 클래스는 template database clone으로 독립 database를 받아 이전 실행 schema·행과 격리
- 같은 조건에서 Flyway migration은 template 준비 1회 뒤 각 SpringBootTest에서 최신 schema 검증만 실행

### 전체 검증

- `./gradlew clean check --console=plain`: BUILD SUCCESSFUL in 8m 20s
- 전환하지 않은 특수 4개 클래스: custom collation database clone, `pg_stat_statements` preload, role SQL 복사와 Flyway owner 분리, Toxiproxy network alias 적용 대상
- `FlywayConcurrentMigrationIntegrationTest`: `createEmpty()` database에서 59개 migration을 직접 실행하고 통과
- `SettlementEntryEventIntegrationTest`: 수정 전 main과 공유 컨테이너 모두 같은 millisecond UUIDv7 경계에서 `expected 3L but was 0L` 재현, 고정 `Clock` 뒤 통과
- CI static job에서 `AdServingServiceImplTest`의 25ms 내부 deadline이 첫 Mockito·transaction 초기화 지연으로 실패; 입찰 단위 시험 helper deadline을 1초로 고정
- `checkstyleTest`, `compileTestJava`, import 정리 후 표본 실행 통과

## GUI 캡처

실제 Grafana 12.1.1 공식 image renderer가 Prometheus 표본을 1600x520 light theme로 렌더했다. 같은 dashboard panel과 Y축 범위(0~10)를 쓰고 각 실행의 시간 범위만 잘랐다.

### 수정 전: 클래스마다 PostgreSQL 컨테이너

![PostgreSQL container starts before](evidence/pr-1305/postgres-starts-before.png)

- panel 1, epoch 1797347238~1797347272
- 관측값: 0 → 8 (8개 클래스가 각각 시작)
- `evidence/pr-1305/postgres-starts-before.png`, sha256 `cef789ce7aec9b23f69ffe61c4a9b9fb1a331b16b22578f43862a1d1eee10f98`

### 수정 후: 공유 PostgreSQL 컨테이너

![PostgreSQL container starts after](evidence/pr-1305/postgres-starts-after.png)

- panel 1, epoch 1797347282~1797347315
- 관측값: 0 → 2 (2개 test worker JVM이 공유 컨테이너 하나씩 시작)
- `evidence/pr-1305/postgres-starts-after.png`, sha256 `310c94551dfdc1f82cc81387047860a434eb6227fd19fbc409bb56c91589198f`

- 캡처 명령: `RENDER_WIDTH=1600 RENDER_HEIGHT=520 RENDER_THEME=light load-tests/evidence/render-panel.sh atlas-test-resource-evidence 1 <from> <to> <out.png>`
- Grafana dashboard는 `atlas-test-resource-evidence` uid의 panel 1이며 query는 `max(atlas_evidence_postgres_container_starts_total{image="postgres:18.6"})`, 최소 간격 1초, stepAfter 선
- 두 캡처 모두 `evidence-check.py` 플롯 좌우 빈 구간 검사 통과

## 해석

- 8개 표본에서 클래스별 컨테이너 시작 8건이 2건으로 줄고 Gradle test task 시간이 15.5% 감소
- 컨테이너 시작 수 감소는 테스트 JVM fork 수 2를 유지한 조건이므로 클래스별 컨테이너 제거 효과
- template database clone은 SpringBootTest마다 반복되던 Flyway 59개 migration 실행을 줄임; migration 자체를 검증하는 테스트는 빈 database를 유지
- 이 결과는 테스트 자원 절감이며 production 요청 처리량·지연 주장 0건

## 한계

- 단일 호스트, 8개 클래스 표본, n=1 비교; 전체 CI runner 시간과 이 표본 비율의 차이는 미측정
- 전체 `clean check`는 통과만 기록했고 수정 전 main과 같은 조건의 반복측정 1회가 아님
- 공유 컨테이너와 database clone은 같은 JVM 안 장애점이며 database는 JVM 종료까지 유지
- 컨테이너 시작 수는 실제 Docker start event만 세며 image pull, 네트워크, DB 데이터 크기는 별도 측정 범위 밖

## 재현

```sh
# 1) node-exporter textfile collector overlay와 counter 실행
postgres-start-counter.py <out>/atlas_postgres_starts.prom &
# 2) 수정 전 main에서 8개 표본 실행 -> counter 8
cd <main-checkout>
./gradlew --no-build-cache :Atlas-application:cleanTest :Atlas-application:test --tests ... --console=plain
# 3) counter 초기화 뒤 수정 후 worktree에서 같은 8개 표본 실행 -> counter 2
cd <worktree>
./gradlew --no-build-cache :Atlas-application:cleanTest :Atlas-application:test --tests ... --console=plain
# 4) Grafana panel 캡처
RENDER_WIDTH=1600 RENDER_HEIGHT=520 RENDER_THEME=light \
  load-tests/evidence/render-panel.sh atlas-test-resource-evidence 1 <from> <to> <out.png>
```
