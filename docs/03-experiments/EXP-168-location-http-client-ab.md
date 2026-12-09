# EXP-168: location HTTP client A/B

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스, 순차 A/B
- 날짜: 2026-12-09
- 관련: [#1194](https://github.com/Neo1228/ATLAS/issues/1194), [EXP-167](EXP-167-recovery-allocation-and-settled-rerun.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S3/P2 |
| rate | 300/s |
| VU/thread | max 500 |
| duration | 60s |
| dataset | app 1; PG 1; location 1 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | 순차 A/B, n=1 arm |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- `RemoteLocationClient`의 HTTP client를 `SimpleClientHttpRequestFactory`에서 JDK `HttpClient`로 바꾸면 같은 계약에서 지연이 줄어드는가
- p95/p99, 503, app CPU, location CPU에 어떤 trade-off가 있는가
- 정착된 warmup 뒤 같은 300/s 조건에서 재현되는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `WARMUP_SETTLE=1`, `RATES=300`, `DURATION=60s`, `STOCK=1000000`, `SKUS=1`
- simple: `LOCATION_HTTP_CLIENT=simple`, `SimpleClientHttpRequestFactory`, HttpURLConnection
- jdk: `LOCATION_HTTP_CLIENT=jdk`, `JdkClientHttpRequestFactory`, Java `HttpClient` HTTP/1.1
- 두 arm 공통: connect 250ms, read 2s, bulkhead 0, circuit off, recovery batch 100
- 순서: simple 09:17 KST, jdk 09:24 KST; 각 60초
- Grafana `atlas-capacity-local` panel 2, 1600x720, load window ±5초
- measure-lock 단독 실행

## 결과

| 항목 | simple | jdk | 차이 |
|---|---:|---:|---:|
| completed | 18,001 | 18,001 | 0 |
| 202 | 17,868 | 17,948 | +80 |
| 503 | 133 | 53 | -80 |
| p95 ms | 11.71 | 6.63 | -43.4% |
| p99 ms | 33.38 | 18.86 | -43.5% |
| avg ms | 3.81 | 2.55 | -33.0% |
| app CPU avg/max % | 46/88 | 57/90 | +11/+2 |
| location CPU avg/max % | 7/16 | 15/36 | +8/+20 |
| PostgreSQL CPU avg/max % | 29/45 | 28/40 | -1/-5 |
| PENDING at end | 8,468 | 7,548 | -920 |
| Hikari pending max | 0 | 0 | 0 |
| invariant | true | true | 동일 |

- `p95 delta = (11.714 - 6.629) / 11.714 = 43.4%`
- `p99 delta = (33.376 - 18.856) / 33.376 = 43.5%`
- `503 delta = (133 - 53) / 133 = 60.2%`
- JDK arm: 지연·503 감소, app/location CPU 증가
- Hikari pending 0, invariant true: 자원 대기·재고 불변식 실패 0건

## 해석

- 같은 300/s, 정착 warmup, 같은 timeout: JDK p95/p99·503 감소
- location CPU 상승: HTTP/1.1 연결·요청 처리 차이, 시간대 부하 차이 혼재
- app CPU 상승: p95 개선과 동시 관측
- CPU 여유 감소 조건: JDK 불리
- 순차 실행: host 부하 드리프트, arm 순서 혼재
- 인과 확정: 교차 순서 반복 검증
- 기본값: `simple` 유지
- jdk: 설정으로만 선택

## GUI

### simple p95/p99

![simple HTTP latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1194/simple-p95.png)

- 1600x720, 51,202 bytes, sha256 `e225b4baf63b9c0eb2ef5665265f51b6261620f5ab62ee1efac4506bd3b723e2`
- 시간 범위: 2026-12-09 00:17:01–00:18:12 UTC, load window ±5초

### jdk p95/p99

![jdk HTTP latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1194/jdk-p95.png)

- 1600x720, 53,046 bytes, sha256 `1537640979e33dc6bfbba85928ffc5142755098adf79e5fcecb2f499929b4907`
- 시간 범위: 2026-12-09 00:24:33–00:25:44 UTC, load window ±5초

- 두 패널: 요청 경로 `/api/internal/order-inventory/reservations` p95/p99 포함
- `UNKNOWN` series: URI label 없는 보조 series, 판정 미사용
- 합성 그래프, 직접 그린 차트 0건

## 검증

- `RemoteLocationClientTest` parameterized simple/jdk: unknown status 분류 동일
- `RemoteLocationClientTest` bulkhead test: simple 공유 상한 유지
- `:atlas-application:test --tests '*RemoteLocationClientTest'` 통과
- `:atlas-application:checkstyleMain` 통과
- config: `atlas.order-inventory-reservation.location.http-client=simple|jdk`
- 기본값 simple, migration 0건

## 한계

- 순차 A/B, n=1 arm, randomized order 아님
- host load 4~5, 다른 stack 종료 직후 영향
- JDK client HTTP/1.1 고정, HTTP/2·connection pool 세부 튜닝 범위 밖
- allocation profile 동시 미적용: p95·allocation 분리 0건
- 운영 p99, multi-instance, location 장애 시 client별 거동 범위 밖

## 재현

```sh
WARMUP_SETTLE=1 LOCATION_HTTP_CLIENT=simple RATES=300 DURATION=60s STOCK=1000000 \
OUT="${OUT:?set OUT}" bash load-tests/run-hot-sku-coordinator.sh

WARMUP_SETTLE=1 LOCATION_HTTP_CLIENT=jdk RATES=300 DURATION=60s STOCK=1000000 \
OUT="${OUT:?set OUT}" bash load-tests/run-hot-sku-coordinator.sh
```

## 결론

- JDK: p95 43.4%, p99 43.5%, 503 60.2% 감소
- 비용: app CPU +11%p, location CPU +8%p
- 기본값 simple 유지
- 교차 순서 반복·저CPU A/B 전 기본 교체 0건
