# EXP-161: catalog search Redis read cache

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `30/s`, VU `24`, S/P `S1/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

## 질문

- 공개 상품 검색의 반복 질의를 Redis cache로 줄이면 같은 offered rate에서 완료량과 p95가 개선되는가
- 다중 replica에서 공유 cache와 write invalidation이 맞물릴 때 stale 응답 위험은 얼마인가
- Redis 장애가 검색 실패로 번지지 않는가

## 배경과 대안

| 대안 | 장점 | 한계 | 판단 |
|---|---|---|---|
| cache 미사용 | 일관성 즉시 | 100k 상품의 broad 검색이 매 요청 PostgreSQL ranking을 반복 | 기준 arm |
| local Caffeine | Redis hop 0건 | replica별 cache가 달라 invalidation broadcast가 필요하고, replica마다 cold miss | 보류 |
| Redis read-through | replica가 같은 version/key를 공유 | Redis hop, 직렬화 비용, Redis 장애 경로 | 채택 |

검색 결과는 목록 read model과 같이 짧은 staleness를 허용한다. 상품·SKU 변경은 catalog version을 올려 이후 요청이 새 key를 보게 한다. 기존 key는 TTL로 회수한다.

## 설계

- `atlas-catalog`는 `CatalogReadCache` port만 소유; Redis, Jackson, transaction synchronization은 `atlas-application` adapter 담당
- cache key는 `catalog:search:v1:<version>:<base64 query>:<minPrice>:<maxPrice>:<limit>`
- write는 `afterCommit`에서 version 증가; rollback이면 version 증가 0건
- Redis 오류는 `find` miss로 처리; 검색은 DB로 fallback하고 `atlas_catalog_read_cache_error_total` 기록
- TTL은 실험 `PT60S`, 애플리케이션 기본값 `PT30S`; cold miss와 hit 차이 분리를 위해 실험은 긴 TTL 사용
- cache hit/miss/error/invalidate는 Micrometer counter로 노출

## 측정 조건

- 데이터: 200 seller x 500 product, SKU 2개씩; `seed.txt`의 `200|100000|200000|100000`
- 앱 2대, nginx 1대, PostgreSQL 1대, Redis 1대; 두 앱 모두 `ATLAS_DB_POOL_MAX=20`
- load shedding은 두 arm 모두 비활성; cache 효과만 측정
- query 8개, 30 rps, 30초; offered = 30 x 30 = 900 requests
- cache-on은 각 query 4회 warm 뒤 시작; TTL 60초
- cache-off는 같은 DB, 같은 앱 수, 같은 query mix; cache adapter 미생성

## 트래픽 모델

- offered = 30 rps x 30 s = 900 requests
- unique query = 8; cache-on 이론 상한 hit ratio = `1 - 8/900 = 99.1%`
- 실제 hit ratio = `(378 + 386) / (378 + 386 + 75 + 69) = 84.1%`; 차이는 warm 요청, replica별 key 분배, TTL 만료
- cache-off 처리량 = `296 / 30 = 9.9 rps`; offered 30 rps 중 k6 drop 587건
- Little's law `L = λW`: 30 rps, p95 16.3 ms일 때 in-flight 약 0.49; p95 11.0 s면 약 330으로 24 VU 상한 초과

## 결과

| 지표 | cache off | cache on | 차이 |
|---|---:|---:|---:|
| 완료 요청 | 296 | 901 | +605 |
| 완료 rps | 9.9 | 30.0 | +20.1 |
| p50 | 34.6 ms | 7.2 ms | -27.4 ms |
| p95 | 11,013.9 ms | 16.3 ms | -10,997.6 ms |
| p99 | 12,204.8 ms | 26.4 ms | -12,178.4 ms |
| error rate | 0 | 0 | 0 |
| dropped | 587 | 0 | -587 |
| cache hit | - | 764 | - |
| cache miss | - | 144 | - |
| cache hit ratio | - | 84.1% | - |

`cache on` 완료 901건(offered 900 + 창 경계 warm 1건); `cache off` 완료 296건, k6 drop 587건; 두 arm HTTP error 0; 느린 완료의 drop이며 5xx 0건

## GUI 근거

### search p95

![Search p95 by edge](../../load-tests/evidence/exp161/artifacts/search-p95.png)

- cache-on 구간 12:30~12:32, p95 1초 미만
- cache-off 구간 12:33 이후, p95 7~11초
- 같은 panel, 같은 Prometheus datasource, 같은 edge 요청

### cache hit / miss

![Cache hit and miss](../../load-tests/evidence/exp161/artifacts/cache-hit-miss.png)

- cache-on 구간의 hit 11~15 req/s, miss 1~2 req/s
- error line 0
- panel UID `atlas-catalog-cache-local`, Grafana image renderer 생성

## 해석

- 이 workload에서 Redis cache는 완료량 3.0배, p95 약 675배 감소; broad query ranking 비용이 cache hit에서 제거된 결과
- cache의 cold miss 제거 0건; 첫 요청과 TTL 만료 뒤 요청은 여전히 DB ranking; cache-off의 p95 11초는 cache-on hit path와 별개
- cache-on p95 16.3 ms; Redis hop과 JSON 역직렬화 비용은 이 workload 병목 0건
- write invalidation은 version key 1개 증가 방식; write가 많은 seller catalog에서는 version bump 빈도 상승으로 hit ratio 하락 가능; TTL과 key version 정책 재측정 대상

## 한계

- 단일 host, 단일 PostgreSQL, 단일 Redis; network partition과 Redis failover는 실험 범위 밖
- 100k synthetic product, 고정 query 8개; 실제 query 분포와 long tail은 다름
- TTL 60초는 실험 설정; 기본 30초에서는 hit ratio 하락, DB 부하 상승
- write traffic과 invalidation storm 동시 부하 0건; version bump 경쟁은 별도 실험 대상
- cache-off 11초 p95는 broad ranking query 비용; 검색 SQL 최적화와 cache는 대체가 아닌 보완

## 산출물

| 파일 | sha256 |
|---|---|
| `cache-on.json` | `916fb35bdb4cd5e6ba846223c53a7d96137771875a9748714038209d3517f705` |
| `cache-off.json` | `f030660c13570bec28355ff060b6f5d9f6c0a0c24ac3786acb99e76f7491ce74` |
| `cache-on.log` | `d772b16776051d0c9ff0ec3fdd7d5954fbfb395b7e72b87741bca4cfa35792d9` |
| `cache-off.log` | `2e46c4edd7ab5e00e145cd3dfb3ae985e0f8572adc7a9464c3f18179084153f2` |
| `cache-hit-miss.png` | `c10e74d1d2b745073d1d0fe34cc9829b882cde777e7d7e6c2d782ee4174d814e` |
| `search-p95.png` | `d1a4d37922c01d55db63deff0e4b3522c21bfbbaeecf268359ed724bcf47abde` |
| `cache-hit-range.json` | `3386509ce769448c4233b5a6c8df1895663e085fe996c1129b9ba6382a60afd7` |
| `cache-miss-range.json` | `7fbea5acaee0bff716ce4bf878b09767dee00f2aacaf703e3da8adb0aa5b1d83` |
| `seed.txt` | `52e3d465874bfc0ff394ac996987953599d9f87b291d1434f7f7d39aaaf7c0e1` |

- 원자료 `cache-on.log`, `cache-off.log`는 실험 산출물 기준으로 저장소에서 제거, sha256은 이력 보존용

## 재현

```sh
LOAD_RATE=30 LOAD_DURATION=30s KEEP_STACK=1 \
  bash load-tests/run-catalog-cache.sh
```

`run-catalog-cache.sh`는 measure-lock을 잡고, 100k catalog를 seed하고, cache-off와 cache-on arm을 순서대로 실행한다. Grafana capture는 stack을 유지한 상태에서 `load-tests/evidence/render-panel.sh`로 만든다.
