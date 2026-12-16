# EXP-221 교체 단계별 전용 풀과 서버 연결 예산

- 상태: 설계·검증 도구 작성, **실행하지 않음** (신규 측정 0회)
- 관련: [#1336](https://github.com/Neo1228/ATLAS/issues/1336), [구현 계획](../plans/issue-1336-rollout-db-budget.md), [FR-037](../01-requirements/requirements-index.md), [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md), [트래픽 인벤토리](traffic-scenario-inventory.md)

## 문제와 기준선

각 앱은 자기 몫을 지켜도, 교체 중 이전 서버의 연결이 남아 있는 사이 새 서버까지 기동하면 주문과 복구 작업이 같은 DB 연결을 두고 기다릴 수 있다. 기준 SHA `5d9d63ac27686c341274003c651ff2b2214ff9a0`의 health는 주 풀 10만 확인한다. 같은 DB에 상태 조회 5, 검색 5가 별도 풀로 연결되는 설정은 한 앱의 최대 20, 2→3→2 동시 생존 단계의 최대 40→60→40으로 계산된다. 이 값은 설정의 상한이지 실제 연결 수·처리량이 아니다. [EXP-217](EXP-217-failure-propagation-verification.md)은 장애 범위를 다뤘으나 이 조건을 측정하지 않았다. [EXP-038](EXP-038-scale-out-limits-and-infra.md)의 풀러 관측치는 현재 토폴로지의 사전 측정값으로 쓰지 않는다.

## 변경과 계산 기대값

- 실제 설정에서 활성 역할 및 상한만 추출하고 배포자가 확정한 물리 대상과 생존 수를 별도 입력으로 받는다. 전용 풀과 같은 풀의 별칭을 구분한다. pooler 후면 상한은 앱 수가 아니라 각 독립 pooler에 한 번만 반영한다.
- 기존 readiness·노드 주 풀 몫·운영 DB·스키마·기본 풀 설정은 유지한다. 계산만 하는 별도 CLI에서 `WITHIN`, `OVER`, `UNKNOWN`을 반환한다. 주소 변경은 역할 지문이 탐지하지 않으므로 최신 배치 매핑이 필요하다.
- 전부 합산하는 대안은 분리 DB를 잘못 막고, 실제 대기만 보는 대안은 새 수신 전 검증을 할 수 없다. 절대적 포화를 뜻하지 않는 사전 판정과 실제 대기·완료 데이터를 나란히 남긴다.

| 계산 셀 | 상한·순허용량 (추정 입력) | 기대 판정 |
|---|---|---|
| 동일 서버 | app 40→60→40 / 59 | 겹침만 OVER |
| 분리 서버 | app 30→45→30 / 45, read 10→15→10 / 15 | WITHIN |
| 독립 pooler와 같은 DB의 직접 작업 | client 40→60→40 / 64, app backend 24+8 / 32 | WITHIN |
| read 예산 누락 | app 45 / 44, read 15 / 미확정 | UNKNOWN, app 초과 보존 |

## 측정 조건과 증명 수집

- 전부 **추정/검증 전**: JDK 25, 격리 PostgreSQL 18.6, 같은 fixture·host에서 A(기준)와 B(후보)를 동일 관측 프로브로 빌드한다. 세 토폴로지마다 최소 AB/BA/AB 3쌍, 모두 18회. 앱당 2 vCPU/1GiB, 주 DB 2 vCPU/2GiB, 카탈로그 1,000상품·2,000 SKU·합성 구매자 1,440명이다. 분리 DB는 동일 fixture의 독립 복사본이며 복제 지연은 주장하지 않는다.
- 60초 예열, seed 1336, 48→80 VU, 본창 40 starts/s 180초(논리 7,200회). 10회마다 카탈로그 검색 4, 예약 상태 3, checkout 2, 직접 위치 예약 제출 1. 새 앱은 +60초 기동, 실제 지문과 풀 상한 확인 후 수신, +120초 이전 앱 제외, 실제 마지막 연결 반환까지 겹침 비용으로 반영한다. +180초 이후 신규 제출 없이 +300초를 cutoff로 대사한다. 정상 A/B는 실제 순허용량의 60/45+15/pooler client64·backend24와 별도 위치 10을 비교한다. 위 OVER 셀은 실제 DB 한도를 낮추지 않고 판정만 비교한다.
- 분모는 1,440개 계획 checkout, 미시작·유실·타임아웃·503·202·직접 예약은 분자가 아니다. 동일 키 재시도는 별도 처리한다. 격리된 DB의 지연 검증 트리거가 checkout·주문·예약 workflow가 모두 RESERVED인 첫 원장을 남기며 `pg_xact_commit_timestamp(xmin)`으로 마감 전 고유 커밋을 집계한다. 후속 만료를 성과로 합치지 않고 별도 센다. 중복·연결 불일치 0건, 정상 쌍별 B−A ≥ −1%p 목표. 완성 지연, DB CPU·잠금·풀별 점유/대기/timeout·GC·pooler maxwait·복구 age를 함께 확인한다.
- `manifest.json`, `case-*.json`, `report-*.json`, 각 run의 `observations.jsonl`, `*-connections.jsonl`, `ledger.json`, `events.json`, `resources.json`을 보존한다. `metrics.prom`은 최신 관측 스냅숏이다. 실험 중에는 별도의 로컬 textfile collector가 이를 읽게 한 뒤 [capacity dashboard](../../grafana/dashboards/atlas-capacity.json)를 사용한다. 파일을 가져오지 않은 Grafana에서 데이터가 없는 건 정상이며 0으로 채우지 않는다. raw SQL·요청 전문·토큰·비밀번호·JDBC 주소·실 구매자 데이터는 결과에 저장하지 않는다.

## 장애·복구·후속 검증

- 빌드·단위·실DB 통합·실험 하네스·서비스·부하·장애 주입·대시보드 캡처는 모두 **실행하지 않음**. 재개 순서는 아래 정답표, JUnit, 실험 격리, 정상 AB/BA, 장애 확인이다. 실행 결과 전에 채택 ADR·운영 용량 주장·자동 차단은 하지 않는다.
- 음성 계약 시험: 검색 분리에서 주 경로로 전환 시 기존 지문은 불일치, 한도를 반영한 새 계획은 60 > 45로 초과. 2→3→4 재기동에서 종료 전 더한 노드까지 예산에 포함한다. 누락 순허용량에서 확인된 초과는 잃지 않는다. 종료나 필드 소실은 실제 값 0이 아니다.
- 정답과 별도 실험: 같은 격리 스택의 검색 DB 중단, 새 인스턴스 준비 실패, 위치 응답 지연, 이전 노드 반납 지연, 롤백을 각각 주입한다. 검색 복구 전 URL을 자동 변경하지 않는다. 기존 노드 수신 유지, 503·동일 키 재시도, 중복 예약 없음, 회수된 세션 수, 정리창 이후 미결을 확인한다. 장애 비용은 정상 비교에 섞지 않는다. 위치 호출 장애 원인 분류는 #1333·교체 제어는 #1337 범위로 남는다.
- 위험: 단일 Mac/VM과 로컬 이미지·CPU 제한, ~1초 sampler의 짧은 스파이크 누락, Hikari·pooler 및 Docker 이미지 버전별 지표 이름/프로토콜, 지연 트리거의 추가 부하. 동일 프로브를 A/B에 적용하고 빈 표본·시간 차이·이미지/자원 변화·토큰 만료·준비 실패는 결과 승인에 쓰지 않는다. lock tag/소유 라벨을 검사하지 못하면 새 실행을 진행하지 않는다. shared DB나 외부 결제 API를 모델에 넣지 않는다.

```sh
./gradlew :Atlas-application:test --tests '*PoolBudgetTopologyTest' --tests '*PoolBudgetTopologyIntegrationTest'
./gradlew :Atlas-catalog:test --tests '*ProductSearchReadPoolConfigurationTest'
python3 -B load-tests/pool-budget/judge_test.py
export ATLAS_MEASURE_LOCK="$(git rev-parse --path-format=absolute --git-common-dir)/../.omp/scripts/measure-lock.sh"
test -x "$ATLAS_MEASURE_LOCK" || exit 1
export OUT="$PWD/.local/out/issue-1336/$(date -u +%Y%m%dT%H%M%SZ)"
bash load-tests/pool-budget/run.sh --base 5d9d63ac27686c341274003c651ff2b2214ff9a0 \
  --topologies same,split,pooled --seed 1336 --rate 40 --seconds 180 --pairs 3 --out "$OUT"
python3 -B load-tests/pool-budget/judge.py --input "$OUT" --expected load-tests/pool-budget/cases/expected.json
```
