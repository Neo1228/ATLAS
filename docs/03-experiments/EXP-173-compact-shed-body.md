# EXP-173: compact LOAD_SHED body A/B

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스, compact body A/B
- 날짜: 2026-12-09
- 관련: [#1204](https://github.com/Neo1228/ATLAS/issues/1204), [EXP-171](EXP-171-host-load-503-profile.md)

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
| 한계 | limit 1로 503 강제, host load 2.16–7.48 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- 503 reject body를 ObjectMapper ProblemDetail 대신 직접 JSON으로 쓰면 p95/CPU가 줄어드는가
- 503이 대부분인 조건에서 body 경로 차이가 관측되는가
- compact body가 `LOAD_SHED`, priority, instance를 유지하는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `WARMUP_SETTLE=1`, `RATES=300`, `DURATION=60s`, `STOCK=1000000`
- critical/high/normal/low/background limit 모두 1, 503 강제
- compact off: 기존 ProblemDetail + ObjectMapper
- compact on: 직접 JSON 문자열, 동일 status/Retry-After/code/priority/instance
- 순서: `off` → `on` → `on2` → `off2`
- JFR=1, measure-lock 4 arm 단독 보유
- Grafana load-shedding panel 4, 1600x720, 45초

## 결과

| arm | compact | load1 | 202 | 503 | p95 ms | p99 ms | app CPU |
|---|---:|---:|---:|---:|---:|---:|---:|
| off | false | 7.48 | 10,289 | 7,712 | 13.03 | 35.43 | 49/70 |
| on | true | 3.86 | 16,217 | 1,784 | 4.87 | 10.28 | 47/101 |
| on2 | true | 2.16 | 16,459 | 1,541 | 4.53 | 9.33 | 34/72 |
| off2 | false | 2.79 | 16,523 | 1,478 | 4.49 | 9.18 | 38/50 |

- **저부하 pair on2/off2**: p95 4.53 vs 4.49ms, 503 1,541 vs 1,478
- **고부하 pair off/on**: load 7.48/3.86, p95 13.03/4.87ms
- compact body: 저부하 p95·503 차이 0건
- 고부하 차이: host load, arm 순서 혼재
- `LOAD_SHED` body contract: type, title, status, detail, instance, code, priority 유지
- invariant 네 arm true, Hikari pending 0

## 해석

- reject path: 503 body 전체 **1% CPU**; compact p95 이득 관측 0건
- 저부하 pair 차이 `0.04ms`, 503 `63건`: run 변동 범위
- 고부하 pair: host load 7.48/3.86, compact 효과 분리 0건
- compact response: **opt-in false 기본값 유지**
- 코드 경로: unit test 검증

## GUI

### compact off

![compact off shed](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1204/off-shed.png)

- 1600x720, sha256 `1b3cffbc9d42fa6b25ba64a2630f4f0752e1c35b18c43d82acf4c8185d10c27f`
- 2026-12-09 02:49:50–02:50:40 UTC

### compact on

![compact on shed](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1204/on-shed.png)

- 1600x720, sha256 `d6329e161d0d985587f723ad38c65e8e85be737419a8eddfb1b419754852bd8c`
- 2026-12-09 02:45:53–02:46:43 UTC

- 두 이미지 모두 data가 남은 45초만 캡처
- 빈 구간·잘림 0건, 합성 그래프 0건

## 검증

- `LoadSheddingFilterTest` compact body contract test
- `:atlas-application:test --tests '*LoadShedding*'` 통과
- `checkstyleMain/Test` 통과
- 기본 `compact-response=false` 유지
- 4 arm summary/report 확인

## 한계

- 4 arm 순차, host load 2.16–7.48
- compact body는 opt-in이며 기본 동작 변화 0건
- p95 microsecond 차이는 측정 변동에 묻힘
- reject CPU JFR 비교: 이 문서 분리 0건

## 결론

- compact LOAD_SHED body는 저부하에서 p95·503 개선 0건
- 고부하 차이는 host load 교락으로 귀속 0건
- 기본 false 유지. 503 감소는 body 최적화보다 critical burst/queue 정책 우선
