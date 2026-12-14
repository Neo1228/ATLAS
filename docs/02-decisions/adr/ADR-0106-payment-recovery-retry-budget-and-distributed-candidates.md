# ADR-0106: 결제 복구 window 종료와 분산 후보 보류

- 상태: Accepted
  - 근거: 사용자 지시 "증거가 탄탄한 업그레이드만 적극 채택"에 따른 에이전트 결정
  - 승인: 사용자 승인 여부 `가정`, 지시 문구 해석이며 명시 승인 기록 0건
  - C4: 사용자의 "묻지 말고 수치로 결정" 지시에 따라 `✓ 결정(가정)` 표기
- 날짜: 2026-11-28
- 관련 결정: [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md)(복구 워크플로), [ADR-0047](ADR-0047-abandoned-approval-deadline.md)
- 관련 결정: [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0072](ADR-0072-infrastructure-inventory-and-assumptions.md), [ADR-0077](ADR-0077-keep-reorder-idempotency-records.md)
- 근거: [EXP-117](../../03-experiments/EXP-117-distributed-upgrade-candidates-reproduction.md), 이슈 [#729](https://github.com/Neo1228/ATLAS/issues/729)

## 문제

- 전제: app 인스턴스 여럿, rolling 배포와 강제 종료
- 전제: DB failover와 replica, app, location, PayPal 사이 지연과 분할
- 쟁점: 남은 후보 여섯의 현재 코드 재현 여부
  - 후보: F1, F2, F3
  - 후보: G1, C4, E3
- F1 재현: 기본값(시도 8회, backoff 1초부터 두 배)에서 PayPal 503이 이어지면 8번째 claim에 `NEEDS_REVIEW`
- F1 수치: 그때까지 기록된 backoff 합 가상 시각 83.1~116.1초, 5회
- F1 이론 범위: 지터 때문에 63.5~127초
- ADR-0038 기준: "15분 상한, 24시간 window" 미달
- 결과: 2분 남짓 넘는 PayPal 장애나 분할이 그 동안의 미확정 결제를 모두 운영자 수작업으로 이관
- H2: 같은 계수가 처리 중 강제 종료로 버려진 claim도 집계
  - 한도만 올리면 claim마다 프로세스를 죽이는 job도 그만큼 오래 인스턴스 정지

## 결정

1. **결과를 기록한 재시도는 window(`max-age`, 24시간)이 종료**
   - `max-attempts` 기본값 202로 상향
   - 유도: 지연은 지수값의 절반 이상, 10번째 시도까지 최솟값 합 511.5초, 이후 15분 상한의 절반 450초씩
   - 식: 511.5 + (M−11) × 450 ≥ 86,400, 가장 작은 M = 202
   - 의미: 시도 한도는 window보다 먼저 닿지 않는 안전 상한
   - 확인: `PaymentRecoveryWorkerTest`가 main 기본값으로 이 관계 검증
   - 시작 시 관계가 깨진 구성: 경고 기록
2. **결과를 쓰지 못하고 lease가 만료된 claim은 V12 `abandoned_claim_count`로 별도 집계**
   - 한도: `max-abandoned-claims`(기본 8)에서 `ABANDONED_CLAIMS`로 중지
   - 증가: 만료된 lease가 남은 채 다시 claim되면 1 증가
   - sweep: 지금 만료된 lease까지 집계
   - 운영자 requeue: 두 계수 0으로 초기화
3. **나머지 다섯 후보: 이 ADR에서 코드 변경 0건**

| 후보 | 재현 결과(EXP-117) | 판정 | 재검토 조건 |
|---|---|---|---|
| F2 3자 대사 | 코드 읽기, 복구 수렴 | ✗ 기각, 자동 일 대사 보류 | `UNMATCHED` capture 1건 이상 |
| F3 멱등 기록 보존 | 행당 310.4 B, 키 조회 5 버퍼 | ✗ 기각 | 표 1 GiB(약 346만 행) |
| G1 location fencing token | 12경우 중 2경우 불일치 | ✓ #730 이관 | #730에서 결정 |
| C4 동기 복제 | 동기 손실 0, 지연 비 1.2~1.9 | ✓ 결정(가정) | `SyncRep` 대기 경보 주 1회 이상 |
| E3 CDC | relay 지연 최대 T±1초, 유실 0 | ✗ 기각 | relay 정지 30초 초과 하루 1회 |

- F2: 돈을 움직인 PayPal 호출은 모두 앞선 커밋이 provider 참조를 쥐어 failover 뒤 복구 수렴
- F2: ATLAS가 모르는 PayPal 주문은 돈이 움직이지 않은 주문뿐
- F2 재검토: 보고서 대사 `UNMATCHED` capture 1건 이상, 또는 LG-1 해제
- F2 판정: 기각, 자동 일 대사 보류, 기존 보고서 대사 유지
- F3: 1,000만 행 행당 310.4 B, PK 깊이 3, 키 조회 5 버퍼(100만 행과 같음)
- F3 재검토: 표 1 GiB(약 346만 행)
- G1: 12경우 중 2경우 불일치(늦은 reserve의 고아 예약, lease 잃은 claim의 `CLAIMED` 보고)
- G1: location 쪽 토큰은 두 경우 모두 차단 0건
- G1: lease, claim 변경은 [#730](https://github.com/Neo1228/ATLAS/issues/730)으로 이관
- C4: 비동기 단절 중 확인된 커밋 200/200 손실(3회), 부하 중 종료 5회 중 3회 손실
- C4: 동기는 손실 0(7회)이지만 standby 단절 시 커밋 정지, 취소된 커밋 소멸, 지연 비 1.2~1.9
- C4 결정: 돈 DB는 동기 정족수 `ANY 1 (s1, s2)`(standby 2대, `synchronous_commit = on`), 개발 단일 노드는 비동기 대체
- C4: `SyncRep` 대기 세션 취소와 종료 금지(취소된 커밋은 성공으로 복귀 후 failover에서 소멸), 5초 초과 대기 경보
- C4: 앱 자신의 취소도 차단, 드라이버 질의 시간 제한(`setQueryTimeout`)이 autocommit 쓰기 대기를 취소하면 성공 + 경고 후 손실(3/3)
- C4: `statement_timeout`, `socketTimeout`은 성공으로 미보고(EXP-117 H11)
- C4: `spring.jdbc.template.query-timeout` 삭제, 느린 SQL 상한은 서버 `statement_timeout 30초` 유지
- C4: `SyncReplicationCancelGuardTest`로 고정
- C4 비용: 커밋 지연 1.2~1.9배, 노드 2대, [#731](https://github.com/Neo1228/ATLAS/issues/731)
- C4 재검토: `SyncRep` 대기 경보 주 1회 이상, 커밋 지연 비 1.9배 초과로 결제 지연 목표 위반, standby 1대만 남은 상태 1시간 초과
- E3: xid를 쥔 트랜잭션 T초 동안 relay 지연 최대 T±1초(9회), 유실 0
- E3: CDC는 이 정지가 없지만 논리 슬롯 failover 구성이 전제
- E3 재검토: `atlas.order.inventory.event.relay.stalled_seconds` > 30초 하루 1회 이상, 또는 소비 지연 목표 < 30초

## 대안과 기각 이유

- 현행 유지(8회): H1 재현, 가상 83.1~116.1초(5회)에 수작업 전환, ADR-0038의 window과 상한 미사용
- `max-attempts`만 202: H2, 버려진 claim도 같은 계수라 독이 든 job이 인스턴스를 202번까지 종료
  - 변이 확인: 이 구성은 H3(b) 시험 실패
- 한도를 PayPal authorization 만료(3일 honor)에 맞춤(F1 원안): window 24시간이 honor 72시간보다 짧아 window이 먼저 종료
  - window이 실제로 쓰이게 된 지금 만료 연동의 추가 보호 0건, `authorization_expires_at`은 이미 검토 목록(V3)
- 시도 한도 없이 window만: window 설정 오류(예: 과도하게 긴 값) 때 상한 소멸
  - 202는 기본 구성에서 판정에 끼지 않으면서 상한 유지

## 결과

- 시험: `PaymentRecoveryRetryBudgetIntegrationTest`(PostgreSQL, 실제 worker, PayPal stub 503, 운영 기본값을 main `application.yml`에서 읽음)
- 6시간 장애 뒤 회복: 자동 재개
- 3일 장애: window에서 `RECOVERY_WINDOW_EXPIRED`(2회)
  - claim 133회, 140회
  - 가상 86,475초, 86,526초
- 버려진 claim 8회: `ABANDONED_CLAIMS`
- 기록된 재시도: 버려진 claim으로 미집계
- 버려진 claim 정의: "lease 60초 안에 결과를 쓰지 못한 claim"
- 발생 원인: 강제 종료, 60초 넘는 GC 정지, DB 분할(인스턴스 여럿)
- 늦은 기록: 살아 있는 느린 worker의 결과도 한 번만 집계, lease 토큰이 재claim 인스턴스의 기록 덮기를 차단(시험 확인)
- 비용: 같은 job에 정지 8번이 겹치면 독이 든 job이 아니어도 중지
- 조회 주기: 장애가 길면 job마다 PayPal 조회 7.5~15분에 1회, 1,000건이면 초당 약 1~2회

## 사전 등록에서 벗어난 판단

- 반증: EXP-117 H10의 동기화 부분(장애 20~40분, 40~60분 최댓값/평균 7.4, 6.4, 기준 3)
- 규칙: 사전 등록 규칙은 반증 시 코드나 V12로 수정, 지터 변경 0건
- 이유 1: 최댓값 18이 상한 30(인스턴스 × batch ÷ poll) 안, 회복 몰림 0건(회복 뒤 5분 최댓값 6)
- 이유 2: full jitter(지연을 0부터 지수값까지 균등)는 공짜 수정 아님
  - 지연 최솟값이 약 0이 되어 "202회 = 24시간 window" 유도와 시험 `PaymentRecoveryWorkerTest.shippedMaxAttemptsIsTheSmallestCountWhoseMinimumBackoffReachesTheWindow` 불성립
  - 변경 시 `max-attempts` 재유도 또는 하한 있는 decorrelated jitter가 대안
- 재검토: 장애 중 PayPal 429 수신
- 재검토: 동시 미확정 결제가 상한(약 2만 건)에 근접
  - 비교 대상: full jitter(시도 한도 재유도 포함), decorrelated jitter

## 롤백

- 값만: `ATLAS_PAYMENT_RECOVERY_MAX_ATTEMPTS=8`이면 예전 동작(약 83~116초에 수작업), 버려진 claim 한도는 유지
- 코드: 변경을 되돌려도 V12 열은 기본값 0이라 예전 코드와 병존
  - 열 삭제: 새 마이그레이션으로 삭제(적용한 마이그레이션 미수정)

## 재검토 조건

- `ABANDONED_CLAIMS`가 한 주에 1건이라도 나오면 그 job의 종료 원인부터 확인
- 정상 배포에서 나오면 한도 8과 lease 60초 재측정
- PayPal 장애 중 복구 조회가 429를 받으면 15분 상한 재산정

## 검증 상태

- `측정`: `PaymentRecoveryRetryBudgetIntegrationTest`, 3일 장애 `RECOVERY_WINDOW_EXPIRED` 2회
- `측정`: 버려진 claim 8회 `ABANDONED_CLAIMS`, 늦은 기록 차단 확인
- `계산`: 511.5 + (M−11) × 450 ≥ 86,400, M=202
- `가정`: 사용자 승인 여부, 지시 문구 해석이며 명시 승인 기록 0건
- `추가 검증`: G1 location fencing token, #730 이관
- `설계상 제외`: F2, F3, E3 후보 코드 변경, 각 재검토 조건까지 보류
