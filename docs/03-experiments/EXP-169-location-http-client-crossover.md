# EXP-169: HTTP client 교차 A/B

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스, 교차 순서 n=2 arm/client
- 날짜: 2026-12-09
- 관련: [#1196](https://github.com/Neo1228/ATLAS/issues/1196), [EXP-168](EXP-168-location-http-client-ab.md)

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
| 한계 | client별 n=2, 순차 교차 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- simple과 jdk의 순서를 뒤집어도 지연·503 차이가 유지되는가
- 첫 arm의 냉시작·관측 stack 설치가 결과를 오염시키는가
- EXP-168의 JDK 우위가 반복되는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `WARMUP_SETTLE=1`, `RATES=300`, `DURATION=60s`, `STOCK=1000000`, `SKUS=1`
- simple: HttpURLConnection, jdk: Java HttpClient HTTP/1.1
- 순서: `s1 simple` → `j1 jdk` → `j2 jdk` → `s2 simple`
- 두 client 모두 connect 250ms, read 2s, bulkhead 0, circuit off
- arm마다 별도 stack, Prometheus/Grafana 포함
- measure-lock을 4 arm 전체에 단독 보유
- Grafana panel 2, 1600x720, load window ±5초

## 결과

| arm | client | 202 | 503 | p95 ms | p99 ms | app CPU avg/max | loc CPU avg/max | PENDING |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| s1 | simple | 16,684 | 1,317 | 45.65 | 104.91 | 71/134 | 14/22 | 8,184 |
| j1 | jdk | 15,300 | 2,700 | 109.52 | 338.93 | 53/83 | 14/31 | 7,300 |
| j2 | jdk | 17,873 | 127 | 13.09 | 31.27 | 50/79 | 12/26 | 7,975 |
| s2 | simple | 17,433 | 568 | 18.30 | 376.08 | 53/75 | 15/28 | 7,833 |

| client | p95 median | p99 median | 503 median | 202 median |
|---|---:|---:|---:|---:|
| simple | 31.98ms | 240.49ms | 942.5 | 17,058.5 |
| jdk | 61.30ms | 185.10ms | 1,413.5 | 16,586.5 |

- 첫 두 arm s1/j1: 503 1,317/2,700, p95 45.65/109.52ms
- 뒤 두 arm j2/s2: 503 127/568, p95 13.09/18.30ms
- JDK: j1 악화, j2 개선; client 단독 효과 분리 0건
- app CPU: simple 71/134, 53/75; jdk 53/83, 50/79; arm 간 차이 우세
- invariant 네 arm 모두 true, Hikari pending max 0

## 해석

- EXP-168 JDK p95 우위: 교차 순서 재현 0건
- s1→j1 503·p95 악화: client보다 arm 순서, host 부하, 첫 stack 준비 혼재
- j2/s2: jdk 13.09ms, simple 18.30ms; n=1 확정 0건
- 503 방향: p95와 불일치
- j1 503 2,700, p95 109ms; s2 503 568, p99 376ms; tail 분포 차이
- 기본값: simple 유지
- client 교체: 반복, 관측 stack 준비 제거 뒤 판단

## GUI

### s1 simple

![s1 simple latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1196/s1-p95.png)

- 1600x720, sha256 `91cb2d9e88c24761f01955565dce3463b56163306f717513b8323f97f7e0e93d`
- 2026-12-09 00:36:42–00:37:53 UTC

### j1 jdk

![j1 jdk latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1196/j1-p95.png)

- 1600x720, sha256 `0049fe95ebd5672c4d52bc49c41d68316c8fb250b7e0df2ec9eb6ccf5aa68d66`
- 2026-12-09 00:40:26–00:41:38 UTC

### j2 jdk

![j2 jdk latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1196/j2-p95.png)

- 1600x720, sha256 `0f72239577315f3910c37859b387f99fea3db8bf4dd7fb4c22be1daf34f29344`
- 2026-12-09 00:44:21–00:45:32 UTC

### s2 simple

![s2 simple latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1196/s2-p95.png)

- 1600x720, sha256 `95b0f6cb717afac42fa9f26022317f0573038647a0c6b1b9a94f8c3bac804e07`
- 2026-12-09 00:47:59–00:49:10 UTC

- 네 이미지 모두 단일 latency panel, 1600x720, load window만 캡처
- `UNKNOWN` series는 URI label 없는 보조 series이며 판정에서 제외
- 합성 그래프 0건

## 검증

- arm별 `summary.json`, `report.json`, `server-config.txt` 확인
- `server-config.txt`의 `location_http_client`가 s1/s2 simple, j1/j2 jdk와 일치
- 네 arm invariant true, Hikari pending max 0
- EXP-168과 같은 300/s, 60s, warmup settle 조건

## 한계

- client별 n=2, arm별 n=1
- 순차 교차이며 randomized block 아님
- 첫 두 arm 503 원인: JFR·CPU profile 분리 0건
- observability stack 준비·Grafana plugin 설치가 첫 arm에 미치는 영향 분리 0건
- 거절·재시도 상태 전이의 client별 차이, 운영 p99 범위 밖

## 결론

- 교차 순서 JDK p95 우위: 재현 0건
- 첫 두/뒤 두 arm 차이 > client 차이: client 효과 확정 0건
- 기본값: simple 유지
- 다음: 관측 stack 미리 준비
- randomized block 반복
