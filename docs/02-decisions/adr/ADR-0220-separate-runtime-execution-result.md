# ADR-0220: 분리 runtime 실행 결과와 rollback 기준

- 상태: 채택
- 날짜: 2026-12-18
- 관련: [#1363](https://github.com/Neo1228/ATLAS/issues/1363), [ADR-0216](ADR-0216-remaining-boundary-classification-and-execution-units.md), [ADR-0208](ADR-0208-checkout-payment-result-process-manager.md), [ADR-0219](ADR-0219-cross-module-transaction-split.md), [EXP-232](../../03-experiments/EXP-232-separate-runtime-verification.md)
- 관련 결정: [D-308](../../00-governance/decision-log.md)

## 문제

- [ADR-0216](ADR-0216-remaining-boundary-classification-and-execution-units.md) 한계 절: 별도 JVM과 DB 기동, 중지, rollback 시험의 신규 실행 0건
- 실행 단위 조건표의 독립 DB 후보 3건(`inventory-location`, 검색 read model, 정산 조회 투영) 중 어느 경계가 별도 JVM과 DB로 실행 가능한지 근거 부재

## 측정 결과

[EXP-232](../../03-experiments/EXP-232-separate-runtime-verification.md), 실제 PayPal Sandbox, location runtime 2개(JVM과 전용 PostgreSQL), 단일 호스트, 최종 run 1회

| 항목 | 값 |
|---|---|
| 기존 3개 시나리오(취소, 반품, 승인 뒤 B JVM 정지) | 175/175 통과 |
| 정지 시나리오(B의 JVM과 DB 정지, 취소와 만료) | 40/40 통과 |
| 정지 중 checkout 상태 | 종결 0건, `CANCEL_PENDING` 유지, process `REMOTE_RELEASE_PENDING` |
| B runtime 준비 뒤 수렴 시간 | 취소 5.8초, 만료 4.6초(정지 20초), 정지 90초 변형은 48.4초와 47.5초 |
| 해제 경로의 PayPal 호출, capture, 환불, 분개 | 0건 |
| 승인 뒤 정지 경로의 PayPal capture | COMPLETED 1건 |
| 교차 모듈 호출 transaction 영역(정적) | order 4, application 4, 이 경로의 클래스 0 |

## 결정

1. `inventory-location`은 별도 JVM과 별도 PostgreSQL로 실행하는 경계로 확정
   - 조건표의 "독립 migration, backup, 복구 주기 요구" 행에 [EXP-232](../../03-experiments/EXP-232-separate-runtime-verification.md) 실행 증거 연결
   - 검색 read model과 정산 조회 투영은 이 ADR의 실행 증거 0건, 조건표 상태 유지
2. 정지의 안전 조건: location runtime 정지 중 checkout을 종결하지 않고 같은 reservation ID로 재시도
   - 취소와 만료는 `REMOTE_RELEASE`, 결제 승인은 `REMOTE_CLAIM` 단계에서 대기
   - 대기 단계는 재시도 횟수(`max-attempts`)에 계산되지 않으므로 정지 시간 상한 0건(8회 한도는 다른 실패 경로에만 적용), 정지 90초 실행에서 `attempts=0` 유지와 `DONE` 수렴 확인
3. rollback 절차: 정지와 내부 claim 복귀의 2단계
   - 1단계 정지: location runtime(JVM과 DB)을 정지, 진행 중 checkout은 위 대기로 수렴 대기, 시작하면 자동 수렴
   - 2단계 복귀: `atlas.order-inventory-reservation.enabled=false`(기본값)로 앱 내부 claim 경로 사용
   - 복귀 전 조건: 분할 예약 workflow가 있는 `checkout_payment_process`의 `PENDING` 0건
     - 근거(코드 읽기): flag가 false이면 `LocationReservationService`가 없어 `REMOTE_RELEASE`와 `REMOTE_CLAIM` 단계가 `OrderException`으로 실패하고 `max-attempts` 8회 뒤 `FAILED`로 종결
4. 정지와 시작 회귀 시나리오 `flow-location-stop-release.mjs`를 `split-location-e2e` 하네스에 유지
   - 취소와 만료 2종 outcome, PayPal 호출 0건, 이중 해제 0건, 앱 DB transaction 나이 표집을 매 회차 검사

## 한계

- 2단계 복귀(`enabled=false`) 실행 증거 0건, 복귀 전 조건은 코드 읽기에서 도출
- 단일 호스트, 시나리오당 1회, `DOWN_S` 20초와 90초 2조건, 정지 방식은 SIGKILL(연결 거절 즉시 응답)
- 네트워크 단절(응답 지연)은 [ADR-0221](ADR-0221-readmodel-separate-runtime-result.md)에서 location B 단절로 추가, 앱 JVM 정지, location A 정지, 결제 시작 뒤 B의 DB 정지 조합 실행 0건
- 만료 경로는 만료 시각을 DB에서 과거로 바꾼 픽스처
- 검색 read model과 정산 조회 투영의 별도 JVM과 DB 실행은 [ADR-0221](ADR-0221-readmodel-separate-runtime-result.md)에서 추가
- 교차 모듈 transaction 동적 표집은 보조 증거, 근거는 정적 건수와 코드
