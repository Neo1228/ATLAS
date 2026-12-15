# EXP-195: 광고 예산 버킷 hot row 경합과 샤딩 분산

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `1,000/s`, VU `20 (preallocated)`, S/P `-`

- 상태: ✓ 완료
- 날짜: 2026-12-15
- 관련:
  - [#1285](https://github.com/Neo1228/ATLAS/issues/1285), [ADR-0172](../02-decisions/adr/ADR-0172-ad-budget-bucket-sharding.md), [ADR-0171](../02-decisions/adr/ADR-0171-ad-openrtb-bidding-and-budget-ledger.md), D-265

**결론: 단일 예산 버킷의 동시 입찰 경합을 1000/s 60초 부하로 재현했다. 같은 코드에서 샤드 1개는 503 1,947건(3.25%, p95 7.32ms), 샤드 8개는 503 151건(0.25%, p95 1.75ms)이었다. 샤드 8개에서도 잔여 0.25% load shedding이 남아 0건 단정은 하지 않는다.**

## 트래픽 가정

- 기능 경로 경합 재현: `POST /api/ad/openrtb2/bid` 1건, `imp` 1건(300×250), 사이트 `shard-load`, CPM 1,000원
- 일정 도착률 1,000/s 60초, `preAllocatedVUs=20`, `maxVUs=100`. 워밍업 20~30초는 결과에서 제외
- fixture: `ad_campaign` 1건(ACTIVE, 일일 예산 10,000,000원)과 `ad_creative` 1건을 SQL로 seed. 입찰 결과 `WON`/노출 이벤트는 보내지 않아 예약만 누적
- 고정 조건: PostgreSQL 18.6 컨테이너 1개, 앱 JVM 1개, Hikari `maximum-pool-size=10`, `connection-timeout=500ms`, normal priority load shedding 상한 12

## 질문

- 같은 캠페인에 입찰 1000/s가 몰리면 단일 `(campaign_id, budget_date)` 예산 row가 병목이 되는가
- 예산을 N개 샤드로 나누면 같은 부하에서 지연 꼬리와 load shedding 503이 줄어드는가
- 샤드 분산 뒤에도 총 예산 한도와 예약 대사 불변식이 유지되는가

## 조건

- 앱 이미지: 기존 기준선 `atlas-application:ev-fc619487c6be`(PR #1284 병합 commit, 단일 버킷)와 샤딩 코드 `atlas-application:ev-9127f838...`(`feat/1285-ad-budget-shards` 9127f838, 지연 버킷 생성 포함)
- 실행: `bash load-tests/evidence/stack.sh up <tag> <commit>`, `psql` seed, `bash load-tests/evidence/stack.sh k6 <tag> ad-bid-load.js -e BASE_URL=http://application:8080 -e AD_SITE_ID=shard-load -e RATE=1000 -e DURATION=60s`
- 샤드 수 대조: 샤딩 코드 스택에 `EV_JAVA_OPTS_EXTRA=-Datlas.ad.budget-shards=1`을 넘긴 1샤드와 기본 8샤드
- 호스트: Colima VM, 다른 작업과 공유. 측정 중 load average 약 5~7, 격리 호스트 아님
- 캡처 시간 범위: 기준선 `1797299237306~1797299282306`, 8샤드 `1797299893987~1797299925987` epoch ms

## 결과

| 구현 | 샤드 | 요청(iterations) | 503(shed) | 실패율 | avg | p95 | max |
|---|---:|---:|---:|---:|---:|---:|---:|
| 기존 단일 버킷(fc619487) | 1 | 59,953 | 867 | 1.44% | 1.69ms | 4.45ms | 187.1ms |
| 샤딩 코드, 샤드 1개(대조) | 1 | 59,842 | 1,947 | 3.25% | 2.11ms | 7.32ms | 127.6ms |
| 샤딩 코드, 샤드 8개(기본) | 8 | 59,944 | 151 | 0.25% | 0.94ms | 1.75ms | 92.0ms |

- 같은 commit 9127f838에서 샤드 수만 바꾼 대조가 핵심 근거: 실패율 3.25% -> 0.25%(약 13배 감소), p95 7.32ms -> 1.75ms(약 4.2배 감소)
- 기준선(fc619487)은 샤딩 전 코드에 매 입찰 버킷 INSERT가 포함된 별도 실행이라 1샤드 대조와 환경, 코드가 다름. 결론 근거는 같은 코드 1샤드 대조와 8샤드 비교
- 8샤드 종료 뒤 DB: `ad_budget_bucket` 8행, 한도 합 10,000,000원, `reserved_micros` 합 79,701,000,000(= 예약 79,701건 × 1,000,000micro), 사용 샤드 8종(0~7). `spent=0`과 대사 일치
- 실패 요청은 k6 `http_req_failed`와 `atlas_http_load_shedding_requests_total{priority="normal",result="shed"}` 증가가 일치했고, 개별 앱 5xx 로그는 관찰 0건

## GUI

### 기준선(단일 버킷): 입찰 지연과 load shedding

![기준선 입찰 처리 시간 p95, p99](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1286/before-latency.png)

- 보는 법: p95(초록), p99(주황) 서버 처리 시간. p99가 10~26ms로 올라가는 구간
- 조건: 1000/s 60초 실행, 기존 단일 버킷 fc619487, 시간 범위 1797299237306~1797299282306
- sha256 `5f2da1a4424f4086e9fa62e66b46b55a591e6f58d3dd13196f421345e55c9ec7`

![기준선 load shedding 거절](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1286/before-shed.png)

- 보는 법: load shedding으로 거절된 초당 건수. 시간이 갈수록 26 ops/s까지 상승
- 조건: 같은 시간 범위, Grafana panel 5
- sha256 `aa2abb19fd830f7e5241eda28296ef0fc760c8fb0cb2381ebb4e7555cdd65a77`

### 샤드 8개: 입찰 지연과 load shedding

![8샤드 입찰 처리 시간 p95, p99](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1286/after-latency.png)

- 보는 법: p95 약 1ms, p99 1~2.3ms로 유지
- 조건: 1000/s 60초 실행, commit 9127f838 기본 8샤드, 시간 범위 1797299893987~1797299925987
- sha256 `c86158efb77950ccecbc5b70a780a8f07ab5ca90d4489beb829a4380a1f7cedd`

![8샤드 load shedding 거절](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1286/after-shed.png)

- 보는 법: shed rate 0.5~3.8 ops/s. 기준선의 0~26 ops/s와 비교
- 조건: 같은 시간 범위, Grafana panel 5
- sha256 `54231d69a42405999730347bfa895a0a4303d1735c1a4e8f3fb4bfe436381b97`

## 해석

- 단일 버킷에서는 같은 row의 조건부 UPDATE 잠금으로 입찰 꼬리가 길어지고, 동시 in-flight가 normal priority 상한 12를 넘어 load shedding 503이 발생하는 연쇄를 관찰
- 샤드 수를 8로 늘리면 입찰이 서로 다른 row에서 예약, 갱신되어 같은 부하에서 shed와 지연이 크게 감소
- 예산 총합과 샤드 소유 예약은 샤드 분산 뒤에도 유지. 예약, 과금, 해제가 같은 샤드를 가리키는 불변식은 통합 테스트 `AdServingIntegrationTest.concurrentBidsNeverExceedDailyBudget`에서 8샤드 행, 총 예약, 대사 일치로 검증

## 한계

- 기준선(fc619487)과 1샤드 대조(9127f838)는 코드, 실행 시점이 달라 절대값 비교에 한계. 샤드 효과 판단은 같은 commit 1샤드 vs 8샤드
- 잔여 0.25%(151건) shed의 원인은 후보 조회, 소재 조회, 예약 INSERT 등 공유 자원 꼬리로 추정, 분리 측정 0건
- 단일 앱, 로컬 PostgreSQL, 호스트 공유 환경. 용량 SLO나 다중 인스턴스 선형 확장 근거 아님
- 샤드 편중 예약 시 특정 샤드가 먼저 소진 가능(정합성 유지). 샤드 간 예산 재분배는 후속
