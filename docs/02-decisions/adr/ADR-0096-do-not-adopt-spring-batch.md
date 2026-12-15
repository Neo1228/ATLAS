# ADR-0096: Spring Batch 미도입

- 상태: Accepted(에이전트 제안, 사용자 승인 2026-12-14, 결정 로그 D-175, `운영 게이트`)
- 날짜: 2026-11-26
- 관련 결정: [ADR-0031](ADR-0031-bounded-application-scheduler.md), [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md)
- 근거: [EXP-107](../../03-experiments/EXP-107-balance-report-import-scale.md)

## 문제

- Spring Batch 도입 이점 후보: 두 부류
  - ① `@Scheduled` 메서드 15개(13개 클래스, 2026-11-26 `git grep` 기준)
  - ② PayPal 잔액 보고서 가져오기(CSV 최대 10 MiB, 10,000행)
- 새 dependency: 필요성과 대안 확인 의무(`AGENTS.md`)

## 결정

- Spring Batch 미도입
- 재검토 조건 중 하나의 측정 확인 시 재판단
- Spring Batch 제공 기능(청크 재시작, skip/retry 정책, 작업 이력): 두 부류가 이미 다른 방식으로 보유, 또는 불요

### 작업 종류별 판단(2026-11-26 `main` `4793d92c`)

| 부류 | 작업 | 이미 하는 방식 | Batch가 더하는 것 | 판단 |
|---|---|---|---|---|
| lease/claim 폴링 | `PaymentRecoveryScheduler`, `PayPalWebhookRetryScheduler`, `PayoutDispatchScheduler`, `ReservationEventScheduler`, `LocationReservationScheduler`, `LocationRestockScheduler`(6개) | 행 단위 claim과 lease, 같은 DB에서 여러 인스턴스 경쟁에도 한 행은 한 번만 | 부재. 끝나지 않는 큐 소비, "끝나면 재시작" 모델 부적합 | 미해당 |
| 만료, 정리 sweep | `AdmissionTombstoneMaintenanceWorker`, `AuthThrottleMaintenanceScheduler`, `InventoryReservationExpiryScheduler`, `CheckoutFinalizationScheduler` | 제한된 batch 크기, `SKIP LOCKED`, 지표 | 이력 테이블뿐. sweep 1회 몇 ms~초, 다음 주기 동일 작업 반복 | 미해당 |
| 지표 gauge | `ScheduledExpiryMetricsScheduler`, `ReturnInspectionMetrics`, `PayoutRiskMetrics` | 주기적 count 질의 | 부재 | 미해당 |
| 유한 데이터셋 가져오기 | 잔액 보고서(`PayPalBalanceReportRunIngestionService`) | 보고서 SHA-256 중복 방지, 메모리 내 파싱 후 **한 트랜잭션** 저장(`createRunIfAbsent`) | 청크 재시작, skip | 아래 측정 |

- 분류 근거: 클래스 이름과 코드 키워드(`claim`, `lease`, `SKIP LOCKED`, `@Scheduled`) 판독
- 검증 범위: 클래스별 줄 단위 전수 검증 아님

### 잔액 보고서 측정(EXP-107, 9,999행·518,147바이트)

| 측정 | 값 |
|---|---|
| 첫 가져오기 소요 | 0.9~3.6초(중앙값 2.1초) |
| 같은 보고서 다시 올림(중복) | 0.3~0.6초, 행 수 변화 0 |
| 힙 증가 | 12~67 MiB |
| 2,000행 보고서의 500행째 삽입 강제 실패 | 실행 수 4→4, 행 수 16,009→16,009(Spring 트랜잭션 안) |

- 측정: n=5, 한도 크기 10,000행
- 한도 크기 재가져오기 비용: 최악 약 4초, 청크 재시작 절감 시간이 이 값 미만
- 중간 실패 시 잔여 상태 0, 부분 실행 복구 불요. 같은 보고서 재업로드로 충분
- 호스트 부하 9~30 변동(다른 에이전트 실험과 같은 머신), 시간 값은 맥락용
  - 결론 근거: 상한이 한도(10,000행)로 정해진 점, 원자성 확인

## 대안과 버린 이유

| 대안 | 버린 이유 |
|---|---|
| 잔액 보고서 가져오기를 Spring Batch 잡으로 | 청크 재시작 절감 최악 4초, 잔여 상태 0. 새 dependency와 `BATCH_*` 테이블, SHA-256 이중 관리 |
| 폴링 worker를 Batch `JobLauncher` 반복으로 | 끝나지 않는 lease 큐 소비의 "끝나는 잡" 흉내, 인스턴스 간 경쟁 규칙(ADR-0031) 재검증 |
| 미도입 | **채택.** 문제 규모는 `가정`(EXP-107 합성 9,999행 기준) |

## 결과와 한계

- 재검토 조건(하나라도 측정 확인 시)
  1. 한 작업 10분 초과, 또는 실패 뒤 재실행 비용이 업무상 비허용인 데이터셋(예: 판매자 수만 명 정산서 일괄 생성)
  2. 보고서 한도(10,000행, 10 MiB) 대폭 상향 요구
  3. 작업 실행 이력과 재시작의 운영자 화면 요구
- 한계: 단일 DB, 합성 CSV(전부 `Sale`, 일치 후보 mock), PayPal 실제 보고서 아닌 데이터 측정 기반
  - Spring Batch 6 동작(재시작, 자원 없는 저장소): 공식 문서 요약 수준 확인, 직접 시험 부재
  - Spring Boot 4.1.2 호환 조합: 시험 부재
- 사용자 승인: 2026-12-14 확인

## 실패 경로와 되돌리기

- 문서만 변경, 되돌릴 코드와 dependency 부재
- 결정 번복: 새 ADR에 재검토 조건 측정 첨부

## 검증 상태

- 잔액 보고서 처리: `측정`(EXP-107, 9,999행 / 518,147바이트, 합성 CSV)
- 실제 PayPal 보고서 / 다중 DB: `설계상 제외`(합성 데이터, 단일 DB)
- Spring Batch 6 재시작 / Boot 4.1.2 호환: `추가 검증`(공식 문서 요약만, 직접 시험 부재)
- 사용자 승인: 2026-12-14 확인
