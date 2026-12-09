# EXP-172: critical burst limit A/B

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스, limit A/B
- 날짜: 2026-12-09
- 관련: [#1202](https://github.com/Neo1228/ATLAS/issues/1202), [EXP-171](EXP-171-host-load-503-profile.md)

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
| 한계 | limit별 n=2, host load 5.59–8.42 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- critical limit을 8에서 12로 올리면 503이 줄어드는가
- limit 12의 normal 8 축소가 p95·DB 부하를 악화시키는가
- host load 변화와 limit 효과를 분리할 수 있는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `WARMUP_SETTLE=1`, `RATES=300`, `DURATION=60s`, `STOCK=1000000`
- 기준 arm: critical 8, high 12, normal 12, low 6, background 2
- limit arm: critical 12, high 12, normal 8, low 6, background 2
- 순서: `a8a 8` → `b12a 12` → `b12b 12` → `a8b 8`
- measure-lock 4 arm 전체 단독 보유
- Grafana load-shedding panel 4, 1600x720, data가 남은 45초

## 결과

| arm | critical | load1 | 202 | 503 | p95 ms | p99 ms | app CPU | Hikari pending |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| a8a | 8 | 7.80 | 17,092 | 909 | 36.43 | 75.47 | 80/126 | 0 |
| b12a | 12 | 5.59 | 17,941 | 59 | 18.00 | 39.33 | 68/129 | 0 |
| b12b | 12 | 8.42 | 13,770 | 4,230 | 140.49 | 250.34 | 87/123 | 0 |
| a8b | 8 | 6.17 | 14,299 | 3,301 | 267.95 | 954.29 | 68/146 | 0 |

- a8a→b12a: limit 8→12, load 7.80→5.59, 503 909→59
- b12a→b12b: 같은 limit 12, load 5.59→8.42, 503 59→4,230
- b12b→a8b: limit 12→8, load 8.42→6.17, 503 4,230→3,301
- host load: limit 효과보다 큰 변동
- a8b는 dropped 401, p99 954ms
- invariant 네 arm true, Hikari pending 0

## 해석

- limit 12: load 5.59에서 503 59; load 8.42에서 4,230
- limit 8: load 7.80에서 909; load 6.17에서 3,301
- critical 12/normal 8: critical 여유, normal 상한 축소
- normal 비용: 이 A/B 미검증
- host load > limit 효과: **기본값 교체 근거 0건**
- 기본값 critical 8, normal 12 유지

## GUI

### limit 8 shed

![limit 8 shed](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1202/a8a-shed.png)

- 1600x720, sha256 `6d24aa031768ca1a5f54db6dd81d07dc7d9fcf15dfcb62e599bdcd8ff41291db`
- 45초, critical admitted/shed

### limit 12 shed

![limit 12 shed](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1202/b12a-shed.png)

- 1600x720, sha256 `4f62c5a1206b164291d1ae67d7f7cdc31a766a4334d6d85a0a7e6eec20a453c5`
- 45초, critical admitted/shed

- 두 이미지 모두 data가 남은 window만 사용
- 빈 구간·잘림 0건, 합성 그래프 0건

## 검증

- 네 arm `summary.json`, `report.json`, `server-config.txt` 확인
- limit env가 `atlas.load-shedding.*`에 전달되는지 compose config 확인
- 503과 critical shed delta 일치
- invariant 네 arm true, Hikari pending 0

## 한계

- limit별 n=2, arm별 n=1
- host load1 5.59–8.42, 고정 실패
- normal 경로 비용 미측정
- critical 12/normal 8 조합은 합계 40만 유지
- 503 burst 순간은 5초 scrape 사이에 발생

## 결론

- limit 12: 저부하 503 감소, 고부하 재악화
- host load·limit 교락: 기본값 교체 0건
- 기본값 critical 8, normal 12 유지
