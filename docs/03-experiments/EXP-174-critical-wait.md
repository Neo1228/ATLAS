# EXP-174: critical bounded wait A/B

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스, wait A/B
- 날짜: 2026-12-09
- 관련: [#1206](https://github.com/Neo1228/ATLAS/issues/1206), [EXP-173](EXP-173-compact-shed-body.md)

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
| 한계 | limit 1, host load 3.04–5.99 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- critical permit이 없을 때 20ms bounded wait가 503을 줄이는가
- wait가 p95와 Tomcat thread 점유를 악화시키는가
- 기본값 wait 0을 유지해야 하는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `WARMUP_SETTLE=1`, `RATES=300`, `DURATION=60s`, `STOCK=1000000`
- critical/high/normal/low/background limit 모두 1, 503 강제
- wait 0: 기존 즉시 503
- wait 20ms: critical만 1ms 간격 재시도
- 순서: `w0` → `w20` → `w20b` → `w0b`
- measure-lock 4 arm 단독 보유
- Grafana load-shedding panel 4, 1600x720, 45초

## 결과

| arm | wait | load1 | 202 | 503 | p95 | p99 | dropped |
|---|---:|---:|---:|---:|---:|---:|---:|
| w0 | 0ms | 3.04 | 16,713 | 1,288 | 4.14ms | 8.52ms | 0 |
| w20 | 20ms | 3.97 | 11,299 | 6,016 | 59.81ms | 601.08ms | 686 |
| w20b | 20ms | 4.41 | 13,563 | 4,438 | 29.72ms | 51.56ms | 0 |
| w0b | 0ms | 5.99 | 4,337 | 12,113 | 275.44ms | 888.79ms | 1,551 |

- wait 20ms: 즉시 503보다 503 **증가**
  - 저부하 pair w0/w20: 1,288 → 6,016
  - 두 번째 pair w0b/w20b: 12,113 → 4,438, host load 5.99 vs 4.41
- wait 20ms p95 59.81ms, w0 4.14ms
- dropped 686 (w20), 1,551 (w0b)
- invariant 네 arm true, Hikari pending 0

## 해석

- critical wait: permit 대기 Tomcat thread 점유, burst 적체
- 대기 중 timeout, client drop: 503 지연 악화
- host load pair 차이: wait 정량 분리 제한; 저부하 pair 503 방향 유지
- wait: **opt-in, 기본값 0**; production 기본 동작 변화 0건
- 결론: wait 503 감소 접근 기각 후보

## GUI

### wait 0

![wait 0 shed](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1206/wait0-shed.png)

- 1600x720, sha256 `72112f278d25363bb7b01d631a93d89cd26d7470e6f0d129f1c91387503c34e3`
- 2026-12-09 03:00:44–03:01:34 UTC

### wait 20ms

![wait 20 shed](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1206/wait20-shed.png)

- 1600x720, sha256 `30c270d1b4b350adb2bd8e99376a5ca198691699b09e29ef071905b789ed2eaa`
- 2026-12-09 03:04:41–03:05:31 UTC

- 두 이미지 모두 data가 남은 45초만 캡처
- 빈 구간·잘림 0건, 합성 그래프 0건

## 검증

- `LoadSheddingFilterTest` bounded wait test
- `:atlas-application:test --tests '*LoadShedding*'` 통과
- `checkstyleMain/Test` 통과
- 기본 `critical-wait=PT0S` 유지
- 4 arm summary/report 확인

## 한계

- 4 arm 순차, host load 3.04–5.99
- limit 1로 503 강제, 실제 burst 분포와 다름
- wait 20ms: Tomcat thread pool 상호작용 분리 0건
- JFR wait stack: 이 문서 분리 0건

## 결론

- critical bounded wait: 503 감소 0건
- 503·p95: wait arm 악화
- 기본값 0 유지, wait 기각 후보
