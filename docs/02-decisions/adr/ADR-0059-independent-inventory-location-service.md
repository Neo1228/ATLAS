# ADR-0059: inventory location runtime 분리

- 상태: Accepted — 독립 location 기반 Stage 3 foundation
- 날짜: 2026-11-20
- 관련 결정: [ADR-0017](ADR-0017-seller-fulfillment-locations.md)(Seller fulfillment location), [ADR-0041](ADR-0041-bounded-admission-expiry-sweep.md)(bounded SKIP LOCKED sweep)
- 관련 결정: [ADR-0046](ADR-0046-order-payment-transactional-outbox.md)(외부 결과와 owner 적용의 분리), [ADR-0058](ADR-0058-distributed-fulfillment-stage-one-baseline.md)(단일 저장소 기준선)

## 문제

- 현행 checkout 재고 예약: 주문과 같은 PostgreSQL transaction boundary 내부
- 해당 경계에서 재현 불가한 상태
  - inventory process/database의 독립 단절
  - 예약 commit 후 HTTP 응답만 유실
- 제안 프로젝트 핵심 목표
  - 부분 실패에서도 재고 초과 예약 0건
  - 실패 후 같은 결과로 복구

## 가정과 측정 입력

아래 수치: 서비스 운영 실적 아닌 회복 경로·저장 요구 계산용 합성 workload

- location별 평시 부하: 1,000 order/s, 주문당 3 SKU line, 예약 TTL 2분
- TTL 잔존 상한 가정: `rate × TTL`, 결제·취소 0건
  - reservation header: 120,000
  - item row/location: 360,000
- burst-only 상한(10,000 order/s 2분 지속)
  - reservation header: 1,200,000
  - item row/location: 3,600,000
- expiry worker 60초 중단 시 추가 due reservation: 60,000건
  - 다음 60초 backlog 소진과 신규 due 1,000/s 동시 처리: 합산 약 2,000 reservation/s
  - 현재 기본 batch 100/초: 해당 가정 미충족
- 기존 ATLAS 주문 흐름 Stage 1/2 회귀 검증: [ADR-0058](ADR-0058-distributed-fulfillment-stage-one-baseline.md) 기준
  - 새 location service 성능: 별도 로컬 workload 측정, 운영 SLO 해석 배제

## 결정

1. 새 runtime 구성
   - root Gradle project `:atlas-inventory-location`, 디렉터리 `atlas-inventory-location`
   - package `com.atlas.inventorylocation`
   - 기존 `atlas-inventory` 재고 책임의 별도 process 호스팅, 새 도메인 이름 0건
2. service instance별 단일 `FULFILLMENT_LOCATION_ID` 소유
   - 해당 location의 PostgreSQL만 읽기·쓰기
   - Compose 구성: location A/B와 각자 database 분리, 장애·정합성 경계 재현
3. `inventory_location_stock` 불변식: `initial_capacity = available + reserved + claimed`
   - guarded SQL update와 DB CHECK constraint 양쪽 음수·초과 예약 차단
4. Reserve 멱등 키: `(fulfillment_location_id, idempotency_key)`
   - 동일 key·동일 order/items: 기존 reservation 반환
   - facts 변경 재사용: conflict
   - 여러 SKU 중 하나 부족: header, item, 모든 stock update의 동일 local transaction rollback
5. Compensation 선도착 허용
   - `POST /reservations/cancel`: 같은 idempotency key와 order id로 `CANCELLED` tombstone 기록
   - 뒤늦은 reserve: `RESERVATION_CANCELLED` 거절
   - 기존 예약 존재 시: row lock 아래 stock release
   - Order-side coordinator의 계약 사용, durable orchestration과 recovery policy는 [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md) 기록
6. Claim·release 직렬화
   - reservation row lock과 `RESERVED` 조건부 transition
   - claim/release 경합: terminal state 1건만 적용
   - 2분 TTL: 로컬 검증용 기본값
   - 만료 sweep: bounded batch와 `SKIP LOCKED` 사용, 다음 poll에서 잠긴 row 재시도
7. `/internal/v1/**` API 보호
   - 32자 이상 service token의 constant-time 비교
   - Compose host port: loopback 전용 bind
   - 운영 배포: secret manager와 TLS/mTLS ingress 보강
   - 로컬 token: 운영 credential 용도 배제
8. Inventory service 자체 범위
   - message broker, Saga framework 추가 0건
   - Order-side durable workflow, partial compensation, restart recovery: [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md) 구현·기록
   - feature flag 활성 시 Buyer checkout 연결
     - 원격 reservation과 PayPal authorization/capture/claim 흐름
   - 전체 Buyer 10,000-session/60-minute와 2×/4× workload, production SLO: `추가 검증`(별도 workload)
   - Broker 비교 시점: 외부 consumer fan-out, event replay, 측정된 DB polling 병목 발생
9. 저장소 추적 범위
   - coordinator 부하 scenario(`load-tests/distributed-coordinator.js`)
   - Compose 정의(`load-tests/compose-inventory-location.yaml`)
   - fault-injection fixture, 원본 실행 결과, service token: git-ignore 로컬 산출물 디렉터리 `distributed-fulfillment/`
   - GitHub 기록 범위: production code, functional regression test
   - 함께 기록: 측정 조건, 결과, 한계

## 대안과 trade-off

| 대안 | 선택 또는 제외 근거 |
|---|---|
| 기존 modular monolith와 공유 PostgreSQL 유지 | Stage 1/2 충분, 기준선 재사용. 독립 DB 장애·응답 유실 미증명 |
| 같은 PostgreSQL 안 location schema 분리 | 코드 경계 가능. DB 장애, connection pool, resource pressure 미분리 |
| 별도 service/DB와 row-level guarded update | location process·DB 장애 실재현, DB invariant로 경쟁 승자 증명. 선택 |
| cache GET/DECR 재고 예약 | read와 decrement 경쟁으로 oversell 가능. 단일 guarded update 기준 |
| Seata TCC 즉시 도입 | 단일 location의 로컬 reserve/claim/release 상태에 명시적 DB 전이 채택 |

## 실패 시나리오와 검증 결과

- `InventoryReservationIntegrationTest`(inventory-location PostgreSQL integration suite)
  - 검증: 응답 미수신 caller의 같은 key 재시도, multi-line 중간 stock 부족 rollback
  - 검증: 100개 동시 last-unit 경쟁, claim-vs-release, expiry-vs-late-claim, token 누락
  - 건수: 작성 당시 9건, restore 검증 추가한 2026-11-23 no-cache 실행 13건 전건 통과
- two-location local smoke run: 같은 SKU capacity 1을 A/B 각각 생성, A에만 reservation 전송
  - 관측: A `available 0 / reserved 1`, B `available 1 / reserved 0`
  - DB도 별도 container
- Toxiproxy local-only run: DB commit 뒤 downstream 첫 응답 실제 절단(`curl` status 000)
  - 같은 idempotency key retry: `replayed=true`와 기존 reservation ID 반환
  - stock: `available 0 / reserved 1 / claimed 0`으로 1회만 이동
- 단일 location k6 100-VU/100-iteration hot-key run(1회)
  - 결과: 예약 성공 1, stock conflict 99, HTTP failure 0
  - 지연: p95 54.29 ms, p99 56.38 ms
  - 성격: correctness burst test, sustained capacity 값 아님
- 단일 location sustained 1,000 request/s × 30초 run(1회)
  - 결과: reservation 완료 24,649, dropped iteration 5,352
  - HTTP failure 0, p95 1.77 s, p99 1.90 s
  - 관측 처리량 776/s: 완료 건수 ÷ k6 전체 실행 시간(24,649 ÷ 776 ≈ 31.8초 역산)
  - dropped iteration: k6의 가용 VU 미탐색으로 미시작, server 오류 아님. k6 최대 1,000 VU 도달
  - 판정: 안전성 유지, 해당 로컬 조건의 1,000/s 목표 미달성
  - 다음 단계: hot-row contention, pool wait, client VU ceiling 분해 후 동일 조건 재측정
- 두 independent location DB 분배 run(같은 1,000/s × 30초, 1회)
  - 결과: reservation 완료 30,001(약 1,000/s)
  - 산술: 30,001 ÷ 30초
  - dropped 0, HTTP failure 0, p95 1.20 ms, p99 2.50 ms
  - 완료 건 배분: A 14,998 / B 15,003
  - 합계: 30,001
  - 성격: 1회 로컬 비교, scale-out 방향성만 제시
  - 한계: 단일 run과의 p95 차이(1.77 s 대 1.20 ms)는 실행 순서와 VM cache 상태 미통제 관측
- 측정 환경: macOS host Docker Linux VM 8 vCPU/약 12.6 GiB, JDK 25, PostgreSQL 18.6
  - Temurin 25 JRE, k6 2.3.0, location별 Hikari pool 20
  - 각 profile: 1회 탐색 실험, 반복·오차범위 0건으로 운영 성능 주장 배제
- 전체 방법과 산술 가정: [EXP-053](../../03-experiments/EXP-053-inventory-location-failure-load.md)
  - 로컬 scenario source: GitHub 미게시

## 검증 상태

- 통합 시험: `측정`(13건 전건 통과, 2026-11-23 no-cache)
- Toxiproxy 멱등 재시도: `측정`(status 000 절단, `replayed=true`, 재고 1회 이동)
- 단일 location 1,000/s: `측정`(24,649 완료, 776/s, p95 1.77 s)
- 두 location 분배: `측정`(30,001 완료, p95 1.20 ms, 1회)
- 반복, 오차범위, 운영 SLO: `설계상 제외`(1회 탐색, 운영 성능 주장 배제)
- 10,000-session buyer workload: `추가 검증`(별도 workload)

## 재검토 조건

- location 분산 입력의 p95/p99와 dropped iteration 개선 실패 시
  - 분리 측정 대상: stock update, pool sizing, client VU ceiling
  - 대안 검토: hot-SKU admission/bucketing
- 2,000 due reservation/s 목표의 bounded sweep 미충족 시
  - 조정 대상: expiry batch, worker replica 수, row-lock duration
  - 조정 후 PostgreSQL 통합 테스트 확인
- Buyer checkout, payment, coordinator 연결(feature flag 활성)의 end-to-end 근거
  - 범위: EXP-053 소규모 단일 실행뿐
  - 실행 규모: Buyer checkout 21회, PayPal Sandbox 경로 각 1회
  - 충족 주장 배제 대상: 전체 Buyer 10,000-session/60분, 2×/4× workload
  - 충족 주장 배제 대상: 장애 복구 혼합 end-to-end 실행, production SLO

## 참고 자료

- Flipkart Tech Blog, [When Good Locks Go Bad: Diagnosing a System Meltdown Under Load](https://blog.flipkart.tech/when-good-locks-go-bad-diagnosing-a-system-meltdown-under-load-0b168c363143) — queueing/fail-fast 교훈, lock contention 하 tail-latency 관찰 참고
- Alibaba Cloud, [How to Process Hot Spot Data in E-commerce Scenarios](https://www.alibabacloud.com/blog/how-to-process-hot-spot-data-in-e-commerce-scenarios_596491) — hotspot의 평균 분리 측정과 atomic stock change 요구 근거
- Apache Seata, [TCC Mode](https://seata.apache.org/docs/user/mode/tcc/) — branch transaction의 Try/Confirm/Cancel retry 의미 비교
  - Seata framework 도입 0건
