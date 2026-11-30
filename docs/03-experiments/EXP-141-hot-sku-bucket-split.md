# EXP-141: 핫 SKU 재고 행을 8개 버킷으로 나누면 2,000/s 요구를 넘는지 측정한다

- 상태: ✓ 완료 — 사전 기준 미달(부정 결과). 버킷 동작은 기본값으로 채택하지 않는다.
- 날짜: 2026-11-30
- 관련: [#803](https://github.com/Neo1228/ATLAS/issues/803), [ADR-0122](../02-decisions/adr/ADR-0122-inventory-stock-buckets.md), [ADR-0054](../02-decisions/adr/ADR-0054-flash-sale-contention-removal.md), [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [EXP-131](EXP-131-hot-sku-order-coordinator-ceiling-baseline.md)

## 문제 한 문장

SKU 하나의 `inventory_location_stock` 행을 조건부 UPDATE로 갱신하는 경로는 이 호스트에서 offered 1,000/s일 때 완료 772.7/s에서 멈췄다([EXP-131](EXP-131-hot-sku-order-coordinator-ceiling-baseline.md)). 2,000/s 요구는 그 한계의 2.6배다. 재고를 8개 버킷 행으로 나누면 행 경합이 8분의 1로 줄어 기준을 넘는지 확인한다.

## 채택 기준 (측정 전에 고정, 결과를 본 뒤 바꾸지 않는다)

조건: 재고 1,000, 구매자 5,000, offered 2,000/s를 60초. 하네스는 `load-tests/run-hot-sku-coordinator.sh`(기존 재사용)이고 `RATES=2000 DURATION=60s STOCK=1000`으로 돌린다. 구매자는 k6가 반복마다 만드는 고유 주문이고, 동시 VU 상한은 3,000이다.

| 지표 | 기준 |
|---|---|
| 완료 | ≥ 1,900/s |
| dropped | ≤ 1% |
| p95 | ≤ 300 ms |
| p99 | ≤ 1 s |
| 재고 보존 | `reserved + claimed = 1,000`, `available = 0`, 초과 판매 0 (k6 teardown INVARIANT) |
| 오류 | Hikari timeout 0, `55P03`·예약 타임아웃 0 |
| 조회 동일성 | 1,000개 무작위 재고 상태에서 `/availability`·`findStock` 응답이 버킷 합계와 ±0으로 같다 |

하나라도 못 넘으면 버킷 동작을 기본값으로 켜지 않는다(옵트인 플래그로 두거나 접는다). 기준을 본 뒤 임계값·부하 조건을 고쳐 판정하지 않는다.

## 방법

- 구현(프로토타입, 측정 뒤 제거): `atlas-inventory-location`의 재고를 `inventory_location_stock_bucket` 8행으로 나누고, 예약은 idempotency key·SKU로 시작 버킷을 정해 부족하면 8회까지 대체하게 했다. 예약 item이 버킷 번호를 가져 claim·release·expiry·restore가 같은 버킷을 되돌렸고, `/availability`·`findStock`은 버킷 합계 뷰를 읽었다. 기준 미달로 이 코드는 브랜치에서 제거했고 `inventory-location`은 단일 행 경로 그대로다(제거한 파일: V26 마이그레이션, 버킷 repository/service/projection 변경, 버킷 테스트 2개).
- 하네스: EXP-131의 2,000/s 팔은 k6 요약 없이 14초쯤에 끝났다. 그때 k6 컨테이너 RSS가 918MiB/1GiB였고(EXP-131 실행 산출물 `docker-stats.log`), 하네스는 k6에 1g 한도를 준 상태에서 3,000 VU까지 만들도록 선언하고 있었다. 이번 실행은 k6 한도를 3g로 올리고 k6 컨테이너의 `OOMKilled`·`ExitCode`를 `k6-container.txt`에 남긴다. 앱·DB 자원 한도와 부하 조건은 바꾸지 않는다.
- 스택: 하네스 compose 그대로. 앱 1대(3 CPU/2g), 위치 서비스 1대(1 CPU/1g), 주문 DB·위치 DB 각 1대, k6 1대(1 CPU/3g).
- 호스트: 측정 잠금 아래 실행. 시작·끝 load1과 같은 시간 다른 실험 스택 유무를 기록한다.
- 수치는 k6 `summary.json`과 `report.json`에서 낸다. 결론은 완료율·dropped·지연·재고 불변식으로 낸다.

## 결과

조건: `RATES=2000 DURATION=60s STOCK=1000`, 하네스 그대로(앱 1대 3 CPU/2g, 위치 1 CPU/1g, 주문 DB 2 CPU, k6 3g). 측정 잠금 아래 실행했고 시작 load1 3.82, 끝 7.33이었으며 같은 시간 다른 `atlasexp` 스택은 없었다. k6 컨테이너는 `OOMKilled=false ExitCode=0`으로 끝나 요약을 만들었다.

| 지표 | 기준 | 측정 | 판정 |
|---|---|---|---|
| 완료 | ≥ 1,900/s | 970.1/s (창 보정 1,006.8/s) | 미달 |
| dropped | ≤ 1% | 59,595건 / 60,405 제출 = 49.7% | 미달 |
| p95 | ≤ 300 ms | 4,115.8 ms | 미달 |
| p99 | ≤ 1 s | 4,508.3 ms | 미달 |
| 재고 보존 | `reserved+claimed=1,000`, `available=0`, 초과 판매 0 | available 0, reserved 1,000, claimed 0, capacityConserved true, notOversold true | 충족 |
| 오류 | Hikari timeout 0, `55P03`·예약 타임아웃 0 | Hikari timeout 0, 앱 ERROR 0줄, 정착 뒤 nonterminal 0 | 충족 |

자원 사용(측정 구간 평균/최대, 컨테이너 한도): 앱 207.6%/264.5%(한도 300%), order-postgres 160.9%/199.7%(한도 200%), location 82.6%/102.4%(한도 100%), k6 48.1%/73.3%. 예약 응답 p95는 1,208 ms, 거절 응답 p95는 4,120 ms다.

- k6 한도를 3g로 올린 이번 실행은 종료 코드 0으로 요약을 만들었다. EXP-131의 2,000/s 팔이 끝나지 않은 원인을 k6 메모리 한도로 단정하려면 1g에서 `OOMKilled=true`를 직접 잡아야 하는데, 그 실행은 컨테이너를 `--rm`으로 지워 확인하지 못했다. 이번에 확인한 것은 "3g에서는 2,000/s 팔이 요약을 만든다"까지다.

## 해석과 단계

- 사전 기준 네 개(완료·dropped·p95·p99)를 모두 못 넘었다. 사전 규칙대로 버킷 동작을 기본값으로 켜지 않고, ADR-0122를 채택하지 않는다.
- 재고 보존·초과 판매·Hikari timeout은 전부 통과했고 2,000/s 팔이 처음으로 요약을 만들었다. 행 경합은 더 이상 유일한 한계가 아니다. 측정 구간에 order-postgres가 2코어 한도(최대 199.7%), 앱이 3코어 중 최대 2.6코어, 위치가 1코어 한도(최대 102.4%)에 붙었다. offered 2,000/s에서 거절 주문 1건당 약 5.9 DB 트랜잭션과 위치 호출을 처리하는 총 CPU가 한계다.
- EXP-131의 772.7/s는 offered 1,000/s·재고 100·20초 조건이라 이번 970.1/s(offered 2,000/s·재고 1,000·60초)와 직접 비교할 수 없다. 버킷이 처리량을 얼마나 올렸는지는 같은 조건의 두 팔(버킷 없음/있음) 비교가 필요하고, 이번 예산·창에서는 하지 못했다.
- 다음 후보는 2,000/s offered에서 거절 주문의 총비용을 줄이는 것이다(예: ADR-0066의 사전 차단). 하네스 자원을 늘려 재측정하면 행 경합이 아닌 자원 한도를 재는 것이 되므로, 목적을 먼저 정해야 한다.

## 한계

- 반복 1회다. 같은 조건의 재측정으로 분산을 확인하지 않는다.
- 같은 조건의 버킷 없음 팔을 이번에 돌리지 않아 버킷 자체의 효과 크기를 분리하지 못했다. EXP-131의 값은 부하 조건이 달라 직접 비교할 수 없다.
- 하네스는 앱 1대·위치 서비스 1대로, 운영의 다중 인스턴스 구성과 대기 위치가 다를 수 있다.
- 버킷 수 8은 이 조건에서 고른 값이 아니라 구현 상수다. 다른 재고·도달률에서 최적인지는 측정하지 않는다.
- 버킷 사이 재고는 재분배하지 않는다. 한 버킷이 비면 대체 탐색이 최대 8행을 읽는다. 한 줄 예약 수량이 버킷 하나의 판매 가능 수량을 넘으면 재고가 남아 있어도 거절될 수 있다(하네스는 1개 단위라 해당 없음).
- k6 1g에서의 `OOMKilled`를 직접 잡지 못해, EXP-131 2,000/s 팔의 실패 원인은 정황 근거(RSS 918MiB/1GiB, 13.9초에서 로그 종료, 요약 없음)까지다.
