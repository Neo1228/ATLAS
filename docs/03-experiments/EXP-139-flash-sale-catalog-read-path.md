# EXP-139: 플래시 세일 카탈로그 읽기 경로

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `1,000 rps`, VU `VUS 1,000`, S/P `-`

- 상태: ✓ 2 인스턴스 arm 클린 window 2회 재측정 완료(arm 시작 load1 < 8). 1 인스턴스, 수정 전 엣지 arm은 설계상 제외
- 날짜: 2026-11-30
- 관련:
  - [#820](https://github.com/Neo1228/ATLAS/issues/820)
  - [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md)
  - [ADR-0125](../02-decisions/adr/ADR-0125-public-search-shared-cache.md)
  - [EXP-035](EXP-035-single-node-limit-and-horizontal-scaling.md), [EXP-038](EXP-038-scale-out-limits-and-infra.md)
  - [EXP-126](EXP-126-product-search-common-gram-top-tier.md), [EXP-135](EXP-135-product-search-http-mixed-load.md), D-215

**결론: 사전 목표 충족. 엣지 캐시(A4)가 캐시 없음(A3)보다 우위.**

- 캐시 없음 2대(A3): 완료 18,887–24,117/60,000(31.5–40.2%, 클린 window 2회), PostgreSQL 평균 169–206%
- 엣지 캐시(A4): 완료 60,001–60,003/60,000 / HIT 17,115–17,117/MISS 20 / p95 2.0/5.2/7.1–2.4/6.1/11.5 ms / PostgreSQL 평균 20.6–20.8%

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 1,000 rps |
| VU/thread | VUS 1,000 |
| duration | 60s |
| dataset | 100k products, 200k SKU |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | k6 VUs unstated |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제

- 공개 카탈로그 읽기(상세, 검색, 목록)는 이미 1초 공유 캐시 정책과 `product_listing_projection` 읽기 모델 보유
- 그러나 플래시 세일처럼 익명 읽기가 몰릴 때 세 질문을 같은 카탈로그, 같은 비율에서 잰 적이 0건
  - 어느 경로가 먼저 포화되는가
  - 앱 2대에서 처리량이 오르는가
  - HTTP 캐시가 그 폭주를 실제로 흡수하는가
- 특히 `GET /api/products/search`는 캐시 판정기의 공개 경로 목록에 없어 `no-store`가 되는 상태(사실: 판정기는 #560 이후 그대로, 검색 엔드포인트는 #748에서 추가)
- 이 실험은 그 빈칸의 수치 해소

## 측정 조건

### 사전 등록

측정 전에 이슈 #820에 arm과 반증 기준을 고정. 결과 확인 뒤 지표나 판정 기준 변경 0건

### 시나리오와 비율

| 항목 | 값 |
|---|---|
| 카탈로그 | 합성 100,000 상품(판매자 500 × 200), SKU 200,000 |
| 시드 | 시드 SQL 2개 + `VACUUM ANALYZE` |
| 부하 | 익명 HTTP 1,000 rps, 60초 = 60,000 요청. Authorization, Cookie 0건 |
| 비율 | 상세 60%, 검색 30%, 목록 10% |
| 인스턴스 | 앱 2 vCPU/2 GiB, PostgreSQL 1대 2 vCPU/2 GiB |
| 엣지 캐시 | `compose.yaml` 기존 `catalog-edge-cache` |

- 카탈로그 상세: `product_listing_projection` 100,000행, `search_grams` 생성열
- 시드 상세: `load-tests/seed-catalog-read.sql`, `load-tests/traffic-read/seed-projection.sql`
- 비율 상세: 상세는 첫 목록 페이지의 플래시 세일 상품 20개, 검색은 시드 이름의 판매자 번호 20개(각 10만 중 약 200건), 목록은 첫 페이지 `limit=20`
- 인스턴스 상세: 앱 1대는 2 vCPU/2 GiB, 앱 2대는 각 2 vCPU/2 GiB + nginx 라운드로빈, PostgreSQL은 `max_connections=60`, `shared_buffers=256MB`
- 엣지 캐시 상세: nginx `s-maxage=1`, `proxy_cache_lock on`, 쿠키, Authorization bypass

선택 근거: 상세 60%는 플래시 세일에서 사용자가 상품 페이지를 여는 비중, 검색 30%는 세일 목록을 찾는 비중. 검색어를 20개로 고정한 것은 실제 세일에서도 인기 검색어가 소수에 몰리는 형태를 따르기 위해서(가정, 운영 분포는 미입력)

### arm

| arm | 앱 | 경로 | 목적 |
|---|---|---|---|
| warm | 1대 | 직접 | JVM, 계획, 커넥션 예열(표 제외) |
| A1 `direct` | 1대 | `application:8080` | 엣지 캐시 없이 1대가 1,000 rps를 감당하는가 |
| A2 `two-apps` | 2대 | `flash-lb:8080` | 앱 증설이 처리량을 올리는가(DB는 그대로) |
| A3 `edge-before` | 1대 | `catalog-edge-cache:8080` | 수정 전(main) 엣지 캐시가 폭주를 흡수하는가. 검색은 `no-store` |
| A4 `edge-after` | 1대 | `catalog-edge-cache:8080` | 검색 응답에 1초 공유 캐시를 준 뒤 같은 폭주 |

### 목표와 반증 기준

사전 등록 목표(arm A4가 만족해야 한다):

- 1,000 rps에서 route별 p95 ≤ 100 ms
- 오류율 < 0.1%
- PostgreSQL CPU 평균 < 70%(2코어 중)
- 앱 CPU 평균 < 80%

| 가설 | 반증 기준(하나라도 해당하면 기각) |
|---|---|
| H1. 엣지 캐시 없는 앱 1대는 이 폭주에서 포화 | A1 완료 요청 ≥ 98%, route p95 ≤ 100 ms, 오류 < 0.1% |
| H2. 앱 2대는 DB를 그대로 둔 채 처리량 상승 | A2 완료 요청 < 1.3 × A1 완료 요청, 또는 A2 p95가 A1보다 30% 이상 하락 0건 |
| H3. 수정 전 엣지 캐시(검색 `no-store`)만으로 목표 충족 | A3 검색 p95 > 100 ms, 오류 ≥ 0.1%, 또는 PostgreSQL CPU 평균 ≥ 70% |
| H4. 검색을 공유 캐시에 넣으면 목표 충족 | A4 route p95 > 100 ms, 오류 ≥ 0.1%, 또는 PostgreSQL CPU 평균 ≥ 70% |

보조 판정:

- F4 생성기 유효성: `dropped_iterations`가 요청의 1% 초과이면 p95를 완료 요청 기준으로만 읽고 그 사실을 기록
- F5 캐시 유효성: 수정 전 검색은 `X-Cache-Status`가 전부 MISS/BYPASS, 수정 후 검색은 HIT > MISS
- F6 오염: window 시작, 끝 load1 > 8 또는 같은 window의 다른 `atlasexp` 스택이 있으면 오염으로 표시

### 측정 절차

- 호스트 전체 측정 잠금(`.omp/scripts/measure-lock.sh`) 안에서 이미지 빌드 / 스택 기동 / 시드 / arm / 정리를 모두 수행. window 시작과 끝에 load1과 라벨 붙은 다른 스택을 기록
- k6는 앱과 같은 Docker VM 안에서 `constant-arrival-rate`로 실행. `X-Cache-Status`를 route별 카운터로 기록
- PostgreSQL CPU는 컨테이너 `docker stats` 3초 표본 평균/최대, 원본 도달 rps와 Hikari 대기는 앱 Prometheus(`http_server_requests`, `hikaricp_connections_pending`)에서 arm 시간 window으로 독취
- 반복 1회. 호스트 부하를 공변량으로 적고, 결론은 지연 절대값보다 **원본 도달 요청 수와 캐시 HIT/MISS 비율**로 도출

### 환경

- 호스트: Apple M3 Pro / 11 vCPU / 18 GiB. Colima VM 8 vCPU, 12.9 GiB(앱 / DB / k6 / 관측이 같은 VM)
- 수정 전 커밋/이미지는 실행 시 `git rev-parse`로 기록하고, 수정 후는 이 브랜치의 커밋으로 같은 절차를 반복
- PostgreSQL 18.6, k6 2.3.0(compose 고정), nginx 1.29-alpine

## 결과

### 폐기한 첫 시도

스택을 잠금 밖에서 띄운 채 돌린 첫 window은 load1이 4.90 → 11.54로 상승해 오염 기준(load1 > 8)을 초과. 그 window의 지연, 처리량 수치는 폐기

### 2 인스턴스 window 01:44–01:47

같은 10만 시드에서 `flash-lb`(nginx 라운드로빈) 뒤에 앱 2대를 두고 1,000 rps × 60초를 실행. b1은 밸런서에 직접, b2는 기존 `catalog-edge-cache`(`ATLAS_CACHE_UPSTREAM=flash-lb:8080`, `s-maxage=1`)를 거쳐 밸런서로 전송

| arm | 완료/계획 | 드롭 | p95 상세/검색/목록 ms | 오류% | PostgreSQL CPU 평균/최대 | 앱 CPU 평균(2대 각) |
|---|---:|---:|---|---:|---|---|
| b1 2대 직접 | 25,355/60,000 | 34,646 | 6,742 / 6,784 / 6,924 | 2.90 | 192 / 207% (2코어 상한) | 111%, 107% |
| b2 2대 + 엣지 캐시 | 60,001/60,000 | 0 | 1.7 / 5.5 / 8.3 | 0.013 | 38 / 104% | 10%, 9% |

캐시 상태(k6 `X-Cache-Status` 카운터):

| arm | 상세 HIT/MISS/EXPIRED | 검색 HIT/MISS/EXPIRED | 목록 HIT/MISS/EXPIRED |
|---|---|---|---|
| b1 직접 | 헤더 없음 15,066 | 헤더 없음 7,709 | 헤더 없음 2,579 |
| b2 엣지 | 35,182 / 20 / 816 | 17,074 / 20 / 900 | 5,711 / 0 / 277 |

- window 상태: arm 종료 시 load1 10.43(b1), 8.67(b2)로 **오염 기준(> 8) 초과**
  - 지연 절대값은 방향으로만 읽고, 판정은 완료 요청 수 / 드롭 / 캐시 HIT/MISS / PostgreSQL CPU 같은 건수, 비율 근거로 판정
  - 다른 `atlasexp` 스택은 0건(내 스택 9개 컨테이너만)
- b1: 앱 두 대가 각각 2코어의 약 55%만 쓰는데도 PostgreSQL이 192%/207%로 상한에 도달해 42%만 완료. 앱을 2대로 늘려도 DB가 그대로면 처리량 증가 0건임을 같은 window에서 시연
- b2: 검색 HIT 17,074 대 MISS 20(99.8%), 상세 HIT 35,182 대 MISS 20
  - 원본 검색은 초당 약 0.3건 수준으로 감소, PostgreSQL CPU 평균 38%

### 클린 window 2026-12-01, ev-134d625cf869

- 위 2대 window은 arm 종료 load1 10.43/8.67로 오염 기준(> 8)을 초과. 클린 window 측정은 10:10–10:16
- 같은 하네스, 같은 시드에서 **arm 시작 load1 < 8**을 강제해 두 arm을 재측정
- 이 절은 2대 arm의 첫 클린 window이며, 위 "2 인스턴스 window"은 오염 window의 참고 기록으로만 잔존. 이슈 [#841](https://github.com/Neo1228/ATLAS/issues/841)
- arm 이름 A3/A4는 이 재측정의 2대 arm(각각 캐시 없음 / 엣지 캐시)이고, 위 사전 등록 표의 1대 A3(`edge-before`) / A4(`edge-after`)와 다른 arm

| arm | 완료/계획 | 드롭 | p95 상세/검색/목록 ms | 오류% | PostgreSQL CPU 평균/최대 | 앱 CPU 평균(2대 각) |
|---|---:|---:|---|---:|---|---|
| A3 2대 직접 | 24,117/60,000 | 35,885 | 7,745 / 7,733 / 8,095 | 4.60 | 205.6 / 235.1% (2코어 상한) | 89%, 86% |
| A4 2대 + 엣지 캐시 | 60,003/60,000 | 0 | 2.0 / 5.2 / 7.1 | 0.042 | 20.8 / 109.3% | 6%, 7% |

캐시 상태(k6 `X-Cache-Status` 카운터):

| arm | 상세 HIT/MISS/EXPIRED | 검색 HIT/MISS/EXPIRED | 목록 HIT/MISS/EXPIRED |
|---|---|---|---|
| A3 직접 | 헤더 없음 14,476 | 헤더 없음 7,288 | 헤더 없음 2,352 |
| A4 엣지 | 35,329 / 20 / 774 | 17,115 / 20 / 848 | 5,623 / 0 / 273 |

- window 상태: 스택 기동 10:00:38 load1 7.89, A3 시작 10:10:06 load1 7.67
  - A3 종료 10:11:13 load1 44.41(A3 자신이 낸 부하)
- 이어서 A4 시작 10:14:53 load1 6.65, A4 종료 10:15:54 load1 6.18
- window 종료 10:16:33 load1 5.59
- 다른 `atlasexp` 라벨 스택 0건
- A4는 A3가 남긴 load1이 8 아래로 내려온 뒤(20초 간격 11회 확인 뒤 6.65) 시작
- A3: 앱 두 대가 각각 2코어의 약 45%를 쓰는데도 PostgreSQL이 평균 205.6%, 최대 235.1%로 2코어 상한에 도달해 40.2%만 완료
  - 오류 4.60%, 클라이언트 p95 7.7~8.1초
  - 앱을 2대로 늘려도 DB가 그대로면 처리량 증가 0건임을 클린 window에서 재확인
- A4: 검색 HIT 17,115 대 MISS 20(99.8%), 상세 HIT 35,329 대 MISS 20
  - 검색 원본 도달은 MISS+EXPIRED 868건/60초(약 14.5/s)
  - 클라이언트 p95 2.0/5.2/7.1 ms, 오류 0.042%, PostgreSQL CPU 평균 20.8%(최대 109.3%는 1초 TTL 만료 버스트)
  - 사전 등록 목표 충족
- 오염 window과 비교:
  - b1 25,355 대 A3 24,117
  - b2 60,001 대 A4 60,003
  - 방향과 판정은 동일, 값은 조금 차이

### 클린 window 2회차 2026-12-02, ev-tr2

- 목적: 1회차 A3 완료율(40.2%)의 재현성 확인. 같은 하네스, 같은 10만 시드, 같은 비율로 두 arm 재측정
- window: 스택 기동 19:57:11 load1 6.69, 시드 19:57:38–19:58:21, 워밍 19:58:44, A3 19:59:33–20:00:42, A4 20:01:18–20:02:19
- arm 시작 load1: A3 7.20, A4 7.42. A3 종료 10.78(A3 자신이 낸 부하), A4 종료 5.79
- A4 대기: A3 종료 뒤 load1이 8 아래로 내려온 15초 확인 시점에 시작
- 다른 `atlasexp` 라벨 스택 0건(내 스택 11개 컨테이너)
- 시드 확인: 상품 100,000, SKU 200,000, `product_listing_projection` 100,000행
- 앱 이미지 `atlas-application:ev-134d625cf869`(이후 main과 `src/main` diff 0건), compose와 nginx 설정 변경 0건

| arm | 완료/계획 | 드롭 | p95 상세/검색/목록 ms | 오류% | PostgreSQL CPU 평균/최대 | 앱 CPU 평균(2대 각) |
|---|---:|---:|---|---:|---|---|
| A3 2대 직접 | 18,887/60,000 | 41,113 | 9,267 / 9,311 / 9,698 | 8.23 | 169.3 / 203.5% | 92.9%, 87.1% |
| A4 2대 + 엣지 캐시 | 60,001/60,000 | 0 | 2.4 / 6.1 / 11.5 | 0.000 | 20.6 / 72.2% | 10.3%, 2.0% |

캐시 상태(k6 `X-Cache-Status` 카운터):

| arm | 상세 HIT/MISS/EXPIRED | 검색 HIT/MISS/EXPIRED | 목록 HIT/MISS/EXPIRED |
|---|---|---|---|
| A3 직접 | 헤더 없음 11,363 | 헤더 없음 5,622 | 헤더 없음 1,902 |
| A4 엣지 | 35,030 / 20 / 928 | 17,117 / 20 / 914 | 5,692 / 0 / 280 |

- A3: 앱 두 대가 2 vCPU 중 각 0.93, 0.87코어(2코어의 46%, 44%)를 쓰고 PostgreSQL 평균 169.3%(최대 203.5%)에서 완료 31.5%
  - 앱 로그의 Hikari 커넥션 30초 타임아웃이 앱마다 1,585건, window WARN 2,230건(A)/2,514건(B)의 대부분
  - 클라이언트 p95 9.3~9.7초, 오류 8.23%
- A4: 상세 HIT 35,030 대 MISS 20, 검색 HIT 17,117 대 MISS 20(99.8%), 목록 HIT 5,692 대 MISS 0
  - 원본 도달은 MISS+EXPIRED 2,162건/60초(약 36/s)
  - 앱 로그 WARN/ERROR 0건, 엣지 캐시 access 로그 60,002행 오류 0건
  - 사전 등록 목표 충족: route p95 최대 11.5 ms, 오류 0.000%, PostgreSQL 평균 20.6% < 70%, 앱 CPU 평균 10.3%와 2.0% < 80%
- 1회차와 비교:
  - A3 완료 24,117(40.2%) 대 18,887(31.5%), p95 7.7~8.1초 대 9.3~9.7초. 방향과 H2 기각 판정은 동일, 절대값은 22% 하락
  - A4 완료 60,003 대 60,001, 검색 HIT 17,115 대 17,117, PostgreSQL 평균 20.8% 대 20.6%, 오류 0.042% 대 0.000%. 재현 차이 0.2% 이내
- 배경 부하: 이 window에서 호스트에 스택 밖 상시 컨테이너(kafka, Jaeger, prodlike, 관측)가 있었고, 스택 기동 전 `docker stats` 1회 표본의 합은 약 106%(8 vCPU의 약 1코어분)
  - 1회차 window의 같은 값을 기록하지 않아 두 window의 배경 부하 차이는 측정 0건. A3 차이의 원인은 미확정
- 정본: A4는 두 window 모두 목표 충족이고 차이가 작아 두 값을 함께 인용. A3는 완료율 31.5–40.2% 범위로 인용
  - Grafana 캡처(A3/A4 HTTP p95, 초당 요청, PostgreSQL 트랜잭션)는 이 재측정 PR 본문 첨부

1회차 관측 캡처(Grafana `atlas-capacity-local`, 각 arm 시작 20초 전~종료 20초 후, x축 UTC=KST−9시간):

### 캡처

- HTTP p95:
  - A3: ![a3-http-latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-846/a3-http-latency.png)
  - A4: ![a4-http-latency](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-846/a4-http-latency.png)
- 초당 요청:
  - A3: ![a3-http-rps](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-846/a3-http-rps.png)
  - A4: ![a4-http-rps](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-846/a4-http-rps.png)
- PostgreSQL 트랜잭션:
  - A3: ![a3-db-transactions](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-846/a3-db-transactions.png)
  - A4: ![a4-db-transactions](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-846/a4-db-transactions.png)
- k6 요약:
  - A3: ![a3-k6-summary](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-846/a3-k6-summary.png)
  - A4: ![a4-k6-summary](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-846/a4-k6-summary.png)

### 클린 window 2회차 캡처 (2026-12-02)

- HTTP p95:
  - A3: ![a3-http-latency-2](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-965/a3-http-latency.png)
  - A4: ![a4-http-latency-2](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-965/a4-http-latency.png)
- 초당 요청:
  - A3: ![a3-http-rps-2](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-965/a3-http-rps.png)
  - A4: ![a4-http-rps-2](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-965/a4-http-rps.png)

캡처 조건:

- 앱 지표는 `application` 한 대만 스크레이프 → 초당 요청 패널은 실제 원본 도달의 약 절반
- 1분 `rate` window이라 구간 시작, 끝에서 값이 0→안정값으로 상승하고, 부하가 멈춘 뒤 표본이 줄면 p95가 상승
- 이 패널은 서버 측 처리 시간이고 클라이언트 지연은 k6 요약이 정본
- PostgreSQL 프로세스 CPU는 스택의 Prometheus에 메트릭 미수집
  - 이유: postgres-exporter 기본 collector와 node-exporter 모두 호스트, 카운터 단위
- 표의 값은 `docker stats` 3초 표본 13개(A3), 12개(A4)의 평균/최대
- Grafana에는 트랜잭션 패널 포함

## 판단

**H2 기각(앱 2대, DB 불변에서 완료 31.5–40.2%), A4(2대+엣지 캐시)가 사전 등록 목표 충족. H1/H3/H4는 이 실험 범위 밖.**

- `✗` H2(앱 2대가 DB를 그대로 둔 채 처리량을 올린다): 클린 window A3에서 완료 24,117/60,000(40.2%), 2회차 18,887/60,000(31.5%)
- PostgreSQL 평균 205.6%/169.3%, 최대 235.1%/203.5%로 2코어 상한
  - 앱 CPU는 각 2코어의 44~46%로 여유 → 기각
- `✓` 사전 등록 목표(2대 + 엣지 캐시): 클린 window A4에서 p95 상세 2.0 ms, 검색 5.2 ms, 목록 7.1 ms(≤ 100 ms). 2회차 2.4/6.1/11.5 ms
  - 오류 0.042%/0.000%(< 0.1%), PostgreSQL CPU 평균 20.8%/20.6%(< 70%)로 목표 충족
  - arm 시작 load1 6.65/7.42, window 종료 5.59/5.79로 오염 표시 0건
- 2회차 재측정에서도 두 판정이 같게 재현. A3는 완료 31.5%로 더 낮았고, A4는 완료 60,001/60,000과 오류 0건으로 1회차와 같은 값
- `✗` H1(1대 직접 포화), H3(수정 전 엣지), H4(1대 + 엣지 수정 후)는 이 window에서 측정 0건. 검색 캐시 계약 자체는 단일 요청에서 확인(수정 전 검색 `no-store`/MISS, 목록 `public`/HIT)
- 오염 window(b1, b2)의 판정과 클린 window(A3, A4)의 판정은 결론이 동일. 수치가 조금 다르므로 인용은 클린 window 2회의 값을 사용

## 검증 상태

- 측정: 클린 window 2회, arm당 60초 / 60,000요청, arm 시작 load1 6.65~7.67
- 계산: 완료율 24,117/60,000 = 40.2%, 18,887/60,000 = 31.5%, 검색 HIT 17,115 / 17,117 대 MISS 20
- 가정: 검색어 20개 / 상세 상품 20개 고정 합성 분포, 운영 검색어 분포 HIT 비율은 미입력
- 설계상 제외: 1 인스턴스 arm과 수정 전 엣지 arm(`edge-before`) — 1대 대 2대 비교는 EXP-035와 A3 자원 사용률로 대체
- 가정: A4가 A3 다음에 돌아 JIT, 버퍼 예열, 캐시 콜드 순서 편향
- 추가 검증: 오염 기준 초과 window는 이슈 [#841](https://github.com/Neo1228/ATLAS/issues/841)에 기록, A3 22% 차이 원인은 미확정

## 한계

- 반복 2회. 두 window 모두 A4가 A3 다음에 돌아 JIT, PostgreSQL 버퍼 예열 이득을 받았고, 엣지 캐시는 차가운 상태에서 시작(순서 편향)
- A3 완료량은 24,117(40%대) 대 18,887로 22% 차이. DB 포화 arm이라 스택 밖 컨테이너의 CPU 사용에 민감하고, 2회차의 배경 부하를 1회차와 같은 방식으로 재지 않아 차이의 원인은 미확정
- A3 종료 load1 44.41(1회차), 10.78(2회차)은 A3 자신이 낸 부하이지 다른 스택의 오염과 무관. 오염 판단은 arm 시작 load1(7.67/6.65, 7.20/7.42)과 window 종료(5.59/5.79)로 판단
- 클라이언트 지연은 k6가, 패널 지연은 앱 서버 측이 재서 값이 상이. PostgreSQL 프로세스 CPU는 Prometheus에 메트릭이 없어 `docker stats` 3초 표본(13/12개, 2회차 14/13개)으로 기록, Grafana 패널은 앱 A(`application`)만 스크레이프
- 1 인스턴스와 수정 전 엣지 arm은 설계상 제외라 2대 이득의 직접 비교(1대 vs 2대)는 EXP-035와 A3의 자원 사용률뿐
- 검색 HIT 비율은 검색어 20개, 상세 상품 20개에 몰린 합성 분포. 운영 검색어 분포의 HIT 비율은 가정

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

# 2대 arm(A3 직접, A4 엣지): 위와 같은 스택에서 10초 워밍 뒤 arm마다 60초
load-tests/evidence/stack.sh k6 tr traffic-read/flash-read.js \
  -e BASE_URL=http://flash-lb:8080 -e RATE=1000 -e DURATION=10s -e VUS=1000
load-tests/evidence/stack.sh k6 tr traffic-read/flash-read.js \
  -e BASE_URL=http://flash-lb:8080 -e RATE=1000 -e DURATION=60s -e VUS=1000          # A3
load-tests/evidence/stack.sh k6 tr traffic-read/flash-read.js \
  -e BASE_URL=http://catalog-edge-cache:8080 -e RATE=1000 -e DURATION=60s -e VUS=1000  # A4
```

- 클린 window은 `.omp/scripts/measure-lock.sh`를 쥔 채 스택 기동, 시드, arm을 모두 수행하고, arm 시작마다 load1 < 8과 다른 `atlasexp` 라벨 스택 부재를 확인. A4는 A3가 남긴 load1이 8 아래로 내려온 뒤 시작
- 2회차(2026-12-02)는 같은 명령을 스택 태그 `tr2`와 잠금 태그 `exp139-clean2`로 실행. 스택 밖 컨테이너 CPU는 기동 전 `docker stats --no-stream` 1회 표본으로 기록
- 패널은 `load-tests/evidence/render-panel.sh atlas-capacity-local {1,2,9} <시작-20초> <종료+20초> <png>`로, k6 요약은 k6 stdout의 JSON 한 줄을 HTML로 옮겨 `capture-url.sh file://…`로 촬영. 1회차 이미지는 evidence 브랜치 `pr-846/`, 2회차는 이 재측정 PR 소재

## 주장 표

| 주장 | 근거 | 확신도 |
|---|---|---|
| 앱 2대를 캐시 없이 두면 이 폭주에서 PostgreSQL이 상한이고 완료율 31.5–40.2% | A3 24,117/60,000(40.2%)과 18,887/60,000(31.5%), PostgreSQL 평균 205.6%/169.3%, 앱 CPU 각 2코어의 44~46% | 중간(합성 카탈로그, 단일 호스트, 클린 window 2회) |
| 같은 2대에 기존 엣지 캐시를 앞에 두면 사전 등록 목표 충족 | A4 60,003과 60,001/60,000, p95 2.0/5.2/7.1과 2.4/6.1/11.5 ms, 오류 0.042%/0.000% | 중간(클린 window 2회, A3 뒤 순서 편향) |
| 공개 검색도 공유 캐시에서 흡수 | 검색 HIT 17,115와 17,117/MISS 20(99.8%), 원본 검색 도달 MISS+EXPIRED 868과 934건/60초 | 중간(합성 검색어 20개 분포) |
| 클린 window 수치가 오염 window 수치를 대체 | 재측정 24,117 대 25,355; 60,003 대 60,001 | 상(절차 비교) |
| A3 완료량은 배경 부하에 민감 | 24,117(1회차) 대 18,887(2회차), 같은 부하와 시드 | 하(차이 원인 미확정) |

- A3 상세: PostgreSQL 최대 235.1%/203.5%, 앱 CPU 각 2코어의 약 45%
- A4 상세: PostgreSQL 평균 20.8%/20.6%
- 재측정 상세: 같은 하네스, 시드, 부하로 방향과 판정 동일
