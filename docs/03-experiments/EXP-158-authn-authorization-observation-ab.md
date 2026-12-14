# EXP-158: authn/authz observation A/B

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000/s`, VU `max 3,000`, S/P `S3/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: ✓ 완료, clean 2쌍; 관측 효과 미확인; 기본값 유지
- 날짜: 2026-12-07
- 관련:
  - [#1086](https://github.com/Neo1228/ATLAS/issues/1086), [#1090](https://github.com/Neo1228/ATLAS/issues/1090), [#1094](https://github.com/Neo1228/ATLAS/issues/1094)
  - [EXP-157](EXP-157-hot-sku-multi-sku-jfr.md), [EXP-148](EXP-148-hot-sku-cpu-profile.md), [EXP-156](EXP-156-hot-sku-multi-sku-gate.md)
  - [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md)

**결론: 토글은 동작하지만 처리량·지연 개선은 재현되지 않는다. clean 2쌍에서 ON 1,943.8/1,947.2/s, OFF 1,941.3/1,945.5/s로 차이는 0.2% 이하다. 첫 쌍의 p95 차이(361.2 vs 27.6ms)는 둘째 쌍(9.3 vs 11.4ms)에서 재현되지 않았다. 기본값은 authn/authz 관측 유지다.**

## 문제

EXP-157에서 Micrometer/Observation이 요청 스택의 23.1%에 나타났다. `SecurityObservationConfiguration`은 필터 체인 요청 관측을 끄지만 인증·인가 관측은 유지한다. authn/authz 관측을 끄면 2,000/s 처리량과 CPU가 개선되는지 A/B로 확인한다.

## 변경

- `atlas.observability.security.authn-authorization-observations-enabled` 추가, 기본 `true`
- `true`: `SecurityObservationSettings.withDefaults()` (요청 관측 off, authn/authz on)
- `false`: `shouldObserveAuthentications(false)`, `shouldObserveAuthorizations(false)` 추가
- 하네스 `SECURITY_OBSERVATIONS` 환경 변수를 `compose-hot-sku-coordinator.yaml`의 app에 전달
- 시작 로그에 실제 설정값 기록
- 단위 테스트 2건: 기본 true, false일 때 authn/authz off

## 측정 조건

- `SECURITY_OBSERVATIONS=true|false JFR=1 SKUS=10 STOCK=100 RATES=2000 DURATION=60s GATE=precheck GENERATORS=2`
- `POLL=0`, `MAX_VUS=3000`, `PRE_VUS=`, `K6_MEM_LIMIT=3g`, `ASYNC_SUBMIT=false`
- 앱 1대 3 CPU/2g, 위치 1대 1 CPU, 주문 DB 2 CPU, 위치 DB 1 CPU, k6 2대
- 측정 잠금 `measure-lock.sh` 단독 실행
- JFR 100초, `jdk.ExecutionSample`

## clean 재시도 (JFR=0)

- 2026-12-07 19:58~20:01, 교차 순서 ON → OFF → OFF → ON
- 앞 두 팔만 clean window. 뒤 두 조건은 `aiops-*` Docker 재시작과 load1 11~33으로 제외
- `SECURITY_OBSERVATIONS=true|false`, `SKUS=10`, 총 재고 1,000, 2,000/s, 60초, 2 generator, async submit false

| 조건 | enabled | 시작→끝 load1 | 완료/s | dropped | p95 ms | p99 ms | 앱 CPU 평균/최대 | 위치 CPU 평균/최대 | k6 CPU 평균/최대 |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| ON | true | 4.20→4.19 | 1,943.8 | 2.8% | 361.2 | 1,762.5 | 82.9/179.6 | 5.1/11.6 | 25.8/33.3 |
| OFF | false | 3.79→5.39 | 1,941.3 | 2.9% | 27.6 | 1,852.4 | 84.1/125.5 | 6.0/17.9 | 35.6/62.7 |

- 완료 차이 0.1%, dropped 차이 0.1pp. 처리량 개선 0
- p95 333.6ms 감소, p99 89.9ms 증가, 앱 CPU 평균 1.2pp 증가·최대 54.1pp 감소
- 재고 불변식: 두 조건 모두 `available=0`, `reserved=1,000`, `claimed=0`, Hikari timeout 0
- 뒤 두 조건은 제외: OFF 1,914.0/s, 앱 CPU 최대 415.4%; ON 887.1/s, 앱 CPU 최대 447.7%

## clean 재시도 2 (JFR=0)

- 2026-12-07 21:01~21:03, 교차 순서 OFF → ON
- `aiops-*` Docker 종료, local LLM 중지, 시작 load1 1.88~3.59
- 동일 조건: SKU 10개, 총 재고 1,000, 2,000/s, 60초, 2 generator, async submit false

| 조건 | enabled | 시작→끝 load1 | 완료/s | dropped | p95 ms | p99 ms | 앱 CPU 평균/최대 | 위치 CPU 평균/최대 | k6 CPU 평균/최대 |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| OFF | false | 1.88→4.73 | 1,945.5 | 2.7% | 11.4 | 1,688.6 | 85.6/152.7 | 6.7/23.6 | 34.2/50.3 |
| ON | true | 3.59→6.07 | 1,947.2 | 2.6% | 9.3 | 1,659.8 | 87.0/171.5 | 6.0/17.3 | 31.6/43.4 |

- 완료 차이 0.09%, dropped 차이 0.1pp, p95 차이 2.1ms, p99 차이 28.8ms
- 첫 쌍의 p95 ON 361.2ms는 재현 실패. 두 clean 쌍 모두 p95 9~28ms
- 재고 불변식 통과, Hikari timeout 0

## 탐색 결과 (오염)

| 조건 | enabled | 시작→끝 load1 | 완료/s | dropped | p95 ms | p99 ms | 앱 CPU 평균/최대 | 위치 CPU 평균/최대 | k6 CPU 평균/최대 | Hikari timeout | nonterminal |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| OFF | false | 10.13→17.82 | 903.9 | 52.3% | 9,368.4 | 10,094.9 | 274.3/361.4 | 67.2/115.3 | 115.6/141.0 | 6 | 0 |
| ON | true | 10.56→13.82 | 1,602.3 | 19.9% | 3,694.1 | 6,034.4 | 271.3/335.0 | 25.1/43.0 | 82.4/111.0 | 0 | 0 |

- 두 조건 모두 재고 불변식 통과: `available=0`, `reserved=1,000`, `claimed=0`
- OFF 팔: k6·위치 CPU 1 CPU 한도, 앱 CPU 최대 361.4%; 낮은 완료의 observation 효과 해석 제외
- ON 앱 CPU 최대 335.0%: 3코어 한도
- 호스트: `atlasexp` 라벨 없는 `aiops-*` Docker와 local `llama-server` 동시 실행; `other-stacks.txt`는 `atlasexp` 라벨만 집계, 이 부하 기록 0

## JFR 분포

| 항목 | ON | OFF | 차이 |
|---|---:|---:|---:|
| 요청 스레드 samples | 3,444 | 2,970 | — |
| Spring Security 존재 | 78.75% | 77.81% | -0.94pp |
| Micrometer 존재 | 10.05% | 6.46% | -3.59pp |
| JSON 존재 | 11.27% | 10.84% | -0.43pp |
| Hibernate/JDBC 존재 | 4.30% | 4.11% | -0.19pp |
| `HttpLocationClient` 존재 | 4.70% | 7.44% | +2.74pp |

- OFF Micrometer 스택 3.59pp 감소: 토글의 실제 요청 경로 적용 근거
- 보안 필터 존재 거의 동일; authn/authz observability만 off, 보안 필터 유지
- 위치 client 비중 OFF 우세: OFF 느린 실행의 동시 요청 누적 결과, observation 효과와 분리 불가

## 판정

- 토글 정상 동작: 시작 로그 `enabled=false`와 Micrometer 감소 일치
- authn/authz 관측 제거: 스택 3.59pp 감소, 처리량, CPU, p99 개선 입증 실패
- clean 2쌍: 완료 차이 0.2% 이하, p99 차이 0.03~0.09초, p95는 첫 쌍과 둘째 쌍이 불일치
- p95 개선은 재현 실패. 첫 쌍 값은 단일 window 변동으로 판정
- 기본값 `true` 유지: 인증·인가 관측의 운영 진단 가치, 제거 이득 근거 0

## GUI 캡처 (오염 window)

- 아래 이미지: 토글·프로파일 분포 증거, clean 성능 창 캡처 아님

- Docker `grafana/pyroscope:1.17.0`, Docker `mcr.microsoft.com/playwright:v1.50.0-noble`
- JFR `jdk.ExecutionSample`을 5초 구간 folded로 변환해 `/ingest?format=folded`로 적재
- Pyroscope Top Table, 1920×1080, deviceScaleFactor 2
- ON: 2026-12-07 17:20:05~17:21:10 KST, `from=1796631605&until=1796631670`
- OFF: 2026-12-07 17:16:25~17:17:40 KST, `from=1796631385&until=1796631460`
- 상단 시계열 빈 구간 회피: 프로파일 내용 영역만 캡처
- HTML 표, 직접 그린 차트, 합성 이미지 0건

![EXP-158 authn/authz observations ON](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1087/exp158-auth-on-table.png)

![EXP-158 authn/authz observations OFF](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1087/exp158-auth-off-table.png)

- `exp158-auth-on-table.png`: 3840×1576, sha256 `22e08d4c1bffe992e7fd5219bbec42f2bc4b8e3260119d76f7e86c0dad9b08f5`
- `exp158-auth-off-table.png`: 3840×1576, sha256 `d2f5a537075c52cf3a6cca9f847fd8ac41b7a16b9a8df24c7b68e6fc9ab5aad8`
- ON JFR: sha256 `9e6a6ea07e6195fe5289bd512ffb5c4dee995d1b7275fbaf68c93ac9a3df56e9`
- OFF JFR: sha256 `ca0b6727acd80cc025d14241f9e83e816b7bd1585dafa64af9818ea37fce6cbd`
- 캡처 시각: 2026-12-07 17:23 KST. 원자료와 PNG는 저장소 밖 측정 디렉터리에 보관

## 한계

- 조건당 n=1, paired 아님; OFF/ON 순서 차이, 시간에 따른 호스트 상태 변화 혼입
- 시작/끝 load1 10~18; `atlasexp` 라벨 없는 `aiops-*` Docker와 local LLM 동시 실행
- JFR overhead 양팔 존재, OFF 포화로 상대 비교 곤란
- JFR wall-clock 표본·스택 존재 비중: CPU 시간 비율과 완전 일치 아님
- `aiops-*` 프로젝트: 다른 도구 소유, 중지 제외

## 후속

1. 호스트 idle 조건에서 2회 이상 교차 순서 A/B
2. JFR 없는 순수 성능 조건 2회 이상
3. authn/authz 관측 제거가 실제 요청 지연에 미치는 영향 분리
4. 기본값 유지 판정은 clean window 전까지 유지

## 검증 상태

- 토글 true/false 단위 테스트: `측정`
- OFF 앱 로그 `enabled=false`: `측정`
- Micrometer 스택 10.05→6.46%: `측정`
- 처리량, CPU, p99 개선: `추가 검증`(호스트 오염)
- 기본값 true 유지: `설계상 유지`
