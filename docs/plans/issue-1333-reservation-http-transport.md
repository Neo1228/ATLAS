# #1333 위치 예약의 HTTP 전송 비용 대조

- 상태: 하네스 구현, 합성 기능과 GUI 검증 완료, 운영 설정 유지
- 추적: Refs #1333, [이슈 원문](https://github.com/Neo1228/ATLAS/issues/1333), [EXP-218 검증 결과](../03-experiments/EXP-218-reservation-http-transport.md)
- 기준 커밋: `main@5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 기준 디렉터리: `issue/1333-reservation-http-transport` 작업트리 루트

사실은 기준 커밋의 계약과 검증 자료가 있는 과거 기록이다.
추정은 미측정 입력, 목표, 중단 기준을 뜻한다.
명령과 상대 경로는 이 작업트리 루트 기준이다.

## 목적

**문제:** 주문 접수가 빨라도 재고 확보가 끝나지 않으면 구매자는 기다려야 하는데, 같은 자원으로 정해진 시각까지 실제로 완료되는 예약 건수는 알기 어렵다.

첫 질문은 “요청을 동시에 보내는가?”다.
구매자 요청이 겹쳐도 예약 실행자가 한 번에 한 건만 처리하면 연결 다중화가 개입할 여지가 작다.
첫 관찰은 **실제 위치 요청의 중첩 수**, 주 평가는 **마감까지 완료한 예약 1,000건당 두 JVM의 CPU 사용 시간**이다.
실패, 미종결을 빼서 비용이 좋아 보이는 경우는 탈락이다.

- 완료 조건: 사전 등록한 동일 조건의 비교, 업무 상태와 재고 대사, 제외 회차와 원자료 및 판정 근거
- 범위 밖(Non-goals): 공개 API와 프록시, 결제와 배송, 운영 용량 외삽, gRPC 및 직렬화 교체
- 유지 사항: worker 수, 기본 전송 설정, 프로덕션 코드와 마이그레이션
- 데이터 경계: 합성 실험과 통합 시험, 운영 트래픽 및 시크릿 미사용

효과가 없다는 것도 결과다.
유효 표본이 기준에 미달하면 판단을 보류한다.

## 변경 범위와 추적

| 근거(사실) | 적용 기준 |
|---|---|
| [FR-038, NFR-002, Q-008, BR-002/INV-001](../01-requirements/requirements-index.md), [D-287](../00-governance/decision-log.md) | 내부 위치 통신 경계, 접수와 완료 및 드롭 구분, 재고 보존 |
| [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md) | 예약 의도 선기록, 202는 처리 중, 응답 유실 시 동일 키와 본문 |
| [ADR-0193](../02-decisions/adr/ADR-0193-low-level-communication-protocols.md), [ADR-0194](../02-decisions/adr/ADR-0194-http-request-total-deadline.md) | 비교 대상 두 조건에 같은 JDK 요청 팩터리 적용 |
| [EXP-170](../03-experiments/EXP-170-location-http-client-prewarmed-randomized.md), [EXP-214](../03-experiments/EXP-214-low-level-communication-protocol-evaluation.md), [EXP-215](../03-experiments/EXP-215-http-request-total-deadline.md) | 선행 협상, 큰 본문, 요청 전체 제한 시간 검증 |
| [운영 가이드의 부하 및 성능 검증](../operations-guide.md), [실험 점검표](../03-experiments/experiment-checklist.md), [변경 증거 기준](../00-governance/change-evidence-standard.md) | 같은 세션 비교, 측정기 비용과 포화 및 자원 한계 공개 |

FR-038 링크는 통신 경계지만 바로 아래 서술은 광고 보정이다.
이 광고 문장을 예약 요건으로 인용하지 않고, 전체 Buyer 세션 수치도 내부 위치 요청량과 구분한다.
`simple=HttpURLConnection`은 과거 구성이다.
EXP-170은 조건별 2회였고 서버 부하가 변동했다.
새 완료 처리량 기준선은 아직 없다.
S3/P2와 300/s는 EXP-214의 입력을 승계했다. [용량 프로필](../01-requirements/capacity-profiles.md)의 읽기 경로 목표나 검증 기준을 못 채운 개선률은 근거로 삼지 않는다.

### 코드에서 확인한 경계(Fact)

#### 접수와 완료

[LocationReservationController.reserve](../../Atlas-application/src/main/java/com/atlas/application/controller/order/LocationReservationController.java)는 `POST /api/internal/order-inventory/reservations`에서 callback 없이 `submit`한다.
이미 예약된 응답은 신규 201과 재전송 200이다. 실패 또는 검토 필요는 409이며, 나머지는 Location이 있는 202다.
[LocationReservationServiceImpl.submit](../../Atlas-order/src/main/java/com/atlas/order/service/impl/LocationReservationServiceImpl.java)은 비동기 설정에서 의도를 기록하고 `PENDING`으로 점유를 풀며 호출자 스레드는 **위치 예약을 직접 실행하지 않는 구조**다.

#### 예약 복구의 순서

[LocationReservationScheduler.poll](../../Atlas-application/src/main/java/com/atlas/application/service/LocationReservationScheduler.java)은 fixed delay로 [ReservationTransitions.recoverDue](../../Atlas-order/src/main/java/com/atlas/order/service/impl/ReservationTransitions.java)를 호출한다.
`claimNextDue → process → processPendingWorkflow → inventory.reserve`는 루프 안에서 순차 실행한다.
[SchedulingConfiguration](../../Atlas-application/src/main/java/com/atlas/application/config/SchedulingConfiguration.java)의 `orderInventoryRecoveryTaskScheduler` 3개 스레드는 예약, 최종 확정, 재입고용이며 같은 예약 poll 세 개가 아니다.

#### 실제 위치 전송

[RemoteLocationClient.reserve/requestFactory/clientFailure](../../Atlas-application/src/main/java/com/atlas/application/provider/location/RemoteLocationClient.java): endpoint 간 공유 `JdkClientHttpRequestFactory`, A=`simple`은 `HTTP_1_1`, B=`jdk`는 `HTTP_2` 선호이며 실제 협상은 별도다.
호출은 `POST /internal/v1/fulfillment-locations/{locationId}/reservations`. 응답 유실과 429 또는 5xx는 재시도 가능한 결과 미확정, 확정 오류 코드는 거절, 그 밖의 영구 오류는 검토로 간다.

#### 애플리케이션과 위치 설정

[앱 설정](../../Atlas-application/src/main/resources/application.yml)은 연결 250ms와 전체 읽기 2초, 비동기 기본값 true를 사용한다.
복구 주기는 1초이고 배치는 100건이다. lease(일정 시간 점유권)는 30초다.
재시도는 기준 1초와 상한 1분으로 최대 8회다. `Rules.reservationUsable`은 잔여 시간이 정확히 10초인 경우도 거부한다.

[위치 설정](../../Atlas-inventory-location/src/main/resources/application.yml)과 [서버 설정](../../Atlas-inventory-location/src/main/java/com/atlas/inventorylocation/config/InventoryLocationServerConfiguration.java)에서 h2c의 기본값은 true다.
첫 본문 버퍼는 2,097,152B이고, 연결당 실행 한도는 40, DB 풀은 10이다. 예약 TTL은 2분이며 만료 처리는 100건/1초 주기다.

#### 이벤트 시각과 수량 보존

[주문 V1](../../Atlas-application/src/main/resources/db/migration/V1__baseline.sql)의 `order_inventory_record_workflow_event`는 상태가 바뀔 때 `RESERVATION_` 접두사 및 workflow별 `aggregate_version`을 쓴다. `occurred_at`은 트리거 내 시각이지 커밋 시각이 아니다. [위치 V1](../../Atlas-inventory-location/src/main/resources/db/migration/V1__inventory_location_reservations.sql), [V3](../../Atlas-inventory-location/src/main/resources/db/migration/V3__seller_scope_inventory_stock.sql)는 위치, 판매자, SKU별 수량 보존과 위치, 키별 유일성을 강제한다.

## 근거와 설계

### 가정(Assumption)과 반증

| 가정 | 근거 | 반증과 후속 선택 |
|---|---|---|
| H1: 연결 공유로 예약 완료당 CPU 감소 가능성 | 위치 서버의 HTTP/2 다중화 지원 | 실제 POST 버전과 연결 중첩, CPU의 짝 비교 |
| H2: 기본 worker가 전송보다 먼저 포화할 가능성 | 배치 100건 뒤 1초 대기, 처리율 상한 `100/(1+배치 소요 초) < 100/s` | claim 증가량, poll 시간, 주문 대기열, 위치 동시성과 미종결 최고 연령 |
| H3: 동일 재고 행이나 DB 연결 대기의 교란 | 단일 SKU 쓰기 집중 | 같은 시각의 `pg_stat_activity.wait_event_type`, 미승인 잠금과 풀 대기, CPU 제한 시간 |

H1에서 중첩이 없다면 CPU 차이가 나도 전송 설정 차이로만 기록한다.
H2에서는 300/s에 대기열이 누적될 가능성을 따로 표시한다.
정상 상태를 보이는 공통 속도를 찾되 처리율만 보고 worker를 늘리지 않는다.
H3는 대기가 함께 늘었다는 관찰만으로 입증되지 않는다.
의심이 남을 때만 SKU 수를 늘린 짝을 별도로 비교한다.

### 선택과 기각

동일한 두 JAR과 동일한 서버에서 클라이언트 설정 **하나**만 바꾼다.
기존 기본값을 유지하며 단위시험만 추가하는 방법은 저렴하지만 비용 질문에 답하지 못한다.
전송과 동시에 worker 수나 데이터 형식을 바꾸면 기여도를 분리하기 어렵다.
별도 부하 생성기를 새로 만드는 대신 기존 실행기에 선택적 계측을 더한다.
계측 비용도 A/A로 분리한다.

## 시각화

```mermaid
sequenceDiagram
    participant K as 합성 요청
    participant A as 주문
    participant D as 주문 저장소
    participant W as 예약 복구
    participant L as 위치
    K->>A: t0, 주문 식별자와 고정 키
    A->>D: 의도 저장 및 점유 해제
    A-->>K: 202는 접수
    W->>D: 기한 도래 건 하나 점유
    W->>L: 같은 위치 키로 예약, 실제 전송 관찰
    alt 정상·잔여 시간 충분
        L-->>W: 예약 번호와 만료 시각
        W->>D: RESERVED 이벤트 커밋 t1
    else 응답 유실
        W->>D: RETRY_PENDING과 다음 시도 시각
        W->>L: 기존 키로 재확인
    else 재고 부족 또는 만료 임박
        W->>D: 실패 또는 보상 경로 기록
    end
    Note over K,L: 도착 집단 기준 마감 시각 C 고정, 최종 잔고는 별도로 대사
```

## 변경 요약과 구현 순서

아래 구현 계약은 이 브랜치의 하네스에 반영했다.
대조 결과를 채우는 작업은 다음 단계다.
원안과 달라진 부분은 다음과 같다.

- 기존 JAR의 동작과 마이그레이션 유지, 프로덕션, 빌드 파일로 기준 소스 비교
- [예약 통합 시험](../../Atlas-application/src/test/java/com/atlas/order/LocationReservationServiceIntegrationTest.java): 잔여 시간 경계 3건과 두 클라이언트의 응답 지연 및 재시도 대조
- [전용 스택 관리](../../load-tests/reservation-transport/stack.py): 기존 실행기의 오류 무시와 조기 종료를 피하는 별도 분기
- 웜업 분리: 만료 대기 125초(추정) 후 수량 복원 확인, 추가 12초(추정) 중 마지막 10초의 유휴 CPU 기록
- [장애 대조](../../load-tests/reservation-transport/faults.py): 최초 완료 기록 실패, 주문 JVM 재기동 뒤 같은 키로 복구 확인
- [SQL](../../load-tests/reservation-transport/audit.sql)과 [분석기](../../load-tests/reservation-transport/analyze.py): 늦은 커밋 보관, 이벤트 버전과 마감 시각 검증
- 계측 보호선(추정): 접수 p99 절대 변화율 >10% 또는 완료율 차이 >0.5%p 시 판정 보류

접근 로그에는 합성 위치 키만 추가했다.
인증 헤더와 본문은 수집하지 않는다.

### 1. 증거 분석과 고정 데이터

대상: 신규 `load-tests/reservation-transport/analyze.py`, `test_analyze.py`

표준 라이브러리로 입력 manifest, 시계, 요청, 이벤트, 재고, CPU를 검증한 뒤에만 통계를 낸다.
먼저 역순 이벤트, 중복 키, 누락 시각, 분모 0, 폴백, TTL 경과, 드롭 경계의 작은 고정 데이터로 실패 시험을 만든다.

### 2. 합성 요청 추적

대상: [hot-sku-coordinator.js](../../load-tests/hot-sku-coordinator.js)

`TRANSPORT_AUDIT=1`일 때만 측정 구간에서 `k6/execution`의 `scenario.iterationInTest`로 합성 주문, 키를 만든다.
한 실행기만 사용한다.
본문은 기존 판매자, SKU, 위치, 수량 1. `http.post` 직전, 직후 epoch ms, 합성 주문 ID, 시도 번호, status, 응답 workflow ID(있을 때), 오류 분류만 남긴다.
인증, 원문 출력 금지. 기존 `coordinator_submit_latency_reserved`는 polling을 해도 POST 지연이므로 완료 지연에 쓰지 않는다.

### 3. 격리 설정과 JVM 계측

대상: 신규 `load-tests/reservation-transport/compose.audit.yaml`, `ProcessProbe.java`

격리된 주문 PG에만 `-c track_commit_timestamp=on`, 양쪽 JVM에 동일한 실험용 읽기 전용 `-javaagent`와 `spring.datasource.hikari.register-mbeans=true`를 전달한다. probe는 JDK 25만 사용해 `premain`에서 1초 간격으로 `OperatingSystemMXBean.getProcessCpuTime()`(ns), Hikari Pool MBean의 대기, 활성, 유휴 수, 시각과 JVM 시작 식별자를 CSV로 쓴다.
계측 시 클래스 변환, 원격 JMX는 쓰지 않는다.
위치 [빌드](../../Atlas-inventory-location/build.gradle)는 Prometheus registry를 직접 선언하지 않으므로 endpoint 유무를 전제하지 않는다.

### 4. 위치 접근 기록

대상: 같은 override와 [compose-hot-sku-coordinator.yaml](../../load-tests/compose-hot-sku-coordinator.yaml)

[기존 access log 예](../../load-tests/fault-injection/compose.yaml)를 참조해 location에만 `%{begin:msec}t %{end:msec}t %m %U %s %H %{remote}p %{Idempotency-Key}i` 기록. 실제 예약 POST만 필터링하고 scheme, 서버 설정, health GET을 증거로 쓰지 않는다.
내부 클라이언트 하나의 source port와 시각으로 동시 연결 추정, ms 해상도 내 겹침은 미확정이다.

### 5. 전용 진입점

대상: [run-hot-sku-coordinator.sh](../../load-tests/run-hot-sku-coordinator.sh)

opt-in일 때만 전용 실행기에 위 override를 지정한다.
기존 `run_k6`의 오류 무시를 보완해 실제 종료 코드, OOM, summary 유무를 검증한다. `warm_pending=0` 필수. 기존 측정기는 k6 종료 때 멈추고 settle이 일찍 끝날 수 있다.
별도 측정기를 고정 마감까지 유지하고 프로젝트 종료 **전** 양쪽 DB를 읽어 내보낸다.
기존 실행의 opt-out 동작은 그대로 둔다.

### 6. 실행 단계와 DB 조회

대상: 신규 `load-tests/reservation-transport/run.py`, `audit.sql`

`--phase pilot/pairs/faults/report`, `--seed`, `--out`, `--pairs`, `--rates`를 받는다.
고유 프로젝트, 배타 실행, 소스/JAR SHA 검증, probe 빌드, 수집, 각 조건 실행, 판정 순서를 맡긴다.
구동 전 `SHOW track_commit_timestamp`와 측정기의 양수 증가, MBean 존재를 확인한다.
실패 시 수치 대신 무효 사유를 반환한다.

### 7. 실험 등록

대상: `docs/03-experiments/`의 새 EXP, [트래픽 인벤토리](../03-experiments/traffic-scenario-inventory.md)

EXP-218로 등록한다.
문제→기준선→변경→결과→검증→한계 순으로 기록한다.
기존 ADR은 기본값 전환을 별도로 결정할 때만 후속 결정과 연결한다.

배포 API, 오류 코드, GET 부작용, 테이블, Flyway, 응답 계약 변경은 없다.
신규 probe는 합성 부하 전용으로만 컴파일, 마운트하고 애플리케이션 JAR에는 넣지 않는다.
동일한 probe가 불가능하면 CPU 비용을 Docker 평균 %로 대체하지 않고 중단한다.

## 검증

### 실행 조건과 사전 등록(이 절의 실험 수치 전부 추정)

#### 1. 동일 자원 한도

격리된 로컬 환경에서 앱 1(3 CPU/2GiB), 위치 1(1/1GiB), 주문 PG 1(2/2GiB), 위치 PG 1(1/1GiB), Mailpit 0.25 CPU, k6 1(1/3GiB)을 고정한다.
기본 할당 합계 **계산** 8.25 CPU, 점검표 여유 2 CPU를 더해 최소 11 vCPU를 확보하거나, 불충분하면 두 조건 모두 동일한 별도 제한을 사전 등록하고 원 프로필과 섞지 않는다.
컨테이너 이미지 digest, VM 메모리, JDK, 커밋, 두 JAR 해시, 백그라운드 부하와 GC, CPU throttling을 보관한다.

#### 2. 전송 조건과 테스트 데이터

A=`LOCATION_HTTP_CLIENT=simple` / B=`jdk`. 양쪽 모두 h2c 서버 활성, 동일한 250ms, 2초, 주 DB 풀 최대 10씩, 비동기 true, 과부하 거절 critical 8, `GATE=off POLL=0 APP_REPLICAS=1 GENERATORS=1`. [DatabaseReservationStatusRepository](../../Atlas-order/src/main/java/com/atlas/order/repository/DatabaseReservationStatusRepository.java)의 `reservation-status-read`는 주문 DB의 별도 풀(최대 5, 최소 유휴 1)이다. `POLL=0`이어도 풀 존재와 실제 사용은 다르다. probe는 주 풀별 이름을 구분하고, 별도 풀은 직접 생성되어 JMX 등록은 별도 확인이 필요하므로 실제 DB 연결 합계와 설정 상한을 별도로 기록한다.
다른 JVM, 부하 테스트와 병행하지 않는다.
한 쌍은 같은 합성 데이터와 키 순서, 조건마다 새 DB, JVM, 프로젝트, 예열/측정은 서로 다른 RUN_ID, SKU다.
시드 20261216과 발생 순번으로 쌍별 RUN_ID, orderId 매핑을 고정한다.
동일 키를 반복 회차의 다른 DB에 보내도 서로 섞지 않는다.

#### 3. 웜업과 재고 만료

1 SKU, 재고 1,000,000, 1주소, 1주문당 1개, 콜백 없음. 각 조건에서 성공, 재고 부족 경로를 별도 SKU로 예열 후 `WARMUP_DURATION=60s`, `WARMUP_RATE=ceil(rate/2)`, `WARMUP_SETTLE=1`. 예열 예약도 2분 뒤 만료되어 측정에 개입한다.
예열 코호트의 만료, 잔여량을 양쪽에서 분리하고, 만료량이 다르면 예열 종료 후 만료 처리 완료까지 양쪽 동일 고정 휴지기를 둔 재현 쌍으로 확인한다.

#### 4. 공통 정상 속도

300/s부터 150, 75, 50, 25/s 순으로 A와 B를 함께 내려간다.
측정 120초, 뒤 60초는 **신규 입력 없이** 관찰한다.
기본 VU 300, 최대 500, `rate × 관찰한 POST p99(초)`와 비교해 부족하면 전 조건 재설정한다.
생성기 평균, 최대 CPU 각각 할당량의 80% 이하, 드롭률 0.1% 미만, 5초 버킷 완료 처리량의 앞뒤 절반 차이 5% 미만, 마감 미종결 0인 가장 높은 공통 속도를 본 실험 전에 고정한다.
300/s의 계획 입력은 **계산** 36,000건이며 실제 제공량과 별도로 적는다.
조건이 하나도 안정적이지 않으면 더 낮은 속도로 새 사전 등록을 하고 최초 실패도 공개한다.

#### 5. 계측 대조와 반복 순서

선택 속도에서 계측 꺼짐/켜짐의 A 대조로 수집 비용, 포화 여부를 확인하고 동일 계측 A/A 3쌍으로 잡음 폭을 기록한다.
유효 A/B 최소 10쌍, AB, BA 각 5쌍의 순서를 고정 시드로 섞는다.
무효 장비 회차는 쌍 전체를 같은 순서로 새로 수행한다.
정합성 위반, 애플리케이션 오류, 갑작스러운 backlog 증가는 장비 실패로 빼지 않는다.
생존한 좋은 결과만 선택하지 않는다.

### 관찰 창과 상태 대사

#### 관찰 시작과 마감

`S`는 측정용 입력 시작 시각(k6 측정 시나리오 시작, 컨테이너 기동 전 shell 시각 아님), `C=S+120초+60초`. `[S,S+120초)`에 시작한 첫 POST를 주문 식별자로 고정한다.
시작 전후의 k6, JVM, 주문 DB 시계를 왕복 표본으로 비교하고 시간차 상한 5ms(추정)를 넘거나 음수 지연이 나오면 지연 수치를 무효화한다.
마감 이후 안정화를 더 보더라도 C를 움직이지 않는다.

#### 제공량과 상태 교차 집계

고유 논리 요청과 드롭을 더한 `offered = 시작한 고유 논리 요청 + dropped_iterations`를 계획값과 시작·종료 로그에 대조한다. 재시도 건수는 별도 집계한다.
네트워크 단절, 503에도 행이 남기도 하므로 입력을 왼쪽에 놓고 DB와 대조한다.
HTTP 축(200/201/202/409/429/503/기타, 전송 실패/드롭)과 업무 축(최초 완료/확정 실패/검토 필요/취소/미종결/행 없음/드롭)을 교차 집계한다.
각 축의 합이 `offered`와 같아야 한다.

#### 커밋 시각 확인 예시

아래는 주문 DB의 마감 기준을 설명하는 예시다.
실제 `audit.sql`의 psql 변수는 `run_id`와 `orders`이며 `cutoff`는 분석기가 내보낸 자료에 적용한다.
먼저 해당 집단 이벤트의 commit timestamp 누락 건수가 0인지 검사한다.
누락, 동일 키의 복수 workflow, 상태 버전 공백은 모두 분석 중단이다. `order_inventory_event`의 `occurred_at`과 커밋 차이를 별도로 보존한다.

```sql
WITH e AS (
  SELECT w.idempotency_key, w.order_id, w.workflow_id,
         x.aggregate_version, x.event_type, x.occurred_at,
         pg_xact_commit_timestamp(x.xmin) AS committed_at
  FROM order_inventory_reservation_workflow w
  JOIN order_inventory_event x USING (workflow_id, order_id)
  WHERE w.idempotency_key LIKE (:'run_id' || '-%')
)
SELECT *, min(committed_at) FILTER (WHERE event_type='RESERVATION_RESERVED')
          OVER (PARTITION BY workflow_id) AS first_reserved
FROM e WHERE committed_at <= :'cutoff'::timestamptz
ORDER BY workflow_id, aggregate_version;
```

#### 완료 수와 지연

마지막 상태는 마감 전 **가장 큰 aggregate_version**으로 읽는다.
첫 예약 커밋 `t1≤C`인 고유 workflow 수를 R로 둔다. `R/120초`는 해당 도착 집단의 마감 완료 처리량, `R/offered`는 완료율이다.
지속 처리율은 측정 120초 안에 실제 커밋된 수/120초로 따로 표기한다.
지연은 `t1−t0`의 회차별 p50, p95, p99, 미종결은 `C−t0`의 검열 표본과 최고 연령을 별도 보고한다. `R=0`이면 비용 미정, 채택 불가다.

#### 완료당 CPU 비용

`비용 = 1,000 × (ΔappCpuNs + ΔlocationCpuNs) / (10^9 × R)` core-seconds. S와 C를 양옆에서 감싼 1초 표본으로 각 누적치를 선형 보간하고, 양 끝 표본으로 최소, 최대 민감도도 남긴다.
재기동, 카운터 리셋, 2초 초과 공백(추정)이면 비용을 폐기한다.
유휴 비용을 임의로 빼지 말고 별도 표에 둔다.

#### 주문과 위치 재고 대사

양쪽 DB를 직접 JOIN하지 않는다.
주문의 `order_inventory_location_command.remote_reservation_id`, 위치의 `inventory_reservation.reservation_id`와 `order_id`, 위치, 판매자, SKU별 `inventory_reservation_item`을 로컬에서 연결한다.
첫 예약 도달과 **현재 유효한 재고**는 다르다.
TTL 120초보다 긴 관찰 창에서는 `EXPIRED`도 정상이다. `inventory_location_stock`의 `initial_capacity=available_quantity+reserved_quantity+claimed_quantity`, 각 값 비음수, 활성 예약 수량 합과 reserved_quantity 일치, claim 없는 본 실험에서 claimed_quantity=0을 확인한다.
전체 누적 R과 현재 reserved_quantity를 동일시하지 않는다.

#### 실제 협상과 연결 중첩

위치 예약 POST의 `%H` 로그를 미리 HTTP/1.1 강제, 실제 h2c 조건으로 교정한다.
B에서 HTTP/1.1 폴백, 로그 결손, 건강 확인만 존재, 실제 예약 호출 0건은 HTTP/2 측정 실패다.
HTTP/1.1 101은 같은 포트와 합성 위치 키에 2초 안의 HTTP/2.0 요청이 대응될 때만 별도 전환 기록으로 인정한다.
101 전환은 예약 완료와 연결 동시성 계산에서 제외한다.
연결별 동시 요청 수는 종료를 먼저 반영하는 반개구간으로 계산하고, 최초 업그레이드 로그 표현이 모호하면 해당 실행을 판정하지 않는다.

### 시험 표(주 실험과 오류 주입은 별도 데이터)

| 구분 | 입력, 단계 | 기대 결과와 불변식 | 관찰, 복구 |
|---|---|---|---|
| 정상 | 새 키 1개 → 202 → 첫 poll → 상태 조회 | PENDING 뒤 RESERVED 1회, 위치 수량 1개만 점유 | 키별 이벤트, 커밋, 재고, 응답 지연 |
| 경합, 재전송 | 동일 키와 본문을 동시에 2회, 뒤늦은 응답 이후 다시 전송 | 응답 순서와 무관하게 workflow 1개, 위치 효과 1개 | 같은 키로 상태 확인, 다른 본문 충돌은 새 주문에서 제외 |
| 소진 | 재고 1개에 서로 다른 주문 2건 | 한 건만 예약, 나머지는 확정 거절 및 보상, 음수와 이중 점유 0 | HTTP와 업무 실패 분리, 다음 실행은 새 DB |
| 부분 실패, 시간 초과 | 기존 통합시험 대역으로 위치 커밋 뒤 응답 유실, 2초 초과, 지연된 응답 순서 역전 | RETRY_PENDING 후 기존 키로 재수렴, 이전 점유자의 상태 덮어쓰기 차단 | attempt_count, last_error_code, lease_token은 값 대신 소유 일치만 기록, 소진 시 NEEDS_REVIEW 분리 |
| 만료 | 실행 시각 기준 잔여 10초−1ms, 정확히 10초, +1ms의 고정 시계 응답 | 앞 두 건 보상, 마지막만 완료 가능, 만료와 최초 완료 구별 | 만료, 해제 이벤트, 원격 expires_at, 복구 후 잔고 |
| 재기동, 교체 | 합성 DB 유지, 위치 성공 직후 주문 JVM 재기동, 별도 조건에서 위치 h2c 비활성으로 교체 | lease 만료 후 같은 키로 수렴, h2c 비활성 B의 폴백 무효 | 시작 식별자와 미종결 목록, 기본 A로 복귀, 주 비교에서 제외 |
| 포화, 순서 | 300/s 탐색, 전송 실패, 연속 DB 대기, 분석기 입력 이벤트 순서 뒤섞기 | 큐 증가와 지연을 보존, 버전 정렬로 같은 R, 마감 뒤 커밋은 R 제외 | poll 시간, 위치 호출 중첩, 잠금, CPU, 드롭, 포화 회차 별도 표 |

### 실행할 명령

아래는 선행 검증 명령이다.
이번에 실행한 명령과 결과는 [EXP-218](../03-experiments/EXP-218-reservation-http-transport.md#로컬-검증-결과)에 구분해 기록했다.
PostgreSQL 통합 시험은 전용 실행 순번에서 4개 suite를 검증했다.
`git diff`가 애플리케이션 차이를 보이면 비교를 중단하고 같은 기준을 다시 준비한다.

```sh
BASE=5d9d63ac27686c341274003c651ff2b2214ff9a0
git diff --exit-code "$BASE" -- ':(glob)Atlas-*/src/main/**' ':(glob)Atlas-*/build.gradle' build.gradle settings.gradle gradle
java -version
docker compose version
./gradlew --no-daemon :Atlas-application:bootJar :Atlas-inventory-location:bootJar
shasum -a 256 Atlas-application/build/libs/Atlas-application.jar Atlas-inventory-location/build/libs/Atlas-inventory-location.jar
./gradlew --no-daemon :Atlas-application:test --tests '*RemoteLocationClientTest' --tests '*RemoteLocationClientCellGuardTest' --tests '*LocationReservationControllerTest'
./gradlew --no-daemon :Atlas-application:test --tests '*LocationReservationServiceIntegrationTest' --tests '*ReservationEventTriggerIntegrationTest'
./gradlew --no-daemon :Atlas-inventory-location:test --tests '*InventoryLocationHttp2Test' --tests '*InventoryReservationIntegrationTest'
bash -n load-tests/run-hot-sku-coordinator.sh
```

아래 명령 중 분석기 고정 데이터 시험은 통과했다.
11 vCPU 및 10GiB를 요구하는 정본 성능 단계와 전체 `check`는 미실행이다. 합성 A/B의 전송, 마감과 재고 대사는 [EXP-218의 기능 검증](../03-experiments/EXP-218-reservation-http-transport.md#기능-재현과-gui-증거)에 남겼다. `run.py`가 probe 컴파일, manifest 고정, 고유 출력 경로, 대조 실행, 분석을 호출한다. `pilot`이 고정한 공통 속도가 없으면 `pairs`는 거부한다. `faults`는 위 표의 별도 합성 실행과 기존 통합시험 결과를 모아 판정한다.

```sh
export ATLAS_LOCAL="$PWD/.local"
RUN="$ATLAS_LOCAL/out/issue-1333/$(date -u +%Y%m%dT%H%M%SZ)"
python3 -B -m unittest discover -s load-tests/reservation-transport -p 'test_*.py'
python3 -B load-tests/reservation-transport/run.py --phase pilot --seed 20261216 --rates 300,150,75,50,25 --out "$RUN"
python3 -B load-tests/reservation-transport/run.py --phase pairs --seed 20261216 --pairs 10 --out "$RUN"
python3 -B load-tests/reservation-transport/run.py --phase faults --seed 20261216 --out "$RUN"
python3 -B load-tests/reservation-transport/run.py --phase report --seed 20261216 --out "$RUN"
./gradlew --no-daemon check
```

### 판정과 증거

#### 비용 절감 목표

**추정 목표:** 각 쌍의 `1−비용B/비용A` 중앙값 ≥10%, 쌍 단위 복원 추출 10,000회(추정, seed 20261216)로 만든 95% 구간의 하한 >0. A/A 잡음이 이 효과와 겹치거나 부호가 순서별로 뒤집히면 미확정이다. p95, p99는 각 실행에서 계산한 뒤 쌍별 비율로 비교하고 평균의 평균은 쓰지 않는다.

#### 정합성과 지연 보호선

**추정 보호선:** 쌍별 p95, p99 악화율 중앙값 각각 ≤5%, 10%, 완료율 하락과 예상 밖 실패율 증가 각각 ≤0.5%p. 개별 회차 위반과 범위도 공개하고 반복되는 편차는 채택 보류다.
예상 밖 실패는 서로 다른 논리 요청의 전송 실패, 예기치 않은 HTTP 오류, 업무 실패, 검토 필요의 합집합/제공량이며 드롭과 예상 거절은 별도 보고한다.
초과, 이중 예약은 어느 조건에서든 0건이어야 한다.

#### 기본값 유지 조건

CPU가 줄지 않거나 보호선을 넘으면 기본값 유지. 통계, 관측 불충분은 미확정, 기준 충족조차 **기본값 변경 제안의 근거**일 뿐 자동 반영이 아니다.

#### 증거 목록과 보존 경계

`$RUN/<pair>/attempt-N/<순서>-<조건>/`에 manifest, 요청, 이벤트, 재고 CSV, 프로토콜별 접근 통계, JVM, DB 표본, `summary.json`, `report.json`, `invariant.json`, 별도 `$RUN/faults/`의 JUnit XML, 실패 분류와 배제 사유를 남긴다.
합성 주문→workflow→위치 호출→완료의 구간 추적은 로컬 파일에서만 연결하고 ID를 지표 태그로 쓰지 않는다.
로그에는 합성 위치 키 외의 헤더, 서비스 토큰, 실사용자 데이터를 남기지 않는다.

## 위험, 후속 작업

### 관측과 알림

관측, 알림: [LocationReservationScheduler](../../Atlas-application/src/main/java/com/atlas/application/service/LocationReservationScheduler.java)의 `atlas.order.inventory.recovery.claimed`, `atlas.order.inventory.recovery.duration`, `atlas.order.inventory.recovery.oldest_due_age_seconds`, `atlas.order.inventory.needs_review`를 5초 버킷(추정)으로 수집한다.
신규 검토 행 또는 복구 poll 실패가 발생하면 분석 보고서에 즉시 표시하고 주문 이벤트, 시각별 위치 호출, DB 대기를 합성 주문 단위로 따라간다.
타임아웃이 발생해도 자동 재주문하지 않는다.

### 미결 질문

미결(Open question): 실제 호출 겹침이 있는가? 마감 뒤 TTL 만료를 제외한 유효 예약 비율도 같은 방향인가? 계측으로 순위가 바뀌는가? 각각 중첩 분포, 별도 만료 대사, 계측 A/A로 답한다.
겹침이 없더라도 본 경로의 무효과는 답이 되며, 인위적 병렬화는 새 질문이다.

### 위험과 롤백

위험/롤백: 중복, 초과 예약 또는 상태 행 누락을 발견하면 신규 입력을 멈추고 시각, 버전, 점유, 원장 대사를 먼저 보존한다.
이미 시작한 복구는 제한된 관찰 창까지 지켜보고 미해결 건은 분리한다.
운영자의 강제 상태 수정, 직접 재고 복원은 하지 않는다.
잘못된 B 설정은 실험 프로젝트만 중단하고 A 설정과 동일 JAR로 새 프로젝트를 기동한다.
다른 프로젝트, 사용자 DB, 공유 볼륨 정리는 금지한다.

### 의존성

의존성: [#1336](https://github.com/Neo1228/ATLAS/issues/1336)과 DB 연결 예산, [#1337](https://github.com/Neo1228/ATLAS/issues/1337)과 재기동 관찰 방식, [#1334](https://github.com/Neo1228/ATLAS/issues/1334)와 scheduler, 측정 자원을 공유한다.
선행 구현은 없고 풀, worker 변경 전 기준을 고정한다.
이들 부하 실행을 같은 호스트에서 동시에 수행하지 않는다.

## 검토 체크리스트

- [ ] 두 JAR과 입력 및 자원 동일성, 서로 다른 실제 전송의 증거
- [ ] 정상, 경합, 실패, 마감 경계 시험과 미협상 음성 대조 기록
- [ ] 제공량과 상태 및 재고 대사, 고정 창의 비용과 검열 표본 공개
- [ ] 유효 쌍, 무효 사유, 순서, 신뢰구간, 무효과 기록과 [PR 검토 항목](../../.github/PULL_REQUEST_TEMPLATE.md) 연결

## RDD 기록

**이력서 한 줄 초안(예상, 추정, 성과 미확정):** 주문 접수와 실제 재고 확보 간 차이 → 순차 복구 대기와 전송 비용을 분리 → 동일 환경의 교차 실험과 마감 대사 선택 → 완료율, 꼬리 지연을 보호하며 예약당 CPU 10% 절감 가능 여부 검증 목표

1. 판정 시점: 접수 p99 대신 최초 예약 커밋과 고정 마감 시각을 사용한 이유
2. 대안: 위치 호출이 한 번에 한 건일 때 worker 구조부터 바꾸지 않은 이유
3. 장애 판단: 위치 성공 뒤 응답 유실과 만료가 겹칠 때 완료와 보상 및 중복을 가르는 기록
