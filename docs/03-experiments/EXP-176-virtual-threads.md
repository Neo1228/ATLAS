# EXP-176: virtual threads A/B

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스, host load 교락
- 날짜: 2026-12-09
- 관련: [#1210](https://github.com/Neo1228/ATLAS/issues/1210), [EXP-175](EXP-175-critical-limit-thread-budget.md)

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
| 한계 | host load 4.09–5.99, arm별 n=1 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- `ATLAS_VIRTUAL_THREADS=true`가 300/s에서 p95/503을 줄이는가
- virtual thread와 Tomcat/load shedding 상한의 상호작용은 무엇인가
- 기본값 false를 유지해야 하는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `WARMUP_SETTLE=1`, `RATES=300`, `DURATION=60s`, `STOCK=1000000`
- virtual off: `ATLAS_VIRTUAL_THREADS=false`
- virtual on: `ATLAS_VIRTUAL_THREADS=true`
- 순서: voff → von → vonb → voffb
- measure-lock 4 arm 단독 보유
- Grafana capacity panel 2, 1600x720, 45초

## 결과

| arm | virtual | load1 | 202 | 503 | p95 | p99 | dropped |
|---|---:|---:|---:|---:|---:|---:|---:|
| voff | false | 4.09 | 16,921 | 1,080 | 47.30 | 270.76 | 0 |
| von | true | 4.49 | 14,841 | 2,474 | 138.51 | 872.97 | 632 |
| vonb | true | 5.62 | 17,717 | 284 | 15.00 | 39.63 | 0 |
| voffb | false | 5.99 | 17,502 | 499 | 19.50 | 83.57 | 0 |

- voff→von: load 4.09→4.49, p95 47.30→138.51
- vonb→voffb: load 5.62→5.99, p95 15.00→19.50
- virtual on 결과: 138ms/15ms 방향 불일치
- host load 4.09–5.99, arm별 n=1
- invariant 네 arm true, Hikari pending 0

## 해석

- virtual threads p95 이득: 재현 0건
- von arm: p99 873ms, dropped 632; blocking JDBC/Hikari와 virtual thread scheduling 혼재, 분리 0건
- vonb 15ms, voffb 19.5ms: load 5.62/5.99, 차이 미미
- 기본값 `ATLAS_VIRTUAL_THREADS=false` 유지
- virtual thread 도입: connection pool/transaction 경계 별도 실험 대상

## GUI

### virtual off

![virtual off](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1210/voff.png)

- 1600x720, sha256 `9a1cdbb14986b2face7dcfdc5014c8a6242823838eaae770183154a79bc516a0`
- 2026-12-09 03:46:55–03:47:40 UTC

### virtual on

![virtual on](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1210/von.png)

- 1600x720, sha256 `57abd9bf38ae3fab78e44173966b2ecde882ea84fb3b026ab8b0fabcf55e5899`
- 2026-12-09 03:51:05–03:51:50 UTC

- 두 이미지 모두 data가 남은 45초만 사용
- 빈 구간·잘림 0건, 합성 그래프 0건

## 검증

- 네 arm summary/report 확인
- virtual env가 `spring.threads.virtual.enabled`에 전달
- invariant 네 arm true
- Hikari pending max 0

## 한계

- host load 4.09–5.99, 고정 실패
- arm별 n=1, 순차
- virtual thread와 Hikari pool/blocking JDBC 상호작용 분리 0건
- 503 burst는 5초 scrape 사이 발생

## 결론

- virtual threads on/off는 이 A/B에서 일관된 p95/503 이득 0건
- 기본값 false 유지
- 다음은 virtual threads + Hikari pool 20 조합과 JFR 분리
