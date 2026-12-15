# EXP-194: 광고 입찰 OpenRTB 서빙 경로 로컬 기준선

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `100~200/s`, VU `20 (preallocated)`, S/P `-`

- 상태: ✓ 완료
- 날짜: 2026-12-15
- 관련:
  - [Issue #1283](https://github.com/Neo1228/ATLAS/issues/1283), [ADR-0171](../02-decisions/adr/ADR-0171-ad-openrtb-bidding-and-budget-ledger.md), D-264
  - [EXP-180](EXP-180-hot-sku-4a-hypotheses.md)(노출 metric 판정 형식 참고)

**결론: 100/s 60초 실행 6,001건 오류 0과 200/s 45초 실행 9,001건 오류 0에서 입찰 응답 p95가 3.64~3.67ms였다. 단일 앱, 로컬 PostgreSQL, 고정 CPM 1건 입찰자의 smoke 기준선이며 용량 SLO 결정 근거는 아니다.**

## 트래픽 가정

- 기능 경로 부하 smoke: 일정 도착률(constant-arrival-rate) 100/s 60초, 200/s 45초. `preAllocatedVUs=20`, `maxVUs=100`
- 시나리오: `POST /api/ad/openrtb2/bid` 1건, `imp` 1건(300×250), 사이트 `adtech-load`, CPM 1,000원
- fixture: `ad_campaign` 1건(ACTIVE, 일일 예산 1,000,000원)과 `ad_creative` 1건을 DB에 seed. 입찰 결과 `WON`/노출 이벤트는 보내지 않아 예약만 누적
- 이 실험은 과금, 전환 경로가 아니라 입찰 처리 경로만 측정

## 질문

- 새 광고 입찰 경로가 로컬 스택에서 오류 없이 요청을 처리하는가
- Prometheus 지표와 Grafana 패널이 입찰 지연, 결과를 실제로 보여 주는가

## 조건

- 앱: `atlas-application:ev-4c478b1d6908`(bootJar, JDK 25), 컨테이너 1개
- 인프라: PostgreSQL 18.6, Prometheus v3.5.0, Grafana 12.1.1 + grafana-image-renderer, Docker Compose evidence stack(`stack.sh up adtech 4c478b1d`)
- k6: `load-tests/ad-bid-load.js`, `BASE_URL=http://application:8080`, `AD_SITE_ID=adtech-load`
- 호스트: Colima VM, 다른 작업과 공유. 측정 중 load average 약 5~7, 격리 호스트 아님
- 캡처 시간 범위: 1797296745467~1797296760467 UTC epoch ms(100/s 실행의 정상 구간 15초)

## 결과

| 도착률 | 시간 | iterations | 실패 | p95 | max | 비고 |
|---|---:|---:|---:|---:|---:|---|
| 100/s | 60s | 6,001 | 0 | 3.67ms | 127.13ms | avg 3.63ms |
| 200/s | 45s | 9,001 | 0 | 3.64ms | 48.34ms | avg 2.19ms |

- 앱 Timer 지표 정상 구간: p95 약 2.4ms, p99 약 3.1ms(서버 처리만, k6 HTTP 시간과 다름)
- 같은 시간 예산 예약 행은 요청 수만큼 `RESERVED`로 늘고 `spent`는 0, `reserve <= limit` 조건 유지
- 입찰 결과 `bid` 100/s, `no_bid` 0건

## GUI

![광고 입찰 처리 시간 p95, p99](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1284/ad-bid-latency.png)

- 보는 법: p95(초록), p99(주황) 서버 처리 시간. 정상 구간 15초, y축 ms
- 조건: Grafana 패널 `atlas-ad` panel 1, 시간 범위 1797296745467~1797296760467, 100/s load
- sha256 `8eaf09c50926d9285dd901ac1ece709f0c7d05a4e90615ea447888a476945e19`

![광고 입찰 결과 처리율](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1284/ad-bid-outcome.png)

- 보는 법: `bid`(초록) 100 ops/s, `no_bid`(노랑) 0. 30초 rate 윈도우 그래서 표시
- 조건: 같은 시간 범위, Grafana 패널 `atlas-ad` panel 2
- sha256 `bda6eaf389a4ae2042ae8d2779d95f52aa599962d3b8b8a14f21bdca544299e9`

## 해석

- 입찰 경로는 100~200/s에서 로컬 오류 0, p95 3~4ms, 요청마다 예산 예약 생성 확인
- k6의 HTTP p95와 앱 Timer p95 차이는 클라이언트, 네트워크, JSON 직렬화 시간을 포함한 차이로 추정(분리 측정 0건)

## 한계

- 200/s 90초 실행에서 k6 `http_req_failed` 14건(0.07%)이 기록됐으나 앱 HTTP 서버 지표와 응답 status 4xx/5xx는 0으로, 클라이언트 연결 오류로 추정. 원인 분리 0건
- 단일 앱, 로컬 DB, fixture 1건, 호스트 공유 환경이라 용량, SLO 판정 금지
- `WON`/노출 이벤트/만료 회수/동시 예산 경합은 통합 테스트에서 검증하고, 부하 경로 분리 측정 0건
- 예산 버킷 단일 row 경합(pacing, 샤딩 필요성)은 이 실험으로 판단 불가

## 검증

- 실행: `bash load-tests/evidence/stack.sh up adtech 4c478b1d`, SQL seed, `bash load-tests/evidence/stack.sh k6 adtech ad-bid-load.js -e BASE_URL=http://application:8080 -e AD_SITE_ID=adtech-load -e RATE=100 -e DURATION=60s`
- 캡처: `load-tests/evidence/render-panel.sh atlas-ad 1 1797296745467 1797296760467 ...`, panel 2 같은 범위
- 결과 원본은 로컬 `$ATLAS_LOCAL` 아래에 있고 저장소 밖. PR 본문에 캡처와 sha256 기록
