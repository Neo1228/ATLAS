# PR 관측 근거 도구

PR·이슈 본문에 장애 구간과 수정 효과를 실제 도구 화면(Grafana 패널, pev2 실행 계획, 터미널 녹화)으로 싣는 재사용 하네스. 이미지는 `main` 대신 고아 브랜치 `evidence`의 `pr-<N>/`에 업로드, raw URL 링크

| 파일 | 역할 |
| --- | --- |
| `stack.sh` | 지정 commit 앱 jar 이미지와 관측 스택 기동, k6와 psql 실행, 정리 |
| `compose.evidence.yaml` | `compose.yaml` overlay: 앱 이미지, 포트 분리, 기본 꺼진 지표, `atlasexp` 라벨, profile |
| `annotate.sh` | Grafana 영역 주석(태그 `fault`)으로 장애 주입 구간 표시 |
| `render-panel.sh` | grafana-image-renderer의 `/render/d-solo`로 패널 1개 고정 크기 PNG 캡처 (Grafana 공식 경로) |
| `explain-visual.sh` | `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`의 로컬 독립 HTML(pev2) → PNG 변환 |
| `capture-url.sh` | 로컬 도구 화면(Jaeger trace, WireMock, Mailpit) headless Chrome 캡처 |
| `postgres-start-counter.py` | Docker container start event에서 `postgres:18.6` 시작 수를 node_exporter textfile로 기록 |
| `publish.sh` | `evidence` 브랜치 이미지 커밋·push, 마크다운 이미지 줄 출력 |
| `append-pr-section.sh` | 기존(닫힌 PR 포함) PR 본문 끝 절 1개 안전 부착 |
| [`grafana/dashboards/atlas-incident.json`](../../grafana/dashboards/atlas-incident.json) | 패널당 질문 1개인 사고 대시보드(uid `atlas-incident-local`) |

## 1. 스택 기동

- **Docker**: Compose v2.24 이상, `!override` 사용
- **JDK 25**: `JAVA_HOME` 설정
- **git, curl, python3**: 스크립트 실행
- **Chrome**: EXPLAIN 이미지 캡처
- **gh, node**: PR 본문 덧붙이기

```sh
export JAVA_HOME=<JDK 25 경로>
load-tests/evidence/stack.sh up before 1a2b3c4d   # 수정 전 commit
load-tests/evidence/stack.sh down before
```

- **`up <tag> <commit>`**
  - `<commit>` 임시 worktree `bootJar` 빌드 → `atlas-application:ev-<sha12>` 이미지(있으면 재사용)
  - compose 프로젝트 `atlas-ev-<tag>`의 `observability` profile 기동
  - actuator·Grafana 준비 대기
  - 대시보드, provisioning, compose 파일은 이 checkout, 앱 이미지만 `<commit>` 구성
  - 구버전 commit의 미정의 환경 변수 요구 시 `ENV_FILE` 또는 `EV_COMPOSE_FILES` 사용
- **기본 포트**: 모두 127.0.0.1
  - API 28180, actuator 28181, Grafana 23000, Prometheus 29090
  - PostgreSQL 25432, Jaeger 26686, Toxiproxy API 28474, WireMock 28091
  - 동시 두 스택: 스택별 1000 단위 base(예: 31000) + 끝 세 자리 suffix
  - suffix 중복 금지 — WireMock 091, Prometheus 090
  - 모든 하위 명령에 같은 환경 변수 적용

  | 변수 | 기본값 | suffix | base 31000일 때 |
  |---|---|---|---|
  | `EV_GRAFANA_PORT` | 23000 | 000 | 31000 |
  | `EV_PROM_PORT` | 29090 | 090 | 31090 |
  | `EV_WIREMOCK_PORT` | 28091 | 091 | 31091 |
  | `EV_APP_PORT` | 28180 | 180 | 31180 |
  | `EV_MGMT_PORT` | 28181 | 181 | 31181 |
  | `EV_PG_PORT` | 25432 | 432 | 31432 |
  | `EV_TOXI_PORT` | 28474 | 474 | 31474 |
  | `EV_JAEGER_PORT` | 26686 | 686 | 31686 |

- **Prometheus**: `prometheus.evidence.yml` 사용
  - 앱 job만 수집 주기 15초, timeout 14초
  - 장애 중 DB gauge의 pool 대기로 `/actuator/prometheus` 수 초 소요
  - 기본 5초 수집은 실패, 그래프 끊김(#721 측정)
  - 나머지 job은 `observability/prometheus.yml`과 동일
- **캐시**: `ATLAS_EVIDENCE_CACHE`(기본 `$ATLAS_LOCAL/cache/evidence`, git 제외)
  - `agents/`: OTel agent
  - `out/<tag>/`: 앱 컨테이너 `/ev-out`, JFR 기록 등
  - pev2 자산
- **overlay 활성 항목**
  - `server.tomcat.mbeanregistry.enabled`: Tomcat 스레드 지표
  - `atlas.observability.database-signals.enabled`: 락 대기, 큐 테이블 지표, 5초 주기
  - 운영 설정 파일 미변경
- **Colima**: 홈 디렉터리만 VM 공유
  - `$TMPDIR` 아래 worktree의 `up`은 bind mount 실패
  - 홈 아래 checkout에서 실행, 스크립트가 먼저 거부
- **컨테이너 라벨**: `atlasexp=<tag>`
  - 시간 민감 측정은 호스트 잠금 후 실행
  - 종료 시 `down`으로 볼륨까지 삭제

선택 도구: `EV_PROFILES`(공백 구분)

| profile | 추가되는 것 | 비고 |
| --- | --- | --- |
| `trace` | Jaeger 2.23.0 UI, 앱에 OpenTelemetry Java agent | 아래 "trace profile" 참고 |
| `fault` | Toxiproxy 2.12.0과 `load-tests/toxiproxy/*.json` proxy | `up` 즉시 `configure-proxies.sh`로 proxy 생성, SMTP proxy 부재 시 mail health DOWN |
| `stub` | WireMock GUI(`holomekc/wiremock-gui:3.13.217`) | 요청 기록 `/__admin/webapp`, `PAYPAL_BASE_URL=http://wiremock:8080` 실행, stub·fault는 admin API |

- **`fault` 배선**: `ATLAS_SMTP_HOST=toxiproxy ATLAS_SMTP_PORT=11026` 등은 시나리오가 결정

trace profile:

- **agent**: `opentelemetry-javaagent.jar` v2.34.0, SHA-256 `da44154cea128257779c8a782b9651fd7c0c6aa177cd3810f9a867ac8509555d`
  - `up` 시 GitHub release에서 `agents/`로 1회 다운로드
  - 해시 불일치 시 거부
- **부착 방식**: overlay `JAVA_TOOL_OPTIONS`만
  - 앱 운영 설정·의존성 불변 → 수정 전 commit에도 동일
- **계측 항목**
  - `-Dotel.instrumentation.jdbc-datasource.enabled=true`: 요청 내 `DataSource#getConnection`, Hikari 대기 span
  - `-Dotel.instrumentation.methods.include=$EV_OTEL_METHODS`: 기본 `JavaMailSenderImpl[send]`, `ChatCompletionServiceImpl[complete]`, `ShoppingTools[execute]`
  - commit에 없는 클래스는 무시
  - trace만 export, 지표·로그 exporter 미사용
  - 대시보드는 Micrometer 그대로
- **2026-11-29 스모크**: Spring Boot 4.1.2, Tomcat 11, a9fb4183
  - `GET /api/products` trace: server span(`tomcat-10.0` 계측) + JDBC `SELECT` client span
  - `HikariDataSource.getConnection` span: worker(`PaymentRecoveryWorker.poll` 등)·`/actuator/prometheus`만, 요청 trace엔 부재
  - 원인 미확정
  - 연결 대기 노출 시나리오는 사전 확인

- **JVM 옵션**: `EV_JAVA_OPTS_EXTRA='-XX:StartFlightRecording=filename=/ev-out/app.jfr,settings=profile'`, 결과는 `out/<tag>/`의 `jfr view`·JDK Mission Control
- **시나리오 배선**: overlay 파일 + `EV_COMPOSE_FILES=a.yaml:b.yaml` 마지막 적용
- **기타 compose**: `stack.sh compose <tag> <args...>`

## 2. 시나리오 실행과 장애 구간 표시

```sh
export K6_TEST_ACCOUNT_PASSWORD=<로컬 전용 임의 값>
load-tests/evidence/stack.sh k6 before catalog-listing.js -e RUN_ID=before01 &
FS=$(date +%s); <장애 주입>; FE=$(date +%s)
load-tests/evidence/annotate.sh before "$FS" "$FE" "SMTP 응답 지연 30 s (toxiproxy latency)"
```

- **`stack.sh k6 <tag> <script.js> [k6 run 인자]`**: 스택 네트워크 k6 컨테이너로 `load-tests/<script.js>` 실행, 메일 인증은 mailpit 도달. `catalog-listing.js`의 `per-vu-iterations` 계약과 `--vus/--duration` 덮어쓰기 비호환
- **`annotate.sh <tag> <start> <end> <text>`**
  - 시각: epoch 초, epoch ms, ISO-8601
  - 상대 시각: `now`, `now-<n>[smhd]`
  - 태그 `fault`·`<tag>` 조직 주석 생성, id 출력
  - 대시보드는 `fault` 태그 주석을 음영 영역으로 렌더

## 3. 패널 캡처

```sh
load-tests/evidence/render-panel.sh atlas-incident-local 3 "$T0" "$T1" out/hikari-before.png
load-tests/evidence/render-panel.sh atlas-incident-local 8 "$T0" "$T1" out/paypal.png 'var-paypal_host=toxiproxy.*'
```

- **`render-panel.sh <dashboard-uid> <panelId> <from> <to> <out.png> [vars]`**
  - `/render/d-solo`로 패널 1개를 1000×450, Grafana light 테마, `Asia/Seoul` 렌더
  - `[vars]`: `&` 연결 질의 인자, 값은 스크립트가 URL 인코딩
  - `RENDER_WIDTH`, `RENDER_HEIGHT`, `RENDER_THEME`, `RENDER_TZ`로 변경
  - PNG 미생성 시 실패
- **비교 조건**: 수정 전후 같은 크기와 같은 길이 시간 범위로 렌더

| panelId | 질문 | 지표 |
| --- | --- | --- |
| 1 | 어느 route가 5xx를 얼마나 내는가 | `http_server_requests` status 5xx rate |
| 2 | route별 p95 지연 | `http_server_requests` histogram |
| 3 | DB connection pool이 고갈됐는가 | Hikari active, pending, max, timeout/분 |
| 4 | 요청 스레드가 모두 찼는가 | `tomcat_threads_busy/current/config_max` |
| 5 | 메일 outbox가 밀리는가 | `atlas_account_notification_pending`, `..._oldest_pending_age_seconds` |
| 6 | 메일 발송 결과 | `atlas_account_notification_outcomes_total` |
| 7 | 결제 복구 job이 쌓이거나 멈췄는가 | `atlas_payment_recovery_jobs{status}`, 가장 오래된 due 나이 |
| 8 | PayPal 호출이 실패하거나 차단되는가 | `http_client_requests{client_name=~$paypal_host}`, bulkhead 거절 |
| 9 | 락 대기 세션과 가장 긴 대기 | `atlas_db_lock_wait_sessions`, `..._oldest_seconds` |
| 10 | 큐 claim 시간 | `atlas_queue_claim_duration` 평균·max(histogram 없음) |
| 11 | 측정 호스트가 과부하였는가 | `node_load1`과 코어 수 |

- **변수**: `uri`(route 정규식, 기본 `.*`), `paypal_host`(PayPal 정규식, 기본 `.*paypal.*`)
- stub·proxy 사용 시 `paypal_host` 교체
- 지표 없는 구성(PayPal 비활성 등)의 해당 패널은 공백
- 선 끊김 = Prometheus 표본 부재 구간, 선 미연결

## 4. 실행 계획 이미지

```sh
{ echo 'EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)'; cat q.sql; echo ';'; } \
  | load-tests/evidence/stack.sh psql before > plan.json
load-tests/evidence/explain-visual.sh plan.json out/plan-before.png q.sql "수정 전: 판매자 원장 합계"
```

- **`explain-visual.sh <plan.json> <out.png> [query.sql|-] [title]`**
  - 고정 버전 npm 패키지(pev2 1.25.0, Vue 3.5.46, Bootstrap 5.3.9) 캐시 1회 다운로드, integrity 확인
  - 자산과 계획 단일 독립 HTML(CSP로 네트워크와 파일 읽기 차단), headless Chrome 캡처
  - 계획 외부 사이트 미업로드
  - 캡처 중 pev2 노드 이동 CSS 애니메이션(0.2초) 비활성
  - 애니메이션 중 캡처 시 노드 겹침 사례(#776)
- **출력·설정**
  - `EXPLAIN_HTML` 보존 파일은 애니메이션 유지
  - `EXPLAIN_WIDTH`(1600), `EXPLAIN_HEIGHT`(1000), `CHROME`, `EXPLAIN_HTML` 경로

## 5. 다른 도구 화면

직접 그린 SVG·HTML 대신 실제 도구 화면 캡처. 이메일, 토큰, 계정 id, 홈 경로는 게시 전 마스킹

- **`capture-url.sh <url> <out.png> [width] [height]`**
  - 루프백 URL만 허용: `http://127.0.0.1:<port>/...`, `localhost`, `file://`
  - 새 브라우저 프로필, 기본 1600×1000
  - 예: Jaeger trace `http://127.0.0.1:26686/trace/<traceId>`, WireMock `http://127.0.0.1:28091/__admin/webapp`
  - 로그인 필요 외부 화면(PayPal Sandbox)은 사용자의 Chrome으로 캡처

호스트 도구(2026-11-29 `brew` 설치 확인 버전):

| 도구 | 버전 | 용도 |
| --- | --- | --- |
| `vhs` (+ `ttyd`) | 0.12.1 (ttyd 1.7.7) | `.tape` 스크립트로 터미널 세션 GIF 녹화 |
| `mitmproxy` cask (`mitmweb`) | 12.3.1 | reverse 모드 외부 호출(PayPal, LLM) flow 캡처, 인증·토큰 마스킹 |
| `pg_activity` | 3.6.2 | 차단·대기 세션 화면(`vhs` 녹화), `libpq`의 `psql` 필요 |
| `libpq` (keg-only) | 19.0 | `PATH="$(brew --prefix libpq)/bin:$PATH"`, 예: `pg_activity -h 127.0.0.1 -p 25432 -U atlas -d atlas` |

- **기존 도구**: JDK 25 JFR·`jfr`, Toxiproxy, Mailpit, Chrome
- **Grafana**: 알림, state timeline
- **k6**: web dashboard, `K6_WEB_DASHBOARD_EXPORT`로 HTML 저장 후 `capture-url.sh file://...`
- **선택**: `brew install --cask jdk-mission-control`

## 6. 게시

```sh
load-tests/evidence/publish.sh 721 out/hikari-before.png out/hikari-after.png
```

- **`publish.sh <pr> <files...>`**
  - 이미지 형식 png/gif/jpg/webp/svg, 10 MiB 이하를 임시 worktree에서 `evidence` 브랜치 `pr-<pr>/`로 커밋·push
  - `![이름](https://raw.githubusercontent.com/<owner>/<repo>/evidence/pr-<pr>/<이름>)` 줄 출력
  - 파일 이름은 대소문자 유지, `[A-Za-z0-9._-]` 밖의 문자만 `-`로 변경(기존 `[a-z0-9._-]` 소문자 변환은 폐지)
  - 소문자 변환을 폐지한 이유: raw URL은 대소문자를 구분해 로컬 이름으로 쓴 본문 URL이 404. 대소문자만 다른 두 파일은 거부
  - 게시 전 빈 캡처(Grafana "No data", 단색 화면) 거부
    - 로컬 하네스 `.omp/scripts/evidence-check.py` 존재 시 폭, 좌우 빈 구간, Raw JSON, 중복까지 검사하고 실패하면 게시 중단
    - 하네스 부재 시 Pillow로 빈 화면만 검사(Pillow 미설치 시 건너뜀)
  - push 후 출력한 URL마다 HTTP 200과 sha256 일치 확인
    - CDN 지연 대비 최대 60초 재시도(`EVIDENCE_VERIFY_SECONDS`), 실패 시 비정상 종료
    - 오프라인 또는 비공개 저장소는 `EVIDENCE_NO_VERIFY=1`, 빈 화면 검사 생략은 `EVIDENCE_NO_BLANKCHECK=1`
  - push 충돌 시 rebase 후 최대 5회 재시도
  - 브랜치 부재 시 README만 있는 고아 커밋 생성
  - `EVIDENCE_REMOTE`(origin), `EVIDENCE_BRANCH`(evidence)
- **게시 전 검수**: 이미지 직접 열람, 도구 화면이 아닌 합성 그림은 도구 캡처로 재생성

## 7. 기존 PR 본문에 덧붙이기

```sh
DRY_RUN=1 load-tests/evidence/append-pr-section.sh 721 section.md   # 검사만
load-tests/evidence/append-pr-section.sh 721 section.md
```

`append-pr-section.sh <pr> <section.md>` 절차:

1. 현재 본문을 바이트 그대로 수신
2. 새 본문 = 기존 본문 + 빈 줄 + 절
   - 기존 본문이 새 본문의 접두사가 아니면 거부
   - 절 첫 제목이 이미 본문에 있으면 거부
3. `diff`로 덧붙인 줄만 있는지 확인
4. `.github/workflows/docs-lint.yml` 본문 검사를 CI와 같이 추출, 기존·새 본문에 실행
   - 기존 통과 → 새 본문도 통과 필수
   - 기존 실패 → 신규 실패 메시지 0, 기존 실패 그대로 보고
5. `gh pr edit --body-file` 후 재수신, 새 본문과 바이트 단위 일치 확인

## 알려진 한계

- **2026-11-29 스모크**: PostgreSQL 컨테이너 60초 정지 → 앱 스크레이프 시간 초과(`up=0`)
  - DB 정지 장애의 gauge 패널 선 끊김, 해당 구간 값 캡처 미주장
  - `rate`·`histogram_quantile` 패널은 1분 window, 스크레이프 누락 후에도 장애 전 표본으로 잠시 연결
  - 대상 패널: 1/2/6/8/10
- **단일 호스트·합성 부하**: 캡처는 시나리오 설명용, 용량 주장 근거 아님
- **수치 정본**: EXP 마크다운 표

## 실험별 캡처 위치

| 실험 | 캡처 | 위치 |
|---|---|---|
| EXP-139 1회차 | Grafana 패널, k6 요약 8장 | `evidence/pr-846/` |
| EXP-139 2회차 | Grafana 패널 4장 | `evidence/pr-965/` |
| EXP-146 SLO·장애 | Prometheus 쿼리, k6와 report JSON | `load-tests/chaos/EXAMPLE-REPORT.md`, 실행 디렉터리 |
| EXP-147 outbox | `pg_stat_user_tables` 표, 메트릭 SQL | `load-tests/outbox-bloat/metrics.sql`, EXP-147 표 |
| EXP-151 hot-sku 2,000/s 5초 polling | Grafana 대시보드, 오염 실행 비교 | `evidence/pr-1008/` |
| EXP-152 hot-sku 자원, webhook, batch | Grafana drop 0, batch poll 표 | `evidence/pr-1010/` |

- 이미지 원본: `main` 미포함, 고아 브랜치 `evidence`의 `pr-<N>/` 보관
- 캡처가 없는 실험: 표·JSON 정본, 화면 캡처 미생성
