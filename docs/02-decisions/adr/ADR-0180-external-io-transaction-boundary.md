# ADR-0180: Redis 외부 I/O의 transaction 경계

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1301](https://github.com/Neo1228/ATLAS/issues/1301), [ADR-0174](ADR-0174-ad-pacing-frequency-cap-value.md), [ADR-0176](ADR-0176-spring-resource-and-code-structure-cleanup.md), [ADR-0179](ADR-0179-eda-transition-preconditions-and-evidence.md), [EXP-201](../../03-experiments/EXP-201-external-io-transaction-boundary.md)
- 관련 결정: [D-273](../00-governance/decision-log.md)
- 관련 자료: [reference-register](../../00-governance/reference-register.md) REF-147, REF-148

## 문제

- `ProductServiceImpl.searchProducts`의 `@Transactional(readOnly = true)`가 Redis catalog cache의 version 조회, find, single-flight wait, put까지 감쌈
- `AdServingServiceImpl`의 bid, applyAuctionResults, expireDue, 만료 impression 경로가 DB transaction 안에서 Redis frequency cap의 tryReserve 또는 release 실행
- Hikari pool 4와 Redis 80ms 지연 조건에서 catalog 검색 62.4% 오류, ad 입찰 check 79.71% 실패, Hikari pending과 acquisition timeout 증가
- AGENTS.md의 provider network call을 transaction 밖에서 실행 규칙과 ADR-0176 후속 후보

## 결정

1. **catalog search**
   - `ProductServiceImpl.searchProducts`에서 method `@Transactional` 제거
   - loader만 `TransactionTemplate(readOnly=true)`로 실행하고 transaction name을 `com.atlas.catalog.service.impl.ProductServiceImpl.searchProducts`로 유지해 `atlas.catalog.search-read-pool.routed-transactions` 라우팅 보존
   - Redis version, find, single-flight wait, put은 transaction 밖에서 실행하고 cache hit에는 DB transaction 0건
   - DB 검색 query와 `toListings` 조립만 짧은 read-only transaction에서 실행
2. **ad frequency cap**
   - `bid`: 후보 조회 read-only transaction 뒤 Redis `tryReserve` 실행, DB write transaction은 예산 예약과 입찰 예약 insert만 담당
   - insert 중복은 `setRollbackOnly`로 예산 예약을 되돌리고, 중복, 예산 소진, deadline, DB 예외의 frequency release는 transaction 밖에서 실행
   - `applyAuctionResults` LOST, `expireDue`, 만료 impression은 release 목록을 모아 DB transaction commit 뒤에 실행하고 commit 실패 시 release 0건
   - `expiredCounter`는 commit 뒤 증가; OpenRTB imp별 예약 단위는 독립 commit이며 동일 `(request_id, imp_id)` 재요청은 기존 unique 제약과 중복 처리로 차단
3. **transaction 경계 검증**
   - catalog 단위 test에서 cache version, find, put은 transaction 미활성, loader는 readOnly와 지정 transaction name 확인
   - ad 단위 test에서 bid `tryReserve`는 transaction 미활성, DB write는 활성, rollback과 LOST release는 transaction 밖 실행 확인

## 외부 근거

- REF-147 Spring Framework programmatic transaction 관리: `TransactionTemplate`이 transaction 자원 획득과 반복 코드를 callback으로 분리하고, imperative 흐름에서 Spring team 권장 방식이라는 공식 문장 확인
- REF-148 HikariCP README: pool이 maximum에 도달하고 유휴 연결이 없으면 `getConnection()`이 `connectionTimeout`까지 대기한다는 공식 문장 확인
- 위 근거는 Spring·Hikari 공식 문서이고 ATLAS 처리량 수치 대체 0건

## 대안과 trade-off

- method `@Transactional` 유지: Redis 지연 동안 DB connection과 row lock 점유가 남아 기각
- `afterCommit` callback에서 release: commit 이후 resource 정리 전 callback이 실행되고 code 경로가 transaction synchronization에 결합돼 기각
- Redis release 비동기 fire-and-forget: 실패 시 빈도 슬롯 잔류와 테스트 정합성 저하로 기각
- frequency 제한 table DB 전환: 입찰마다 row 잠금과 경합이 늘어 기각(ADR-0174)
- 대안인 search read pool name 유지: 외부에서 설정한 routed transaction name과 호환되고 read pool 연결 분리 효과 보존

## 결과

- catalog cache hit 요청의 DB transaction 0건, cache miss loader만 readOnly transaction
- ad frequency cap Redis 호출이 DB row lock과 connection 대기에서 분리
- 회귀 test: catalog transaction 경계 test 1건, ad transaction 경계 test 3건 추가
- 변경 코드는 `Atlas-catalog` service, test, `Atlas-ad` service, test, overlay 및 ad load harness parameter

## 검증

- `./gradlew clean check` 결과와 CI check는 EXP-201 및 PR 기록
- catalog clean before·after: p95 1003.4ms→514.6ms, 오류율 62.4%→0%
- ad clean before·after: 실패율 79.71%→0%, p95 839.75ms→89.33ms
- 실제 Grafana image renderer 캡처 8장과 sha256은 EXP-201 기록

## 한계

- 실험은 단일 앱 JVM, 단일 PostgreSQL, 로컬 Redis, Toxiproxy 80ms 지연 조건이며 운영 부하 재현 0건
- ad 빈도 제한 예약은 DB transaction 전에 실행하므로 예산 소진 후보에서도 Redis 예약과 release가 1회 발생
- 다중 imp 요청 중 후반 imp 예외 시 앞 imp 예약은 이미 commit된 상태이며, 재시도는 기존 `(request_id, imp_id)` 멱등 계약에 의존
