# EXP-221 교체 단계별 전용 풀과 서버 연결 예산

- 상태: 구현과 단위 검증 완료, 신규 부하 측정 0회
- 작업: [#1336](https://github.com/Neo1228/ATLAS/issues/1336), [구현 계획](../plans/issue-1336-rollout-db-budget.md)
- 근거: [FR-037](../01-requirements/requirements-index.md), [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md), [트래픽 인벤토리](traffic-scenario-inventory.md)

## 문제와 기준선

각 앱이 자기 몫을 지켜도 새 앱을 띄우는 동안 기존 앱의 연결이 남는다. 이때 주문 처리와 복구 작업의 DB 연결 대기 위험이 커진다.

기준 SHA `5d9d63ac27686c341274003c651ff2b2214ff9a0`의 health는 주 풀 10만 확인한다. 상태 조회 풀 5와 검색 풀 5가 같은 DB를 쓴다면 앱 한 대의 연결 상한은 `10 + 5 + 5 = 20`이다. 앱이 2대, 3대, 2대로 바뀌는 단계의 상한은 아래 표와 같다. 설정을 더한 값으로, 실제 연결 수나 처리량을 측정한 결과는 아니다.

[EXP-217](EXP-217-failure-propagation-verification.md)에서 장애 격리를 다뤘지만 전용 풀 예산은 후속으로 남겼다. [EXP-038](EXP-038-scale-out-limits-and-infra.md)의 pooler 측정은 배치와 부하가 달라 이번 기준선에서 제외했다.

## 변경과 계산 기대값

- 실제 설정에서 활성 역할과 풀 상한 추출, 배포자가 확정한 물리 대상과 단계별 생존 수 입력
- 전용 풀과 별칭 구분, 독립 pooler별 backend 한도 1회 반영
- 기존 readiness, 인스턴스별 주 풀 예산, 운영 DB 스키마와 기본값 유지
- 별도 CLI에서 `WITHIN`, `OVER`, `UNKNOWN` 판정, 최신 물리 매핑 확인 필수

전용 풀 상한을 하나로 더하면 독립 DB까지 차단할 위험이 있다. 실측 대기만 보는 방법으로는 새 앱의 수신 전에 판단하기 어렵다. 그래서 사전 예산과 실제 대기 및 완료 건수를 따로 기록한다. 역할 지문에 주소가 없으므로 배포자가 실제 경로도 확인해야 한다.

| 계산 셀 | 상한과 순허용량 (추정 입력) | 기대 판정 |
|---|---|---|
| 동일 서버 | app 40→60→40 / 59 | 겹침 단계만 OVER |
| 분리 서버 | app 30→45→30 / 45, read 10→15→10 / 15 | WITHIN |
| pooler와 동일 DB의 직결 작업 | client 40→60→40 / 64, app backend 24+8 / 32 | WITHIN |
| read 예산 누락 | app 45 / 44, read 15 / 미확정 | UNKNOWN, app 초과 보존 |

## 측정 조건과 증거

아래 조건과 성공 기준은 모두 추정이다. A(대조군)와 B(실험군)는 같은 호스트에서 동일한 관측 코드와 테스트 데이터를 사용한다. 분리 DB는 같은 데이터의 독립 복사본으로, 복제 지연은 비교 대상이 아니다.

- 환경: JDK 25, 격리 PostgreSQL 18.6, 앱 2 vCPU / 1 GiB, 주 DB 2 vCPU / 2 GiB
- 테스트 데이터: 카탈로그 상품 1,000개와 2,000 SKU 및 합성 구매자 1,440명
- 표본: 토폴로지 3종마다 AB/BA/AB 3쌍, 총 18회
- 요청 10건당 카탈로그 검색 4건, 예약 상태 조회 3건, checkout 2건, 직접 위치 예약 제출 1건

무작위 시드 1336과 48–80 VU에서 웜업 60초를 거친다. 본 측정은 180초 동안 초당 40건씩 시작하는 조건으로 계획한 논리 요청은 7,200건이다.

시작 후 60초에 새 앱을 띄우고 실제 지문과 풀 상한이 맞으면 수신을 시작한다. 120초에 이전 앱을 수신에서 제외하되 마지막 연결을 반환할 때까지 겹치는 예산에 포함한다. 신규 주문 제출은 180초에 끊고 300초를 마감으로 잡는다.

- 정상 순허용량: 동일 DB 60, 분리 DB 45+15, pooler client 64 및 backend 24, 별도 위치 DB 10
- 초과 조건: 실제 DB 연결 한도의 변경 없이 정답표의 59로 사전 판정
- 분모: 계획 checkout 1,440건, 미시작이나 실패와 관계없이 유지
- 분자: checkout, 주문, 예약 workflow가 모두 처음으로 RESERVED 상태에 도달한 고유 커밋
- 목표: 예약 중복 및 연결 불일치 0건, 각 정상 쌍에서 B−A ≥ −1%p

격리 DB에만 설치하는 지연 트리거는 세 상태가 RESERVED로 일치하는 최초 커밋을 기록한다. `pg_xact_commit_timestamp(xmin)`으로 마감 전 커밋을 확인한다. HTTP 503 및 HTTP 202 응답과 유실이나 타임아웃은 완료 건수에서 뺀다. 직접 위치 예약은 별도로 셈하며 동일 키 재시도와 후속 만료도 구분한다.

### 보존 자료와 지표

- 공통 자료: `manifest.json`, `case-*.json`, `report-*.json`
- 실행별 로그: `observations.jsonl` 및 `*-connections.jsonl`
- 실행별 대사, 교체 시점과 자원: `ledger.json`, `events.json`, `resources.json`
- 지표: 완료 지연과 풀별 점유, 연결 획득 대기 및 timeout
- 대조 지표: DB CPU와 lock, 앱 GC, pooler maxwait 및 복구 작업 최대 대기 시간

`metrics.prom`은 최신 관측값이다. 실험 중 로컬 textfile collector에 연결해 [capacity dashboard](../../grafana/dashboards/atlas-capacity.json)의 사전 상한과 실제 세션을 따로 확인한다. 파일을 연결하지 않았다면 빈 그래프가 정상이며 누락을 0으로 채우지 않는다.

결과에 SQL과 요청의 원문은 저장하지 않는다. 토큰과 비밀번호뿐 아니라 JDBC 주소와 실제 구매자 정보도 제외한다.

## 장애와 복구

- 계산 시험: 검색 분리 설정을 주 경로로 바꿨을 때 이전 지문 불일치, 새 상한 60 > 45
- 재기동 시험: 2대에서 3대, 4대가 될 때 이전 앱에 연결이 남으면 새 시도까지 모두 반영
- 예산 누락: 확인된 초과 보존, 관측 필드 누락을 0으로 대체하는 처리 0건

실제 장애는 격리된 스택의 별도 실행에 둔다. 검색 DB 중단과 위치 응답 지연, 신규 앱 준비 실패와 기존 연결의 반환 지연을 각각 확인한 뒤 롤백도 별도로 검증한다. 위치 호출 실패 원인 분류는 #1333, 교체 제어는 #1337 범위다.

- 검색 DB 장애: URL 자동 변경 금지, 신규 수신 보류와 기존 노드 수신 유지
- 장애 대사: 503과 동일 키 재시도, 중복 예약 건수, 회수 세션 수, 마감 뒤 미결 건수
- 비교 원칙: 장애 조건은 정상 A/B 결과와 별도 집계
- 실행 격리: lock tag와 컨테이너 소유 라벨 확인, 공유 DB 및 외부 결제 API 사용 0건

## 실행 기록과 한계

2026-12-16 KST, 연결된 Mac에서 JDK 25.0.5.1과 Gradle 9.8.2로 검증했다. 로컬 Docker 설정 검사는 데몬에 컨테이너를 만들지 않는 `config -q`만 사용했다.

실제 측정 잠금의 guard가 다른 작업의 Testcontainers를 발견해 종료 코드 6을 반환했다. PostgreSQL 통합 테스트와 앱 및 Compose 스택은 실행하지 않았다. 장애와 부하 실험도 하지 않았다.

| 실행 | 결과 |
|---|---|
| 앱과 위치 런타임 `bootJar` | 종료 0, 생성 JAR 2개 |
| 앱 `checkstyleMain`, `checkstylePreflight` | 종료 0 |
| 앱 및 카탈로그 지정 JUnit | 39건 통과, 실패·건너뜀 0건 |
| `poolBudgetPreflight` Gradle 진입점과 직접 Java CLI | 정답표 4종 일치 |
| `--snapshot app`, `--snapshot location` | 역할 `primary`와 `location`, 상한 각각 10 |
| `--mode enforce` 실효 지문 대조 | 일치 종료 0, 지문 미제공 종료 3 |
| `javac --release 25 -Xlint:all,-processing -Werror` | 후보 JAR 클래스패스에서 측정 프로브 2개 컴파일 |
| `docker --context colima compose config -q` | 종료 0, 스택 기동 0건 |
| `python3 -B load-tests/pool-budget/judge_test.py` | 5건 통과, 마감 0.001 ms 초과 제외 포함 |
| 구문 및 Git 검사 | 셸, JS, Python, JSON, Compose YAML, `git diff --check` 통과 |

운영 JAR에 preflight 클래스가 들어 있지 않은 것도 확인했다. 실DB 검증은 하지 않았으므로 Flyway 실행, PgBouncer 설정과 예약 대사 트리거의 실제 호환은 아직 확인 전이다. 새 운영 Flyway 파일은 없다.

<details>
<summary>실행 명령과 검증 범위</summary>

```sh
./gradlew --offline --no-daemon --max-workers=2 \
  :Atlas-application:bootJar :Atlas-inventory-location:bootJar \
  :Atlas-application:checkstyleMain :Atlas-application:checkstylePreflight \
  :Atlas-application:test --tests '*ConnectionPoolBudgetHealthIndicatorTest' --tests '*PoolBudgetTopologyTest' \
  --tests '*PlatformConfigurationTest' --tests '*ConfigEnvVarReachabilityTest' --tests '*ModuleBoundaryTest' \
  :Atlas-catalog:test --tests '*ProductSearchReadPoolConfigurationTest'
./gradlew --offline --no-daemon --max-workers=2 -q :Atlas-application:poolBudgetPreflight \
  --args="--plan load-tests/pool-budget/cases/same.json --mode warn"
```

나머지 세 정답표와 snapshot, enforce는 빌드한 클래스와 앱 JAR의 클래스패스로 `ConnectionPoolPreflight`를 직접 호출했다. Compose 검사는 테스트용 값만 환경에 넣고 다음 명령으로 실행했다.

```sh
docker --context colima compose --env-file /dev/null --project-name atlas1336-config-check \
  --file load-tests/pool-budget/compose.yaml config -q
```

</details>

관측 간격이 1초여서 그보다 짧은 연결 스파이크는 누락 가능성이 있다. 단일 Mac/VM의 자원 제약과 Hikari 및 pooler 버전에 따른 지표 차이는 실험 후 확인한다. 지연 트리거의 비용도 미측정이다. 대시보드 캡처도 실제 실험 뒤 수집한다.

A/B에는 동일한 프로브를 적용한다. 표본 누락, 노드 시계 차이, 이미지나 자원량의 변경, 토큰 만료 또는 준비 실패가 있는 실행은 승인 근거에서 제외한다. 측정 전에 운영 용량이나 자동 차단 효과를 주장하지 않는다.

### 후속 실DB와 부하 명령

잠금 소유 상태에서 guard 종료 0을 확인한 뒤 진행한다. 통합 테스트와 부하 실험은 이번에 실행하지 않았다.

`ATLAS_LOCAL`은 공용 산출물 규칙을 따른다. Colima의 마운트 범위인 홈 안에서 절대 경로를 쓰고 기존 실행 폴더나 심볼릭 링크는 거부한다.

```sh
./gradlew :Atlas-application:test --tests '*PoolBudgetTopologyTest' --tests '*PoolBudgetTopologyIntegrationTest'
./gradlew :Atlas-catalog:test --tests '*ProductSearchReadPoolConfigurationTest'
python3 -B load-tests/pool-budget/judge_test.py
export ATLAS_MEASURE_LOCK="$(git rev-parse --path-format=absolute --git-common-dir)/../.omp/scripts/measure-lock.sh"
test -x "$ATLAS_MEASURE_LOCK" || exit 1
source load-tests/lib/atlas-local.sh
export OUT="$ATLAS_LOCAL/out/issue-1336/$(date -u +%Y%m%dT%H%M%SZ)"
env -u DOCKER_HOST DOCKER_CONTEXT=colima bash load-tests/pool-budget/run.sh \
  --base 5d9d63ac27686c341274003c651ff2b2214ff9a0 \
  --topologies same,split,pooled --seed 1336 --rate 40 --seconds 180 --pairs 3 --out "$OUT"
python3 -B load-tests/pool-budget/judge.py --input "$OUT" --expected load-tests/pool-budget/cases/expected.json
```
