# ADR-0118: 보류 지급 재확인 간격과 나이 한도

- 상태: Accepted(에이전트 결정, 사용자 승인 2026-12-14)
  - 지시: 사용자 "스스로 정한다"
  - 사용자 승인: 2026-12-14 확인
- 날짜: 2026-11-30
- 관련 결정
  - [ADR-0112](ADR-0112-seller-suspension-stops-sales-and-holds-payouts.md): 보류 계약 `PayoutHoldCheck`, 계정 정지 보류
  - [ADR-0115](ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md): 분쟁 보류 `OPEN_DISPUTE`
  - [ADR-0116](ADR-0116-chargeback-credit-back-refund-race-and-dispute-hold-read-cost.md): 분쟁 보류 판정 비용
  - [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md): `sender_batch_id` 30일 중복 방지
  - [ADR-0030](ADR-0030-paypal-currency-boundary.md): 재시도는 저장된 같은 환율 스냅샷 사용
- 근거
  - 이슈 [#785](https://github.com/Neo1228/ATLAS/issues/785), [PR #758](https://github.com/Neo1228/ATLAS/pull/758) `관측 근거 갱신 (2026-11-30)`
  - 회귀 시험 `HeldPayoutReleaseIntegrationTest`(2건), `PayoutDispatchSchedulerTest`(보류 3개 메서드, 4건)
  - D-205
- 근거(결정 7)
  - 이슈 [#787](https://github.com/Neo1228/ATLAS/issues/787), D-206
  - `HeldPayoutReleaseIntegrationTest`(#787 3건), `PayoutStoreIntegrationTest`(3건)
  - `PayoutDispatchApprovalCommitServiceTest`(4건), `PayoutDispatchSchedulerTest`

## 문제

- 원 제목 전단: 보류된 지급은 송금 시도 한도를 쓰지 않고 보류 나이에 비례한 간격(1분~1시간)으로 재확인
- 원 제목 후단: PayPal 인계 전 지급에 60일 보류 나이 한도 적용
- 현재 동작: 송금 worker(`PayoutDispatchScheduler`)는 outbox 행 claim 때 `attempt_count`를 1 증가
  - 보류 판정(`PayoutHoldCheck`)이 사유를 반환하면 PayPal 미호출, 행 지연
  - 그런데 그 claim도 시도 1회로 집계
  - 지연 간격: 실패 재시도와 같은 1, 2, 4, … 초
- 결과: 기본 시도 한도 8(`max-attempts`)에서 보류 지급이 승인 뒤 약 151초에 `NEEDS_REVIEW`(`MAX_ATTEMPTS_OR_AGE`)
  - PR #758 표: +141초 시도 7, +151초 시도 8에서 `NEEDS_REVIEW`
  - 이후 판매자 승소·정지 해제에도 운영자 requeue 전까지 미송금
- 수정 전 코드: 회귀 시험 2건 모두 실패(`expected: PENDING but was: NEEDS_REVIEW`, 분쟁·정지 모두)
- 돈 오지출 여부: 미해당
  - 보류 중에도, 검토 전환 뒤에도 PayPal 호출 0건(PR #758)
- 나이 한도 공백: PayPal 배치 없는 행은 승인 뒤 29일(`max-unknown-age`) 경과 시 검토
  - 29일 근거: PayPal이 같은 `sender_batch_id`를 30일 동안 중복 거절하는 window(ADR-0057)
  - 이유: 결과 미상 생성 요청을 그 window 밖에서 재전송하면 2회 송금 위험
  - 반례: 보류 지급의 PayPal 미도달 가능성, PayPal 분쟁 기간의 29일 초과 사례

## 확인한 사실

| 사실 | 출처 |
|---|---|
| 분쟁 협의 20일 + 판정 10일 | [PayPal disputes overview](https://developer.paypal.com/disputes/overview)(`fetch-doc.py`로 읽음) |
| 항소 가능, 항소 기간은 이 문서에 미기재 | 같은 문서 |
| `sender_batch_id` 30일 중복 방지, 결과 모호 시 새 ID 대신 `NEEDS_REVIEW` | ADR-0057 |
| `APPROVED` 이탈 송금 경로는 `beginDispatch` 하나, worker는 성공 뒤에만 `createBatch` 호출 | `SettlementPayoutServiceImpl.beginDispatch`, `PayoutDispatchScheduler.process` |
| 분쟁 보류 판정 1회 7문장, 진행 분쟁 10건 22 ms·1,000건 41 ms | ADR-0116 3절 |
| 기본 worker 5초마다 1행 claim, 1인스턴스 시간당 720행 | `application.yml`(`poll-interval` PT5S, `batch-size` 1) |

- 원문(협의·판정): `"The buyer and merchant have up to 20 days to resolve the disputes amicably. If either party escalates the dispute to PayPal, it will review the case and adjudicate within 10 days"`
- 원문(항소): `"Both merchants and buyers can appeal unfavorable decisions."`
- 판단: 지급이 `APPROVED`면 `beginDispatch` 성공 이력 0 → PayPal은 그 `sender_batch_id` 미조회
  - 결론: 이런 행에는 30일 window 미시작
- 반대: `DISPATCHING`, `UNKNOWN`, requeue된 `NEEDS_REVIEW`는 생성 요청의 PayPal 도달 가능 → 29일 한도 유지
- #787 확인: 지급 상태만으로는 끝까지 판단 불가 → 결정 7의 handoff 시각으로 전환

## 결정

1. **보류는 시도가 아님**
   - 경로: worker가 보류 사유 수신 → `PayoutDispatchOutcome.held`(기존 `PayoutDispatchOutcomeService.held`)
   - 이어서 `PayoutDispatchStore.deferHeld`가 행을 `PENDING`으로 복귀
   - 같은 UPDATE가 claim 때 올린 `attempt_count`를 1 감소
   - 조건: `status='LEASED' AND lease_token=? AND provider_batch_id IS NULL`
   - `last_error_code`: 보류 사유 기록
   - 실패 재시도(`retry`)와 차이: 지급 상태 불변(`markProviderUnknown` 미호출)
2. **재확인 간격은 시도 횟수가 아니라 보류 나이에 비례**
   - 값: 승인 뒤 경과 시간의 10%, 최소 1분, 최대 `hold-recheck-max-interval`(기본 `PT1H`)
   - 흩기: 지급마다 80~120%(기존 backoff와 같은 지급 id 해시)
   - 보류 1건 확인 빈도
     - 처음 10분: 1분(48~72초)마다, 10번
     - 10분~10시간: 간격 1분 → 1시간 증가, 이 구간 약 41번
     - 10시간 이후: 1시간(48~72분)마다, 시간당 1번, 하루 24번
     - 흩기 제외 누적 확인 수(단기): 1시간 28번, 1일 66번
     - 흩기 제외 누적 확인 수(장기): 3일 114번, 30일 762번, 60일 1,482번
   - 확인 1회 DB 작업
     - claim UPDATE 1, 지급 조회 1
     - 보류 판정(계정 정지 1문장, 분쟁 7문장)
     - `deferHeld` UPDATE 1
     - 출처: 분쟁 판정 문장 수는 ADR-0116 측정값, 나머지 코드 계수
   - 해제 후 송금 지연: 그 시점 간격 이하에 worker 간격 5초 추가(72초, 보류 시간의 12%, 72분 중 해당 값)
3. **보류는 PayPal 인계 전에만 판단, 나이 한도는 PayPal 조회 가능성으로 선택**
   - 배치 없는 행 처리 시 worker는 지급을 먼저 조회
   - 인계 전 판정: outbox `provider_handoff_at` 공백 여부(결정 7, #787 이전에는 지급 상태 `APPROVED`)
   - 인계 전: 승인 뒤 `max-hold-age`(기본 `P60D`) 경과 시 `NEEDS_REVIEW`(`MAX_HOLD_AGE`)
   - 그 밖: 승인 뒤 `max-unknown-age`(29일) 경과 시 `NEEDS_REVIEW`(`MAX_ATTEMPTS_OR_AGE`)
   - 시도 한도(`max-attempts`): 실제 송금 시도와 오류만 집계
     - 확인 중 DB 오류(`DISPATCH_ERROR`): handoff 시각 기록 전 발생분에만 60일 한도 적용
4. **취소된 지급은 보류 제외**
   - 보류 중 취소: 지연 없이 기존 fence(`beginDispatch` false)로 outbox를 `CANCELLED`로 종료
   - 수정 전: 보류 지속 중 취소 행 재확인 반복
5. **분쟁과 정지는 같은 경로**
   - worker: 사유 코드 미구분
   - 새 보류 이유: `PayoutHoldCheck` 빈 하나 추가로 같은 규칙 적용(ADR-0112 결정 5 유지)
6. **마이그레이션 범위**: 결정 1~5는 0건
   - 사용 대상: 기존 `attempt_count`, `available_at`, `first_enqueued_at`과 지급 상태
   - 결정 7: 열 하나 추가(V21)
7. **운영자 requeue는 나이 기준 시각 불변, 한도 도달 지급은 한도 종류를 밝혀 거절(#787)**
   - 수정 전: 나이로 검토 진 지급(`MAX_HOLD_AGE`, 나이로 생긴 `MAX_ATTEMPTS_OR_AGE`)의 requeue 수용 → 다음 claim에서 즉시 검토 복귀
   - requeue 뒤 지급 상태 `NEEDS_REVIEW` → 인계 전 지급에도 29일 한도 적용
   - **handoff 시각**: worker는 `beginDispatch` 다음, `createBatch` 전에 `provider_handoff_at` 커밋
     - 방식: `COALESCE`로 최초 시각 유지, 임대 조건 미적용
     - 의미: 값 공백이면 PayPal은 그 `sender_batch_id` 미조회, 지급 상태로는 판별 불가
     - 혼동 원인 1: 나이 한도 검토 직전 취소 fence가 송금 없이 지급을 `DISPATCHING`으로 이동
     - 혼동 원인 2: 재시도 가능 오류(`PROVIDER_RETRYABLE`)는 생성 요청 전송 뒤에도 지급을 `DISPATCHING`에 유지
     - 결과: `NEEDS_REVIEW` 이후 두 경우 구분 불가, `provider_batch_id IS NULL`도 근거 미성립
     - V21: 열 추가와 기존 행 채움
     - 채움 규칙: 인계 이력 없음이 증명되는 행(지급 `APPROVED`, 배치 없이 `MAX_HOLD_AGE` 검토 중)만 공백, 나머지는 인계 가능으로 간주
   - **인계 전 지급**: `first_enqueued_at`(승인 시각) = 승인 때 고정한 환율 스냅샷의 나이
     - 스냅샷: `fx_rate_won_per_usd`, `provider_amount_minor`, `provider_debit_book_value_won`, `request_payload_sha256`
     - ADR-0030: 재시도는 저장된 같은 스냅샷 사용 → requeue가 나이를 새로 쓰면 60일 초과 스냅샷으로 송금
     - 조치: `max-hold-age` 도달 지급의 requeue를 409로 거절
     - 문구: `"Payout FX snapshot is older than the unsent payout age limit …; Use resolve-provider-review NOT_PAID and request a new payout"`
     - 운영자 절차: `NOT_PAID` 종료 후 판매자 새 지급 요청, 새 승인이 그날 환율과 현재 수취인 프로필로 4-eyes 재통과
     - 한도 이내(예: #786 이전 보류가 시도 한도를 써서 검토에 간 행): 재대기, 지급 상태 `NEEDS_REVIEW`여도 60일 한도로 보류 대기
   - **인계 가능 지급**(handoff 시각 또는 배치 존재): `sender_batch_id` 30일 window 규칙 유지
     - `max-unknown-age`(배치 있으면 `max-waiting-age`) 도달 시 409 거절
     - 문구: `"Payout may have reached PayPal and is past its age limit …; Check the PayPal batch and use resolve-provider-review"`
     - 한도 이내: 시도 횟수만 0으로 복원
   - 거절된 requeue: outbox 행, `first_enqueued_at`, 감사 행(`PAYOUT_REQUEUED`) 불변
   - 수용된 requeue: 기존처럼 감사 행 1개 기록
   - 나이 한도 값: worker와 requeue가 `PayoutDispatchAgeLimits` 한 곳에서 조회

## 대안과 기각 이유

| 안 | 핵심 근거 | 결정 |
|---|---|---|
| (a) 보류 미집계 + 상한 간격 재확인 | 확인 1일 66번 | 채택(결정 1~2) |
| (a′) (a) + 15분 고정 간격 | 3일 288번 대 114번(2.5배) | 기각 |
| (b) `HELD` 상태 + 분쟁 해결 깨움 | 상태 CHECK 마이그레이션 | 기각 |
| (c) 보류 전용 나이 한도만 | 시도 한도 151초 선발동 | 기각(단독) |
| (c′) (a) + 인계 전 60일 한도 | 문서 30일의 2배 | 채택(결정 3) |
| 29일 한도를 모든 보류에 유지 | requeue 후 즉시 재검토 | 기각 |
| 보류 해제 시 `first_enqueued_at` 갱신 | `UNKNOWN` 2회 송금 위험 | 기각 |
| (g) requeue가 인계 전 `first_enqueued_at` 갱신 | 61일 스냅샷 송금 | 기각 |
| (h) requeue 때 스냅샷 재고정·USD 재계산 | 승인 사실 훼손 | 기각 |
| (i) `provider_batch_id IS NULL`이면 인계 전 | 재전송 window 초과 위험 | 기각, handoff 시각 |

- (a) 보류 해제 경로: 분쟁 해결 하나가 아님
  - 계정 정지 해제(`releaseAccount`), 판매자 잔액 증가(새 capture로 지급 가능액 + 보류금이 분쟁 금액 이상), 다른 분쟁 종료도 해제 경로
  - 재확인 방식: 어느 경로로 해제됐든 다음 확인에서 송금, 마이그레이션 0건, worker 한 곳 변경
- (a′) 15분 고정 간격: 3일 보류 288번 확인 = 비례 간격 114번의 2.5배
  - 짧은 보류(PR #758처럼 수십 초)는 15분 대기
  - 기본 worker(시간당 720행)에서 보류 144~180건(흩기 범위)이면 claim 자리 전부 점유
  - 비례 간격은 10시간 초과 보류가 시간당 약 1번 → 그 지점 약 720건
- (b) `HELD` 상태 + 깨움: 상태 CHECK 마이그레이션 필요, 깨우는 쪽이 해제의 모든 경로를 알아야 함
  - 깨움 대상: 분쟁 해결(payment, order), 정지 해제(account), 잔액 증가(settlement capture 분개)
  - 각 대상: 정산 outbox 인지 의무, 하나라도 누락 시 그 지급은 신호 없이 영구 정지
  - 분쟁 판정은 "분쟁 금액 > 지급 가능액 + 보류금"이라는 여러 값의 함수 → 사건 하나로 해제 판단 불가
  - 깨움 대비 주기 확인까지 두면 결국 (a) + 깨움, 이득은 해제 후 지연(최대 72분)에 한정
- (c) 보류 전용 나이 한도 단독: 시도 한도가 151초에 먼저 발동 → 문제 미해결
- (c′) 인계 전 60일 한도: 29일(`sender_batch_id` window)은 PayPal 미조회 지급에 근거 부재
  - 문서상 분쟁은 협의 20일 + 판정 10일 = 30일 → 29일은 과소
  - 한도 부재 시 승인 때 정한 환율 스냅샷·수취인 프로필 버전으로 몇 달 뒤 송금, 무검토
  - 60일: 문서상 30일의 2배, 항소 기간(문서 미기재)을 덮는 가정
- 29일 한도 유지: 30일 근접 분쟁 지급이 검토로 이동
  - requeue는 `first_enqueued_at` 불변 → 다음 claim에서 즉시 재검토(결과 참고)
- 보류 해제 시 `first_enqueued_at` 갱신: 인계 이력 있는 지급(`UNKNOWN`)이면 30일 window 판단 상실 → 2회 송금 위험
- (g) requeue 시각 갱신: 그 시각이 환율 스냅샷의 나이 → 61일째 requeue 지급이 61일 스냅샷으로 송금
  - ADR-0030의 "저장된 같은 스냅샷" 규칙과 #786의 60일 상한 동시 위반
- (h) 스냅샷 재고정: 스냅샷은 승인 사실
  - `request_payload_sha256`이 금액, 수취인 지문, 프로필 버전을 묶음
  - 같은 키 승인 재요청(`replay`)과 4-eyes(`PAYOUT_APPROVED` 행위자 ≠ requeue 행위자)가 그 사실 기준
  - 재고정 시 승인자가 보지 않은 금액을 requeue 행위자 단독 결정, 60일 사이 변경된 수취인 프로필 재확인 부담
  - 그것은 새 승인, 이미 `NOT_PAID` 종료와 새 지급 요청 경로로 대체
  - ADR-0030도 재시도에 새 스냅샷 미허용
- (i) `provider_batch_id IS NULL` 판정: 생성 요청 뒤 응답 미상(`PROVIDER_UNKNOWN`)이나 재시도 가능 오류 행도 배치 부재
  - 인계 전으로 보면 30일 window 초과 재전송 가능 → 결정 7의 handoff 시각

## 변이 시험

- 방식: 결정마다 해당 부분만 되돌리고 `HeldPayoutReleaseIntegrationTest`, `PayoutDispatchSchedulerTest` 실행

| 되돌린 것 | 결과 |
|---|---|
| `deferHeld`의 `attempt_count` 복원 생략 | ✓ 잡힘, 통합 2건 시도 한도 `NEEDS_REVIEW` |
| 보류 간격을 실패 backoff로 설정 | ✓ 잡힘, 다음 확인 0.86~1.18초, 단위 시험 범위 불일치 |
| 보류를 `retry`로 이연(시도 집계) | ✓ 잡힘, 통합 2건 `NEEDS_REVIEW`, `held` 호출 0 |
| 인계 전 판단을 항상 거짓(29일 유지) | ✓ 잡힘, 40일 보류 검토 이동, 60일 사유 불일치 |
| 인계 전 지급 나이 한도 제거 | ✓ 잡힘, 60일 `APPROVED` 지급 미검토 |
| 취소 아닌 모든 지급을 인계 전으로 판정 | ✓ 잡힘, 29일 `UNKNOWN` 미검토, window 초과 재전송 가능 |
| 취소된 지급도 보류 | ✓ 잡힘, outbox `cancel` 호출 0 |
| 60일 검토 사유를 `MAX_ATTEMPTS_OR_AGE`로 설정 | ✓ 잡힘, 사유 불일치 |
| 보류 간격 1분 하한 제거 | ✓ 잡힘, 다음 확인 0.02~0.03초 |
| 보류 간격 상한 제거 | ✓ 잡힘, 40일 보류 간격 약 4일(48~72분 범위 밖) |
| `deferHeld`의 `provider_batch_id IS NULL` 조건 제거 | ✗ 생존 |

- 생존 사유: worker는 배치 없는 행에만 `held` 호출 → 이 조건은 다른 호출자 방어선
  - 시험 경로 부재, 구현 세부 고정 시험은 미추가
- 이슈 #787(결정 7): 같은 방식으로 한 부분씩 되돌리고 위 시험과 `PayoutStoreIntegrationTest`, `PayoutDispatchApprovalCommitServiceTest` 실행, 9개 모두 검거

| 되돌린 것 | 결과 |
|---|---|
| 인계 전 지급 스냅샷 나이 거절 생략 | ✓ 잡힘, 61일째 requeue 수용(통합·단위) |
| requeue가 인계 전 행 `first_enqueued_at` 갱신 | ✓ 잡힘, 저장소 나이, 40일 스냅샷 나이, 인계 행 시험 |
| worker가 인계 전을 지급 상태 `APPROVED`로 판정(#786) | ✓ 잡힘, requeue 뒤 40일 보류가 29일 한도 검토 |
| worker가 handoff 시각 미기록 | ✓ 잡힘, 생성 요청 순서, 30일 `UNKNOWN` 인계 전 오판 |
| handoff 시각을 매번 덮어씀(`COALESCE` 없음) | ✓ 잡힘, 저장소 시험 |
| V21 채우기가 `MAX_HOLD_AGE` 검토 행을 인계로 판정 | ✓ 잡힘, 마이그레이션 시험 |
| V21 채우기가 `APPROVED` 지급을 인계로 판정 | ✓ 잡힘, 마이그레이션 시험 |
| 인계 가능 행 나이 거절 생략 | ✓ 잡힘, 단위 2건·통합 시험 |
| 나이 한도가 인계 전 여부 무시(항상 29일) | ✓ 잡힘, 단위 3건·40일 통합 |

## 결과

- 분쟁·정지 보류 지급: 해제 시 운영자 조치 없이 1회 송금
  - 회귀 시험: 시도 한도(8)보다 많은 12번 확인 뒤에도 `PENDING`, `attempt_count = 0`, PayPal 송금 요청 0건
  - 해제 후 다음 확인: `COMPLETED`, `CONFIRMED`, 송금 요청 1건
  - 재확인 추가: 1건 그대로
- 관측
  - 보류 행: `last_error_code`에 사유가 남은 `PENDING` 행
  - `payout.dispatch.outcomes{result=held}`: 확인 횟수
  - 검토 사유 `MAX_HOLD_AGE`: PayPal 미인계 지급
  - 보류 행 수 질의: `SELECT last_error_code, count(*) FROM settlement_payout_dispatch_outbox WHERE status = 'PENDING' AND last_error_code IN ('OPEN_DISPUTE','SELLER_ACCOUNT_DISABLED') GROUP BY 1`
- 운영자 절차(결정 7, #787)
  - requeue: `first_enqueued_at` 불변
  - 나이 한도 도달 지급의 requeue: 409 거절, 변경 0건
  - `MAX_HOLD_AGE` 지급: PayPal 지급 내역에서 그 `sender_batch_id` 배치 부재 확인
  - 이어서 `resolve-provider-review`(`NOT_PAID`, 4-eyes)로 `FAILED` 전환, 판매자 재요청
  - 새 지급: 그날 환율로 승인
  - 61일째 requeue 시험: 거절 뒤 보류 해제·worker 3회 실행에도 PayPal 요청 0건
- 비용
  - 보류 지급: 검토 이탈 없이 잔존, 보류 N건은 시간당 약 N번 claim 자리 점유(10시간 초과 보류 기준)
  - 기본 worker 1인스턴스: 시간당 720행 → N 수백 건 시 보통 지급 claim 지연
  - 성능: 측정 0건
- 환율
  - 인계 전 지급: 최대 60일 보류 허용
  - 송금 금액(USD)과 판매자 차감 원화: 승인 때 확정 → 판매자 몫 불변
  - 환율 변동: 플랫폼 부담
  - 이전 상한: 29일

## 롤백

- 코드 복원: 스키마 불변
  - 복원 시 보류가 다시 시도로 집계 → 약 2분 30초 뒤 `NEEDS_REVIEW`
  - 잔존 보류 행(`attempt_count` 낮은 `PENDING`): 이전 규칙 적용
- 설정 변경
  - `ATLAS_PAYPAL_PAYOUT_WORKER_HOLD_RECHECK_MAX_INTERVAL`: 간격 상한
  - `ATLAS_PAYPAL_PAYOUT_WORKER_MAX_HOLD_AGE`: 인계 전 보류 나이 한도
  - `MAX_HOLD_AGE=P29D`: 나이 한도 = 예전 29일
- 결정 7
  - 코드 복원: requeue 재수용 → 즉시 검토 복귀(돈 오지출 0)
  - `provider_handoff_at` 열: 잔존, 이전 코드 미조회
  - 복원 운영 중 생성 요청 행: 열 공백 → 결정 7 재활성 전 V21 채우기 문장 1회 재실행

## 재검토 조건

- 보류 outbox 행 100건 초과 또는 `payout.dispatch.outcomes{result=held}`가 worker claim의 절반 초과 시: `batch-size` 증액 또는 간격 상한 연장, 보류 행 전용 claim 질의 검토
- 분쟁 미종결(`payment_provider_adjustment.status = 'HOLD'`) 상태에서 `MAX_HOLD_AGE` 검토 지급 발생 시: 항소 기간을 PayPal 문서·실제 사례로 확인해 60일 재산정
- 해제 지급 지연 민원 발생 시: 분쟁 해결·정지 해제의 깨움 신호를 (a)에 추가, 주기 확인 유지
- `MAX_HOLD_AGE` 거절 뒤 새 요청 재송금이 월 여러 번 발생 시: "재승인" 조치 검토
- 운영자가 그 절차를 부담으로 보고할 때: 승인 화면 새 스냅샷 표시, 승인자 재승인을 (h) 대신 검토

## 검증 상태

- `측정`: 변이 시험과 결과 절의 보류 / 지급 처리량 계산
- `계산`: 기본 worker 1인스턴스 시간당 720행, 보류 N건의 claim 자리 점유
- `설계상 제외`: 성능 수치(측정 0건), 보류 outbox 100건 초과 부하
- 사용자 승인: 2026-12-14 확인(수용 기준 충족)
