# EXP-171: host load·503 JFR

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스, host load 고정 실패
- 날짜: 2026-12-09
- 관련: [#1200](https://github.com/Neo1228/ATLAS/issues/1200), [EXP-170](EXP-170-location-http-client-prewarmed-randomized.md)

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
| 한계 | host load 3.72–8.31, client별 n=1 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- host load를 같은 구간으로 묶은 교차 block이 가능한가
- 503이 load shedding인지 HTTP·DB timeout인지
- 503 reject path가 CPU 병목인지

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `WARMUP_SETTLE=1`, `RATES=300`, `DURATION=60s`, `STOCK=1000000`, `SKUS=1`
- `JFR=1`, `OBSERVABILITY=1`, external observability volume
- order: `s1 simple` → `j1 jdk` → `j2 jdk` → `s2 simple`
- measure-lock 4 arm 전체 단독 보유
- Grafana panel 2, 1600x720, load window에서 scrape가 남은 55초만 캡처

## 결과

| arm | client | load1 | 202 | 503 | shed delta | p95 ms | p99 ms | app CPU |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| s1 | simple | 3.72 | 16,867 | 1,133 | 1,133 | 40.46 | 99.70 | 71/113 |
| j1 | jdk | 4.75 | 17,534 | 467 | 467 | 26.30 | 54.63 | 73/122 |
| j2 | jdk | 8.31 | 13,470 | 4,496 | 4,496 | 139.04 | 681.46 | 80/117 |
| s2 | simple | 6.05 | 11,854 | 5,706 | 5,706 | 423.30 | 765.82 | 84/130 |

- 모든 arm에서 `503 = critical shed delta`
  - s1 1,133 = 1,133
  - j1 467 = 467
  - j2 4,496 = 4,496
  - s2 5,706 = 5,706
- `admitted` delta는 `202`와 일치: s1 16,867, j1 17,534, j2 13,470, s2 11,854
- critical limit 8, Hikari pending max 0
- host load1 3.72→4.75→8.31→6.05: 고정 실패
- 503: host load와 동시 증가; client 효과 분리 0건

## 503 JFR

s1 JFR:

- `jdk.ExecutionSample`: 1,917
- `LoadSheddingFilter` stack 포함: 885
- `LoadSheddingFilter.reject` stack: 20 (1.04%)
- reject 상위 stack:
  - `ObjectMapper.writeValue` → `GeneratorBase.close` 13
  - `ObjectMapper.writeValue` → `serializeValue` 5
  - response output stream 1
- reject path CPU는 JSON problem body 직렬화와 응답 stream write에 한정
- `atlas_http_load_shedding_requests_total`의 critical shed delta가 503과 정확히 일치
- `atlas_http_load_shedding_in_flight` 5초 scrape 최대 6, limit 8: burst가 scrape 사이에 발생
- Hikari pending 0, PostgreSQL CPU 정상, reject stack에 JDBC·location HTTP 호출 0

## 해석

- 503: HTTP client 실패 미해당; **LoadSheddingFilter critical 동시성 상한 초과**
- reject path: CPU hotspot 미해당
- reject sample 20/1,917; 대부분 JSON 직렬화
- host load 상승과 503 증가 동시 관측: j2/s2 load1 8.31/6.05, 503 4,496/5,706
- host load 고정 block: 실패
- client 결론: 이 실행 0건
- 503 감소 우선순위: client 교체보다 **load1 감소, critical burst 제한**

## GUI

### s1 latency

![s1 latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1200/s1-latency.png)

- 1600x720, sha256 `12b6e24089b31ddffe8c2b6fd7fee3e91fb794ddbe3327c78421d96f43912b7a`
- 2026-12-09 01:33:20–01:34:15 UTC

### s1 shed rate

![s1 shed rate](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1200/s1-shed.png)

- 1600x720, sha256 `5059affdbea7b3e8b3f1e069ecb8f60188d9050ad2c03b75ce3be3b6227017da`
- 2026-12-09 01:33:20–01:34:15 UTC

- 두 이미지 모두 load window 중 Prometheus scrape가 남은 구간만 사용
- critical admitted와 critical shed series를 실제 panel에서 캡처
- 빈 구간·잘림 0건, 합성 그래프 0건

## 원자료

| 파일 | sha256 |
|---|---|
| `app.jfr` | `0be8d496db44192cdd6269238754037ca433d23e3a2d0ae37bd1c92cb2f4c24b` |
| `jfr-summary.txt` | `a08700419ebc7d5a43f1601dde5b0d8f8c3db8ad5f6d199d8234a8969cc2908e` |

## 검증

- 네 arm `summary.json`, `report.json`, `server-config.txt` 확인
- `server-config.txt`의 client 값 s1/s2 simple, j1/j2 jdk 일치
- 503 = critical shed delta, 202 = admitted delta 일치
- JFR `jdk.ExecutionSample`에서 reject stack 20건 확인
- Hikari pending max 0, invariant true

## 한계

- host load1 3.72–8.31, 고정 실패
- client별 n=1, arm 순서·host load 완전 분리 0건
- JFR은 CPU sample이며 async-profiler allocation profile 아님
- in-flight gauge 5초 scrape: burst peak 누락
- reject path 20 sample: 비율 추정 불충분

## 결론

- 503: `LoadSheddingFilter` critical limit 초과
- 503과 shed counter delta: 네 arm 모두 일치
- reject path: CPU hotspot 미해당; JSON 직렬화 대부분
- host load 고정 block: 실패. client 교체 결론 0건, 기본값 simple 유지
