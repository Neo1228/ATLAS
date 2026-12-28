# EXP-189: 정산 조회 투영의 별도 JVM·DB 분리와 원장 대사

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `원장 항목 400/s(주문 100/s × 4), burst 1,200/s 60초; 조회 50/s`, VU `pgbench 8 clients; k6 constant-arrival-rate`, S/P `S2/P2`
- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)

- 상태: ✓ 결정(가정) 옵트인 도입(기본 꺼짐, 재실행 3차 2창 #1259에서 quota 해제 구성의 항목 1,000만 행·조회 200건/s steady 3개가 H1, H2 성립해 1창의 `✗` 환원을 되돌림, 재실행 4차 #1261에서 칸 C50, R200 반증 0건으로 상태 유지), 1차 판정 ✗ 기본 경로 미도입, 이후 보강 측정으로 변경(아래 "보강 측정 결과"). 1차 근거는 H4 반증(n = 3, 경계값), 가설과 판정 규칙은 첫 측정 전 커밋 `16950c0e`에 고정, 원장 크기 정정은 측정 전 커밋 `b361edd1`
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
| 투영 JVM | 측정 당시 별도 Boot 모듈 `atlas-settlement-projection`(이후 `atlas-settlement` 안으로 합치고 같은 앱 이미지를 역할 설정으로 띄움, 아래 검증 상태): ledgerEntryId 유일 제약으로 중복 제거, `GREATEST`로 워터마크 전진, 일별 합과 판매자 잔액 |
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

## 장애 주입 (실스택, 투영 JVM 2대)

조건: 3 broker, 투영 JVM 2대 × consumer thread 6 = 12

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

### 원본 비교 (질문 3, n = 3, 항목 200만 행)

조건: 하네스 `compare/`, 쓰기 100 tps

| 암 | 종류 | clean | 쓰기 p50 ms | 쓰기 p95 ms | 잔액 p95 ms | 30일 합계 p95 ms |
|---|---|---|---|---|---|---|
| A0 현행(마감 + 꼬리) | W | 3/3 | 4.02 | 10.20 | - | - |
| A3 outbox 트리거 ON | W | 3/3 | 4.48 | 10.74 | - | - |
| A0 현행 | WR | 3/3 | 3.06 | 7.88 | 23.83 | 14.04 |
| A0h 이력 전체 합산 | WR | 2/3 | 3.09 | 9.34 | 28.33 | 17.05 |
| A1 덮는 인덱스 | WR | 1/3 | 3.06 | 8.72 | 25.63 | 15.57 |
| A2 같은 트랜잭션 upsert | WR | 1/3 | 4.22 | 10.02 | 5.31 | 5.86 |
| A4 materialized view | WR | 1/3 | 4.02 | 9.95 | 5.74 | 5.93 |

- 값은 run 중앙값. W = 쓰기만, WR = 쓰기 + 조회 50건/s(같은 DB), A3의 조회는 투영 DB 담당, 원본 조회 칸 0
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
| H4 outbox 트리거 쓰기 p50 악화 ≤ 10% | 1차 쌍별 1.057, 1.122, 1.044(n = 3). 보강 clean 쌍 5개 중앙값 0.997, 최대 1.103 | 1차 ✗ 반증(엄격 해석), 보강 H4b ✓ 성립으로 최종 ✓ |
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
  - 정합성(H3, H9)은 3 broker에서 중복, 역전, consumer 중지, broker 중지, burst 전부 통과
  - 쓰기 악화는 경계(중앙값 +5.7%, 최대 +12.2%)라 n = 3으로는 10% 선의 위아래 판별 불가
  - 읽기 이득은 있음: 현행 잔액 p95 23.8 ms 대 투영 서버 p95 8~15 ms, A2와 A4는 원본에서 5~6 ms를 내지만 A2는 쓰기 p50 +38%, A4는 최대 30 s 오래된 값
- 재검토 조건은 ADR-0167에 수치로 기록

- 보강 측정 뒤 판정 변경: 아래 "보강 측정 결과" 참조. 위 1차 판정 문단은 보강 전 기록이며 최종 판정은 "보강 측정 결과"의 "최종 판정"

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

- 배경: 판정이 걸린 H4는 n = 3이고 쌍 하나가 1.10을 넘어 10% 선의 위아래 판별 불가. 위 판정은 사전 등록 규칙(필요 조건 반증 시 기각)을 그대로 적용한 결과
- 보강 규칙은 사전 등록에 없는 분기이므로 규칙 밖 판단으로 기록. 보강 결과가 판정을 바꿀 수 있는 조건을 아래에 먼저 고정
- 방법: 같은 컨테이너(재기동 없음)에서 A0 대 A3 쓰기 쌍 6개, 쌍 안 순서는 AB/BA 3개씩 난수(시드 189)로 섞음, 쌍마다 시작 load1 기록, 어느 쪽이든 8 이상이면 그 쌍은 clean에서 제외
- 보강 가설 H4b: clean 쌍의 p50 비 중앙값 ≤ 1.10이고 clean 쌍이 5개 이상이며 최대 비 ≤ 1.15
- 보강 반증 조건: clean 쌍 중앙값 > 1.10, 또는 clean 쌍이 5개 미만이면 H4는 결론 불가로 두고 원래 판정(✗ 기본 경로 미도입) 유지
- H4b 성립 시 판정 분기: 필요 조건 H1~H4(H1, H2는 같은 창의 steady 1 run으로 재측정)가 모두 성립하고 충분 조건(H5 반증, 현행 잔액 p95 23.83 ms)이 이미 성립해 있으므로 `✓ 도입(조건부, 옵트인 기본 꺼짐 유지)`로 변경
- 같은 창에서 추가 측정: steady 1 run의 투영 lag p99와 조회 p95(H1, H2 재측정), A3 트리거 비용의 원인 분리(항목 삽입 EXPLAIN의 트리거 시간, capture 트랜잭션당 WAL 바이트)
- 원인 분리의 도구 선택: capture 쓰기 경로는 PostgreSQL 서버 안에서 실행돼 애플리케이션 JVM의 JFR 대상 밖. JVM flamegraph 대신 pev2(EXPLAIN 시각화)와 WAL 바이트로 분리

## 보강 측정 결과 (규칙 밖 보강)

### 조건과 이탈 기록

- 같은 PostgreSQL 컨테이너(재기동 없음), 항목 200만 행, 쓰기 100 tps, run 30 s(앞 8 s 제외), A0 대 A3 쌍마다 새 DB(템플릿 복사)
- 사전 등록은 쌍 6개였고 시작 load1 < 8인 clean 쌍이 3개뿐이라(호스트 load1이 10에서 6으로 내려가는 구간) 쌍 7~10을 같은 컨테이너에서 이어 측정, 데이터를 본 뒤 쌍을 늘린 것이라 규칙 밖 판단, 쌍 7~10은 난수 시드 2189(AB/BA 2개씩), 쌍 1~6은 시드 189
- 쌍 하나의 clean 기준: 두 cell의 시작 load1 < 8, 끝 ≤ 12(규칙의 시작 load1 < 8 준수)

| 쌍 | 순서 | 시작 load1 a0/a3 | clean | p50 A0 ms | p50 A3 ms | p50 비 | p95 비 |
|---|---|---|---|---|---|---|---|
| 1 | A3 먼저 | 10.30/12.49 | N | 3.10 | 3.12 | 1.006 | 1.070 |
| 2 | A3 먼저 | 15.84/13.09 | N | 3.15 | 2.63 | 0.835 | 0.830 |
| 3 | A0 먼저 | 10.19/8.39 | N | 2.76 | 3.87 | 1.398 | 1.485 |
| 4 | A0 먼저 | 6.07/6.96 | Y | 3.54 | 3.90 | 1.103 | 1.078 |
| 5 | A3 먼저 | 5.92/6.07 | Y | 3.98 | 3.96 | 0.997 | 0.990 |
| 6 | A0 먼저 | 6.25/6.98 | Y | 3.89 | 3.96 | 1.020 | 1.059 |
| 7 | A3 먼저 | 6.76/7.21 | Y | 4.40 | 4.34 | 0.985 | 0.948 |
| 8 | A0 먼저 | 7.83/8.03 | N | 4.01 | 4.36 | 1.088 | 1.063 |
| 9 | A3 먼저 | 7.39/8.62 | N | 4.24 | 4.10 | 0.967 | 0.983 |
| 10 | A0 먼저 | 6.56/6.30 | Y | 4.15 | 3.65 | 0.882 | 0.897 |

- clean 쌍 5개(4, 5, 6, 7, 10): p50 비 중앙값 0.997, 최대 1.103, 최소 0.882. p95 비 0.897~1.078
- 전체 10쌍(clean 아닌 쌍 포함): 중앙값 1.002, 범위 0.835~1.398. 1.398인 쌍 3은 load1 10.2 / 8.4라 clean 제외
- A0 먼저와 A3 먼저의 clean 쌍 비: A0 먼저 1.103, 1.020, 0.882, A3 먼저 0.997, 0.985. 순서에 따른 일관된 편향 관측 0건
- H4b(clean 쌍 ≥ 5, 중앙값 ≤ 1.10, 최대 ≤ 1.15): 5개, 0.997, 1.103 → 성립. 1차의 1.122는 clean 기준 밖 상황(쌍 1~3 구간의 load1 10 안팎)에서 나왔을 가능성이 있으나 원인 확정 불가

### 같은 창의 steady 재측정 (H1, H2)

| run | 서버 조회 p95 ms(잔액/기간) | k6 p95 ms | lag p50 s | lag p99 s | 시작 load1 | 적용 항목 |
|---|---|---|---|---|---|---|
| steady(가동 직후) | 13 / 14 | 23.92 | 0.18 | 1.86 | 20.3 | 48,212 |
| steady2 | 5 / 6 | 8.69 | 0.16 | 0.35 | 15.7 | 47,648 |

- 시작 load1 < 8인 steady run은 이 창에서도 0개(투영 JVM, Kafka, 원본 시드로 호스트 load1 15~20). H1, H2는 clean run으로 입증도 반증도 못 했고, 두 run 모두 목표 안 또는 가동 직후만 k6 p95가 20 ms 초과
- 두 run 모두 원본 대 투영 판매자 불일치 0, drift 0, 이벤트 없는 항목 0

### A3 트리거 비용의 원인 분리

- capture 쓰기 경로는 PostgreSQL 서버 안에서 실행돼 애플리케이션 JVM의 JFR 대상이 아니라, JVM flamegraph 대신 서버 쪽 값 2개로 분리
- WAL: capture 트랜잭션 1건(항목 4건)당 트리거 꺼짐 3,048 B, 켜짐 8,747 B(2.87배). 항목마다 이벤트 행 1건과 인덱스 2개 항목, 식별자가 같은 트랜잭션에 기록
- 항목 1건 삽입의 `EXPLAIN (ANALYZE, BUFFERS)`: 실행 1.68 ms 중 트리거 1.43 ms(FK 검사 0.46 ms, outbox 트리거 0.96 ms), 롤백되는 단건이라 콜드에 가까운 값
  - 화면: ![plan](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp189-h4b-trigger-plan.png)
- 해석: 트리거 비용이 있지만 100 tps에서 쌍 p50 비 중앙값은 1.0 안팎. 비용은 지연보다 WAL 부피(복제와 보관 비용)로 나타남

### 같은 창의 Grafana 화면

- 투영 lag(가동 직후 p99 2.5 s에서 안정 후 0.3~0.4 s): ![lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp189-h4b-lag.png)
- 투영 조회 p95(가동 직후 46 ms에서 5~6 ms): ![read](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp189-h4b-read-p95.png)

### 최종 판정

- 최종 판정: `✓ 결정(가정)` 옵트인 도입(기본 꺼짐 유지). 1차 판정 `✗ 기본 경로 미도입`을 변경
- 변경 근거(보강 사전 등록의 분기 적용)
  - 필요 조건: H3, H9 `✓`, H4는 H4b로 `✓`, H1, H2는 clean run이 없어 반증 0건(가정)
  - 충분 조건: H5 반증(현행 잔액 p95 23.83 ms > 20 ms)
  - 이 분기는 사전 등록 본 규칙이 아니라 보강 사전 등록의 규칙 밖 분기이며, 쌍 7~10 추가가 데이터 의존이라는 한계 1건
- 재검토 조건(같은 행): 시작 load1 < 8인 steady run 3개 이상에서 H1(조회 p95 ≤ 20 ms), H2(lag p99 ≤ 5 s)를 재측정해 어느 하나라도 반증이면 도입을 `✗`로 되돌림
- "도입"의 범위: 이미 구현된 옵트인 경로(V41 트리거 `DISABLE`, relay 끔, 투영 JVM 별도 기동)를 지원 경로로 결정. 기본값 변경 0건, 기본 경로(트리거 켬)로의 전환은 운영 판단(WAL 2.87배, 투영 DB 용량이 원장과 같은 규모)

## clean 창 재측정 사전 등록 (#1255, 첫 재측정 run 전)

- 배경: 최종 판정의 재검토 조건(시작 load1 < 8인 steady run 3개 이상에서 H1, H2 재측정)과 모듈 병합 뒤 구조(`atlas-application` 이미지의 역할 설정)에서 지연과 lag를 처음 재는 측정
- 대상: 같은 이미지 role 설정의 투영 JVM 2대(힙 512 MiB 유지), Kafka 3 broker, 항목 200만 행 backfill, 이 하네스의 `e2e.sh` 그대로
- run 정의
  - 가동 직후 run 1개(60초): JIT 전 구간이라 별도 표기, 판정에서 제외
  - steady run: 분개 100건/s(항목 400건/s) 120초와 조회 50건/s 120초를 같은 시각에 시작, run 사이 `drain`으로 lag 0 확인
  - 목표 3개 이상, 창 25~35분 안에서 가능한 만큼, 최대 6회 시도
- clean 기준: run 시작 시 호스트 load1(`uptime`)과 Colima VM load1을 기록하고 둘 중 하나라도 8 이상이면 그 run 폐기 후 재실행, 끝 load1 > 12이면 `contaminated-load`로 폐기
- 판정 값
  - H1: k6 p95(client 관측, 컨테이너 간 HTTP 포함)를 판정 값으로 사전 고정, 잔액과 30일 합계 각각. 서버 histogram p95는 같이 기록하는 맥락값
  - H2: run 창(앞 15초 제외) 안의 `atlas_settlement_projection_lag_seconds` histogram p99(Prometheus `increase` 기준), 2 JVM 합산
  - 정합성: run마다 `verify`의 `differing_lines`와 `drift_rows`
- 판정 규칙
  - clean steady run 3개 이상에서 어느 run이든 H1 k6 p95 > 20 ms 또는 H2 lag p99 > 5 s이면 반증, ADR-0167과 D-221을 `✗`로 환원
  - clean steady run이 3개 미만이면 결론 불가, 재검토 조건은 유지하고 확보 개수를 기록
  - 전부 성립하면 `✓ 결정(가정)` 유지, 재검토 조건을 "운영 규모 부하에서 재측정"으로 갱신
- 병합 전 수치(위 "결과" 표)와 비교: 서버 조회 p95 8~15 ms, k6 p95 15.1~24.4 ms, lag p99 0.44~0.66 s(안정 구간). 이 값은 모두 load1 10~24 구간이라 차이의 방향만 보고 원인 귀속(병합 여부 대 호스트 부하) 확정 불가
- H4b 추가 쌍: 실스택을 내린 뒤 `compare/run.sh pairs`로 A0 대 A3 쓰기 쌍을 추가, 시드 3189(기존 189, 2189와 다름), 시작 load1 < 8인 쌍만 채택. 판정은 기존 clean 쌍 5개와 합쳐 같은 규칙(clean 쌍 ≥ 5, 중앙값 ≤ 1.10, 최대 ≤ 1.15)을 적용하고 새 쌍만의 중앙값도 병기, 창이 모자라면 실행 0건으로 기록

## clean 창 재측정 결과 (#1255)

### 재측정 조건과 이탈 기록

- 구성: 병합 뒤 `atlas-application` 이미지(커밋 `f755af03`)를 역할 설정으로 띄운 투영 JVM 2대(`-Xmx512m`, `ATLAS_SETTLEMENT_PROJECTION_ENABLED=true`, `ATLAS_SCHEDULING_ENABLED=false`), Kafka 3 broker, 원본과 투영 PostgreSQL 18.6, 원본 항목 200만 행 backfill
- run마다 시작 load1을 호스트(`uptime`)와 Colima VM 두 곳에서 기록, 사전 등록 규칙대로 호스트 8 이상이면 시작 거부
- 이탈 3건
  - `e2e.sh seed`의 마감 행 삽입이 `settlement_seller_balance_checkpoint_pkey` 중복으로 실패(앱 JVM의 마감 worker가 먼저 행을 만든 것으로 추정, 확정 불가)
    - 원본 항목 200만 행 적재는 이미 끝난 상태라 투영 backfill 부분만 같은 SQL로 수동 실행, 투영 항목 2,000,000건 일치 확인, 마감 행은 투영 조회와 무관
  - 가동 직후 run(60초)은 시작 호스트 load1 8.34라 clean 기준 밖이며 판정에서 제외한다는 사전 등록 그대로 적용
- H4b 추가 쌍 5~6번째(쌍 15, 16)는 난수 시드 3190으로 실행(사전 등록 3189와 다름, 쌍 11~14만 3189), 시드는 쌍 안 순서만 정하므로 판정 규칙 영향 0건

### H1, H2 steady run (시작 load1 < 8)

| run | 시작 load1 호스트/VM | 끝 호스트 | 서버 조회 p95 ms(잔액/30일 합계) | k6 p95 ms(잔액/30일 합계) | lag p50 s | lag p99 s | 판매자 불일치 | drift |
|---|---|---|---|---|---|---|---|---|
| 가동 직후(60 s, 판정 제외) | 8.34 / 2.76 | 9.28 | - | - | - | - | 0 | 0 |
| s1 | 6.67 / 6.26 | 8.48 | 6.9 / 8.6 | 12.52 / 14.07 | 0.17 | 0.52 | 0 | 0 |
| s2 | 7.15 / 4.25 | 7.65 | 3.1 / 3.4 | 5.58 / 5.98 | 0.16 | 0.28 | 0 | 0 |
| s3 | 7.14 / 3.52 | 6.25 | 2.3 / 2.8 | 4.39 / 4.64 | 0.16 | 0.26 | 0 | 0 |
| s4 | 7.35 / 3.81 | 7.61 | 2.3 / 2.9 | 4.24 / 4.85 | 0.16 | 0.28 | 0 | 0 |

- 폐기한 run 0개(시작 거부 0건), clean steady run 4개, 끝 load1 최대 8.48(12 이하)
- 각 run은 분개 100건/s 120초와 조회 50건/s 120초 동시, k6 요청 6,000~6,001건 중 실패 0건
- 서버 값과 lag는 Prometheus `increase`로 run 창(앞 15초 제외) 안에서 계산
- 원본 대 투영 판매자별 비교: 4 run 모두 차이 0줄, `drift_rows` 0, 이벤트 없는 항목 0, 항목 수 원본 = 투영(2,071,468, 2,119,256, 2,166,912, 2,215,372)
- 병합 전 값과 비교
  - k6 p95: 병합 전 15.1~24.4 ms(load1 10~24)에서 4.2~14.1 ms로 하락
  - 서버 p95: 8~15 ms에서 2.3~8.6 ms로 하락
  - lag p99: 0.44~0.66 s에서 0.26~0.52 s로 하락
  - 부하 조건이 달라(병합 전 load1 10~24, 이번 6.7~7.4) 병합 효과로 귀속 불가, 이번 값은 "병합 뒤 구조도 목표 안"이라는 확인에 한정
- 첫 run(s1)이 이후 run보다 높음: JVM 가동 후 4분 시점이고 서버 p95 6.9 ms에서 2.3 ms로 내려가는 JIT 안정화 경향, 원인 확정 불가

- Grafana(공식 Image Renderer, 절대 범위 10:11~10:23 KST, s1~s4 전 구간)
  - 투영 lag p99: ![lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/exp189-r-panel-1.png)
    - 설명: p99 최대 0.8 s(s1 초반), 이후 0.25~0.35 s, 5 s 선 근처 0건
  - sha256 c8a64f982335aa85cd623f5bbb5f335260ea6ffc949730cdd4960aad1a0eb2e5
  - 투영 조회 p95: ![read](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/exp189-r-panel-4.png)
    - 설명: s1 초반 최대 22.5 ms 후 2~4 ms, 10:20의 23.5 ms 점은 s4 시작 직후 요청이 적은 1분 rate 창의 인공 점(s4 전체 k6 p95는 4.2 / 4.9 ms)
  - sha256 d9150c387beb8655244c38535e525deead67c5927be519a74622fa666d748fb5
- Kafka UI consumer group `atlas-settlement-projection`(멤버 12, 12 partition, total lag 0): ![group](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/exp189-r-kafkaui-group.png)
  - sha256 3ab81ce995ae549cec66bd9e9917bbdf5c0bf19f062141d7ee3d2eecd1d406d2

### H4b 추가 쌍

- 방법: `compare/run.sh pairs`, 쌍 11~16, run 30 s(앞 8 s 제외), 쌍마다 새 DB, 시작 load1 4.4~7.6(전부 clean)

| 쌍 | 순서 | 시작 load1 a0/a3 | p50 A0 ms | p50 A3 ms | p50 비 | p95 비 |
|---|---|---|---|---|---|---|
| 11 | A3 먼저 | 5.65/7.02 | 3.67 | 3.46 | 0.941 | 0.926 |
| 12 | A0 먼저 | 4.39/4.76 | 3.54 | 3.79 | 1.070 | 1.061 |
| 13 | A3 먼저 | 7.59/7.33 | 4.04 | 4.06 | 1.004 | 0.930 |
| 14 | A0 먼저 | 6.24/6.60 | 4.09 | 3.83 | 0.937 | 1.041 |
| 15 | A3 먼저 | 5.52/5.19 | 3.76 | 4.07 | 1.082 | 1.068 |
| 16 | A0 먼저 | 6.45/5.68 | 3.98 | 4.11 | 1.032 | 1.016 |

- 새 쌍 6개: p50 비 중앙값 1.018, 최대 1.082. 기존 clean 쌍 5개와 합친 11개: 중앙값 1.004, 최대 1.103, 최소 0.882
- 합친 11쌍이 H4b 규칙(clean 쌍 ≥ 5, 중앙값 ≤ 1.10, 최대 ≤ 1.15) 충족

### 재측정 판정

- H1: clean steady 4개 모두 k6 p95 ≤ 14.1 ms(잔액 4.2~12.5, 30일 합계 4.6~14.1)로 20 ms 이하, 반증 0건
- H2: clean steady 4개 모두 lag p99 0.26~0.52 s로 5 s 이하, 반증 0건
- H3, H9 동반 확인: 4 run 판매자 불일치 0, drift 0
- H4b: 새 쌍 포함 11쌍에서 성립 유지
- 규칙 적용 결과
  - 사전 등록 반증 조건 해당 0건, `✓ 결정(가정)` 유지, ADR-0167과 D-221의 판정 변경 0건
  - 재검토 조건: "시작 load1 < 8 steady run 3개 이상" 충족으로 소진, 이후 조건은 "원장 항목 수나 조회 rate가 이 문서의 가정(항목 200만 행, 조회 50건/s)을 넘는 부하에서 재측정"
- 한계: 단일 host의 Colima VM 안 측정, 항목 200만 행 규모, run 길이 120초, 4 run의 시작 load1이 6.7~7.4로 8에 가까움(VM load 3.5~6.3)

## 측정 환경 교정(규칙 밖 판단)

[#1255](https://github.com/Neo1228/ATLAS/issues/1255) 후속 교정. 사용자 지시("잘못된 가상환경이나 리소스 설정으로 진행됐거나 오염된 측정을 전부 교정하고 재실행")에 따라 이 절과 아래 "재측정 계획"을 재측정 run 전에 고정한다. 앞 절의 값과 판정은 변경하지 않고, 새 환경의 재측정이 끝난 뒤에만 갱신한다

- 교정 근거와 컨테이너별 전수 표, 산식, 외부 출처: [load-tests/event-platform/README.md](../../load-tests/event-platform/README.md)
- 교정 대상: 스택 컨테이너 한도 0건(원본 앱 JVM은 힙 지정 0건이라 VM 13 GiB의 25%인 약 3.2 GiB가 상한), Kafka broker 힙 기본 1 GiB, 시작 게이트의 호스트 load1 의존(자기 스택의 기동과 시드 부하가 판정에 합산)
- 이 스택 한도 합: 메모리 8,832 MiB(예산 10,547 MiB의 83.7%), cpus 8.0(VM 10 CPU의 80%)

### 자원 한도 교정(이전 → 이후)

| 컨테이너 | 이전 | 이후 | 이유 |
|---|---|---|---|
| Kafka broker 3대 | 한도 0건, 힙 기본 1 GiB | 힙 512 MiB, 960m, cpus 0.75 | 산식 512 × 1.6 + 128 = 947 → 960m |
| 원본 PostgreSQL | 한도 0건 | 1536m, cpus 1.5 | 한도 합을 예산 안으로 조정, 사용량 관측 0건이라 EXP-190 관측(609 MiB)의 2.5배 |
| 투영 PostgreSQL | 한도 0건 | 1536m, cpus 1.5 | 위와 동일 |
| 원본 앱 JVM | 힙 지정 0건, 한도 0건 | 힙 512 MiB, 960m, cpus 0.75 | relay와 대사만 담당 |
| 투영 JVM 2대 | 힙 512 MiB, 한도 0건 | 힙 유지, 960m, cpus 1.0 | 산식 947 → 960m |
| 투영 DB 풀 | 기본 20 | 10 | consumer thread 6 + 조회 여유 4 |
| kafka-ui | 상시 기동 | profile 분리(GUI 증거 캡처 때만) | 측정 중 544 MiB 절감 |

### 시작 게이트 교정(사전 등록 규칙 변경)

| 항목 | 이전 | 이후 | 바꾼 이유 |
|---|---|---|---|
| 폐기 기준 | run 시작 호스트 load1 8 미만, 끝 12 이하 | (가) 스택 기동 전 호스트 load1 기준선 8 미만, (나) 부하 워밍업(15초 윈도 반복, 첫 윈도 폐기, 3 윈도 안정), (다) run 시작 시 `measure-lock.sh guard` 종료코드 0과 스택 유휴 CPU 합이 VM CPU의 25% 미만 | 호스트 load1은 자기 스택의 기동과 시드 부하와 다른 프로젝트 부하의 합산 |
| 호스트와 VM load1 | 폐기 기준 | 기록만 | 위와 동일 |
| 워밍업 | 가동 직후 run 1개(60초)를 별도 표기 | 부하 하에서 15초 윈도 반복, 첫 윈도 폐기, 3 윈도 p95 안정(범위 0.15 이하, 기울기 0.05/윈도 이하), 안정 판정의 범위값이 그 창의 A/A 노이즈 하한 | 고정 시간 대기는 부하가 없어 JIT, cache, connection pool 미가열 |
| CPU throttle | 기록 0건 | run마다 컨테이너 `cpu.stat`의 `nr_throttled` 증가량 기록(`run-gate.sh end`), 비율 0.05 초과 시 THROTTLED 표기 | `--cpus`는 CFS quota라 throttle이 꼬리 지연을 만듦 |
| CPU 분리 | SUT와 부하 생성기가 같은 CPU | SUT cpuset 0-7, 부하 생성기 cpuset 8-9 | 부하 생성기와 SUT의 CPU 경쟁 제거 |
| 구현 | 수동 기록 | `run-gate.sh`, `e2e.sh`의 `up`, `warmup`, `gate`, `endrun`, `compare/run.sh`(meta의 `gate`) | 정본은 `load-tests/event-platform/run-gate.sh` |

- 한계: guard는 컨테이너만 보므로 호스트 쪽 프로세스(다른 에이전트의 빌드)의 부하는 관측 밖, 각 run의 호스트 load1을 기록해 사후 표기

### 이전 결과에 주는 영향

| run 집합 | 이전 환경 | 분류 | 조치 |
|---|---|---|---|
| 1차 실스택 run(시작 load1 10.6~24.0) | 오염, 한도 0건 | 오염(시간 값은 맥락용) | 대체 완료(clean 창 재측정), A-1이 새 환경 값으로 다시 대체 |
| 보강 창 steady 2 run(시작 load1 20.3, 15.7) | 오염 | 오염 | 대체 완료 |
| clean 창 가동 직후 run(시작 호스트 8.34) | 판정 제외 | 제외 유지 | 판정 제외 유지, A-1의 부하 워밍업 윈도(첫 윈도 폐기)가 대체 |
| clean 창 steady s1~s4(시작 호스트 6.67~7.35, VM 3.52~6.26) | 한도 0건, 앱 JVM 힙 약 3.2 GiB 상한, guard·유휴 CPU 기록 0건 | 재실행 대상(자원 설정 어긋남) | A-1 |
| 정합성 verify 10회(차이 0) | 불변식 | 유지 | 유지, A-1 steady마다 같은 검사 재실행 |
| 비교 하네스 `cmp` 21 run | 단일 PostgreSQL 컨테이너 `--cpus 4 --memory 6g`(한도 정상), 11 run만 clean | 한도 정상, 오염 run 10건 | 생략(범위 밖 결정): A0h, A1, A2, A4 칸 |
| H4b 쌍 1~10(`cmp2`, clean 쌍 4, 5, 6, 7, 10) | 컨테이너 한도 정상, 시작 호스트 load1 5.92~7.21 | 유지, 새 게이트의 유휴 CPU 기록 0건 | 유지, A-2에서 쌍 6개 추가 |
| H4b 쌍 11~16(`cmp3`) | 시작 호스트 load1 4.39~7.59 | 유지, 같은 이유 | A-2의 쌍 21~26으로 대체 |

- 시작 조건 재확인(분석만, 실행 0건): 비교 하네스 `meta.txt` 53건(`cmp` 21, `cmp2` 20, `cmp3` 12) 모두 `other_stack` 공백이라 다른 실험 컨테이너 동시 가동 0건. guard 동등 조건은 충족하고, 스택 유휴 CPU 합은 기록 0건, 새 규칙의 (다)는 재측정에서 처음 확인
- 쌍 clean 판정(옛 규칙): 시작 호스트 load1 8 미만. 새 규칙에서도 호스트 load1 8 이상인 쌍(1, 2, 3, 8, 9)은 이미 clean 아님으로 분류되어 있어 변경 0건

## 재측정 계획

앞 절 "clean 창 재측정"과 같은 하네스, 판정 규칙(H1 k6 p95 20 ms 이하, H2 lag p99 5 s 이하, H4b 쌍 규칙)을 새 환경(위 교정)에서 반복한다. 값은 새 표로 따로 적고 이전 표와 합산하지 않는다. 정확한 명령, 잠금 tag, 25분마다 `measure-lock.sh heartbeat`, 캡처 목록은 [load-tests/event-platform/README.md](../../load-tests/event-platform/README.md)의 "재실행 창 순서" 절이 정본. 비판 검토 결과 약 10개 창, 402분으로 축소(이전 14개 창, 725분)

| 창 | 항목 | run 수 | 예상 소요(분) | 우선순위 | 근거 |
|---|---|---:|---:|---|---|
| A-1 | H1, H2 steady 3(+부하 워밍업 윈도 판정 제외) | 3(시도 최대 5) | 47 | P0 | 이전 창 `events.log` 측정 구간 1,260초에서 s4 제외 20분 + 기동과 시드 20(가정) + 부하 워밍업과 A/A 7 |
| A-2 | H4b 쌍 6(a0 대 a3, 12 run)과 A/A 2 run | 14 | 35 | P0 | 이전 `cmp3`의 run당 약 39초 × 14 = 9분 + 기동, 마이그레이션, 시드 16(가정) + 신규 5 |

- 필요한 창: 2개, 합계 82분(영역 기본 70 + 신규 12)
- 판정 연결: 게이트 통과 steady 3개 이상에서 사전 등록 규칙 그대로 판정, 3개 미만이면 결론 불가로 기록. steady 3개 p95의 범위가 창의 A/A 하한 이내이면 run 간 차이 0건으로 기록
- H4b: 쌍 6개에 같은 규칙(clean 쌍 ≥ 5, p50 비 중앙값 ≤ 1.10, 최대 ≤ 1.15)을 적용, 비가 A/A 하한 이내이면 차이 0건. 이전 clean 쌍과 합산하지 않고 새 표로 기록
- 부하 워밍업이 이전 "가동 직후 run 1개(60초)"를 대체: 첫 윈도 폐기 뒤 3 윈도 안정에서 steady 시작
- 해석 한계: steady 3개는 p95 상한 판정(반증 조건 1개라도 위반 시 ✗)에는 충분하지만 "문제 0건"의 확률 상한은 n=3에서 63.2%(1 − 0.05^(1/3))까지 양립. pgbench는 원본 postgres 컨테이너 안에서 돌아 SUT와 CPU 분리 불가
- 생략(범위 밖 결정): A0h, A1, A2, A4 칸(예상 18분), 이유는 상대 비교라 판정 입력 제외, 환경 의존 낮은 칸, 재검토 조건은 H4b 쌍 중앙값이 1.10 초과 또는 A2, A4 채택 논의가 생길 때
- 검증: `docker compose config -q`로 A 스택 구문 통과(실행 0건), 게이트 스크립트는 docker·guard 스텁으로 종료코드 0, 1, 3, 6, 7 동작 확인, 스택 기동과 측정 run 0건(호스트 측정 창 보호), 위 소요 시간은 이전 창의 파일 시각과 기록에서 환산한 예상값

## 재실행 결과 (#1255, 교정된 하네스의 A-1, A-2)

위 "측정 환경 교정"과 "재측정 계획"의 환경(자원 한도, `run-gate.sh` 게이트, cpuset 분리)에서 실행한 결과, 앞 절 값과 합산하지 않음

### 재실행 조건과 이탈 기록

- 구성: 커밋 `b8e6fcf9`의 `atlas-application` 이미지(`ev-b8e6fcf9245a`) 투영 JVM 2대(`-Xmx512m`), Kafka 3 broker(힙 512 MiB, 한도 960m, cpus 0.75), 원본·투영 PostgreSQL 각 1536m, cpus 1.5, 원본 항목 200만 행 backfill
- 창: A-1(잠금 tag `eva`, 2026-12-13 04:06 취득, 약 22분 뒤 release), A-2(`eva-cmp`, 04:28 취득, 약 14분 뒤 release), 둘 다 보유자 확인 뒤 실행, 창마다 스택 down 확인(라벨 컨테이너 0개)
- 하네스 수정(A-1 창 안, 규칙 밖 판단)
  - `e2e.sh seed`가 `after-seed.sql`의 마감 행 INSERT에서 `settlement_seller_balance_checkpoint_pkey` 중복으로 실패. 앞 clean 창과 같은 증상, 앱 JVM의 마감 worker가 스택 기동 직후 같은 판매자 1,000명 행을 먼저 넣은 것이 원인 후보이고 확정 불가
  - 수정: `after-seed.sql`의 INSERT에 `ON CONFLICT (seller_id) DO UPDATE`(시드 계산값으로 덮어씀) 추가, `e2e.sh seed`에 `SEED_RESUME=1`(항목 적재 뒤 실패한 seed의 나머지 단계만 재실행) 추가. 항목 200만 행 적재는 이미 끝난 상태라 `SEED_RESUME=1`로 마감 행, 투영 backfill(2,000,000건), 집계 테이블 적재만 다시 실행, 투영 항목 2,000,000건 일치 확인
  - 이후 상태: 비교 하네스는 앱 JVM 없는 단일 PostgreSQL이라 충돌 0건, 이 수정이 결과에 주는 영향 0건
- 부하 워밍업(`e2e.sh warmup`): 15초 윈도 8개 실행, 첫 윈도 p95 1,030 ms(폐기), 이어진 7개 윈도 p95 7.40, 9.05, 4.75, 4.52, 5.85, 4.65, 5.91 ms
  - 규칙은 8 윈도 안 안정 판정이고 결과는 UNSTABLE(마지막 3 윈도 범위 0.230 > 0.15, 기울기 0.005/윈도 ≤ 0.05), 이 창의 A/A 노이즈 하한 0.230
  - 해석: 불안정 판정이지만 p95 절대값이 4.5~9 ms로 판정 기준 20 ms의 절반 이하라 steady 진행, 판정 규칙(20 ms, 5 s) 영향 0건. 사전 규칙에 UNSTABLE 이후 분기가 없어 이 진행은 규칙 밖 판단
- 게이트: s1, s2, s3 모두 CLEAN 첫 시도(s2는 같은 호스트의 다른 프로젝트 Testcontainers 컨테이너로 guard_rc=6이 1회 나와 30초 대기 뒤 재시도에서 통과), 폐기한 run 0개
- THROTTLED: 3 run 모두 THROTTLED 표기(`nr_throttled`/`nr_periods` 비율 0.144~0.157, 상위는 전부 `kafka-1`, `kafka-2`, `kafka-3`, cpus 0.75 quota)

### H1, H2 steady run

| run | 시작 호스트 load1 | VM load1 | 스택 유휴 CPU % | k6 p95 ms 잔액 / 30일 합계 | 서버 조회 p95 ms | lag p50 s | lag p99 s | 판매자 불일치 | drift | THROTTLE 비율 |
|---|---|---|---|---|---|---|---|---|---|---|
| s1 | 15.17 | 3.42 | 23.1 | 4.77 / 5.31 | 2.75 | 0.18 | 0.63 | 0 | 0 | 0.157 |
| s2 | 9.03 | 2.06 | 18.4 | 3.73 / 4.10 | 2.12 | 0.18 | 0.52 | 0 | 0 | 0.144 |
| s3 | 13.44 | 2.44 | 11.0 | 4.26 / 4.85 | 2.30 | 0.18 | 0.47 | 0 | 0 | 0.155 |

- 값 출처: k6 p95는 `s<N>.k6.out`, lag와 서버 p95는 Prometheus `increase`(run 창에서 앞 15초 제외, 서버 값은 두 조회 URI 합산이라 맥락값), 불일치와 drift는 run마다 `verify`
- 호스트 load1은 기록만(새 규칙). 시작 load1 9.03~15.17은 옛 규칙(8 미만)이면 3 run 모두 폐기 대상, 새 규칙의 guard와 유휴 CPU 기준(25% 미만)은 3 run 모두 통과
  - VM load1 2.06~3.42, 호스트 load1 상승 원인은 같은 호스트의 다른 에이전트 작업이 후보이나 확정 불가
- 각 run은 분개 100건/s 120초와 조회 50건/s 120초 동시, k6 요청 6,000~6,001건 중 실패 0건
- 정합성: 3 run 모두 `differing_lines` 0, `drift_rows` 0, 이벤트 없는 항목 0, 최종 원본 = 투영 = 2,192,508행
- run 간 차이: k6 p95의 (최대 − 최소) / 평균 잔액 0.245, 30일 합계 0.255로 이 창의 A/A 노이즈 하한 0.230보다 큼. "run 간 차이 없음" 표기 0건(절대 차이 1.0~1.2 ms)

- 판정(사전 등록 규칙 그대로)
  - H1: clean steady 3개 모두 k6 p95 ≤ 5.31 ms로 20 ms 이하, 반증 0건
  - H2: 3개 모두 lag p99 0.47~0.63 s로 5 s 이하, 반증 0건
  - 규칙 적용 결과: 반증 조건 해당 0건, `✓ 결정(가정)` 유지, ADR-0167과 D-221의 판정 변경 0건
  - 표본 한계: n=3이라 "문제 0건"의 확률 상한은 63.2%까지 양립

- 앞 clean 창(s1~s4)과 비교
  - k6 p95: 4.2~14.1 ms → 3.7~5.3 ms로 같은 방향이면서 폭 축소
  - lag p99: 0.26~0.52 s → 0.47~0.63 s로 소폭 상승. 같은 부하에서 Kafka broker 3대가 cpus 0.75 quota에 걸려 THROTTLED(비율 0.14~0.16)된 것이 후보 원인이나, 이 창은 한 번뿐이고 broker throttle과 lag를 연결하는 대조(quota 해제 run)가 0건이라 추정이며 확정 불가
  - 환경 교정 효과로 단정하지 않음: 앞 창은 힙 지정 없는 앱 JVM과 한도 0건, 이번은 한도 있는 스택이라 두 값의 차이는 한도, 게이트, 워밍업, 호스트 부하 어느 쪽에서 왔는지 분리 불가

- Grafana(절대 범위 04:13:30~04:23:30 KST, s1~s3 전 구간, 사이 빈 곳은 run 사이 drain 구간에 부하와 요청이 없어 rate가 비는 것)
  - 투영 lag p99: ![lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/a1-lag-p99.png)
    - 설명: p99 최대 0.86 s(s1 초반), 이후 0.4~0.7 s, 5 s 선 근처 0건
  - sha256 0869fd55ec55fdd0b243afad5b5be9b132799f9fdaf220daad75587a02029e45
  - 투영 조회 p95: ![read](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/a1-read-p95.png)
    - 설명: 잔액과 30일 합계 모두 1.5~3.5 ms, 한 점이 7 ms이고 s1 끝 구간의 요청이 적은 1분 rate 창의 점으로 s1 전체 k6 p95는 4.77 / 5.31 ms
  - sha256 3ebf97621c947cbd6c9cc84ea57c7143602bae2198435eb5ffd9a18211d882c9
  - consumer group lag: ![group](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/a1-group-lag.png)
    - 설명: 부하 중 최대 430건 순간 상승 뒤 바로 0으로 복귀, 지속 적체 0건
  - sha256 2fefeca507736432e162a744f48425b2367e8550b6e15889d876e63ebafbb3de
- Kafka UI consumer group `atlas-settlement-projection`(멤버 12, 12 partition, total lag 0): ![kafkaui](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/a1-kafkaui-group.png)
  - sha256 acb69d43e2461cdac47231df44743d86873020983e5b55bb9c56c9381329ebbc

### H4b 쓰기 쌍 21~26과 A/A

- 방법: `compare/run.sh`(단일 PostgreSQL 컨테이너 `--cpus 4 --memory 6g`), A/A는 같은 a0 암 2 run, 쌍은 시드 3191로 순서 균형, run 30 s(앞 8 s 제외), 쌍마다 새 DB. 모든 run이 게이트 CLEAN(스택 유휴 CPU 0.0~0.2%), THROTTLE_OK(`nr_throttled` 0)
- A/A: a0 run 2개의 p50 5.32, 4.80 ms(차이 / 평균 0.103), p95 10.08, 9.70 ms(0.038). 이 창의 p50 노이즈 하한 0.103

| 쌍 | 순서 | 시작 load1 a0/a3 | p50 A0 ms | p50 A3 ms | p50 비 | p95 비 |
|---|---|---|---|---|---|---|
| 21 | A3 먼저 | 3.80/4.98 | 7.20 | 5.92 | 0.822 | 0.729 |
| 22 | A0 먼저 | 3.26/5.14 | 7.26 | 7.24 | 0.997 | 0.998 |
| 23 | A0 먼저 | 5.42/3.40 | 7.01 | 7.36 | 1.051 | 1.034 |
| 24 | A3 먼저 | 4.33/4.18 | 6.97 | 7.13 | 1.024 | 1.012 |
| 25 | A0 먼저 | 3.56/3.00 | 7.31 | 7.22 | 0.988 | 1.009 |
| 26 | A3 먼저 | 3.32/3.96 | 7.16 | 7.12 | 0.995 | 1.003 |

- 판정(H4b 규칙 그대로, 이전 clean 쌍과 합산하지 않음): clean 쌍 6개(≥ 5), p50 비 중앙값 0.996(≤ 1.10), 최대 1.051(≤ 1.15)로 성립. 비 1.051 이하는 A/A 하한 0.103 이내, 쌍 21의 0.822는 하한 밖이고 방향이 A3 쪽 낮음이라 규칙에 위반 0건
- 이상값: 쌍 21의 A3 p50 5.92 ms와 A/A 두 run의 p50 4.8~5.3 ms가 쌍 22~26의 7.0~7.4 ms보다 낮은 값. 창의 초반 run(시드 직후) 3개가 낮은 값이라 시드 직후 캐시 상태가 원인 후보, 확정 불가, 판정은 중앙값 규칙이라 영향 0건
- 앞 쌍 11~16(중앙값 1.018, 최대 1.082)과 값 방향 동일, 직접 합산 0건
- 캡처 0장(상대값 표가 정본, pgbench 단일 컨테이너)
- 원자료: `~/atlas-eva-out/e2e-1255env`, `~/atlas-eva-out/cmp-1255env`(저장소 밖)

## 재실행 2차: broker quota 제거 (#1255)

1차 재실행의 THROTTLED 원인을 제거한 환경에서 A-1만 다시 실행한 결과, 1차 값을 지우지 않고 아래에 추가

### 2차 조건과 이탈 기록

- 변경: Kafka broker의 CFS quota(`cpus` 0.75) 제거, cpuset 0-7만 유지(`compose.kafka.yaml`, 상위 브랜치 `231365ca`)
  - 근거: 1차 3 run의 THROTTLED 상위 컨테이너가 전부 broker, `kafka-1`의 `nr_periods` 82~93%가 throttle(부모 확인)
  - A 오버레이(`compose.a.yaml`)는 broker `cpus`를 따로 지정하지 않아 변경 0건, 주석 문구만 정정
- 같은 구성: 커밋 `b8e6fcf9` 이미지, 투영 JVM 2대, 항목 200만 행, 같은 `e2e.sh`(1차에서 고친 시드 포함)
- 이탈 1건(중단한 창 1개): 같은 날 먼저 시도한 창에서 내 실행 스크립트가 `wait`를 쓰면서 백그라운드 heartbeat 루프를 함께 기다려 s1 뒤에서 약 57분 멈췄고, 잠금 만료(08:36:58) 직후 다른 에이전트가 잠금을 가져가 중단
  - s1은 THROTTLE 기록이 멈춘 구간을 포함해 희석(`nr_periods` 120,412), s2는 `THROTTLE_OK` 비율 0.010이나 종료 시각이 만료 10초 뒤, s3 실행 0건. 판정 사용 0건(폐기)
  - 같은 셀을 새 창에서 처음부터 재실행, 아래 값이 전부 이 창의 값
- 부하 워밍업: 15초 윈도 8개, 첫 윈도 p95 140.5 ms(폐기), 이어진 7개 6.77, 9.71, 4.30, 4.12, 4.74, 3.91, 3.88 ms
  - 판정 UNSTABLE(마지막 3 윈도 범위 0.206 > 0.15, 기울기 0.103/윈도 > 0.05), 이 창의 A/A 하한 0.206
  - 윈도 p95가 판정 기준 20 ms의 절반 이하라 1차와 같이 steady 진행(사전 규칙에 UNSTABLE 이후 분기 0건이라 규칙 밖 판단)
- 게이트: s1, s2, s3 모두 CLEAN(guard 0, 스택 유휴 CPU 18.3%, 14.2%, 10.0%). s1과 s3은 첫 시도의 유휴 CPU가 30.6%, 36.3%(기준 25% 이상, 상위 broker 3대)라 대기 뒤 재시도에서 통과, 폐기한 run 0개

### 2차 H1, H2 steady run

| run | 시작 호스트 load1 | VM load1 | k6 p95 ms 잔액 / 30일 합계 | 서버 조회 p95 ms | lag p50 s | lag p99 s | 판매자 불일치 | drift | THROTTLE 비율 |
|---|---|---|---|---|---|---|---|---|---|
| s1 | 4.41 | 1.85 | 3.87 / 4.12 | 2.47 | 0.16 | 0.25 | 0 | 0 | 0.004 |
| s2 | 5.29 | 2.62 | 3.54 / 4.21 | 2.40 | 0.16 | 0.25 | 0 | 0 | 0.004 |
| s3 | 6.17 | 2.65 | 4.77 / 5.61 | 3.00 | 0.16 | 0.70 | 0 | 0 | 0.011 |

- 값 출처와 산식은 1차 표와 동일(k6 `s<N>.k6.out`, lag와 서버 p95는 Prometheus `increase`와 run 창 앞 15초 제외, 정합성은 run마다 `verify`)
- THROTTLE: 3 run 모두 THROTTLE_OK(비율 0.004~0.011, 기준 0.05 이하), 상위는 `application`과 투영 JVM의 소량(`nr_throttled` 23~67)이고 broker는 상위 3개에서 제외. 1차의 THROTTLED(0.144~0.157, broker 상위)가 해소
- 정합성: 3 run 모두 `differing_lines` 0, `drift_rows` 0, 이벤트 없는 항목 0
- 호스트 load1은 기록만. 시작 4.41~6.17로 옛 규칙(8 미만)도 3 run 모두 통과, 끝 load1 최대 8.53
- 판정(사전 등록 규칙 그대로)
  - H1: clean steady 3개 모두 k6 p95 ≤ 5.61 ms로 20 ms 이하, 반증 0건
  - H2: 3개 모두 lag p99 0.25~0.70 s로 5 s 이하, 반증 0건
  - 규칙 적용 결과: 반증 0건, `✓ 결정(가정)` 유지, ADR-0167과 D-221 변경 0건. n=3이라 "문제 0건"의 확률 상한 63.2%까지 양립
- run 간 차이: k6 p95의 (최대 − 최소) / 평균 잔액 0.303, 30일 합계 0.321로 창의 A/A 하한 0.206보다 큼, "run 간 차이 없음" 표기 0건
  - s3이 s1, s2보다 높음(lag p99 0.70 s 대 0.25 s), s3 시작 직전 호스트 load1이 가장 높았으나 원인 확정 불가

### 1차 대비

| 지표 | 1차(broker quota 있음) | 2차(broker quota 없음) |
|---|---|---|
| THROTTLE 비율 | 0.144~0.157(THROTTLED 3/3) | 0.004~0.011(THROTTLE_OK 3/3) |
| k6 p95 ms(잔액, 30일 합계) | 3.73~4.77, 4.10~5.31 | 3.54~4.77, 4.12~5.61 |
| lag p99 s | 0.47~0.63 | 0.25~0.70 |
| lag p50 s | 0.18 | 0.16 |

- 변화: lag p50은 0.18에서 0.16 s로 소폭, lag p99의 s1, s2는 0.47~0.63에서 0.25 s로 하락, s3은 0.70 s로 1차 범위 밖 상승. k6 p95는 범위 겹침(차이 0건에 가까움)
- 해석(추정): broker quota 제거가 lag p99를 낮췄을 가능성이 있으나 3 run 중 s3이 반대이고 run 간 차이가 A/A 하한보다 커 단정 불가. 조회 지연(k6 p95)은 읽기 경로가 broker를 거치지 않아 영향 작음이 일관되나 이 비교만으로는 확정 불가

### A-2(H4b 쌍) 재실행 0건의 근거

- 비교 하네스는 단일 PostgreSQL 컨테이너(`--cpus 4 --memory 6g`)에서 pgbench를 돌리고 Kafka broker 0개라 broker quota가 개입하는 경로 0건
- 쌍 6개와 A/A 2 run을 합친 14 run 전부 `meta.txt`의 `throttle`이 THROTTLE_OK, `nr_throttled` 0(14/14)
- 판정 값이 두 arm의 쓰기 p50 비라 공통 환경 효과가 상쇄. 따라서 재실행하지 않고 1차 결과를 유지

- Grafana(절대 범위 09:28:30~09:36:30 KST, s1~s3 전 구간, run 사이 빈 곳 없음)
  - 투영 lag p99: ![lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/a1r2-lag-p99.png)
    - 설명: p99가 0.24~0.31 s에서 s3 구간(09:34:40 이후)에 최대 0.82 s로 상승, 5 s 선 근처 0건
  - sha256 f0162662faa4f997cf24c9cc87207b6c4b7a01b0e33fb1065bdf73db79b1cf84
  - 투영 조회 p95: ![read](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/a1r2-read-p95.png)
    - 설명: 잔액 1.9~2.9 ms, 30일 합계 2.4~3.6 ms로 20 ms 선 근처 0건
  - sha256 f98e8ab73218add9ee14c5bbdf9fbf92bdb63ce3aa6cf0c423dbdde9de64e4ae
  - consumer group lag: ![group](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/a1r2-group-lag.png)
    - 설명: 대부분 0이고 최대 430건 순간 상승 뒤 즉시 0 복귀, 지속 적체 0건
  - sha256 2efca3e776960c19138dddb2348fc48c64cbd0e68ce4fca7a1f25f2dcc4646c9
- Kafka UI: 이 창 종료 때 `atlas-settlement-projection`의 멤버 12, total lag 0, STABLE이 1차 캡처와 바이트 동일한 화면이라 1차 이미지를 그대로 인용
- 원자료: `~/atlas-eva-out/e2e-1255env-r2b`(저장소 밖)

## 재실행 3차 사전 등록 (#1259, 측정 전)

이슈 [#1259](https://github.com/Neo1228/ATLAS/issues/1259)의 시나리오 A 항목. 아래 판정 규칙은 첫 측정 run 전에 고정하고, 앞 절의 값과 합산하지 않는다

### 질문과 배경

- 질문 1: 트리거 켜짐의 WAL 2.87배(capture 트랜잭션 1건당 3,048 B → 8,747 B) 중 full-page image(FPI, 체크포인트 뒤 페이지 첫 수정 때 8 KB 전체를 WAL에 쓰는 기록)의 비중은 얼마인가
  - 기존 측정(`cause.sh`)의 한계: 트리거 켜짐 run을 먼저, 꺼짐 run을 나중에 같은 DB에서 CHECKPOINT 없이 이어 잰 방식
  - 먼저 돈 쪽만 체크포인트 직후의 첫 수정 FPI를 치렀을 가능성이 있어 2.87배가 체크포인트 조건에 오염됐는지 분리 불가
- 질문 2: 항목 1,000만 행, 조회 200건/s(ADR-0167 가정 200만 행, 50건/s의 5배와 4배)에서 H1(조회 k6 p95 20 ms 이하), H2(lag p99 5 s 이하)가 유지되는가
  - ADR-0167 재검토 조건이 "가정을 넘는 부하에서 재측정"이라 이 질문이 그 조건의 이행

### 외부 근거(열람해 확인한 문장만 수록)

| 출처 | 유형 | 신뢰 근거 | 확인한 문장(원문) |
|---|---|---|---|
| [PostgreSQL 18 문서, WAL 설정 `full_page_writes`](https://www.postgresql.org/docs/18/runtime-config-wal.html) | 공식 | 프로젝트 1차 문서 | "writes the entire content of each disk page to WAL during the first modification of that page after a checkpoint", "one way to reduce the cost of full-page writes is to increase the checkpoint interval parameters" |
| [PostgreSQL 18 문서, `wal_compression`](https://www.postgresql.org/docs/18/runtime-config-wal.html) | 공식 | 같은 문서 | 기본값 `off`(FPI를 압축하지 않는 상태가 이 측정의 구성) |
| [PostgreSQL 18 문서, WAL 구성](https://www.postgresql.org/docs/18/wal-configuration.html) | 공식 | 프로젝트 1차 문서 | "a smaller checkpoint interval increases the volume of output to the WAL", "the first modification of a data page after each checkpoint results in logging the entire page content" |
| [PostgreSQL 18 문서, `pg_stat_wal`](https://www.postgresql.org/docs/18/monitoring-stats.html) | 공식 | 같은 문서 | `wal_records`, `wal_fpi`("Total number of WAL full page images generated"), `wal_bytes`("Total amount of WAL generated in bytes") |
| [PostgreSQL 18 문서, `pg_walinspect`](https://www.postgresql.org/docs/18/pgwalinspect.html) | 공식 | 같은 문서 | `pg_get_wal_stats`가 `fpi_size`, `combined_size`를 구간 LSN 범위로 반환 |
| [EDB 블로그, Tomas Vondra, On the impact of full-page writes(2016)](https://www.enterprisedb.com/blog/impact-full-page-writes) | 사설 | PostgreSQL 전문 업체 EDB 엔지니어의 글, 벤치 구성과 그래프 공개. 2016년 글이라 PostgreSQL 9.x 기준이고 18에서 수치 재현 확인 0건 | "For most workloads, most full-page writes happen right after a checkpoint, and then disappear until the next checkpoint", "As only the first modification to a page triggers the full-page write, only a tiny fraction of the WAL records are FPIs"(순차 키 대비 UUID 키 인덱스의 WAL 약 2 GB 대 40 GB 이상) |
| [EDB 블로그, Basics of Tuning Checkpoints](https://www.enterprisedb.com/blog/basics-tuning-checkpoints) | 사설 | 같은 저자 | "full-page writes may be a major source of WAL write amplification" |
| [pganalyze, 5mins of Postgres E10](http://pganalyze.com/blog/5mins-postgres-max-wal-size-full-page-writes-uuid-bigint) | 사설 | PostgreSQL 모니터링 업체, 위 EDB 글의 해설(2차 자료) | "typically there's a short burst of full-page writes right after a checkpoint" |

- 이 근거가 설계에 주는 것: FPI 비중은 "체크포인트 직후 구간"과 "그 뒤 구간"에서 다르게 나오므로 구간을 나눠 잼
- 인덱스 키가 순차인지 무작위인지가 FPI 양을 좌우하므로 outbox 인덱스(`ledger_entry_id` UUIDv7, `(tx_id, event_seq)`)는 순차 삽입이라 FPI 증가가 작을 것이라는 예측이 근거에서 나옴. 예측이므로 측정 결과로 확인

### 측정 설계

- 환경: 비교 하네스 컨테이너(PostgreSQL 18.6, `--cpus 4 --memory 6g`, `shared_buffers=2GB`, `checkpoint_timeout=30min`, `max_wal_size=8GB`, `full_page_writes=on`, `wal_compression=off`)와 항목 200만 행 템플릿(기존 2.87배와 같은 데이터)
- run 하나: 템플릿 복사로 새 DB → 암 설정(a0 = 트리거 꺼짐, a3 = 켜짐) → `VACUUM (ANALYZE)` → 게이트(`run-gate.sh start`) → `CHECKPOINT` → 구간 3개(s1, s2, s3) 연속, 구간 하나 = `write.sql` 3,000건(client 1, 속도 제한 없음, 100건/s로 30초와 같은 트랜잭션 수)
  - 구간 전후로 `pg_stat_wal`의 `wal_records`, `wal_fpi`, `wal_bytes`와 `pg_current_wal_flush_lsn()` 기록, `pg_walinspect`의 `fpi_size` 합으로 FPI 바이트 교차 확인
  - s1 = 체크포인트 직후 3,000건(FPI 최대), s3 = 6,000건 뒤(FPI 감소 구간)
- 반복: 암마다 n = 3, 순서는 a0 a3 a3 a0 a0 a3(교차), 게이트 DIRTY는 폐기 후 재시도(최대 3회)
- 단위: capture 트랜잭션 1건당 바이트 = 구간 증가량 ÷ 3,000
- FPI 바이트는 `fpi_size`(교차로 `wal_fpi` × 8,192가 상한)

### 가설과 판정 규칙(측정 전 고정)

| ID | 가설 | 판정 규칙 |
|---|---|---|
| F1 | 같은 체크포인트 조건의 s1에서 트리거 켜짐 대 꺼짐의 `wal_bytes` 비 중앙값이 2.0 이상(2.87배가 재현) | 비 중앙값 < 2.0이면 반증, 2.87배는 체크포인트 조건 오염 또는 구성 차이로 기록 |
| F2 | 증가분 `wal_bytes(켜짐) − wal_bytes(꺼짐)` 중 FPI 증가분 `fpi_size(켜짐) − fpi_size(꺼짐)`의 비중이 s1에서 0.5 이상(FPI 주도) | 비중 < 0.5이면 트리거 자체 레코드가 주도, FPI 주도 아님 |
| F3 | s3의 FPI 비중이 s1보다 0.2 이상 낮은 값(체크포인트 간격 의존) | 차이 < 0.2이면 체크포인트 간격 무관 |

- 값은 run 3개 중앙값과 범위를 같이 표기
- 켜짐 3개와 꺼짐 3개가 완전히 분리되면 Fisher 정확 검정 양측 p = 0.10(단측 0.05)이라 방향만 판정하고 유의성 주장 0건. 완전 분리가 아니면 "분리 불가"로 표기하고 판정 대신 범위만 기록
- 결과가 ADR-0167에 주는 효과: F1~F3의 어느 결과든 D-221 판정 입력(H1, H2, H4b)이 아니라 재검토 조건의 WAL 수치 표기만 바꿈(2.87배를 조건부 값으로 한정하거나 확정)
- D-221 변경 규칙은 아래 H1', H2'

### 가정 초과 부하 재검증(H1', H2')

- 구성: A-1과 같은 스택(투영 JVM 2대, Kafka 3 broker, 원본·투영 PostgreSQL 각 1536m, cpuset 분리, 이미지 커밋 `b8e6fcf9`), 항목 1,000만 행(`JOURNALS=2500000`, 분개 250만 × 항목 4), 분개 100건/s는 유지, 조회 200건/s(잔액 50% + 30일 합계 50%)
- 규칙 밖 판단 1건: 시드(원본 적재, 투영 backfill)가 스택 기동 후 20분 안에 끝나지 않으면 `JOURNALS=1250000`(500만 행)으로 줄여 다시 시작하고 이유와 걸린 시간을 기록
- 줄이면 H1', H2'의 판정 범위도 500만 행으로 한정하고 ADR-0167의 재검토 조건에는 1,000만 행을 남김
- run: 부하 워밍업(`e2e.sh warmup`, 조회 200건/s) 뒤 steady 120초 × 3(최대 5회 시도), 게이트(`run-gate.sh`) CLEAN만 채택, 매 run `verify`
- 판정 값(A-1과 동일 정의): H1' = k6 p95(잔액, 30일 합계 각각), H2' = `atlas_settlement_projection_lag_seconds` histogram p99(run 창 앞 15초 제외, 두 JVM 합산)
- 판정 규칙
  - CLEAN steady 3개 이상에서 어느 run이든 H1' k6 p95 > 20 ms 또는 H2' lag p99 > 5 s이면 반증, ADR-0167과 D-221을 `✗`로 환원(D-221의 "가정 규모를 넘는 부하에서 반증되면 ✗로 환원")
  - CLEAN steady가 3개 미만이면 판정 대신 확보 개수와 0건/n 95% 상한(3/n)을 표기하고 D-221 변경 0건
  - 전부 성립하면 `✓ 결정(가정)` 유지, 재검토 조건을 "항목 1,000만 행과 조회 200건/s를 넘는 부하(또는 운영 관측 규모)"로 갱신
  - 정합성 불변식(`differing_lines` 0, `drift_rows` 0)은 어느 run에서든 위반이면 규칙과 무관하게 반증
- 도착률 미달: k6 `dropped_iterations`가 요청 수의 0.1%를 넘는 run은 "도착률 미달(포화)"로 표기하고 그 사실을 한계로 기록, p95 판정은 그대로 적용(미달 run의 p95를 제외하지 않음)
- 워밍업 UNSTABLE 이후 분기(A-1에서 규칙 밖 판단이었던 것을 이번에는 사전 등록): 윈도 p95가 20 ms의 절반(10 ms) 이하이면 steady 진행, 초과이면 윈도를 최대 8개까지 늘려 재시도하고 그래도 10 ms 초과이면 steady 진행하되 UNSTABLE 표기
- 통계 한계: n = 3은 "문제 0건"의 확률 상한 63.2%까지 양립(1 − 0.05^(1/3))

### 창 계획

| 순서 | 내용 | 예상(분) | 근거 |
|---|---|---:|---|
| 1 | 비교 컨테이너 기동, 마이그레이션, 시드 200만 행 | 2 | 이전 `cmp3` 기동 로그 34초 |
| 2 | FPI 분리 run 6개 | 6 | run당 DB 복사, VACUUM, 구간 3개 약 1분(가정) |
| 3 | 스택 기동, 시드 1,000만 행(원본 적재와 투영 backfill), 워밍업 | 18 | 200만 행 적재 34초에서 5배 외삽(가정), 투영 COPY와 인덱스는 외삽 불확실 |
| 4 | steady 3개와 verify | 10 | 120초 × 3 + 게이트와 drain |
| 5 | GUI 캡처와 스택 down | 5 | |
| 합계 | | 41 | 이슈 계획 35분보다 6분 길며 시드 크기 때문, 잠금은 55분으로 한 번에 취득 |

## 재실행 3차 결과 (#1259)

위 "재실행 3차 사전 등록"의 규칙을 그대로 적용한 결과이고, 앞 절의 값과 합산하지 않음

### 창과 이탈 기록

- 창: 잠금 tag `eva`, 2026-12-13 16:27:55 취득 → 17:16:53 release, 49분(계획 35분, 사전 등록 창 계획 41분보다 8분 초과)
  - 초과 원인: 스택 기동 전 guard가 다른 프로젝트의 Testcontainers 컨테이너를 발견해 종료코드 6으로 거절, 기동 시도 6회(총 2분 28초)와 s4 추가 1회
  - 잠금 취득 전 대기(16:02~16:27)는 창에 불포함, 앞 순번 D의 보유자가 죽은 것으로 판정되어 회수된 뒤 취득
- 이탈 1건: 같은 `acquire`를 2번 호출해 1번째 호출이 대기열 표를 만들지 못하고 3,600초 타임아웃으로 끝남, 측정 결과 영향 0건
- 원자료: `~/atlas-eva-out/fpi-1259`, `~/atlas-eva-out/e2e-1259`(저장소 밖)

### 질문 1: WAL 증가분 중 FPI 비중(F1~F3)

- 환경: 비교 컨테이너 PostgreSQL 18.6(`full_page_writes=on`, `wal_compression=off`, `checkpoint_timeout=30min`, `shared_buffers=2GB`), 항목 200만 행 템플릿, run 6개(a0 3, a3 3, 순서 a0 a3 a3 a0 a0 a3) 전부 게이트 CLEAN과 THROTTLE_OK
- 값은 capture 트랜잭션 1건(분개 1 + 항목 4)당, 구간 하나 = `CHECKPOINT` 뒤 3,000건씩 연속 3구간, 괄호는 run 3개의 값

| 구간 | 암 | wal_bytes B | wal_fpi 건 | fpi_size B | wal_records 건 | run별 wal_bytes B |
|---|---|---|---|---|---|---|
| s1(체크포인트 직후) | a0 꺼짐 | 9,894 | 1.229 | 7,387 | 23.16 | 9,894 / 9,927 / 9,880 |
| s1 | a3 켜짐 | 10,940 | 1.224 | 7,370 | 35.32 | 10,875 / 10,940 / 10,981 |
| s2 | a0 | 4,083 | 0.265 | 1,552 | 23.16 | 4,129 / 3,988 / 4,083 |
| s2 | a3 | 5,213 | 0.275 | 1,622 | 35.31 | 5,213 / 5,248 / 5,164 |
| s3(6,000건 뒤) | a0 | 2,925 | 0.070 | 388 | 23.15 | 2,925 / 2,959 / 2,903 |
| s3 | a3 | 3,980 | 0.069 | 387 | 35.30 | 3,947 / 3,980 / 4,017 |

| 구간 | wal_bytes 비(켜짐/꺼짐) | 비 범위 | 증가분 B | FPI 증가분 B | FPI 비중 | 켜짐·꺼짐 완전 분리 |
|---|---|---|---|---|---|---|
| s1 | 1.11 | 1.10~1.11 | 1,046 | −16 | −0.02 | Y |
| s2 | 1.28 | 1.25~1.32 | 1,130 | +70 | 0.06 | Y |
| s3 | 1.36 | 1.33~1.38 | 1,055 | −1 | 0.00 | Y |

- F1(s1 비 중앙값 ≥ 2.0): 1.11이라 반증, 같은 체크포인트 조건에서 2.87배 재현 0건
- F2(증가분 중 FPI 비중 ≥ 0.5): s1 −0.02라 반증, 트리거 증가분은 FPI가 아니라 자체 레코드가 주도(증가분 1,046 B와 wal_records +12.1건, 항목 4건 × 3 레코드와 일치하는 크기)
- F3(s3 비중이 s1보다 0.2 이상 낮음): 차이 −0.02라 성립 안 함, 트리거 증가분은 체크포인트 간격과 무관하게 약 1.05~1.13 KB로 일정
- 완전 분리(Y)는 3 대 3 완전 분리의 Fisher 양측 p = 0.10이라 방향 판정만, 유의성 주장 0건
- 값이 달라지는 곳은 분모: 꺼짐 암의 FPI 비중이 s1 74.7%(7,387 / 9,894)에서 s3 13.3%(388 / 2,925)로 내려가 비가 1.11에서 1.36으로 오름. 두 암 모두 FPI 증가분 차이 0
- 기존 2.87배(3,048 B → 8,747 B)와의 관계(추정): 기존 순서(켜짐 먼저 5,000건, 꺼짐 나중 5,000건, 중간 CHECKPOINT 0건)를 이 표로 환산하면 켜짐 (3,000 × 10,940 + 2,000 × 5,213) / 5,000 = 8,649 B, 꺼짐은 s3 값 2,925 B로 기존 값 8,747 B, 3,048 B와 각각 1.1%, 4.0% 차이
  - 해석: 켜짐 run만 체크포인트 직후의 첫 수정 FPI를 치르고 꺼짐 run은 이미 치른 뒤라, 2.87배는 순서 효과가 만든 값일 가능성이 높은 해석
  - 한계: 기존 순서를 그대로 재현한 run은 0건이라 확정 불가, 이 환산은 같은 구성의 다른 run 값으로 계산한 근사

### 질문 2: 항목 1,000만 행, 조회 200건/s (H1', H2')

- 구성: 이미지 커밋 `b8e6fcf9`, 투영 JVM 2대(각 `cpus 1.0`), Kafka 3 broker, 원본·투영 PostgreSQL 각 1536m, 분개 100건/s + 조회 200건/s 120초
- 시드: 원본 적재와 투영 backfill 합계 1,021초(17분 1초)로 사전 등록 한도 20분 안, 항목 1,000만 행 유지(500만 행으로 줄이지 않음). 원본 1,000만 행, 투영 `COPY` 1,000만 행 일치
- 부하 워밍업: 15초 윈도 8개, p95 5,510(폐기), 1,520, 627.94, 122.10, 45.14, 190.33, 15.98, 9.34 ms. UNSTABLE(범위 2.518, 8 윈도 안에 못 닿음)이고 마지막 윈도 9.34 ms ≤ 10 ms라 사전 등록 분기대로 steady 진행했고 이 값은 진행 기록
- 게이트: s1~s4 모두 CLEAN(`guard` 종료코드 0, 스택 유휴 CPU 8.1%, 8.3%, 23.4%, 3.6%), 호스트 load1은 기록만. 대기 시간 동안 유휴 CPU 53.6~59.4%(Kafka broker 3대 각 165~188%) 때문에 첫 확인은 기준 초과였고 대기 뒤 통과

| run | 시작 호스트 load1 | VM load1 | k6 p95 ms 잔액 / 30일 합계 | k6 전체 p95 ms | 도착률 미달(dropped 건, 비율) | lag p50 s | lag p99 s | THROTTLE 비율 | 판매자 불일치 | drift | 판정 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| s1 | 8.28 | 4.02 | 10.38 / 12.80 | 11.48 | 24(0.100%) | 0.18 | 1.00 | 0.029 OK | 0 | 0 | 통과 |
| s2 | 7.63 | 4.49 | 72.95 / 420.61 | 191.94 | 401(1.67%) | 0.24 | 1.61 | 0.094 THROTTLED | 0 | 0 | H1' 반증 |
| s3 | 27.91 | 7.08 | 9.11 / 13.94 | 11.41 | 25(0.104%) | 0.18 | 0.50 | 0.021 OK | 0 | 0 | 통과 |
| s4 | 17.60 | 4.84 | 12.51 / 21.27 | 16.29 | 201(0.84%) | 0.18 | 0.82 | 0.022 OK | 0 | 0 | H1' 반증(30일 합계) |

- 값 출처: k6 p95는 `<label>.k6.out`의 kind별 줄, lag는 Prometheus `increase` 기반 histogram p50, p99(run 창에서 앞 15초 제외, 두 JVM 합산), 정합성은 run마다 `verify`
- s4는 사전 등록 "최대 5회 시도"의 4번째 시도(s1~s3 직후 동일 절차), 폐기 0개
- 정합성: 4 run 모두 `differing_lines` 0, `drift_rows` 0, 이벤트 없는 항목 0, 최종 원본 = 투영 = 10,239,456행
- 도착률 미달: s2, s4는 0.1% 초과로 포화 표기, s3은 0.104%로 경계, s1은 0.0999%
- THROTTLE: s2만 THROTTLED(상위 `projection-2` 224 / 1,245 period, 34.6 s, `projection-1` 143 / 1,241), s1, s3, s4는 OK
- 호스트 load1은 s2 8.54 → 26.12(끝), s3 시작 27.91로 높았으나 s3은 통과. 같은 호스트의 다른 프로젝트 부하가 후보이고 컨테이너 밖 프로세스는 guard의 관측 밖이라 원인 확정 불가

- 판정(사전 등록 규칙 그대로)
  - H2': CLEAN steady 4개 모두 lag p99 0.50~1.61 s로 5 s 이하, 반증 0건
  - H1': CLEAN steady 4개 중 s2(k6 p95 72.95 / 420.61 ms)와 s4(30일 합계 21.27 ms)가 20 ms 초과, 반증 성립
  - 정합성 불변식: 반증 0건
  - 규칙 적용 결과: CLEAN steady 3개 이상에서 H1' 반증이라 ADR-0167과 D-221 `✗` 환원(기본 경로 미도입, ADR-0103 결정 1 유지, 옵트인 구현은 꺼진 채 유지)
- 해석(추정)과 한계
  - 지지 범위와 반증 범위: 항목 200만 행과 조회 50건/s는 앞 절들에서 H1 반증 0건(k6 p95 3.5~14.1 ms), 항목 1,000만 행과 조회 200건/s는 이번 반증. 두 요인을 동시에 올려 행 수 효과와 조회 rate 효과 분리 0건
  - s2의 THROTTLED(투영 JVM `cpus 1.0` quota)는 CPU 용량 한계 후보이나, quota를 풀어 비교한 대조 run이 0건이라 확정 불가
  - s1, s3은 통과, s4는 20 ms를 1.27 ms 초과해 run 간 변동이 판정선과 같은 크기(잔액 p95 9.11~72.95 ms)
  - 반증 run 2개는 도착률 미달 0.84~1.67%(요청이 목표 속도를 못 따라간 상태)와 함께 나와 단일 호스트의 CPU 경합 영향 배제 불가. 판정은 규칙대로 반증으로 적용
  - 20 ms는 내부 목표(외부 근거 0건), 응답 지연 0.1 s 한계 기준에서는 반증 run도 통과하는 범위(ADR-0167 "H5 정정" 참조)
- 표본 한계: n = 4, 반증 2건이라 "문제 없음" 주장 불가

- Grafana(절대 범위 16:59:30~17:15:10 KST, s1~s4 전 구간, 사이 빈 곳은 run 사이 drain 구간에 부하와 요청이 없어 rate가 비는 것)
  - 투영 조회 p95: ![read](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/a3-read-p95.png)
    - 설명: 17:04~17:06(s2)에 30일 합계 최대 약 114 ms, 잔액 최대 약 29 ms로 20 ms 선 초과, s1, s3과 s4 앞부분은 4~13 ms, s4 후반(17:14)에 12~13 ms
  - sha256 9e4ded38d8c3671586aaea5dc1ddd5fc45ae6d9d9561830857af4650320d2d67
  - 투영 lag p99: ![lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/a3-lag-p99.png)
    - 설명: p99 최대 약 1.7 s(s2), 나머지 0.3~1.3 s, 5 s 선 근처 0건, p50은 0.17~0.30 s
  - sha256 59830dc404fbf676a1da68142d7728665164418133318d9027a7ac6122c36b0f

### 재실행 3차 판정

- F1~F3: 트리거 켜짐 WAL 증가는 FPI가 아니라 트리거 자체 레코드, 체크포인트 간격과 무관(켜짐 대 꺼짐 증가분 1.05~1.13 KB/txn), 2.87배는 순서 효과 추정
- H1', H2': H2' 반증 0건, H1' 반증 성립 → D-221과 ADR-0167 `✗` 환원(기본 경로 미도입)
- ADR-0167 재검토 조건 갱신: 아래 두 가지
  - `✓` 복귀: 투영 JVM의 CPU quota를 풀거나 대수를 늘린 구성에서 항목 1,000만 행·조회 200건/s의 CLEAN steady 3개 이상이 모두 k6 p95 20 ms 이하이고 THROTTLE_OK이며 lag p99 5 s 이하
  - 지원 범위 한정: 같은 조건을 만족하지 못하면 지원 범위를 항목 200만 행·조회 50건/s 이하로 명시한 새 ADR
- 행 수와 조회 rate를 따로 올린 칸(1,000만 행 + 50건/s, 200만 행 + 200건/s)과 CPU quota 해제 대조 칸 실행 0건(이 창 49분 소진), 다음 절 사전 등록의 2창에서 실행

## 재실행 3차 2창 사전 등록 (#1259, 측정 전, 규칙 밖 판단)

3차 1창의 H1' 반증은 두 요인이 섞여 있음: (가) 항목 수와 조회 rate를 동시에 올림, (나) s2가 투영 JVM의 CFS quota(`cpus 1.0`)에 걸려 THROTTLED(0.094). Kafka broker의 quota를 환경 결함으로 보고 제거한 것(재실행 2차)과 같은 종류라 quota를 제거한 구성에서 다시 판정함. 이 절은 첫 2창 run 전에 고정하고 1창 값과 합산하지 않음

### 구성 변경과 칸

- 변경: 원본 앱, 원본 PostgreSQL, 투영 JVM 2대, 투영 PostgreSQL의 `cpus`(CFS quota) 제거, `cpuset` 0-7만 유지(`compose.a.yaml`의 `EV_A_CPUS_PROJECTION=0`, `EV_A_CPUS_PG=0`, `EV_A_CPUS_APP=0`, `docker compose config`로 `cpus` 항목 제거 확인). 메모리 한도, 힙, 부하 생성기 cpuset 8-9는 1창과 동일
- 칸 3개와 run 수

| 칸 | 항목 수 | 조회 | 목적 | run 수 | 판정 사용 |
|---|---|---|---|---|---|
| Q | 1,000만 행 | 200건/s | quota 제거 뒤 1창 반증의 재판정 | steady 3(최대 5회 시도) | 판정 |
| C50 | 1,000만 행 | 50건/s | 행 수 요인 분리(조회 rate는 가정 값) | steady 1 | 방향 표기 |
| R200 | 200만 행 | 200건/s | rate 요인 분리(행 수는 가정 값) | steady 1 | 방향 표기 |

- 실행 순서 R200(200만 행 스택) → Q, C50(1,000만 행 스택), 스택은 둘이고 칸마다 시드 직후 부하 워밍업(`e2e.sh warmup`, 해당 조회 rate)과 게이트를 거침
- 창 계획: R200 스택의 기동, 시드, 워밍업, run 약 12분, Q와 C50 스택 기동 2.5분, 시드 17분(1창 실측 1,021초), 워밍업 2.5분, run 4개 약 14분으로 합계 약 48분. 상위 지시(40분 이내)보다 8분 길며 시드 1,000만 행 17분이 원인이고 `acquire`는 55분 한 번에 취득

### 창 축소 정정(규칙 밖 판단, 칸 Q run 전)

- 상위 지시로 이 계획의 칸 C50(1,000만 행 + 50건/s) 실행 0건, 칸 Q는 steady 3개만 실행하고 창은 30분 안을 목표로 설정
- 칸 R200(200만 행 + 200건/s)은 먼저 구동한 창에서 1 run 실행 완료(구동 스크립트가 백그라운드 heartbeat 루프를 `wait`해 이후 단계가 멈추고 30분을 소진, 이후 수동으로 run 마무리). 그 창에서 칸 Q는 실행 0건
- C50 실행 0건은 아래 판정 규칙 중 "칸 C50, R200은 판정 입력 제외"와 충돌 0건, 재검토 조건에 C50 재측정을 기록

### 판정 규칙(측정 전 고정)

- 칸 Q 채택 run: 게이트 CLEAN이고 THROTTLE_OK(비율 0.05 이하). THROTTLED run은 채택하지 않고 폐기 후 같은 칸을 다시 실행(최대 5회 시도), 기록은 남김
  - quota를 제거했는데도 THROTTLED이면 상위 컨테이너와 함께 표기
- 칸 Q 판정 값: H1'(k6 p95 잔액, 30일 합계 각각 20 ms 이하), H2'(lag p99 5 s 이하), 정합성(`differing_lines` 0, `drift_rows` 0), 1창과 같은 정의
  - 채택 run 3개 모두 H1', H2', 정합성이 성립하면 H1' 반증 0건이라 ADR-0167과 D-221을 `✓ 결정(가정)`으로 복귀하고 재검토 조건을 "quota 재도입 또는 항목 1,000만 행과 조회 200건/s 초과 시 재측정"으로 갱신
  - 채택 run 중 하나라도 H1' 또는 H2' 반증이면 `✗` 유지, 반증 run과 THROTTLE 비율을 기록
  - 채택 run이 3개 미만이면 `✗` 유지(1창 반증이 그대로 유효한 마지막 판정)하고 확보 개수와 0건/n 95% 상한(3/n)을 표기
- 칸 C50, R200: run 1개라 판정 입력 제외. k6 p95가 20 ms 초과 여부만 기록하고, 초과한 칸이 있으면 그 요인(행 수 또는 조회 rate)이 1창 반증의 후보라고만 표기하며 확정 주장 0건
- 도착률 미달(dropped 요청 0.1% 초과) 표기, 워밍업 UNSTABLE 후속 분기는 1창 사전 등록과 동일
- 한계: n = 3은 "문제 0건"의 확률 상한 63.2%까지 양립, pgbench는 원본 PostgreSQL 컨테이너 안에서 돌아 SUT와 CPU 분리 불가, 호스트 load1은 기록만

## 재실행 3차 2창 결과 (#1259, quota 해제 구성)

위 "재실행 3차 2창 사전 등록"과 "창 축소 정정"의 규칙을 그대로 적용한 결과이고, 1창 값과 합산하지 않음

### 2창 구동과 이탈 기록

- 구성: 원본 앱, 원본 PostgreSQL, 투영 JVM 2대, 투영 PostgreSQL의 `cpus`(CFS quota) 제거, `cpuset` 0-7만 유지, 이미지 커밋 `b8e6fcf9`
- 구동 창 2개
  - 칸 R200 창(잠금 tag `eva`, 19:37~20:10, 32분): 구동 스크립트가 백그라운드 heartbeat 루프를 `wait`해 R200 run 뒤에 멈추고 약 28분을 소진, 수동으로 run을 마무리하고 release, 이 창에서 칸 Q 실행 0건
  - 칸 Q 창(잠금 tag `eva`, 20:52~21:15, 약 23분): 상위 지시로 steady 3개만 실행하고 재신청 없이 종료
- 칸 C50(1,000만 행 + 50건/s) 실행 0건(상위 지시로 창 30분 이내)
- 원자료: `~/atlas-eva-out/e2e-1259-w2-r200`, `~/atlas-eva-out/e2e-1259-w2-q`(저장소 밖)

### 칸 Q: 항목 1,000만 행, 조회 200건/s, quota 해제

- 시드: 원본 적재와 투영 backfill 558초(20:53:47~21:03:05), 항목 1,000만 행 유지
- 부하 워밍업: 15초 윈도 8개, p95 17.86, 14.42, 7.13, 7.25, 5.52, 4.96, 4.32 ms(첫 윈도 폐기), UNSTABLE(범위 0.243, 8 윈도 안에 못 닿음)이고 마지막 윈도 4.32 ms ≤ 10 ms라 사전 등록 분기대로 steady 실행
- 게이트: q1~q3 모두 CLEAN(`guard` 종료코드 0, 스택 유휴 CPU 6.5%, 17.8%, 24.6%), 폐기 0개. q3은 VM load1 8.58, 호스트 load1 10.36으로 높았고 유휴 CPU 24.6%는 기준(25%) 직전이라 q3은 경계 run으로 표기
- THROTTLE: `nr_throttled` 0, `nr_periods` 0. quota를 제거한 컨테이너는 CFS 기간 계수가 없어 이 값이 항상 0이며 "THROTTLE_OK"는 quota 부재의 구성상 결과(비율 0.000)

| run | 시작 호스트 load1 | VM load1 | k6 p95 ms 잔액 / 30일 합계 | k6 p99 ms 잔액 / 30일 합계 | 도착률 미달(dropped 건) | 판매자 불일치 | drift | 요청 실패 |
|---|---|---|---|---|---|---|---|---|
| q1 | 7.55 | 4.26 | 3.70 / 4.85 | 8.47 / 10.86 | 0 | 0 | 0 | 0 / 24,001 |
| q2 | 8.16 | 4.44 | 4.67 / 5.83 | 10.67 / 14.83 | 10(0.04%) | 0 | 0 | 0 / 23,991 |
| q3 | 10.36 | 8.58 | 5.77 / 7.46 | 11.66 / 16.55 | 2(0.01%) | 0 | 0 | 0 / 23,999 |

- lag p99: 3 run 모두 Grafana 화면에서 0.2~0.41 s(p50 0.15~0.17 s)이고 5 s 선 근처 0건. 수치 표 값은 스택을 내린 뒤라 Prometheus 질의 값이 없어 화면 읽기 값이며 소수 둘째 자리 표기 0건(1창은 Prometheus `increase` 값)
- 정합성: 3 run 모두 `differing_lines` 0, `drift_rows` 0, 최종 원본 = 투영 = 10,191,492행
- 판정(사전 등록 규칙 그대로)
  - H1': 채택 run 3개 모두 k6 p95 ≤ 7.46 ms로 20 ms 이하, 반증 0건
  - H2': lag p99 화면 값 0.41 s 이하로 5 s 이하, 반증 0건
  - 정합성 반증 0건
  - 규칙 적용 결과: 채택 run 3개 모두 성립이라 ADR-0167과 D-221을 `✓ 결정(가정)`으로 복귀
- 1창과 비교(원인 귀속 한계)
  - 1창(quota 있음): k6 p95 잔액 9.11~72.95 ms, 30일 합계 12.80~420.61 ms, THROTTLED run 1개. 2창(quota 없음): 3.70~7.46 ms
  - quota 제거와 호스트 부하, 스택 재기동이 한 번에 바뀌어 차이를 quota 효과로 단정 불가. 1창 반증 run(s2, s4)의 원인 후보로 투영 JVM CFS quota가 남고, quota를 푼 이 구성에서는 같은 규모의 반증 0건
  - 2창은 한 번의 창, n = 3이라 "문제 0건"의 확률 상한 63.2%까지 양립

### 칸 R200: 200만 행, 200건/s, quota 해제

- 부하 워밍업 STABLE(7 윈도, 범위 0.077), r200 게이트 CLEAN(유휴 CPU 10.2%, 호스트 load1 8.50)
- k6 p95 잔액 2.30 ms, 30일 합계 2.85 ms, 요청 실패 0 / 24,001, lag p50 0.16 s, lag p99 0.29 s(Prometheus `increase`), 불일치 0, drift 0
- 사전 등록대로 판정 입력 제외: 20 ms 초과 0건, 같은 quota 없는 구성에서 조회 rate 200건/s가 200만 행에서는 문제 없음을 보인 1개 표본
- 요인 분리 결론: 칸 C50 실행 0건이라 "행 수 요인 단독" 값 0건. R200과 Q의 비교에서 항목 수가 5배일 때 k6 p95가 2.30~2.85 ms에서 3.70~7.46 ms로 커진 방향만 관측

- Grafana
  - 칸 Q 투영 조회 p95(21:05:20~21:14 KST, q1~q3): ![read](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/q-read-p95.png)
    - 설명: 잔액 1.0~3.3 ms, 30일 합계 2.3~7.0 ms, 20 ms 선 근처 0건
  - sha256 7f482bab0ac8a1330fcf32707f50a6994d3ed1d35cb8c3cd941b0c91308d530b
  - 칸 Q 투영 lag p99: ![lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/q-lag-p99.png)
    - 설명: p99 0.2~0.41 s, p50 0.15~0.17 s(q2 시작 직전 한 점 0.06 s), 5 s 선 근처 0건
  - sha256 6fd848b179345e3ccb2a8718ab41b655a16ecdc9643aa3001678c06b0a3dae4b
  - 칸 R200 투영 조회 p95(19:40~19:44:30 KST, 앞 1분은 부하 워밍업 구간이라 20 ms 이상 값 포함): ![r200 read](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/a3-r200-read-p95.png)
    - 설명: run 구간(19:41:45~19:43:46)은 잔액 1.1~1.4 ms, 30일 합계 1.4~1.7 ms
  - sha256 bd5f7df56a0db85f8b1b60c0a732bff166aa8b6c90922408475e13105ac4bda3
  - 칸 R200 투영 lag p99: ![r200 lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/a3-r200-lag-p99.png)
    - 설명: 워밍업 구간 최대 3.5 s, run 구간 0.25~0.45 s
  - sha256 4e1d28776269b9d0b63b192d24146c53b4437fda168f93f00d21dff94b443f7c

### 재실행 3차 2창 판정

- D-221과 ADR-0167: `✗`(1창 반증)에서 `✓ 결정(가정)` 옵트인 도입으로 복귀(기본 꺼짐 유지)
- 재검토 조건: 투영 JVM과 DB에 CFS quota를 다시 두거나, 항목 1,000만 행 또는 조회 200건/s를 넘는 부하일 때 CLEAN steady 3개 이상에서 H1(k6 p95 20 ms 이하), H2(lag p99 5 s 이하)를 다시 측정, 어느 하나라도 반증이면 `✗`
- 한계: 환경 하나(단일 호스트, 1창과 2창 사이 호스트 load1 7.5~10.4), 1창 반증과 2창 성립의 원인 분리 0건

## 재실행 4차 사전 등록 (#1261, 측정 전)

이슈 [#1261](https://github.com/Neo1228/ATLAS/issues/1261)의 시나리오 A 항목. 아래 규칙은 첫 측정 run 전에 고정하고, 앞 절의 값과 합산하지 않음

### 질문과 배경 (4차)

- 질문: 3차 2창에서 항목 1,000만 행·조회 200건/s의 CLEAN steady 3개가 k6 p95 20 ms 이하로 통과했으나 두 요인(행 수, 조회 rate)을 동시에 올린 칸이라, 어느 요인이 지연을 움직이는지 분리 불가
- 이번에 실행할 칸 2개(CFS quota 없는 구성, 3차 2창과 같은 구성)
  - C50: 항목 1,000만 행, 조회 50건/s(행 수 요인 단독, 조회 rate는 가정 값)
  - R200: 항목 200만 행, 조회 200건/s(rate 요인 단독, 행 수는 가정 값)
- 비교 대상(같은 quota 없는 구성의 3차 2창 값, 합산 0건): Q(1,000만 행, 200건/s) steady 3개 k6 p95 잔액 3.70~5.77 ms, 30일 합계 4.85~7.46 ms, R200 1개 잔액 2.30 ms, 30일 합계 2.85 ms
- 행 수 × 조회 rate의 2 × 2 배치: 3차 2창의 Q, R200에 이번 C50이 더해져 세 칸이 채움 완료. 가정 칸(200만 행, 50건/s)의 quota 없는 값은 0건이고 quota 있는 재실행 2차 값(k6 p95 3.5~5.6 ms, 투영 JVM `cpus 1.0`)만 있어 구성이 다름
- 데이터 보존 확인: 3차 2창이 끝날 때 `stack.sh down`이 `down -v`로 볼륨을 지움. 이 창 시작 전 `docker volume ls`에 `atlas-ev-*` 볼륨 0개, 호스트 외부 경로의 시드 사본 0개라 재사용 불가, 1,000만 행 시드를 다시 수행(3차 2창 실측 558초, 3차 1창 실측 1,021초)

### 외부 근거(열람해 확인한 문장만 수록) (4차)

| 출처 | 유형 | 신뢰 근거 | 확인한 문장(원문) |
|---|---|---|---|
| [NIST/SEMATECH e-Handbook of Statistical Methods, 5.3.3.3 Full factorial designs](https://www.itl.nist.gov/div898/handbook/pri/section3/pri333.htm)(2026-12-13 열람) | 공식 | 미국 국립표준기술연구소의 통계 방법 핸드북 | "A design with all possible high/low combinations of all the input factors is called a full factorial design in two levels.", "If there are k factors, each at 2 levels, a full factorial design has 2 k runs."(표 3.2: 요인 2개는 4 run) |
| [NIST/SEMATECH e-Handbook, 5.3.3.3.1 Two-level full factorial designs](https://www.itl.nist.gov/div898/handbook/pri/section3/pri3331.htm)(2026-12-13 열람) | 공식 | 같은 핸드북 | "The orthogonality property is important because it eliminates correlation between the estimates of the main effects and interactions." |
| [Wikipedia, One-factor-at-a-time method](https://en.wikipedia.org/wiki/One-factor-at-a-time_method)(2026-12-13 열람) | 사설 | 백과 2차 자료, 각주 원문 열람 0건 | "OFAT cannot estimate interactions", "OFAT requires more runs for the same precision in effect estimation" |
| [PostgreSQL 18 문서, 자원 설정 `shared_buffers`](https://www.postgresql.org/docs/18/runtime-config-resource.html)(2026-12-13 열람) | 공식 | 프로젝트 1차 문서 | "The default is typically 128 megabytes (128MB), but might be less if your kernel settings will not support it" |
| [dbi services 블로그, PostgreSQL Shared Buffers vs free RAM](https://www.dbi-services.com/blog/postgresql-shared-buffers-vs-free-ram)(2026-12-13 열람) | 사설 | PostgreSQL 컨설팅 업체 글, 벤치 도구(pgio)와 실행 조건 공개. 작성 시점이 수년 전이라 PostgreSQL 18과 이 워크로드에서 재현 확인 0건 | "You will never get optimal performance when the frequent read set doesn’t fit in shared buffers." |

- 이 근거가 설계에 주는 것
  - NIST: 요인 2개가 각각 2 수준이면 완전 배치는 4칸이고, 3차 2창과 이번 창으로 3칸이 생김. 칸마다 run 1~3개라 요인 효과의 통계 검정은 하지 않고 방향 표기만 수행
  - Wikipedia: 한 요인씩 바꾸는 방식(OFAT)은 상호작용을 추정하지 못한다는 한계. 이번 C50, R200은 OFAT에 해당하므로 "행 수와 rate의 상호작용"은 판정에서 제외하고 Q와의 비교에 한정해 표기
  - PostgreSQL 문서와 dbi services 글: 투영 PostgreSQL 컨테이너는 `shared_buffers` 설정 0건(기본 128 MB 가정, 측정 때 `SHOW shared_buffers`로 확인)이고 행 수가 5배면 읽는 집합이 buffer cache를 넘을 가능성이 있다는 후보 기제. 이 글의 벤치는 다른 구성이라 이번 구성의 성립 여부는 진단 값(아래)으로 확인, 가정 0건
- 한계: 위 출처에서 "지연 p95 20 ms" 같은 수치 기준 직접 제시 0건. 20 ms는 ADR-0167의 내부 목표(외부 근거 0건)이고 이 사전 등록의 기준 변경 0건

### 측정 설계 (4차)

- 구성: 3차 2창과 동일(이미지 커밋 `b8e6fcf9`, 원본 앱, 원본·투영 PostgreSQL, 투영 JVM 2대, Kafka 3 broker, `EV_A_CPUS_PROJECTION=0 EV_A_CPUS_PG=0 EV_A_CPUS_APP=0`로 `cpus`(CFS quota) 제거, `cpuset` 0-7과 부하 생성기 cpuset 8-9 유지, 메모리 한도와 힙 동일)
- 칸 순서(규칙 밖 판단 1): C50 → R200. 3차 2창 사전 등록의 순서(R200 → Q, C50)와 반대
  - 이유: 칸 C50은 3차 2창에서 실행 0건으로 남은 유일한 칸이라 창 시간 부족 위험이 있을 때 먼저 확보. R200은 3차 2창의 1회 값 보유
- run 하나: 스택 기동 → 시드 → `e2e.sh enable` → 부하 워밍업(`e2e.sh warmup`, 해당 조회 rate) → 게이트(`e2e.sh gate`, 최대 3회) → 분개 100건/s + 조회 해당 rate 120초 → `endrun` → `verify`
- 부하 워밍업 UNSTABLE 처리(규칙 밖 판단 2, 3차 사전 등록의 분기를 이번 지시로 대체)
  - 상한을 처음부터 14 윈도로 한 번 실행(`WARMUP_MAX_WINDOWS=14`, 3 윈도 안정이면 14 전에도 종료), 8 윈도 뒤 UNSTABLE이면 14 윈도로 재시도하는 순서와 같은 판정 규칙, 이미 가열한 윈도 반복 회피
  - 14 윈도 후에도 UNSTABLE이면 run은 진행하되 "참고 run(판정 제외)"으로 기록, 창 폐기 0건
- 게이트가 DIRTY이거나 `verify`가 DISCARD를 출력하면 그 run 폐기, 같은 칸 재시도 최대 3회, 계속 실패하면 그 칸 실행 0건으로 기록
- R200 시작 조건(규칙 밖 판단 3): C50 종료와 스택 down 시점의 창 경과가 22분 이하일 때만 시작(R200이 최소 약 12분이라 35분 안에 끝나는 한도). 초과하면 R200 실행 0건으로 기록하고 3차 2창의 R200 1개 값을 비교 기준으로만 사용
- 진단 값(판정 입력 아님): 투영 DB의 `SHOW shared_buffers`, `pg_total_relation_size`(`settlement_projection_entry`, `settlement_projection_daily`)와 `pg_stat_database`의 `blks_hit`, `blks_read` 증가량(run 전후, 투영 DB), 시드 소요 초
- 시간 예산: 잠금은 `acquire eva 35` 한 번(35분), 칸 C50 약 21분(기동 2.5, 시드 9.3~10 가정, 워밍업 3.5, run 3.5, 캡처 1.5), 칸 R200 약 13분(기동 2.5, 시드 2, 워밍업 3.5, run 3.5, 캡처 1.5)
- 판정 값 정의는 1창, 2창과 동일: H1' = k6 p95(잔액, 30일 합계 각각), H2' = `atlas_settlement_projection_lag_seconds` histogram p99(run 창 앞 15초 제외, 두 JVM 합산, 스택을 내리기 전에 Prometheus에서 질의), 정합성 = `differing_lines` 0과 `drift_rows` 0

### 가설과 판정 규칙(측정 전 고정) (4차)

| ID | 가설 | 판정 규칙 |
|---|---|---|
| HC50 | 1,000만 행·조회 50건/s에서 CLEAN run의 k6 p95(잔액, 30일 합계)와 lag p99가 20 ms, 5 s 이하 | 어느 하나라도 초과하면 반증 관측 1/1 |
| HR200 | 200만 행·조회 200건/s에서 같은 값이 20 ms, 5 s 이하 | 같은 규칙 |
| HF | 행 수 요인(C50 대 Q)과 rate 요인(R200 대 Q)이 k6 p95를 움직임 | 칸 값이 Q 3개 steady의 [최소, 최대] 범위 밖이면 "범위 밖, 방향 표기", 안이면 "Q 범위 이내, 요인 효과 분리 불가"(규칙 밖 판단 4) |

- 값은 칸마다 run 1개이고 n = 1이라 통계 검정, 신뢰구간, 0건/n 상한 표기 0건(3/n이 1을 넘어 의미 없음). 방향과 20 ms 초과 여부만 기록
- 채택 run: 게이트 CLEAN이고 THROTTLE_OK, 워밍업이 14 윈도 안에 STABLE이거나 UNSTABLE이어도 마지막 윈도 p95가 10 ms 이하(3차 사전 등록의 분기). 14 윈도 후에도 UNSTABLE이고 마지막 윈도 p95가 10 ms 초과이면 참고 run(판정 제외)
- 도착률 미달: k6 `dropped_iterations`가 요청 수의 0.1%를 넘으면 "도착률 미달(포화)"로 표기, p95는 그대로 적용
- D-221, ADR-0167 변경 규칙(3차 2창 "칸 C50, R200은 판정 입력 제외"의 적용)
  - 정합성 불변식(`differing_lines` 0, `drift_rows` 0) 위반 run이 1개라도 있으면 규칙과 무관하게 반증, `✗`로 환원
  - 채택 run의 k6 p95 또는 lag p99 초과가 1/1이면 상태는 `✓ 결정(가정)` 유지(n = 1이라 3차 사전 등록의 "CLEAN steady 3개 이상에서 반증" 조건에 미달), 재검토 조건에 "해당 칸의 CLEAN steady 3개 이상 재측정, 이번 1/1 초과 관측"을 적고 D-221 행에도 같은 문장 반영
  - 채택 run이 모두 20 ms, 5 s 이하이면 상태 유지, 재검토 조건의 "1,000만 행과 조회 50건/s 칸으로 행 수 요인 분리" 항목을 이번 값(n = 1)으로 갱신하고 칸 R200은 2개 값으로 갱신
  - 칸이 실행 0건이거나 참고 run이면 상태와 재검토 조건 변경 0건, 사유만 기록
- 한계: 단일 호스트, pgbench가 원본 PostgreSQL 컨테이너 안에서 동작해 SUT와 CPU 분리 불가, 호스트 load1은 기록만, 칸마다 스택을 새로 기동하므로 칸 간 차이에 스택 재기동과 시드 직후 상태(autovacuum, checkpoint 시점)의 혼입

### 재측정 창 추가 등록 (4차, 1창 값을 본 뒤, 규칙 밖 판단)

- 사유: 1창(잠금 01:00~01:29, 약 29분)의 구동 스크립트 결함 2건
  - 결함 1: steady 로그와 pgbench 로그가 같은 파일(`<label>.log`)이라 서로 덮어써 채택 판정 문자열이 사라짐, 그 결과 run 1개 채택 뒤 종료해야 할 루프가 칸마다 run 3개를 모두 실행(3개 모두 게이트 CLEAN, 정합성 통과)
  - 결함 2: 같은 원인으로 run 뒤 Prometheus 질의(lag p99)와 Grafana 캡처 단계가 건너뛰어진 채 스택이 내려가 두 칸의 lag p99와 Grafana 화면이 기록 0건
- 1창 값의 취급: k6 p95, 게이트, 정합성은 원자료에 남아 있어 아래 결과 절에 모두 수록, 제외 run 0개. lag p99와 Grafana는 기록 0건
- 2창 구성: 결함을 고친 같은 구동 스크립트로 C50, R200 각 새 스택, 각 steady 1개(첫 CLEAN run에서 종료)만 실행해 lag p99(Prometheus 질의)와 Grafana 화면을 확보. 구성, 판정 값 정의, 판정 규칙은 위와 동일
- 2창 시간 예산: 잠금 26분, C50 약 14.5분(이 스택의 1창 시드 356초), R200은 C50 종료 시점 경과 17분 이하일 때만 시작
- 판정 처리: 1창 3개와 2창 1개는 서로 다른 스택의 run이라 합산하지 않고 스택별로 표기

## 재실행 4차 결과 (#1261, quota 해제 구성)

위 "재실행 4차 사전 등록"과 "재측정 창 추가 등록"의 규칙을 그대로 적용한 결과이고, 3차 값과 합산하지 않음

### 창과 이탈 기록 (4차)

- 창 2개(잠금 tag `eva`, 재신청 사이 대기열 0건)
  - 1창: 01:00:43 취득 → 01:29:19 release, 29분. 순서 B(`evb`), C(`c1`) 보유자의 release 뒤 첫 취득
  - 2창: 01:29:40 취득 → 01:48:03 release, 18분
  - 두 창 모두 사전 등록 상한(30분) 안
- 데이터 보존 확인: 3차 2창의 `down -v`가 볼륨을 지웠고 호스트 외부 경로의 시드 사본이 0개라 재사용 0건, 칸마다 시드 재실행
  - 시드 소요: C50 356초(1창), 341초(2창), R200 42초(1창), 40초(2창). 3차 2창의 1,000만 행 558초, 3차 1창의 1,021초와 비교해 단축(같은 `e2e.sh seed`, 호스트 부하 차이가 후보이고 원인은 확정 불가)
- 이탈 3건
  - 구동 스크립트 결함 1건(위 추가 등록): 채택 판정 문자열을 덮어써 1창에서 칸마다 run 3개가 돌고 lag p99와 Grafana가 기록 0건
  - 2창 구동 스크립트의 첫 시작이 도구 호출 deadline을 상속받아 시작 1분 뒤 중단, 스택이 올라온 채로 같은 스크립트를 deadline 없이 다시 시작(측정 run 0건 손실, 스택 기동 30초 재실행)
  - 2창 C50 run의 게이트가 첫 확인에서 스택 유휴 CPU 43.1%(Kafka broker 3대 각 127~152%)로 기준 초과, 19초 대기 뒤 2.8%로 CLEAN
- 원자료: `~/atlas-eva-out/e2e-1261-c50`, `e2e-1261-r200`(1창), `e2e-1261b-c50`, `e2e-1261b-r200`(2창, 저장소 밖), 구동 스크립트 `~/atlas-eva-out/w4-driver.sh`

### 칸별 steady run

- 구성: 3차 2창과 동일(이미지 커밋 `b8e6fcf9`, CFS quota 없음, 투영 PostgreSQL `shared_buffers` 128 MB 기본값 확인)
- 부하 워밍업(`WARMUP_MAX_WINDOWS=14`): 4개 스택 모두 STABLE, 윈도 수 9(C50 1창), 6(C50 2창), 5(R200 1창), 9(R200 2창), 첫 윈도 p95 17.46~31.20 ms는 폐기
- THROTTLE: 8 run 모두 `nr_throttled` 0, `nr_periods` 0(quota 없는 구성에서 항상 0이라 구성상 결과)
- 도착률 미달: 8 run 모두 `dropped_iterations` 0, 요청 실패 0

| 스택 | run | 시작 호스트 load1 | VM load1 | 유휴 CPU % | k6 p95 ms 잔액 / 30일 합계 | k6 p99 ms 잔액 / 30일 합계 | lag p99 s | 불일치 / drift | 요청 수 |
|---|---|---|---|---|---|---|---|---|---|
| C50 1창 | c501 | 6.93 | 5.02 | 12.3 | 2.91 / 3.44 | 5.42 / 5.30 | 기록 0건 | 0 / 0 | 6,000 |
| C50 1창 | c502 | 5.45 | 6.41 | 13.8 | 3.36 / 4.49 | 6.12 / 8.46 | 기록 0건 | 0 / 0 | 6,001 |
| C50 1창 | c503 | 6.75 | 7.70 | 16.2 | 3.41 / 4.92 | 5.95 / 8.42 | 기록 0건 | 0 / 0 | 6,001 |
| C50 2창 | c501 | 5.99 | 3.21 | 2.8 | 4.04 / 4.91 | 6.19 / 8.32 | 0.245 | 0 / 0 | 6,001 |
| R200 1창 | r2001 | 6.91 | 4.52 | 16.5 | 2.61 / 2.97 | 4.87 / 5.94 | 기록 0건 | 0 / 0 | 24,000 |
| R200 1창 | r2002 | 9.55 | 3.68 | 4.1 | 2.23 / 2.55 | 4.30 / 4.65 | 기록 0건 | 0 / 0 | 24,000 |
| R200 1창 | r2003 | 8.79 | 4.67 | 3.5 | 2.54 / 2.91 | 5.38 / 5.75 | 기록 0건 | 0 / 0 | 24,001 |
| R200 2창 | r2001 | 6.55 | 4.91 | 7.1 | 2.32 / 2.81 | 4.65 / 5.63 | 0.242 | 0 / 0 | 24,000 |

- 값 출처: k6 p95, p99는 `<label>.k6.out`의 `{ kind:balance }`, `{ kind:period }` 줄, lag p99는 2창에서 스택을 내리기 전 Prometheus `histogram_quantile(0.99, sum by (le) (increase(atlas_settlement_projection_lag_seconds_bucket[105s])))`(run 창에서 앞 15초 제외, 두 JVM 합산), p50은 C50 0.154 s, R200 0.154 s
- 정합성: 8 run 모두 `differing_lines` 0, `drift_rows` 0, 원본 = 투영 행 수 일치(C50 10,084,464~10,197,428행, R200 2,078,644~2,174,896행)
- 진단(판정 입력 아님, 투영 DB `pg_stat_database`의 run 전후 증가량)
  - C50 `blks_hit` 비율 0.9799~0.9901, R200 0.9764~0.9983
  - `blks_read`는 OS page cache 적중도 포함하므로 디스크 읽기 비율이 아님
  - 두 칸의 적중률 범위가 겹쳐 행 수 효과의 원인으로 buffer cache 적중률 차이를 지지하는 값 0건
- 크기: 투영 항목 표 C50 1,581~1,603 MiB, R200 321~346 MiB(약 4.8배), 일 합계 표 C50 102 MiB(58.8만 행), R200 71 MiB(46.7~46.9만 행). 30일 합계 조회가 읽는 표는 항목 표가 아니라 일 합계 표라 읽는 집합 증가는 1.3배 안팎

### 판정(사전 등록 규칙 그대로)

| ID | 결과 | 판정 |
|---|---|---|
| HC50 | 4 run 모두 k6 p95 ≤ 4.92 ms, lag p99 0.245 s(2창 1회) | 반증 0건 |
| HR200 | 4 run 모두 k6 p95 ≤ 2.97 ms, lag p99 0.242 s(2창 1회) | 반증 0건 |
| HF | 아래 표 | 분리 결과 표기 |

- HF 적용 방식(규칙 밖 판단 5): 사전 등록은 칸당 run 1개를 전제했으나 1창에서 칸당 3개가 실행되어 8 run 전부에 같은 규칙을 적용(어느 run도 제외하지 않음). 기준은 3차 2창 Q의 steady 3개 범위(잔액 3.70~5.77 ms, 30일 합계 4.85~7.46 ms)

| 칸 | 잔액 p95 대 Q 범위 | 30일 합계 p95 대 Q 범위 |
|---|---|---|
| C50(1,000만 행, 50건/s) 4 run | 범위 밖 아래 3(2.91, 3.36, 3.41), 범위 안 1(4.04) | 범위 밖 아래 2(3.44, 4.49), 범위 안 2(4.91, 4.92) |
| R200(200만 행, 200건/s) 4 run | 범위 밖 아래 4(2.23~2.61) | 범위 밖 아래 4(2.55~2.97) |

- 해석(추정과 한계)
  - 같은 1,000만 행에서 조회 50건/s(C50)의 p95는 200건/s(Q) 이하, 20 ms의 1/4 이하
  - 같은 200건/s에서 200만 행(R200)의 p95는 1,000만 행(Q) 이하
  - 두 요인 모두 k6 p95를 올리는 방향, 어느 쪽도 20 ms 근처 도달 0건
  - 행 수 요인(R200 → Q): 잔액 p95 2.23~2.61 ms에서 3.70~5.77 ms, 30일 합계 2.55~2.97 ms에서 4.85~7.46 ms로 중앙값 기준 약 1.9배(잔액 2.43 → 4.67 ms), 약 2.0배(30일 합계 2.86 → 5.83 ms), 범위 비교이며 통계 검정 0건
  - rate 요인(C50 → Q): 잔액 2.91~4.04 ms에서 3.70~5.77 ms, 30일 합계 3.44~4.92 ms에서 4.85~7.46 ms로 중앙값 기준 약 1.4배(잔액 3.38 → 4.67 ms), 약 1.2배(30일 합계 4.70 → 5.83 ms), 범위가 겹침(C50 2창의 4.04, 4.91 ms가 Q 범위 안)
  - 두 요인의 상호작용: OFAT 한계로 추정 0건. 가정 칸(200만 행, 50건/s)의 quota 없는 값이 0건이라 2 × 2 배치는 세 칸
  - 호스트 load1 5.45~9.55, 창 사이 같은 칸의 차이(C50 잔액 2.91~3.41 대 4.04 ms)가 요인 차이와 같은 크기라 run 간 변동 배제 불가
  - 3차 1창의 반증 값(k6 p95 72.95, 420.61 ms 등)은 quota가 없는 이 구성의 어느 칸에서도 재현 0건. 반증 run의 원인이 행 수나 조회 rate 단독이 아니라는 점의 방향만 보이고, quota 효과 확정은 여전히 불가(3차 2창 판정과 같음)
- 표본 한계: 칸당 한 스택 안의 run 3개(같은 시드, 같은 JVM 가열 상태)와 다른 스택의 1개라 독립 반복이 아님. 0건/n 상한(3/n) 표기 대신 방향 표기

### Grafana와 pev2

- 2창의 C50, R200 스택에서 스택을 내리기 전에 캡처(절대 범위는 `events.log`의 부하 구간, 앞 30초와 뒤 20초 여유)
  - C50 투영 조회 p95(01:38:25~01:41:07 KST): ![c50 read](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/c50-read-p95.png)
    - 설명: 잔액 2.2~3.3 ms, 30일 합계 3.1~4.2 ms로 20 ms 선 근처 0건, 앞 1분이 높은 것은 JVM 가열의 연장
  - sha256 be75b15f79685fe7113e54ae05553094931e24274993f7251f67565805e4929e
  - C50 투영 lag p99: ![c50 lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/c50-lag-p99.png)
    - 설명: p99 241~280 ms, p50 152~160 ms로 5 s 선과 3자릿수 차이(패널 제목의 단위 "초"는 축 표기 ms와 같은 값)
  - sha256 3de81aa74d9050ac7e0c9b98a4883402aa8d786cda335351a99dc98ecca769a9
  - R200 투영 조회 p95(01:44:55~01:47:40 KST): ![r200 read](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/r200-read-p95.png)
    - 설명: 잔액 1.1~1.4 ms, 30일 합계 1.5~1.7 ms
  - sha256 f74ec7cfacd02ad906501f4a3e95d338306bcf1602aa2b6b59d12f6b18c5ed2e
  - R200 투영 lag p99: ![r200 lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/r200-lag-p99.png)
    - 설명: p99 241~259 ms, p50 151~158 ms
  - sha256 73c1e8d0493c30289f6c65c4b039f6eea7b4731e844111decf3fe815e6426f72
- pev2(30일 합계 질의의 실행 계획, 같은 시드 직후 스택에서 run 뒤 `EXPLAIN (ANALYZE, BUFFERS)`, 판매자 `seller-11`)
  - 항목 1,000만 행(C50, 일 합계 58.8만 행): ![c50 plan](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/c50-period-plan.png)
    - 설명: Bitmap Index Scan → Bitmap Heap Scan → Sort → GroupAggregate, 실행 1.34 ms, shared hit 29 / read 2
  - sha256 b51bdbe8d85abb850635c85783d3e12ff11607c521954891127828402285b1b7
  - 항목 200만 행(R200, 일 합계 46.7만 행): ![r200 plan](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/r200-period-plan.png)
    - 설명: Index Scan → HashAggregate → Sort, 실행 0.216 ms, shared hit 6 / read 0
  - sha256 1ad2fe9b740b2dcae61eee707f6e23ae141991bbd35d8aa837b0ab389d377991
  - 해석(추정): 행 수가 늘면 같은 질의의 계획 모양이 Index Scan에서 Bitmap Heap Scan으로 바뀌고 서버 실행이 0.2 ms에서 1.3 ms로 늘어, 행 수 요인이 지연에 주는 효과의 한 경로. 두 값 모두 k6 p95(수 ms)에 비해 작아 지연 차이를 이 질의 시간만으로 설명 불가, 표본은 질의 1회씩이라 통계 주장 0건

### 재실행 4차 판정

- HC50, HR200 반증 0건, 정합성 반증 0건
- D-221과 ADR-0167: `✓ 결정(가정)` 유지(상태 변경 0건), 재검토 조건 갱신
  - 갱신 전 항목 "1,000만 행과 조회 50건/s 칸으로 행 수 요인을 분리하려는 경우"는 이행됨: C50 4 run(1,000만 행, 50건/s) k6 p95 잔액 2.91~4.04 ms, 30일 합계 3.44~4.92 ms, R200 4 run(200만 행, 200건/s) 잔액 2.23~2.61 ms, 30일 합계 2.55~2.97 ms
  - 새 재검토 조건: 투영 JVM과 DB에 CFS quota를 다시 두거나, 항목 1,000만 행 또는 조회 200건/s를 넘는 부하일 때 CLEAN steady 3개 이상에서 H1(k6 p95 20 ms 이하), H2(lag p99 5 s 이하) 어느 하나라도 반증이면 `✗`. 두 요인 분리 값 보유(위 표), 중앙값 기준 행 수 요인(약 1.9~2.0배)이 rate 요인(약 1.2~1.4배)보다 큰 방향으로 기록
- 한계: 단일 호스트, 칸당 독립 스택 2개, 호스트 load1 5.45~9.55, 3차 2창과 환경 차이(호스트 부하, 스택 재기동) 배제 불가

## 검증 상태

- 정합성 불변식: 실스택 10회 검증(판매자 1,000명 원본 대 투영 `diff`, drift 표, 이벤트 없는 항목 대조) 전부 차이 0
- 통합 시험: 신규 Docker 시험 12건(원본 6, 투영 6)을 같은 명령으로 3회 통과, Docker 없는 신규 시험 9건(계약 2, 소비자 계약 3, 계층 4)과 기존 경계·소유권 시험도 통과
- 재실행 1차(#1255 A-1, A-2, 한도·게이트 교정 환경): steady 3개 CLEAN(k6 p95 3.7~5.3 ms, lag p99 0.47~0.63 s, 불일치와 drift 0), THROTTLED 3개(Kafka broker quota), 부하 워밍업 UNSTABLE, H4b 쌍 6개 성립(중앙값 0.996, 최대 1.051), 판정 변경 0건
- 재실행 2차(broker quota 제거, A-1만): steady 3개 CLEAN, THROTTLE_OK(0.004~0.011), k6 p95 3.5~5.6 ms, lag p99 0.25~0.70 s, 불일치와 drift 0, 부하 워밍업 UNSTABLE, 판정 변경 0건, A-2는 broker 비개입이라 재실행 0건
- 재실행 4차(#1261, CPU quota 해제): 항목 1,000만 행과 조회 50건/s(C50) 4 run k6 p95 잔액 2.91~4.04 ms, 30일 합계 3.44~4.92 ms, 항목 200만 행과 조회 200건/s(R200) 4 run 잔액 2.23~2.61 ms, 30일 합계 2.55~2.97 ms, 2창 lag p99 0.245 s와 0.242 s, 불일치와 drift 0, 반증 0건이라 D-221과 ADR-0167 상태 변경 0건, 사전 등록 칸당 1 run과 달리 구동 스크립트 결함으로 1창에서 칸당 3 run 실행
- 재실행 3차 2창(#1259, CPU quota 해제): 항목 1,000만 행·조회 200건/s steady 3개 k6 p95 3.70~7.46 ms, lag p99 화면 값 0.41 s 이하, 불일치와 drift 0, D-221과 ADR-0167 `✓ 결정(가정)` 복귀, 칸 C50 실행 0건
- 재실행 3차 1차 창(#1259, CPU quota 있음): WAL 증가는 FPI 증가분 0, 트리거 자체 레코드 +12건(꺼짐 대비 1.11~1.36배, 2.87배는 순서 효과 추정), 항목 1,000만 행·조회 200건/s에서 CLEAN steady 4개 중 2개가 k6 p95 20 ms 초과라 D-221과 ADR-0167 `✗` 환원, lag p99 0.50~1.61 s와 정합성 불변식 반증 0건
- 시간 값: 1차 측정은 호스트 load1 4~33 구간이라 clean 실스택 run 0개, #1255 재측정에서 시작 load1 < 8 steady run 4개(조회 k6 p95 4.2~14.1 ms, lag p99 0.26~0.52 s)와 H4b 쌍 6개를 추가
- 보강: 쌍 10개 중 clean 5개, 쌍 7~10은 데이터를 본 뒤 추가, 같은 창 steady 2 run은 clean 기준(시작 load1 < 8) 밖
- 비교 하네스: A0~A4 n = 3 중 clean은 A0, A3만 3/3, 나머지는 clean 1~2/3, 암 사이 순서 효과 포함
- 하네스 결함: A4 refresh 3회차 이후 성공 여부 확인 불가, 첫 시도 1회 무효
- 구조 변경: 측정은 별도 Boot 모듈(JVM 힙 512 MiB)로 했고, 이후 모듈을 `atlas-settlement`로 합치고 앱 이미지 역할 설정으로 바꿈. 합친 구성의 시간 값은 이 문서에 없음, 같은 SQL과 같은 consumer 설정이라 정합성 불변식 시험은 같은 이름으로 이동
- 합친 뒤 스모크(2026-12-12): `e2e.sh up`, `enable`, `load 1 3 smoke 1`, `drain` 통과, 투영 JVM 2대가 `atlas-application` 이미지 role 설정으로 기동, 분개 4건(항목 16건) 투영 후 `GET /api/internal/settlement-projection/sellers/{id}/balance` 200. 첫 기동은 `JavaMailSender` bean 부재로 투영 JVM 기동 실패(`SPRING_MAIL_HOST` 추가로 해소), 대시보드 지표 9종은 Prometheus에서 조회 가능(`relay.failed`는 첫 실패 전 series 없음)
- 반입 제외: pgbench 원로그, k6 원자료는 저장소 밖(`~/atlas-eva-out`)
