# EXP-052: replica별 admission 만료 cursor

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** 로컬 단일 호스트 실측, 운영 코드 변경 없음, 적용 조건 기록

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 1,000 keys, 1 ticket each |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Three replicas; no offered load parameters |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적

- **대상**: `AdmissionServiceImpl` 만료 sweep, 처리 위치를 process 메모리 `expiryCursor`로 보유
- **질문 1**: replica N개에서 같은 티켓의 이중 만료·유실 여부
- **질문 2**: 처리량 증가 여부
- **질문 3**: 일부 키 영구 미처리 조건
- **공유 저장소**: Redis 필요성은 결론 없이 측정으로 판단

## 코드 사실

- **sweep**: `fixedDelay` 1초, tick당 서로 다른 seller-SKU 최대 100개(후보 window 200행, 시간 예산 2초)
- **cursor**: 메모리 필드, window이 비었거나 짧을 때만 처음 복귀
  - 후보 조회는 잠금 없는 SELECT
  - 키별 `FOR UPDATE SKIP LOCKED` 잠금
  - 타 주체 점유 키는 통과, 100개 한도 포함
- **만료 UPDATE**: `WAITING`, `CHECKOUT_ACTIVE` 행만, counter 잠금 아래 실행
- **요청 경로**: `join`, `startCheckout`, `releaseCheckoutSlot`이 해당 키 만료 대상 직접 만료

## 방법

- **구성**: 실제 `AtlasApplication` 컨텍스트 3개, 각자 Hikari pool·`application_name`, `postgres:18.6` 컨테이너 1개
  - 키 1,000개는 실제 서비스 API로 생성, 티켓은 SQL 삽입
- **계측**: 인스턴스별 repository 호출은 BeanPostProcessor 프록시, DB 트리거가 `EXPIRED` 전이 기록 → 이중 만료·유실 집계
- **실행 방식**: LOCKSTEP(동시 tick), SEQUENTIAL(순차), FREE(무작위 위상·고정 지연)
  - 운영 기본값: 배치 100, window 200, 예산 2초
- **검증**: 에이전트 집계 표를 원본 결과 파일 `RESULT` 줄과 대조, 일치 확인

## 결과: 현재 코드

키 1,000개 × 키당 티켓 1개(K=1,000):

| 인스턴스 | 방식 | 비울 때까지 tick | 후보 조회 | 읽은 후보 행 | 이중 만료 | 남은 티켓 |
|---:|---|---:|---:|---:|---:|---:|
| 1 | 전체 | 10 | 10 | 1,900 | 0 | 0 |
| 2 | LOCKSTEP | 10 | 20 | 3,800 | 0 | 0 |
| 3 | LOCKSTEP | 10 | 30 | 5,700 | 0 | 0 |
| 2 | SEQUENTIAL | 5 | 10 | 1,900 | 0 | 0 |
| 3 | SEQUENTIAL | 4 | 12 | 1,900 | 0 | 0 |
| 3 | FREE 250ms | 10 | 30 | 5,430 | 0 | 0 |

- **정합성**: 기준 21회·프로토타입 21회 모두 이중 만료 0, 남은 티켓 0
- **처리량**: replica 증가에도 미증가
  - LOCKSTEP: 인스턴스가 같은 100개 키 동시 읽기, 한쪽만 실행
  - 인스턴스 3개도 10 tick, 후보 읽기 3배
  - 낭비 ≈ `(N-1)/N`
- **운영 유사 조건**: 1초 지연·무작위 위상
  - 인스턴스 2개: 시드 4개 중 3개 5 tick(약 6.5초, 단일 12.6초), 1개는 위상 겹침으로 10 tick
  - 인스턴스 3개: 시드 4개 모두 5 tick

- **굶주림 시나리오**: 키 1개의 counter 잠금을 첫 tick 동안 직접 점유 후 해제
- **조건**: 새 만료 대상이 tick당 용량(100키) 초과 유입 → window 상시 점유, cursor 미복귀
  - 건너뛴 키 20 tick 내 미처리(인스턴스 1, 도착 150/tick)
- **운영 차이**: 잠금 보유자는 다른 인스턴스 sweep(자체 만료)·요청 경로(자체 만료)
  - 만료 없이 롤백하는 보유자가 있어야 굶주림 발생
  - 빈도 측정 0회

## 프로토타입과 효과

- **프로토타입**: cursor 없이 `FOR UPDATE ... SKIP LOCKED`로 가장 오래된 만료 대상 키 1개씩 claim하는 반복, 같은 조건 측정
- **반영**: 운영 코드 미반영

| 인스턴스 | 방식 | 비울 때까지 tick | claim 조회 | 이중 만료 | 남은 티켓 |
|---:|---|---:|---:|---:|---:|
| 1 | LOCKSTEP | 10 | 1,000 | 0 | 0 |
| 2 | LOCKSTEP | 6 | 1,005 | 0 | 0 |
| 3 | LOCKSTEP | 4 | 1,009 | 0 | 0 |
| 3 | FREE 250ms | 4 | 1,029 | 0 | 0 |

- **확장성**: 비우는 tick이 인스턴스 수에 거의 반비례(LOCKSTEP 10, 6, 4)
  - 중복 claim 0.5~3%
  - 굶주림 시나리오: 가장 오래된 키 모두 두 번째 tick 완료
- **계획**: 중요
  - 초기 버전(단순 join): 20만 키, 40만 만료 티켓에서 431ms(hash join·정렬)
  - `WITH ... AS MATERIALIZED (... ORDER BY expires_at, ticket_id LIMIT 200)` → `admission_ticket_expiry_idx` 추적, 0.16ms
- **채택 전 확인**: 키 40개·키당 티켓 40개 1 tick 완료는 프로토타입의 단일 문장 만료 때문, claim 효과 아님
  - 처리량은 트랜잭션 크기 제한(`LIMIT` 또는 반복) 대상
  - 카운터 행 없는 키(MISSING)의 join 묵시적 통과 동작 측정 0건

## 판단: 운영 코드 미변경

| 질문 | 답 | 근거 |
|---|---|---|
| Redis가 필요한가 | 미해당 | 상태 조건부 UPDATE·counter 잠금이 정합성 보장, PostgreSQL claim이 동일 목표 |
| 지금 고쳐야 하나 | 현재 요구 범위 밖 | 낭비 병목은 tick당 seller-SKU 100개 이상 동시 만료. 한정 판매는 소수 SKU 집중 |
| 언제 고쳐야 하나 | 아래 조건 중 1개 | 아래 불릿 참고 |

- **전환 조건 1**: 동시 만료 대상 distinct seller-SKU가 tick당 100을 반복 초과
- **전환 조건 2**: 운영 지표의 만료 지연(가장 오래된 만료 대상 나이) 지속 증가, replica 증설에도 미감소
- **전환 조건 3**: 요청 경로 밖 키 잠금 보유·만료 없는 롤백 보유자 확인
- **관측 지표**: `ScheduledExpiryMetricsScheduler` admission sweep 실행 시간, 변경 건수, 가장 오래된 만료 대상 나이(현재 지표 부재, 필요 시 추가)
- **적용 시**: claim 방식(프로토타입) + 키별 만료 트랜잭션 크기 상한, MISSING 카운터, 쿼리 형태 검증
  - 새 테이블·Redis 불필요

## 한계 (정직하게)

- **범위**: 로컬 단일 호스트
  - 시간 민감 FREE 결과는 무작위 위상 의존, 시드 4개만 실행
  - 규모 수치는 키 1,000개 단일 실행, 20만 키 규모는 쿼리 계획만 확인
- **굶주림**: 주입 잠금 시나리오, 실제 트래픽 빈도 측정 0건
- **인라인 만료**: 요청 경로 인라인 만료 측정 0건
- **프로토타입**: 운영 코드 아님, 저장소 미반영

## 검증 상태

- 측정: 인스턴스 3개 구성(LOCKSTEP, SEQUENTIAL, FREE 250ms), 키 1,000개, 21회, 이중 만료 0, 남은 티켓 0
- 계산: 낭비 ≈ (N-1)/N, 확장 tick 10/6/4, 중복 claim 0.5~3%
- 가정: FREE 결과는 무작위 위상 의존, 시드 4개
- 설계상 제외: 다중 호스트, 운영 트래픽 빈도, 요청 경로 인라인 만료, MISSING 키 join 묵시 통과
- 운영 게이트: 전환 조건 1~3 관측 지표 부재, 운영 지표 추가 전 코드 변경 0건
