# ADR-0053: 공유 캐시, 브로커, 외부 락 도입 gate

- 상태: Accepted — 조사 기록, 즉시 도입 보류
- 날짜: 2026-11-20
- 관련 결정: [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md), [ADR-0046](ADR-0046-order-payment-transactional-outbox.md), [ADR-0051](ADR-0051-payment-fx-cache-single-flight.md)
- 관련 실험: [EXP-038](../../03-experiments/EXP-038-scale-out-limits-and-infra.md), [EXP-041](../../03-experiments/EXP-041-payment-external-fx-dependency.md), [EXP-042](../../03-experiments/EXP-042-db-concurrency-guard-audit.md), [EXP-043](../../03-experiments/EXP-043-settlement-db-failure-atomicity.md)
- [#434](https://github.com/Neo1228/ATLAS/issues/434), [D-122](../../00-governance/decision-log.md#d-122)

## 배경

"캐시, 메시지 큐, 분산 락 도입이 좋다"는 일반론은 이 저장소에서 반복 검토 대상. 결론은 항상 동일: **PostgreSQL이 이미 그 역할 수행, 측정된 병목 부재.**

판단은 개별 ADR에 분산. 새 요구마다 "그때 뭐라고 정했더라" 재탐색 필요. 이 ADR은 세 후보를 한 곳에 모아 **각 후보의 도입 임계값과 기각 이유 명시**

원칙: **측정되지 않은 병목을 위한 인프라 추가 배제.** 인프라는 장애 지점과 운영 부담 증가. 그 비용은 측정된 이득으로만 정당화

## 판정 요약

| 후보 | 판정 | 기각/보류 근거 | 도입 임계값 |
| --- | --- | --- | --- |
| 공유 캐시(Redis) | **보류** | 측정된 읽기 핫 경로 부재. FX 캐시는 이미 초당 0.033회 수준 | 검증된 ECOS quota 의 80% 도달 또는 429 발생 |
| 메시지 브로커(Kafka/RabbitMQ) | **현 요구 기준 기각** | `SKIP LOCKED` lease 큐 안전. broker의 dual-write 해결 부재 | 가장 오래된 due job 이 15분간 60초 초과 + 큐가 원인 |
| 외부 분산 락(Redis/etcd) | **기각** | DB row lock, 조건부 UPDATE, 멱등성의 정확성 방어. advisory 락은 PSP 범위 밖 | 2대 이상에서 same-owner 대기가 latency 예산 초과 + 커넥션 점유 악화 |

---

## 1. 공유 캐시 (Redis) — 보류

### 캐시로 해결하려 했던 것

FX 고시 캐시는 **프로세스 로컬**(`CachingExchangeRateProvider`). replica 3대 시 TTL 만료마다 최대 3회 외부 호출, 공유 캐시 도입 시 배수 1로 감소

### 측정된 것

`CachingExchangeRateProvider`: 60초 TTL, 10분 max-stale, `volatile` 필드, 로컬 `ReentrantLock` 단일 비행(`CachingExchangeRateProvider.java:28-55,61-85`)

EXP-041 실측:

- 캐시 도입 전: 결제 3건 → 최소 3회 호출, 환율 변환 5건 5회
- 캐시 도입 후: warm 상태 결제 3건 → **0회**
- replica 2대 cold TTL window: **각 1회 = 총 2회**

즉 **측정된 60초 window 2회**, 단순 평균 **약 0.033회/초**. 저부하 테스트 조건, API quota와 고부하 거동은 `추가 검증`(EXP-041:169-175)

### 왜 지금 도입하지 않나

**공유 캐시가 고칠 측정된 읽기 핫 경로 부재.**

EXP-038: 목록/검색/상세 p95 13/9/6 ms(각 2,400 요청, 드롭 0). 고부하 실패 원인은 **Hikari 커넥션 풀 대기**, 특정 읽기 쿼리 열과 무관(`EXP-038:33-47,132-146`)

환율 캐시는 **초당 0.033회** 절감을 위한 Redis, 네트워크 홉, 장애 지점, 운영 부담 추가. 투자 대비 이득은 `계산`(절감 0.033회/초 대 인프라 비용)

**환불은 캐시 미사용.** 저장 스냅샷만 조회(`ADR-0051:27-30`). 환불 경로에 공유 캐시 개입 여지 부재. 결제 시작 경로만 대상, 그 경로 외부 호출은 이미 초당 0.033회

### 캐시를 도입한다면

- 고시값 + fetch 시각 공유 키, TTL·stale 정책 기존 동일 유지
- replica 간 동시 refresh 억제(coordination 또는 부정 캐시)
- **결제 attempt 불변 스냅샷은 공유 캐시 대체 배제** — 확정 결제 금액 정본은 스냅샷

### 캐시 도입 임계값

> 검증된 ECOS quota **80%** 도달 또는 quota 기인 **429 발생** 시 도입 재검토

80% 여유는 이 저장소 기존 기준이 아니라 **제안 가드**. 현재 quota와 운영 호출률 미상이므로 **이 임계값의 현시점 평가 불가**. EXP-041 `http.client.requests` 측정 방식 그대로 사용

---

## 2. 메시지 브로커 (Kafka/RabbitMQ) — 현 요구 기준 기각

### 브로커로 해결하려 했던 것

PostgreSQL 폴링, 큐 경합 감소 또는 독립 consumer fan-out

### 이미 있는 것

- 결제 복구: `payment_recovery_job`, bounded `FOR UPDATE SKIP LOCKED` claim, lease token/worker 폴링/메트릭(`PaymentRecoveryRepository.java:181-194`; `PaymentRecoveryScheduler.java:103-151`)
- PayPal webhook 재시도: PostgreSQL lease 큐, 1행 `SKIP LOCKED`, 60초 lease, 최대 8회(`PayPalWebhookRetryRepository.java:16-18,88-123`)

ADR-0038: broker의 multi-consumer routing 장점 인정, **DB/broker dual-write 문제 해결 부재**(`ADR-0038:61-73`)

ADR-0046: broker 이전 전 **큐 적체, DB 경합 증거** 요구, replica 확장에서도 안전한 claim 명시(`ADR-0046:26,43-47`)

### 실제로 없는 능력

현재 부재 능력: **독립 subscriber offset 기반 범용 event stream/fan-out**. 현재 두 큐는 **work-item 큐** — 작업 1건의 worker 1개 처리 단위

**해당 능력이 필요한 consumer 요구 부재.** 존재 시 성능이 아닌 기능 요구이므로 별도 정당화 대상

### 브로커를 도입한다면

dual-write 회피 필수. **transactional outbox 또는 CDC relay**로 DB commit과 발행을 원자 묶음. idempotent consumer, 재시도, DLQ, 운영자 처리를 함께 설계

Kafka(retained partitioned replay)와 RabbitMQ(routing) 선택은 **replay 의미 요구**가 결정

### 브로커 도입 임계값

> 가장 오래된 due job 나이 **15분간 60초 초과**. 원인이 worker/provider 처리량이 아닌 **PostgreSQL 큐 폴링/락**으로 측정 시 재검토

60초는 현재 lease 길이 기준 **검토 트리거**, 기존 복구 SLO와 무관. ADR-0046 요구 큐 나이 측정은 대표 부하에서 미수행

---

## 3. 외부 분산 락 (Redis/etcd) — 기각

### 외부 락으로 해결하려 했던 것

`OwnerLockRegistry` JVM 로컬(`OwnerLockRegistry.java:8-29`). replica 2대의 같은 주문 동시 결제 제출 시 두 스레드 병렬 진행(`OrderServiceImpl.java:63,595-596`, `PaymentServiceImpl.java:44,1032`)

### 왜 정확성 문제가 아닌가

EXP-042 실측:

| 경로 | 결과 |
| --- | --- |
| 동시 결제 제출 4건 | attempt **1개**, create-order **1회** |
| 동시 전액 환불 4건 | 환불 합계 **17,200원 = 정확히 1건** |

DB 방어선 실제 작동: order/payment row lock, `PESSIMISTIC_WRITE`, refund advisory transaction lock(`OrderRepository.java:27-28`; `PaymentAttemptRepository.java:40-53`; `PaymentRefundRepository.java:40-42`)

로컬 락 무효 시 잔여 영향은 **중복 provider 호출과 락 대기**. provider 호출은 고정 request-id 멱등이므로 금전 사고와 무관

### 외부 락이 advisory 락을 이기는 유일한 조건

**측정된 same-owner 대기의 사용자 지연 또는 커넥션 풀 문제 유발**. 해당 락의 **DB transaction 시작 전** 획득 또는 **transaction 경유** PSP 호출 구간 포장 조건

중요 구조적 사실: **advisory transaction lock은 PSP 네트워크 호출 포장 불가**. 포장 시 transaction과 커넥션을 호출 내내 유지

현재 주문 코드는 **의도적으로 provider를 DB transaction 밖에서** 호출(`OrderServiceImpl.java:171-197`; `ADR-0046:8-14`)

이 설계 역행 기반 외부 락 도입은 개악

### 외부 락을 도입한다면

- DB transaction **전** lease 기반 락 획득
- 만료, 갱신, **stale holder commit 차단 fencing token**
- DB row lock, 조건부 UPDATE, provider 멱등성 **그대로 유지** (외부 락은 정확성 방어가 아닌 대기 감소 장치)

### 외부 락 도입 임계값

> 2대 이상 same-owner 경합 측정. advisory/DB 락 대기의 해당 경로 latency 예산 초과와 **커넥션 풀 점유 악화 유발** 확인. A/B 실험의 외부 락 SLO 회복과 커넥션 점유 감소 시

**현재 확인 불가:** owner-lock 대기 메트릭, 경로별 수치 SLO, 다중 replica 경합 측정 결과 모두 부재. `distributed-readiness.md:54-58,131-133`도 같은 이유로 "경합 우선 측정" 명시

---

## 이 ADR 이 답하지 않는 것

- **quota, 운영 호출률**: `운영 게이트`, ECOS quota 확인 전 임계값 1의 평가 불가
- **복구 큐 나이**: `추가 검증`, ADR-0046 요구 측정 미수행(EXP-038)
- **다중 replica same-owner 경합**: `추가 검증`, EXP-042 단일 replica 조건
- **DB 연결/commit 결과**
  - EXP-043 `pg_terminate_backend`: settlement application transaction rollback 원자성 검증
  - EXP-050 probe: COMMIT ack 지연/upstream pre-commit reset 구분, idempotent replay 검증
  - 둘은 서비스 경계와 transport 경계의 별도 근거, Toxiproxy는 test-only(D-122)

## 결과

프로덕션 runtime 인프라 미추가. Redis, 메시지 브로커, 외부 락 도입 임계값은 여전히 미충족. 개별 후보는 이 문서 수치 기준 충족 실측 시에만 재검토

## 로컬 전용 Toxiproxy

- 적용 범위: opt-in `load-tests/compose.toxiproxy.yaml`, test-only Testcontainers integration test
- Compose overlay: 격리 project/network에 Postgres, Mailpit, Toxiproxy 기동
- Compose host port: loopback 한정 binding
- Testcontainers: test 종료 시 소멸하는 별도 ephemeral network
- `run-local.sh`: 종료 시 Compose stack, volume, 임시 비밀 파일 제거
- PayPal nonstandard port: 기본 거부, 명시적 `ATLAS_PAYPAL_LOCAL_PROXY_ENABLED`와 JVM loopback-only DNS 확인 동시 충족 시 허용
- 기본 `compose.yaml`, application runtime, production deployment: Toxiproxy 의존성 부재

EXP-050 실측:

- 실제 PayPal Sandbox TLS(인증서 검증 유지), capture-only loopback route: [EXP-050](../../03-experiments/EXP-050-toxiproxy-postgres-fault-probe.md)
- Fault-free capture 예열 후 latency 12초 주입: provider capture 완료, ATLAS 미반영 3/3 확인
- recovery worker: 중복 capture 없이 3/3 자동 수렴
- `reset_peer` 표본: callback 시 provider capture 부재로 post-commit reset 근거 해석 배제
- OAuth/order GET/authorization 경로: capture proxy 분리, TLS 검증 유지
- Database proxy test: JDBC transaction commit ack 불명확성/rollback 검증
- Database proxy 적용 범위: settlement service 동작과 무관(EXP-043)
- 이 local/test-only 도구 채택: Redis, broker, 분산 lock의 production 도입과 무관

## 검증 상태

- 근거 위치: `EXP-041:169-175`

- FX 캐시 호출률: `측정`, EXP-041 60초 window 2회, 저부하
- 부하 한계 / 커넥션 포화: `측정`, EXP-038 p95 13/9/6 ms(각 2,400 요청)
- 정확성 방어: `측정`, EXP-042 동시 제출 4건 attempt 1개, 환불 합계 정확히 1건
- quota / 운영 호출률: `운영 게이트`, ECOS quota 확인 전 임계값 평가 불가
- 복구 큐 나이와 다중 replica 경합: `추가 검증`, EXP-038, EXP-042 단일 조건
