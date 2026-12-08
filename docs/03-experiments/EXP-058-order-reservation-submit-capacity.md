# EXP-058: 원격 재고 submit batching

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `1-32 concurrent callers`, S/P `P2/S3`

**상태:** PostgreSQL Testcontainers와 MockWebServer service-level probe

- 실행 횟수: batching 전 동시성별 1회
- batching 후 1, 2, 4, 8 동시성: 각 2회
- batching 후 16, 32 동시성: 각 1회
- 표 내용: 전 1회와 후 최근 실행 결과, 반복 분포와 운영 SLO 아님

**날짜:** 2026-11-22 (측정일: 아래 환경 표)

**관련:** [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0063](../02-decisions/adr/ADR-0063-order-inventory-write-batching.md), [EXP-053](EXP-053-inventory-location-failure-load.md)

## 목적과 방법

ADR-0060에서 확인한 order-side DB commit 비용 절감을 위한 두 경계 변경

1. `submit`: workflow intent 생성과 최초 lease claim을 짧은 local transaction 1회로 한정
2. 성공 경로: remote 결과 메모리 수집 후 상태 commit 1회
   - 대상: 새 workflow의 모든 location `PENDING`인 경우
   - 범위: location 상태와 최종 workflow 상태
3. remote HTTP 호출: transaction 밖에서 실행

- commit 전 프로세스 종료 시 durable workflow가 동일 idempotency key로 재시도
- 측정 harness `OrderInventoryReservationSubmitCapacityProbeTest`: opt-in 탐색 probe, 저장소에서 제거(과거 harness)
- 입력 조건과 지표: 아래 표

## 입력 조건과 지표

| 항목 | 조건 |
| --- | --- |
| 호출 | 동기 `LocationReservationService.submit()` 직접 호출. controller와 HTTP ingress 미경유 |
| 부하 크기 | cell당 workflow 1,000개, 동시 호출 수 1/2/4/8/16/32 |
| 주문 구성 | SKU line 3개, location 2개(첫 location 2줄, 둘째 1줄) |
| remote 호출 | workflow당 2개, cell당 2,000개, MockWebServer 2인스턴스 즉시 `RESERVED` 반환 |
| DB | PostgreSQL 18.6 Testcontainers(별도 CPU, 메모리 제한 제외) |
| 반복(n) | 변경 전 cell당 1회, 변경 후 1/2/4/8 각 2회와 16/32 각 1회(표는 최근 실행) |
| 유효 조건 | cell 내 workflow 1,000개 전부 `RESERVED`와 remote 요청 2,000개일 때만 결과 유효 판정 |
| 경과 시간(s) | 첫 submit부터 전 응답 종료까지, 요청 생성과 DB 초기화 제외 |
| 처리량(workflow/s) | 1,000 ÷ 경과 시간, 표 값은 반올림이라 재계산 시 마지막 자리 차이 가능 |
| p50/p95/p99(ms) | `submit()` 호출 1,000건 각각의 시작–반환 시간 nearest-rank 백분위 |
| `xact_commits / workflow` | cell 전후 `pg_stat_database.xact_commit` 증가량 ÷ workflow 수(진단값) |

- 위 진단값: DB 전체 transaction counter 집계, 정확한 business transaction trace와 성능 gate 아님

## 환경

| 항목 | 측정 환경 |
|---|---|
| 측정일 | 2026-11-22 |
| 호스트 | macOS 27.2, Apple Silicon arm64, 11 논리 CPU, 18 GiB |
| JVM | OpenJDK 25.0.5.1 (2026-11-17) |
| Docker | client 29.10.0 / server 29.5.2 |
| DB | PostgreSQL 18.6 Testcontainers, 별도 CPU, 메모리 제한 제외 |
| remote inventory | 두 MockWebServer 인스턴스, 즉시 성공 응답 |
| 측정 범위 | coordinator service, order DB, loopback HTTP(ingress·DB 제외) |

## 결과

### Transaction batching 전후

실행: 전 cell별 1회, 후 1/2/4/8 각 2회, 후 16/32 각 1회
표 값: 후 최근 실행, 반복 분포와 confidence interval 미추정

| 동시 호출 수 | 전: 처리량 (workflow/s) | 후: 처리량 (workflow/s) | 전: xact commits / workflow | 후: xact commits / workflow | 후: 최종 상태 |
|---:|---:|---:|---:|---:|---|
| 1 | 52.19 | 59.03 | 6.811 | 3.959 | RESERVED 1,000/1,000 |
| 2 | 96.18 | 113.77 | 6.795 | 3.919 | RESERVED 1,000/1,000 |
| 4 | 172.00 | 199.73 | 6.724 | 3.604 | RESERVED 1,000/1,000 |
| 8 | 339.44 | 358.84 | 5.902 | 3.602 | RESERVED 1,000/1,000 |
| 16 | — | 475.14 | — | 4.107 | RESERVED 1,000/1,000 |
| 32 | — | 528.99 | — | 3.245 | RESERVED 1,000/1,000 |

### Batch 이후 지연 및 remote 요청

| 동시 호출 수 | 경과 시간 (s) | p50 (ms) | p95 (ms) | p99 (ms) | remote 요청 |
|---:|---:|---:|---:|---:|---:|
| 1 | 16.939 | 16.025 | 23.008 | 34.909 | 2,000 |
| 2 | 8.789 | 16.960 | 21.579 | 28.418 | 2,000 |
| 4 | 5.007 | 19.859 | 25.575 | 32.579 | 2,000 |
| 8 | 2.787 | 20.540 | 32.433 | 47.768 | 2,000 |
| 16 | 2.105 | 32.510 | 50.588 | 55.888 | 2,000 |
| 32 | 1.890 | 57.144 | 95.490 | 109.212 | 2,000 |

- 최고 관측 처리량: 동시 호출 32개에서 528.99 workflow/s(목표의 52.9%), p95 95.49 ms, p99 109.212 ms
- 위 값: 시험 범위 내 최고 단일 실행, 실제 포화점과 운영 성능 아님
- 합성 1,000 order/s 목표: 미달
- 동시성 1/2/4/8 후행 처리량: 기존 단일 실행 대비 약 5.7–18.3% 상회
- xact commit 진단값: 감소, 1회 비교로 일반 개선률 주장 배제
- `xact commits / workflow`: 각 실행 `pg_stat_database` delta 관측값, 동시 실행과 stats snapshot, 계측 query 영향
- 위 값: 정확한 business transaction 수로 미해석

## 한계와 해석

- probe: Java service method 직접 호출
- 제외 범위(앱): public controller ingress / authentication / HTTP server thread pool
- 제외 범위(인프라): 실제 inventory DB와 network latency
- MockWebServer: 즉시 성공만 반환
- 측정 0건: timeout / 응답 유실 / 재고 부족 / retry / compensation / multi-process와 replica
- 후행 실행: 1/2/4/8 동시성 각 2회, 16/32 각 1회
- 문서 표: 2회 실행 셀의 최근 결과만 제시, 신뢰 구간과 재현성 분포 미제공
- batch commit: 모든 remote 호출 종료 후 local 결과 commit
- commit 전 crash: 같은 idempotency key replay
- cancellation과 lease loss: batch 일부 잔존 여부는 `LocationReservationServiceIntegrationTest`(`cancellationFencingRollsBackAllBufferedRemoteReservationResults`)로 검증
- 위 test: 2026-11-23 no-cache 실행 15건 중 1건 통과
- 기존 local k6 runner(2026-11-20): seller-scoped `sellerId`와 V65 stock route 미반영, 현재 API 기준 측정 부적합
- 수정 [distributed coordinator 시나리오](../../load-tests/distributed-coordinator.js) 기반 현재 seller-scoped stack public HTTP API 측정: [EXP-059](EXP-059-order-reservation-load-and-idempotent-replay.md)
- 두 실험: workload와 경계 차이로 직접 비교 배제

## 용량 가정

- 프로필: `P2` / `S3` 등록; 실제는 서비스 레벨 probe: `submit()` 직접 호출, controller/HTTP ingress 미경유, macOS 11 논리 CPU/18 GiB, Testcontainers CPU 제한 미설정
- 실제 노드: `P2`의 app 4 CPU/2GiB / PG 2 CPU/2GiB / 2,000/s offered와 불일치; 합성 목표도 1,000 order/s로 2,000/s `S3`와 별개
- 실측: cell당 workflow 1,000 / remote 2,000 / 동시 호출 1–32; 최고 528.99 workflow/s(동시 32, p95 95.49 ms, p99 109.212 ms)
- 산정: 처리량 `1,000 ÷ 1.890 s ≈ 529.1 workflow/s`(표 반올림 528.99), 합성 1,000/s 목표의 52.9%, 실제 포화점과 별개
- 신뢰도: 측정(동시성별 1–2회); 누락 가정: 실제 inventory DB / 네트워크 latency, timeout/retry/compensation
- 상세: [capacity-claim-register#exp-058](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 재현

- 재현 불가: 측정 harness `OrderInventoryReservationSubmitCapacityProbeTest` 저장소 제거, 원본 stdout 미보존, 표 수치는 당시 기록 이관
- 재확인 조건(부하): cell당 1,000 workflow, 동시 호출 수 1/2/4/8/16/32
- 재확인 조건(구성): location 2개, workflow당 remote 2회, MockWebServer 즉시 응답
- 동일 질문 재확인: 위 조건으로 probe 신규 작성

## 검증 상태

- `측정`: batching 전 동시성별 1회, 후 1, 2, 4, 8 각 2회, 16, 32 각 1회
- `계산`: transaction batching 전후 지연과 remote 요청 수
- `설계상 제외`: timeout, 응답 유실, 재고 부족, retry, compensation, multi-process와 replica(측정 0건)
- `설계상 제외`: 실제 inventory DB와 network latency, MockWebServer 즉시 성공만 반환
- `가정`: 표 수치는 최근 실행 결과, 반복 분포와 운영 SLO 아님
