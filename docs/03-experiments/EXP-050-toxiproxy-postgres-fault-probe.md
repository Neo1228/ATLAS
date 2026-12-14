# EXP-050: PostgreSQL 연결 장애가 상품 조회에 미치는 영향

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `20 req/s`, VU `max 40`, S/P `-`

- 상태: 로컬 실험, PostgreSQL connection/commit boundary 검증 완료
- 상태(계속): PayPal capture response-loss/automatic recovery 검증 완료
- `설계상 제외`: production workload, SLA(로컬 단일 호스트 10초 부하 3회가 남는 근거)

## 검증 상태

- `측정`: catalog GET 3조건×3회(200~201 요청), commit 경계 3/3, PayPal Sandbox capture matrix n=3, GitHub Actions OAuth 3회
- `계산`: 실패율, p95, p99는 k6 summary JSON과 실행 artifact에서 직접 산출
- `가정`: 응답 유실 조건 catalog p95 143ms의 원인 분리는 프로세스 CPU / 연결 점유 후보
- `설계상 제외`: production workload와 SLA, 모든 PayPal 장애 단계, 실제 PayPal 경쟁 재현, 동시 부하와 처리율
- `운영 게이트`: 로컬 Sandbox 자격 증명, BOK ECOS FX 키; 둘 다 외부 입력이며 없으면 해당 주장 차단

## 문제와 가설

- 대상: 외부 의존성 지연·단절 시 요청의 커넥션 풀 대기 시간과 실패 방식
- 가설 1: PostgreSQL 응답 지연이 JDBC 커넥션 점유 시간을 늘려 풀 대기로 연결
- 가설 2: 연결 단절 시 요청 실패
- 초기 측정 범위: catalog GET만
- 후속 범위(2026-11-22): 실제 PayPal Sandbox capture POST 응답 유실, local fault route
- `설계상 제외`: 결제 처리량·SLA, 모든 PayPal 장애 단계(선택한 3개 toxic 조건 결과가 남는 근거)
- `설계상 제외`: ADR-0055의 Tomcat 설정 적절성 판정(스레드 덤프 1개와 catalog GET 결과가 남는 근거)

## 구성과 방법

- 호스트: macOS arm64, JDK 21.0.13.1
- 의존성: PostgreSQL 18.6 컨테이너, Toxiproxy 2.12.0 컨테이너, k6 2.4.0
- 경로: ATLAS JDBC 연결이 Toxiproxy를 거쳐 격리 PostgreSQL
- `ATLAS_PAYMENT_PROVIDER=disabled`: 결제 성능 실험 아님
- 부하: `load-tests/toxiproxy-catalog-probe.js`와 같은 설정, `/api/products?limit=1` 초당 20회, 10초, 개방형 도착률
- 클라이언트: 최대 VU 40, 타임아웃 5초
- 반복: 조건당 3회, 회당 200~201 요청
- 기준선: toxic 0건
- 지연: PostgreSQL 프록시 downstream latency 250ms, jitter 0ms, toxicity 1.0
- 단절: downstream `reset_peer`, timeout 0ms, toxicity 1.0
- 원시 k6 summary JSON: 로컬 `$TMPDIR/atlas-rdd-*.json`, 저장소 미포함
- 요약: 10초 부하, 타임아웃 5초, 3회 반복, arm64 host

## 결과

| 조건 | 반복 | 실패율 | p95 | p99 | dropped iterations |
|---|---:|---:|---:|---:|---:|
| 기준선 | 1 | 0% | 5.8ms | 7.2ms | 0 |
| 기준선 | 2 | 0% | 6.6ms | 10.4ms | 0 |
| 기준선 | 3 | 0% | 5.3ms | 7.6ms | 0 |
| 지연 | 1 | 2.49% | 992.8ms | 1001.9ms | 0 |
| 지연 | 2 | 1.49% | 990.9ms | 1002.6ms | 0 |
| 지연 | 3 | 3.48% | 996.9ms | 1003.0ms | 0 |
| reset | 1 | 100% | 507.4ms | 515.4ms | 0 |
| reset | 2 | 100% | 506.9ms | 507.2ms | 0 |
| reset | 3 | 100% | 507.0ms | 509.0ms | 0 |

- 독립 지연 주입 1회: HTTP 200
- reset 주입 1회: HTTP 500
- 위 실패율: k6 `http_req_failed`, 상태 코드별 분포 미수집
- reset toxic 제거 후 별도 확인: HTTP 200
- 잔여 toxic: 0건

## 스레드 덤프

- 수집: 250ms 지연 주입·동일 부하 진행 중 덤프 1개
- 분류: 이름 `http-nio` 시작 20개 스레드 블록
- PostgreSQL socket/query 프레임: 8개
- Hikari 커넥션 획득 프레임: 10개
- 성격: 해당 순간의 스냅샷, 전체 기간 평균·요청별 인과관계 아님
- 원본: 로컬 `$TMPDIR/atlas-...`

## 실제 PayPal Sandbox 전송 구간 확인

- 구성: 별도 Toxiproxy가 실제 `api-m.sandbox.paypal.com:443`으로 TCP 전달
- TLS: `openssl s_client` SNI·호스트명 지정, 인증서 검증 성공
- 미사용: 인증서 검증 해제, stub
- 측정: Python TLS handshake 2회씩
- toxic 없음: 26ms, 23ms
- downstream 500ms 지연: 526ms, 527ms
- toxic 제거 후: 39ms 재연결
- 확인 범위: 실제 Sandbox 전송 구간과 장애 주입 연결
- `설계상 제외`: 결제 API, 인증 흐름(TLS handshake 2회 시험만, 그 결과가 남는 근거)
- reset 확인: downstream `reset_peer` 중 TLS handshake 2회, 38ms·22ms `SSLEOFError`
- reset 제거 후: TLS 1.3 연결 31ms 성공
- 성격: 인증 없는 handshake 시험, 결제 결과·복구는 `설계상 제외`
- JDK 21 `HttpClient` 별도 POST: 실제 Sandbox `/v1/oauth2/token`
- 경로: JVM 임시 hosts로 Sandbox 도메인을 `127.0.0.1` 해석, 포트 18443 Toxiproxy가 실제 Sandbox 443 전달
- TLS 호스트명 검증: 유지
- 인증정보: 미전송, 기준선 401은 예상 인증 거부

| 조건 | 1회 | 2회 |
|---|---|---|
| 기준선 | 401, 628ms | 401, 811ms |
| downstream 500ms 지연 | 401, 1372ms | 401, 1812ms |
| downstream reset | `SSLHandshakeException`, 88ms | `SSLHandshakeException`, 88ms |
| toxic 제거 후 | 401, 802ms | 401, 830ms |

- 각 요청: 새 Java 프로세스, 컴파일·클라이언트 초기화 영향
- 표본: 2개, 지연 분포 판단 불가
- `설계상 제외` 1: 실제 ATLAS Spring OAuth 클라이언트, 인증 성공, 주문 생성(401 경로 2회가 남는 근거)
- `설계상 제외` 2: 결제 결과, 복구(토큰 발급만 확인)

### GitHub Actions에서 인증된 Sandbox OAuth 장애 주입

- 로컬 자격 증명: `운영 게이트`(외부 Sandbox 자격 증명 필요, 수용 기준은 토큰 발급 200, 차단 대상은 로컬 재현)
- 확인: 기존 GitHub Actions Sandbox 계약 검증 secret 사용
- 주입: 실험 브랜치 동일 워크플로 runner에 secret 주입, Toxiproxy 뒤 실제 PayPal Sandbox OAuth 호출
- 미저장: 토큰, 응답 본문
- [실행 기록](https://github.com/Neo1228/ATLAS/actions/runs/44685731552) artifact: 상태 코드, 시간, 예외 클래스만

| 조건 | 반복 결과 |
|---|---|
| 기준선 | HTTP 200: 178.2ms, 591.7ms, 239.6ms |
| downstream 500ms 지연 | HTTP 200: 1237.7ms, 1561.4ms, 1117.2ms |
| downstream `reset_peer` | `SSLEOFError`: 18.7ms, 57.4ms, 6.4ms |

- 확인: 인증된 실제 Sandbox OAuth 호출과 TCP 장애 주입
- 한계: Python HTTPS 클라이언트 순차 3회
- 한계(계속): ATLAS 애플리케이션, 결제 요청, 동시 부하 미사용
- 요청 범위: 토큰 발급만, 주문 생성·capture 0건
- 첫 실행: reset 제거 후 복구 호출 미포함, 복구 주장 0건
- 코드 제거: 결제 검증 밖 우회 경로라 OAuth 전용 워크플로 모드·probe 스크립트를 이 브랜치에서 제거

## 취소 요청 뒤 capture 경쟁 정정

- 점검: 취소 경로 재검토
- 경쟁: `AUTHORIZED` 상태에서 구매자 취소 요청 뒤 복구·승인 콜백의 같은 attempt 새 capture 시작 경로
- 원인: 기존에는 checkout 상태(`CANCEL_PENDING`)만 확인, 결제 모듈 phase 예약이 미인지
- V58: `payment_attempt.capture_prohibited` 추가, 배포 시점 `CANCEL_PENDING`/`CANCELLED` checkout attempt에 소급 적용
- 취소 transaction: checkout 잠금, attempt 잠금 순서, 펜스를 같은 transaction에 기록(`Propagation.MANDATORY`)
- 롤백: 취소 롤백 시 펜스 동반 롤백
- `reservePhase`: attempt 행 잠금 아래 `CAPTURE + AUTHORIZED + 펜스`만 새 provider 호출 거부
- 기존 capture: `CAPTURE_PENDING`/`UNKNOWN` capture는 provider 결과 계속 복구, `CAPTURED` 결과는 은폐 없이 반영
- 검증 1: `PaymentCaptureCancellationFenceTest` 단위 2건, `CheckoutCancelWithoutAttemptIntegrationTest`
- 검증 2: `CheckoutCaptureFencePostgresIntegrationTest` PostgreSQL 18.6 Testcontainers 롤백·행 잠금 2건
- 검증 3: `CheckoutBehaviorTest`, 마이그레이션, `ModuleBoundaryTest` 통과
- `설계상 제외`: 실제 PayPal 경쟁 재현(단위·PostgreSQL 통합 테스트 3종이 남는 근거)

## 실제 결제 경로 장애 주입

### 구성

- 실행: `load-tests/paypal-real-fault/start-app.sh`, 실제 ATLAS jar + 실험 전용 PostgreSQL 18.6·Mailpit 컨테이너
- hosts: `api-m.sandbox.paypal.com`을 loopback 고정, 같은 호스트명 Toxiproxy 포트를 거쳐 실제 Sandbox 전달
- TLS: SNI·인증서 검증 실제 호스트명 유지
- 자격 증명: git 제외 `.env.local`에서만 읽기
- 흐름: `load-tests/paypal-real-fault/real-flow.mjs`
- 생성: 실제 API로 판매자, 상품, 구매자, 장바구니
- 흐름(계속): checkout 생성
- 승인: Sandbox 구매자 계정으로 실제 PayPal 승인 화면 통과
- `CONDITIONS`: 주문 생성 POST, 승인 후 주문 조회 GET, capture-only `POST /v2/payments/authorizations/{id}/capture`
- capture 경로: 별도 loopback Toxiproxy 포트
- OAuth, 주문 조회 GET, authorization: primary `PAYPAL_BASE_URL` Toxiproxy
- nonstandard port 조건: `ATLAS_PAYPAL_LOCAL_PROXY_ENABLED=true` + JVM loopback-only DNS 확인
- 각 measured capture: 동일 listener/shared JDK `HttpClient` 경로로 fault-free warmup capture 선행
- warmup: 표본 제외 보고, direct PayPal truth로 toxic 종료 시점(handshake 전·응답 유실) 구분
- 기록: callback 직후 API `checkoutState`/`paymentState`, DB 상태, journal 수, recovery job `status`/`attempt_count`/`due`/`leased`
- 기록 2: Toxiproxy 우회 PayPal truth 조회
- 기본 matrix: recovery worker 활성, 수렴 검증
- 진단 mode: `ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=false`, snapshot 뒤 buyer reconcile 1회
- callback: 동기식, worker 관측과 manual reconcile 구분
- 저장: worker 모드, callback/reconcile 결과, 상태, 불변식만
- JSON 제외: 식별자, 승인 URL, token, credential
- 보관: git 제외 `load-tests/paypal-real-fault/results/`
- 보관 경로: `load-tests/paypal-real-fault/results/`
- 병행 부하: catalog 조회 10 rps
- 진실 원천: 실험 종료 후 Toxiproxy 미경유 직접 연결로 PayPal 주문 조회
- 비교: capture 수, 금액 대 ATLAS 상태, 정산 journal
- 불변식: capture ≤ 1, `PAID` ⇔ capture 1건, capture 금액 = FX 스냅샷 금액, `PAID` ⇔ journal 1건
- 한계(합성): BOK ECOS 키 부재로 FX 스냅샷만 `SYNTHETIC_FIXTURE`(1,400 KRW/USD) DB 삽입
- 실제 청구: 1,000원 상품 = $0.71 Sandbox
- 나머지: PayPal 호출·승인 stub 0건, 실제
- 승인 화면 순서: 이메일, 비밀번호, 검토, 승인 버튼
- 순서 출처: 실제 Sandbox 선확인
- 브라우저: 승인마다 새 컨텍스트(재사용 시 로그인 세션 잔존, 화면 순서 변경)

#### 로컬 전용 Toxiproxy 구성

- `load-tests/compose.toxiproxy.yaml`: opt-in overlay, 기본 Compose·runtime 미포함
- 기동: 격리 PostgreSQL 18.6, Mailpit, Toxiproxy, 모든 Compose host port loopback binding
- `configure-proxies.sh`: PayPal primary/capture-only, PostgreSQL, SMTP proxy 구성
- `run-local.sh`: 종료 시 Compose project, volume, 임시 인증 파일 제거
- 결과 JSON(비밀값 0건): git 제외 `load-tests/paypal-real-fault/results/`
- 결과 경로: `load-tests/paypal-real-fault/results/`
- fault runner: 사용자 host 전용, GitHub Actions flow 추가 0건
- 2026-11-22 인프라 smoke(주문, capture 0건): PostgreSQL proxy `current_database()` = `atlas`
- PayPal Sandbox TLS: 인증서 검증 유지, HTTP 403
- downstream 250ms toxic: 528ms
- PostgreSQL `reset_peer`: 테스트 클라이언트 연결 종료
- smoke 범위: proxy wiring만, app transaction·capture 복구는 `설계상 제외`(EXP-043 rollback 시험이 대체 근거)
- transaction rollback: EXP-043 `pg_terminate_backend` 시험이 별도 검증
- capture-only fault 결과: 아래 절

### 로컬 재현

```bash
REAL_SANDBOX_OPT_IN=YES bash load-tests/paypal-real-fault/run-local.sh
```

- 사전 입력: `.env.local`에 Sandbox Client ID/Secret, Personal buyer 이메일·비밀번호
- runner: 별도 Compose project로 PostgreSQL 18.6, Mailpit, Toxiproxy 기동, ATLAS는 host JVM
- 경로: PostgreSQL, SMTP, PayPal 트래픽이 각각 로컬 Toxiproxy listener 통과
- TLS: SNI·인증서 검증 실제 `api-m.sandbox.paypal.com` 유지
- 대상 호스트: `api-m.sandbox.paypal.com` 고정
- 포트: loopback만 binding
- 종료: 컨테이너, 볼륨, 임시 JWT 제거
- 종료(계속): 비밀번호, hosts 파일 제거
- 결과 JSON 1: API, ATLAS, recovery-job, PayPal 상태
- 결과 JSON 2: warmup/manual reconcile 결과, 불변식만
- 제외: 식별자, URL, token, credential
- 기본 `REPEAT` 3, 허용 범위 측정 checkout 1~5건
- capture fault run: 측정 checkout마다 fault-free Sandbox warmup capture 1건
- 목적: TLS connection pool 예열
- warmup: 측정 표본 제외, 결과 JSON 분리 기록
- 조건 선택: `CONDITIONS`
- 기본: recovery worker 활성
- `ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=false`: callback 직후 observation 분리 diagnostic mode, snapshot 이후 script buyer reconcile
- Sandbox 호출: 로컬 전용, GitHub Actions workflow 미사용
- 2026-11-20 실측 host: JDK 21
- 저장소·CI 기준: JDK 25
- 해석 제한: Java 25 production 성능 동일시 0건
- 재현: JDK 25 사용 또는 `GRADLE_INIT_SCRIPT`로 로컬 toolchain override

### 측정 중 발견한 결함

- 증상: 장애 없는 기준선에서도 return 응답 `UNKNOWN`(5.4s, 6.0s), `PAID`는 복구 worker 경유 최대 25초 지연
- 확인: 같은 authorization에 부분 capture 두 번 전송
- 원인: `Prefer` 헤더 부재 시 capture 응답에 `id, links, status`만, `amount` 부재
- 결과: ATLAS 금액 검증 실패 판정
- 수정: `Prefer: return=representation`
- 수정 후: return 응답 `CAPTURED`(4.5s, 4.8s), `PAID` 수렴 0.1s 이내
- stub 한계: 항상 전체 응답 제공, 결함 미재현
- stub 수정 후: 헤더 제거 코드 95건 중 22건 실패([#444](https://github.com/Neo1228/ATLAS/issues/444))

### 결과 (2026-11-20, checkout 3건)

- 2026-11-20 matrix PayPal toxic: HTTP path 미식별 TLS tunnel 전체 적용
- 적용 지점: 승인 return 첫 요청 주문 GET
- 해당 matrix: authorization·capture POST 개별 장애 주입 0건
- capture-only proxy 검증: 아래 2026-11-22 절
- 수렴 정의: return 응답 이후 복구 worker만으로 checkout 종결 상태 도달 시간(수동 reconcile 0건)
- PayPal capture 수: Toxiproxy 미경유 직접 연결 조회

| 조건 | 결제 제출 응답 | 승인 반영(return) 응답 | 최종 상태 | 수렴 시간 | PayPal capture | 상품 조회 p95 / 실패 |
|---|---|---|---|---|---|---|
| 기준선 | 200 `AUTHORIZATION_PENDING`, 1.2~1.4s | 200 `CAPTURED`, 5.0~5.5s | 3/3 `PAID` | 0.1s 이내 | 각 1건 | 19ms / 0 |
| 주문 생성 3s 지연 | 200 `UNKNOWN`, 2.06s | 200 `CAPTURED`, 4.3~4.6s | 3/3 `PAID` | 0.1s 이내 | 각 1건 | 14ms / 0 |
| 주문 생성 응답 유실 | 200 `UNKNOWN`, 2.05s | 200 `CAPTURED`, 4.4~5.2s | 3/3 `PAID` | 0.1s 이내 | 각 1건 | 12ms / 0 |
| 승인 후 주문 GET 3s 지연 (수정 전) | 200, 1.0~1.2s | **500 `INTERNAL_ERROR`**, 2.04s | 3/3 `PAYMENT_PENDING` 고착 | 180s 내 미수렴 | 0건 | 17ms / 0 |
| 승인 후 주문 GET 3s 지연 (수정 후) | 200 | 200 `UNKNOWN`, 2.04s | 3/3 `PAID` | 0.6~36.9s | 각 1건 | 21ms / 0 |
| 승인 후 주문 GET 응답 유실 (수정 후) | 200 | 200 `UNKNOWN`, 2.07s | 3/3 `PAID` | 2.5~32.7s | 각 1건 | 143ms / 0 |
| 승인 후 주문 GET 연결 reset (수정 후) | 200 | 200 `UNKNOWN`, 0.2~0.3s | 3/3 `PAID` | 0.1~43.5s | 각 1건 | 52ms / 0 |

- 주문 생성 단계 장애: 제출 응답 2초(연결 시간 초과 상한) `UNKNOWN`
- 이후 reconcile: 기존 PayPal 주문·승인 URL 복구, 중복 주문 없이 결제
- 수정 전 승인 후 주문 GET 장애: `PayPalRestClient.getOrder`가 연결 시간 초과를 provider 장애로 미포장, 500 응답
- 그 결과: 결제 시도 `AUTHORIZATION_PENDING`, 복구 작업 `WAITING_FOR_BUYER`
- 문제: 구매자 승인 완료에도 승인 만료까지 재승인 대기([#444](https://github.com/Neo1228/ATLAS/issues/444))
- 수정 후 9건: provider 오류를 200 `UNKNOWN`으로 변환
- 이후: toxic 제거 후 복구 worker의 authorization·capture 실행
- 불변식: 정산 4종, capture 불변식 전부 통과
- 한계: 9건만으로 capture POST 장애 복구 주장 0건, 아래 capture-only 실험에서 별도 검증
- 수렴 시간 편차: 복구 worker 첫 재시도 지연·backoff(첫 건 30s대 패턴)
- 표본: 조건당 3건, 분포 판단 불가
- 응답 유실 조건 상품 조회 p95: 143ms, 단일 실행, 원인 분리는 `가정`(실험 프로세스 CPU, 연결 점유 후보)

### PostgreSQL commit boundary (2026-11-22)

- 구성: Testcontainers PostgreSQL 18.6, Toxiproxy 2.12.0, 격리 network
- 테스트 client: Toxiproxy 경유, 관측 연결은 PostgreSQL 직접
- 절차: parent/child 행 1 transaction 기록, commit 경계 양쪽 reset 분리

| 시나리오 | 주입 조건 | client 결과 | 직접 DB 관측, 재시도 |
|---|---|---|---|
| COMMIT 응답 유실 | 두 INSERT 응답 뒤 downstream latency 10s, JDBC `socketTimeout=2s` | `commit()`이 `SQLException`으로 종료 | parent 1, child 1, replay 후에도 각각 1행 |
| COMMIT 전 연결 reset | 두 INSERT 뒤 `COMMIT` 전 upstream `reset_peer`(`timeout=0`) | `commit()`이 `SQLException`, PostgreSQL backend 종료 확인 | parent 0, child 0, 부분 transaction 0건 |

- 반복: focused Testcontainers test 3회, 시나리오별 3/3, partial state 0건
- 관측 상세: parent 1, child 1 이미 존재, 같은 request key idempotent replay 후에도 각각 1행
- 범위: 시나리오당 transaction 1건, 동시 부하·처리율은 `설계상 제외`(commit 경계 단건 시험)
- 성격: transport 경계 commit-ack ambiguity와 rollback 증거
- settlement service 경계: EXP-043 별도 검증
- 테스트 DB, container: ephemeral, production DB, compose 영향 0건

### Cold TLS 진단 (2026-11-22, worker off)

- 조건: 공유 connection pool warmup 없는 초기 진단, capture proxy downstream `reset_peer`·`latency=3000ms`를 새 TLS 연결에 각각 적용
- 결과: 두 조건 return 5/5 HTTP 200 `PAYMENT_UNKNOWN`
- callback 직후 direct PayPal capture: 각 0/5
- ATLAS: `PAYMENT_UNKNOWN`, journal 0, recovery job `PENDING`
- ATLAS(계속): attempt 0, `due=false`, `leased=false`
- worker off + buyer reconcile: 5/5 `PAID`, PayPal capture 1건, journal 1건, 불변식 충족
- catalog p95: 각 12ms, 36ms, 실패 0
- 해석: upstream capture 성공 후 응답만 유실된 증거 아님
- 가능성: Toxiproxy TLS tunnel cold-connection fault가 POST 전 handshake 종료
- #448 해석: capture-response-loss 검증 완료 아님
- 보강: shared JDK `HttpClient` fault-free capture warmup 뒤 측정 toxic 적용

### Capture response-loss (2026-11-22)

- 조건: `capture-response-lost`, downstream latency 12s, PayPal 클라이언트 읽기 timeout 10s 초과
- warmup: 측정 checkout마다 같은 capture listener/shared JDK `HttpClient` pool로 fault-free capture 1건
- warmup 처리: 검증·별도 보고, n 제외
- TLS: 종료·인증서 우회 0건
- worker: 비활성, callback 직후 snapshot의 비동기 복구 진행 차단

| 관측 구간 | 결과 |
|---|---|
| Fault-free warmup | 3/3 HTTP 200 `PAID/CAPTURED`, settlement journal 1, 측정 표본 제외 |
| Capture callback | 3/3 HTTP 200 `PAYMENT_UNKNOWN/UNKNOWN`, 12s downstream toxic 후 |
| Callback 직후, manual reconcile 전 | 3/3 direct query capture 1건, ATLAS journal 0, recovery `PENDING` |
| Buyer reconcile 이후 | 3/3 HTTP 200 `PAID/CAPTURED`, 기존 PayPal capture reconcile, 중복 0건 |
| Final | 3/3 `PAID`, capture·journal 각 1건, 불변식 6개, 수렴 66–74ms, p95 14ms |

- 확인 경계: capture POST provider 도달·효과 commit, 응답 timeout으로 ATLAS transaction 미반영
- 이후: buyer reconcile로 payment/ledger 안전 수렴
- 별도 worker-enabled matrix: 자동 recovery 동작 확인

### Capture matrix (2026-11-22, n=3)

- 실행: worker 활성, 조건별 순차
- warmup: 조건별 fault-free capture 3건 전부 `PAID/CAPTURED`, journal 1, 측정 n 제외
- catalog 조회: 10 rps 병행

| 조건 | Callback 직후 관측 | Automatic recovery 후 | Catalog |
|---|---|---|---|
| Capture downstream latency 3s | 3/3 `PAID/CAPTURED`, direct PayPal capture 1건, journal 1건 | 3/3 정상 유지, 측정별 capture/journal 1건, 불변식 통과 | p95 13ms, 실패 0 |
| Capture latency 12s (> 읽기 timeout 10s) | 3/3 `PAYMENT_UNKNOWN/UNKNOWN`, PayPal capture 1건, journal 0, recovery `PENDING` | 3/3 수동 reconcile 없이 `PAID`, capture·journal 각 1건, 수렴 65–16,358ms | p95 11ms, 실패 0 |
| Capture downstream `reset_peer` | 3/3 `PAYMENT_UNKNOWN/UNKNOWN`, PayPal capture 0건, journal 0, recovery `PENDING` | 3/3 `PAID`, capture·journal 각 1건, 수렴 6,607–13,045ms | p95 10ms, 실패 0 |

- 12초 조건: provider capture commit, 응답 timeout으로 callback 안 결과 미반영 경계 재현
- recovery worker: 독립 reconciliation으로 3건 전부 중복 capture 없이 자동 수렴
- `reset_peer` 관측 시점: provider capture 0건, post-commit reset 증거 아님
- 불변식: 측정 주문 9/9에서 capture, payment, order 통과
- 불변식(계속): amount, ledger, 6개 전부 통과
- runner: capture별 callback 증거·불변식 누락 시 nonzero 종료
- 한계: 작은 로컬 표본, catalog p95는 운영 성능 보증 아님
- 최종 runner smoke: 자격 증명 stdin 전달, fault-witness·6개 불변식 gate 적용 뒤 worker-enabled n=1
- smoke warmup: `PAID/CAPTURED`, journal 1
- smoke callback: 13,145ms 후 `PAYMENT_UNKNOWN/UNKNOWN`
- smoke callback(계속): 직후 PayPal capture 1건 대 ATLAS unknown, journal 0
- smoke callback(계속): recovery `PENDING`, `due=false`, `leased=false`
- smoke callback 결과: `PAYMENT_UNKNOWN/UNKNOWN`
- smoke 복구: 16,301ms `PAID/CAPTURED`, order `PAID`
- smoke 복구(계속): capture, journal 각 1건, witness, 6개 불변식 통과
- smoke catalog: p95 13ms, 실패 0
- smoke 합산: n=3 matrix와 미합산
- 종료 후 잔여물: app/proxy listener, Compose container, 임시 디렉터리 0건

## 해석과 한계

- JDBC 응답 지연: 조회 지연과 일부 실패 동반, 덤프에서 DB 소켓 대기·커넥션 획득 대기 동시 관찰
- 단정 한계: 특정 쿼리·설정값 단독 원인 확정 불가
- 미비교: 장애 주입 전후 Tomcat 200·40 설정
- 미수집: 처리율, 실패 상태 코드별 분포, 커넥션 active/pending 시계열
- 2026-11-20 catalog/order matrix: 별도 warmup·무작위 순서 없이 조건별 3회 순차
- 2026-11-22, capture matrix: 측정별 fault-free capture warmup 후 조건별 3회 순차
- 한계: 조건 순서 무작위화 0건, 다른 프로세스·cache 영향 배제는 `설계상 제외`
- 자격 증명: 사용자 허가 Aside 세션에서 확보, git 제외 `.env.local` 보관, 출력·commit 0건
- BOK ECOS 키: `운영 게이트`(외부 키 필요, 수용 기준은 실환율 스냅샷 일치, 차단 대상은 FX 금액 주장). 현재 FX 스냅샷은 `SYNTHETIC_FIXTURE`
- 2026-11-20 order-lookup matrix: capture POST fault 0건
- 초기 cold TLS reset/latency: provider capture 0/5, post-commit response loss 증거 아님
- worker-disabled warmed response-loss: 3/3 PayPal capture 1건 대 ATLAS `PAYMENT_UNKNOWN`/journal 0
- 이후: manual reconcile 수렴
- worker-enabled latency 12s matrix: 같은 callback 직후 경계 3/3 재현, 자동 recovery 중복 없이 수렴
- warmed `reset_peer`: provider capture 0/3, post-commit reset 해석 0건
- 혼합 workload: catalog 조회 10 rps + 결제 흐름 병행
- 표본 한계: 조건별 3개 측정, 작은 로컬 표본의 catalog p95
- 추론 부적합: 운영 분포, 처리량, SLA
- 결론 범위: 벌크헤드 도입·ADR-0055 설정값 확정 0건
