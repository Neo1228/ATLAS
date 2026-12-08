# EXP-037: 작은 단일 노드 한계와 스케일 아웃 해결

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `10/20/40 it/s`, VU `48→192 at 40 it/s`, S/P `-`

> **원자료 보관 정책:** 이 문서의 표 = 측정 결과의 정본
>
> - k6 summary/EXPLAIN JSON 등 원자료: 재현 시 로컬 재생성, 저장소 미커밋(용량·노이즈)

**추적 이슈:** [#346](https://github.com/Neo1228/ATLAS/issues/346)

**상태:** 진행 중, 측정값은 실제 실행 결과만 기록

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 10/20/40 it/s |
| VU/thread | 48→192 at 40 it/s |
| duration | 120s |
| dataset | 2M products; 4M SKUs; 2,000 sellers |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | single host; synthetic 2M catalog |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 왜 다시 시작하는가

- EXP-035 출발점: 앱·DB 각 2 vCPU, 10 it/s(60 HTTP RPS) 드롭 0.1% 통과
- 20 it/s: PostgreSQL의 2코어 포화
- 즉 출발점 자체가 이미 넉넉한 조건
- 목표: **AWS 최소 인스턴스보다 작은** 스펙에서 첫 붕괴 지점 확인

| 항목 | EXP-035 | **EXP-037 (이번)** | AWS 참조 |
| --- | --- | --- | --- |
| 앱 CPU | 2.0 | **1.0** | t4g.small baseline 0.4 vCPU / t4g.medium 2 vCPU |
| 앱 메모리 | 2 GiB | **1 GiB** | t4g.small 2 GiB |
| PG CPU | 2.0 | **1.0** | db.r7g.large 2 vCPU |
| PG 메모리 | 2 GiB | **1 GiB** | db.r7g.large 16 GiB |
| `max_connections` | 60 | **40** | RDS 기본은 메모리 기반 |
| `shared_buffers` | 256MB | **96MB** | RDS 기본 |
| Tomcat 스레드 | 64 | **32** | — |

- AWS `t4g.small`: **2 GiB / baseline 20%/vCPU, 24 credits/h, 최대 576**
- 지속 가능 연산: 0.4 vCPU 수준
- 앱 컨테이너: 1.0 vCPU, t4g.small의 2.5배이자 2 vCPU보다 작은 조건
- 결과: 한계가 먼저 나타나는 조건

## 실험 순서

각 단계는 이전 단계 실패만 근거로 한정

```text
1. Tiny single node  → 어디서 먼저 무너지는가 (지표로 특정)
2. 같은 스펙 유지 + 병목만 제거 → 정말 그것이 원인인가
3. 수직 확장(scale up) → 한계가 얼마나 올라가는가
4. 수평 확장(scale out) → 어디서 다시 무너지는가
5. 추가 인프라(pooler, cache, replica) → 남은 병목을 무엇으로 해결하는가
```

## 측정 환경

| 항목 | 값 |
| --- | --- |
| 호스트 | Apple Silicon, Docker VM 8 CPU / 13.5 GiB |
| 데이터셋 | 아래 "데이터 규모" 참조 |
| 시나리오 | `load-tests/catalog-read-capacity.js` — 1 iteration = 6 공개 GET |
| 관측 | Prometheus 5 s, 인스턴스별 target, Grafana 패널 캡처(window, 크기, SHA-256) |

### 데이터 규모

| 항목 | 값 |
| --- | ---: |
| seller | 2,000 |
| product | 2,000,000 |
| seller_sku | 4,000,000 |
| ONLINE_STORE availability | 2,000,000 |
| 선택도 높은 keyword(`needle`) | 20건 (1/100,000) |

- 시드: `load-tests/seed-catalog-scale.sql`(로컬 전용)
- `batch_rows` 청크 단위 커밋: 트랜잭션당 인덱스 항목 수 제한
- 실패 시: 커밋 완료 청크 유지와 멱등 재시도 보장

실측(이 환경, 컨테이너 기본값):

| 규모 | products | SKUs | 테이블+인덱스 | 소요 |
| --- | ---: | ---: | ---: | ---: |
| 2000 × 1000 | 2000000 | 4000000 | 3133 MB | 351 s |
| 2000 × 2000 | 4000000 | 8000000 | 6247 MB | 971 s |

- `needle` 선택도 1/100,000 유지: 2M 상품에서 정확히 20건
- 해당 라우트: trigram index로 **0.3 ms, heap block 20개**만 판독

## 결과

원자료: `results/exp-037/exp-037-summary.json`

### 단계 1: tiny 단일 노드

조건: 2M 상품 / 4M SKU, 120초, 여정 시나리오(읽기 다수 + 장바구니 6% + checkout)

| Offered it/s | 완료/계획 | 드롭 | p95 (ms) | 측정 실패 | App CPU mean | PG CPU mean |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 10 | 1201/1201 | 0 (0.0%) | 14 | 0.0% | 39% | 9% |
| 20 | 2350/2401 | 51 (2.1%) | 791 | 0.0% | 57% | 12% |
| 40 | 4309/4801 | **492 (10.2%)** | **1706** | 0.0% | 92% | 19% |

- **첫 번째 벽**: 10 → 20 it/s 구간
- p95: 14 → **791 ms(56배)**, 드롭 발생
- 40 it/s: 드롭 10.2%, p95 1706 ms
- 당시 PostgreSQL CPU 19%(거의 유휴), **애플리케이션 CPU 92%**
- 결론: 첫 병목은 DB가 아닌 **1 vCPU 애플리케이션**
- 보조 증거: 40 it/s에서 k6 VU 48 → 192 확장 = 고정 VU 예산으로 도착률 미달

### 단계 2: 앱만 2 vCPU scale up

- 단계 1 지목 병목만 제거
- **PostgreSQL tiny(1 vCPU)** 유지, 앱만 2 vCPU/2 GiB로 상향

| 구성 | Offered it/s | 완료/계획 | 드롭 | p95 (ms) | App CPU | PG CPU |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| tiny (1 vCPU) | 20 | 2350/2401 | 51 (2.1%) | 791 | 57% | 12% |
| **scale up (2 vCPU)** | 20 | 2401/2401 | **0 (0.0%)** | **7** | 58% | 13% |
| tiny (1 vCPU) | 40 | 4309/4801 | 492 (10.2%) | 1706 | 92% | 19% |
| **scale up (2 vCPU)** | 40 | 4778/4801 | **23 (0.5%)** | **76** | 75% | 18% |

- **원인 검증**: 앱 코어 1 → 2
- 20 it/s 드롭: 2.1% → **0%**
- 20 it/s p95: 791 ms → **7 ms(113배 개선)**
- 40 it/s 드롭: 10.2% → 0.5%
- 40 it/s p95: 1706 → 76 ms
- PostgreSQL CPU: 12–19% 불변
- 개선 출처: DB가 아닌 앱 → 단계 1 진단이 **실제 원인**임을 확인
- 반증 논리: 병목 오진 시 동일 부하에서 변화 부재

### 단계 3: scale out replica 3개

- 앱 2 vCPU 1대의 40 it/s 거의 소화 → 동일 스펙 replica 3개를 nginx 뒤에 배치
- PostgreSQL: tiny(1 vCPU) 유지

| 구성 | Offered it/s | 완료/계획 | 드롭 | p95 (ms) | App CPU (평균) | PG CPU |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 2 vCPU × 1 | 40 | 4778/4801 | 23 (0.5%) | 76 | 75% | 18% |
| **2 vCPU × 3** | 40 | 4801/4801 | **0 (0.0%)** | **9** | 41% | 18% |
| **2 vCPU × 3** | 80 | 9601/9601 | **0 (0.0%)** | **8** | 39% | 31% |

- **해결 확인**: replica 3개, 40 it/s p95 76 → 9 ms
- 드롭: 0.5% → 0%
- 80 it/s: 드롭 0%, p95 8 ms 통과
- 처리량 2배 증가 동안 지연은 오히려 감소
- PostgreSQL CPU: 18% → 31% 완만한 상승
- 해석: 앱 계층 병목 시 수평 확장이 병목 제거, DB는 여유 유지

### 전체 단계 요약

| 단계 | 구성 | 40 it/s p95 | 드롭 | 병목 |
| --- | --- | ---: | ---: | --- |
| 1 | tiny 1 vCPU | 1706 ms | 10.2% | **앱 CPU 92%** |
| 2 | 앱 2 vCPU | 76 ms | 0.5% | 앱 CPU 75% (여전히 앱) |
| 3 | 앱 2 vCPU × 3 | **9 ms** | **0%** | 병목 부재 (PG 31%) |

- 각 단계: **이전 단계 관측 병목만** 제거
- 1→2 개선: 앱 코어
- 2→3 개선: replica 수
- PostgreSQL: 세 단계 내내 18–31%, 병목 부재

### 아직 하지 않은 것

| 항목 | 이유 |
| --- | --- |
| PgBouncer 단계 | PostgreSQL 31%, 병목 부재로 연결 다중화 근거 미확보 |
| 160 it/s 이상 | 3 replica 80 it/s 드롭 0, 다음 벽 위치 우선 |
| read replica | 읽기 부하의 DB CPU 31% 상한, 오프로드 근거 부족 |

- 판단 기준: ADR-0042 원칙과 동일
- **측정이 지목하지 않은 인프라: 미도입**

## 해석 규칙

- 드롭 0이 아닌 지점: "용량" 명칭 미사용
- 각 단계: **이전 단계 확인 병목**만 근거, 근거 없는 스펙 상향 배제
- 컨테이너 CPU: 5초 샘플, 순간 최대 미반영, 100% = 1코어 상한

## 한계

- 로컬 단일 호스트 비교, 프로덕션 SLA 범위 외
- AWS 스펙: **참조점**, 클라우드 동일 수치 미보장
- 2M 상품 시드: 합성 데이터, 실제 상품 분포와 상이
