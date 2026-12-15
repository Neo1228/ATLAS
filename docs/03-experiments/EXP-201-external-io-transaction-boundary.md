# EXP-201 외부 Redis I/O transaction 경계 검증

- 상태: 검증 완료
- 날짜: 2026-12-15
- 관련: [#1301](https://github.com/Neo1228/ATLAS/issues/1301), [ADR-0180](../02-decisions/adr/ADR-0180-external-io-transaction-boundary.md), [D-273](../00-governance/decision-log.md)
- 선행: [EXP-165](EXP-165-catalog-cache-singleflight.md), [EXP-197](EXP-197-ad-pacing-frequency-cap-load.md)

## 질문

- Redis catalog cache lookup과 put이 DB transaction 밖에 있으면 Hikari 연결 점유와 요청 오류가 줄어드는가
- ad 분산 빈도 제한 tryReserve와 release가 DB transaction 밖에 있으면 예산 row lock과 connection 대기가 줄어드는가
- 기존 검색 read pool transaction routing과 빈도 상한·멱등 계약이 유지되는가

## 조건

- measure-lock 단독, evidence stack `load-tests/evidence/stack.sh`, `EV_PROFILES=fault`, overlay `load-tests/evidence/compose.tx-boundary.yaml`
- Redis 7.4-alpine, Toxiproxy latency 80ms downstream, app DB pool 4, load shedding off, ad budget shard 1, ad internal deadline 1000ms
- catalog: seed `sellers=10`, `products_per_seller=50`, k6 `catalog-search/mix.js`, 1000 unique queries, RATE 20, DURATION 30s, SEARCH_VUS 20
- ad: campaign `33333333-...`, creative `44444444-...`, frequency cap limit 1000000, window 3600s, k6 `ad-bid-load.js`, RATE 60, DURATION 30s, AD_USER_POOL 100000, AD_TMAX 1000
- before commit `4a22fd29`, after commit `ae81dc56f7`
- 호스트 load average는 실행 중 약 3.9~5.1였고 실험은 동시 measurement lock 단독으로 실행

## 결과

### catalog 검색

| 지표 | before | after |
|---|---:|---:|
| n | 601 | 599 |
| p50 ms | 508.3 | 505.2 |
| p95 ms | 1003.4 | 514.6 |
| p99 ms | 1027.3 | 722.4 |
| error rate | 62.4% | 0% |
| dropped | 0 | 1 |

- before Hikari panel: active 4, pending 7, acquisition timeout 발생
- after Hikari panel: pending 0, acquisition timeout 0, active 0~1
- 특히 오류율 제거와 p95 감소가 Redis 80ms 지연에서 DB connection 점유 제거와 일치

### ad 입찰

| 지표 | before | after |
|---|---:|---:|
| checks | 1785 | 1797 |
| checks success | 362 (20.28%) | 1797 (100%) |
| checks failed | 1423 (79.71%) | 0 |
| p95 ms | 839.75 | 89.33 |
| dropped iterations | 16 | 3 |

- before HTTP 5xx panel: `/api/ad/openrtb2/bid` 503이 6.5~25.5 req/s로 증가
- after HTTP 5xx panel: 5xx 0
- before Hikari panel: pending 약 30과 acquisition timeout 발생
- after Hikari panel: pending 0, acquisition timeout 0
- after p95 약 89ms는 주입한 Redis 80ms 지연과 거의 같고 DB transaction 대기가 사라진 값

## GUI 캡처

- 도구: Grafana 12.1.1 공식 image renderer, dashboard `atlas-incident-local`, 1600x520 light theme
- before catalog: panel 3, epoch 1797340041~1797340053, `before-catalog-clean.png`, sha256 `259106b16aa0f1065c022c0b5bf4b85b87f287edb35fa2f9d3515cf55e53cca3`
- after catalog: panel 3, epoch 1797340096~1797340107, `after-catalog-clean.png`, sha256 `dce21a8b5fa60e8b233551dc048eb1db1cde24b27f250701b091cf5a48990231`
- before ad HTTP 5xx: panel 1, epoch 1797339847~1797339864, `before-ad-clean-panel1.png`, sha256 `ad958bd1d8ad224946d32d1b45b7fa89dbb0112a019334f33580fa6974f62fbd`
- before ad HTTP p95: panel 2, same window, `before-ad-clean-panel2.png`, sha256 `ad313ae50d12a78bc4c0138c6fd248bc865279288e5b931577d07c915179c53b`
- before ad Hikari: panel 3, same window, `before-ad-clean-panel3.png`, sha256 `b1a1863e25fd3de5be942c6d769513bfcce48c7d04f87047afea67618502605e`
- after ad HTTP 5xx: panel 1, epoch 1797339918~1797339929, `after-ad-clean-panel1.png`, sha256 `b15bce23b54f687fd7757f7cb6640851e3c978b45f75b0507f129e133e4d6bf0`
- after ad HTTP p95: panel 2, same window, `after-ad-clean-panel2.png`, sha256 `83c0634c98141c1ad6637cf72c799c8f7ebf4c9f47c053a77e70f652eabbcff2`
- after ad Hikari: panel 3, same window, `after-ad-clean-panel3.png`, sha256 `67d061e01416553414a645007041be023c8e85a24c79d1690e5fce4f4d7299e9`
- 게시 경로: PR 생성 뒤 `evidence/pr-<PR번호>/`에 게시하고 PR 본문에 연결

## 실행 명령

- catalog: `EV_COMPOSE_FILES=load-tests/evidence/compose.tx-boundary.yaml EV_PROFILES=fault load-tests/evidence/stack.sh up tx1301-cat-before 4a22fd29`
- toxiproxy Redis proxy: `POST /proxies`로 `listen=0.0.0.0:6379`, `upstream=redis:6379` 생성 후 `POST /proxies/redis-tx/toxics`로 `latency=80ms`, `stream=downstream` 추가
- seed: `stack.sh psql tx1301-cat-before -v sellers=10 -v products_per_seller=50 < load-tests/seed-catalog-read.sql`
- load: `stack.sh k6 tx1301-cat-before catalog-search/mix.js -e BASE_URL=http://application:8080 -e RATE=20 -e DURATION=30s -e SEARCH_VUS=20 -e QUERIES_JSON="$(python3 -c 'import json; print(json.dumps([f"atlas broad catalog tx-{i:04d}" for i in range(1,1001)]))')"`
- capture: `RENDER_WIDTH=1600 RENDER_HEIGHT=520 RENDER_THEME=light load-tests/evidence/render-panel.sh atlas-incident-local 3 <from> <to> before-catalog-clean.png`
- ad load: `stack.sh k6 tx1301-ad-before ad-bid-load.js -e BASE_URL=http://application:8080 -e AD_SITE_ID=22222222-2222-2222-2222-222222222222 -e AD_USER_POOL=100000 -e RATE=60 -e DURATION=30s -e AD_TMAX=1000`
- 테스트: `./gradlew :Atlas-catalog:test --tests '*ProductSearchCacheTest' :Atlas-ad:test --tests '*AdServingServiceImplTest' :Atlas-application:test --tests 'com.atlas.ad.AdServingIntegrationTest' --console=plain`

## 한계

- 단일 앱과 단일 PostgreSQL, 로컬 Redis, Toxiproxy 지연 조건이고 운영 환경 지연 분포 재현 0건
- before catalog k6 오류율은 Redis 지연 중 Hikari pool 고갈과 Prometheus scrape 지연 영향을 함께 받은 조건
- after catalog p95 514.6ms는 Redis 명령 6회 × 80ms 지연이 대부분이며 DB 조회 자체의 latency는 별도 분리 0건
- ad after의 dropped 3건은 k6 VU 시작과 종료 경계이며 요청 오류 0건
