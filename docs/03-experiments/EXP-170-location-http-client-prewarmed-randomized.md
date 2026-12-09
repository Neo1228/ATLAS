# EXP-170: prewarmed randomized block

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스, randomized block
- 날짜: 2026-12-09
- 관련: [#1198](https://github.com/Neo1228/ATLAS/issues/1198), [EXP-169](EXP-169-location-http-client-crossover.md)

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
| 한계 | randomized block, client별 n=2 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- Grafana/Prometheus를 prewarm하고 외부 volume으로 재사용하면 arm 순서 효과가 줄어드는가
- randomized block에서 simple/jdk p95, p99, 503이 재현되는가
- host load drift와 client 효과를 분리할 수 있는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `WARMUP_SETTLE=1`, `RATES=300`, `DURATION=60s`, `STOCK=1000000`, `SKUS=1`
- prewarm: `RATES=1 DURATION=1s` 1회, observability stack과 plugin 설치 완료
- Grafana/Prometheus 데이터: external volume `atlas-observability-grafana`, `atlas-observability-prometheus`
- randomized seed `6`, order: `j2 jdk` → `s1 simple` → `j1 jdk` → `s2 simple`
- 각 arm 별도 app/DB/location stack, 같은 external observability volume
- measure-lock 4 arm 전체 단독 보유
- Grafana panel 2, 1600x720, load window ±5초

## 결과

| arm | order | client | 202 | 503 | p95 ms | p99 ms | app CPU avg/max | loc CPU avg/max | host load1 |
|---|---:|---|---:|---:|---:|---:|---:|---:|---:|
| j2 | 1 | jdk | 17,415 | 586 | 26.99 | 65.67 | 76/116 | 15/35 | 5.88 |
| s1 | 2 | simple | 17,031 | 969 | 36.21 | 81.28 | 73/114 | 18/28 | 5.47 |
| j1 | 3 | jdk | 17,554 | 447 | 23.29 | 54.27 | 74/120 | 12/25 | 3.95 |
| s2 | 4 | simple | 17,657 | 344 | 19.34 | 51.79 | 75/151 | 22/53 | 3.99 |

| client | p95 median | p99 median | 503 median | 202 median |
|---|---:|---:|---:|---:|
| simple | 27.76ms | 66.54ms | 656.5 | 17,344 |
| jdk | 25.14ms | 59.97ms | 516.5 | 17,484.5 |

- JDK median p95 25.14ms, simple 27.76ms: 차이 2.62ms
- host load1은 arm 순서대로 5.88 → 5.47 → 3.95 → 3.99로 감소
- p95도 26.99 → 36.21 → 23.29 → 19.34로 같은 방향의 큰 변동
- prewarm 뒤에도 첫 arm 503 586, 둘째 969, 이후 447/344
- JDK가 앞 arm과 뒤 arm에 하나씩 있어 client와 순서 완전 분리 0건
- invariant 네 arm 모두 true, Hikari pending max 0

## 해석

- prewarm: Grafana plugin 반복 설치 제거; host load drift, 첫 arm 변동 제거 0건
- simple/jdk median 차이 2.6ms: arm 내 변동 10ms 이상 미만
- 503 median 차이 140건: 586/969/447/344 범위
- JDK 우위: 같은 host load 구간의 추가 block 검증
- 기본값: simple 유지
- client 교체: host load 고정 randomized block 뒤 판단

## GUI

### j2 jdk

![j2 jdk latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1198/j2-p95.png)

- 1600x720, sha256 `68e424881fb7b05d4b4b385879fb63a6bb445e53e97a9c0485d05152b4f5efb8`
- 2026-12-09 01:08:57–01:10:08 UTC

### s1 simple

![s1 simple latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1198/s1-p95.png)

- 1600x720, sha256 `032c54da7c4e18a984957119cff7406bcff9023a32c56e7161caebf72dc7d4f5`
- 2026-12-09 01:13:00–01:14:11 UTC

### j1 jdk

![j1 jdk latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1198/j1-p95.png)

- 1600x720, sha256 `90a3a9312f8f5bce8ed14c80e0431b697bdfbe72fbcb5e2db8011c88fc155fc9`
- 2026-12-09 01:17:02–01:18:13 UTC

### s2 simple

![s2 simple latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1198/s2-p95.png)

- 1600x720, sha256 `484452d6e80612e1d54ff1958e2c951b81c317307226fdca989ddcd164a3e551`
- 2026-12-09 01:21:02–01:22:14 UTC

- 네 이미지 모두 단일 latency panel, 1600x720, load window만 캡처
- `UNKNOWN` series는 URI label 없는 보조 series, 판정 미사용
- 합성 그래프 0건

## 검증

- prewarm 1회, external volume 재사용 확인
- randomized seed 6 순서 기록
- arm별 `summary.json`, `report.json`, `server-config.txt` 확인
- `location_http_client` 값이 j2/j1 jdk, s1/s2 simple와 일치
- 네 arm invariant true, Hikari pending max 0

## 한계

- client별 n=2, arm별 n=1
- host load1 5.88→3.99 drift, client와 순서 완전 분리 0건
- Grafana plugin 설치는 prewarm으로 줄였지만 app, DB, JVM cold start는 arm마다 잔존
- 503 원인 JFR·CPU profile 분리 0건
- 운영 p99, multi-instance 범위 밖

## 결론

- prewarm randomized block: host load drift가 client 차이보다 우세
- JDK median p95 25.14ms, simple 27.76ms: 방향 JDK 우세, 확정 0건
- 기본값: simple 유지
- 다음: host load 고정 교차 block, 503 JFR 분리
