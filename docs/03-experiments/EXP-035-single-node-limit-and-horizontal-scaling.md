# EXP-035: 단일 노드 한계와 분산 확장 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `5/10/20 it/s (30/60/120 HTTP RPS)`, VU `48→192`, S/P `-`

> **원자료 보관 정책:** 이 문서의 표 = 측정 결과의 정본
>
> - k6 summary/EXPLAIN JSON 등 원자료: 재현 시 로컬 재생성, 저장소 미커밋(용량·노이즈)

**추적 이슈:** [#342](https://github.com/Neo1228/ATLAS/issues/342)

**상태:** Measured — 로컬 2 vCPU 노드 한계와 replica 확장 결과 기록, 프로덕션 SLA 범위 외

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 5/10/20 it/s (30/60/120 HTTP RPS) |
| VU/thread | 48→192 |
| duration | - |
| dataset | 200 sellers; 100k products; 200k SKUs |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | single host; DB saturates at 20 it/s |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적

- EXP-033: 원격 4 vCPU 러너의 체크아웃 흐름 상한 **130.25 HTTP RPS**, 드롭 0.49%
- 미해결 질문 3건
  - 병목 위치: **애플리케이션 CPU**, **JDBC pool**, **PostgreSQL**
  - 노드 포화 시 선행 지표
  - 앱 증설 시 개선 여부와 DB 재병목 여부

## 왜 이 순서인가

- **단일 노드 우선**: 분산 선측정 시 병목 귀속 불가
- **DB 고정, 앱만 증설**: 동시 증설 시 원인 귀속 불가, application replica 수만 변경
- **per-container 스펙 고정**: 단일 노드 앱 2 vCPU / 2 GiB, 분산 replica 동일
- **로컬 자원 일부만 사용**: 11 CPU / 18 GiB 전체 사용 시 개발 장비 설명으로 전락

기각한 대안:

| 대안 | 기각 이유 |
| --- | --- |
| 로컬 맥 전체 자원 사용 | 재현 불가. 다른 장비, 다른 날의 결과와 비교 불가 |
| Redis 캐시 먼저 | EXP-032 필요성 근거 부족, 인프라 선도입 시 원인 은폐 |
| Kafka/외부 큐 먼저 | DB claim 병목 측정 부재 |
| DB read replica 먼저 | 읽기 병목 증거 부재, replica lag 실패 모드 추가 |
| Hikari pool 확대 | DB 병목 시 대기 이동, 처리량 불변 |

## 측정 환경

| 항목 | 값 |
| --- | --- |
| 호스트 | Apple Silicon 11 CPU / 18 GiB, 의도적으로 일부만 사용 |
| 애플리케이션 | `cpus: 2.0`, `mem_limit: 2g`, Tomcat max threads 64 |
| PostgreSQL | `postgres:18.6` / `cpus: 2.0` / `mem_limit: 2g` / `max_connections=60` / `shared_buffers=256MB` |
| 분산 단계 | 동일 스펙 replica 3개 + nginx round-robin, PostgreSQL은 그대로 |
| 관측 | Prometheus 5 s, target별 `instance_name`, Grafana 12.1.1 + image renderer |
| 데이터셋 | seller 200/product 100000/SKU 200000/ONLINE_STORE 100000 |
| 시드 | `load-tests/seed-catalog-read.sql` (stack 재생성마다 1회) |
| 시나리오 | `load-tests/catalog-read-capacity.js` — 1 iteration = 6 GET |

- 1 iteration = 공개 GET 6개
  - 전역 첫 페이지, 두 번째 페이지(cursor), 가격 범위 필터
  - `needle` 검색, `broad` 검색, 상품 상세
- **HTTP RPS = iteration rate × 6**

## 결과

원자료: `results/exp-035/exp-035-summary.json`

- 패널 캡처: 각 실행 디렉터리 `manifest.json`(window, 크기, SHA-256) 추적

### 단일 노드 (2 vCPU / 2 GiB 앱 1대)

| Offered it/s | HTTP RPS | 완료/계획 | 드롭 | p95 / max (ms) | App CPU mean/peak | PG CPU mean/peak | Hikari pending | PG backends |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 5 | 30 | 601/601 | 0 (0.0%) | 77 / 200 | 21 / 66% | 82 / 88% | 0 | 12 |
| 10 | 60 | 1200/1201 | 1 (0.1%) | 72 / 381 | 26 / 65% | 155 / 164% | 0 | 12 |
| 20 | 120 | 1144/2400 | 1256 (52.3%) | 1820 / 3792 | 43 / 127% | 201 / 207% | 57 | 12 |

- 10 → 20 it/s 구간
- p95: 72 → 1820 ms, **25배** 악화
- 드롭: 계획의 52%
- 앱 CPU: 평균 43%(2코어 중)로 여유
- PostgreSQL CPU: 200%(= 2코어 한계) 도달
- Hikari pending 57: 앱의 DB 연결 대기
- 결론: 단일 노드 첫 병목 = **PostgreSQL**, 앱 CPU 아님
- pool 확대 시: 대기 위치만 이동, 처리량 불변

### 분산 (동일 스펙 replica × 3 + nginx)

| Offered it/s | HTTP RPS | 완료/계획 | 드롭 | p95 / max (ms) | App CPU (max replica mean) | PG CPU mean/peak | Hikari pending | PG backends |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 5 | 30 | 599/601 | 2 (0.3%) | 82 / 699 | 15% | 86 / 93% | 0 | 32 |
| 10 | 60 | 1115/1201 | 86 (7.2%) | 1398 / 2434 | 26% | 200 / 202% | 8 | 32 |
| 20 | 120 | 1098/2401 | 1303 (54.3%) | 2437 / 4552 | 30% | 199 / 201% | 30 | 32 |

- replica 3배에도 10 it/s 처리량 감소: 1200 → 1115 완료
- p95: 72 → 1398 ms 악화
- PostgreSQL: 이미 200% 도달, 앱 CPU 26% 유휴
- PostgreSQL backend: 12 → 32, DB 미확장으로 동일 2코어 경쟁 심화

### 단일 vs 분산 비교

| Offered it/s | 완료(단일/분산) | p95 ms(단일/분산) | PG CPU(단일/분산) |
| ---: | ---: | ---: | ---: |
| 5 | 601 / 599 | 77 / 82 | 82% / 86% |
| 10 | 1200 / 1115 | 72 / 1398 | 155% / 200% |
| 20 | 1144 / 1098 | 1820 / 2437 | 201% / 199% |

- **결론**: application replica 증설만으로 개선 부재
- 확장 단위: **PostgreSQL**, 앱 증설은 DB 경쟁 심화
- 핵심: "무엇을 늘릴지 먼저 측정"

## 왜 분산이 더 느렸는가

- 세 요인 모두 측정으로 확인

1. **DB 포화**: 단일 노드 PG CPU 200%(2코어 상한), replica 증설에도 총 DB 용량 불변
2. **연결 경쟁 증가**: backend 12 → 32, replica별 Hikari pool이 `max_connections=60` 예산 분할
3. **백그라운드 작업 중복**
   - `@Scheduled` expiry sweep의 replica별 실행
   - `expiry_runs` 분산 r10 174 / r20 162 감소 = scheduler thread 지연 신호

- 3번: 분산 환경 필수 설계 문제
- 현재 구조: **다중 인스턴스 백그라운드 작업 중복 실행**
- 완화: DB 기반 lease 일부 적용, 전체 sweep 미적용

## 재현

```bash
# 단일 노드
docker compose -f compose.yaml -f 로컬 산출물/compose.capacity-node.yaml \
  --profile observability --profile loadtest build application
LOAD_COMPOSE_FILES="compose.yaml 로컬 산출물/compose.capacity-node.yaml" \
LOAD_STACK_SERVICES="application postgres-exporter prometheus grafana grafana-image-renderer" \
LOAD_WORKLOAD=reads LOAD_PROBE_MODE=matrix LOAD_RATES="5 4;10 8;20 16" \
LOAD_RUN_PREFIX=exp035single GRAFANA_CAPTURE=1 \
bash load-tests/run-exp033-capacity-matrix.sh

# 단일 → 분산 전체 비교
# 구 run-exp035-single-to-distributed.sh와 compose.capacity-*.yaml은 저장소에서 제거됨.
# 현재 재현은 run-exp033-capacity-matrix.sh로 단일 노드만 가능하며, 분산 비교는 외부 산출물 필요.
```

## 해석 규칙과 한계

- 드롭 0이 아닌 지점: **용량 상한 명칭 미사용**, "이 rate에서 지연 붕괴 시작"으로만 기록
- `rate()` 기반 값: 최소 2회 scrape 필요, 캡처 window = 부하 구간 + 직전 60초
- 컨테이너 CPU: 5초 간격 `docker stats` 샘플, 순간 최대 미반영, 200% = 2코어 상한
- **시드 타이밍**: 초기 실행 시드(약 70만 행)가 첫 rate 지표 window에 포함 → 첫 행 오염. 최종 측정은 stack 생성 직후·부하 시작 전 시드, 카탈로그 공백 시 실패 판정
- 결과: 로컬 단일 호스트·고정 스펙 비교, 프로덕션 토폴로지/SLA 범위 외
- 로컬 호스트: 타 프로세스와 자원 공유, cgroup 제한으로 영향 축소·완전 제거 미달

## 후속 작업

1. **PostgreSQL 병목의 쿼리 단위 분해**
   - `product_listing` keyword predicate(`position(... in lower(name))`): 정렬 index 사용, **전체 100k 행 스캔**
   - 실측 계획 409 ms, trigram index 사용에도 플래너의 정렬 index 선택
   - 별도 이슈 분리
2. **다중 인스턴스 백그라운드 작업 조정**: replica별 expiry sweep → lease/leader election 정리
3. **DB 읽기 확장 검토**: read replica 또는 connection multiplexing 근거 확보
   - 단, 1번(쿼리 형태) 선행 수정이 비용 대비 효과 우위
