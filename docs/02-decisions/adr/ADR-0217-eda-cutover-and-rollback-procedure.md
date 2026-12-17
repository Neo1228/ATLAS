# ADR-0217: EDA cutover와 rollback 절차

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md), [runbook](../eda-cutover-runbook.md)
- 관련 결정: [D-305](../../00-governance/decision-log.md)

## 문제

- P2와 P3에서 flag 기반 전환 경로가 여러 개 생겼으나 전환 순서와 rollback 기준의 단일 문서 부재

## 결정

1. 경계마다 flag 하나, flag false가 rollback이며 old sync 경로는 rollback 실행 증거 전까지 삭제 금지
2. 전환 전후 shadow 대사 통과를 필수 조건으로 지정
3. 장애 matrix는 실행 증거가 있는 항목만 통과로 표기, 미실행 항목은 미실행으로 유지
4. 절차 정본은 [runbook](../eda-cutover-runbook.md)

## 한계

- 부하 비교와 GUI 증거 미확보, old path 삭제 0건
