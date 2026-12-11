# EXP-189: 정산 조회 투영의 별도 JVM·DB 분리와 원장 대사

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `원장 항목 400/s(주문 100/s × 4), burst 1,200/s 60초; 조회 50/s`, VU `pgbench 8 clients; k6 constant-arrival-rate`, S/P `S2/P2`
- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)

- 상태: ✗ 기본 경로 미도입(필요 조건 H4 반증, 경계값). 가설과 판정 규칙은 첫 측정 전 커밋 `16950c0e`에 고정, 원장 크기 정정은 측정 전 커밋 `b361edd1`
- 결과: 정합성 불변식(H3, H9)은 10회 검증 전부 통과, 시간 값은 호스트 load1 4~33 구간이라 맥락용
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

## 결과

### 조건

- 호스트: 단일 Colima VM, 다른 프로젝트 컨테이너가 같은 호스트에서 가동(load1 4~33), 측정 중 load1을 run마다 기록
- 실스택: 원본 앱 JVM 1대 + 원본 PostgreSQL 18.6, Kafka KRaft 3 broker(12 partition, RF 3, min.insync 2), 투영 JVM 2대(consumer thread 6 + 6), 투영 PostgreSQL 18.6
- 데이터: 원본 항목 200만 행(판매자 1,000명, 상위 10명이 100만 행), 투영 DB에 같은 항목을 `COPY`로 backfill 후 시작
- 부하: pgbench 분개 100건/s(항목 400건/s), 조회 k6 50건/s(잔액 50% + 30일 합계 50%, 판매자 편중)
- load1 규칙 적용: 시작 load1 < 8이고 끝 ≤ 12이면 clean. 실스택 run은 모두 clean 기준 밖(시작 load1 10.6~24.0), 비교 하네스 run은 21개 중 11개가 clean(표의 clean 열)
- 하네스 결함 2건: 비교 하네스 첫 시도는 DB 이름 대소문자 불일치로 무효(수정 후 재실행), `REFRESH`의 오류를 삼켜 A4 refresh 시간 중 세 번째 이후(0.1~0.3 s)는 성공 여부 확인 불가

### 투영 정합성과 장애 주입 (H2, H3, H9)

| 단계 | 주입 | 항목 수(원본 = 투영) | 판매자 불일치 | drift 구간 | 이벤트 없는 항목 |
|---|---|---|---|---|---|
| steady | 100 tps 150 s | 2,060,100 | 0 / 1,000 | 0 | 0 |
| F1 중복 | relay cursor를 3,000건 되돌려 재발행 | 변화 0건(중복 counter 1,376 + 1,624 = 3,000) | 0 | 0 | 0 |
| F2 역전 | 신규 7,900건을 eventSeq 내림차순으로 topic에 직접 발행 | 2,068,000 | 0 | 0 | 0 |
| steady2, 3 | 100 tps 120 s 2회 + 조회 | 2,115,460 / 2,163,596 | 0 / 0 | 0 / 0 | 0 |
| F3 consumer | 투영 2대 90 s 중지 후 재개 | 2,199,252 | 0 | 0 | 0 |
| F4 broker | broker 2번 120 s 중지 후 재개 | 2,246,888 | 0 | 0 | 0 |
| F5 burst | 300 tps(항목 1,184건/s) 60 s | 2,318,080 | 0 | 0 | 0 |
| steady4, 5 | 100 tps 120 s 2회 + 조회 | 2,364,856 / 2,413,200 | 0 / 0 | 0 / 0 | 0 |

- 검증 방식: 판매자별 (지급 가능, 보류, 수수료, 항목 수)를 원본 SQL과 투영 SQL로 뽑아 `diff`(대사 작업과 별개 경로). 10회 모두 차이 0줄
- 대사 작업: 판매자 구간 일치 counter 3,934(첫 가동), 8,874(재시작 뒤), drift 0
- F2의 역전 표본: 같은 판매자 항목이 topic에서 eventSeq 역순으로 도착, 합계 불변이고 워터마크(`last_event_seq`) 감소 0건(통합 시험이 같은 불변식을 고정)

| run | 항목 | lag p50 s | lag p99 s | 투영 조회 p95 ms(서버, 잔액/기간) | k6 p95 ms(전체) | 시작/끝 load1 |
|---|---|---|---|---|---|---|
| steady | 60,100 | 0.28 | 5.58 | 71 / 78 | - | 21.6 / 26.6 |
| steady2 | 47,460 | 0.19 | 0.66 | 14 / 15 | 24.43 | 24.0 / 18.2 |
| steady3 | 48,136 | 0.18 | 0.44 | 10 / 10 | 16.05 | 18.0 / 16.0 |
| steady4 | 47,970 | 0.18 | 0.60 | 12 / 14 | 20.96 | 10.7 / 10.6 |
| steady5 | 48,344 | 0.18 | 0.46 | 8 / 10 | 15.07 | 10.6 / 12.7 |

- steady 첫 run: 투영 JVM 가동 직후(JIT 전, 투영 조회 p95 최대 745 ms)와 load1 21~33이 겹침. p99 5.58 s의 원인은 이 둘 중 무엇인지 확정 불가, 이후 4 run은 p99 0.44~0.66 s
- 조회 지연은 서버 histogram(애플리케이션 처리 시간)과 k6(컨테이너 간 HTTP 포함) 두 값을 같이 기록. k6 값이 20 ms 경계 위아래(24.4, 16.1, 21.0, 15.1)

| 주입 | 최대 relay 대기 항목 | 최대 group lag | lag p99 s | 재개·복구 후 drain 초(맥락용) | relay 실패 |
|---|---|---|---|---|---|
| F3 consumer 90 s 중지 | 72 | 38,155 | 49.4(밀린 항목의 나이) | 31 | 0 |
| F4 broker 120 s 중지 | 208 | 100 | 0.98 | 11 | 0 |
| F5 burst 1,184 항목/s 60 s | 296 | 240 | 2.09 | 10 | 0 |

- F4: min.insync 2, RF 3에서 broker 1대가 멈춰도 idempotent producer가 계속 쓰기, 실패 counter 0, 유실 0

### 원본 비교 (질문 3, 하네스 `compare/`, n = 3, 항목 200만 행, 쓰기 100 tps)

| 암 | 종류 | clean | 쓰기 p50 ms | 쓰기 p95 ms | 잔액 p95 ms | 30일 합계 p95 ms |
|---|---|---|---|---|---|---|
| A0 현행(마감 + 꼬리) | W | 3/3 | 4.02 | 10.20 | - | - |
| A3 outbox 트리거 ON | W | 3/3 | 4.48 | 10.74 | - | - |
| A0 현행 | WR | 3/3 | 3.06 | 7.88 | 23.83 | 14.04 |
| A0h 이력 전체 합산 | WR | 2/3 | 3.09 | 9.34 | 28.33 | 17.05 |
| A1 덮는 인덱스 | WR | 1/3 | 3.06 | 8.72 | 25.63 | 15.57 |
| A2 같은 트랜잭션 upsert | WR | 1/3 | 4.22 | 10.02 | 5.31 | 5.86 |
| A4 materialized view | WR | 1/3 | 4.02 | 9.95 | 5.74 | 5.93 |

- 값은 run 중앙값. W = 쓰기만, WR = 쓰기 + 조회 50건/s(같은 DB). A3의 조회는 투영 DB 담당, 원본 조회 칸 0
- H4 쌍(A0 W 대 A3 W, 같은 round 인접 cell): p50 비 1.057, 1.122, 1.044(중앙값 1.057), p95 비 1.003, 1.053, 1.010
- 순서 효과: round마다 W cell 두 개가 앞이라 W 대 WR 비교는 cell 위치에 오염(W 쪽이 느리게 나옴). A0 W와 A3 W는 서로 인접해 같은 방향 오염 아래서 비교
- H6(조회 50건/s가 원본 쓰기를 악화): A0 WR 쓰기 p95 7.88 ms가 A0 W 10.20 ms보다 낮음 → 악화 관측 0건(위 순서 효과 포함)
- A2: 쓰기 p50 +38%, p95 +27%(A0 WR 기준), 잔액·합계 p95 5~6 ms
- A4: 읽기 5~6 ms. refresh 첫 두 번 3.5 s, 2.9 s, 지연 값은 최대 30 s + refresh 시간
- 근거 범위: 호스트 load1 4~13 구간, 컨테이너 CPU 4개 제한, 같은 round 안 교대 실행

## 가설별 판정

| ID | 결과 | 판정 |
|---|---|---|
| H1 투영 조회 p95 ≤ 20 ms | 서버 p95 8~15 ms(첫 run 제외 4 run), k6 p95 15.1, 16.1, 21.0, 24.4 ms. clean run 0개 | 맥락값만 있음, 반증도 입증도 아님 |
| H2 lag p99 ≤ 5 s | 5 run 중 4 run 0.44~0.66 s, 첫 run 5.58 s(load1 21~33, JVM 가동 직후) | clean run 0개라 반증으로 세지 않음, 첫 run 값은 사실로 기록 |
| H3 drift 0, 합계 일치 | 10회 검증, 판매자 불일치 0, drift 구간 0 | ✓ 지지 |
| H4 outbox 트리거 쓰기 p50 악화 ≤ 10% | 쌍별 1.057, 1.122, 1.044 | ✗ 반증(쌍 하나가 > 1.10, 엄격 해석) |
| H5 현행 잔액 p95 ≤ 20 ms | 23.83 ms(22.30, 23.83, 25.29), A0h 28.33 ms | ✗ 반증(현행 조회가 목표 밖) |
| H6 조회 50건/s가 쓰기 p95를 > 10% 악화 | 악화 0건 | ✗ 반증 |
| H7 A2가 capture p95를 > 30% 악화 | p95 +27%, p50 +38% | 성립 안 함(p95 기준 30% 미달) |
| H8 A4 refresh ≥ 10 s | 3.5, 2.9 s | ✗ 반증(≥ 10 s 아님), 그러나 ≤ 2 s도 아님 |
| H9 중복 2회 전달 시 항목 수 불변 | 3,000건 재발행, 항목 수 변화 0, 중복 counter 3,000 | ✓ 지지 |

## 판정

- 판정: ✗ 기본 경로 미도입. ADR-0103 결정 1(투영 미도입) 유지, A3는 옵트인 전환안으로 남김
- 규칙 적용
  - 필요 조건(H1, H2, H3, H4, H9) 중 H4가 반증: 엄격 해석(쌍 하나라도 > 1.10)에서 1.122. 쌍 중앙값 1.057, p95 비 ≤ 1.053은 10% 안
  - 충분 조건: H5 반증(현행 잔액 p95 23.8 ms > 20 ms) 성립
  - 필요 조건 반증 시 `✗ 기각`이라는 사전 등록 규칙을 그대로 적용
- 해석
  - 정합성(H3, H9)은 3 broker, 중복·역전·consumer 중지·broker 중지·burst 전부 통과
  - 쓰기 악화는 경계(중앙값 +5.7%, 최대 +12.2%)라 n = 3으로는 10% 선의 위아래 판별 불가
  - 읽기 이득은 있음: 현행 잔액 p95 23.8 ms 대 투영 서버 p95 8~15 ms, A2와 A4는 원본에서 5~6 ms를 내지만 A2는 쓰기 p50 +38%, A4는 최대 30 s 오래된 값
- 재검토 조건은 ADR-0167에 수치로 기록

## GUI 증거

- Grafana(공식 Image Renderer, 절대 시각 범위 20:19~20:41 KST, 패널 1~6 중 5개)
  - 투영 lag p99: ![lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp189-panel-1.png)
  - consumer group lag(F3의 38,155건 정점과 회복): ![group lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp189-panel-2.png)
  - relay lag_events(F2 중 relay 정지 구간의 정점): ![relay lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp189-panel-3.png)
  - 투영 조회 p95(첫 가동 직후 745 ms 정점과 안정 구간): ![read p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp189-panel-4.png)
  - 대사 구간 일치(투영 JVM 재시작으로 누적값이 0으로 돌아가는 지점, drift 0 선): ![checksum](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp189-panel-6.png)
- Kafka UI
  - consumer group `atlas-settlement-projection`(멤버 12, 12 partition, total lag 0): ![group](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp189-kafkaui-group.png)
  - topic partition 분포(12 partition, RF 3, ISR 36/36, 판매자 편중으로 partition 8이 82,850건, partition 0이 16,612건): ![topic](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp189-kafkaui-topic.png)
- 시간축 해석 표시: 20:24~20:25 lag 정점은 F1, F2 주입(relay 정지와 재발행)이고 20:31~20:33 정점은 F3

## 보강 측정 사전 등록 (규칙 밖 보강, 첫 보강 run 전)

- 배경: 판정이 걸린 H4는 n = 3이고 쌍 하나가 1.10을 넘어 10% 선의 위아래를 판별하지 못함. 위 판정은 사전 등록 규칙(필요 조건 반증 시 기각)을 그대로 적용한 결과
- 보강 규칙은 사전 등록에 없는 분기이므로 규칙 밖 판단으로 기록. 보강 결과가 판정을 바꿀 수 있는 조건을 아래에 먼저 고정
- 방법: 같은 컨테이너(재기동 없음)에서 A0 대 A3 쓰기 쌍 6개, 쌍 안 순서는 AB/BA 3개씩 난수(시드 189)로 섞음, 쌍마다 시작 load1 기록, 어느 쪽이든 8 이상이면 그 쌍은 clean에서 제외
- 보강 가설 H4b: clean 쌍의 p50 비 중앙값 ≤ 1.10이고 clean 쌍이 5개 이상이며 최대 비 ≤ 1.15
- 보강 반증 조건: clean 쌍 중앙값 > 1.10, 또는 clean 쌍이 5개 미만이면 H4는 결론 불가로 두고 원래 판정(✗ 기본 경로 미도입) 유지
- H4b 성립 시 판정 분기: 필요 조건 H1~H4(H1, H2는 같은 창의 steady 1 run으로 재측정)가 모두 성립하고 충분 조건(H5 반증, 현행 잔액 p95 23.83 ms)이 이미 성립해 있으므로 `✓ 도입(조건부, 옵트인 기본 꺼짐 유지)`로 변경
- 같은 창에서 추가 측정: steady 1 run의 투영 lag p99와 조회 p95(H1, H2 재측정), A3 트리거 비용의 원인 분리(항목 삽입 EXPLAIN의 트리거 시간, capture 트랜잭션당 WAL 바이트)
- 원인 분리의 도구 선택: capture 쓰기 경로는 PostgreSQL 서버 안에서 실행돼 애플리케이션 JVM의 JFR에 잡히지 않음. JVM flamegraph 대신 pev2(EXPLAIN 시각화)와 WAL 바이트로 분리

## 검증 상태

- 정합성 불변식: 실스택 10회 검증(판매자 1,000명 원본 대 투영 `diff`, drift 표, 이벤트 없는 항목 대조) 전부 차이 0
- 통합 시험: 신규 Docker 시험 12건(원본 6, 투영 6)을 같은 명령으로 3회 통과, Docker 없는 신규 시험 9건(계약 2, 소비자 계약 3, 계층 4)과 기존 경계·소유권 시험도 통과
- 시간 값: 호스트 load1 4~33 구간이라 clean 기준을 만족한 실스택 run 0개, 결론은 건수와 불변식으로만 냄
- 비교 하네스: A0~A4 n = 3 중 clean은 A0, A3만 3/3, 나머지는 clean 1~2/3, 암 사이 순서 효과 포함
- 하네스 결함: A4 refresh 3회차 이후 성공 여부 확인 불가, 첫 시도 1회 무효
- 반입 제외: pgbench 원로그, k6 원자료는 저장소 밖(`~/atlas-eva-out`)
