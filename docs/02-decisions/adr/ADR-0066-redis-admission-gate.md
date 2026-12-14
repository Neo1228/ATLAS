# ADR-0066: 소진 SKU 주문의 Redis gate 거절

- 상태: Accepted(보강 완료: 반환 경로 `release`/`confirm`과 pending 반영, [EXP-063](../../03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md) 재비교), 옵트인(`atlas.order-inventory-reservation.admission-gate.enabled`), 기본 비활성
  - [ADR-0068](ADR-0068-external-research-direction-review.md) 외부 조사: 반환 경로 부재, 근사 카운터 문제, 단순 대안(품절 음성 캐시) 확인
  - 보강 범위: 반환 경로(`release`/`confirm`), pending 반영
  - 같은 세션 짝 비교([EXP-062](../../03-experiments/EXP-062-admission-gate-paired-comparison.md)): 1,000/s 처리량 비 Redis/precheck 중앙값 1.007, 범위 0.986~1.066, 조건당 n=6
  - 2,000/s: 보강 전 빌드 Redis 조건이 precheck보다 불안정, 조건당 n=3
  - 기본 gate 후보: 품절 음성 캐시 precheck, Redis gate는 location 읽기 절감이 필요한 규모의 옵션
  - 보강 jar 재비교([EXP-063](../../03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md)): 2,000/s 처리량 구분 불가
    - 중앙값: Redis 1,964/s, 조건당 n=4
    - 중앙값: precheck 1,974/s, 조건당 n=4
- 날짜: 2026-11-23
- 이름 변경(2026-11-24)
  - `StockAdmissionService` → `StockAdmissionControl`
  - `RedisStockAdmissionService` → `RedisStockAdmissionControl`
  - `PrecheckStockAdmissionService` → `PrecheckStockAdmissionControl`
  - 동작, 속성, metric 이름 유지
  - 근거: [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md) 추상과 구체의 경계
- 관련 결정: [ADR-0053](ADR-0053-shared-infra-adoption-gates.md)(공유 인프라 도입 조건), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)(예약 workflow), [ADR-0046](ADR-0046-order-payment-transactional-outbox.md)
- 근거 실험: [EXP-060](../../03-experiments/EXP-060-hot-sku-admission-gate.md), [EXP-062](../../03-experiments/EXP-062-admission-gate-paired-comparison.md), [EXP-063](../../03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md)

## 문제

- 상황: 재고 100 SKU에 수천 명 동시 주문, 대부분 필연 거절
- 현재 구현
  - 거절 대상도 승인 대상과 동일하게 order DB workflow 행 생성
  - 주문당 DB 트랜잭션 약 5.6~5.9개
  - location 호출 뒤에야 거절 판정
- 측정 조건: 재고 100, 도착률당 20초 측정, 단일 호스트
- PostgreSQL 단독 결과([EXP-060](../../03-experiments/EXP-060-hot-sku-admission-gate.md))
  - 약 1,000 주문/초부터 completed/s 383.0~525.0으로 포화(n=3)
  - 드롭 반복 7,912~10,239건
- 필요한 일: 어차피 실패할 요청의 durable 쓰기 차단

## 도입 조건에 대한 판단

- [ADR-0053](ADR-0053-shared-infra-adoption-gates.md) 판단: Redis 보류, 근거는 "측정된 읽기 핫 경로 부재"
  - 임계값 기준: 환율 quota
  - 판단 대상: 환율 캐시
- 이번 문제의 성격: 읽기 캐시가 아니라 거절 요청이 쓰기 부하를 만드는 경로
- 위 실측: 새 근거
- 환율 캐시 보류 결정: 유지

## 결정

1. order 모듈 `StockAdmissionService` 인터페이스, coordinator `submit`이 workflow 생성 전 호출
   - 구현 부재(기본): 기존 경로 유지
2. 구현: application 모듈 Redis gate
   - SKU별 "허용 가능 수량"을 Redis에 보관
   - Lua 1회로 확인, 차감
   - 여러 SKU: 모두 가능할 때만 차감
   - 같은 요청 key 재시도: 처음 판정 반환, 수량 재차감 배제
3. **Redis는 정본 아님**
   - 수량 출처: location 실제 판매 가능 수량
   - 짧은 TTL(기본 5초)마다 재충전
   - 최종 판정: 항상 location 조건부 UPDATE
   - gate 오류, 빈 상태에서도 초과 예약 0건
4. 장애 처리: Redis 오류, 시간 초과는 **503/retry로 거절**(fail-closed, 기본)
   - `fail-open=true`를 명시한 경우에만 기존처럼 통과
   - 최소 circuit breaker(기본 2초): 요청별 timeout 대기 방지
   - 근거: fail-open 202가 admitted 예산을 넘겨 workflow FAILED를 증폭한 EXP-150 관측
5. 새 의존성: `lettuce-core` 1개
   - Spring Data Redis 자동구성 미사용
   - 목적: Redis 부재 환경의 actuator health 영향 차단

## 대안과 선택하지 않은 이유

| 대안 | 판단 |
| --- | --- |
| PostgreSQL 내부 최적화 | 미구현, `설계상 제외`(구현 전 후보) |
| 앱 프로세스 내 카운터 | replica 2개 이상 불일치 |
| hot SKU 재고 버킷 분할(ADR-0054) | 다른 문제 해결 |
| Redis 재고 정본 | 오버셀 위험 |

- PostgreSQL 내부 최적화
  - 내용: 재고 부족 확인 후에만 workflow 생성
  - 가장 먼저 시도할 후보
  - location이 별도 서비스, DB라 재고 확인 자체가 원격 호출
  - 같은 요청마다 location 호출 1회와 앞단 트랜잭션 잔존
  - **미구현, `설계상 제외`(구현 전 후보)**
  - 거절 요청의 location 호출 제거: gate 담당
- 앱 프로세스 내 카운터
  - replica 2개 이상이면 각자 100 계산
  - 단일 인스턴스 전제에서만 성립
- hot SKU 재고 버킷 분할(ADR-0054)
  - 단편화, 불변식 대조 작업 소요
  - gate 대상인 "거절 비용"과 다른 문제
- Redis 재고 정본
  - Redis 장애, 유실이 곧 오버셀
  - 미채택

## 용량 가정

- 프로필: `P2` / `S3`; 실제 EXP-060은 재고 100 / 20초 / app 3 CPU, EXP-062/063은 1,000/2,000/s 30초 / 조건당 n=3–6
- 실제 노드: `P2`의 app 4 CPU / stock 1,000 / 60초와 불일치; 2,000/s `S3` offered와 재고 / 측정 시간이 다름
- 실측: 1,000/s 383.0–525.0→991.3–992.2, 2,000/s 1,907.4–1,959.2, 주문당 tx 5.75–5.94→0.01–0.02, 오버셀 0
- 산정: 거절 요청의 durable tx 제거가 포화 지점을 약 1,000→2,000/s로 이동; Redis 중지 시 189/s(breaker 없음)→595–626/s
- 신뢰도: 측정(단일 호스트, 조건당 반복 부족); 누락 가정: 다중 Redis 노드 / 복구 후 breaker close / 오거절률
- 상세: [capacity-claim-register#adr-0066](../capacity-claim-register.md#5-문서별-등록)

## 검증

- `RedisStockAdmissionControlTest`(실 Redis, 클래스 합계 8건)
  - 동시 1,000건 통과 수: 시드 수량 100 이하
  - 시드 조회: SKU당 1회
  - Redis 접근 불가: 거절 없이 통과
  - breaker open 후: 요청별 timeout 대기 배제
- 정정: 구 `RedisStockAdmissionServiceTest`와 `PrecheckStockAdmissionServiceTest`를 현재 클래스명인 `RedisStockAdmissionControlTest`, `PrecheckStockAdmissionControlTest`로 교체
- `gateRejectionLeavesNoWorkflowRowAndMakesNoRemoteCall`(coordinator 통합)
  - 거절 요청의 workflow 행, 원격 호출 생성 0건
- 부하 결과, 장애 주입(Redis 중지): [EXP-060](../../03-experiments/EXP-060-hot-sku-admission-gate.md)
  - 1,000/s completed/s: 383.0~525.0(기준선 n=3) → 991.3~992.2(Redis gate n=2)
  - 주문당 DB 트랜잭션: 5.75~5.94 → 0.02
  - 전 실행 오버셀 0건

## 후속 보강(2026-11-23)

- 반환 경로
  - 예약 실패, 취소: `release`
  - 예약 확정: `confirm`
  - coordinator 호출, 둘 다 멱등 Lua
  - 확정 건 반환 배제
  - 재시드: "승인됐지만 예약 전" 수량 제외
  - 불변식 확인: `RedisStockAdmissionControlTest` 두 번째 테스트(`releaseReturnsQuantityOnceAndConfirmedAdmissionsAreNeverReturned`), 클래스 합계 8건, `PrecheckStockAdmissionControlTest` 2건
- 짝 비교([EXP-062](../../03-experiments/EXP-062-admission-gate-paired-comparison.md))
  - 보강 전 빌드 Redis 팔: 2,000/s 저성능 2 run에서 gate `fail_open` 동반
    - run별 속도: 1,501/s, 1,683/s
    - `fail_open` 횟수: 309회, 440회
  - 보강 jar: 2,000/s 30초 run 13회
    - 구성: 진단 3회, 가설 6회, 짝 비교 4회
    - 가설 중 3회: command timeout 1초
  - 보강 jar `fail_open`: 0회, 재현 실패([EXP-063](../../03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md))
  - command timeout 5ms 결함 주입(n=1): 같은 증상, `fail_open` 10,016회, 268/s
  - timeout 200ms: 유지 지지 자료만 존재, breaker cool-down은 2초 1점만 측정해 미결
  - 보강 jar 짝 비교(2,000/s, 조건당 n=4) location 호출/요청: Redis 0.0042, precheck 0.0133

## 근거 보강

- 주장: 소진 SKU 거절을 Redis gate로 앞단 차단하되 옵트인 유지, Redis는 정본 아님 / location 조건부 UPDATE가 최종 판정
- 측정 환경/표본: EXP-060 Compose 단일 호스트, JDK 25 / PostgreSQL 18.6 / Redis 7.4, 앱 2 GiB / order PG 2 GiB / location 1 GiB, 20초 run; 반복 수는 용량 가정 절과 동일; EXP-145 k6 1 CPU/3g
- 가정: TTL 5초 재충전, 단일 Redis 노드, 오버셀 0 불변식, 거절 비율은 입력으로 고정
- 공식/재계산: 주문당 DB tx `5.770 → 0.034` = 99.4% 감소(약 170배); 2,000/s offered에서 완료 1,890.5/s = 94.5%; app CPU 281.8%/300% = 93.9%로 CPU 한계
- 신뢰도/한계: 측정(단일 호스트 / 반복 부족), EXP-060 자체 해석 주의로 퍼센트 개선 인용 배제, 같은 조건 완료 차이 10.2%, 운영 Redis 장애 / 복구 표본 `설계상 제외`(단일 호스트 주입 범위)
- 정본: [capacity-claim-register](../capacity-claim-register.md) ADR-0066 행, [external-capacity-review](../external-capacity-review.md) §4.3, [capacity-model](../capacity-model.md) §11

## 한계와 재검토 조건

- 측정 규모: 단일 호스트, 조건당 반복 부족
  - EXP-060: 기준선 n=3, Redis gate n=2
  - EXP-062: 조건당 3~6회, EXP-063: 조건당 4회
  - Redis: 동일 호스트, 신뢰구간과 부호 검정 미실시
- Redis 장애 시 처리량: 정상 시(991.3~992.2/s) 미회복
  - 1,000/s 중지 후 완료 속도: breaker 없음 189/s(n=1), breaker 적용 595~626/s(n=2), [EXP-060](../../03-experiments/EXP-060-hot-sku-admission-gate.md)
  - 복구 후 breaker close 동작: `추가 검증`(EXP-063 후속)
- Redis 재시작 수량 소실: TTL 이후 location 실제 수량으로 재충전
  - 그 사이 오거절 가능성: `가정`(빈도 미산정)
- 전제: 단일 Redis 노드
  - cluster: 여러 key를 한 스크립트에서 다뤄 hash tag 설계 소요
- 미해결: "PostgreSQL 내부 최적화로 충분했는가", 이 결정의 가장 큰 빈칸
- 운영 관측: gate fail-open 지속 여부(`atlas.order.admission.gate{result=fail_open}`), 알람 기준 설정 소요

### 도입 근거의 약점 (#1259)

- Redis gate 도입 근거와 no-infra(Redis 없이 precheck만 쓰는 구성)의 구분 불가: 이 ADR의 상태 절이 이미 기록
  - EXP-062: 1,000/s 처리량 비 Redis/precheck 중앙값 1.007, 범위 0.986~1.066(조건당 n=6)이라 1.0을 포함
  - EXP-063: 2,000/s 중앙값 Redis 1,964/s, precheck 1,974/s(조건당 n=4)로 구분 불가
  - EXP-145(#803, 조건당 1회): 완료 precheck 1,563.6/s, redis 1,890.5/s지만 같은 조건 두 번의 차이가 10.2%라 조건 간 차이 해석 불가
  - 결론: 이 ADR이 지지하는 것은 "거절 요청을 앞단에서 막으면 주문 DB tx가 5.770에서 0.034로 준다"까지이며 Redis가 precheck보다 낫다는 주장 아님. 옵트인 유지의 근거
- Redis는 정본이 아니고 location 조건부 UPDATE가 최종 판정이므로 오버셀 0은 Redis 데이터 손실과 무관하게 유지. 그러나 Redis 쪽 오차는 오거절(재고가 있는데 gate가 거절)이나 불필요한 통과로만 나타남
- Redis 복제 일관성의 공식 한계: Redis Sentinel 공식 문서 "Sentinel + Redis distributed system does not guarantee that acknowledged writes are retained during failures, since Redis uses asynchronous replication."([Sentinel](https://redis.io/docs/latest/operate/oss_and_stack/management/sentinel/), 2026-12-13 열람)
  - 영향: failover 뒤 gate 수량이 되돌아갈 수 있는 구간 발생
  - TTL 5초 재충전: 구간을 줄이나 제거 0건
- fail-closed 기본값의 가용성 리스크: Redis 오류 시 503을 반환하므로 정본이 아닌 Redis가 주문 가용성의 의존성이 됨. 정본 경로(location PostgreSQL)는 살아 있어도 gate 장애가 곧 주문 거절
  - EXP-163(ADR-0144): failover 구간 fail-closed 443건, 명시적 fail-open 442건
  - Sentinel 도입은 이 의존성을 없애지 않고 교체 시간을 줄일 뿐
- 재검토 조건 수치 갱신(규칙 밖 판단: 측정 0건, 판단 기준 제안)

| 조건 | 수치 | 결과 |
|---|---|---|
| 같은 세션 짝 비교의 Redis/precheck 완료 비 | 조건당 n ≥ 6에서 중앙값 1.10 이상이고 범위 하한 1.0 초과(n=6 조건 간 완전 분리의 Fisher 양측 p=0.002) | 충족 시 Redis gate를 기본 후보로 승격 검토 |
| 같은 비교가 1.0을 포함 | 현재 EXP-062 0.986~1.066 | precheck 단일 구성을 기본으로 두고 Redis gate는 location 읽기 절감이 필요한 규모의 옵션으로만 유지 |
| fail-closed 503이 한 번의 Redis 장애에서 오류 예산을 초과 | EXP-163 443건을 기준선으로, 같은 부하에서 이보다 길어지면 | fail-open 기본 또는 gate 우회 breaker 검토 |

- 결정은 바뀌지 않음: 옵트인, 기본 비활성, 정본은 location PostgreSQL. 위 절은 근거 약점의 기록이며 도입 결정의 환원 아님

## 재검토 결과: #803 사전 고정 조건 (2026-12-02)

- 조건: 재고 1,000 / offered 2,000/s / 60초 / `run-hot-sku-coordinator.sh`, 조건당 1회
  - 대조군 `GATE=off`, `GATE=precheck`, `GATE=redis`를 한 세션에서 연속 실행
  - 스택: 앱 3 CPU, 주문 DB 2 CPU, 위치 1 CPU, k6 1 CPU/3g(하네스 기본값)
- 측정: [EXP-145](../../03-experiments/EXP-145-hot-sku-precheck-2000-baseline.md)
- 결과(clean window, 2026-12-02 19:33~19:45, load1 7.12 시작, 다른 실험 라벨 0건)
  - 완료: off 212.8/s, precheck 1,563.6/s, redis 1,890.5/s(redis 재시도 1,697.4/s)
  - 네 기준(완료 ≥1,900/s, dropped ≤1%, p95 ≤300 ms, p99 ≤1 s)을 네 실행 모두 미달
  - redis: dropped 5.4%, p95 408.0 ms, p99 1,325.6 ms
  - 주문측 tx/요청: 5.770 → 0.041(precheck) / 0.034(redis)
  - 재고 불변식과 초과 판매 0: 네 실행 모두 통과
- 판정
  - 거절 비용은 100배 줄었지만 앱 CPU가 3코어 한도(최대 268.6~281.8%)에 닿아 완료가 1,900/s 미달
  - 주문 DB 평균 8.2~12.5%, 위치 평균 8.1~11.5%로 두 DB는 한계 아님
  - 같은 조건 두 번의 완료 차이 10.2%로 단일 window 판정의 분산이 큼
  - 게이트 기본 적용 근거 부재. 옵트인 유지
- 이전 시도: 2026-12-02 15:44 window은 하네스 중복 실행으로 무효. PR #959 가드 뒤 단독 재실행([EXP-145](../../03-experiments/EXP-145-hot-sku-precheck-2000-baseline.md))
- [EXP-062](../../03-experiments/EXP-062-admission-gate-paired-comparison.md)와 차이: 60초 지속(30초), 재고 1,000(100), 위치 1 CPU(2)

## 외부 기준과 격차

- REF-127 Google SRE: 과부하 응답 구분, 재시도 예산, client-side throttling
- REF-131 AWS: 초기 거절과 우선순위 기반 load shedding
- 현재: Redis gate fail-closed, command timeout 200ms, 503 반환. retry budget, `Retry-After`, route 우선순위 0
- 격차: gate 장애 시 재시도 폭주, overload 응답의 클라이언트 조절 계약 부재
- 목표: 503에 `Retry-After`, retry budget 10%, timeout·breaker 상태를 같은 window로 기록

## 검증 상태

- gate 처리량 / 오버셀: `측정`(EXP-060/062/063/145, 단일 호스트)
- PostgreSQL 내부 최적화 대안: `설계상 제외`(구현 전 후보)
- 운영 Redis 장애 / 복구 표본: `설계상 제외`(단일 호스트 주입만)
- breaker close: `추가 검증`(EXP-063 후속)
- 기본 적용: `가정`, #803 결과로 옵트인 유지
