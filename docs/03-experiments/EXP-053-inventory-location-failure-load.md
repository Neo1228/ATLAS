# EXP-053: hot-SKU 경쟁과 location 분산 재고 예약

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `1,000 reservations/s; 250-1,000 orders/s`, VU `100 last-unit / max 1,000`, S/P `-`

- 질문
  - 한 fulfillment location의 hot SKU에 주문 예약 집중 시 재고 불변식·요청 처리율 유지 여부
  - 같은 workload를 두 독립 location DB로 나눈 경우의 관측 결과 차이
- 상태: 탐색 실험(profile당 1회, 단일 host)
  - 운영 SLO·용량 보증 배제
- 날짜: 2026-11-20
  - 범위: coordinator, inventory 부하, 응답 유실 뒤 재기동
  - 범위: Buyer checkout 연결, PayPal Sandbox 확인
  - 시각 기준: 원본 결과 파일
- 관련: [ADR-0059](../02-decisions/adr/ADR-0059-independent-inventory-location-service.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md)
- 관련: [ADR-0063](../02-decisions/adr/ADR-0063-order-inventory-write-batching.md), [EXP-058](EXP-058-order-reservation-submit-capacity.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 1,000 reservations/s; 250-1,000 orders/s |
| VU/thread | 100 last-unit / max 1,000 |
| duration | 30s |
| dataset | capacity 16,500/location or 33,000 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | n=1 profiles; k6 VU ceiling hit |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 환경과 입력

- 환경: macOS host, Docker Linux VM 8 vCPU/약 12.6 GiB
  - 소프트웨어: JDK 25.0.5, PostgreSQL 18.6, Temurin 25 JRE, k6 2.3.0 image
  - Order coordinator profile: host application JVM, Docker k6(`host.docker.internal` 경유)
  - 구성: 컨테이너 order DB, 두 inventory service
  - Docker Compose: 두 inventory process, 두 PostgreSQL database
  - inventory DB pool: location별 20 connection
- 데이터: run마다 SKU 신규 생성
  - Last-unit 입력: capacity 1
  - Throughput 입력: location당 capacity 16,500 또는 단일 location capacity 33,000
  - 산술: 2 × 16,500 = 33,000
  - 예약 TTL: 2분
- 부하 입력
  - Last-unit: 100 VU/100회 단발 경쟁
  - Throughput: arrival-rate 1,000 reservation/초 × 30초
  - Throughput VU: pre-allocated 100, maximum 1,000
  - Two-location: 모든 요청의 A/B 거의 반씩 분배
- 반복: 각 profile 1회(n = 1)
  - 통계적 신뢰구간·운영 SLO 해석 배제
- 지표
  - p50/p95/p99: k6 `http_req_duration`
  - "완료": k6 성공 응답 요청 수
  - `/s`: 완료 건수를 k6 summary 전체 실행 시간으로 나눈 값
  - `dropped_iteration`: 가용 VU 부재로 k6가 시작하지 못한 iteration
  - pending: HTTP 202(수락, 응답 시점 `RESERVED` 미해당)
  - 최종 DB 집계: 전부 `RESERVED` 수렴(250 order/s profile: 7,356 + 25 = 7,381)

## 결과

| Profile | HTTP 결과 | 완료/유실 | p50 | p95 | p99 | 재고 invariant |
|---|---:|---:|---:|---:|---:|---|
| 마지막 1개 재고, 100 VU, capacity 1 | 1건 생성, 99건 conflict, HTTP 실패 0 | 100/100 | 42.37 ms | 54.29 ms | 56.38 ms | available 0, reserved 1, claimed 0 |
| 1 location, 1,000/s × 30s | HTTP failure 0 | 24,649 완료(약 776/s), 5,352 dropped iteration | 121.57 ms | 1.77 s | 1.90 s | 24,649 reserved, 나머지 capacity available; 초과 예약 0 |
| 2 locations/2 DBs, 같은 1,000/s × 30s | HTTP failure 0 | 30,001 완료(약 1,000/s), dropped iteration 0 | 0.621 ms | 1.20 ms | 2.50 ms | A 14,998, B 15,003 reservation; 각 DB capacity 보존 |
| 독립 저장소 smoke | API 2xx | A 한 건만 reserve | — | — | — | A available 0/reserved 1, B available 1/reserved 0 |
| Order coordinator, 2 locations, 250 order/s × 30s | HTTP failure 0.08% (6/7387), client checks 100% | 완료 7,356(244.9/s), 잔여 pending 25, dropped 120 | 28.8 ms | 865 ms | 1.14 s | 최종 DB workflow 전부 RESERVED 7,381, nonterminal 0 |
| Order coordinator, 같은 2 locations, 1,000 order/s × 30s | HTTP failure 0.05% (7/11769), client checks 99.99% | 완료 11,673(360.9/s), pending 89 | 2.62 s | 3.13 s | 3.39 s | 최종 DB workflow 전부 RESERVED 11,763, nonterminal 0 |
| 같은 profile, snapshot N+1 제거, pool 60, maxVUs 2,000 | HTTP failure 0.06% | 완료 16,299(470.9/s), dropped 13,612 | 3.50 s | 4.53 s | 4.80 s | 전부 RESERVED, nonterminal 0 |

- Last-unit profile: 동시 마지막 재고의 정확히 하나 성공, 안전성 검증
- Single-location throughput
  - k6 1,000 iteration/s 유지 실패, VU 상한 1,000 도달
  - Server HTTP failure 0, queueing으로 완료 처리율 약 776/s
  - load generator의 iteration drop 5,352건
- Order coordinator profile: k6가 host internal API로 3 SKU line/2 location call 전송
  - 250 order/s: 목표 약 98%(244.9/s) 완료, p99 1.14 s
  - 1,000 order/s: 완료 360.9/s(목표 36%) 포화, p99 3.39 s로 악화
  - 1,000 order/s: client 18,238 iteration drop
  - 1,000 order/s: rejected 1, dropped 563.8/s
  - 한계: k6 maximum 1,000 VU 도달, server 한계·load generator 한계의 분리 불가
- 모든 profile: 완료 workflow 전부 RESERVED 수렴, nonterminal 잔존 0
- 두 location 분산 profile
  - 30초 약 30,000 예약 완료, p95 1.20 ms/p99 2.50 ms
  - 같은 코드, 같은 machine, 같은 duration, 같은 target arrival
  - profile당 1회 실행
  - 결론: 독립 location 분산 가치의 **방향성 실험**, 1,000/s production capacity A/B 성능 증명 배제

## 실패 주입과 디버깅 기록

- PostgreSQL integration suite 9개 test(실패 0)
  - 검증: 100개 동시 last-unit 요청(성공 1, insufficient-stock 99)
  - 검증: multi-line 둘째 SKU 부족 시 전체 rollback
  - 검증: claim/release 경합
  - 검증: expired claim과 `SKIP LOCKED` expiry race
  - 검증: compensation-before-reserve tombstone
  - 검증: key replay
  - 검증: service-token 검사
- Inventory-only Toxiproxy run: DB commit 뒤 downstream response 절단
  - 첫 client 결과: HTTP status `000`
  - 같은 key/facts retry: 기존 reservation ID·`replayed=true` 반환, stock 한 번만 이동
- Order coordinator Testcontainers 5건
  - 부분 location 실패 보상
  - 응답 유실 뒤 workflow 재생성
  - 같은 key retry
  - 다음 location 4초 지연 중 TTL safety margin 아래로 떨어진 hold의 전 location 취소
  - internal token 거절/허용
- Local feature flag 오염
  - 원인: test JVM 상속으로 unrelated Spring context까지 remote client 초기화
  - 결과: 368개 중 194개 context-load failure
  - 조치: Test task에 feature default `false` 고정, coordinator suite만 `@DynamicPropertySource`로 opt-in
  - 재검증: 같은 exported shell flag 상태에서 368/368 application tests 통과
- Local Toxiproxy/process-restart run
  - commit 직후 response drop → coordinator 첫 결과 `RETRY_PENDING`, application JVM 강제 종료·재기동
  - 영속 workflow `RESERVED` 수렴
  - kill 직전부터 완료까지 10초(1초 해상도), app healthy 이후 worker 추가 대기 0초
  - 최종 stock `available 0 / reserved 1 / claimed 0`, 1회 실험
- 첫 two-location k6 시도: harness 오류로 setup SKU·요청 SKU 불일치(VU별 init 변수에서 서로 다른 SKU 생성)
  - 수정: `setup()`에서 SKU 반환, 모든 VU가 같은 seeded SKU 사용
  - 확인: 오류 응답에서 `INSUFFICIENT_STOCK`/누락 row
  - 제외: 해당 실행의 성능 결과
  - 재실행: 수정 뒤 4 request/s smoke와 위 1,000/s profile

## 규모 산술과 확인 범위 밖 항목

- 1,000 order/s/location × 2분 TTL
  - 모든 예약 미확정 시: 120,000 header
  - 평균 3 item/order: 360,000 item row/location
- 60초 worker 중단: 약 60,000 due header
  - 60초 내 backlog 소진과 새로 due되는 1,000/s 동시 처리: aggregate expiry 처리량 약 2,000/s 요구
  - 현재 default batch 100/1초: 이 가정 미충족
- 측정 범위: 단일 host의 동일 Docker VM
  - Coordinator 응답 유실 후 JVM 재시작: 1회 검증
  - `설계상 제외`: 물리적으로 독립된 zone/network, PostgreSQL failover/partition, payment 결과 유실 — 단일 host·동일 Docker VM 범위
- Order coordinator 처리율: 250 order/s 목표 약 98%, 1,000 order/s 36% 포화
  - 병목 후보 1: coordinator의 순차 2-location 호출
  - 병목 후보 2: order DB workflow write/lease claim
  - 병목 후보 3: 단일 inventory location당 약 500 remote calls/s
  - 병목 후보 4: k6 client VU 상한
  - 한계: 이 실험의 후보 분리 불가
  - 다음 측정: client 생성기 분리, location call 병렬화·순차 유지 비교(같은 입력)
- Buyer checkout/payment 연결 production order routing: 해석 배제

## Coordinator 병목 분해

- 같은 1,000 order/s 입력에서 431–470/s 정체 원인: 후보별 분리
- 공통 조건: 같은 host/VM, 같은 30초 arrival-rate, k6 컨테이너

| 가설 | 방법 | 결과 | 판정 |
|---|---|---|---|
| k6 또는 servlet filter 상한 | token 없는 internal route에 1,000/s 요청(인증에서 즉시 거절, DB 접근 없음) | 30,001 요청 완료, 999.96/s, drop 0, p99 4.51 ms | 기각 |
| 순차 2-location remote 호출 | order당 1 location(3 line)으로 동일 1,000/s 측정 | 완료 311.7/s, drop 19,792 | 기각(단일 호출도 동일하게 포화) |
| inventory service 처리 비용 | 즉시 응답하는 local stub으로 2 location 대체 | 완료 343.9/s, drop 18,531 | 기각 |
| DB connection pool | Hikari 60으로 증설 후 동일 측정 | 완료 431.5/s(343.9 대비 +25.5%), p99 3.60 s | 부분 요인 |
| k6 VU 상한 | maxVUs 4,000으로 증설 | 완료 462.2/s(431.5 대비 +7.1%), p99 8.56 s | 부분 요인(서버가 포화) |
| snapshot N+1 read | location별 item 쿼리를 단일 JOIN으로 변경 후 동일 측정 | 완료 470.9/s, drop 13,612, p99 4.80 s | 부분 요인(+9.0%) |

- DB 계측(`pg_stat_database` delta)
  - 수정 전: order당 7.79 transaction, 5.70 insert, 3.73 update
  - 수정 후: 7.86 transaction, 5.71 insert
  - 해석: snapshot 읽기 쿼리 1회 축소에도 transaction 수 불변
  - 결론: 각 transaction의 별도 왕복이 order당 왕복 상한

### 판정

- 1,000 order/s: 이 로컬 구성에서 미달(최선 470.9/s, 목표 47%)
- 주범 배제: 클라이언트, 단일 location, inventory 서비스, snapshot N+1
- 지배 비용: order당 7.8개 개별 DB transaction
- 제약: remote 호출의 DB transaction 내 배제 경계([ADR-0046](../02-decisions/adr/ADR-0046-order-payment-transactional-outbox.md)), 단순 병합으로 축소 어려움
- 다음 개선: write batching 또는 상태 전이별 transaction 병합(같은 경계 유지), worker claim 비용 분리 측정

## 해석과 한계

- Safety: test/load 조건 확인, 응답 유실 후 단일 coordinator 재기동 liveness 1회 관측
  - `설계상 제외`: Overload liveness, service-level behavior — 단일 host 부하 profile 범위, 근거는 server 5xx 0건과 VU 상한 drop 관측
  - Single-location 과부하: server 5xx 대신 대기, load generator VU 상한 drop
  - 다음 실험 대상: Fail-fast, bounded DB lock wait, retry budget, overload metrics
- Two-location tail-latency 차이: 1회 synthetic run
  - 미배제: 다른 load shape, client-side distribution, pool saturation, VM cache/warmness 영향
- 2026-11-20 측정 원본: k6 실행기·fixture 모두 Git 제외 로컬 디렉터리 전용
  - 현재 사본의 한계: reservation item `sellerId` 누락, V65 이전 stock route 사용
  - 현재 계약의 재현 기준 사용 배제
- V65 seller-scoped 계약 추적 시나리오: [distributed-coordinator.js](../../load-tests/distributed-coordinator.js)
  - 이 시나리오의 seller-scoped stack 측정: [EXP-059](EXP-059-order-reservation-load-and-idempotent-replay.md)(2026-11-22)
  - 직접 비교 배제: 이 문서 2026-11-20 수치와 workload·코드 차이
  - service-level Testcontainers probe: [EXP-058](EXP-058-order-reservation-submit-capacity.md)
- Buyer checkout 통합 경로: 아래 소규모 단일 실행으로 별도 측정
  - 직접 비교 배제: coordinator 단독 결과와 workload 차이

### Buyer checkout과 원격 예약 연결

- 조건: macOS Apple M3 Pro 11 CPU, 메모리 18 GiB 공유 호스트
  - DB: Colima PostgreSQL 18.6의 분리된 주문·재고 DB
  - JVM: JDK 25.0.5.1의 application·inventory-location 각 1개
  - 부하: k6 2.4.0
  - 자원 격리·다른 호스트 부하 통제: 미실시
- 입력
  - Seller 1명, SKU 2개 각 1개 주문, SKU별 초기 재고 21개
  - session마다 cart PUT 2회, checkout POST 1회
  - 부하: 초당 2 session constant-arrival-rate, 10초, VU 최대 5개
  - 경계 iteration 포함 21회 시작
- 결과
  - checkout 응답 검증 성공 21/21, session 오류 0, dropped iteration 0, checks 105/105
  - 명목 투입 시간 10초 기준 2.1 checkout/s, **포화 처리량 미해당**
  - checkout POST 지연: p50 64.777 ms, p95 100.731 ms, p99 231.964 ms
  - cart PUT 포함 session: p50 98 ms, p95 134 ms, p99 352.4 ms
- DB snapshot(실행 직후)
  - checkout, SellerOrder, workflow: 각 21건 `RESERVED`
  - 원격 command, 원격 reservation: 각 21건 `RESERVED`
  - 원격 item: 42건
  - SKU별 `initial 21 / available 0 / reserved 21 / claimed 0`
  - 한계: 2분 TTL 만료 전 snapshot, 이후 상태는 `설계상 제외`(TTL 만료 경로는 아래 PayPal 실행에서 별도 확인)
- 한계
  - 짧고 작은 단일 실행: p99 불안정, 통계적 대표성·개선 효과 주장 배제
  - `설계상 제외`: 같은 조건 변경 전 기준선, 포화점, 장애 복구, 결제·claim — 이 실행은 21회 단일 smoke, 근거는 coordinator profile 표
  - 격리된 Seller의 `DEFAULT` location: fixture의 DB 직접 삽입, Seller location 설정·재고 동기화는 측정 범위 밖
- 재현 자산: `buyer/run.sh`, 원본 k6 결과 `result.txt`, git-ignore 로컬 디렉터리 전용
  - 저장소만으로 재현 불가, 조건·수치는 위 항목으로 이전
  - 가장 가까운 추적 harness: `load-tests/run-distributed-coordinator.sh`, 시나리오 차이로 동일 재현 배제
  - 수치 범위: 실제 결제·출고 완료량 아님, checkout 응답과 원격 예약 확인까지

### 실제 PayPal Sandbox 승인·매입

- 조건: 위 로컬 구성, `ATLAS_PAYMENT_PROVIDER=paypal`, 실제 PayPal Sandbox REST API, 가입 없는 ECB 기준환율(`ATLAS_EXCHANGE_RATE_PROVIDER=frankfurter`)
  - checkout: Seller 1명, SKU 2개(각 1개, 단가 10,000원)
  - 원격 예약 TTL: 기본 2분
  - 구매자 승인: 저장소 미보존 로컬 Playwright 스크립트, PayPal 게스트 카드 결제 화면, Luhn 유효 테스트 카드
- 만료 경로: checkout 생성 후 원격 예약 TTL 경과 뒤 승인
  - 원격 claim 만료 거절, 매입 요청 없이 승인 void
  - 결과: checkout·주문 `FAILED`, 결제 `VOIDED`
- 정상 경로: checkout 생성부터 승인 callback까지 79초
  - 최종 DB: checkout, 주문 `PAID`, workflow, location command `CLAIMED`
  - 결제 `CAPTURED`(USD 15.06), 원격 reservation `CLAIMED` 1건
  - SKU별 `available 1 / reserved 0 / claimed 1`, settlement entry 2건
- 관찰: 첫 정상 경로 실행의 승인 callback 응답 본문 `PAYMENT_UNKNOWN`, 같은 초 checkout `PAID` 기록
- 원인 분석
  - 가설: 기본 capture 응답의 amount 부재로 ATLAS 금액 대조 실패
  - 검증: 같은 조건 Sandbox AUTHORIZE 주문 2건(각 USD 1.00), 승인·authorize 후 `Prefer` 헤더 유무만 변경해 capture
  - 결과: 두 건 모두 HTTP 201, `COMPLETED`, 헤더 없으면 응답 key `id/links/status`뿐, `Prefer: return=representation`이면 `amount` 포함
  - 판정: 저장 금액·통화 일치 시에만 반영하는 규칙 때문에 완료 매입의 `UNKNOWN` 분류
  - 미분리: 이후 수렴의 같은 attempt 재대조(주문 조회) 여부, callback 중복 여부
- 조치와 재측정
  - PayPal POST에 `Prefer: return=representation` 추가
  - 테스트 PayPal stub: 헤더 없으면 amount 없는 응답 반환
  - 재측정: 같은 Sandbox 절차 1회, 승인 callback 응답 즉시 `PAID`, `CAPTURED`
- 환불, 원격 재입고
  - 같은 절차 결제 주문에서 Seller의 SKU 1개(10,000원) HTTP 환불
  - 결과: PayPal 환불 `COMPLETED`, 주문 환불 `PARTIALLY_RECORDED`, 재입고 의도 `COMPLETED`(1회 시도)
  - 원격 restock ledger 1건, 수량 1
  - 재고: 환불 SKU `available 2 / reserved 0 / claimed 0`, 미환불 SKU `available 1 / claimed 1`(1회)
- 한계
  - `운영 게이트` 1: 실제 구매자 PayPal 계정 승인, webhook 수신(공개 HTTPS URL·구매자 계정 필요, 수용 기준 = webhook 수신 로그, 차단 대상 = 운영 승인 경로 단정)
  - `설계상 제외` 2: 전체 환불, 반품 검수 경로, 매입 거절 응답 형태 — 이 실행은 단일 SKU 부분 환불 1회, 근거는 환불 `COMPLETED`·재입고 기록
  - 각 경로 1회 실행, Sandbox 결과의 운영 PayPal 지연·실패율 대표성 배제
  - PayPal 게스트 화면 버튼 구성 변동: Playwright 승인 스크립트의 후보 버튼 순차 탐색
  - 실행 스크립트(`run-sandbox.sh`), 승인·환불 스크립트(`refund-sandbox.sh`), 정지 스크립트(`stop-sandbox.sh`)
  - Playwright 승인 helper: Git 제외 로컬 디렉터리의 `distributed-fulfillment/` 아래 일회성 로컬 도구, 저장소 미보존
  - 자격 증명: Git 제외 `.env.local`

## 재현

- 이 문서 수치(2026-11-20 측정) 원본: k6 summary, 실행 로그, fixture
  - 실행 스크립트, 승인 스크립트, 환불 스크립트, service token: 같은 원본 구성
  - 위치: git-ignore된 로컬 디렉터리의 `distributed-fulfillment/` 전용
  - 저장소만으로 재현 불가, 조건·수치는 본문 이전 값이 전부
- 저장소 추적 도구: `load-tests/distributed-coordinator.js`(coordinator HTTP API k6 시나리오)
  - `load-tests/run-distributed-coordinator.sh`
  - Compose 정의 `load-tests/compose-inventory-location.yaml`, `load-tests/compose-order-coordinator.yaml`
  - 도구 버전: V65 seller-scoped 계약 반영 이후 수정, 위 표 실행기와 불일치
  - 현재 stack 결과: [EXP-059](EXP-059-order-reservation-load-and-idempotent-replay.md)
- 저장소 명령 재실행 가능 항목: 안전성 검증
  - `./gradlew :atlas-inventory-location:test --tests 'com.atlas.inventorylocation.InventoryReservationIntegrationTest'`
  - `./gradlew :atlas-application:test --tests 'com.atlas.order.LocationReservationServiceIntegrationTest'`
  - JDK 25·Testcontainers 설정: [ADR-0058](../02-decisions/adr/ADR-0058-distributed-fulfillment-stage-one-baseline.md) 명령
  - 2026-11-23 no-cache 실행 통과 수: 각각 13건, 15건

## 참고

- Flipkart Tech Blog, [When Good Locks Go Bad: Diagnosing a System Meltdown Under Load](https://blog.flipkart.tech/when-good-locks-go-bad-diagnosing-a-system-meltdown-under-load-0b168c363143) — queueing fallacy와 fail-fast under load 참고
- Alibaba Cloud, [How to Process Hot Spot Data in E-commerce Scenarios](https://www.alibabacloud.com/blog/how-to-process-hot-spot-data-in-e-commerce-scenarios_596491) — hot-spot inventory workload를 평균 입력과 분리
- Apache Seata, [TCC Mode](https://seata.apache.org/docs/user/mode/tcc/) — retryable branch action과 compensation 의미 비교, framework 미도입

## 검증 상태

- 안전성 불변식: `측정`(last-unit 100 VU, integration 9건)
- 처리율 / 지연: `측정`(profile당 1회, 단일 host)
- coordinator 병목: `측정`(후보 6종 분해, 같은 입력)
- overload liveness: `설계상 제외`(단일 host profile 범위)
- PayPal Sandbox 경로: `측정`(만료, 정상, 환불 각 1회)
- 실제 구매자 계정 / webhook: `운영 게이트`(공개 HTTPS URL 필요)
