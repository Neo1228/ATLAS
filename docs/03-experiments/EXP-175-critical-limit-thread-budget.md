# EXP-175: critical limit thread budget

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스, host load 교락
- 날짜: 2026-12-09
- 관련: [#1208](https://github.com/Neo1228/ATLAS/issues/1208), [EXP-172](EXP-172-critical-burst-limit.md)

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
| 한계 | host load 5.91–11.82, limit별 n=2 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- Tomcat max threads 48에서 normal limit 12를 유지한 채 critical 8/12를 비교할 수 있는가
- critical limit 12가 503을 줄이는가
- host load 교락을 분리할 수 있는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `WARMUP_SETTLE=1`, `RATES=300`, `DURATION=60s`, `STOCK=1000000`
- `ATLAS_TOMCAT_MAX_THREADS=48`
- c8: critical 8, high 12, normal 12, low 6, background 2 (total 40)
- c12: critical 12, high 12, normal 12, low 6, background 2 (total 44)
- 순서: c8 → c12 → c12b → c8b
- measure-lock 4 arm 단독 보유
- Grafana load-shedding panel 4, 1600x720, 45초

## 결과

| arm | critical | load1 | 202 | 503 | p95 | p99 | dropped |
|---|---:|---:|---:|---:|---:|---:|---:|
| c8 | 8 | 11.82 | 10,949 | 6,936 | 304.42 | 570.25 | 116 |
| c12 | 12 | 7.87 | 15,016 | 2,985 | 102.96 | 179.66 | 0 |
| c12b | 12 | 6.95 | 13,810 | 4,055 | 258.07 | 663.44 | 136 |
| c8b | 8 | 5.91 | 17,390 | 611 | 30.42 | 71.42 | 0 |

- c8→c12: 503 6,936→2,985, load 11.82→7.87
- c12b load 6.95 503 4,055
- c8b load 5.91 503 611
- host load: limit 효과 압도
- invariant 네 arm true, Hikari pending 0/3

## 해석

- total 44: Tomcat max 48 충족; critical 12 이득 host load 따라 재현 0건
- c12b: c12보다 load 낮아도 503 높은 값; limit 단독 효과 0건
- c8b: 최저 load에서 503 611, p95 30ms
- host load 5.91–11.82: limit 효과 우세; **기본값 교체 근거 0건**
- 기본값 critical 8, normal 12 유지

## GUI

### c8b limit 8

![c8b limit 8](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1208/c8b-shed.png)

- 1600x720, sha256 `f356280313f3efa0a78b1a22a227cde1cad9cc9783c15d341b0896ca8350feb4`
- 2026-12-09 03:40:01–03:40:51 UTC

### c12 limit 12

![c12 limit 12](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1208/c12-shed.png)

- 1600x720, sha256 `fe0e1a8dcda1adcc8a3361bb78459092cd32ab1d9b0df3071246ae4b9abb2673`
- 2026-12-09 03:30:34–03:31:24 UTC

- 두 이미지 모두 data가 남은 45초만 사용
- 빈 구간·잘림 0건, 합성 그래프 0건

## 검증

- 네 arm summary/report 확인
- Tomcat max 48에서 total 44 기동 확인
- limit env가 load shedding config에 반영
- invariant 네 arm true

## 한계

- host load 5.91–11.82, 고정 실패
- limit별 n=2, arm별 n=1
- Tomcat max 48 변경은 production 기본 아님
- burst 순간은 5초 scrape 사이에 발생

## 결론

- critical limit 12: 저부하 503 감소; host load 변동 우세
- 기본값 critical 8 유지, thread budget 실험은 보류
