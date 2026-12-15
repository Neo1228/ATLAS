# ADR-0050: Idempotency-Key 상한 221자

- 상태: Accepted — 구현 추적: [#418](https://github.com/Neo1228/ATLAS/issues/418)
- 날짜: 2026-11-20
- 관련 결정: [ADR-0015](ADR-0015-initial-payment-progression.md)

## 문제

- 같은 checkout 리소스, 진입점별 Idempotency-Key 상한 상이

| 동작 | 상한 | 위치 |
|---|---:|---|
| checkout 생성 | 256 | `CartCheckoutServiceImpl.validate` |
| checkout reconcile | 221 | `CheckoutPaymentServiceImpl.reconcile` |
| checkout cancel | 221 | `CheckoutPaymentServiceImpl.cancel` |

- 222~256자 키 checkout 생성 성공 후 같은 키 결제 상태 확인/취소 호출 시 `INVALID_REQUEST` 거절
- 생성 성공으로 클라이언트의 키 유효 학습, 복구 경로만 차단

## 결정

- checkout 생성 상한 **221자** 하향, 세 진입점 `CartCheckoutServiceImpl.IdempotencyKeys.MAX_LENGTH` 단일 공유

## 왜 256으로 올리지 않는가

- 221자의 **ADR-0015 결정 값**, 임의 숫자 아님
- 내부 suffix(`:void`, `:cancel-reconcile` 등) 부착 시 `VARCHAR(255)` 컬럼 수용 34자 여유
- 256 통일 시 suffix 여유 소멸, 컬럼 폭 충돌
- reconcile, cancel, payment 세 경로 동시 256 상향, 컬럼 폭 확장 요건
- 하향 방향의 세 경로 합의 값 단일 정렬

## 처음 세운 가설이 틀렸던 기록

- 최초 "환불 128자, 129~256자 키 주문 환불 불가" 진단, 재검증 결과 **오류**
- 환불 키 호출자 신규 공급, checkout 키 미재사용
- 128자 초과 환불 키의 환불 진입점 선거절, 저장 컬럼 미도달
- 221자 결제 키 DB 미저장, `stableRequestId`의 `attemptId + ":" + operation` 38자 UUID 해시 생성
- "DB 잘림/오류" 서술 오류
- 실제 결함은 위 표 비대칭 1개, 이 ADR의 해당 1개 한정
- 정정 기록의 이유: 잘못된 진단 기반 221자의 128자 축소 시 **ADR-0015 계약 근거 없는 축소**

## 실패 경로

| 상황 | 동작 |
| --- | --- |
| 221자 이하 | 생성, reconcile, cancel 모두 통과 |
| 222자 이상 | 생성 시점 400 `INVALID_REQUEST` |
| 기존 222~256자 키 생성 checkout | 이 변경 후 reconcile의 221자 제한 차단 → 배포 전 확인 요건 |

## 검증

- `CheckoutBehaviorTest.checkoutCreationRejectsKeysThatReconcileAndCancelWouldRefuse`: 수정 전 실패(결함 재현), 수정 후 통과
- `CheckoutBehaviorTest.checkoutCreationAcceptsTheSharedMaximumKey`: 221자 경계 통과, 222자 거절

## 근거 보강

- 주장: checkout 생성 / reconcile / cancel 세 진입점의 Idempotency-Key 상한을 221자로 단일화하고, 222자 이상 키는 생성 시점 400 `INVALID_REQUEST`로 거절
- 측정 환경/표본: 로컬 개발 DB와 `CheckoutBehaviorTest` 경계 시험 2건(221자 수용, 222자 거절), 운영 DB 표본은 `운영 게이트`, 부하 측정 미해당
- 가정: 222~256자 기존 checkout 키 0건(로컬 확인, 운영은 `운영 게이트`), 내부 suffix 부착 키 전량 221자 이하
- 공식/재계산: 상한 초과 구간 `256 − 221 = 35자`(222~256자 35개 값); `stableRequestId` 38자 = UUID 36자 + 2자; 컬럼 여유 34자는 본문과 일치, 용량 공식 미해당
- 신뢰도/한계: 코드 / 테스트 근거, 운영 데이터는 `운영 게이트`, 128자 초과 키 표본 0건은 로컬 한정; 256 상향 시 컬럼 폭 충돌
- 정본: [capacity-model](../capacity-model.md) §11 기록 형식, 용량 주장 부재로 [capacity-claim-register](../capacity-claim-register.md) 등록 대상 제외

## 검증 상태

- `측정`: `CheckoutBehaviorTest` 경계 시험 2건(221자 수용, 222자 거절)
- `계산`: 상한 초과 구간 35자(222~256자), `stableRequestId` 38자 = UUID 36자 + 2자
- `가정`: 222~256자 기존 checkout 키 0건, 내부 suffix 부착 키 전량 221자 이하
- `운영 게이트`: 운영 DB 표본 확인 전 배포 차단, 수용 기준은 128자 초과 키 0건
- `설계상 제외`: 부하 측정, 상한 초과 구간의 복구 경로 개방

## 한계

- 로컬 개발 DB 128자 초과 checkout 키 0건, 운영 DB는 `운영 게이트`(배포 전 표본 확인)
- 기존 장기 키 데이터 존재 시 checkout 복구 경로 개방 방식의 이 ADR 결정 배제
- 배포 전 확인 후 별도 판단 요건
