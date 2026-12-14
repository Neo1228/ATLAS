# ADR-0087: consumer 계약, 버전 단조 증가와 멱등 적용

- 상태: Accepted(문서화, 테스트 전용 참조 consumer로 시험)
- 날짜: 2026-11-25
- 관련 결정: [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0076](ADR-0076-reference-consumer-in-tests-only.md), [ADR-0086](ADR-0086-relay-chunked-send-for-first-delivery-order.md)
- 근거: [EXP-091](../../03-experiments/EXP-091-kafka-first-delivery-order.md), [EXP-082](../../03-experiments/EXP-082-event-consumer-contract.md), [EXP-089](../../03-experiments/EXP-089-kafka-outage-repeated.md)

## 문제

- 질문: 토픽 consumer의 relay 순서 보장 가정 가능 여부
- [EXP-091](../../03-experiments/EXP-091-kafka-first-delivery-order.md) 관측
  - broker pause 뒤 낮은 버전의 선행 첫 전달(수정 전 약 7.6% 시행-단계)
  - [ADR-0086](ADR-0086-relay-chunked-send-for-first-delivery-order.md) 수정 후에도 재전달(낮은 버전의 후행 재도착), 재시작, 같은 그룹 리밸런스 잔존
- 목적: consumer 필수 규칙 결정

## 결정 (consumer가 반드시 해야 하는 것)

1. 이벤트 식별자: `(workflowId, aggregateVersion)`(`event-id` header)
   - 같은 식별자는 1회만 적용(적용 표시를 PostgreSQL 같은 consumer 저장소에 보관)
2. workflow 상태: 도착 순서가 아닌 `aggregateVersion`이 **더 클 때만** 변경
   - 이미 더 큰 버전 반영 시 낮은 버전은 상태 불변
   - 부수 효과(알림, 외부 호출, 집계) 신규 생성 금지
   - 도착 순서(offset)로 "마지막 이벤트가 최신" 가정 금지
3. 적용 표시, 상태 갱신, 부수 효과 기록: 단일 트랜잭션
   - offset commit: 그 뒤 별도(at-least-once)
   - 인스턴스 사망과 그룹 리밸런스에도 마지막 commit 이후 재전달 → 1회 적용
4. 효과가 consumer DB 밖(HTTP 호출 등)이면 1~3 불성립
   - 외부 쪽 멱등 키로 `event-id` 사용
   - ADR 시험 범위 밖

## 근거

- [EXP-091](../../03-experiments/EXP-091-kafka-first-delivery-order.md) 9절
  - 참조 consumer(테스트 소스) 확장, 상태를 높은 버전으로만 상승
  - 합성 토픽: 파티션 3, 홀수 workflow는 v2를 v1보다 선행 적재, 일부는 전체 1회 중복 적재
  - 그룹 consumer 2개 중 1개의 비정상 이탈(세션 만료)로 파티션 이전
  - 고친 시험 7회 연속 통과: 최종 상태 전 workflow v2, 효과는 `(workflowId, version)`마다 정확히 1회, 낮은 버전 효과 0
  - 변이(조건 `<` 제거): 시험 검출

## 가정과 한계

- 가정: consumer 저장소 PostgreSQL, 단일 트랜잭션 전제
- 한계
  - consumer 2개, 파티션 3개, crash 1회
  - 세션 6초, 이벤트 60건대
  - 미검토: 부하, 대량 리밸런스, 긴 중단
  - 운영 consumer 미구현([ADR-0076](ADR-0076-reference-consumer-in-tests-only.md))

## 대안과 버린 이유

| 대안 | 버린 이유 |
| --- | --- |
| relay의 완전한 순서 보장 문서화 | 재전달(낮은 버전의 후행 재도착)은 at-least-once에서 잔존, 첫 전달만 보장 |
| consumer의 중복 제거만, 상태는 도착 순서로 갱신 | EXP-091 수정 전 관측(높은 버전 선행)과 재전달에서 상태 역행 |

## 실패 경로와 되돌리기

- 문서 결정, 참조 consumer는 테스트 소스 → 되돌리기는 PR revert뿐
