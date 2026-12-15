# EXP-165: catalog cache single-flight

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `30/s`, VU `24`, S/P `S1/P2`

- 상태: ✓ 완료, 단일 호스트
- 날짜: 2026-12-08
- 관련: [#1176](https://github.com/Neo1228/ATLAS/issues/1176), [EXP-161](EXP-161-catalog-search-redis-cache.md), [ADR-0160](../02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md)

**결론: TTL 2초는 broad search 11초보다 짧아 cache-on p95 7.4초, drop 158건을 만들었. TTL 30초에서 p95 16.4ms, drop 1건으로 회복했. single-flight leader 13건과 fallback 7건으로 miss 75건의 DB 중복을 줄였고, 기본 TTL을 30초로 올렸.**

## 질문

- 같은 cache key의 cold miss/만료에서 두 replica가 DB를 중복 실행하는가
- single-flight lease와 TTL jitter가 miss 폭주를 줄이는가
- Redis 오류가 검색 실패로 번지지 않는가
- TTL 2초가 broad search 11초와 함께 쓸 수 있는 값인가

## 변경

- `CatalogReadCache.getOrLoad`: find→loader→put 기본 구현
- `RedisCatalogReadCache`: Redis `SET NX PX 2s` lease, 20ms 간격 6회 follower 대기, fallback
- TTL jitter: 기본 TTL의 0~20% 추가
- Redis 오류 1초 circuit: `version`/`find`/`put`/lock skip, DB fallback
- metric: `atlas_catalog_read_cache_singleflight_leader|wait|fallback_total`
- 기본 TTL `PT2S` → `PT30S`

## 조건

| 항목 | 값 |
|---|---|
| dataset | 200 seller × 500 product, SKU 2개씩 |
| app | 2대, nginx 1대, PostgreSQL 1대, Redis 1대 |
| pool | app당 `ATLAS_DB_POOL_MAX=20` |
| load shedding | 두 arm 모두 비활성 |
| query | 8개, 30 rps, 30초 |
| offered | `30 × 30 = 900` |
| warm | 각 query 4회, edge 경유 |
| TTL arm | `PT2S`, `PT30S` |
| cache off | adapter 미생성 |

## 산식

```text
completion = completed / 900
drop_ratio = dropped / (completed + dropped)
L = 30 × p95_s
DB duplicate reduction = 1 - (leader + fallback) / miss
```

## 결과

| arm | completed | rps | p50 ms | p95 ms | p99 ms | dropped | error |
|---|---:|---:|---:|---:|---:|---:|---:|
| cache off | 305 | 10.2 | 63.9 | 10,520.4 | 11,886.5 | 579 | 0 |
| cache on TTL 2s | 743 | 24.8 | 7.6 | 7,384.2 | 9,810.3 | 158 | 0 |
| cache on TTL 30s | 897 | 29.9 | 6.9 | 16.4 | 33.7 | 1 | 0 |

| 계산 | TTL 2s | TTL 30s |
|---|---:|---:|
| completion | 82.6% | 99.7% |
| drop ratio | 17.5% | 0.1% |
| `L` | 221.5 | 0.49 |

- TTL 2s는 broad query 11초보다 미만; 만료 뒤 miss가 다시 11초 query를 타서 p95 7.4초가 기록
- TTL 30s는 30초 창 안에서 cache가 유지돼 p95 16.4ms, drop 1건
- cache off는 같은 30 rps를 처리0건

## single-flight

TTL 30초 arm의 누적 metric:

| metric | app-a | app-b | 합계 |
|---|---:|---:|---:|
| hit | 451 | 460 | 911 |
| miss | 65 | 10 | 75 |
| leader | 8 | 5 | 13 |
| wait | 42 | 0 | 42 |
| fallback | 7 | 0 | 7 |
| error | 0 | 0 | 0 |

- miss 75건 중 leader 13건, fallback 7건; follower 55건은 leader가 채운 cache 조회
- 중복 loader 감소 추정: `1 - (13 + 7) / 75 = 73.3%`
- lock TTL 2초가 broad query 11초보다 짧아 fallback 7건이 잔존; single-flight는 느린 loader를 완전히 합치지 0건
- TTL 2초 arm은 lock 만료와 cache 만료가 겹쳐 single-flight 이득이 미미
- Redis error 0건, 검색 5xx 0건

## GUI

### TTL 30초 search p95

![TTL 30s search p95](../../load-tests/evidence/exp165/artifacts/search-p95-ttl30.png)

- 13:08:15~13:09:15, p95 0.02초 이하
- drop 1건

### TTL 2초 search p95

![TTL 2s search p95](../../load-tests/evidence/exp165/artifacts/search-p95-ttl2s.png)

- 13:11:06~13:11:21, p95 7~8초
- broad query 재실행과 cache 만료가 겹친 구간

### cache hit / miss

![Cache hit and miss](../../load-tests/evidence/exp165/artifacts/cache-hit-miss.png)

- TTL 30초 run의 hit 우세, error 0
- panel UID `atlas-catalog-cache-local`, Grafana image renderer

### single-flight leader / wait / fallback

![Single-flight leaders and fallback](../../load-tests/evidence/exp165/artifacts/singleflight.png)

- TTL 30초 run, leader 13건, wait 42건, fallback 7건
- error 0, panel 5

## 해석

- cache TTL은 "짧을수록 안전"이 미해당; loader 시간보다 짧으면 cache가 사실상 miss path를 반복
- version invalidation이 write 정확성을 맡으므로 TTL은 staleness 상한; 기본 30초는 이 dataset의 broad query 11초보다 길
- single-flight는 fast loader에서 효과가 크고, slow loader에서는 lock TTL과 follower 대기 시간의 trade-off
- 두 replica가 같은 Redis key를 공유하므로 global lock 필요; local lock만으로는 replica 간 중복 차단 0건
- Redis 장애 시 circuit은 1초 동안 Redis 호출을 건너뛰고 DB fallback; 검색 실패 0건

## 테스트

- `RedisCatalogReadCacheTest` 3건
  - leader 1회 loader, `setex` 1회
  - follower wait 6회 뒤 fallback
  - Redis error 1회 뒤 circuit skip, loader 2회
- `ProductSearchCacheTest` 2건
  - 반복 검색이 product query 1회
  - write invalidation version 1회

## 한계

- 단일 host, app 2대, n=1 arm
- TTL 60초 cache-on(EXP-161)과 TTL 30초를 같은 조건으로 반복하지 않았
- single-flight metric은 warm 요청을 포함
- lock TTL 2초는 broad 11초 loader보다 미만; 더 긴 lock은 follower 대기 p95를 올린
- Redis failover 중 single-flight 동작은 EXP-163 범위
- cache는 search read path만 다룬; 결제·재고 정합성과 무관하

## 산출물

| 파일 | sha256 |
|---|---|
| `cache-off.json` | `adae497909902fff92ee8eef6f7d57326964b9a474ae56b0e8002e6b5bcec3b6` |
| `cache-on.json` | `7ef7e77f070b5505ebb4dde7caf25d3b9a5876a830fab3b56e94d2ba9d72c578` |
| `cache-on-ttl2s.json` | `46334db6a246a0252f87c6d3fd0456acf042e11d352b0b9f127248b485fada25` |
| `cache-off.log` | `22008d0c31f5d979bed7e6277f724495234531ac85b472bc2f43a9e38aca11c4` |
| `cache-on.log` | `b5c0c0340a1167e3bc8289b7ce67f6a34fb7ed397e0f58d58e22324a7688f79d` |
| `cache-on-ttl2s.log` | `277535726caf051a14fe8d481a7e7f271dddad8987a7c3622ee2a03356bd1008` |
| `search-p95-ttl30.png` | `c9690c05ee0ead90871d539a111e7ed19dd6d3d45c5ba5c6f4d0b2e223d9edcb` |
| `search-p95-ttl2s.png` | `dd3953f8de5dd743227971443a9cab0376230b23472e3c01dc69a349da164703` |
| `cache-hit-miss.png` | `b4d37efcd81128edf1e7942995f4bffac433d7ecca88bbadc576eb5bb606b507` |
| `singleflight.png` | `b614445e6606f864d3d33e8df2d3117bc8cb92ffe5931bf75f41aa3f0c7e0df8` |

경로: `load-tests/evidence/exp165/artifacts/`

- 원자료 `cache-off.log`, `cache-on.log`, `cache-on-ttl2s.log`는 실험 산출물 기준으로 저장소에서 제거, sha256은 이력 보존용

## 재현

```sh
LOAD_OUT=load-tests/evidence/exp165/artifacts \
LOAD_RATE=30 LOAD_DURATION=30s KEEP_STACK=1 \
  bash load-tests/run-catalog-cache.sh
```

- TTL arm은 compose env `ATLAS_CATALOG_CACHE_TTL=PT2S|PT30S`로 변경
- cache off arm은 `ATLAS_CATALOG_CACHE_ENABLED=false`
