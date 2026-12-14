# ADR-0054: 秒杀 경합 원인은 중복 직렬화

- 상태: Accepted — 실측 근거 보유
- 날짜: 2026-11-20
- 관련: [EXP-042](../../03-experiments/EXP-042-db-concurrency-guard-audit.md), [EXP-044](../../03-experiments/EXP-044-flash-sale-inventory-contention.md), [ADR-0053](ADR-0053-shared-infra-adoption-gates.md)
- 추적: [#434](https://github.com/Neo1228/ATLAS/issues/434)

## 검증 상태

- 플래시 세일(秒杀) 경합 정체: `측정`(동시 구매자 8–128, tps 460 정체, p50 264ms, Testcontainers PostgreSQL 18.6)
- 수정 효과: `측정`(hot-row tps 460→643, flash-sale 675→1,855, 1회 실행)
- 정확성 불변식: `측정`(성공 수 = min(시도, 재고), `available ≥ 0`, `available + reserved = 재고`)
- HTTP/Tomcat 계층: `설계상 제외`(HTTP 계층 제거, 실제 API p95 더 높음)
- 네트워크, 복제, 다중 replica: `설계상 제외`(단일 노드, n=1, 반복 분산 없음)

## 배경

ADR-0053은 공유 캐시, 브로커, 외부 락을 "측정된 병목 부재" 이유로 미도입 결정. 그 판단 근거인 EXP-042는 **최대 32 동시 클라이언트** 조건

이 ADR은 그 전제 검증. 소량 재고에 수백 명이 몰리는 플래시 세일 조건의 실제 우선 붕괴 지점 확인

## 측정

실서비스 경로(`InventoryService.reserve`, HTTP 계층만 제거)를 Testcontainers PostgreSQL 18.6에서 호출. 재고 충분 조건(`hot-row`)으로 품절 fast-fail 효과 분리

| 동시 구매자 | tps | p50 | p95 |
|---:|---:|---:|---:|
| 8 | 278 | 24ms | 44ms |
| 32 | 386 | 80ms | 88ms |
| 64 | 408 | 148ms | 177ms |
| 128 | **460 (정체)** | **264ms** | 311ms |

처리량 정체, 지연은 동시성에 정비례. 완전 직렬화

## 원인

`JdbcLocationRepository.select`가 매 예약마다 세 동작 실행

1. `INSERT INTO inventory_pool ... ON CONFLICT DO NOTHING` — 쓰기
2. `SELECT ... FOR UPDATE OF pool` — 배타 락
3. 후보 location 조회

같은 SKU 모든 예약이 2번에서 직렬화. **본 차감 UPDATE 도달 전** 락 대기 발생, 대기 동안 커넥션 점유. Hikari 10개 중 9개 유휴 대기 → 유효 병렬성 1

1, 2번은 불필요.

- pool은 SKU 등록 시 생성. `ProductServiceImpl.registerSku`의 `createInventoryPool`, `ensurePool` 호출
- 재고 정확성은 `stock.reserve` 조건부 UPDATE(`WHERE available >= ?`) 보장. 후보 선택이 낡아도 0 행 반환, 호출자는 품절 판정

## 결정

`select` **읽기 전용** 전환, 중복 쓰기와 중복 배타 락 제거. 호출자 transaction 내 실행이므로 선택과 차감 원자성 유지

## 결과

| 지표 | 수정 전 | 수정 후 | 변화 |
|---|---:|---:|---:|
| hot-row tps @128 | 460 | 643 | +40% |
| hot-row p50 @128 | 264ms | 183ms | −31% |
| flash-sale tps @64 | 675 | 1,855 | +175% |
| flash-sale p50 @64 | 79ms | 19ms | −76% |

정확성 불변식 전 구간 유지: 성공 수 = min(시도, 재고), `available ≥ 0`, `available + reserved = 재고`.

## 왜 인프라를 추가하지 않았는가

**측정된 병목은 "인프라 부족"이 아니라 "중복 락".** 원인 제거로 인프라 추가 없이 40~175% 개선. Redis, Kafka, 외부 락 선도입 시:

- 락 대기 잔존, 외부 락도 같은 SKU 직렬화 대상
- dual-write, 캐시 정합성 신규 문제 발생
- 개선 원인 오귀속 → 다음 병목에서 같은 실수 반복

ADR-0053 결론 **유지, 근거 강화**: "저부하 조건의 불필요"가 아니라 "극한 조건에서도 병목은 인프라 밖"

## 남은 한계

1. **핫로우 직렬화 잔존.** 조건부 UPDATE의 단일 행 배타 락 본질, 제거 대상은 중복 직렬화. 128 동시 p50 183 ms 여전히 높은 수준
2. **단일 행 상한 존재.** 로컬 약 600–900 tps. 초과분은 재고 분할(버킷), 사전 예약 토큰, 대기 없는 실패(`pg_try_advisory_xact_lock`) 검토 대상
3. **HTTP 계층 미포함.** Tomcat, 필터, 직렬화 비용 제외, 실제 API p95 더 높은 수준
4. **단일 노드와 단일 실행.** 네트워크, 복제, 다중 replica, 반복 분산 `설계상 제외`(n=1, 단일 노드)

## 용량 가정

- 프로필: `P2` / `S3` 등록; 실제 측정은 HTTP 계층 제거, 동시 구매자 8–128, 재고 50 또는 100만, Testcontainers PostgreSQL 18.6 단일 노드
- 실제 노드: `P2`의 app 4 CPU/2GiB / 2,000/s offered / stock 1,000과 불일치; 이 ADR의 tps에 `P2` 노드 스펙 미적용
- 실측: hot-row 460→643 tps(@128), p50 264→183 ms, flash-sale 675→1,855 tps(@64), p50 79→19 ms; 1회 실행
- 산정: Little `C=λ×L`로 643×0.183≈117.7 in-flight, 동시성 128과 같은 자릿수; 단일 행 상한 600–900 tps도 이 조건의 값
- 신뢰도: 측정(서비스 경로, n=1); 누락 가정: HTTP/Tomcat / 네트워크 / 다중 replica / 반복 분산
- 상세: [capacity-claim-register#adr-0054](../capacity-claim-register.md#5-문서별-등록)

## 다음 병목 (측정으로 확인된 것)

다음 순서는 인프라가 아니라 **경계 설정**. 코드 존재 확인, 미수정 상태

| 결함 | 영향 |
|---|---|
| PayPal HTTP 타임아웃 부재 | 외부 지연 시 스레드, 커넥션 무한 점유 |
| DB `statement_timeout` 부재 | 느린 쿼리 1건의 커넥션 영구 점유 |
| Hikari `connection-timeout` 기본 30 s | 부하 시 스레드 30초 대기 |
| Tomcat 200 : Hikari 10 | 20:1 비율의 스레드 대기 |
| 요청 단위 admission control 부재 | 100배 부하 그대로 수용 |

## 참고 사례

| 사례 | 관찰 | 시사 |
|---|---|---|
| Flipkart Big Billion Days 준비 | CPU보다 스레드 고갈 선행 → 5xx, CrashLoop. bounded gate와 429로 해결 | 동시성 상한 설정 |
| Alibaba PostgreSQL 秒杀 | 실패 구매자의 락 대기. `pg_try_advisory_xact_lock` 즉시 실패 | 대기 없는 실패 검토 |
| Alibaba RDS | 활성 세션 14,700, CPU 포화. SQL throttling 복구 | statement timeout 필수 |
