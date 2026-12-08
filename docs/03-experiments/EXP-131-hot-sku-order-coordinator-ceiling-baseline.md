# EXP-131: 핫 SKU 처리 한계 재측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `500/1000/2000 req/s`, VU `max 3,000`, S/P `-`

- 상태: ✓ 완료(기준선만). 버킷 분할, 배치 커밋 프로토타입은 미착수
- 날짜: 2026-11-30
- 관련:
  - [#803](https://github.com/Neo1228/ATLAS/issues/803)
  - [ADR-0054](../02-decisions/adr/ADR-0054-flash-sale-contention-removal.md)
  - [EXP-053](EXP-053-inventory-location-failure-load.md), [EXP-055](EXP-055-stock-lock-strategy-comparison.md)
  - [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md)

**결론: 재고 행 하나의 한계 약 772.7/s, 2,000/s 요구 대비 2.6배 부족. 2,000/s 칸은 요약 미생성으로 결론 제외.**

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 500/1000/2000 req/s |
| VU/thread | max 3,000 |
| duration | 20s |
| dataset | stock 100, SKU 1 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | 2000/s arm aborted; only 500/1000 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제

SKU 하나의 재고 행은 동시에 한 트랜잭션만 갱신 가능. 기존 측정(ADR-0054 643/s, EXP-053 776/s)이 현재 `main` 코드와 이 호스트에서도 재현되는지, 2,000/s 요구가 실제로 몇 배 초과인지 확인

## 측정 조건

- 하네스: `load-tests/run-hot-sku-coordinator.sh` (기존 재사용, 새 스크립트 0건). `RATES="500 1000 2000" DURATION=20s STOCK=100`
- 스택: 하네스 compose 그대로
  - 구성: 앱 1대 3 CPU/2GiB, `atlas-inventory-location` 1대, 위치 DB 1개, 주문 DB 1개, k6 1 CPU/6GiB
- 재고 100개 SKU에 단일 수량 주문을 constant-arrival로 전송(대부분 409)
- 호스트: 측정 잠금 아래 실행, 시작 load1 3.85. 같은 시간 다른 실험 스택 0건
- 수치는 `report.json`(완료율, dropped, 예약 수, 지연)에서 독취. 시간은 참고값이고 결론은 건수로 도출

## 결과

| offered/s | window 안 완료/s | dropped | 예약(201) | 거절(409) | p95 전체 | p95 예약 |
|---:|---:|---:|---:|---:|---:|---:|
| 500 | 500.1 | 0 | 100 | 9,901 | 40.2 ms | 168.5 ms |
| 1000 | 772.7 | 4,548 | 100 | 15,354 | 2,695.9 ms | 459.6 ms |
| 2000 | 측정 중단(요약 없음) | — | — | — | — | — |

- 500/s는 포화 없이 소화(완료 500.1/s, dropped 0, p95 40 ms)
- 1000/s에서 완료는 772.7/s로 정체, 4,548건 dropped, p95 2.7초로 상승. 재고 행 하나가 **약 770/s**에서 한계라는 기존 측정과 일치
- 2000/s 칸은 k6가 2,000 iters/s로 진행 중이었으나 20초 window이 끝나기 전에 실행이 종료돼 요약 미생성. 컨테이너 `OOMKilled`/`ExitCode` artifact 0건이라 server ceiling 근거가 아니며 결론에서 제외

## 판단

- 2,000/s 요구 대비 현재 한계는 **2.6배 부족**(2,000 ÷ 772.7). 앱 인스턴스를 늘려도 같은 행에 대기만 증가
- Redis 선차감은 이미 측정되어 효과 0건(ADR-0066: 1,964 vs 1,974/s)
- 다음 후보는 ①SKU별 버킷 행 ②위치 서비스 단일 writer 배치 커밋. 둘 다 새 인프라 없이 천장 상승이 가능하고, ADR-0066이 `추가 검증`으로 남긴 지점
- 채택 기준(사전 고정): 재고 1,000 / 구매자 5,000 / 2,000/s / 60초
  - 완료 ≥1,900/s, dropped ≤1%, p95 ≤300 ms
  - `reserved+claimed=1,000` 보존, 초과 판매 0
  - 이 기준 미달이면 버킷, 배치를 접고 durable queue 검토

## 한계

- 반복 1회. 2000/s 칸은 실패해 2점(500, 1000)만 확보
- 하네스는 앱 1대, 위치 서비스 1대로, 운영의 3대 구성과 상이. 대기 위치가 다르면 수치가 변동
- SQL별 지연과 `pg_stat_activity` 대기 이벤트는 미수집. 다음 프로토타입에서 함께 측정
- dropped 4,548건은 k6 VU 상한(3,000)과 20초 window의 함수라, 순수 처리 한계 단독 해석 배제

## 검증 상태

- 1000/s 천장: `측정`(772.7/s, dropped 4,548, p95 2.7초)
- 500/s 소화: `측정`(500.1/s, dropped 0)
- 2000/s 칸: `추가 검증`(요약 미생성, OOM/ExitCode artifact 0건, server ceiling 아님)
- 반복 / 표본: `가정`(1회, 2점)
- SQL 지연 / `pg_stat_activity` 대기: `추가 검증`(다음 프로토타입)
- 앱 3대 운영 구성: `설계상 제외`(앱 1대 / 위치 1대 하네스)
