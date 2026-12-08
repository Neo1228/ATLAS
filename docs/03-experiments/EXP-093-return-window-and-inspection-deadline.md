# EXP-093: 반품 기간과 검수 마감 강제 여부 (사전 등록)

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** 사전 등록, 실행 0건

**고정 규칙:** 이 커밋 이후 결과는 같은 파일 뒤 절에 추가, 이 절은 미수정

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | - |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Pre-registered; zero runs executed |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 해결할 문제

- [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md) 결정: 7일, 5영업일을 V1 설정 기본값으로 확정
- 승인 범위: 법률/Seller 계약 승인 아님(아래 G5)
- 사전 등록 기준선 `82345acd`의 `OrderReturnServiceImpl.request`: 배송 완료 여부만 확인, `delivered_at` 경과 시간 검사 0건
- PostgreSQL 경계 행렬: 기간 밖 6/6 수락
- 영향 주문 수: 외부 차단, 운영 `order_shipment`/`order_return` 읽기 전용 집계 미제공
- V1 적용: 새 반품에 설정 기간 검사
- 재검토 조건: 운영자 비식별 집계 입력 제공 시 영향 건수 산출

## 코드에서 확인한 사실 (실행 전)

- 반품 줄마다 `resolveShipment`: DELIVERED 출고 정확히 1건 선택
  - 출고 행 `delivered_at`, `status='DELIVERED'` 시 NOT NULL CHECK(`V1__baseline.sql`의 `order_shipment_timestamps_check`)
  - 새 컬럼 필요성 0건
- 수령 시각: `order_return.received_at` 기존 저장, `receive`는 이미 RECEIVED이면 행 재기록 0건
- 요청 시각: `lockOrder`(행 잠금) 안에서 `clock.instant()` 읽기
  - `Clock`: `ClockConfiguration`의 `Clock.systemUTC()` 빈
  - 통합 테스트 `@Primary` 조정 가능 Clock 선례: `BuyerFlowIntegrationTest`
- 같은 idempotency key 재전송: 상태 검사보다 먼저 기존 반품 반환(코드 읽기)

## 정의 (실행 전 고정)

- **반품 기간**
  - 설정: `atlas.order.return.window`(기본 `P7D`, 정확히 168시간)
  - 기준: 반품 줄의 출고 `delivered_at`
  - 경계: 포함, `요청 시각 <= delivered_at + window`이면 수락
  - 비교: 마이크로초 절사된 같은 `now`
- **영업일**
  - 범위: 월~금, 공휴일 **미지원**
  - 공휴일 영향: 마감이 실제보다 빠른 쪽, 알림 조기
  - 달력: `atlas.order.return.business-zone`(기본 `Asia/Seoul`)
- **검수 마감**
  - 마감일: 수령 시각 현지 날짜에서 N영업일 뒤
  - 마감 시각: 마감일 다음 날 00:00(배타적 끝)
  - 주말 수령: 다음 월요일이 1영업일
  - 초과 판정: `now >= dueAt`이고 상태 RECEIVED
- **초과 처리**
  - 표시/집계 gauge만, 상태 변경 0건
  - 자동 승인/자동 환불 0건, 늦은 검수 차단 0건

## 가설

- 각 가설: 반증 관측, 지표, 기대값, 결정 함께 기록
- "기준선": `origin/main` 코드, "변경 후": 이 브랜치, 같은 시험

| ID | 가설 | 반증 관측 | 지표와 기대값 | 결정 |
| --- | --- | --- | --- | --- |
| H1 | 기준선 기간 검사 부재 | 8/30/400일 중 1건이라도 거절 | 기준선 수락 6/6 | 문제 실재 확인 |
| H2 | 기간 밖 요청 409 거절 | 거절 뒤 행/환불 행/재고 변화 | 거절 4/4, 부작용 0 | 구현 유지 |
| H3 | 경계 포함 | 세 지점 중 1건 불일치 | 받음 2/2, 거절 1/1 | ADR-0089 확정 |
| H4 | 반품 줄 출고 기준 | 혼합 요청 부분 저장 | 3개 요청 일치 | 출고 단위 확정 |
| H5 | 만료 뒤 같은 key replay | 같은 key 재전송 409 | 재전송 1/1 원응답 | 검사 위치 확정 |
| H6 | 잠금 뒤 시계 읽기 | 대기 후에도 수락 | 반복 5회 거절 | 시계 위치 고정 |
| H7 | 경계 동시 요청 수량 유지 | 성공 수 3 아님 | 위반 0/30 | 상한 10% 주장 |
| H8 | 영업일 마감 주말 skip | 날짜 표 불일치 | 표 지점 전부 일치 | 규칙 확정 |
| H9 | 마감 배타적 끝 | 두 지점 중 1건 불일치 | 일치 2/2 | 경계 확정 |
| H10 | 초과는 표시만 | 상태/환불 행 변화 | gauge=2, 환불 0 | ADR-0085 확인 |
| H11 | 재검수 마감 불변 | dueAt 변화 | 값 불변 | 마감 기준 확정 |
| H12 | 설정 범위 거절/기본값 일치 | 범위 밖 통과/불일치 | 전 지점 거절/일치 | `AdmissionLimits` 패턴 |
| H13 | flag 롤백 | 끈 뒤 거절/켠 뒤 수락 | 수락 1/1, 거절 1/1 | ADR-0089 기록 |

### 가설 상세

- **H1**
  - 가설: 기준선은 배송 후 8일/30일/400일 요청도 수락
  - 반증: 셋 중 하나라도 거절
  - 기대: 기준선 수락 6/6(지점 6개 전부)
  - 결정: 문제 실재 확인 후 H2 진행, 기준선 거절 시 문제 정의 수정
- **H2**
  - 가설: 변경 후 기간 밖 요청은 HTTP 409 `RETURN_WINDOW_EXPIRED` 거절, 부작용 0건
  - 반증: `order_return` 행 생성, 환불 요청 행 생성, 재고 변화, 다른 코드
  - 기대: 7일+1초/8일/30일/400일 거절 4/4, 부작용 0
  - 결정: 구현 유지, 부작용 1건이라도 발생 시 중단
- **H3**
  - 가설: 6일 23:59:59와 정확히 7일 수락, 7일+1초 거절
  - 반증: 세 지점 중 하나라도 기대와 차이
  - 기대: 받음 2/2, 거절 1/1
  - 결정: 포함/배타 결정을 ADR-0089에 확정, 불일치 시 경계 정의 수정
- **H4**
  - 가설: 기준 시각은 반품 줄이 속한 출고의 `delivered_at`(분할 출고)
  - 조건: 출고 A(0일), B(5일), 지금 9일이면 A 줄 거절, B 줄 수락
  - 혼합 요청: 전체 거절, 부분 저장 0건
  - 반증: 혼합 요청 행 생성, A 줄 수락, 주문 단위 `fulfillment.delivered_at` 기준과 미구분
  - 기대: 3개 요청 결과 일치, 주문 기준이면 B 줄도 거절(구분 가능 시나리오)
  - 결정: 출고 단위 기준 확정, 불일치 시 주문 단위 재검토
- **H5**
  - 가설: 이미 접수된 반품의 같은 key 재전송은 기간 경과에도 원래 응답 반환
  - 반증: 기간 경과 뒤 같은 key 재전송 409
  - 기대: 재전송 1/1 원응답, 다른 key의 같은 줄 거절
  - 결정: 검사 위치를 idempotency 확인 뒤로 확정
- **H6**
  - 가설: 시계는 행 잠금 획득 뒤 읽기
  - 조건: 다른 트랜잭션의 주문 행 보유 중 대기, 대기 중 시계가 경계 통과 시 거절
  - 반증: 대기 후 경계 통과에도 수락
  - 기대: 반복 5회 모두 거절, 잠금 앞 시계 읽기 변이 시 수락/시험 실패
  - 결정: 시계 읽기 위치를 규칙으로 고정
- **H7**
  - 가설: 같은 순간 경계 동시 요청에도 수량 한도/기간 검사 유지
  - 조건: 경계 정확히에서 8개 스레드 1개씩(수량 3), 성공 3, 수량 충돌 5, 기간 오류 0
  - 반증: 성공 수 3 아님, 기간 오류 혼입, 초과 수락
  - 기대: 라운드 n=30 위반 0, 위반율 상한 3/30=10%(95%, rule of three)
  - 결정: "10%보다 크지 않다"만 주장
- **H8**
  - 가설: 영업일 마감은 주말/금요일 건너뜀
  - 조건: 금요일 수령+5영업일=다음 주 금요일, 토요일 수령+5=다음 주 금요일, 금요일 수령+2=화요일
  - 반증: 날짜 표 일치 실패
  - 기대: 표 지점 전부 일치, 달력 함수는 표 기반 단위 시험이라 n=지점 수
  - 결정: 규칙 확정
- **H9**
  - 가설: 마감 경계는 배타적 끝, 마감 1초 전 미초과, 정각 초과
  - 반증: 두 지점 중 하나라도 다름
  - 기대: 일치 2/2
  - 결정: 경계 확정
- **H10**
  - 가설: 초과는 표시만, 초과 RECEIVED 반품은 판매자 목록 `inspectionOverdue=true`
  - 조건: 상태 자동 변경 0건, 환불 생성 0건, 늦은 검수 정상 동작
  - 반증: 시간 경과만으로 상태/환불 행 변화, 늦은 검수 거절, gauge/목록 불일치
  - 기대: 초과 2건/정상 1건 시나리오에서 gauge=2, 환불 행 0, 늦은 검수 후 환불 1
  - 결정: 자동 승인/자동 환불 0건을 ADR-0085 결정으로 코드 확인
- **H11**
  - 가설: 재검수 재시도(환불 송금 실패 뒤)는 마감 리셋 0건
  - 반증: `received_at`/`inspectionDueAt` 재시도 뒤 변화
  - 기대: 값 불변
  - 결정: 마감 기준을 수령 시각으로 확정
- **H12**
  - 가설: 설정 범위 밖 값은 시작 시 거절, yml 기본값/코드 기본값 동일
  - 반증: 범위 밖 값 통과, yml 값/코드 상수 불일치
  - 기대: 거절 지점 전부, 값 일치
  - 결정: `AdmissionLimits` 패턴 유지
- **H13**
  - 가설: `atlas.order.return.window-enforced=false`면 이전 동작(400일 요청 수락) 복귀
  - 조건: 다시 켜면 거절
  - 반증: 끈 뒤 거절, 켠 뒤 수락
  - 기대: 끈 상태 수락 1/1, 켠 상태 거절 1/1
  - 결정: 롤백 절차를 ADR-0089에 기록

## 통제 (control)

- **변경 없음 통제:** 기간 안 요청(1일)은 기준선/변경 후 모두 수락 필수, 위반 시 정상 반품 회귀
- **음성 통제:** 기준선의 8일/30일/400일 수락이 "탐지기가 문제를 본다"는 증거
  - 시험 하네스가 거절을 못 보는 버그 가능성 대비, 변경 후 거절 관측과 기준선 수락 관측 병기
  - 새 시험마다 규칙 파괴(변이) 후 실패 확인, `cmp`로 복원 확인
- **전후 비교:** 같은 시험 본문, Testcontainers PostgreSQL `postgres:18.6`, 결제 가짜 `PayPalIntegrationTestSupport`, 같은 Clock 조작
  - 시간 의존 결과는 조정 가능 Clock 값, 실제 시계/호스트 부하 영향 0건

## 표본 크기

- 경계/영업일(H2~H5, H8~H11, H13): 결정적 함수 지점 시험, n=지점 수
  - "경계 1회 일치"는 규칙 증명 아님, 규칙 파괴 변이로 시험 실패 확인
- H6: 결정적 시나리오 5회 반복, 잠금 보유 스레드 순서는 `CountDownLatch` 고정
  - 0/5 위반율 상한 3/5=60%, 근거는 반복 횟수 아닌 변이 시험 실패
- H7: 동시성 확률 시험, n=30 라운드(라운드마다 새 주문)
  - 0/30 위반율 상한 3/30=10%
  - 성격: 직렬화 `lockOrder`(`SELECT ... FOR UPDATE`) 의존 구조 확인, 증명 아님
- 시간(ms): 공유 Mac 값, 맥락 전용, 결론은 개수/불변식, 실행 전후 `uptime` 기록

## 혼란 요인 목록 (사전 작성)

| 요인 | 배제 방법 |
| --- | --- |
| 실제 시계/Clock 조작 혼입 | 같은 `@Primary` Clock 빈 1개, `set` 외 시계 이동 0건 |
| 마이크로초 절사 경계 어긋남 | DB `delivered_at` + `window`로 경계 생성(절사 후 값) |
| 첫 실행 효과(기동/pull) | 경계는 시간 무관, 시간 값은 맥락 전용 |
| 하네스 버그(거절 미검출) | 기준선 음성 통제, 변이 시험 |
| 이전 시험 잔여 데이터 | 라운드/시나리오마다 새 판매자/SKU/주문 |
| 시간대(DST/KST 경계) | UTC 15:00(=KST 자정) 전후 1초 포함, KST DST 0건 |

## 재현

- 환경: JDK 25, Testcontainers PostgreSQL 18.6, `DOCKER_HOST` Colima
- 통합 시험: `./gradlew --no-daemon --console=plain :atlas-application:test --tests 'com.atlas.order.OrderReturnWindowIntegrationTest'`
- 단위 시험: `./gradlew --no-daemon --console=plain :atlas-order:test --tests '*ReturnPolicyTest'`
- 기본값 시험: `./gradlew --no-daemon --console=plain :atlas-application:test --tests '*ReturnPolicyDefaultsTest'`
- 경계 행렬: 임시 `ReturnWindowProbeIntegrationTest`를 같은 source set에 배치, `EXP093_OUT=<결과 파일> ./gradlew --no-daemon --console=plain :atlas-application:test --tests 'com.atlas.order.ReturnWindowProbeIntegrationTest'`
- 기준선 코드: `82345acd`, 변경 후 코드: 이 PR 구현
- race 탐침: `EXP093_ROUNDS=30 EXP093_THREADS=8 EXP093_OUT=<결과 파일> ./gradlew --no-daemon --console=plain :atlas-application:test --rerun --tests 'com.atlas.order.BoundaryRaceRoundsIntegrationTest'`
  - 라운드별 신규 주문/재고 3, 경계 8개, +1초 4개
- 임시 탐침/raw TSV: Git 미포함, 집계/매개변수는 문서 보존

## 삭제한 파일의 내용 (집계된 결과)

### 문제와 전후 경계 행렬

- 문제: 기준선은 배송 완료 뒤 기간 제한 없이 반품 수락(경계 행렬 비통제 6/6), 변경 후 기간 밖 거절
- 운영 영향: 외부 차단, 운영 배송/반품 표 비식별 집계 부재, V1은 발생 건수 주장 0건(운영 게이트: 읽기 전용 집계 입력 필요)
- 재검토 조건: 읽기 전용 집계 입력 제공 시
- 실행 기준선: 사전 등록 커밋 다음, 구현 커밋 이전 `82345acd`
- 조건: 같은 탐침, `postgres:18.6`, 조정 가능 Clock, 배송 후 나이별 7개 요청
- 경과 시간 기준: 배송 완료 시각

| 조건 | 기준선 수락/거절 (n=1/점) | 변경 후 수락/거절 (n=1/점) | 결과 |
| --- | ---: | ---: | --- |
| 1일(변경 없음 통제) | 1/0 | 1/0 | 정상 경로 유지 |
| 6일 23:59:59 | 1/0 | 1/0 | 경계 -1초 수락 |
| 7일 정각 | 1/0 | 1/0 | 경계 포함 |
| 7일+1초 | 1/0 | 0/1 | 409 `RETURN_WINDOW_EXPIRED`, 잔존 행 0 |
| 8일 | 1/0 | 0/1 | 같은 오류, 잔존 행 0 |
| 30일 | 1/0 | 0/1 | 같은 오류, 잔존 행 0 |
| 400일 | 1/0 | 0/1 | 같은 오류, 잔존 행 0 |

- 기준선 7/7 수락(비통제 6/6): 문제 재현
- 변경 후: 정상, 경계 3/3 수락, 기간 밖 4/4 거절, 거절 뒤 `order_return` 0행/환불 요청 0행
- 재고 불변량: 이 행렬 미집계
- HTTP 통합: 409와 body `RETURN_WINDOW_EXPIRED` 확인
- 거절 응답: 409 `RETURN_WINDOW_EXPIRED`, 잔존 행 0
- 재실행: 같은 탐침 1회 추가, `uptime`/`docker stats --no-stream` 전후 스냅샷
  - 결과 동일: 기준선 7/7 수락, 변경 후 3/7 수락, 4/7 거절
  - 통계: 공유 호스트 전체 컨테이너, 성능 비교 미사용

| 실행 | load average 전/후(1m/5m/15m) | 컨테이너 수 | Docker CPU 합계 전/후 | 최대 CPU 전/후 |
| --- | --- | ---: | --- | --- |
| 기준선 행렬 | 3.61/6.63/12.88 → 4.36/6.64/12.77 | 16 | 22.9%, 30.2% | 5.7%, 13.9% |
| 변경 후 행렬 | 4.25/6.58/12.72 → 4.47/6.52/12.59 | 16 | 15.3%, 94.7% | 4.3%, 88.5% |

- 변경 후 후 스냅샷: 공유 Docker 컨테이너 1개 CPU 88.5%
- 소유자/원인 특정 불가(공유 `docker stats`), 종료/변경 0건 결정
- 시간/CPU 효과 해석 0건, 결론은 DB 상태 개수
- 재검토 조건: 통제 재실행에서 `atlasexp=h3` 자체 컨테이너 CPU 50% 초과 시 그 컨테이너만 조사

### 분할 출고/멱등성/잠금

- 분할 출고: 출고 A만 완료 시 기존 주문 전체 배송 게이트가 요청 차단
- A/B 완료 뒤 A의 `delivered_at + 7일 + 1초`: A 줄 409, B 줄 수락, A+B 혼합 전체 거절, 행 0
- 같은 key 재전송: 만료 뒤에도 원래 응답, 새 key 거절
- 잠금 대기 중 시계 이동(경계 정각에서 +1초): 거절
- `pg_stat_activity`/`pg_blocking_pids`: 실제 Postgres 잠금 대기 관측
- provider refund `FAILED` 통합 시나리오: 첫 검수 충돌, `RECEIVED` 유지
  - 같은 검수 재시도: 환불 완료, DB `received_at`/Seller 응답 `inspectionDueAt` 최초 값 동일(상세 G1)

### 검수 마감/표시/환불

- 단위 시험 14개 전부 통과
  - 금요일+2영업일 화요일 마감, 주말 수령+5영업일 다음 금요일 마감
  - KST UTC 자정 전후, 마감 -1초/-1ns/정각/+1초, 설정 범위
- 후보 조회 하한: 서울/뉴욕 시각/영업일 21,600개 조합, 실제 마감 전 수령 건 미제외
- PostgreSQL RECEIVED 3건 중 2건 초과: 목록 flag, gauge=2, 상태 3건 유지, 환불 0건
- 늦은 검수/기간 내 검수: 같은 환불 금액
- 완료된 늦은 건: 초과 gauge 제외, gauge=1
- 재수령 재호출: `receivedAt`/dueAt 불변

### 동시성(n=30)/음성 통제

- load average: 경합 전 27.52/27.89/21.52, 후 24.09/26.75/21.83(1/5/15분)
- 경계 8스레드/라운드: 수락 3, 수량 충돌 5, 기간 오류 0
  - 기타 오류 0, 행 3
- +1초 4스레드/라운드: 매번 수락 0, 기간 거절 4, 행 0
- 수락 건수 min/median/max=3/3/3, 위반 0/30, rule-of-three 95% 상한 10%
- 성격: 공유 호스트 국소 동시성 확인, 성능/SLA 주장 아님
- **음성 통제:** M1 변이(기간 검사 제거) 같은 경합 탐침 n=5
  - +1초 라운드 5/5 잘못된 수락 3건, 행 3개(총 수락 15, 행 15) 탐지
  - 코드 원본 `cmp` 복구
- 재실행: `uptime`/`docker stats --no-stream` 전후 스냅샷, 정상 race n=30 동일, 음성 통제 n=5 전부 +1초 수락 3건

| 실행 | load average 전/후(1m/5m/15m) | 컨테이너 수 | Docker CPU 합계 전/후 | 최대 CPU 전/후 |
| --- | --- | ---: | --- | --- |
| 정상 경합 n=30 | 4.34/6.26/12.21 → 3.91/6.01/11.95 | 16 | 10.6%, 20.8% | 3.5%, 4.3% |
| 음성 통제 n=5 | 4.41/5.95/11.75 → 4.32/5.85/11.62 | 16 | 26.1%, 16.3% | 13.6%, 4.8% |

- 각 스냅샷: 다른 프로젝트 동시 실행 컨테이너 포함
- 조건: 매 라운드 경계에서 +1초 순서 interleave, 매트릭스 조건은 고정 순서
- 지표: 상태 개수만, 시각/CPU 미사용, 실행 간 CPU 비교 0건

### 새 테스트별 mutation verification

- M0: 변경 없는 통제, 22개 관련 테스트, 실패 0
- M1~M12: 규칙 1개씩 파괴, 12/12 해당 시험 실패
- 복원: 매 실행 뒤 `cmp`/Git diff

| 변이 | 깨뜨린 규칙 | 실패 테스트 / 22 | 감지한 시험 |
| --- | --- | ---: | --- |
| M1 | 기간 검사 제거 | 5 | 경계, 잠금 대기, split, replay, rollback |
| M2 | 경계 배타화 | 2 | 경계 단위, 통합 |
| M3 | 잠금 전에 Clock 읽기 | 1 | 잠금 대기 |
| M4 | 주문/최신 출고 기준 | 1 | split |
| M5 | 만료 뒤 같은 key도 거절 | 1 | 멱등 replay |
| M6 | rollback flag 무시 | 2 | rollback 단위, 통합 |
| M7 | 토요일을 영업일로 처리 | 7 | 영업일 표, 마감 통합 |
| M8 | 마감 정각은 미초과 | 2 | 마감 단위, 통합 |
| M9 | 완료 상태도 overdue | 1 | 늦은 검수 통합 |
| M10 | 후보 조회 하한 과도 | 2 | 후보 하한, gauge 통합 |
| M11 | HTTP 409 대신 400 | 1 | HTTP 경계 통합 |
| M12 | overdue 때 자동 상태 변경 | 1 | no-auto-action 통합 |
| M0 | 코드 변경 없음 통제 | 0 | 전체 통과 |

- M7/M10 실패 수 1 초과 이유: 한 테스트 안 여러 unit/integration assertion 동시 붕괴
- 성격: 실행 분기 검증, 운영 분포 표본 아님

### 설정 조정/실제 rollback drill

- `ATLAS_ORDER_RETURN_WINDOW=P30D` 행렬: 1일, 6일 23:59:59, 7일 수락
- 같은 행렬 계속: 7일+1초, 8일, 30일 정각 수락(6/7)
- 400일: 거절(1/7)
  - 주입: 테스트 프로세스 환경변수, 적용 조건은 서비스 재시작
- **실제 rollback:** `ATLAS_ORDER_RETURN_WINDOW_ENFORCED=false`, 같은 행렬, Gradle exit 0, 7/7 수락(400일 포함)
  - 기본값 true 재확인: 7일+1초 이후 4/4 거절
  - 영구 통합 시험: 같은 fixture에서 flag off 수락, on 거절
  - 스키마 변경 0건, down migration 0건

### 혼란 요인/사전 등록 차이/조사 경계

- 배제 항목 1: 같은 코드 전후, 통제/음성 통제, 테스트별 신규 주문
- 배제 항목 2: DB `delivered_at`, 조정 가능 Clock, 잔여 fixture, 실제 시계
- 시간: 성능 주장 미사용, Testcontainers 이미지/PostgreSQL 동일
- 공유 호스트 load average: 위 기록
  - 잠금 반복 5회 전 17.61/76.23/85.92, 후 25.44/57.58/76.84(1/5/15분), 부하 높고 변동
  - 지연 비교 0건, 잠금/결과 개수만 사용, host uptime 약 9일
- H6 최초 통합 실행 1회, `--rerun` 5회 5/5 통과
  - 같은 host 반복, 독립 환경 표본 아님, 0/5 상한 60%
- **절차 이탈:** 사전 등록의 "pre-mortem before implementation" 약속, 실제로는 구현 후 위험/감지 표를 ADR-0089에 기록
  - 사전 분석 주장 0건
- ADR-0085 `inspection-deadline: P7D` 대신 `inspection-business-days` 정수로 의미 명확화
  - 5영업일: 평일 수령 7 calendar days, 토요일 6, 일요일 5
  - ADR-0089에 대안/근거 기록
- 기준선: service API 경계 행렬, HTTP 응답 코드는 변경 후 통합 시험 확인
  - 행렬은 재고 불변량 측정 설계 아님, 재고 효과 주장 0건
  - 재검토 조건: 기간 만료 재고 영향이 의사결정 필요 시 별도 DB invariant 시험
- **조사 중단 층:** 앱 서비스/응답/PostgreSQL 행 잠금/금전 상태에서 재현/수정
  - proxy/network, JVM GC/thread dump, OS/container/cgroup 조사 0건
  - 재검토 조건: 동일 상태 전이 미재현 또는 DB 오류 원인 관측 시 하위 계층 개방
- alert rule: tracked alert rule/receiver 정의 `git grep` 0건
  - `observability/prometheus.yml:5-9` scrape만
  - `ReturnInspectionMetrics.java:23` gauge 생성, `application-observability.yml:17-18` Prometheus endpoint 노출
  - 실제 운영 경보: 외부 차단, 운영자 Prometheus alert-rule/Alertmanager 수신자/라우팅 설정 필수
  - V1 동작: gauge 제공만, 개별 경보 로그/수신 0건
- Testcontainers: 종료 시 정리, 실행 뒤 `atlasexp=h3` label 컨테이너/볼륨/네트워크 0개
- raw TSV/log/임시 탐침: 커밋 0건, 집계/매개변수 문서 보존

### 전체 검증 실패 추적 (H3 영향 분리)

- 첫 full `clean check`(`head=39b01eaa`): exit 1, 전체 1,069 tests
- 실패: `LocationReservationServiceIntegrationTest` 18개 중 6개 assertion
  - `renewsLeaseBeforeNextRemoteCallWhenFanoutConsumesHalfTheLease`, `splitOrderRestockBeyondOneLocationsClaimedQuantityLeavesNoRestockRows`
  - `retryScheduledDuringPollWaitsForTheNextRecoveryPoll`, `splitOrderReturnRestocksEachLocationWithItsOwnQuantitiesExactlyOnce`
  - `holdTooCloseToExpiryAfterTheNextLocationRespondsIsCompensated`, `recoveryClaimsEachWorkflowImmediatelyBeforeProcessing`
  - XML 결과 미보존, 추가 원인 분류 증거 0건
  - H3 통합 테스트 6/6 통과
- 분리 실험: 최신 clean `origin/main`/rebased H3 branch, 같은 호스트/같은 Gradle 명령, worktree별 5회
  - 실행 순서: main에서 H3, H3에서 main 교차

| worktree | HEAD | 실행 | 테스트/실행 | 실패 |
| --- | --- | ---: | ---: | ---: |
| clean origin/main | `d6b4d4ed` | 5 | 18 | 0/5 |
| H3 branch | `ed9cfbf3` | 5 | 18 | 0/5 |

- 명령(각 worktree 5회): `./gradlew --no-daemon --console=plain :atlas-application:test --rerun --tests 'com.atlas.order.LocationReservationServiceIntegrationTest'`
- 두 worktree 10회: 18/18 통과, 0/10 실패
- 단독 재실행 18/18 + 두 번째 clean check 클래스 18/18: 최초 실패 뒤 0/12 실패
- rule-of-three 95% 상한: 3/12=25%
- 성격: 같은 호스트 실행, 독립 호스트/CI 실패율 추정치 아님
- [EXP-074](EXP-074-slow-test-forensics.md)/[EXP-097](EXP-097-ci-observation.md)의 `LocationFaultConvergenceIntegrationTest` 장애: 다른 클래스
  - dangling claim 서명과 이 클래스 assertion 실패 연결 증거 0건
- 결정: 6건 원인 미규명, 기존 LocationFault/dead-DB/context 지연 문제와 동일 원인 판단 배제, 미재현 코드 수정 0건
- 재검토 조건: 다음 10회 clean-worktree 단독 실행 1회 실패 시 XML/실패 DB 행/thread dump 보존/원인 분류
- 공유 호스트 지표: 성능/SLA 결론 미사용
- 최신 main `d6b4d4ed` 재기반 H3 branch `9cecd581` 두 번째 `clean check`
  - 결과: exit 0
  - 규모: 184 XML suites, tests 1,099
  - 실패 0, 빌드 `BUILD SUCCESSFUL`
  - 최초 6개 실패: 0/12 후속 클래스 실행/clean check 모두 미재현
  - 원인 규명 아님, 현 시점 결정은 코드 변경 없는 보류와 위 재검토 조건

## 대안 비교 요약

- 세부 비용/위험/steel-man: [ADR-0089](../02-decisions/adr/ADR-0089-return-window-and-inspection-deadline.md)
- 선택: 출고별 168시간 경계 포함 / 5영업일 초과 표시 / gauge만 / 자동 승인·환불 0건 / 설정 flag rollback
- 기각: 비용 0 "do nothing", 기준선 7/7 수락의 무기한 요청 잔존

## Claims (claim | evidence | confidence)

| Claim | Evidence | Confidence |
| --- | --- | --- |
| 7일 이후 요청 409, 행 미생성 | 경계 HTTP 통합 7/7 대 4/4 | local-only |
| 경계 포함, 기준은 출고 `delivered_at` | PostgreSQL 경계, 분할, M2/M4 | confirmed |
| 잠금 뒤 Clock, 대기 중 만료 거절 | lock waiter, 5/5, M3 | local-only |
| 경계 동시 n=30 수량 3 유지 | 0/30 위반, 상한 10%, M1 | local-only |
| 마감 월~금 Asia/Seoul, 공휴일 미지원 | 표 기반 단위, KST/UTC, M7 | confirmed |
| 초과는 상태/돈 불변, 목록/gauge 표시 | 통합, gauge 2→1, M8/M9/M12 | local-only |
| 운영자 실제 경보 수신 | alert-rule/receiver 0건 | 외부 차단(증거 포함) |
| 7일/5영업일의 법/Seller 적합 | 전자상거래법 제17조 제1항 제1호 | 결정(범위 밖) |
| 공휴일 포함 5영업일 마감 | `ReturnPolicy.java:68-75,92-95` | 결정(주말만) |
| provider 실패 뒤 재검수 dueAt 유지 | 통합 시험 1건 | local-only |
| 설정/DST 경계 | 18개/8,640개 행렬 | local-only |
| invalid business-zone binding | app-context test 0건 | 결정(범위 밖) |

- 409 claim 근거: 경계 HTTP 통합, 기준선 7/7 대 변경 후 4/4 만료 거절, 잔존 행 0
- 경계 claim 근거: PostgreSQL 경계, 분할 테스트, M2/M4
- Clock claim 근거: PostgreSQL lock waiter 관측, 5/5 반복, M3
- 동시 claim 근거: 위반 0/30, 95% 상한 10%, M1 음성 통제 5/5에서 위반 15건 검출
- 마감 claim 근거: 표 기반 단위 테스트, KST/UTC 경계, M7, 구현 의미만
- 초과 claim 근거: PostgreSQL 통합, gauge 2→1, late/on-time 환불 비교, M8/M9/M12
- 경보 claim 근거: tracked alert-rule/receiver 설정 0건
  - `observability/prometheus.yml:5-9` scrape, `ReturnInspectionMetrics.java:23` gauge, `application-observability.yml:17-18` endpoint 노출
  - 외부 차단: 운영 Prometheus alert-rule/Alertmanager 수신자/라우팅 설정 필수
  - V1: gauge만 내보내기, 로그/경보 수신 0건
- 법 claim 근거: [전자상거래법 제17조 제1항 제1호](https://www.law.go.kr/lsLinkCommonInfo.do?chrClsCd=010202&lsJoLnkSeq=1022341869)는 서면 수령일부터 7일, 공급 지연 시 공급일부터 7일 규정
  - 이 조항만으로 endpoint 시작 기준/적용 범위/5영업일 Seller 검수 검증 불가
  - 결정: 법률 적합성은 V1 범위 밖, Seller 계약/관할 근거 없는 준수 주장 0건
  - 선택: 설정 기본값 유지와 법무 승인 선행 중 설정 가능 기본값
  - 재검토 조건: 첫 Seller 계약 또는 관할 법무 검토
- 공휴일 claim 근거: `ReturnPolicy.java:68-75,92-95`는 주말만 제외, 주입 가능한 달력 0건
  - 월요일 2026-12-21 수령, 5일, 12-25 단일 휴일 가정: V1 배타 마감 12-29 00:00, 휴일 포함 시 12-30 00:00
  - 결정: V1은 주말만 제외, 공휴일 미skip, 이 예에서 1일 조기 초과 표시
  - 대안: full calendar 구현 대신 이 규칙 유지
  - 재검토 조건: 운영 국가 확정 또는 휴일 마감 분쟁 1건
- 재검수 claim 근거: 통합 테스트 `reinspectionAfterProviderRefundFailureKeepsTheOriginalInspectionDeadline`
  - 첫 검수 provider `FAILED` 뒤 재호출: 수정 후 `REFUND_RECORDED`, `receivedAt`/`inspectionDueAt` 불변
  - 수정 전: 재호출이 `OrderException`으로 차단, 환불 미기록
  - 성격: 결정적 시험 1건, 수정 전후 비교
- 설정/DST claim 근거: UTC/Asia/Seoul/America/New_York × P1H/P7D/P30D 18개 return-window 시나리오
  - 영업일 1/5/30 × 2026 NY DST 전후 2구간, 수령 시각 8,640개, 경계 ±1초 단위 확인
  - 범위: 이 설정/시간대/날짜 행렬 전부 통과, 공휴일은 G2 결정, 모든 미래 생산 날짜 주장 아님
- zone claim 근거: 설정-binding 경로 app-context test는 설계상 제외(시간 계산 invariant와 property conversion 경로 분리, 아래 결정 참조), 기존 테스트는 값 경계/기본값 일치만 검증
  - 결정(범위 밖): 시간 계산 invariant와 property conversion 경로 분리, 현 운영 zone 변경 요구 0건
  - 대안: 잘못된 설정 app-context 시험 고려, 별도 Spring context 추가 0건
  - 재검토 조건: 운영자 지정 zone 기능 또는 invalid-zone 배포 차단 1건

## 최종 가설 판정

| 가설 | 판정 | 요약 |
| --- | --- | --- |
| H1 | confirmed | 기준선 7/7 수락, 비통제 지점 6/6 |
| H2 | confirmed | 만료 4/4 거절, 행/환불 요청 0, HTTP 코드 고정 |
| H3 | confirmed | -1초/경계 수락, +1초 거절, M2 탐지 |
| H4 | confirmed | 출고별 기준, 혼합 요청 원자적 거절, M4 탐지 |
| H5 | confirmed | 만료 뒤 같은 key 원응답, 새 key 거절, M5 탐지 |
| H6 | local-only | 잠금 대기 5/5, M3 탐지, 0/5 상한 60% |
| H7 | local-only | 경계 경합 n=30 위반 0, 상한 10%, M1 위반 15건 |
| H8 | confirmed | 주말 skip, 금요일→화요일, UTC/서울/뉴욕 DST, M7 |
| H9 | confirmed | 마감 -1초/-1ns 정상, 정각부터 overdue, M8 |
| H10 | local-only | overdue flag/gauge/no-auto-money, RECEIVED 3건 유지 |
| H11 | local-only(실행) | 수정 후 통과, 수정 전 `OrderException` 실패 |
| H12 | local-only | `ReturnPolicyTest` 범위 값, yml/code 기본값 일치 |
| H13 | confirmed | flag=false 7/7, flag=true 만료 4/4 거절 |

- H10 계속: gauge 2→1
- H11 계속: 마감 불변 확인, 시험이 환불 키 결함 노출/수정(아래 후속 절)
- H13 계속: 서비스 fixture off에서 on 시험

## 후속 점검 (2026-11-26)

- 주제: provider 환불 실패 뒤 재검수

- 배경: H11이 `inconclusive`로 남았던 이유(provider 실패 뒤 재검수 경로가 실행되지 않음)를 실행으로 종결
- 문제: `OrderReturnServiceImpl.inspect` 첫 환불 송금 시도 `FAILED`, 재호출에도 환불 미기록, `OrderException`
  - `OrderRefundServiceImpl` 재시도 횟수(`-r` 접미사 개수) 0이면 기본 키 재사용
  - 해당 키 기록이 터미널 `FAILED`, 새 송금 작업 0건
- 재현: `OrderReturnWindowIntegrationTest.reinspectionAfterProviderRefundFailureKeepsTheOriginalInspectionDeadline`
  - 수정 전: 재검수 호출(318행) `OrderException` 실패
  - 수정 후: `REFUND_RECORDED`, `receivedAt`/`inspectionDueAt` 첫 시도 동일
  - 변이 1건 실패 확인, 복원 `cmp` 바이트 동일
  - 성격: 결정적 시험 1건, provider는 대역
- 수정: 최근 시도 `FAILED`일 때만 다음 회차 키(`-rN+1`) 생성
  - `FAILED` 아닌 시도(진행 중/결과 불명/응답 유실)는 같은 키 재사용, 같은 송금 작업 이어가기
  - 목적: 이중 환불 0건
- 금전 안전: 새 키 생성 조건은 "최근 시도 영구 실패 확정" 1개, 결과 불명 상태 신규 키 0건
- 한계: 실제 PayPal Sandbox 환불 실패 유도/재검수 실행 0건
  - 결과 불명(`UNKNOWN`) 재호출 같은 키 사용: 기존 시험 가정, 이 시험 `설계상 제외`
- 되돌리기: 이 PR revert 시 이전 키 선택, 스키마 변경 0건

## EXP-105 종결 결과

- **G1 — provider 실패 뒤 재검수:** 위 후속 점검(2026-11-26) 절이 실행으로 종결(#679, D-173), 이 PR 재기록 0건
- **G2 — 공휴일:** `git grep -n -E "BusinessDay|BusinessCalendar|holiday|Holiday|isBusinessDay|calendar" -- atlas-order/src/main/java/com/atlas/order atlas-order/src/test/java/com/atlas/order` 결과 달력 주입 지점 0개
  - `ReturnPolicy.java`는 월~금만 계산
  - V1: 2026-12-21 월요일 수령, 5일 때 12-25 포함 12-29 00:00 KST 마감
  - 같은 날 휴일 skip 시 12-30 00:00 KST, 하루 조기 표시 concrete example
  - 달력 미도입은 위 결정으로 종결

```bash
python3 - <<'PY'
from datetime import date, timedelta
start, holiday = date(2026, 12, 21), date(2026, 12, 25)
def due(skip_holiday):
    day, remaining = start, 5
    while remaining:
        day += timedelta(days=1)
        if day.weekday() < 5 and not (skip_holiday and day == holiday):
            remaining -= 1
    return day + timedelta(days=1)
print(due(False), due(True))
PY
```

- **G3 — 설정/DST 행렬:** `ReturnPolicyTest` 실행
  - UTC/Asia/Seoul/America/New_York × P1H/P7D/P30D 18개 window 시나리오
  - 영업일 1/5/30 × 두 뉴욕 DST 전환 구간, 수령 시각 8,640개
  - deadline: 현지 자정, 직전 날짜 평일 수 N개, overdue `-1초/정각/+1초` 경계 충족
  - unit 명령: 21 tests, 실패 0
- 사전 등록 이후 추가 — invalid ZoneId subclaim
  - Spring `business-zone` property conversion 시작 차단 여부: 시험 0건
  - 사유: 마감 함수 시간대 invariant와 다른 입력 검증 경로, V1 운영자 zone 변경 기능 요구 0건
  - `business-zone` 문자열 binding 실패 시 시작 차단 여부는 별도 경로
  - 결정: 잘못된 값 app-context 시험 대안 미추가, `application.yml` 기본값 검증은 `ReturnPolicyTest` 범위
  - 재검토 조건: 운영자 지정 zone 기능 추가 또는 invalid-zone 배포 차단 1건
- **G4 — alert 수신:** `git grep -n -i -E "rule_files|alerting:|alert:|groups:|receivers:|route:|Alertmanager|PrometheusRule" -- observability grafana` 0줄
  - scrape 설정/actuator gauge 위치: claims 표
  - 외부 차단: 운영 alert-rule/Alertmanager 수신/라우팅 설정 입력 부재
  - V1: gauge만 노출
- **G5 — 법/Seller 정책:** `git grep -n -i -E "반품 기간|5영업일|청약철회|전자상거래법" -- docs/01-requirements docs/02-decisions/adr docs/00-governance` 13줄
  - 기존 문서: 두 값을 가정, feature-config로만 기록
  - 법제처 [전자상거래법 제17조](https://www.law.go.kr/lsLinkCommonInfo.do?chrClsCd=010202&lsJoLnkSeq=1022341869) 제1항 제1호만 확인(서면 수령일부터 7일, 재화 공급 지연 시 공급일부터 7일)
  - 이 조항만으로 endpoint 시작 기준/전체 적용 범위/Seller 5영업일 검수 승인 불가
  - 결정: 법률 적합성 주장 범위 밖, 첫 Seller 계약 또는 관할 법무 검토 시 재검토
- **재현/변이 명령:** 아래 두 명령은 컴파일/Checkstyle 포함
  - 첫 명령: PostgreSQL 통합 클래스 7 tests, 둘째: 단위 클래스 21 tests

```bash
./gradlew --no-daemon --console=plain compileJava compileTestJava checkstyleMain checkstyleTest :atlas-application:test --tests 'com.atlas.order.OrderReturnWindowIntegrationTest'
./gradlew --no-daemon --console=plain compileJava compileTestJava checkstyleMain checkstyleTest :atlas-order:test --tests '*ReturnPolicyTest'
```

- **변이 결과:**
  - 단위 재실행(2026-11-26): `ReturnPolicyTest` 21/21 통과, 변이 뒤 매번 저장본 `cmp` 일치
  - 변이 1: 검수 초과 판정 `now.isAfter(due)` 변경, 21건 중 2건 실패
  - 변이 2: 마감 계산 `plusDays(2)` 변경, 10건 실패
  - 변이 3: DST 구간 반품 기간을 현지 달력일(`ZonedDateTime.plusDays`)로 계산, 4건 실패
  - 통합 시험 변이: 실패 idempotency key 재사용 1/7, dueAt 현재 시각 재계산 2/7, 검수 재시도 `received_at` 재기록 1/7
  - "UTC 자정 계산 10/21" 변이와 통합 변이: local-only(이전 에이전트 보고), 이 세션 재실행 0건
- **실제 롤백 드릴:** 세 Java 파일(`OrderRefundServiceImpl.java`, `OrderReturnWindowIntegrationTest.java`, `ReturnPolicyTest.java`) diff를 scratch copy에 적용
  - `git apply --reverse actual-java.patch` 복구, 재적용, 순방향/HEAD 복원/최종 재적용 `cmp` 3/3 일치
  - 작업 worktree 무변경
  - 명령 형식: `git diff --binary HEAD -- <three files>`, `git apply actual-java.patch`, `git apply --reverse actual-java.patch`, 양방향 `cmp`
- **혼란 요인/범위 제외:** 통합 시험은 PostgreSQL 18.6/로컬 provider status stub
  - 실제 PayPal 계정/운영 receiver 설정 미사용
  - 시간: 조정 가능 Clock/고정 Instant, 호스트 시계 영향 0건, DST 행렬은 순수 단위 시험
  - 도구: 일회성 `markdownlint-cli2@0.24.0`(`npx --yes`), 시스템 도구 설치 0건
  - lint 명령: `npx --yes markdownlint-cli2@0.24.0 docs/03-experiments/EXP-093-return-window-and-inspection-deadline.md`, 0 issues
  - 전체 `clean check`: 이 작업 재실행 0건(부모 실행)
  - 운영 데이터 조회/실제 Seller 계약 검토: 범위 밖/외부 입력 차단

## 검증 상태

- 반품 기간 경계: `측정` — 배송 후 나이 7개 점, 경계 ±1초, race 30라운드 × 8스레드
- 설정/DST 행렬: `측정` — 18개 return-window 시나리오, 수령 시각 8,640개
- provider 실패 뒤 재검수: `측정` — 결정적 시험 1건, 수정 전후 비교
- 실제 PayPal 계정, 운영 receiver, 운영 집계: `운영 게이트` — 실제 계정과 receiver 설정, 읽기 전용 집계 입력 요건
- 설정-binding app-context test: `설계상 제외` — 시간 계산 invariant와 property conversion 경로 분리, 운영 zone 변경 요구 0건
