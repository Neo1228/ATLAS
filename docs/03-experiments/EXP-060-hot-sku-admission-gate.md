# EXP-060: 초과 주문 집중 시 PostgreSQL 포화 한계

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `100/300/500/1,000/2,000 orders/s`, VU `300-3,000`, S/P `P2/S3`

- 질문: 재고 100 SKU 1개에 초당 100~2,000건 유입 시 거절 주문의 order DB 비용으로 인한 처리량 붕괴 여부
- 후속 질문: 붕괴 지점
- 상태: 탐색 실험(도착률당 기준선 1~3회, gate 1~2회, 단일 호스트), 운영 SLO·용량 보증 배제
- 날짜: 2026-11-23(결과 파일 시각 02:52~03:39, 06:54~07:13)
- 관련: [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [EXP-053](EXP-053-inventory-location-failure-load.md), [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md)(도입 조건)

## 해석 주의 (2026-11-23)

- 근거 ADR: [ADR-0068](../02-decisions/adr/ADR-0068-external-research-direction-review.md)
- 기준선·gate: 서로 다른 시각의 실행, 도착률당 기준선 1~3회, gate 1~2회
- 기준선 반복 변동: `1,000`/s 383.0~525.0(최대/최소 1.37배), `2,000`/s 456.0~`1,041.9`(2.28배)
- 퍼센트 개선·절대 처리량: 근거 사용 배제
- 방어 가능 결론: 거절 주문의 durable 쓰기 생성, 해당 쓰기 제거 시 포화 지점 자릿수 수준 이동
- 짝 반복 비교·gate 변형(Redis, precheck): [EXP-062](EXP-062-admission-gate-paired-comparison.md), [EXP-063](EXP-063-redis-gate-failopen-and-paired-rerun.md)

## 환경과 입력

- 격리 새 Compose project: 측정마다 생성·삭제
- container CPU/메모리 한도
  - application: 3 CPU/2 GiB(Hikari 최대 10)
  - order PostgreSQL: 2 CPU/2 GiB
  - inventory-location: 1 CPU/1 GiB(Hikari 20), 전용 PostgreSQL 1 CPU/1 GiB
  - k6: 1 CPU/1 GiB
  - Redis 7.4: 1 CPU/512 MiB(영속화 끔, gate 실행에만 기동)
  - order-mailpit: 0.25 CPU
- runtime: JDK 25, PostgreSQL 18.6
- host 공유: 모든 구성요소 단일 호스트
- Docker VM vCPU: 이 실험 미기록, 같은 날 [EXP-062](EXP-062-admission-gate-paired-comparison.md) 8 vCPU
- 한도 합: Redis 제외 8.25, Redis 포함 9.25 CPU
- 입력: 위치 1개, 재고 100 SKU, 주문 1건 = SKU 1줄
- 부하: 워밍업 100/s × 10초 후 100/300/500/1,000/2,000 주문/초 20초
- 부하 방식: constant-arrival-rate, k6 VU 300~3,000
- 비교: 같은 입력의 gate 끔 기준선·gate 켬 실행
- 기준선 구성: run1/run2/base3, 2,000/s는 run1/base3/run3-2000
- run3-2000: gate 설정 미기록, 주문당 DB tx 동일(5.78)로 기준선 분류
- gate 구성 Redis: gate1, gate2
- gate 구성 precheck: precheck1, precheck2
- 같은 날 스윕 Redis: redis3
- 지표 `dropped`: 도착률×20초(예: 1,000/s = 20,000건) 중 VU 부족으로 미시작 반복 수
- 지표 `completed/s`: 완료 반복 수 ÷ k6 전체 실행 시간(종료 대기 포함)
- 지표 주문당 DB tx: order DB 트랜잭션 증가량에서 유휴 시간분 제외 후 주문 수로 나눈 값
- 기준선: [ADR-0046](../02-decisions/adr/ADR-0046-order-payment-transactional-outbox.md) 원칙(원격 호출의 DB 트랜잭션 밖 실행)을 그대로 따르는 현재 구현
- 재현: `load-tests/run-hot-sku-coordinator.sh`(gate = `GATE=redis` 또는 `GATE=precheck`)
- 결과 원본: Git 제외 로컬 디렉터리의 `hot-sku-coordinator/`, git 제외로 저장소만으로 재현·검증 불가

## 결과

- 기준선(gate 끔): 도착률당 n=3, 20초 측정
- 개별 값 순서: run1/run2/base3, 2,000/s만 run1/base3/run3-2000(run2 2,000/s 요약 없음)

| 도착률(주문/s) | n | completed/s 개별 값 | completed/s 범위 | dropped 범위 | 주문당 DB tx 범위 |
| ---: | ---: | --- | --- | --- | --- |
| 100 | 3 | 100.0 / 99.9 / 100.0 | 99.9~100.0 | 0 | 5.60~5.70 |
| 300 | 3 | 299.5 / 299.8 / 299.7 | 299.5~299.8 | 0 | 5.85~5.89 |
| 500 | 3 | 499.3 / 499.6 / 499.7 | 499.3~499.7 | 0 | 5.84~5.89 |
| 1,000 | 3 | 484.7 / 383.0 / 525.0 | 383.0~525.0 | 7,912~10,239 | 5.75~5.94 |
| 2,000 | 3 | 456.0 / 616.9 / 1,041.9 | 456.0~1,041.9 | 17,351~28,498 | 5.76~5.94 |

- Redis gate 실행: 도착률당 n=2, 20초 측정, gate1/gate2

| 도착률(주문/s) | completed/s | dropped | 주문당 DB tx |
| ---: | --- | --- | --- |
| 100 | 99.9 / 100.0 | 0 / 0 | 0.15 / 0.18 |
| 300 | 288.0(이상치) / 299.7 | 203 / 0 | 0.08 / 0.07 |
| 500 | 499.3 / 498.3 | 0 / 0 | 0.04 / 0.04 |
| 1,000 | 992.2 / 991.3 | 140 / 152 | 0.02 / 0.02 |
| 2,000 | 1,959.2 / 1,938.1 | 779 / 1,096 | 0.01 / 0.01 |

- 같은 날 오후 단일 스윕: 06:54~07:13, 도착률당 n=1, 20초 측정
- 셀 형식: completed/s(dropped)
- base3: 위 기준선 1회
- precheck 2회: 품절 음성 캐시 gate
- redis3: Redis gate
- jar·gate 설정: 결과 디렉터리 이름으로만 구분, 별도 확인 미실시

| 도착률(주문/s) | base3(gate 끔) | precheck1 / precheck2 | redis3 |
| ---: | --- | --- | --- |
| 100 | 100.0 (0) | 99.6 (0) / 99.9 (0) | 99.9 (0) |
| 300 | 299.7 (0) | 299.8 (0) / 299.6 (0) | 299.7 (0) |
| 500 | 499.7 (0) | 498.2 (26) / 497.7 (31) | 499.0 (9) |
| 1,000 | 525.0 (7,912) | 981.5 (350) / 985.2 (280) | 984.3 (291) |
| 2,000 | 616.9 (25,708) | 1,303.2 (12,315) / 1,907.4 (1,836) | 1,956.1 (836) |

- 기준선 거절 주문: `order_inventory_reservation_workflow` 행 1개(FAILED) 생성, 주문당 약 5.6~5.9 DB 트랜잭션
- Redis gate: 거절 주문의 workflow 행·location 호출 없음, workflow 행 증가 = 승인 100건
- precheck: 음성 캐시 충전 전 통과 요청의 durable 경로 하강, 추가 행 발생([EXP-063](EXP-063-redis-gate-failopen-and-paired-rerun.md): 26~33행)
- 기준선 500/s: 3회 모두 드롭 0, 전체 요청 p50 4.8~28.9 ms
- 기준선 1,000/s: completed/s 383.0~525.0 포화, p50 2.4~3.8 s
- 기준선 2,000/s: completed/s 456.0~1,041.9
- 기준선 2,000/s 변동: run 간 2.28배 차이, p50 2.3~5.4 s
- 1,000/s 이상: gate 실행 전부 기준선 초과
- 1,000/s: gate 5회 981.5~992.2 대 기준선 3회 383.0~525.0
- 2,000/s: gate 5회 1,303.2~1,959.2
- 2,000/s 기준선 3회: 456.0~1,041.9 대비
- 2,000/s gate 5회 중 4회: 1,907.4~1,959.2
- precheck1 1,303.2: 같은 스윕 precheck2 1,907.4와 1.46배 차이, 구성 내 run 변동 큼
- 불변식: 모든 실행 승인(RESERVED) ≤ 100, location 용량 보존(available+reserved+claimed=initial)
- RESERVED 100 미만 실행: gate1 300/s(98), Hikari 40 진단 2,000/s(83), 둘 다 오버셀 미해당
- gate1 300/s: 이상치(드롭 203, p95 1,568.8 ms)
- gate1 원인: 미조사, 같은 스택 워밍업 fail_open 10건
- gate2 300/s: 정상
- 진단(gate 끔, Hikari 최대 풀 10→40, 03:05, 도착률당 n=1)
- 진단 500/s: 499.4(드롭 0)
- 진단 1,000/s: 247.8(dropped 10,865)
- 진단 2,000/s: 79.5(dropped 37,227, RESERVED 83)
- 진단 해석: 풀 확대에도 기준선 하회, 원인 미조사, 기준선 범위 미포함

## 실패 주입: Redis 중지(1,000/s)

- 입력: 재고 100 SKU, 도착률 1,000/s × 20초(offered 20,000건)
- 중지 시점: k6 시작 후 8.03~8.04초(3회 모두), `REDIS_KILL_AFTER=8`
- 조건: 위와 동일, 실행 03:30~03:39
- '중지 후 완료 속도': k6 누적 완료 곡선(약 1초 간격)의 중지 약 2초 뒤~실행 종료 기울기

| 구성 | n | 실행 시간(s) | completed/s | dropped | FAILED workflow 행 | 중지 후 완료 속도(/s) | 오버셀 |
| --- | ---: | --- | --- | --- | --- | --- | --- |
| breaker 미적용 | 1 | 35.8 | 355 | 7,299 | 5,294 | 189 | 0건 |
| breaker 적용(down2 / down3) | 2 | 23.0 / 22.7 | 707 / 730 | 3,774 / 3,472 | 8,562 / 8,861 | 595 / 626 | 0건 |

- breaker 미적용: 중지 후 완료 속도 189/s
- 비교 한계: 기준선 completed/s 383.0~525.0 = 전체 실행 시간 기준, 산출 방식 차이로 개략 비교만
- 원인 해석(추정): 요청별 죽은 Redis command timeout(200ms) 대기, 계측 미분리
- breaker(기본 cool-down 2초): 595~626/s, gate 정상 991.3~992.2/s 미달
- Redis 장애 시 안전성: 오버셀 없음, 201/409 외 응답 0건 유지
- 처리량: gate 정상 시 수준 미회복
- `설계상 제외`: 복구 후 breaker 닫힘 동작
- 비교 범위: breaker 미적용 n=1·적용 n=2, 차이는 크기 아닌 방향만

## 이 결과가 증명하는 것과 아닌 것

- 증명: 이 구성(위 CPU 한도, 재고 100, 20초 측정)의 gate 없는 PostgreSQL 경로 포화
- 포화 시작: 약 1,000 주문/초(n=3, 383.0~525.0)
- 포화 원인 후보: 거절 주문별 durable 쓰기
- 쓰기 제거 효과: 같은 입력 포화 지점 `2,000`/s 부근 이동(`2,000`/s gate 5회 중 4회 1,907.4~1,959.2/s)
- 한계: 같은 호스트 CPU 한도 내 결과
- 미증명: 도착률당 기준선 3회·gate 1~2회로 신뢰구간 미확보
- 환경 차이: Redis가 app과 같은 호스트, 네트워크 지연·CPU 경쟁이 실제 배포와 상이
- `설계상 제외`: 2,000/s 초과 포화점, k6 생성기 한계·앱 한계 구분, Redis 재시작 후 복구
- 미비교: gate 없는 쪽 개선 대안(거절 주문 쓰기 감축 PostgreSQL 내부 최적화)
- 미규명: Hikari 풀 확대 진단 1회의 기준선 하회 원인

## 검증 상태

- gate 포화 / 쓰기 제거 효과: `측정`(도착률당 n=1~3)
- Redis 중지 안전성: `측정`(1,000/s×20초, n=3, 오버셀 0)
- breaker 복구 후 닫힘: `설계상 제외`(관측 범위 밖)
- 2,000/s 초과, 생성기/앱 한계 분리, Redis 재시작: `설계상 제외`(탐색 범위)
- 시간 값 / 신뢰구간: `가정`(단일 호스트, n=1~3)

## 용량 가정

- 프로필: `P2` / `S3`; 실제 조건은 재고 100 / 도착률당 20초, app 3 CPU/2 GiB, 주문 DB 2 CPU/2 GiB, 위치 1 CPU/1 GiB, k6 1 CPU/1 GiB
- 실제 노드: `P2`의 app 4 CPU / stock 1,000 / 60초와 불일치; 재고 100 / 20초 측정이라 `S3`의 stock 1,000 / 5초 polling과 별개
- 실측: gate 끔 1,000/s 383.0–525.0/s, 2,000/s 456.0–1,041.9/s; Redis gate 1,000/s 991.3–992.2, 2,000/s 1,907.4–1,959.2
- 산정: 거절 주문당 5.6–5.9 DB tx → gate 0.01–0.02, 포화 지점 약 1,000→2,000/s 이동; 도착률당 n=1–3
- 신뢰도: 측정(탐색); 누락 가정: 2,000/s 초과 포화점, k6 생성기 / 앱 한계 분리, Redis 재시작 후 복구
- 상세: [capacity-claim-register#exp-060](../02-decisions/capacity-claim-register.md#5-문서별-등록)
