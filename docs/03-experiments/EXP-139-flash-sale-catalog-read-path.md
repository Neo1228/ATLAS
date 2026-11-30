# EXP-139: 플래시 세일 읽기 폭주에서 카탈로그 읽기 경로가 어디서 포화되고, 어떤 수단이 가장 싸게 목표를 넘는가

- 상태: ✓ 사전 등록 완료; 본 부하 측정은 실행하지 못했다(호스트 잠금 창 미도달, 아래 "결과"와 "한계")
- 날짜: 2026-11-30
- 관련: [#820](https://github.com/Neo1228/ATLAS/issues/820), [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md), [ADR-0125](../02-decisions/adr/ADR-0125-public-search-shared-cache.md), D-215, [EXP-035](EXP-035-single-node-limit-and-horizontal-scaling.md), [EXP-038](EXP-038-scale-out-limits-and-infra.md), [EXP-126](EXP-126-product-search-common-gram-top-tier.md), [EXP-135](EXP-135-product-search-http-mixed-load.md)

## 문제 한 문장

공개 카탈로그 읽기(상세·검색·목록)는 이미 1초 공유 캐시 정책과 `product_listing_projection` 읽기 모델을 갖고 있는데도, 플래시 세일처럼 익명 읽기가 몰릴 때 어느 경로가 먼저 포화되는지, 앱을 2대로 늘리면 처리량이 오르는지, HTTP 캐시가 그 폭주를 실제로 흡수하는지를 같은 카탈로그·같은 비율에서 잰 적이 없다. 특히 `GET /api/products/search`는 캐시 판정기의 공개 경로 목록에 없어 `no-store`가 된다(사실: 판정기는 #560 이후 그대로, 검색 엔드포인트는 #748에서 추가). 이 실험은 그 빈칸을 수치로 닫는다.

## 사전 등록

측정 전에 이슈 #820에 arm과 반증 기준을 고정했다. 결과를 본 뒤 지표나 판정 기준을 바꾸지 않는다.

### 시나리오와 비율

| 항목 | 값 |
|---|---|
| 카탈로그 | 합성 100,000 상품(판매자 500 × 200), SKU 200,000, `product_listing_projection` 100,000행, `search_grams` 생성열 |
| 시드 | `load-tests/seed-catalog-read.sql` + `load-tests/traffic-read/seed-projection.sql`, `VACUUM ANALYZE` |
| 부하 | 익명 HTTP 1,000 rps, 60초 = 60,000 요청. Authorization·Cookie 없음 |
| 비율 | 상세 60% (첫 목록 페이지의 플래시 세일 상품 20개), 검색 30% (시드 이름의 판매자 번호 20개, 각 10만 중 약 200건), 목록 10% (첫 페이지, `limit=20`) |
| 인스턴스 | 앱 1대(2 vCPU / 2 GiB), 앱 2대일 때 각 2 vCPU / 2 GiB + nginx 라운드로빈, PostgreSQL 항상 1대(2 vCPU / 2 GiB, `max_connections=60`, `shared_buffers=256MB`) |
| 엣지 캐시 | `compose.yaml`의 기존 `catalog-edge-cache`(nginx, `s-maxage=1`, `proxy_cache_lock on`, 쿠키·Authorization bypass) |

선택 근거: 상세 60%는 플래시 세일에서 사용자가 상품 페이지를 여는 비중, 검색 30%는 세일 목록을 찾는 비중이다. 검색어를 20개로 고정한 것은 실제 세일에서도 인기 검색어가 소수에 몰리는 형태를 따르기 위해서다(가정, 운영 분포 미측정).

### arm

| arm | 앱 | 경로 | 목적 |
|---|---|---|---|
| warm | 1대 | 직접 | JVM·계획·커넥션 예열(표 제외) |
| A1 `direct` | 1대 | `application:8080` | 엣지 캐시 없이 1대가 1,000 rps를 감당하는가 |
| A2 `two-apps` | 2대 | `flash-lb:8080` | 앱 증설이 처리량을 올리는가(DB는 그대로) |
| A3 `edge-before` | 1대 | `catalog-edge-cache:8080` | 수정 전(main) 엣지 캐시가 폭주를 흡수하는가. 검색은 `no-store` |
| A4 `edge-after` | 1대 | `catalog-edge-cache:8080` | 검색 응답에 1초 공유 캐시를 준 뒤 같은 폭주 |

### 목표와 반증 기준

사전 등록 목표(arm A4가 만족해야 한다): **1,000 rps에서 route별 p95 ≤ 100 ms, 오류율 < 0.1%, PostgreSQL CPU 평균 < 70%(2코어 중), 앱 CPU 평균 < 80%.**

| 가설 | 반증 기준(하나라도 해당하면 기각) |
|---|---|
| H1. 엣지 캐시 없는 앱 1대는 이 폭주에서 포화된다 | A1 완료 요청 ≥ 98%, route p95 ≤ 100 ms, 오류 < 0.1% |
| H2. 앱 2대는 DB를 그대로 둔 채 처리량을 올린다 | A2 완료 요청 < 1.3 × A1 완료 요청, 또는 A2 p95가 A1보다 30% 이상 낮지 않음 |
| H3. 수정 전 엣지 캐시(검색 `no-store`)만으로 목표를 만족한다 | A3 검색 p95 > 100 ms, 오류 ≥ 0.1%, 또는 PostgreSQL CPU 평균 ≥ 70% |
| H4. 검색을 공유 캐시에 넣으면 목표를 만족한다 | A4 route p95 > 100 ms, 오류 ≥ 0.1%, 또는 PostgreSQL CPU 평균 ≥ 70% |

보조 판정: F4 생성기 유효성(`dropped_iterations`가 요청의 1% 초과이면 p95를 완료 요청 기준으로만 읽고 그 사실을 적는다), F5 캐시 유효성(수정 전 검색은 `X-Cache-Status`가 전부 MISS/BYPASS, 수정 후 검색은 HIT가 MISS보다 많음), F6 오염(창 시작·끝 load1 > 8 또는 같은 창의 다른 `atlasexp` 스택이 있으면 오염으로 표시).

### 측정 조건

- 호스트 전체 측정 잠금(`.omp/scripts/measure-lock.sh`) 안에서 이미지 빌드·스택 기동·시드·arm·정리를 모두 한다. 창 시작과 끝에 load1과 라벨 붙은 다른 스택을 적는다.
- k6는 앱과 같은 Docker VM 안에서 `constant-arrival-rate`로 돈다. `X-Cache-Status`를 route별 카운터로 기록한다.
- PostgreSQL CPU는 컨테이너 `docker stats` 3초 표본 평균/최대, 원본 도달 rps와 Hikari 대기는 앱 Prometheus(`http_server_requests`, `hikaricp_connections_pending`)에서 arm 시간창으로 읽는다.
- 반복 1회. 호스트 부하를 공변량으로 적고, 결론은 지연 절대값보다 **원본 도달 요청 수와 캐시 HIT/MISS 비율**로 낸다.

### 환경

- 호스트: Apple M3 Pro, 11 vCPU, 18 GiB. Colima VM 8 vCPU, 12.9 GiB(앱·DB·k6·관측이 같은 VM).
- 수정 전 커밋/이미지는 실행 시 `git rev-parse`로 기록하고, 수정 후는 이 브랜치의 커밋으로 같은 절차를 반복한다.
- PostgreSQL 18.6, k6 2.3.0(compose 고정), nginx 1.29-alpine.

## 결과

본 부하 측정은 실행하지 못했다. 사전 등록 뒤 두 번의 시도가 있었다.

1. 첫 시도: 스택을 잠금 밖에서 띄운 채 arm을 돌렸고, 창의 load1이 4.90 → 11.54로 올라 오염 기준(load1 > 8)을 넘었다. 이 창의 지연·처리량 수치는 폐기한다. 1,000 rps에서 1대 직접 arm이 60,000 요청 중 28,751건만 완료하고 31,252건을 드롭했으며 PostgreSQL 컨테이너 CPU가 200%(2코어 상한)에 붙었다는 사실은 방향만 보여 주고, 근거로 쓰지 않는다.
2. 이후 호스트 잠금 대기열이 이어져 스케줄된 창(01:45–02:00)에 도달하지 못했다. 측정 예산이 소진되어 본 run을 마감한다.

측정 대신 남긴 것은 **캐시 계약의 단일 요청 실측**이다(부하·지연 주장 아님). 같은 스택(수정 전 이미지 `ev-8b7d47b79e3a`)에서:

```text
GET /api/products/search?q=100&limit=5   -> Cache-Control: no-cache, no-store, max-age=0, must-revalidate
                                            X-Cache-Status: MISS
GET /api/products?limit=1               -> Cache-Control: public, max-age=0, s-maxage=1
                                            X-Cache-Status: MISS then HIT
```

즉 검색만 공유 캐시에서 빠지는 것은 확인했고, 1,000 rps 폭주에서 그것이 목표를 넘는지는 **미측정**이다.

## 판정

- ✓ 확인: 수정 전 검색 응답은 `no-store`이고 엣지 캐시가 저장하지 않는다(MISS). 같은 조건의 목록은 `public, s-maxage=1`로 HIT한다. 검색을 공개 캐시 allowlist에 넣는 변경의 회귀 테스트는 수정 전 2건 실패, 수정 후 0건 실패다.
- ✗ 미확인: H1~H4(1대 포화, 2대 처리량, 수정 전/후 목표 충족)는 실행하지 못했다. 이 EXP만으로 어떤 arm도 채택·기각하지 않는다.

## 한계

- 수치가 없으므로 ADR-0125의 부하 근거는 아직 비어 있다. 검색 캐시가 목표(p95 ≤ 100 ms, 오류 < 0.1%, PostgreSQL CPU < 70%)를 만족하는지는 이 문서로 주장하지 않는다.
- 하네스는 준비되어 있다(2 인스턴스 밸런서, 2 vCPU/2 GiB cgroup, 캐시 상태 route별 카운터). 다음 창에서 `A2 → A3 → A4`만 돌리면 된다.

## 재현

```bash
# 수정 전
EV_PROFILES=edge-cache \
EV_COMPOSE_FILES=$PWD/load-tests/traffic-read/compose.flash-read.yaml \
  load-tests/evidence/stack.sh up tr <commit>
load-tests/evidence/stack.sh psql tr -v sellers=500 -v products_per_seller=200 < load-tests/seed-catalog-read.sql
load-tests/evidence/stack.sh psql tr < load-tests/traffic-read/seed-projection.sql
load-tests/evidence/stack.sh k6 tr traffic-read/flash-read.js \
  -e BASE_URL=http://application:8080 -e RATE=1000 -e DURATION=60s -e VUS=1000
```

## 주장 표

(측정 후 채운다.)
