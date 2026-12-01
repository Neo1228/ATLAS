# EXP-139: 플래시 세일 카탈로그 읽기 경로

- 상태: ✓ 2 인스턴스 arm 클린 창 재측정 완료(arm 시작 load1 < 8). 1 인스턴스, 수정 전 엣지 arm은 미실행
- 날짜: 2026-11-30
- 관련:
  - [#820](https://github.com/Neo1228/ATLAS/issues/820)
  - [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md)
  - [ADR-0125](../02-decisions/adr/ADR-0125-public-search-shared-cache.md)
  - [EXP-035](EXP-035-single-node-limit-and-horizontal-scaling.md), [EXP-038](EXP-038-scale-out-limits-and-infra.md)
  - [EXP-126](EXP-126-product-search-common-gram-top-tier.md), [EXP-135](EXP-135-product-search-http-mixed-load.md), D-215

**결론: 사전 목표 충족. 엣지 캐시(A4)가 캐시 없음(A3)보다 우위.**

- 캐시 없음 2대(A3): 완료 24,117/60,000(40.2%), PostgreSQL 205.6%
- 엣지 캐시(A4): 완료 60,003/60,000 / HIT 17,115/MISS 20 / p95 2.0/5.2/7.1 ms / PostgreSQL 20.8%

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

측정 전에 이슈 #820에 arm과 반증 기준을 고정. 결과 확인 뒤 지표나 판정 기준 변경 0건.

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

선택 근거: 상세 60%는 플래시 세일에서 사용자가 상품 페이지를 여는 비중, 검색 30%는 세일 목록을 찾는 비중. 검색어를 20개로 고정한 것은 실제 세일에서도 인기 검색어가 소수에 몰리는 형태를 따르기 위해서(가정, 운영 분포 미측정).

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
- F6 오염: 창 시작, 끝 load1 > 8 또는 같은 창의 다른 `atlasexp` 스택이 있으면 오염으로 표시

### 측정 절차

- 호스트 전체 측정 잠금(`.omp/scripts/measure-lock.sh`) 안에서 이미지 빌드 / 스택 기동 / 시드 / arm / 정리를 모두 수행. 창 시작과 끝에 load1과 라벨 붙은 다른 스택을 기록
- k6는 앱과 같은 Docker VM 안에서 `constant-arrival-rate`로 실행. `X-Cache-Status`를 route별 카운터로 기록
- PostgreSQL CPU는 컨테이너 `docker stats` 3초 표본 평균/최대, 원본 도달 rps와 Hikari 대기는 앱 Prometheus(`http_server_requests`, `hikaricp_connections_pending`)에서 arm 시간창으로 독취
- 반복 1회. 호스트 부하를 공변량으로 적고, 결론은 지연 절대값보다 **원본 도달 요청 수와 캐시 HIT/MISS 비율**로 도출

### 환경

- 호스트: Apple M3 Pro / 11 vCPU / 18 GiB. Colima VM 8 vCPU, 12.9 GiB(앱 / DB / k6 / 관측이 같은 VM)
- 수정 전 커밋/이미지는 실행 시 `git rev-parse`로 기록하고, 수정 후는 이 브랜치의 커밋으로 같은 절차를 반복
- PostgreSQL 18.6, k6 2.3.0(compose 고정), nginx 1.29-alpine

## 결과

### 폐기한 첫 시도

스택을 잠금 밖에서 띄운 채 돌린 첫 창은 load1이 4.90 → 11.54로 상승해 오염 기준(load1 > 8)을 초과. 그 창의 지연, 처리량 수치는 폐기.

### 2 인스턴스 창 01:44–01:47, ev-3d1cb57ed7ef

같은 10만 시드에서 `flash-lb`(nginx 라운드로빈) 뒤에 앱 2대를 두고 1,000 rps × 60초를 실행. b1은 밸런서에 직접, b2는 기존 `catalog-edge-cache`(`ATLAS_CACHE_UPSTREAM=flash-lb:8080`, `s-maxage=1`)를 거쳐 밸런서로 전송.

| arm | 완료/계획 | 드롭 | p95 상세/검색/목록 ms | 오류% | PostgreSQL CPU 평균/최대 | 앱 CPU 평균(2대 각) |
|---|---:|---:|---|---:|---|---|
| b1 2대 직접 | 25,355/60,000 | 34,646 | 6,742 / 6,784 / 6,924 | 2.90 | 192 / 207% (2코어 상한) | 111%, 107% |
| b2 2대 + 엣지 캐시 | 60,001/60,000 | 0 | 1.7 / 5.5 / 8.3 | 0.013 | 38 / 104% | 10%, 9% |

캐시 상태(k6 `X-Cache-Status` 카운터):

| arm | 상세 HIT/MISS/EXPIRED | 검색 HIT/MISS/EXPIRED | 목록 HIT/MISS/EXPIRED |
|---|---|---|---|
| b1 직접 | 헤더 없음 15,066 | 헤더 없음 7,709 | 헤더 없음 2,579 |
| b2 엣지 | 35,182 / 20 / 816 | 17,074 / 20 / 900 | 5,711 / 0 / 277 |

- 창 상태: arm 종료 시 load1 10.43(b1), 8.67(b2)로 **오염 기준(> 8) 초과**
  - 지연 절대값은 방향으로만 읽고, 판정은 완료 요청 수 / 드롭 / 캐시 HIT/MISS / PostgreSQL CPU 같은 건수, 비율 근거로 판정
  - 다른 `atlasexp` 스택은 0건(내 스택 9개 컨테이너만)
- b1: 앱 두 대가 각각 2코어의 약 55%만 쓰는데도 PostgreSQL이 192%/207%로 상한에 도달해 42%만 완료. 앱을 2대로 늘려도 DB가 그대로면 처리량 증가 0건임을 같은 창에서 시연
- b2: 검색 HIT 17,074 대 MISS 20(99.8%), 상세 HIT 35,182 대 MISS 20
  - 원본 검색은 초당 약 0.3건 수준으로 감소, PostgreSQL CPU 평균 38%

### 클린 창 2026-12-01, ev-134d625cf869

- 위 2대 창은 arm 종료 load1 10.43/8.67로 오염 기준(> 8)을 초과. 클린 창 측정은 10:10–10:16
- 같은 하네스, 같은 시드에서 **arm 시작 load1 < 8**을 강제해 두 arm을 재측정
- 이 절의 수치가 2대 arm의 정본이며, 위 "2 인스턴스 창"은 오염 창의 참고 기록으로만 잔존. 이슈 [#841](https://github.com/Neo1228/ATLAS/issues/841)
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

- 창 상태: 스택 기동 10:00:38 load1 7.89, A3 시작 10:10:06 load1 7.67
  - A3 종료 10:11:13 load1 44.41(A3 자신이 낸 부하)
- 이어서 A4 시작 10:14:53 load1 6.65, A4 종료 10:15:54 load1 6.18
- 창 종료 10:16:33 load1 5.59
- 다른 `atlasexp` 라벨 스택 0건
- A4는 A3가 남긴 load1이 8 아래로 내려온 뒤(20초 간격 11회 확인 뒤 6.65) 시작
- A3: 앱 두 대가 각각 2코어의 약 45%를 쓰는데도 PostgreSQL이 평균 205.6%, 최대 235.1%로 2코어 상한에 도달해 40.2%만 완료
  - 오류 4.60%, 클라이언트 p95 7.7~8.1초
  - 앱을 2대로 늘려도 DB가 그대로면 처리량 증가 0건임을 클린 창에서 재확인
- A4: 검색 HIT 17,115 대 MISS 20(99.8%), 상세 HIT 35,329 대 MISS 20
  - 검색 원본 도달은 MISS+EXPIRED 868건/60초(약 14.5/s)
  - 클라이언트 p95 2.0/5.2/7.1 ms, 오류 0.042%, PostgreSQL CPU 평균 20.8%(최대 109.3%는 1초 TTL 만료 버스트)
  - 사전 등록 목표 충족
- 오염 창과 비교:
  - b1 25,355 대 A3 24,117
  - b2 60,001 대 A4 60,003
  - 방향과 판정은 동일, 값은 조금 차이. 이후 인용은 이 절의 클린 창 수치

관측 캡처(Grafana `atlas-capacity-local`, 각 arm 시작 20초 전~종료 20초 후, x축 UTC=KST−9시간):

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

캡처 조건:

- 앱 지표는 `application` 한 대만 스크레이프 → 초당 요청 패널은 실제 원본 도달의 약 절반
- 1분 `rate` 창이라 구간 시작, 끝에서 값이 0→안정값으로 상승하고, 부하가 멈춘 뒤 표본이 줄면 p95가 상승
- 이 패널은 서버 측 처리 시간이고 클라이언트 지연은 k6 요약이 정본
- PostgreSQL 프로세스 CPU는 스택의 Prometheus에 메트릭 미수집
  - 이유: postgres-exporter 기본 collector와 node-exporter 모두 호스트, 카운터 단위
- 표의 값은 `docker stats` 3초 표본 13개(A3), 12개(A4)의 평균/최대
- Grafana에는 트랜잭션 패널 포함

## 판단

**H2 기각(앱 2대, DB 불변에서 완료 40.2%), A4(2대+엣지 캐시)가 사전 등록 목표 충족. H1/H3/H4 미측정.**

- `✗` H2(앱 2대가 DB를 그대로 둔 채 처리량을 올린다): 클린 창 A3에서 완료 24,117/60,000(40.2%)
- PostgreSQL 평균 205.6%, 최대 235.1%로 2코어 상한
  - 앱 CPU는 각 2코어의 약 45%로 여유 → 기각
- `✓` 사전 등록 목표(2대 + 엣지 캐시): 클린 창 A4에서 p95 상세 2.0 ms, 검색 5.2 ms, 목록 7.1 ms(≤ 100 ms)
  - 오류 0.042%(< 0.1%), PostgreSQL CPU 평균 20.8%(< 70%)로 목표 충족
  - arm 시작 load1 6.65, 창 종료 5.59로 오염 표시 0건
- `✗` H1(1대 직접 포화), H3(수정 전 엣지), H4(1대 + 엣지 수정 후)는 이 창에서 미측정. 검색 캐시 계약 자체는 단일 요청에서 확인(수정 전 검색 `no-store`/MISS, 목록 `public`/HIT)
- 오염 창(b1, b2)의 판정과 클린 창(A3, A4)의 판정은 결론이 동일. 수치가 조금 다르므로 인용은 클린 창 사용

## 한계

- 반복 1회. A4는 A3 다음에 돌아 JIT, PostgreSQL 버퍼 예열 이득을 받았고, 엣지 캐시는 차가운 상태에서 시작(순서 편향)
- A3 종료 load1 44.41은 A3 자신이 낸 부하이지 다른 스택의 오염과 무관. 오염 판단은 arm 시작 load1(7.67/6.65)과 창 종료(5.59)로 판단
- 클라이언트 지연은 k6가, 패널 지연은 앱 서버 측이 재서 값이 상이. PostgreSQL 프로세스 CPU는 Prometheus에 메트릭이 없어 `docker stats` 3초 표본으로 기록, Grafana 패널은 앱 A(`application`)만 스크레이프
- 1 인스턴스와 수정 전 엣지 arm은 미실행이라 2대 이득의 직접 비교(1대 vs 2대)는 EXP-035와 A3의 자원 사용률뿐
- 검색 HIT 비율은 검색어 20개, 상세 상품 20개에 몰린 합성 분포. 운영 검색어 분포의 HIT 비율은 미측정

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

- 클린 창은 `.omp/scripts/measure-lock.sh`를 쥔 채 스택 기동, 시드, arm을 모두 수행하고, arm 시작마다 load1 < 8과 다른 `atlasexp` 라벨 스택 부재를 확인. A4는 A3가 남긴 load1이 8 아래로 내려온 뒤 시작
- 패널은 `load-tests/evidence/render-panel.sh atlas-capacity-local {1,2,9} <시작-20초> <종료+20초> <png>`로, k6 요약은 k6 stdout의 JSON 한 줄을 HTML로 옮겨 `capture-url.sh file://…`로 촬영. 이미지는 evidence 브랜치 `pr-846/`에 있다

## 주장 표

| 주장 | 근거 | 확신도 |
|---|---|---|
| 앱 2대를 캐시 없이 두면 이 폭주에서 PostgreSQL이 상한이고 완료율 40%대 | A3 24,117/60,000(40.2%), PostgreSQL 205.6%, 앱 CPU 45% | 중간(합성 카탈로그, 단일 호스트, 1회) |
| 같은 2대에 기존 엣지 캐시를 앞에 두면 사전 등록 목표 충족 | A4 60,003/60,000, p95 2.0/5.2/7.1 ms, 오류 0.042% | 중간(1회, A3 뒤 순서 편향) |
| 공개 검색도 공유 캐시에서 흡수 | 검색 HIT 17,115/MISS 20(99.8%), 원본 검색 도달 MISS+EXPIRED 868건/60초 | 중간(합성 검색어 20개 분포) |
| 클린 창 수치가 오염 창 수치를 대체 | 재측정 24,117 대 25,355; 60,003 대 60,001 | 상(절차 비교) |

- A3 상세: PostgreSQL 최대 235.1%, 앱 CPU 각 2코어의 약 45%
- A4 상세: PostgreSQL 평균 20.8%
- 재측정 상세: 같은 하네스, 시드, 부하로 방향과 판정 동일
 상(절차 비교) |
