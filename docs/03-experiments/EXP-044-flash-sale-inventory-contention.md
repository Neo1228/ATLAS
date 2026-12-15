# EXP-044: 秒杀 재고 경합 병목과 제거

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `P2/S3`

**추적 이슈:** [#434](https://github.com/Neo1228/ATLAS/issues/434)

**상태:** 실측 완료, 로컬 PostgreSQL 18.6 컨테이너, JDK 25

## 왜 이 실험을 했는가

- EXP-042 결론: "DB가 동시성을 이미 막으니 외부 락과 큐 불필요"
- 위 결론: **정확성** 측면에서 타당
- 당시 범위: 최대 32 동시 클라이언트, **처리량과 지연** 측정 0건
- 질문: 소량 재고에 수백 명 동시 유입(플래시 세일) 시 동작
- 판단: 위 질문 없는 "인프라 불필요" 결론은 저부하 측정으로 극한 단정하는 오류

### 이전 측정의 방법론 결함

- 초기 방식: `docker exec psql`로 손수 작성한 SQL 실행
- 위 측정: 3회 오류

1. `UPDATE ... RETURNING` 서브쿼리 래핑, 성공 집계 불가
2. `docker exec`의 `-i` 부재로 stdin 미전달, 전 요청 무효
3. 세미콜론 누락, 두 statement 결합

- 손수 작성 SQL: 프로덕션 경로의 transaction 경계, advisory lock, idempotency 미재현
- 조치: 측정 폐기, 실제 `InventoryService.reserve` 호출 방식 재구성

## 어떻게 측정했는가

- 테스트: `Atlas-application/src/test/java/com/atlas/inventory/InventoryFlashSaleContentionIntegrationTest.java`
- Testcontainers PostgreSQL 18.6, 실제 `InventoryService`, `SellerService`, `ProductService` 빈
- HTTP 계층만 제거, **프로덕션 경로 그대로** 호출
- 시나리오:
  - `flashSale`: 재고 50, 구매자별 4회 시도, 대부분 품절 실패의 실제 플래시 세일
  - `hotRow`: 재고 100만, **전건 성공 조건**으로 품절 fast-fail 효과 제거, 순수 락 경합
- 정확성 불변식 동시 검증: 성공 수 ≤ 재고, `available ≥ 0`, `available + reserved = initial_capacity`

## 측정 결과

### 수정 전 — 병목의 정체

`[hot-row]` (전건 성공, 순수 락 경합):

| 동시 구매자 | 시도 | tps | p50 | p95 |
|---:|---:|---:|---:|---:|
| 8 | 32 | 278 | 24ms | 44ms |
| 32 | 128 | 386 | 80ms | 88ms |
| 64 | 256 | 408 | 148ms | 177ms |
| 128 | 512 | **460 (정체)** | **264ms** | 311ms |

- 해석: 처리량 460 tps 정체, 지연은 동시성 비례 증가
- 위 패턴: 완전 직렬화의 지문

`[flash-sale]` (재고 50):

| 동시 구매자 | 시도 | 성공 | 품절 | tps | p50 |
|---:|---:|---:|---:|---:|---:|
| 8 | 32 | 32 | 0 | 432 | 18ms |
| 32 | 128 | 50 | 78 | 595 | 47ms |
| 64 | 256 | 50 | 206 | 675 | 79ms |

- 해석: 품절 fast-fail로 tps 소폭 상승, 지연은 여전히 동시성 비례

### 원인

- 경로: `InventoryServiceImpl.tryReserve` → `JdbcLocationRepository.select`
- 이후: `JdbcStockRepository.reserve`
- `select`의 매 예약 3동작:

1. `INSERT INTO inventory_pool ... ON CONFLICT DO NOTHING` — **쓰기**
2. `SELECT ... FOR UPDATE OF pool` — **배타 락**
3. `advisorySelect` — 후보 조회

- 결과: 동일 SKU 전 예약이 2번에서 직렬화
- 락 대기: 본 UPDATE(`available = available - ?`) 도달 전 발생, 대기 중 커넥션 점유 지속
- Hikari 커넥션 10개: 9개가 유휴 대기, 유효 병렬성 1
- 1, 2번: **불필요**
  - pool 생성: SKU 등록 시 `ProductServiceImpl.registerSku`, `createInventoryPool`, `ensurePool` 순
  - 재고 정확성: `stock.reserve`의 조건부 UPDATE(`WHERE available >= ?`) 보장
  - 후보 선택 노후: UPDATE 0행 반환, 호출자 품절 판정

## 수정

- `JdbcLocationRepository.select`: **읽기 전용** 전환
- 제거: upsert와 `FOR UPDATE`
- 유지: 후보 조회만
- 호출자 transaction 내 실행: 선택과 차감 사이 원자성 유지

## 수정 후 측정 (동일 조건, 동일 테스트)

| 지표 | 수정 전 | 수정 후 | 변화 |
|---|---:|---:|---:|
| hot-row tps @128 | 460 | **643** | **+40%** |
| hot-row p50 @128 | 264ms | **183ms** | **−31%** |
| hot-row p95 @128 | 311ms | **262ms** | −16% |
| flash-sale tps @64 | 675 | **1,855** | **+175%** |
| flash-sale p50 @64 | 79ms | **19ms** | **−76%** |
| flash-sale tps @32 | 595 | **934** | +57% |

- 정확성 불변식: 전 구간 유지
- 불변식: 성공 수 = min(시도, 재고), `available ≥ 0`, `available + reserved = 재고`

## 남은 한계 (정직하게)

1. **핫로우 직렬화 잔존**: 조건부 UPDATE는 단일 행 배타 락 본질, 제거 대상은 *중복* 직렬화, 128 동시 p50 183ms는 여전히 높은 수준
2. **처리량 상한**: 단일 행 UPDATE 약 600–900 tps(로컬), 초과 필요 시 재고 분할(버킷) / 사전 예약 토큰 / 대기 없는 실패(`pg_try_advisory_xact_lock`) 검토
3. **HTTP 계층 제외**: Tomcat 스레드, 필터, 직렬화 비용 제외, 실제 API p95 상회
4. **단일 노드 로컬**: 네트워크, 복제, 다중 replica 경합 범위 제외
5. **64 동시 flash-sale 1,855 tps**: 표본 작음, 1회 실행, 반복 분산 측정 0건

## 확인된 별도 결함 (아직 미수정)

측정 과정 코드 확인 결과: 이번 실험 범위 밖, 별도 트랙

| 결함 | 근거 | 영향 |
|---|---|---|
| PayPal HTTP 타임아웃 부재 | `PayPalRestClient`에 connect/read timeout 부재 | 외부 지연 시 스레드와 커넥션 무한 점유 |
| DB `statement_timeout` 부재 | 설정 부재 | 느린 쿼리 1건의 커넥션 영구 점유 |
| Hikari `connection-timeout` 기본 30s | 설정 부재 | 부하 시 스레드 30초 대기 |
| Tomcat 200 : Hikari 10 | 기본값 | 20:1 비율 스레드 대기 |
| 요청 단위 admission control 부재 | 코드 부재 | 100배 부하 그대로 수용 |

## 용량 가정

- 프로필: `P2` / `S3` 등록; 실제 측정 조건은 HTTP 계층 제거, 동시 구매자 8–128, 재고 50(flash-sale) / 100만(hot-row), Testcontainers PostgreSQL 18.6 단일 노드
- 실제 노드: `P2`의 app 4 CPU/2GiB / 2,000/s offered / stock 1,000 / 5초 polling과 다름; 이 문서 수치에 `P2` 노드 스펙 미적용
- 실측: hot-row 460→643 tps(@128), p50 264→183 ms; flash-sale 675→1,855 tps(@64), p50 79→19 ms; 서비스 경로 1회 실행
- 산정: Little `C=λ×L`로 643×0.183≈117.7 in-flight; 관측 동시성 128과 같은 자릿수, 460×0.264≈121.4도 동일
- 신뢰도: 측정(서비스 경로, n=1); 누락 가정: HTTP/Tomcat / 네트워크 / 다중 replica / 반복 분산
- 상세: [capacity-claim-register#exp-044](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 참고 사례 (인도·중국 하이퍼스케일)

| 사례 | 관찰 | ATLAS 적용 |
|---|---|---|
| Flipkart Big Billion Days | 락 경합의 스레드 고갈로 5xx·CrashLoop, **bounded gate + 429** 해결 | 요청 단위 동시성 상한 필요 |
| Alibaba PostgreSQL 秒杀 | 핫로우에서 실패 구매자 불필요 대기, `pg_try_advisory_xact_lock`으로 대기 없는 실패 | 대기 없는 실패 검토 근거 |
| Alibaba RDS | 활성 세션 14,700 폭증, CPU 포화, **SQL throttling**으로 복구 | statement timeout과 동시성 상한 |

- 출처: 이슈 #434 기록

## 검증 상태

- `측정`: hot-row tps 460→643(@128), p50 264→183ms, n=1
- `측정`: flash-sale tps 675→1,855(@64), p50 79→19ms, n=1
- `계산`: Little `C=λ×L` 643×0.183≈117.7, 관측 동시성 128과 같은 자릿수
- `설계상 제외`: HTTP / Tomcat 계층, 네트워크, 다중 replica
- `추가 검증`: 반복 분산과 64 동시 표본, Issue #434
