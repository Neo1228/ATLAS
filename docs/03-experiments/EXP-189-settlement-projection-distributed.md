# EXP-189: 정산 조회 투영의 별도 JVM·DB 분리와 원장 대사

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `원장 항목 400/s(주문 100/s × 4), burst 1,200/s 60초; 조회 50/s`, VU `pgbench 8 clients; k6 constant-arrival-rate`, S/P `S2/P2`
- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)

- 상태: 사전 등록(측정 전). 가설, 판정 규칙, run 수를 첫 측정 전에 고정
- 날짜: 2026-12-11
- 관련: [#1250](https://github.com/Neo1228/ATLAS/issues/1250), [ADR-0103](../02-decisions/adr/ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md), [ADR-0104](../02-decisions/adr/ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0143](../02-decisions/adr/ADR-0143-kafka-ha-and-buffer.md), [EXP-114](EXP-114-seller-statement-projection-and-transition-signals.md)

## 문제

- ADR-0103은 조회 투영 도입을 보류했고 A3(비동기 투영)의 정확성만 확인
  - 측정 규모: 합성 원장 970만 행, 판매자 항목 39만 행
  - 측정값: 잔액 p50 241 ms, 판매자 락을 쥔 환불 분개 p50 191 ms
- 그 뒤 ADR-0104가 판매자 잔액을 "마감 행 + 꼬리"로 바꿈(V10)
  - 현행 잔액 읽기는 판매자 이력이 아니라 마감 이후 꼬리에 비례
  - ADR-0103의 241 ms는 현행 구현의 값이 아님
- 이 실험의 질문 3개
  - 질문 1: 별도 JVM·별도 PostgreSQL의 투영이 목표 3개(조회 p95 20 ms 이하, lag p99 5초 이하, drift 0)를 3 broker Kafka 위에서 달성하는가
  - 질문 2: 원본 쓰기 경로(capture p50/p95)의 악화율이 ADR-0103 H4(10% 이하) 안인가
  - 질문 3: 현행(마감 + 꼬리) 대비 투영의 이득이 있는가: 조회 지연, 조회가 원본 쓰기에 주는 간섭
- 결정 대상: ADR-0103 결정 1(투영 미도입) 유지 또는 수치로 대체

## 범위 밖

- 병합 전 운영 SLO 주장
- 원장 외 도메인 이벤트 추가
- 다중 host 측정(단일 host, Colima VM 안의 컨테이너)

## 구현(측정 대상)

| 구성 | 내용 |
|---|---|
| 원본 outbox | V41 `settlement_entry_event`: 판매자 귀속 항목 삽입과 같은 트랜잭션에서 (tx_id, 항목 id, 판매자 id) 기록. 트리거는 만들고 꺼 둠, 켜기 전 비용 0 |
| relay | `SettlementEntryEventWorker`: lease, xmin 안전 읽기, topic `atlas.settlement.ledger-entries`(12 partition, RF 3, min.insync 2), key = sellerId |
| 투영 JVM | 모듈 `atlas-settlement-projection`: ledgerEntryId 유일 제약으로 중복 제거, `GREATEST`로 워터마크 전진, 일별 합과 판매자 잔액 |
| 투영 DB | 별도 PostgreSQL 18.6, 원본 DB 직접 읽기 0건 |
| 대사 | relay가 30초 간격으로 구간 (from, to]의 판매자별 (항목 수, 부호 있는 금액 합, 항목 hash xor)를 같은 key로 항목 뒤에 발행, 투영이 같은 구간을 자기 표에서 계산해 비교, 불일치 구간을 `settlement_projection_drift`에 기록 |
| coverage audit | 원장 항목마다 이벤트 존재 여부를 1분 간격으로 대조(트리거 누락 탐지) |

## 트래픽 가정

| 항목 | 값 | 산식·근거 | 재검토 조건 |
|---|---|---|---|
| 원장 항목 | 400건/s | peak 주문 100건/s × 4 | 원장 항목 종류 추가 |
| 일 항목 | 345만 건, 1년 약 12.6억 건 | 400 × 8,640 = 3,456,000 | peak 지속 시간 실측 |
| 판매자 | 1,000명, 상위 1%(10명)가 항목 50% | 이슈 #1250 가정 | 실제 판매자 분포 확인 |
| 조회 | 50건/s, 잔액 50% + 30일 합계 50% | 판매자 대시보드 peak | 조회 가정 변경 |
| burst | 1,200건/s 60초 | peak의 3배 | 실제 burst 관측 |
| partition | 12, RF 3, min.insync 2 | #1249 공통 가정 | 실측 Tc가 100건/s 미만 |
| 이벤트 크기 | 약 400 B | 계약 샘플 | 실측 평균이 2배 초과 |

- 상태: 모두 `✓ 결정(가정)`, 실측으로 대체

## 대안 비교 설계 (질문 3)

- 같은 가정 부하: 원본 DB에 분개 100건/s(항목 400건/s), 8 clients, 판매자 편중, 조회 50건/s 동시
- 원장 크기: 항목 200만 행 적재(최상위 판매자 10명 각 10만 행, 일반 990명 각 약 1천 행)
- 암(arm)

| 암 | 원본 DB 변경 | 조회가 읽는 곳 |
|---|---|---|
| A0h | 없음, 이력 전체 합산(ADR-0103 기준선, V10 이전 질의) | 원본 |
| A0 | 없음, 현행 마감 행 + 꼬리(V10) | 원본 |
| A1 | 덮는 인덱스 `(seller_id, account_code, entry_side) INCLUDE (amount_won)` | 원본 |
| A2 | 항목 `AFTER INSERT` 트리거가 `(판매자, 계정, 차대, 일)` 행을 upsert | 원본 |
| A3 | V41 outbox 트리거 ON(비동기 투영, 조회는 별도 DB) | 투영 DB |
| A4 | materialized view `(판매자, 계정, 차대, 일)` + 30초 간격 `REFRESH CONCURRENTLY` | 원본 |

- 암마다 n = 3 run, run 하나 = 같은 window 안 90초(앞 15초 제외)
- 쓰기 지연은 pgbench 트랜잭션 로그(`-l`)의 p50, p95. 조회 지연은 별도 pgbench 로그
- 암마다 새 데이터베이스(`CREATE DATABASE ... TEMPLATE`)에서 시작해 암 사이 오염 0건
- 쓰기만 도는 쌍(A0 쓰기 단독, A3 쓰기 단독)을 같은 window에서 교대 측정해 H4 악화율 계산
- 지연의 판단 근거는 같은 window 쌍의 비, 절대값은 맥락용

## 가설과 반증 조건 (측정 실행 전 등록)

| ID | 가설 | 반증 조건(수치) |
|---|---|---|
| H1 | 투영 조회(잔액, 30일 합계) p95 ≤ 20 ms, 항목 200만 행 투영에서 조회 50건/s | 어느 clean run이든 p95 > 20 ms |
| H2 | 투영 lag p99 ≤ 5 s(정상 400건/s 지속 3 run) | 어느 clean run이든 p99 > 5 s |
| H3 | 정상, 중복 2회 전달, 순서 역전, consumer 중지·재개, broker 1대 중지 뒤 모든 판매자의 원본 합계 = 투영 합계, drift 구간 0 | 불일치 판매자 1명 이상 또는 drift 구간 1건 이상 |
| H4 | V41 outbox 트리거 ON의 capture 쓰기 p50 악화 ≤ 10%(ADR-0103 H4와 같은 기준) | 같은 window 쌍 p50 비 > 1.10 |
| H5 | 현행 A0 잔액 조회는 최상위 판매자(항목 10만 행)에서도 p95 ≤ 20 ms(ADR-0104 효과) | A0 조회 p95 > 20 ms |
| H6 | 조회 50건/s를 원본이 맡을 때 원본 capture p95 악화 > 10%(읽기 간섭) | 악화 ≤ 10% |
| H7 | A2(같은 트랜잭션 투영)는 편중 부하에서 capture p95를 30% 넘게 악화(ADR-0103 H5 재현) | 악화 ≤ 10% |
| H8 | A4 refresh 1회 ≥ 10 s(항목 200만 행) | refresh ≤ 2 s |
| H9 | 중복 2회 전달 시 투영 항목 수 불변(중복 counter = 전달 중복 수) | 항목 수 변화 1건 이상 |

- H5, H6은 "투영이 필요한가"를 가르는 가설: H5 성립과 H6 반증이 함께 나오면 조회 쪽 이득 0

## 판정 규칙 (측정 전 고정)

- 투영 도입 `✓`의 필요 조건: H1, H2, H3, H4, H9 모두 성립
- 투영 도입 `✓`의 충분 조건(위 필요 조건에 더해, 둘 중 하나): H5 반증(현행 조회 p95 > 20 ms) 또는 H6 성립(원본 쓰기 간섭 > 10%)
- 필요 조건은 성립하지만 충분 조건 0개: `✗ 기본 경로 미도입`, ADR-0103 결정 1 유지, 재검토 트리거를 수치로 기록. 구현은 옵트인(트리거 꺼짐, relay 꺼짐)으로 유지
- 필요 조건 중 하나라도 반증: `✗ 기각`, 반증된 가설과 수치 기록
- A2는 H7 성립 시 `✗`, A4는 H8 성립 시 `✗`, A1은 쓰기 p50 악화 > 10%이면 `✗`(ADR-0103 H4)
- 동률 처리: 비교 대상 중 필요 조건 통과가 A3뿐이면 A3와 A0만 비교
- 호스트 load1 > 12 run은 `contaminated-load`로 제외, 시작 load1 < 8이 아닌 run은 머리 수치 제외

## 장애 주입 (실스택, 3 broker, 투영 JVM 2대 × consumer thread 6 = 12)

| ID | 주입 | 판정 값 |
|---|---|---|
| F1 | 같은 이벤트 2회 전달: relay cursor를 되돌려 최근 이벤트를 다시 발행 | 중복 counter 증가분 = 되돌린 항목 수, 투영 항목 수 불변, drift 0 |
| F2 | 순서 역전: 신규 이벤트를 eventSeq 내림차순으로 같은 topic에 직접 발행(실제 항목) | 최종 잔액 = 원본, 워터마크 감소 0, drift 0 |
| F3 | consumer 2대 모두 중지 90초 후 재개 | 재개 후 lag 0까지 시간(맥락용), drift 0 |
| F4 | broker 1대 중지 120초(min.insync 2, RF 3) | relay 실패 counter, lag 최대, 복구 시간(맥락용), 유실 0, drift 0 |
| F5 | burst 1,200건/s 60초 | lag 최대, 회복 시간(맥락용), drift 0 |

- 결론은 건수와 불변식, 시간 값은 맥락용
- 각 주입 뒤 판매자별 원본 합계와 투영 합계를 SQL로 직접 비교(대사 작업과 별개 경로)

## 사전 등록 정정 (첫 측정 전)

- 원장 크기를 항목 400만 행에서 200만 행으로 낮춤(H1, H5, H8의 크기 표기 동반 수정)
  - 이유: 호스트 전체 잠금 창 안에 암 7개 × 3 run을 넣기 위해 템플릿 DB 복사 시간 단축
  - 영향: 최상위 판매자 항목 20만 행에서 10만 행(ADR-0103 100k 칸과 같은 크기). 판정 규칙 불변
- 정정 시각은 이 커밋이며 측정 run 0건 상태

## 검증 상태

- 사전 등록 시점의 실행: 통합 시험과 계약 시험(Docker 없는 것)만 통과, 측정 run 0건
- 측정 전제: 호스트 전체 잠금(`measure-lock.sh`) 구간만, load1 공변량 기록
- 가정값: 트래픽 표 전부 `✓ 결정(가정)`, 실측 대체 대상
- 결과, 판정, GUI 증거는 이 문서의 이후 커밋에서 같은 절 구조로 추가
