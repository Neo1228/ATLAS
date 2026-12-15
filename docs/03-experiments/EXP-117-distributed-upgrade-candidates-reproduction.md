# EXP-117: 분산 배포 잔여 후보 재현 판정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 상태: ✓ 완료
- 사전 등록: 가설·반증 조건을 첫 측정 전 커밋(2026-11-27 23:46)
- 결과 F1: 채택(V12, ADR-0106)
- 결과 G1: 재현 2건, [#730](https://github.com/Neo1228/ATLAS/issues/730) 이관
- 결과 C4: 동기 정족수 복제 결정(가정), [#731](https://github.com/Neo1228/ATLAS/issues/731)
- 결과 F2/F3/E3: 기각, 재검토 조건은 아래 표
- 날짜: 2026-11-27
- 관련: [#729](https://github.com/Neo1228/ATLAS/issues/729)
- 관련: [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0047](../02-decisions/adr/ADR-0047-abandoned-approval-deadline.md)
- 관련: [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0072](../02-decisions/adr/ADR-0072-infrastructure-inventory-and-assumptions.md), [ADR-0077](../02-decisions/adr/ADR-0077-keep-reorder-idempotency-records.md)
- 관련: [EXP-064](EXP-064-location-fault-convergence.md), [EXP-083](EXP-083-reorder-idempotency-retention.md), [EXP-086](EXP-086-admission-k-ttl-and-authorize-window.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | - |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Reproduction judgment; no load run |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 배포 전제

- 판단 기준: 단일 서버 아님
- 후보별 결과의 전제 의존: 아래 표에 별도 표기

| 기호 | 전제 |
|---|---|
| P-N | load balancer 뒤 app 여러 개, 같은 PostgreSQL |
| P-K | rolling 배포, 강제 종료(`kill -9`, OOM) 시 처리 중 작업 폐기 |
| P-F | DB primary failover, streaming replica |
| P-L | app, location DB, PayPal 사이 지연·분할 |

## 후보와 문제 요약 (코드 읽기)

| 후보 | 문제 요약 | 기대 전제 |
|---|---|---|
| F1 | 기본 backoff 2배, 2분 장애에도 미확정 결제 다수 `NEEDS_REVIEW` | P-L, P-K |
| F2 | 비동기 failover 손실 커밋 뒤 PayPal 호출 결과, ATLAS에 흔적 0 | P-F |
| F3 | reorder 멱등 기록 영구 보존 결정, 100만 행 이하만 측정 | 미해당 |
| G1 | lease 만료 coordinator의 늦은 location 쓰기, fencing token 부재 | P-N, P-L, P-K |
| C4 | 비동기 복제 primary 확인 커밋, failover 뒤 소실 가능 | P-F |
| E3 | relay가 `pg_snapshot_xmin` 아래만 읽음, 긴 xid 트랜잭션이 전달 정지 | P-N |

- F1 상세: `max-attempts 8`, `base-backoff PT1S`, `max-backoff PT15M`, `max-age PT24H`
  - 8회 소진까지 약 1~2분
  - ADR-0038의 "15분 상한, 24시간 window" 도달 전에 PayPal 장애·분할 2분 초과 시 미확정 결제 전부 `NEEDS_REVIEW`(수동)
- F2 상세: 시도 커밋 소실 뒤 PayPal 호출 결과는 PayPal 기록과 대조해야만 확인
- F3 상세: 공유 DB 키라 인스턴스 수와 무관
- G1 상세: fencing token 부재로 새 coordinator 결정과 어긋날 여지
- C4 상세: primary가 확인한 커밋도 failover 뒤 소실 여지
- E3 상세: CDC(논리 복제)는 커밋 순서로 읽어 이 정지 부재
  - 다른 인스턴스 트랜잭션도 horizon을 잡음

## 가설과 반증 조건 (측정 전에 적음)

| 번호 | 가설 | 반증 조건 | 방법 |
|---|---|---|---|
| H1 | 기본값 8회 claim 뒤 `NEEDS_REVIEW`, 지연 합 < 300초 | 8번째 claim 뒤 `PENDING`, 지연 합 ≥ 300초 | 실제 worker, PayPal 503 stub, 통합 시험 |
| H2 | 버려진 claim도 `attempt_count` 사용, 8회에 `NEEDS_REVIEW` | 버려진 claim 8회 뒤 `NEEDS_REVIEW` 아님 | claim 후 결과 미기록, lease 만료 |
| H3 | V12와 `max-attempts` 상향으로 (a) window 전 `NEEDS_REVIEW` 부재, (b) 버려진 8회 정지 | (a)/(b) 중 하나 어긋남 | 같은 시험, 수정 전 실패, 수정 뒤 통과, 변이 |
| H4 | 비동기 복제, 확인 커밋 N건이 승격 뒤 모두 소실 | 손실 < N, 또는 5회 모두 0 | PostgreSQL 18 컨테이너 2개, 커밋 번호 대조 |
| H5 | 동기 `*`, 손실 0, standby 단절 시 확인 정지 | sync 손실 ≥ 1, 단절 중 확인 | 같은 구성, `pgbench`, 측정 잠금 |
| H6 | 손실 구간 시도는 PayPal에만 존재, 대사는 `UNMATCHED` | 호출 뒤 커밋, 또는 `UNMATCHED` 미분류 | 코드 읽기, 기존 대사 시험 재실행 |
| H7 | 늦은 location 쓰기, 상태 기계와 tombstone의 거절·수렴 | 불일치 ≥ 1건 | PostgreSQL 통합 시험, 늦은 도착 재현 |
| H8 | xid 트랜잭션 T초, 이벤트 지연 약 T초 | 지연이 T와 무관 | PostgreSQL 컨테이너, relay 질의 실행 |
| H9 | 1,000만 행 행당 크기 ±15%, 키 조회 버퍼 ≤ 5 | 범위 이탈 | 합성 데이터, `EXPLAIN (ANALYZE, BUFFERS)` |

- H1 상세: 8회 소진까지 약 1~2분, ADR-0038의 15분 상한·24시간 window 도달 전 PayPal 장애와 분할 2분 초과 시 미확정 결제 전부 `NEEDS_REVIEW`(수동)
- H1 상세: 미확정 결제의 수동 전환 경로
- H1 방법: 시간은 `available_at`을 당겨 건너뛰고 기록된 지연 값 합산
- H2 상세: `max-attempts`만 키우는 수정은 독이 든 job(poison job)이 인스턴스를 죽이는 횟수도 함께 확대
- H3 상세: 결과를 기록한 재시도에는 window(`max-age`)이 먼저 묶이도록 `max-attempts` 기본값 상향
- H4 상세: standby 단절 중 확인된 커밋 N건은 N건 모두 소실
- H5 상세: 커밋 지연 비율(sync/async)은 같은 세션 3회 이상 측정
- H6 상세: 결제 시도와 복구 job은 PayPal 호출 전에 커밋(ADR-0038)
- H7 상세: coordinator 둘(같은 DB, 각자 lease), lease보다 긴 location 지연
- H8 상세: app 세션은 `statement_timeout 30초`, `idle_in_transaction_session_timeout 60초`로 제한
- H9 상세: 100만 행 측정값(typical 약 310 B, EXP-083) 대비 ±15%

## 판정 규칙 (측정 전에 적음)

- 채택: 가설이 문제를 재현(H1/H2/H4/H7 중 해당)하고 수정 효과를 같은 방법으로 측정(H3/H5)
- 채택 조건: 코드, 시험, 변이
- 채택 조건: 되돌리기, 운영 가이드
- 기각: 재현 실패 또는 수정 효과 측정 불가 시 증거와 수치 재검토 조건 기록
- C4: 가용성(쓰기 정지)과 RPO의 교환이라 재현·측정되더라도 배포 구성 결정은 사용자에게 근거와 선택지로 질의
- C4 범위: app 코드가 그 결정에 기대는 부분만 이 실험에서 결정
- 시간 값(H5 지연 비율): 측정 잠금 아래에서만 재고, 결론은 건수와 불변식

## 추가 사전 등록 (F1 뒤 PayPal 부하)

- 배경: F1로 복구가 약 2분이 아니라 24시간 동안 PayPal 재호출
- 측정 대상: 그 부하

| 번호 | 가설 | 반증 조건 | 방법 |
|---|---|---|---|
| H10 | 1,000건·worker 3개, 1초 칸 호출률 ≤ 30회/초, 20분 뒤 최댓값 ≤ 평균 × 3 | 어느 칸이든 30회/초 초과, 또는 20분 뒤 최댓값 > 평균 × 3 | 통합 하네스(미커밋), 시간 축 12배 압축 |

- H10 상한식: worker 수 × batch / poll 간격 × job당 호출 수 = 3 × 10 / 1초 × 1 = 30회/초
- H10 압축
  - backoff 1초→83 ms
  - 상한 15분→75초
  - poll 1초→83 ms
  - lease 60초→5초
  - 장애 1시간→300초
  - window 24시간→2시간
- H10 측정: 호출률은 압축 시간 칸 수를 12로 나눠 가상 1초 칸으로 환산, 회복 뒤 `PENDING` 탈출 시간도 측정
- 판정: 반증 시 V12 또는 코드 수정과 시험, 지지 시 기존 지터 유지와 상한 식·수치 운영 가이드 기록
- 측정 조건: 측정 잠금 아래

## 추가 사전 등록 2 (C4 결정 뒤 앱 자신의 취소)

| 번호 | 가설 | 반증 조건 | 방법 |
|---|---|---|---|
| H11 | (i) COMMIT 대기 미종료, (ii) 시간 제한 쓰기 성공 후 소실, (iii) `socketTimeout` 예외만 | (i) 확인 커밋 소실, 또는 (iii) 성공 보고 | PostgreSQL 18 primary + standby 2, 각 3회 |

- H11 구성: `ANY 1 (s1, s2)`, standby 2대 단절, PgJDBC 42.7.14
- H11 앱 URL: `statement_timeout=30000`, `lock_timeout`, `idle_in_transaction_session_timeout`, `autoCommit=false` 뒤 `commit()`
- H11 확인: JDBC 호출이 예외 없이 반환
- 판정: (i), (iii) 지지·(ii)만 재현 시 쓰기 경로의 질의 시간 제한과 트랜잭션 시간 제한 코드 집계
- 판정 부재 시: (c) 알려진 틈 문서화, 부재를 시험으로 고정
- 판정 반증 시: (a) COMMIT 경로 시간 제한 면제와 (b) 경고 감지 비교

## 결과

- 측정 시점: 사전 등록 커밋(`docs(experiments): EXP-117 가설과 반증 조건을 측정 전에 등록한다`, 2026-11-27 23:46) 뒤
- 재실행 표기: F1·F2 절 시험은 작성자 직접 실행
- 재실행 표기: G1, E3, F3, C4 절 수치는 하위 에이전트 실행·보고 및 작성자 재실행 0
- 원자료: 저장소 밖

### F1: 결제 복구 재시도 예산 (H1·H2·H3)

- 방법: `PaymentRecoveryRetryBudgetIntegrationTest`
- 스택: PostgreSQL 18.6(Testcontainers), 실제 `PaymentRecoveryScheduler`, PayPal stub(`create-order` 503)
- 설정: main `application.yml`을 파일로 읽어 자리표시자 기본값으로 푼 운영 기본값
  - 시험 classpath의 `application.yml`이 main 파일을 가리기 때문
- 시간: 대기 0
  - worker 기록 재예약 지연(`available_at - CURRENT_TIMESTAMP`)만큼 `available_at`, `retry_window_started_at`, `first_enqueued_at`을 과거로 이동
  - window 판정은 운영 SQL이 DB 시각으로 계산
  - 가상 시각 = 기록 지연 합, 운영에서는 initial delay 30초 추가
- 강제 종료: claim만 하고 결과 미기록, `lease_until`을 과거로 이동

수정 전(`origin/main` 57e6ccd7에 시험 사본만 넣은 별도 worktree, 5회):

| 회차 | H1 claim 수 | H1 가상 시각(초) | H1 최종 | H2 버려진 claim 수 | H2 최종 |
|---|---|---|---|---|---|
| 1 | 8 | 83.1 | `NEEDS_REVIEW`(`PROVIDER_RESULT_UNRESOLVED`) | 8 | `NEEDS_REVIEW`(`MAX_ATTEMPTS`) |
| 2 | 8 | 116.1 | 동일 | 8 | 동일 |
| 3 | 8 | 101.0 | 동일 | 8 | 동일 |
| 4 | 8 | 97.0 | 동일 | 8 | 동일 |
| 5 | 8 | 99.0 | 동일 | 8 | 동일 |

- H1 지지: 8번째 claim에서 `NEEDS_REVIEW`, 지연 합 83.1~116.1초(< 300초)
- H1 이론 범위: 63.5~127초, 지연은 `[지수값/2, 지수값)` 균등
- H1 미사용 기본값: `max-backoff PT15M`(지수값 15분 도달은 11번째 시도), `max-age PT24H`
- H2 지지: 버려진 claim도 `attempt_count`를 써서 8번째에서 정지
- H2 보호: `max-attempts`에 묶여 한도만 올리면 함께 소실

수정(V12 `abandoned_claim_count`, `max-attempts` 202, `max-abandoned-claims` 8):

| 시험 | 결과 |
|---|---|
| 6시간 장애 뒤 회복 | 6시간 `PENDING`, 회복 뒤 같은 Request-Id 주문 생성·결제 `AUTHORIZATION_PENDING` |
| 3일 장애 | window에서 `NEEDS_REVIEW`(`RECOVERY_WINDOW_EXPIRED`) |
| claim마다 강제 종료 | 버려진 claim 8회에서 `NEEDS_REVIEW`(`ABANDONED_CLAIMS`), PayPal 호출은 처음 제출 1회, 운영자 requeue 뒤 두 계수 0 |
| 기록된 재시도 1시간 뒤 강제 종료 1회 | `PENDING` 유지, 다음 claim에서 `abandoned_claim_count = 1` |

- H3 지지: (a), (b) 모두
- 6시간 장애: 2회, claim 42와 41회, job `WAITING_FOR_BUYER`
- 6시간 장애 가상: 21,615초와 22,332초
- 3일 장애: 2회, claim 133과 140회 < 202
- 3일 장애 가상: 86,475초와 86,526초 ≥ 86,400초
- 202 유도: 재예약 지연은 지수값(1초부터 두 배, 15분 상한)의 절반 이상
- 202 유도: 10번째 시도까지 최솟값 합 511.5초, 11번째부터 최솟값 450초씩
- 202 유도: 시도 M회는 재예약 M−1번, 최솟값 합 511.5 + (M−11) × 450초
- 202 유도: window 86,400초 이상 최소 M = 202, 최솟값 합 86,461.5초
- 202 유도: 201회면 최솟값 합 86,011.5초
- 202 유도: window과 backoff 상한이 정한 값, `PaymentRecoverySchedulerTest.shippedMaxAttemptsIsTheSmallestCountWhoseMinimumBackoffReachesTheWindow`가 main `application.yml` 기본값으로 확인
- 두 방향 시험: 몇 분 장애가 더는 `NEEDS_REVIEW`로 미전환
  - 6시간 장애 시험, main 값 8 복원 시 8번째 claim에서 실패(변이 ①)
- 두 방향 시험: 독이 든 job은 버려진 claim 8회에서 정지(한도만 올린 구성은 변이 ②로 검출)
- 버려진 claim 수 전제: lease(60초) 안에 결과를 쓰지 못한 claim 집계
- 버려진 claim 원인: 강제 종료(P-K), 60초 초과 GC 정지, DB 분할(P-N, P-L)
- PayPal 시간 제한: 연결 2초, 읽기 10초(`atlas.payment.paypal.connect-timeout`, `read-timeout`, `PayPalRestClient`)
- 호출 4번 모두 시간 제한 시 약 48초로 lease 60초 안(코드 읽기, 측정 아님)
- 느린 worker 시험: 실행 완료

| 경우 | 결과 |
|---|---|
| A가 lease 상실, B가 재획득 후 503 재예약, A가 결과 기록 | 버려진 claim 1(1회 집계), `attempt_count` 2, 완료 0행, `available_at`·`last_error_code`는 B 값 |
| A가 lease 상실, 재획득 전 결과 기록 | 재예약 성공, 버려진 claim 0 |

- 변이 ⑥(재예약 lease 토큰 조건 제거): 시험 6건 중 첫 경우 1건 실패로 검출
- 한계: 같은 job에 60초 초과 정지·분할 8회 중첩 시 독이 든 job이 아니어도 `ABANDONED_CLAIMS` 정지
- 한계: 그때도 결과는 덮이지 않고 운영자 requeue가 같은 요청 ID로 재질의
- 한계: 7번째 버려진 claim 뒤 느린 worker가 PayPal 대기 중 sweep이 job을 넘기면 결과 기록 차단
- 한계: 다음 requeue에서 provider 조회로 수렴(설계상 제외: 실행 대신 SQL 읽기로 확인)
- 변이 확인: 각 변이를 넣고 이 시험 클래스 4건 실행
  - ① `max-attempts` 기본값 8(되돌리기) → 3건 실패
  - ② claim에서 버려진 claim 증가 제거 → 2건 실패
  - ③ sweep이 지금 만료된 lease 미집계 → 1건 실패
  - ④ claim마다 무조건 증가 → 4건 실패
  - ⑤ requeue가 버려진 claim 수를 0으로 미복원 → 1건 실패
  - 다섯 변이 모두 검출(⑥은 느린 worker 시험)
- 관련 시험(`com.atlas.payment.*`, `PaymentRecovery*`, `com.atlas.schema.*`, `RemoteReservationCheckoutIntegrationTest`): 통과
- 배포 전제: P-L(PayPal 장애·분할 2분 초과), P-K(강제 종료 claim 폐기)
- 인스턴스 수(P-N): 결과 불변
- claim은 `available_at`과 `SKIP LOCKED`를 따르므로 인스턴스 증가에도 job당 시도 간격 동일
- 한계: 가상 시계는 job 행 시각만 이동
- 한계: 실제 24시간 PayPal 응답, 인스턴스 재시작 빈도는 운영 게이트(실제 PayPal 자격·운영 재시작 로그 필요)
- 한계: 강제 종료는 lease 만료로 재현, 실제 `kill -9`는 설계상 제외(DB 관점 상태 동일: lease 토큰 잔존 만료)

### F1 뒤 PayPal 부하 (H10)

- 방법: 사전 등록대로
- 스택 worker: 실제 `PaymentRecoveryScheduler` 3개(같은 JVM, 각자 poll 스레드, batch 10)
- 스택 DB·stub: PostgreSQL 18.6, PayPal stub(장애 동안 `create-order` 503)
- 대상: 1,000건이 같은 순간 결과 불명(최악의 동기 출발)
- 시간 축: 12배 압축
  - 가상 1초 = 실제 83 ms
  - backoff 1초→83 ms
  - 상한 15분→75초
  - poll 1초→83 ms
  - lease 60초→5초
- 구간: 장애 가상 1시간, 회복 뒤 모든 job `PENDING` 탈출까지
- 호출 수: 가상 1초 칸마다 집계
- 첫 실행: load 4.9~8.0, 다른 에이전트의 잠금 없는 부하와 중첩 오염(아래 한계)
- 재실행: 같은 하네스를 잠금 아래 재실행(load 2.2~5.3)
- 판정: 깨끗한 재실행 값
- 하네스: 미커밋

| 구간(가상) | 깨끗한 재실행(load 2.2~5.3): 평균/초 | p99/초 | 최댓값/초 | 오염된 첫 실행: 평균 / 최댓값 |
|---|---|---|---|---|
| 장애 전체 0~60분(호출 합 13,483 / 13,259) | 3.75 | 15 | 18 | 3.68 / 18 |
| 장애 20~40분 | 1.90 | — | 14 | 2.27 / 13 |
| 장애 40~60분 | 1.40 | — | 9 | 1.51 / 8 |
| 회복 뒤 첫 5분(호출 합 495 / 445) | 1.65 | 6 | 6 | 1.48 / 6 |

- 회복 뒤 1,000건 `PENDING` 탈출: 가상 877초(오염 첫 실행 895초, 약 15분 = backoff 상한)
- 회복 순간 몰림: 0건(최댓값 6/초)
- 이유: job마다 다음 시도 시각이 이미 `[450초, 900초)`에 분산
- H10 상한 부분 지지: 모든 칸 ≤ 상한 30회/초(worker 3 × batch 10 ÷ poll 1초 × job당 호출 1), 두 실행 최댓값 18
- H10 동기화 부분 반증(깨끗한 재실행): 20~40분 최댓값/평균 14/1.90 = 7.4, 40~60분 9/1.40 = 6.4로 3배 초과
- 독립 도착(Poisson) 비교: 두 구간 모두 기대보다 몰림
  - 기대 수: 20~40분 0.00002칸, 40~60분 0.02칸
- 같은 순간 시작 1,000건 파동: equal jitter로 풀리지만 1시간 안에 완료 0건
- 파동 최댓값: 14에서 9로 감소, 오염 첫 실행은 13에서 8로 감소
- 회복 뒤 재정렬: 0건(5분 최댓값 6)
- 판정(사전 등록 규칙 이탈): 동기화 부분 반증(최댓값/평균 7.4, 6.4 > 3)에도 미수정
- 판정 이유 1: 최댓값 18이 상한 30 안
- 판정 이유 2: 회복 몰림 0건(5분 최댓값 6)
- 판정 이유 3: full jitter(지연 0~지수값 균등)는 무료 수정 아님
  - 지연 최솟값 약 0으로 "202회 = 24시간 window" 유도와 시험(`PaymentRecoverySchedulerTest.shippedMaxAttemptsIsTheSmallestCountWhoseMinimumBackoffReachesTheWindow`) 불성립
  - 변경 시 `max-attempts` 재유도 또는 하한 있는 decorrelated jitter 사용
- 재검토 조건: 장애 중 복구 조회 PayPal 429
- 재검토 조건: 동시 미확정 결제가 상한(30회/초 × 평균 backoff 675초 ≈ 2만 건) 근접 시 full jitter와 비교
- 한계: 깨끗한 실행 n = 1
- 한계: 압축은 DB, HTTP 처리 시간을 줄이지 않아 압축 실행 처리 시간이 가상 12배
  - 첫 파동 실측 최댓값 18은 실제 시간에서 상한 30에 더 근접할 여지
- 한계: 측정 일부는 rebase 중 실행(결제 복구 코드는 rebase 전후 동일, V11만 추가)
- 오염: 실제 시각 01:12:17~01:20:13(잠금 획득 01:11 직후, 실제 5분 압축 장애 대부분과 회복 초반)
- 오염원: 다른 에이전트 앱 JVM 1~3개와 PostgreSQL 부하(load 7~12) 무잠금 중첩
- 오염 방향: 중첩 구간 처리 지연으로 호출률 저측정, 상한 판정(≤ 30)은 보수적 아님
- 조치: 그 실행은 판정 제외, 잠금 아래 재실행

### F2: 3자 대사 (H6)

- 방식: 코드 읽기(실행 아님)
- `PaymentServiceImpl.completeApprovalForOwner`: 단계 시작(요청 ID 확정, 복구 job 활성화)을 한 트랜잭션으로 커밋(170~188행)
- 이어 PayPal 호출(192행), 결과는 다른 트랜잭션 기록
- 요청 ID: 결제 시도와 단계에서 결정(`phaseRequestId`)
- 비동기 복제 failover: WAL 꼬리(커밋 접미사) 소실
- 결과 기록만 소실: 남은 단계 시작 행과 복구 job이 같은 요청 ID로 재질의, PayPal 재생
- 단계 시작까지 소실: 행은 `AUTHORIZATION_PENDING`(provider 주문 ID 있음)으로 복귀, 승인 deadline 뒤 재개가 provider 상태 선조회(ADR-0047)
- 주문 생성 결과까지 소실: ATLAS는 그 provider 주문 미인식, authorize·capture는 ATLAS 호출로만 발생하므로 돈 이동 0
  - 구매자 승인만으로 authorization 미생성(EXP-086)
- H6 "PayPal에는 있고 ATLAS에는 없다": 돈이 움직이지 않은 주문에서만 성립
- 돈이 움직인 거래: 모두 앞선 커밋이 provider 참조를 쥐어 기존 복구가 수렴
- 남는 틈(버그, 수동 조작): 기존 잔액 보고서 대사가 `UNMATCHED`(`PROVIDER_CAPTURE_ID_NOT_FOUND`)로 분류
  - `PayPalBalanceReportReconciliationServiceTest.matchesCaptureAndRefundByExactProviderIdsAndTransactionFacts`, 이 브랜치 클래스 13건 통과
- H6 부분 반증: 돈이 움직인 경로
- F2 자동 일 단위 대사(Transaction Search): 미채택
  - 실제 판매자 보고서 접근이 Live gate LG-1에 묶임(D-170), 효과 측정 불가
- 배포 전제: P-F

### G1: 늦은 location 쓰기 (H7)

- 방법: PostgreSQL 통합 시험(이 PR 미포함)
- coordinator 둘: 서로 다른 `LocationReservationServiceImpl` 인스턴스, 주문 DB와 시험용 시계 공유
- location 호출: 실제 `HttpLocationClient`로 MockWebServer
- location 모델: `InventoryReservationService` 규칙(멱등 키, 취소 tombstone, 상태 전이) 준수 메모리 모델
- 늦은 도착: location 적용 전(전달 지연) 또는 적용 뒤(응답 지연)에 붙잡았다 해제
- "lease보다 긴 정지": A가 붙잡힌 동안 공유 시계를 31초 초과
- 설정: 운영 기본값(lease 30초, location TTL 2분)
- location 한 경우: 실제 `InventoryReservationService`(PostgreSQL)로도 확인

| 경우 | 결과(주문 / location / 재고) | 불일치 |
|---|---|---|
| 회수한 B 예약 뒤 A의 reserve 도착 | 같은 예약 재생 | 0 |
| B 취소 뒤 A의 reserve 도착(A 포기, 정지 두 경우) | 409 `RESERVATION_CANCELLED`(tombstone) | 0 |
| **재고 부족 `FAILED` 뒤 A의 reserve 도착** | 주문 `FAILED`, location **`RESERVED` 1개**(고아) | **1**(location TTL 2분 뒤 0) |
| B 취소 뒤 A의 claim 도착(포기, 정지, TTL 만료 세 경우) | 409 `INVALID_STATE` | 0 |
| **A claim 적용·응답이 lease보다 늦는 동안 B 취소** | 주문 `CANCELLED`, location `RELEASED` 둘(재고 일치), **A의 `claim()`은 `CLAIMED` 반환** | 0(재고) / 결과 보고 1 |
| A 취소 지연 중 B claim, 취소, restock, restore 교차(4경우) | 수렴 또는 `NEEDS_REVIEW` 표시 | 0 |

- H7 반증(불일치 ≥ 1): 12경우 중 2경우
- 고아 예약: location은 재고 부족 거절 예약 행을 롤백해 그 키에 기록 부재(`InventoryReservationService` 89~114행)
- 고아 예약: 주문 쪽 보상은 `FAILED` location에 취소(tombstone) 미전송, 늦은 reserve가 새 예약 생성
- 고아 예약 조건: 인스턴스 둘 불필요, 한 coordinator 재시도로도 발생(P-L)
- 고아 예약 영향: TTL(2분) 동안 재고 1개 점유
- 오래된 claim 보고: `claim()`이 마지막 location 호출 뒤 lease로 막힌 쓰기 결과를 보지 않고 `CLAIMED` 반환
- 오래된 claim 영향: 코드 읽기상 checkout이 이 값으로 capture 가능, 재고 해제·결제 포획
- 오래된 claim 조건: HTTP 지연만으로 미발생(읽기 시간 제한이 lease 절반보다 짧게 시작 시 검사)
  - 약 13초 초과 프로세스 정지(GC, VM 정지) 또는 인스턴스 간 시계 차 필요(P-N, P-K)
- 두 결과와 제안 수정: 주문 쪽에서 lease로 막힌 완료를 `CLAIMED`로 미보고
- 제안 수정 시험: 축소 3건 중 수정 전 1건 실패, 수정 뒤 2회 0건 실패, 변이 1건 실패
- 이관: lease, claim, fencing 변경 담당 [#730](https://github.com/Neo1228/ATLAS/issues/730)
- 이 PR: G1 코드와 마이그레이션 무변경
- location fencing token(G1 원안): 위 두 경우 모두 미차단
  - 고아 예약은 거절 키 기록 부재로 비교 토큰 없음, 오래된 claim은 location 적용 시점 A가 최신 소유자

### C4 뒤 앱 자신의 취소 (H11)

- 방법: 사전 등록대로
- 구성: 정족수(`ANY 1 (s1,s2)`, PostgreSQL 18.7), standby 2대 모두 단절
- 클라이언트: 앱과 같은 PgJDBC 42.7.14, 앱 URL
  - `statement_timeout=30000`, `idle_in_transaction_session_timeout=60000`, `lock_timeout=5000`
- 절차: 커밋 후 primary 종료, standby 승격, 각 3회
- 확인: JDBC 호출이 예외 없이 반환
- 실행: 하위 에이전트, local-only(에이전트 보고)

| 경우 | 40초 안 반환 | 결과 | 확인됐지만 사라짐 |
|---|---|---|---|
| (i) `autoCommit=false`, INSERT, `commit()` | 3회 모두 아니오 | primary 종료 때 예외(08006) | 0 / 0 / 0 |
| (ii) autocommit, `setQueryTimeout(5)`, INSERT | 3회 모두 5초에 반환 | **성공**(1행) + 문장 경고 `canceling wait for synchronous replication due to user request` | **1 / 1 / 1** |
| (iii) URL + `socketTimeout=10`, `commit()` | 10초에 반환 | 예외(08006), 서버 계속 대기 | 0 / 0 / 0 |

- H11 지지(세 부분 모두): `statement_timeout`은 COMMIT 동기 대기 미종료, `socketTimeout`은 예외만
- H11 결론: 드라이버 질의 시간 제한만 내구성 없는 성공 생성
- 앱 코드 집계: `setQueryTimeout` 직접 호출은 입장 만료 후보 읽기 한 곳(SELECT, xid 없음)
- 앱 코드 집계: `@Transactional(timeout)` 0곳
- 앱 코드 집계: `application.yml`의 `spring.jdbc.template.query-timeout: 30`이 모든 `JdbcTemplate` 문장에 같은 드라이버 시간 제한 적용
  - Spring `JdbcTemplate`이 문장마다 `setQueryTimeout` 호출(코드 읽기)
- 앱 코드 집계: 트랜잭션 밖 autocommit 쓰기가 동기 대기 30초 초과 시 (ii)와 같은 경로
- 선택지 (a): COMMIT 경로 드라이버 시간 제한 제거
  - 서버 `statement_timeout 30초`(같은 값, JPA 포함)와 중첩, 느린 SQL 상한(R1) 유지
- 선택지 (b): 드라이버 경고 감지 후 실패 전환
  - JPA, `JdbcTemplate`, 직접 연결 경로마다 래핑 대상
  - 이미 커밋된 행을 "실패"로 보고하면 결과 불명 처리 신규 대상
- 선택지 (c): 알려진 틈 문서화
  - 설정 하나로 닫히는 틈 잔존
- 판정: (a) 채택
- 조치: `spring.jdbc.template.query-timeout` 제거
- 조치: `SyncReplicationCancelGuardTest`가 설정 키(`query-timeout`, `default-timeout`), `@Transactional(timeout)`, 허용 목록 밖 `setQueryTimeout` 차단
- 시험 확인: 제거 전 설정 실패, 제거 뒤 통과
- 남는 틈: 운영자가 `pg_cancel_backend`로 대기 세션 종료(운영 가이드 금지 규칙)

### E3: relay horizon 정지와 CDC (H8)

- 방법: PostgreSQL 18.6 컨테이너 하나
- 표: `order_inventory_event`와 같은 `tx_id xid8 DEFAULT pg_current_xact_id()`, `event_seq` 열의 최소 표
- 세션 B: 1초마다 이벤트 하나 커밋
- 세션 C: relay 읽기 조건(`tx_id < pg_snapshot_xmin(pg_current_snapshot())`, `ReservationEventRepository` 46~48행)으로 0.5초마다 읽기, 커밋 시각과 첫 관측 시각 차이 측정
- 세션 A: T초 동안 트랜잭션 유지
- 조건: 측정 잠금 아래(load 8~13)

| A의 트랜잭션 | T | 회차 | 최대 지연 | 유실 |
|---|---|---|---|---|
| xid 할당(`pg_current_xact_id()`) | 5초 | 3 | 4.49 / 4.49 / 4.99초 | 0 |
| xid 할당 | 15초 | 3 | 14.49 / 14.48 / 15.06초 | 0 |
| xid 할당 | 30초 | 3 | 29.49 / 29.48 / 29.49초 | 0 |
| 읽기 전용 READ COMMITTED(xid 없음) | 15초 | 1 | 0.50초(폴링 해상도) | 0 |
| REPEATABLE READ 스냅숏만(xid 없음) | 15초 | 1 | 0.50초 | 0 |

- H8 지지: 9회 모두 최대 지연 T ±1초, 이벤트는 지연만 있고 소실 0건
- H8 범위: 정지는 xid 보유(쓰기) 트랜잭션만 생성, 읽기 스냅숏은 미생성
- 분산 전제(P-N) 의미: 같은 DB의 모든 인스턴스 쓰기 트랜잭션이 horizon을 잡음
- 상한: `statement_timeout 30초`, 유휴는 `idle_in_transaction_session_timeout 60초`로 종료
- 상한 부재: 문장을 계속 보내는 긴 쓰기 트랜잭션(설정 읽기)
- CDC(논리 복제): 커밋 순서로 읽어 이 정지 부재
- CDC 대가: failover에서 논리 슬롯 유지에 PostgreSQL 17 이후 `failover` 슬롯, standby `sync_replication_slots`, primary `synchronized_standby_slots` 요구
- CDC 대가: 공식 문서가 그 구성에서도 "some latency is expected" 기록([PostgreSQL 18 문서 47.2](https://www.postgresql.org/docs/18/logicaldecoding-explanation.html), 2026-11-28 열람)
- CDC 대가: Kafka Connect 같은 인프라 증가(ADR-0038, 0046 기존 판단)
- 판정: 미채택
- 이유: 지연은 측정됐지만 그 지연이 문제라는 근거(이벤트 지연 목표, 소비자 피해) 부재
- 재검토 조건: 운영 지표 `atlas.order.inventory.event.relay.stalled_seconds` > 30초가 하루 1회 이상
- 재검토 조건: 이벤트 소비 지연 목표 < 30초 확정 시
- 재검토 순서: 긴 쓰기 트랜잭션 선탐색(`pg_stat_activity.backend_xid`), CDC는 그다음 비교 대상

### F3: reorder 멱등 기록 1,000만 행 (H9)

- 방법: PostgreSQL 18.6 컨테이너, V1의 `order_reorder_request` DDL 그대로(실험 DB에서 외래 키 2개만 제거, EXP-083과 동일)
- 생성기: EXP-083 설명대로 36자 UUID 키 재구성(원본 SQL은 이력에 없음)
- 데이터: 100만 행 재고 900만 행 추가
- 시간: 설계상 제외(데이터 생성 시간은 판정 변수 아님, 행 수, 크기, 조회 깊이만 측정)

| 행 수 | 전체 크기 | 행당 | PK 깊이(`bt_metap` level) | 있는 키 조회 버퍼(두 번째) | 없는 키 조회 버퍼 |
|---|---|---|---|---|---|
| 1,000,000 | 309,551,104 B | 309.6 B | 3 | 5 | 4 |
| 10,000,000 | 3,104,030,720 B | 310.4 B | 3 | 5 | 4 |

- H9 지지: 행당 크기 EXP-083(310 B) 대비 +0.1%
- H9 지지: 키 조회 깊이 3(루트에서 잎까지 4쪽 + 힙 1쪽), 100만~1,000만 행 동일
- 분산 전제: 멱등 키는 공유 DB PK라 인스턴스 수와 무관(P-N)
- failover(P-F) 비용: 크기 비례 replica 재구축, 백업 시간, 1,000만 행 약 2.9 GiB
- 판정: ADR-0077 유지(정리 없음)
- 재검토 조건: ADR-0077의 1 GiB 점검 조건 그대로, 이 측정으로 1 GiB는 약 346만 행(310.4 B/행)
- 한계: 각 크기 n=1, typical 키만, 1,000만 행은 한 번에 적재하지 않고 100만 행 위에 추가

### C4: 비동기·동기 복제의 확인된 커밋 손실 (H4·H5)

- 방법: 회차마다 새 클러스터(PostgreSQL 18.7, primary 1 + `pg_basebackup -R` standby 1, 정족수 회차 2)를 전용 docker 네트워크에 기동
- 클라이언트: 컨테이너 psql이 autocommit `INSERT … RETURNING id` 전송, 출력 id만 "확인된 커밋"으로 집계
- standby 단절: `docker network disconnect`
- primary 장애: `docker kill`(프로세스 강제 종료, 디스크 잔존)
- 승격: `pg_promote()`
- 대조: 확인 id 집합과 승격 standby 행 비교

| 구성 | 경우 | 회차 | 확인됐지만 사라진 커밋 |
|---|---|---|---|
| 비동기 | standby 단절 중 200건 | 3 | 200 / 200 / 200 |
| 비동기 | 쓰기 4개 부하 중 primary 종료 | 5 | 3 / 0 / 0 / 1 / 1 |
| 동기 `on` | standby 단절 중 쓰기 4개 | 3 | 10초 동안 확인 0건(3회 모두), 대기 하나 취소 시 그 커밋 성공 반환 후 승격 뒤 소실(3/3) |
| 동기 `on` | 부하 중 primary 종료 | 5 | 0 / 0 / 0 / 0 / 0 |
| 동기 `remote_apply` | 부하 중 primary 종료 | 2 | 0 / 0 |
| 동기 정족수 `ANY 1 (s1,s2)` | s1 단절 중 200건 | 1 | 10초 안 200건 확인, 승격(s2) 뒤 손실 0 |

- 취소 메시지: `WARNING: canceling wait for synchronous replication due to user request`
- 취소 상세: `DETAIL: The transaction has already committed locally, but might not have been replicated to the standby.`
- 클라이언트 수신: 경고와 함께 성공
- `statement_timeout 3s`: 동기 대기 미종료(60초 초과 대기, 1회, 하네스 시간 제한 종료)
- 커밋 지연 조건: 측정 잠금 아래, `pgbench -c 4 -T 20`, 단일 행 INSERT
- 커밋 지연 조건: 같은 클러스터 3라운드 교대, load 6.9~10.5

| 라운드 | 비동기 평균(ms) | 동기 `on` | `remote_apply` | `on`/비동기 | `remote_apply`/비동기 |
|---|---|---|---|---|---|
| 1 | 0.619 | 0.746 | 0.710 | 1.21 | 1.15 |
| 2 | 0.403 | 0.781 | 0.698 | 1.94 | 1.73 |
| 3 | 0.391 | 0.619 | 0.646 | 1.58 | 1.65 |

- H4 지지: 단절 시 손실 = N, 부하 중 5회 중 3회 손실
- H5 지지: 동기 손실 0, 단절 중 확인 0
- 단서: 대기 중 취소된 커밋은 동기에서도 소실
- 지연 비: 라운드 변동 큼(1.21~1.94), 자릿수 비교만
- 지연 비: 비동기 1라운드와 동기 3라운드 범위 중첩
- 앱 의미(코드 읽기): ATLAS 쓰기 경로는 JDBC 질의 시간 제한(취소)을 커밋에 미사용(`setQueryTimeout`은 입장 대기열 읽기 한 곳)
- 앱 의미: 취소로 내구성 없는 성공을 받는 경로는 현재 0건
- 앱 의미: 동기 구성에서 standby 단절 시 커밋 완료 전 상태로 connection pool(10개) 점유
- 판정(✓ 결정(가정), 사용자 지시: 수치로 결정): 돈 DB(결제 시도, 복구 job, 원장)는 동기 정족수 구성
- 정족수 설정: `synchronous_standby_names = 'ANY 1 (s1, s2)'`, standby 2대, `synchronous_commit = on`
- 근거: 손실 0(부하 중 종료 7회, 정족수 단절 1회), standby 1대 단절에도 쓰기 지속(1회)
- 비용: 커밋 지연 1.2~1.9배, standby 노드 2대
- 개발 단일 노드: 비동기(복제 없음)를 문서화된 대체로 유지
- 운영 규칙: `SyncRep` 대기 세션 취소·종료 금지(취소된 커밋은 성공 반환 후 failover에서 소실, 3/3)
- 운영 규칙: `pg_stat_activity.wait_event = 'SyncRep'` 대기 5초 초과 시 경보
- 재검토 조건: 동기 대기 경보 주 1회 이상
- 재검토 조건: 커밋 p99가 이 측정 비(1.9배)를 넘어 결제 요청 지연 목표 위반
- 재검토 조건: standby 2대 중 1대만 남은 상태 1시간 초과(그동안 1대 장애로 쓰기 정지)
- [#731](https://github.com/Neo1228/ATLAS/issues/731): 이 결정으로 종료
- 결제 쪽 손실 영향: F2 절(앞선 커밋이 provider 참조를 쥐어 복구 수렴)
- 배포 전제: P-F
- 한계: 호스트 손실, primary·클라이언트 사이 분할은 설계상 제외(단일 호스트 컨테이너, standby 단절과 프로세스 종료로 부분 재현)
- 한계: 앱 드라이버 없이 psql로 확인 판정
- 한계: 비동기 부하 회차 1~4, 동기 단절 회차 1~3, 동기 부하 1회차는 다른 에이전트 측정 잠금과 중첩(건수만 기록, 시간 미기록)

## 결정 요약 (ADR-0106, D-185)

| 후보 | 재현 | 판정 | 기대 전제 | 재검토 조건(수치, 사건) |
|---|---|---|---|---|
| F1 | ✓ H1, H2 | ✓ 채택: window이 판정(`max-attempts` 202), 버려진 claim 8회 한도(V12) | P-L, P-K, P-N | `ABANDONED_CLAIMS` 주 1건 이상, 또는 장애 중 복구 조회 PayPal 429 |
| F2 | 돈이 움직인 경로 ✗(H6 부분 반증) | ✗ 기각: 자동 일 대사 보류 | P-F | 보고서 대사 `UNMATCHED` capture 1건 이상, 또는 LG-1 해제 |
| F3 | ✗(H9 지지, 문제 0건) | ✗ 기각: ADR-0077 유지 | 미해당 | 표 1 GiB(약 346만 행) |
| G1 | ✓ H7 반증(2건) | ✓ #730 이관(주문 쪽 수정, location fencing token 효과 없음) | P-N, P-L, P-K | #730에서 결정 |
| C4 | ✓ H4, H5 | ✓ 결정(가정): 동기 정족수 `ANY 1 (s1, s2)`, 개발은 비동기 | P-F | `SyncRep` 대기 > 5초 주 1회, 커밋 지연 비 > 1.9배, standby 1대 1시간 |
| E3 | ✓ H8(지연 = T) | ✗ 기각: CDC 보류 | P-N | `relay.stalled_seconds` > 30초 하루 1회 이상, 또는 소비 지연 목표 < 30초 |

## 커밋하지 않은 파일

- 원자료(회차별 출력, 변이 로그): 저장소 미업로드(실험 산출물 기준)
- 숫자 정본: 위 표
- C4 동기 복제 하네스: [`load-tests/replication/`](../../load-tests/replication/README.md)로 이관
  - 원래 작성자 작업 트리에만 있던 `c4.py`, `lat.py`, 결과, 잠금 경로를 환경 변수화
- G1 하네스 시험 13건: #730 담당 이관

## 검증 상태

- 동기 복제 손실 / 지연: `측정` — 부하 중 종료 7회, 정족수 단절 1회, 커밋 지연 1.2~1.9배
- F1 PayPal 부하: `측정` — 12배 압축 가상 시간, 1,000건, worker 3개
- F3 1,000만 행: `측정` — 크기, PK 깊이, 조회 버퍼, 행당 310.4 B
- 실제 24시간 PayPal 응답과 인스턴스 재시작 빈도: `운영 게이트` — 실제 PayPal 자격, 운영 재시작 로그 요건
- 호스트 손실, `kill -9`, 호스트 간 분할: `설계상 제외` — 단일 호스트 컨테이너, lease 만료와 프로세스 종료로 부분 재현
