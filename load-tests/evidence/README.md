# PR 관측 근거 도구

PR과 이슈 본문에 장애 구간과 수정 효과를 실제 도구 화면(Grafana 패널, pev2 실행 계획, 터미널 녹화)으로 싣기 위한 재사용 하네스. 이미지는 `main`에 두지 않고 고아 브랜치 `evidence`의 `pr-<N>/`에 올린 뒤 raw URL로 링크한다.

| 파일 | 역할 |
| --- | --- |
| `stack.sh` | 지정 commit의 앱 jar 이미지와 관측 스택 기동, k6·psql 실행, 정리 |
| `compose.evidence.yaml` | `compose.yaml` 위 overlay: 앱 이미지, 겹치지 않는 포트, 기본 꺼진 지표 켜기, `atlasexp` 라벨, 선택 도구(profile) |
| `annotate.sh` | Grafana 영역 주석(태그 `fault`)으로 장애 주입 구간 표시 |
| `render-panel.sh` | grafana-image-renderer로 패널 하나를 고정 크기 PNG로 캡처 |
| `explain-visual.sh` | `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`을 로컬 독립 HTML(pev2) + headless Chrome으로 PNG 변환 |
| `capture-url.sh` | 스택의 로컬 도구 화면(Jaeger trace, WireMock 요청 기록, Mailpit 등)을 headless Chrome으로 캡처 |
| `publish.sh` | `evidence` 브랜치에 이미지 커밋·push, 마크다운 이미지 줄 출력 |
| `append-pr-section.sh` | 기존(닫힌 PR 포함) PR 본문 끝에 절 하나만 안전하게 덧붙임 |
| [`grafana/dashboards/atlas-incident.json`](../../grafana/dashboards/atlas-incident.json) | 패널마다 질문 하나인 사고 대시보드(uid `atlas-incident-local`) |

## 1. 스택 기동

필요 도구: Docker(Compose v2.24 이상, `!override` 사용), JDK 25(`JAVA_HOME`), git, curl, python3, Chrome(EXPLAIN 이미지), gh·node(본문 덧붙이기).

```sh
export JAVA_HOME=<JDK 25 경로>
load-tests/evidence/stack.sh up before 1a2b3c4d   # 수정 전 commit
load-tests/evidence/stack.sh down before
```

- `up <tag> <commit>`: `<commit>`을 임시 worktree에서 `bootJar`로 빌드해 `atlas-application:ev-<sha12>` 이미지를 만들고(있으면 재사용), compose 프로젝트 `atlas-ev-<tag>`로 `observability` profile을 띄운 뒤 actuator와 Grafana 준비까지 기다린다. 대시보드·provisioning·compose 파일은 이 checkout의 것이고 앱 이미지만 `<commit>`의 것이다. 오래된 commit의 앱이 지금 `compose.yaml`에 없는 환경 변수를 요구하면 `ENV_FILE`이나 `EV_COMPOSE_FILES`로 넣는다.
- 기본 포트(모두 127.0.0.1): API 28180, actuator 28181, Grafana 23000, Prometheus 29090, PostgreSQL 25432, Jaeger 26686, Toxiproxy API 28474, WireMock 28091. 두 스택을 동시에 띄울 때는 아래 표처럼 스택마다 1000 단위 기준값(base, 예: 31000)을 정해 끝 세 자리(suffix)를 더한 값을 모든 변수에 준다. suffix가 서로 겹치지 않아야 하므로 WireMock은 Prometheus(090)와 겹치지 않게 091이다. 모든 하위 명령에 같은 환경을 준다.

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

- Prometheus는 `prometheus.evidence.yml`을 쓴다. 앱 job만 수집 주기 15초, timeout 14초다. 장애 중에는 DB 기반 gauge가 고갈된 pool을 기다려 `/actuator/prometheus`가 수 초 걸리므로 기본 5초로는 수집이 실패해 그래프가 끊긴다(#721 측정). 나머지 job은 `observability/prometheus.yml`과 같다.
- 캐시(`ATLAS_EVIDENCE_CACHE`, 기본 `~/.cache/atlas-evidence`, 저장소 밖): `agents/`(OTel agent), `out/<tag>/`(앱 컨테이너의 `/ev-out`, JFR 기록 등), pev2 자산.
- overlay가 켜는 것: `server.tomcat.mbeanregistry.enabled`(Tomcat 스레드 지표), `atlas.observability.database-signals.enabled`(락 대기·큐 테이블 지표, 5초 주기). 운영 설정 파일은 바꾸지 않는다.
- Colima는 홈 디렉터리만 VM에 공유한다. `/tmp` 아래 worktree에서 `up`하면 bind mount가 실패하므로 홈 아래 checkout에서 실행한다(스크립트가 먼저 거부한다).
- 컨테이너에는 `atlasexp=<tag>` 라벨이 붙는다. 시간에 민감한 측정은 호스트 잠금을 잡고 돌리고, 끝나면 `down`으로 볼륨까지 지운다.

선택 도구는 `EV_PROFILES`로 켠다(공백 구분).

| profile | 추가되는 것 | 비고 |
| --- | --- | --- |
| `trace` | Jaeger 2.23.0 UI, 앱에 OpenTelemetry Java agent | 아래 "trace profile" 참고 |
| `fault` | Toxiproxy 2.12.0과 `load-tests/toxiproxy/*.json`의 proxy | `up`이 Toxiproxy가 응답하자마자, 앱 health를 기다리기 전에 `configure-proxies.sh`로 proxy를 만든다(SMTP를 proxy로 돌리면 proxy가 없는 동안 mail health가 DOWN이다). 앱을 proxy로 돌리는 배선(예: `ATLAS_SMTP_HOST=toxiproxy ATLAS_SMTP_PORT=11026`)은 시나리오가 정한다 |
| `stub` | WireMock GUI(`holomekc/wiremock-gui:3.13.217`) | 요청 기록 화면 `/__admin/webapp`. `PAYPAL_BASE_URL=http://wiremock:8080`으로 앱을 돌리고 stub·fault는 admin API로 건다 |

trace profile:

- agent: `opentelemetry-javaagent.jar` v2.34.0, SHA-256 `da44154cea128257779c8a782b9651fd7c0c6aa177cd3810f9a867ac8509555d`. `up`이 GitHub release에서 `agents/`로 한 번 내려받고 해시가 다르면 거부한다.
- 붙이는 방법: overlay의 `JAVA_TOOL_OPTIONS`로만 붙인다. 앱의 운영 설정과 의존성은 그대로이므로 수정 전 commit에도 같은 방식으로 붙는다.
- 켜는 계측: `-Dotel.instrumentation.jdbc-datasource.enabled=true`(요청 안의 `DataSource#getConnection`, 즉 Hikari 대기 span), `-Dotel.instrumentation.methods.include=$EV_OTEL_METHODS`(기본 `JavaMailSenderImpl[send]`, `ChatCompletionServiceImpl[complete]`, `ShoppingToolExecutor[execute]`; 그 commit에 없는 클래스는 무시된다). trace만 내보내고 지표·로그 exporter는 끈다(대시보드는 Micrometer 그대로).
- 2026-11-29 스모크(Spring Boot 4.1.2, Tomcat 11, a9fb4183): `GET /api/products` 한 요청의 trace에 server span(`tomcat-10.0` 계측)과 JDBC `SELECT` client span이 나타났다. `HikariDataSource.getConnection` span은 worker(`PaymentRecoveryWorker.poll` 등)와 `/actuator/prometheus` trace에만 있었고 이 요청 trace에는 없었다(원인은 확정하지 못함). 요청 안의 연결 대기를 보여야 하는 시나리오는 먼저 확인한다.

JFR 같은 JVM 옵션은 `EV_JAVA_OPTS_EXTRA='-XX:StartFlightRecording=filename=/ev-out/app.jfr,settings=profile'`로 더하고, 결과는 `out/<tag>/`에서 `jfr view`나 JDK Mission Control로 연다.

시나리오 전용 배선은 overlay 파일로 만들고 `EV_COMPOSE_FILES=a.yaml:b.yaml`로 마지막에 얹는다. 기타 compose 명령은 `stack.sh compose <tag> <args...>`로 같은 프로젝트에 보낸다.

## 2. 시나리오 실행과 장애 구간 표시

```sh
export K6_TEST_ACCOUNT_PASSWORD=<로컬 전용 임의 값>
load-tests/evidence/stack.sh k6 before catalog-listing.js --vus 4 --duration 5m -e RUN_ID=before01 &
FS=$(date +%s); <장애 주입>; FE=$(date +%s)
load-tests/evidence/annotate.sh before "$FS" "$FE" "SMTP 응답 지연 30 s (toxiproxy latency)"
```

- `stack.sh k6 <tag> <script.js> [k6 run 인자]`: 스택 네트워크 안의 k6 컨테이너로 `load-tests/<script.js>`를 실행한다(메일 인증이 mailpit에 닿는다).
- `annotate.sh <tag> <start> <end> <text>`: 시각은 epoch 초, epoch ms, `now`, `now-<n>[smhd]`, ISO-8601. 태그 `fault`와 `<tag>`가 붙은 조직 주석을 만들고 id를 출력한다. 대시보드는 `fault` 태그 주석을 음영 영역으로 그린다.

## 3. 패널 캡처

```sh
load-tests/evidence/render-panel.sh atlas-incident-local 3 "$T0" "$T1" out/hikari-before.png
load-tests/evidence/render-panel.sh atlas-incident-local 8 "$T0" "$T1" out/paypal.png 'var-paypal_host=toxiproxy.*'
```

- `render-panel.sh <dashboard-uid> <panelId> <from> <to> <out.png> [vars]`: `/render/d-solo`로 패널 하나를 1000×450, Grafana 기본 light 테마, `Asia/Seoul`로 렌더한다. `[vars]`는 `&`로 이은 질의 인자이고 값은 스크립트가 URL 인코딩한다. `RENDER_WIDTH`, `RENDER_HEIGHT`, `RENDER_THEME`, `RENDER_TZ`로 바꾼다. PNG가 아니면 실패한다.
- 같은 비교의 수정 전·후는 같은 크기와 같은 길이의 시간 범위로 렌더한다.

| panelId | 질문 | 지표 |
| --- | --- | --- |
| 1 | 어느 route가 5xx를 얼마나 내는가 | `http_server_requests` status 5xx rate |
| 2 | route별 p95 지연 | `http_server_requests` histogram |
| 3 | DB 연결 풀이 고갈됐는가 | Hikari active, pending, max, timeout/분 |
| 4 | 요청 스레드가 모두 찼는가 | `tomcat_threads_busy/current/config_max` |
| 5 | 메일 outbox가 밀리는가 | `atlas_account_notification_pending`, `..._oldest_pending_age_seconds` |
| 6 | 메일 발송 결과 | `atlas_account_notification_outcomes_total` |
| 7 | 결제 복구 job이 쌓이거나 멈췄는가 | `atlas_payment_recovery_jobs{status}`, 가장 오래된 due 나이 |
| 8 | PayPal 호출이 실패하거나 차단되는가 | `http_client_requests{client_name=~$paypal_host}`, bulkhead 거절 |
| 9 | 락 대기 세션과 가장 긴 대기 | `atlas_db_lock_wait_sessions`, `..._oldest_seconds` |
| 10 | 큐 claim 시간 | `atlas_queue_claim_duration` 평균과 max(histogram 없음) |
| 11 | 측정 호스트가 과부하였는가 | `node_load1`과 코어 수 |

대시보드 변수: `uri`(route 정규식, 기본 `.*`), `paypal_host`(PayPal 호스트 정규식, 기본 `.*paypal.*`; stub이나 proxy를 쓰면 바꾼다). 지표가 없는 구성(PayPal 비활성 등)에서는 해당 패널이 빈다. 선의 끊김은 Prometheus가 그 구간에 표본을 받지 못했다는 뜻이다(선을 잇지 않는다).

## 4. 실행 계획 이미지

```sh
{ echo 'EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)'; cat q.sql; echo ';'; } \
  | load-tests/evidence/stack.sh psql before > plan.json
load-tests/evidence/explain-visual.sh plan.json out/plan-before.png q.sql "수정 전: 판매자 원장 합계"
```

- `explain-visual.sh <plan.json> <out.png> [query.sql|-] [title]`: 고정 버전 npm 패키지(pev2 1.25.0, Vue 3.5.46, Bootstrap 5.3.9)를 캐시에 한 번 내려받아 integrity를 확인하고, 자산과 계획을 한 파일에 넣은 독립 HTML(CSP로 네트워크·파일 읽기 차단)을 headless Chrome으로 찍는다. 계획은 외부 사이트에 올리지 않는다. 찍을 때는 pev2가 노드 상자를 제자리로 옮기는 CSS 애니메이션(0.2초)을 끈다. 켜 두면 애니메이션 도중에 찍혀 노드가 겹쳐 보이는 경우가 있었다(#776). `EXPLAIN_HTML`로 남긴 파일을 열면 애니메이션은 그대로 동작한다. `EXPLAIN_WIDTH`(1600), `EXPLAIN_HEIGHT`(1000), `CHROME`, `EXPLAIN_HTML`(독립 HTML도 남길 경로).

## 5. 다른 도구 화면

직접 그린 SVG·HTML 대신 실제 도구를 캡처한다. 이메일, 토큰, 계정 id, 홈 경로는 게시 전에 가린다.

- `capture-url.sh <url> <out.png> [width] [height]`: 루프백 URL(`http://127.0.0.1:<port>/...`, `localhost`, `file://`)만 받아 새 브라우저 프로필로 찍는다(기본 1600×1000). 예: Jaeger trace `http://127.0.0.1:26686/trace/<traceId>`, WireMock `http://127.0.0.1:28091/__admin/webapp`. 로그인이 필요한 외부 화면(PayPal Sandbox)은 사용자의 Chrome으로 찍는다.

호스트 도구(2026-11-29 `brew`로 설치해 확인한 버전):

| 도구 | 버전 | 쓰임 |
| --- | --- | --- |
| `vhs` (+ `ttyd`) | 0.12.1 (ttyd 1.7.7) | `.tape` 스크립트로 터미널 세션을 GIF로 녹화 |
| `mitmproxy` cask (`mitmweb`) | 12.3.1 | reverse 모드로 외부 호출(PayPal, LLM) 앞에 두고 flow 목록 캡처. Authorization, 토큰, payer email은 가린다 |
| `pg_activity` | 3.6.2 | 차단·대기 세션 화면(`vhs`로 녹화). `libpq`의 `psql` 필요 |
| `libpq` (keg-only) | 19.0 | `PATH="$(brew --prefix libpq)/bin:$PATH"`. 예: `pg_activity -h 127.0.0.1 -p 25432 -U atlas -d atlas` |

이미 있는 도구: JDK 25의 JFR과 `jfr`, Toxiproxy, Mailpit, Grafana(알림·state timeline), k6 web dashboard(`K6_WEB_DASHBOARD_EXPORT`로 HTML 저장 후 `capture-url.sh file://...`), Chrome. 선택: `brew install --cask jdk-mission-control`.

## 6. 게시

```sh
load-tests/evidence/publish.sh 721 out/hikari-before.png out/hikari-after.png
```

- `publish.sh <pr> <files...>`: 이미지(png, gif, jpg, webp, svg, 10 MiB 이하)를 임시 worktree에서 `evidence` 브랜치의 `pr-<pr>/`에 커밋하고 push한 뒤 `![이름](https://raw.githubusercontent.com/<owner>/<repo>/evidence/pr-<pr>/<이름>)` 줄을 출력한다. 파일 이름은 소문자와 `[a-z0-9._-]`로 바뀐다. 다른 게시자와 push가 겹치면 rebase 후 최대 5회 다시 시도한다. 브랜치가 없으면 README만 있는 고아 커밋으로 만든다. `EVIDENCE_REMOTE`(origin), `EVIDENCE_BRANCH`(evidence).
- 게시 전에 이미지를 직접 열어 본다. 도구 화면이 아니라 만든 그림처럼 보이면 도구 캡처로 다시 만든다.

## 7. 기존 PR 본문에 덧붙이기

```sh
DRY_RUN=1 load-tests/evidence/append-pr-section.sh 721 section.md   # 검사만
load-tests/evidence/append-pr-section.sh 721 section.md
```

`append-pr-section.sh <pr> <section.md>` 절차:

1. 현재 본문을 바이트 그대로 받는다.
2. 새 본문 = 기존 본문 + 빈 줄 + 절. 기존 본문이 새 본문의 접두사가 아니거나 절의 첫 제목이 이미 본문에 있으면 거부한다.
3. `diff`로 덧붙인 줄만 있는지 확인한다.
4. `.github/workflows/docs-lint.yml`의 본문 검사를 CI와 같이 추출해 기존·새 본문에 돌린다. 기존 본문이 통과했으면 새 본문도 통과해야 하고, 기존 본문이 이미 실패했으면 새 실패 메시지가 없어야 하며 기존 실패는 그대로 보고한다.
5. `gh pr edit --body-file`, 다시 받아 새 본문과 바이트 단위로 같은지 확인한다.

## 알려진 한계

- 2026-11-29 스모크에서 PostgreSQL 컨테이너를 60초 멈추자 그 구간에 앱 스크레이프가 시간 초과(`up=0`)로 빠졌다. DB를 멈추는 장애에서는 gauge 패널 선이 끊기므로 그 구간 값은 캡처로 주장하지 않는다. `rate`·`histogram_quantile` 패널(1, 2, 6, 8, 10)은 1분 창이라 스크레이프가 빠진 뒤에도 장애 전 표본으로 선이 잠시 이어진다.
- 단일 호스트, 합성 부하. 캡처는 시나리오 설명용이며 용량 주장의 근거가 아니다. 수치는 EXP 마크다운 표가 정본이다.
