# EXP-043: PostgreSQL 연결이 transaction 도중 끊겨도 원장이 남는가

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**추적 이슈:** [#434](https://github.com/Neo1228/ATLAS/issues/434)

**상태:** 실측 완료 ,  로컬, PostgreSQL 18.6 컨테이너

## 실험 배경

- 기존 crash 테스트는 두 종류뿐 — Mockito spy 예외 주입(`PaymentWorkflowCrashWindowIntegrationTest`)과 PayPal 응답 유실
- **양쪽 모두 "commit 전 DB 연결 소멸 시 디스크 잔존물" 미제시**
- 이 질문의 중요성은 원장의 두 테이블 분리 — `settlement_journal`(분개 헤더)과 `settlement_entry`(차변, 대변 줄)의 별도 INSERT
- 연결의 중간 단절 시 **journal만 남고 entry 없는 "고아 분개"** 발생 가능, statement의 차변 합 ≠ 대변 합 분개 읽기
- 기존 문서(`docs/02-decisions/distributed-readiness.md`)와 EXP-017/042는 동시성과 PayPal 장애만 다루고 **DB 연결 손실**은 미포함

## 측정 대상

- Testcontainers PostgreSQL 18.6에서 진행 중 transaction 백엔드 PID를 **별도 커넥션**에서 `pg_terminate_backend(pid)`로 종료
- 무작위 타이밍이 아니라 INSERT 직후 같은 transaction 안 종료 요청 방식의 **경계 지정**
- 테스트: `atlas-application/src/test/java/com/atlas/settlement/SettlementDbFailureAtomicityIntegrationTest.java`

## 결과

| 시나리오 | 기대 | 실제 |
|---|---|---|
| transaction 중 백엔드 종료 (journal INSERT 후) | 행 0건 | journal 0, entry 0, 고아 0 |
| 연결 손실 후 같은 attempt 로 재시도 | 정확히 1건 | journal 1건 |
| 지급 확정 중 백엔드 종료 | 상태 전이도 분개도 rollback | state `SENT` 유지, entry 수 불변 |
| 위 실패 후 확정 재시도 | 1회만 분개 | state `CONFIRMED`, entry +2 |
| 확정 반복 호출(3회) | 지급 1건 = journal 1건 | journal 1건, 차변 합 = 대변 합 |

결과: 4 tests / 0 failures

## 증명 범위

### 증명 항목

- PostgreSQL의 연결 단절 uncommitted transaction rollback → **journal과 entry의 동시 존재 또는 동시 부재**
- 지급 상태 전이와 확정 분개의 동일 transaction 시 전이만 commit되고 분개 없는 상태 미발생, "지급은 CONFIRMED인데 잔액은 그대로" 이중 지급 경로 차단
- 연결 손실 후 재시도의 unique 제약 중복 분개 방지

### 미증명 항목

- **COMMIT 명령의 서버 도달 후 클라이언트 응답 미수신 경우는 이 테스트 범위 밖**
- 해당 경우 서버는 이미 commit이라 rollback 미적용, 애플리케이션은 실패로 보지만 데이터는 잔존
- 이 경계의 **구조적 증명 불가** 사유 세 가지
  1. 클라이언트의 서버 commit 여부 미인지(2단계 커밋 없이는 원리적 불가)
  2. 해당 경우 안전의 담당은 rollback이 아니라 **재시도 멱등성**
  3. 이 테스트의 검증 범위는 멱등성의 절반(unique 제약 + insertIfAbsent 중복 방지), 나머지 절반(provider 측 중복 capture 방지)은 고정 request-id로 기존 대응

- 즉 이 테스트의 증명 대상은 **"고아 분개 미발생" 원자성**, **"commit 성공 후 응답 유실"의 정확한 복구**는 미증명
- 후자는 at-least-once 전제 멱등 재시도 설계로 흡수

## 부수 확인

`settlement_entry.seller_id`는 V52 추가 컬럼. 이 컬럼 공백 시 `sellerBalance`의 해당 entry 무귀속으로 **지급 가능 잔액 0 표시**. 테스트 fixture 작성 중 확인한 사실이며 실제 코드(`insertEntries`)는 항상 sellerId를 넘기므로 운영 경로 무영향

## 근거 보강

- 주장: 연결 단절 시 미커밋 transaction의 rollback으로 `settlement_journal`과 `settlement_entry`의 동시 존재 또는 동시 부재, 고아 분개 0건; - 측정 환경/표본: Testcontainers PostgreSQL 18.6 단일 노드, `pg_terminate_backend`로 경계 지정, 4 tests / 0 failures, 반복 횟수 / RPS 측정 0건; - 가정: 서버 측 백엔드 종료 = 클라이언트 관점 연결 손실과 동일한 rollback 경로, `COMMIT` 서버 도달 후 응답 유실은 범위 밖; - 공식/재계산: 용량 공식 미해당(처리량 아닌 원자성 검증); 경계는 journal INSERT 직후 1회, 확정 반복 3회 호출 시 journal 1건 / entry +2건; - 신뢰도/한계: 실측(4 테스트), 단일 노드 / 로컬 한정, 네트워크 파티션 / 복제 지연 / failover / `reset_peer` 미포함; - 연결: at-least-once 전제의 멱등 재시도 흡수는 [external-capacity-review](../02-decisions/external-capacity-review.md) §4.2 재시도, 트랜잭션 비용은 [capacity-model](../02-decisions/capacity-model.md) §6; ## 한계

- 로컬 Testcontainers 단일 노드, 네트워크 파티션, 복제 지연, failover는 미포함
- `pg_terminate_backend`는 서버 측 종료, 클라이언트 소켓만 끊기는 경우(`reset_peer`)는 Toxiproxy 필요하며 이 실험에서는 미포함
- 이 실험의 Toxiproxy 도입 근거는 배제(`pg_terminate_backend`의 동일 질문 답변 가능성 확인) → **별도 프록시 인프라 없이 결정적 테스트 가능**

## 검증 상태

- 측정: Testcontainers PostgreSQL 18.6 단일 노드, 경계 4 test / 0 failures, journal 0, entry 0, 고아 0
- 계산: 확정 반복 3회 journal 1건과 entry +2건, 재시도 journal 1건
- 가정: 서버 측 백엔드 종료 = 클라이언트 연결 손실과 같은 rollback 경로
- 설계상 제외: COMMIT 서버 도달 후 응답 유실, 네트워크 파티션, 복제 지연, failover, `reset_peer`
- 추가 검증: [#434](https://github.com/Neo1228/ATLAS/issues/434), `reset_peer`는 Toxiproxy 도입 뒤 별도 실험
