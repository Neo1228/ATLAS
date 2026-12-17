# ADR-0218: cutover gate 결과

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [ADR-0217](ADR-0217-eda-cutover-and-rollback-procedure.md), [runbook](../eda-cutover-runbook.md)
- 관련 결정: [D-306](../../00-governance/decision-log.md)

## 문제

- checkout, order, refund process manager의 flag 기본값이 운영 설정에서 true이나 통합 시험의 기본 경로는 기존 동기 경로
- old path 삭제 가능 여부를 증명하는 시험 결과 0건

## 결정

1. 세 flag를 true로 둔 통합 시험을 실행해 결과를 runbook에 기록
2. crash 지점 미수렴, 동시 환불 종료 요청 수, 응답 계약 차이가 1건 이상이므로 old path 삭제와 시험 기본 경로 전환 보류
3. 원인 확정과 수정 전까지 flag false가 rollback 경로이자 시험 기본 경로로 유지
4. 삭제 실험은 반영하지 않고 같은 실패 집합이 변경 0건 코드에서 재현됨을 확인

## 한계

- 실패 원인 확정 0건, 시험 harness가 process worker를 기동하지 않아 생긴 실패와 process 경로 결함의 구분 미수행
