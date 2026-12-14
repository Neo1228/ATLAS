# ADR-0083: Admission K·TTL 기본값, 잠금 실패 규칙

- 상태: 채택(제안 PR, 병합은 통합 담당)
  - 값 기반: 구매자 행동 **가정**
  - 재결정 조건: 아래 "바꿀 조건" 발생
- 날짜: 2026-11-25
- 관련: [ADR-0005](ADR-0005-seller-sku-inventory-global-admission.md), [ADR-0066](ADR-0066-redis-admission-gate.md), [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md)
- 관련 실험과 결정: [EXP-079](../../03-experiments/EXP-079-expiry-sweep-bound.md), [EXP-086](../../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md), [EXP-090](../../03-experiments/EXP-090-admission-lock-failure-and-tombstone-size.md), [D-141](../../00-governance/decision-log.md)
- 후속: 12번(live ticket), 13번(tombstone)은 [ADR-0088](ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md)에서 구현, 보존, batch 값 동일
- 추적: [Q-003](../../01-requirements/requirements-index.md#assumptions-and-open-questions), [D-149](../../00-governance/decision-log.md), [D-150](../../00-governance/decision-log.md), [Issue #641](https://github.com/Neo1228/ATLAS/issues/641)

## 문제

- Admission의 K와 ticket TTL: 기본값과 상한 부재 → 요청 값이 곧 운영 값(`K=1,000,000,000`도 통과)
- payload, bot 방어, tombstone, 잠금 실패 규칙: 문서 결정 부재
- 결정 유예 사유: 구매자 행동 실측 불가
- 유예 기간의 실제 상태: 값 부재 = 가장 약한 보호

## 사실 (라벨: 측정 / 코드 읽기 / 가정)

1. **[코드 읽기]** K: `seller_sku_admission_policy.max_active_checkouts`(CHECK > 0)로 Seller가 Seller-SKU별 지정. ticket TTL: Campaign 생성 요청의 `queueTicketTtlSeconds`(양수). 이 PR 전에는 둘 다 필수 값, 상한 부재
2. **[측정, 가정 기반]** EXP-086
   - 조건
     - 구매자 300명, 재고 60
     - 도착 30초 균등
     - 시작 전 포기 10%, 시작 후 포기 20%
     - T1 중앙값 10초, T2 중앙값 30초
     - 모두 가정
   - 격자: K 5~100 × TTL 30~300초, 칸당 5개 시드
   - 결과: oversell, K 초과, 순번 위반 154회 모두 0
3. **[코드 읽기]** `join`: 인증된 JWT account에서 `requireOwnBuyerRef`로 Buyer 확인(`AdmissionController:38-39`). `GET /tickets/{id}`: `AccountOwnershipInterceptor:84-88`이 소유 검사. 같은 Seller-SKU와 buyerRef의 ticket 수 제한 코드 부재(유일 제약은 `(campaign_id, idempotency_key)`와 `(seller_id, sku_id, sequence)`)
4. **[코드 읽기]** `AdmissionResponse.QueueTicket`: 9개 필드(`ticketId, campaignId, sellerId, skuId, buyerRef, sequence, status, expiresAt, checkoutSlotHeld`)
5. **[코드 읽기]** admission 모듈에 ticket 삭제 쿼리 부재. 주문 조회: CAMPAIGN 주문마다 `admission.find(campaignId, ticketId)` 호출(`OrderServiceImpl:536,558`), 주문 수명 주기: `releaseCheckoutSlot` 호출(`:422,480,488`). 주문이 가리키는 ticket 행 삭제 시 주문 조회 `TICKET_NOT_FOUND`(호출 경로 코드 읽기, 삭제 후 조회 실행 미실시)
6. **[측정, EXP-090]** ticket 행: 인덱스 포함 약 473 B(100만 행, n=3)
   - 정리 문장: 새 인덱스 없이는 정상 상태마다 표 전체 스캔 → 550k행에서 1.4~1.8초
   - 부분 인덱스 시: 0.4~10 ms
7. **[측정, EXP-090]** 잠금 실패 현황
   - `lock_timeout` 부재 → 잠금 대기는 `statement_timeout` 30초까지
   - 예외 매핑
     - JdbcTemplate 55P03: `UncategorizedSQLException`
     - JPA: `CannotAcquireLockException`
     - 교착: `PessimisticLockingFailureException`
   - `GlobalExceptionHandler`의 잠금 처리 부재로 500(핸들러 코드 읽기)
   - 부하 측정: 한 Seller-SKU에 join 30 스레드 → 지연 p99 1.36초, 최대 1.89초, 처리량 약 70/s(공유 호스트, 풀 10)

## 대안

- 후보 출처: EXP-086 주 격자 평균 [최소-최대], 구매자 300명, 재고 60
- 지표 정의
  - 접수: `accepted` 주문 수
  - 대기 만료: `lost_queue_expired`
  - 시작 전 slot 점유: slot 시간 중 시작 전 포기 비율

| K × TTL | 접수 | 대기 만료 손실 | 대기 p95(가상 초) | 시작 전 slot 점유 | slot 수령 후 미시작 |
|---|---:|---:|---:|---:|---:|
| **50 × 120초 (채택)** | 47.6 [41-51] | 20.2 | 32.0 | 21.5% | 0.0 |
| 100 × 60초 | 48.0 [44-52] | 0.0 | 0.0 | 12.8% | 0.2 |
| 50 × 60초 | 47.6 [41-51] | 45.8 | 32.0 | 11.0% | 0.2 |
| 50 × 300초 | 47.6 [41-51] | 0.0 | 32.0 | 41.7% | 0.0 |
| 20 × 300초 (접수 최대) | 56.2 [53-59] | 97.8 | 686.2 | 31.7% | 0.0 |
| 20 × 120초 | 46.2 [37-52] | 181.8 | 192.1 | 11.3% | 0.0 |

- **목적(가정)**
  - 접수 주문 최대화, 불변식 위반 0
  - 접수 구매자의 대기 p95 ≤ 60초
  - 대기 만료 손실 ≤ 구매자의 10%(≤30명)
  - 시작 전 포기의 slot 시간 점유 ≤ 25%
  - slot 수령 후 미시작 구매자 ≤ 0.5명
  - 네 한계값: EXP-086이 아닌 이 ADR의 가정
- **한계 충족 칸**: `50×120`, `100×60`, `100×120`
  - 접수 평균 47.6과 48.0: [최소-최대] 폭 10 안에서 구분 불가
  - 동률 시 **작은 K** 선택
  - `K=100`: 재고 60 초과 → 이 모형의 접수 구매자 대기 p50과 p95 모두 0초, admission 부재와 효과 동일, 동시 checkout 상한 미제공
  - 같은 K의 TTL: 접수 동일 → 한계 안의 더 짧은 쪽 선택. TTL 60초는 대기 만료 45.8명(15%)으로 한계 초과
  - 결과: TTL 120초
- **접수 최대 칸 `20×300`**
  - 이득: 시작 후 포기 예약 약 12개가 10분 뒤 재고 복귀 시 느린 queue의 잔여 인원으로 추가 판매(EXP-086 관찰 1)
  - 대가: 대기 p95 686초, 대기 만료 98명
  - 민감도(시작 후 포기율, n=3): 5%에서 접수 평균 K=20 58.3 대 K=50 57.3, 0%에서 둘 다 60/60
  - 판단: "시작 후 포기 20%" 가정 기반, 실제 포기율 상승 시 재검토 후보
- **기타 대안**
  - (가) 기본값 부재, 요청 위임(현재): 오입력과 무제한 slot 미차단 → 기각
  - (나) K를 재고 비율로 계산: 모형 재고 60 한 가지로 비율 근거 부재, 재고 변동 시 K 변동으로 설명 곤란 → 기각
  - (다) TTL을 대기 한도와 시작 한도로 분리: 분리 변형 `추가 검증`(EXP-086 관찰 2)

## 결정

모든 값은 환경 변수로 덮기 가능(속성 이름과 환경 변수는 `application.yml` 참조)

| # | 값 | 결정 | 위치와 상태 |
|---|---|---|---|
| 1 | Seller-SKU별 K 기본값 | **50**(Seller 미지정 시) | `atlas.admission.default-max-active-checkouts`, 코드, 테스트 |
| 2 | K 상한 | 10,000 | `atlas.admission.max-active-checkouts-limit`, 코드, 테스트 |
| 3 | ticket TTL 기본값 | **PT2M**(Campaign 요청 미지정 시) | `atlas.admission.default-ticket-ttl`, 코드, 테스트 |
| 4 | ticket TTL 상한 | PT2H | `atlas.admission.ticket-ttl-limit` |
| 5 | TTL 하한 권고 | 60초 이상 | 코드 강제 아님, 요청 검사는 1초 이상만 |
| 6 | `lock_timeout` | **5초** | DB 접속 옵션 `-c lock_timeout=5000` |
| 7 | 잠금 실패 응답 | 55P03과 40P01 모두 **503 + Retry-After 1~3초**, 트랜잭션 롤백 | `GlobalExceptionHandler`, 코드, PostgreSQL 통합 테스트 |
| 8 | 재시도와 포기 규칙 | 서버 재시도 없음, 클라이언트는 같은 Idempotency-Key로 `Retry-After` 후 최대 3회 | 문서(클라이언트 계약) |
| 9 | ticket 응답 payload | 현재 9개 필드 유지, 내부 값 미노출 | 문서 |
| 10 | 인증 | join과 ticket 조회는 인증된 Buyer 소유만, 익명 join 금지 | 코드(변경 없음) |
| 11 | bot 방어: 요청률 | 게이트웨이 책임, 주체당 ticket 조회 **2회/초**, join **1회/초(버스트 3)** | 문서 |
| 12 | bot 방어: 불변식 | `(sellerId, skuId, buyerRef)`당 live ticket **1개**, 초과 join 409 | **결정, 구현 미실시** |
| 13 | tombstone(종료된 ticket) | V1 **삭제 없음**, 행당 약 473 B | 아래 |

- **1~3번 보충**
  - K 상한(2번): 튜닝 값이 아닌 오입력과 남용 방지, `gate4.js`의 K 1,667 허용 크기
  - TTL 기본값(3번): 기존 Campaign과 policy 불변
- **4~5번 보충**
  - TTL 상한(4번): `gate4.js`의 7,200초 허용
  - TTL 하한(5번): EXP-086에서 TTL 30초는 K≥50에서 slot 수령 후 미시작 구매자 7.0~10.0명
- **8번 재시도**
  - join은 멱등 키 필수 → 롤백 요청 재시도 안전
  - 다른 경로의 재시도 안전성: 해당 경로 멱등 계약 따름, 이 ADR 설계상 제외
- **9번 payload 미노출 항목**
  - 다른 구매자의 `buyerRef`, ticket, 대기열 전체 길이, 남은 인원
  - K, slot 사용 수, `idempotencyKey`, 내부 counter
  - `sequence`: Seller-SKU 전역 번호, 내 앞 인원 아님
  - 필드 축소: API 파괴 변경이라 미실시
  - "예상 대기 시간, 내 앞 인원" 필드: 실제 도착 분포 측정 전 추가 보류
- **11번 요청률**
  - 정상 구매자: 2초 polling(0.5회/초), 재진입 최대 2회(EXP-086 모형)
  - 키: JWT `sub` 또는 토큰 단위
  - 운영 게이트: nginx의 `sub` 판독(게이트웨이 설정 확인이 수용 기준)
- **12번 불변식**: 결정 완료, 구현 미실시. 사유와 후속은 아래

### 12번: live ticket 상한을 지금 구현하지 않는 이유

- 문제: 같은 구매자의 서로 다른 Idempotency-Key join 반복 → ticket과 K slot 다중 점유(사실 3)
- 우선순위: bot 방어에서 요청률보다 선행할 불변식
- 제약: join은 counter 행 잠금 유지 상태로 실행, 한 Seller-SKU 약 70/s(사실 7) → 잠금 안 `(seller_id, sku_id, buyer_ref)` 집계가 느리면 상한 처리량 감소
- 인덱스: 현재 `(seller_id, sku_id, sequence)` → buyer 필터가 해당 Seller-SKU의 모든 ticket 스캔
- 필요 인덱스: 부분 인덱스 `(seller_id, sku_id, buyer_ref) WHERE status IN (live 3종)`, 마이그레이션과 잠금 안 비용 측정 동반 필요 → "작고 검증 가능한 변경" 범위 밖
- **후속 작업 단위**
  1. 속성 `atlas.admission.max-live-tickets-per-buyer`(기본 1) 추가, `AdmissionException.Code`에 상한 초과 코드 추가(409 매핑)
  2. 마이그레이션으로 위 부분 인덱스 추가
  3. `join`의 live 수 검사 위치: counter 잠금 안, 만료 처리 뒤, 순번 증가 전
     - 멱등 replay: 검사 앞에서 반환
  4. PostgreSQL 통합 테스트(변경 전 실패, 변경 후 통과)와 EXP-090 Part A harness로 상한 처리량 재측정

### 13번: tombstone

- **정리 미실시 이유**
  - (a) 주문 조회와 수명 주기가 ticket 행을 읽음 → status만 보고 삭제 시 주문 조회 파손 가능(사실 5)
    - 안전한 삭제 조건: EXPIRED 또는 CHECKOUT_FAILED이고 어떤 `purchase_order`도 가리키지 않는 행
    - 구현 위치: 다른 모듈 테이블 읽기 필요 → admission 모듈 밖, application 모듈 maintenance worker
  - (b) 증가량 소폭(473 B/행, 1 GiB ≈ 227만 행)
  - (c) [D-141](../../00-governance/decision-log.md)의 reorder record 보존과 같은 이유(측정한 크기, 정리 시 정확성 손상)
- **정리 시작 조건**: `admission_ticket` 테이블과 인덱스 1 GiB 도달, ticket 행 200만 초과, 주문 조회 경로 없이 안전 삭제 가능한 계약 성립 중 하나
- **사전 결정 값(구현 전)**
  - 보존: 30일(ticket 생성 시각 기준)
  - 삭제 대상: `EXPIRED`, `CHECKOUT_FAILED`이고 `purchase_order.ticket_id`에 없는 행
  - 주기: 기존 scheduler 관례([EXP-079](../../03-experiments/EXP-079-expiry-sweep-bound.md), `AuthThrottleMaintenanceWorker`)
    - 초기 지연 PT5M, 간격 PT10M
    - batch 500(상한 5,000)
  - 속성: `atlas.admission.tombstone.retention`(`P30D`), `purge-batch-size`(500), `purge-initial-delay`(PT5M), `purge-interval`(PT10M)
  - 위치: application 모듈 worker
  - 인덱스: 부분 인덱스 `(created_at, ticket_id) WHERE status IN ('EXPIRED','CHECKOUT_FAILED')` 동반
    - EXP-090: 인덱스 없이는 정상 상태마다 550k행에서 1.4~1.8초, 있으면 0.4~10 ms, 35 MB
  - API 문서: 삭제 후 같은 idempotency key 재요청 시 새 ticket 생성 → key 유효 기간 = 보존 기간 30일
  - 검증: PostgreSQL 통합 테스트(주문이 가리키는 ticket 보존, 미참조 오래된 ticket만 삭제, batch 상한 준수)

### 6~8번: 잠금 대기와 교착

- **`lock_timeout` 5초 근거**
  - 측정: 한 Seller-SKU join 30 스레드 지연 최대 1.89초(EXP-090)
  - 2초: 최댓값 근접 → 정상 경합 중단 위험
  - 5초: 최댓값의 약 2.6배
  - `statement_timeout` 30초보다 선행 중단 → 잠금 점유자 정지 시 Hikari 풀(10개)의 30초 대기자 포화 방지
  - 한계: 풀 10, 호스트 부하 높은 1회 측정 → 여유 충분성 미확정
- **교착**
  - admission 트랜잭션: Seller-SKU당 counter 행 하나만 잠금 → admission 간 교착 구조적 부재
    - `tryLockCounter`는 SKIP LOCKED, sweep 비대기(코드 읽기)
  - 다른 모듈과의 순서(counter 잠금 후 재고 행, 재고 행 잠금 후 counter): 미증명
  - 발생 시: PostgreSQL의 40P01 중단 → 7번 규칙 처리(두 행 교착 1건 실제 PostgreSQL 확인)
- **Flyway**
  - PostgreSQL 어댑터의 `pg_try_advisory_lock` 재시도 문구(`Unable to acquire PostgreSQL advisory lock`) → `lock_timeout`의 마이그레이션 잠금 대기 영향 없음 추정
  - 운영 게이트: replica 동시 기동(다중 replica 배포가 수용 기준)
  - 문제 발생 시: `ATLAS_DB_URL`에서 옵션 제거

## 검증

- `AdmissionLimitsTest`(범위 검사 3건), `AdmissionServiceTest`, `CampaignServiceTest`: 기본값 적용과 상한 거절 각 1건
- `AdmissionPromotionCheckoutWindowIntegrationTest.omittedKAndTicketTtlUseConfiguredDefaultsAndLimitsAreEnforced`: 실제 PostgreSQL 행에 K 50, TTL 120초 기록, 상한 초과 거절 확인
- `AdmissionLimitsDefaultsTest`: 테스트 classpath `application.yml`의 운영 파일 가림(테스트 값과 운영 값 불일치 가능) → 운영 `application.yml` 직접 읽기, 코드 기본값 일치 확인
- **`LockFailureMappingIntegrationTest` 4건**
  - 운영 접속 옵션의 서버 `lock_timeout=5s` 적용
  - JdbcTemplate, JPA 잠금 초과와 교착의 503 + Retry-After(교착은 두 트랜잭션 중 정확히 하나만 실패)
- 변이 확인: 핸들러 변경 전 복귀와 `lock_timeout` 제거 시 위 4건 중 해당 건 실패, `AdmissionLimits` 상한과 기본값 파괴 시 해당 단위와 통합 테스트 실패(결과는 PR 본문)

## 한계와 되돌리기

- **K 50, TTL 120초**
  - 가정
    - 구매자 300명, 재고 60, 시작 후 포기 20%
    - T1 p95 약 27초, T2 p95 약 80초
    - 품절 시 이탈, 대기 p95 ≤ 60초
  - 가정 출처: 이 ADR의 한계값
  - 바꿀 조건
    - 시작 후 포기율 20% 크게 초과(예: 접수가 재고의 80% 미만으로 종료)
    - T1 p99 > 60초
    - 대기 만료 손실 > 10%
  - 재측정 절차: `load-tests/admission-sweep/run.sh`에 실측 분포 입력, 접수 우선이면 20×300 후보
  - 되돌리기: 환경 변수 `ATLAS_ADMISSION_DEFAULT_MAX_ACTIVE_CHECKOUTS`와 `ATLAS_ADMISSION_DEFAULT_TICKET_TTL` 또는 Seller 값 명시, 코드는 PR revert(요청 필드 선택이라 기존 클라이언트 영향 없음)
- **상한 10,000 / PT2H**
  - 가정: 가장 큰 기존 사용(`gate4.js` K 1,667, TTL 7,200초)이 정상 사용의 상한
  - 바꿀 조건: 정당한 사용의 상한 도달
  - 되돌리기: 환경 변수 `ATLAS_ADMISSION_MAX_ACTIVE_CHECKOUTS_LIMIT`과 `ATLAS_ADMISSION_TICKET_TTL_LIMIT` 두 개
- **`lock_timeout` 5초**
  - 가정: 정상 경합의 최대 대기 1.9초 수준(공유 호스트 1회)
  - 바꿀 조건
    - 정상 트래픽의 55P03 503 관찰 → 값 상향
    - 잠금 점유자 정지 사고의 풀 고갈 재발 → 값 하향
  - 되돌리기: `ATLAS_DB_URL`에서 `lock_timeout` 제거
- **503 매핑**
  - 가정: 롤백된 트랜잭션의 같은 키 재시도 안전
  - 바꿀 조건: 재시도 폭주 관찰
  - 되돌리기: `GlobalExceptionHandler`의 두 매핑 제거(500 복귀)
- **live ticket 1개, 요청률 값, tombstone 값**
  - 가정: 정상 구매자는 한 SKU에 동시 ticket 하나, 2초 polling
  - 바꿀 조건: 실제 bot 패턴 관찰, 테이블 1 GiB
  - 되돌리기: 구현 전 결정이라 되돌릴 코드 부재

- K, TTL 기본값: 가정 기반, 구매자 분포 실측 값 아님
- 요청률 값(2회/초, 1회/초): 정상 구매자 2초 polling의 역산 가정, 게이트웨이 실제 적용 확인 0건
- 인덱스 없는 정리 문장 비용: 합성 100만 행, 모의 `purchase_order`, 공유 호스트 측정값

## 검증 상태

- 값 결정: `가정`, EXP-086 모형과 ADR 목적 한계에서 도출, 구매자 분포 실측 아님
- K/TTL 비교: `계산`, EXP-086 시뮬레이션 입력으로 재계산 근거
- TTL 분리 변형: `추가 검증`(EXP-086 관찰 2)
- bot 방어 불변식 12번: `가정`, 구현 전 계약
- 잠금 실패 응답(55P03/40P01): 코드와 PostgreSQL 통합 테스트 근거
