# EXP-112: 큐 레이아웃, 깨우기, 락, 두 DB 원자성

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `60/30/5/2 jobs/s`, VU `VU 미해당: queue job producer`, S/P `-`

- 상태: 완료(영역 1의 A1~A4는 깨끗한 window n=2, 영역 2의 첫 NOTIFY 하네스는 결함 수정 뒤 재실행)
- 사전 등록: 측정 전 별도 커밋, 영역 1의 Q9~Q11은 큐 부하 측정 전에 추가 등록
- 구성: "결과 요약" 이후는 실행 뒤에 작성
- 날짜: 2026-11-27
- 관련 이슈: [#715](https://github.com/Neo1228/ATLAS/issues/715)
- 관련 실험: [EXP-019](EXP-019-inventory-batch-lock-order.md), [EXP-042](EXP-042-db-concurrency-guard-audit.md), [EXP-055](EXP-055-stock-lock-strategy-comparison.md)
- 관련 결정: [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0059](../02-decisions/adr/ADR-0059-independent-inventory-location-service.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 60/30/5/2 jobs/s |
| VU/thread | VU 미해당: queue job producer |
| duration | 10 min (60s warmup) |
| dataset | 5 queues; 500k/250k/100k history |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | Queue job rates; no RPS/ |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제 한 문장

- 대상 1: 큐 테이블 갱신의 HOT 불가와 vacuum 간섭 여부
- 대상 2: 1초 폴링의 불필요 지연과 유휴 질의
- 대상 3: advisory 락 키 구성과 락 순서의 충돌, 교착 가능성
- 대상 4: 두 DB 상태 전이 연결 방식과 2PC의 실제 비용
- 판정: 현행 코드와 스키마의 수치, 수치 미지지 시 "현행 유지"를 수치와 함께 종결

## 공통 조건 (실행 전 고정)

- 서버: `postgres:18.6` 컨테이너, 공식 이미지 기본값(앱 compose와 동일)
- 스키마: order DB `V1~V6`, location DB `V1~V4`
- 측정 칸: 호스트 잠금(`measure-lock.sh`) 아래만, run마다 `status`(load1, 다른 라벨 컨테이너) 기록
- 오염 run: 시작·끝 status의 load1 > 12 또는 `atlasexp=queuetx` 외 라벨 컨테이너 → 본표 제외, 별도 표 기록
- 정확성 칸: 부하 무관, `nice -n 19`로 하나씩 실행
- 시간: 맥락, 결론은 건수/비율/불변식
- 비율 차이: run 3개의 [min, max] 비겹침만 "차이 있음"
- 원자료/구동 스크립트: 미커밋, 매개변수/방법/SQL/집계 열은 "삭제한 파일의 내용"에 기록

## 영역 1: 큐 테이블 레이아웃 (E1)

### 배경과 사실 확인 대상

- 대상 큐 5개: `payment_recovery_job`/ `settlement_payout_dispatch_outbox`/ `paypal_webhook_retry`/ `order_inventory_reservation_workflow`/ `order_inventory_event_cursor`
- 코드 읽기(측정 아님): 결제 복구 worker는 poll마다 `claimNextDue(1, ...)`를 최대 `batch-size`(10)번 호출, 일감 하나씩 claim
- claim 문장: `status`/ `available_at` 불변/ `lease_token`/ `lease_until`/ `attempt_count`/ `last_attempt_at`/ `updated_at`만 변경
- 상태 전이: `markForApplication`은 `available_at`, `markApplied`, `complete`는 `status` 변경
- 재예약: `available_at` 변경
- 결론: claim은 HOT 가능, 전이·재예약은 불가 예상(조사 문서의 "claim 0%"는 상태 변경 가상 claim)

### 워크로드 (정상 상태, 팔마다 같은 시드)

- 한 PostgreSQL 인스턴스에 다섯 큐 동시 구동, 각 큐 생애는 저장소 실제 SQL, 도착은 포아송
- `payment_recovery_job`: 결제 60건/s, 건마다 INSERT → `markForApplication` / `markApplied`(정상 경로, 요청 안)
- 3%: 정상 경로 생략, worker claim → 200 ms 처리 / `markForApplication` / claim 재시도 / `complete`, 이 중 20%는 `reschedule` 후 claim 재시도
- worker 2개, 1초 폴링, poll당 최대 10 claim, 매 poll `expireExhausted`
- 과거 이력 완료 행 50만(대응 `payment_attempt` 50만)
- `paypal_webhook_retry`: 5건/s, claim 후 30% 재예약, 70% 종료, 워커 1초 폴링
- `order_inventory_reservation_workflow`: 30건/s, PENDING → claim / RESERVED / CLAIMED 전이
- `settlement_payout_dispatch_outbox`: 2건/s, claim → 증거 기록 / WAITING_PROVIDER 또는 COMPLETED, worker 5초 폴링, 과거 완료 10만
- `order_inventory_event_cursor`: 소비자 그룹 1행을 0.2초마다 claim, 갱신(커서 전진·임대 갱신)
- 자동 vacuum: 기본값(`autovacuum_vacuum_scale_factor=0.2`/ 임계 50/ `naptime=1min`)/ 조건 A2/ A5만 테이블별 값 변경
- run: 10분(워밍업 60초 제외), 같은 조건 3 run 동시, run마다 별도 컨테이너(CPU 2개 제한)

### 조건

| 조건 | 내용 |
|---|---|
| A0 | 현행 스키마 |
| A1 | 큐 5개 `fillfactor=75`(인덱스는 기본값) |
| A2 | 큐 5개 테이블별 자동 vacuum(`scale_factor=0.02`, 임계 50, `cost_limit` 기본 유지)만 변경 |
| A3 | `payment_recovery_job` 임대/시도 분리(`payment_recovery_job_lease`, `fillfactor=70`), claim SQL 변경 시제품 |
| A4 | A0 스키마에서 claim만 변형: poll당 하나씩 10번 대신 한 문장 `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT 10)` |
| A5 | A0 스키마 + 부분 인덱스 2개: `payment_recovery_job (recovery_job_id) WHERE status = 'WAITING_FOR_BUYER'`, `settlement_payout_dispatch_outbox (lease_until) WHERE status = 'LEASED'` |

### 측정 지표 (run마다, 테이블별)

- `pg_stat_user_tables`: `n_tup_upd`/ `n_tup_hot_upd`/ `n_live_tup`/ `n_dead_tup`/ `autovacuum_count`/ `autovacuum_vacuum` 소요 시간(로그)
- 크기: 테이블·인덱스 증가(`pg_relation_size`)
- WAL: 총 WAL 바이트(`pg_current_wal_lsn` 차와 `pg_stat_wal`), 완료 일감당 WAL
- 지연: claim 호출 p50/p95/p99(클라이언트 측정, 호출당), 생성→capture 대기(`now - available_at`)
- 처리량: claim/s, 완료/s, 호스트 load1

### 가설과 반증 조건 (실행 전 등록)

| # | 가설 | 반증(발동) 조건 | 지표 | 발동 시 |
|---|---|---|---|---|
| Q1 | A0 `payment_recovery_job` HOT 비율(`n_tup_hot_upd/n_tup_upd`) 30% 미만(정상 경로 두 갱신의 인덱스 열 변경) | 3 run 중 30% 이상 | 위 지표 | 조사 문서 HOT 가설 정정 |
| Q2 | A0 claim 문장 단독 HOT 비율 50% 이상(인덱스 열 불변) | 50% 미만 | claim 구간 `pg_stat_xact_user_tables` | fillfactor 없이 HOT 불가로 정정 |
| Q3 | A1은 A0보다 HOT 20%p 이상 높고 완료 일감당 WAL 15% 이상 감소 | 3 run [min,max] 겹침, 차이 기준 미만 | HOT 비율, WAL/일감 | A1 미채택 |
| Q4 | A2는 claim p99를 A0보다 20% 이상 낮춤 | 겹침, 20% 미만 | p99 | autovacuum 튜닝 미채택 |
| Q5 | A3는 claim·완료 경로 본표 갱신을 claim에서 제거/ WAL/일감 30% 이상 감소/ p50 20% 이하 증가 | WAL 감소 30% 미만/ p50 증가 20% 초과 | WAL/일감/ p50 | 분리 미채택 |
| Q6 | A4는 일감당 질의 수 5배 이상 감소, claim 처리량 A0 이상 유지 | 질의 5배 미만, 처리량 감소 | `pg_stat_statements` calls, 처리량 | 변형 미채택 |
| Q7 | 어떤 조건도 A0 대비 p99 claim 지연 10% 초과 악화 0건(회귀 가드) | 10% 초과 악화 | p99 | 해당 조건 기각 |
| Q8 | 이력 50만 + 정상 10분에서 A0 `n_dead_tup`는 라이브 행의 20% 이하 유지 | 20% 초과 | `n_dead_tup/n_live_tup` | 큐 vacuum 튜닝 필요로 정정 |

### 추가 사전 등록 (영역 1, 측정 전에 커밋)

- Q9~Q11: 첫 사전 등록 커밋 뒤, 측정 전 탐색의 `EXPLAIN`에서 먼저 보인 현상 확인용(사전 등록 밖 발견이라 "탐색 발견"으로 구분)
- 탐색 관찰(n=1, 가설 검증 아님): 결제 복구 worker가 poll마다 호출하는 `resumeExpiredApprovalWaits`가 이력 50만 행의 `payment_recovery_job`을 순차 스캔(`WAITING_FOR_BUYER` 인덱스 부재)
- 같은 관찰: 지급 worker의 `claim` 질의는 `OR`로 `LEASED`를 함께 조회해 부분 인덱스 미사용, `settlement_payout_dispatch_outbox` 순차 스캔

| # | 가설 | 반증(발동) 조건 | 지표 | 발동 시 |
|---|---|---|---|---|
| Q9 | 이력 시드(50만/25만/10만)에서 호출당 블록이 시드 0의 10배 이상인 질의 2개 이상 | 그런 질의 1개 이하 | 호출당 공유 블록/ 호출/s/ DB 시간/s | 인덱스 추가 근거 부재 |
| Q10 | 호출당 블록 A0의 1% 이하, WAL 5% 초과 증가 0건(10만/50만/100만, 각 n=3) | 블록 감소 99% 미만/ WAL 5% 초과 증가 | 블록/ WAL/일감 | 인덱스 출하 기각 |
| Q11 | A5의 `r_resume`, `p_claim` 호출 지연 중앙값은 A0의 10% 이하, 다른 호출 p99 10% 초과 악화 0건 | 위 기준 위반 | 호출 지연 | 인덱스 출하 기각 |

- Q9~Q11 모두 성립 시 인덱스 2개를 V8로 출하(데이터 불변 인덱스 추가, 질의 의미 동일)
- 출하 후: 같은 `EXPLAIN`의 새 인덱스 사용을 PostgreSQL 통합 시험에서 확인, 인덱스 제거 변이에서 시험 실패

### 결정 규칙 (실행 전 고정)

- 레이아웃 변경(V8) 출하 조건: (i) Q3 또는 Q5가 3 run 모두 성립/ [min/max] 비겹침/ (ii) Q7 성립/ (iii) 절대값 의미
- 절대값 기준: 줄이는 WAL이 A0 총 WAL의 5% 이상이거나 claim p99가 A0 미만
- 하나라도 어긋나면 현행 유지, 그 수치를 ADR에 기록
- 출하 시: 이득이 가장 큰 테이블 하나에만 적용, 동작 불변

## 영역 2: 깨우기 (E2)

### 대상 코드 경로

- 폴링 worker(`@Scheduled(fixedDelay)`): `LocationReservationWorker`, `CheckoutFinalizationWorker`, `LocationRestockWorker`(1초)
- 폴링 worker: `PaymentRecoveryWorker`(1초), `PayPalWebhookRetryWorker`(1초)
- 폴링 worker: `ReservationEventWorker`(0.2초), `PayoutDispatchWorker`(5초)

### 방법

- 실제 앱 코드 경로 변형: 워커 한 종류(재고 예약 workflow)를 옵트인 `LISTEN/NOTIFY` 깨우기(연결 하나, 알림 시 즉시 poll
  - 안전망 폴링 유지)로 바꾼 구현, 앱 통합 시험 수준 PostgreSQL에서 enqueue→claim 지연 측정
- 비교군: 현행 폴링(1초)
- 별도: 순수 SQL 시제품으로 NOTIFY 커밋 비용 측정
- 측정 (a): enqueue 커밋 시각 → claim 완료 시각 지연 분포(n=500건/조건, 조건당 run 3개)
- 측정 (b): 유휴 질의 부하, 일감 0일 때 `pg_stat_statements` calls/s
- 측정 (c): 전용 리스너 연결의 Hikari 풀(10)과 서버 연결 수 영향
- 측정 (d): NOTIFY의 커밋 처리량 영향(동시 커밋 클라이언트 1/8/32, NOTIFY 유무, 5초×3 run)

### 가설과 반증 조건

| # | 가설 | 반증(발동) 조건 | 발동 시 |
|---|---|---|---|
| W1 | 폴링(1초) 지연은 중앙값 약 500 ms, p99 약 1000 ms | 중앙값 350~650 ms 밖 | 모델(도착 균등, 주기 1초) 오류, 원인 조사 |
| W2 | NOTIFY 깨우기 중앙값 50 ms 이하, p99 200 ms 이하 | 중앙값 > 50 ms, p99 > 200 ms | 이점 작아 기각 |
| W3 | 유휴 질의(calls/s)는 안전망 주기 30초일 때 폴링의 10% 이하 | 10% 초과 | 이점 기각 |
| W4 | NOTIFY는 동시 커밋 32개에서 커밋 처리량 10% 초과 하락 0건 | 10% 초과 하락 | 전역 알림 큐 락 비용 우위, 기각 |
| W5 | 리스너를 풀 밖 전용 연결에 두면 Hikari 풀 점유 0 | 풀 제외 시 가용 연결 감소 | 연결 비용 문서화 |

- 결정 규칙: W2, W3, W4 모두 성립, 지연 단축이 사용자 영향 경로(체크아웃 재고 예약 workflow 완료)에서 의미 있을 때만 옵트인 출하
- 미성립 시: 폴링 유지와 수치를 종결

## 영역 3: 락 패턴 (D1/D2/D4)

### 3a. advisory 락 키

- 방법: 코드의 `pg_advisory_xact_lock` 호출 지점 전수 나열, 키 문자열 형식 정리
- 방법: 서로 다른 자원 종류의 같은 키 문자열 생성 가능성을 형식 언어로 판정
- 방법: 64비트 해시 충돌은 생일 한계(`P ≈ n²/2^65`)를 실제 키 개수로 계산
- 방법: `hashtextextended` 균일성을 32비트 절단으로 검증(실제 형식 키 100만 개, 잘린 32비트 충돌 기대값 약 116)
- 가설 3a-1: 서로 다른 자원 종류가 같은 키를 만드는 형식 쌍이 있다면 접두어 없는 UUID 문자열 키(주문, 결제 시도)가 후보
- 반증 3a-1: 형식 쌍의 언어가 교집합 보유
- 가설 3a-2: 동시 보유 서로 다른 키 n=10^4에서 충돌 확률 10^-11 미만
- 가설 3a-3: 잘린 32비트 충돌 개수가 기대값 ±4σ 안(밖이면 해시 균일성 가정 기각)
- 롤링 배포: 키 변경 시 구/신 키를 **둘 다 잡는** 전환(재고 모듈의 `legacyDelimited` + `encode` 방식), 구/신 버전 혼재 상호 배제를 혼재 시험으로 확인
- 혼재 시험: 키 변경 결정 시에만 사용

### 3b. 락 순서 순열 시험

- 대상 경로: 환불, 지급 디스패치, 정산 분개 기록, 재고 배치
- 방법: 각 경로의 advisory 락/행 락 획득 순서를 코드에서 추출
  - 같은 판매자/주문/SKU를 두고 쌍(6)/삼중(4)으로 무작위 시작 순서/장벽으로 겹침
- 검출력 검증(양성 대조): 일부러 반대 순서로 잠그는 변이 쌍 삽입
- 가설 3b-1: 쌍·삼중 조합의 무작위 겹침 5,000회 이상에서 `40P01` 0건, `55P03` 0건, 불변식 위반 0건
- 반증 3b-1: `40P01` 1건 이상 → 교착 존재, 최소 수정과 회귀 시험
- 가설 3b-2: 양성 대조(반대 순서 변이)의 `40P01` 검출률 99% 이상
- 반증 3b-2: 검출률 99% 미만 → 시험 무력, 결과 폐기

### 3c. SERIALIZABLE 대 advisory 락

- 경로: 지급 가능액 = 지급 가능 − 대기 중 지급 − 환불 보류분 계산 후 예약 행 삽입(읽고 계산한 뒤 쓰기)
- 비교: 현행(advisory 락, READ COMMITTED) 대 SERIALIZABLE + `40001` 재시도, 같은 판매자 동시 클라이언트 1/4/16/32
- 가설 3c-1: 두 방식 모두 주입 경쟁에서 초과 예약 0건(SERIALIZABLE은 재시도 후)
- 반증 3c-1: 초과 예약 1건 이상
- 가설 3c-2: SERIALIZABLE은 경쟁 16 클라이언트에서 처리량 advisory 락의 90% 미만 또는 `40001` 비율 5% 초과 시 현행 유지
- SERIALIZABLE 채택 조건: 처리량 ≥ 90%, `40001` ≤ 5%, 초과 예약 0건, 코드 복잡도(재시도 래퍼)가 새 경로당 증가 0건

## 영역 4: 두 DB 원자성

### 방법 (영역 4)

- 컨테이너 두 개(order, location), `max_prepared_transactions` 켬
- 비교 대상: 재고 예약 한 단계(order 쪽 workflow 행 + location 쪽 재고 예약)
- (a) 현행: order 의도 선커밋 → location 예약 커밋 / order 상태 커밋
- (b) 2PC: 양쪽 작업 → `PREPARE TRANSACTION` ×2 / 내구성 결정 로그 / `COMMIT PREPARED` ×2
- 코디네이터: 결정 로그(파일 fsync), 복구 sweep(`pg_prepared_xacts` 조회 후 결정 로그대로 commit·rollback) 최소 구현
- 칸: 성공 경로 지연, 처리량
- 칸: 코디네이터 prepare/commit 사이 사망, 고아 prepared 트랜잭션의 같은 SKU 행 경쟁 쓰기 대기·실패 건수
- 칸: `pg_locks`, vacuum 기준점(`xmin`) 고정, "dead but not yet removable" 행 수, 복구 sweep 시간
- 칸: location 참여자 느림·죽음(order 쪽 락 보유 시간)
- 칸: 운영 복잡도(추가 구성요소, 설정, 장애 런북 단계 수)
- 하이브리드: 2PC를 짧은 reserve 단계에만, 나머지는 현행 outbox·TCC 유지, 비용을 같은 표에 기록

### 가설과 반증 조건 (영역 4)

| # | 가설 | 반증(발동) 조건 | 발동 시 |
|---|---|---|---|
| X1 | 2PC p50 1.5배 이상(HTTP 제외, 커밋 fsync 2회 + 결정 로그 fsync) | 1.5배 미만 | 지연 비용 반박, 다른 칸으로 결정 |
| X2 | 코디네이터를 prepare 뒤 커밋 전에 죽이면 같은 SKU 경쟁 쓰기가 `lock_timeout`까지 100% 대기, 실패 | 경쟁 쓰기가 대기 없이 성공 | 락 유지 서술 정정 |
| X3 | 고아 prepared 트랜잭션 동안 해당 테이블 `VACUUM`은 그 트랜잭션 이후 죽은 행 제거 불가 | 모두 제거 | vacuum 정지 서술 정정 |
| X4 | 복구 sweep 주기 5초에서 고아 해소까지 주기+1초 이하 | 초과 | sweep 구현 점검 |
| X5 | 참여자 사망 시 2PC는 대기 시간만큼 order 쪽 락 보유, 현행은 0 s | 현행도 락 보유 | 현행 서술 정정 |

- 결정 규칙: 하이브리드는 (i) 성공 경로 p50 증가 20% 이하, (ii) 코디네이터 사망 시 경쟁 쓰기 대기가 sweep 주기 이하
  - (iii) 제거되는 부분 실패 상태 코드(`COMPENSATING`, `COMPENSAT` 접두, tombstone 등)의 코드 규모가 sweep·결정 로그 추가 코드보다 클 때만 시제품 경로 생성
- 미성립 시: 현행 유지, 뒤집을 증거(조건)를 문서에 기록

## 출하 규칙

- 출하 변경마다: PostgreSQL 통합 시험/ 변이 확인(고치기 전 실패·후 통과)/ 기본값 동작 보존/ 되돌리기 절차/ 기존 통합 시험 수정 없이 통과
- 마이그레이션: order DB `V8`, location DB `V5`만 사용
- `V7`(다른 PR 소유)과 독립, `V7` 내용 의존 없이 순서 무관 적용
- 마지막: `fullcheck.sh`를 한 번(잠금 아래), 정확한 수치 기록

## 범위 밖 결정

- CDC(Debezium 계열)와 외부 브로커 도입: 인프라 추가, 현행 폴링·큐 테이블 비용 질문의 근거 부족
- 재검토 조건: 큐 연령 p99가 목표 초과, 큐 테이블 WAL이 전체 WAL의 절반 초과

## 결과 요약

| 후보 | 결정 | 핵심 수치(n) |
|---|---|---|
| E1 큐 부분 인덱스 2개(A5) | ✓ 출하: V8 | `resume` p50 62.3–72.4 → 1.2–1.4 ms(약 52–60배) |
| E1 `fillfactor`/ 자동 vacuum/ 임대 분리/ 배치 claim(A1~A4) | ✓ 현행 유지(전부 반증 발동) | 깨끗한 window n=2/ 오염 window 2개는 같은 방향 |
| E2 `LISTEN/NOTIFY` 깨우기 | ✓ 현행(폴링) 유지 | 깨우기 p50 0.69–0.77 ms 대 폴링 402–510 ms(n=3) |
| D1 advisory 키 통합 | ✓ 현행 유지 | 12,000,000 키 64비트 충돌 0쌍(기대 3.9e-6) |
| D2 락 순서 순열 | ✓ 교착 1건 발견, 수정(`PaymentRefundRepository.updateResult`) | 실코드 6,780 겹침 중 `40P01` 1건 |
| D4 SERIALIZABLE | ✓ 현행(advisory 락) 유지 | B/A 처리량 16 클라이언트 0.382(n=6), 32 클라이언트 0.185(n=3) |
| 9.12 2PC, 하이브리드 | ✓ 현행(workflow, outbox) 유지, 시제품 미출하 | 코디네이터 사망 시 같은 SKU 쓰기 55P03 100%(n=60) |

- E1 A5: 지급 `claim` 41.0–49.4 → 5.1–6.8 ms(약 6.0–9.3배), 깨끗한 같은 window A0·A5 4쌍
- E1 A5 블록: 10,584 → 7, 7,402 / 10
- E1 규칙 이탈: Q11 지급 claim 조건(≤10%) 발동(10.7–16.6%), Q7 A5 p99 비 1.41(한 window)
  - 출하 이유는 영역 1 결정과 ADR-0101
- E1 A1~A4: A1 HOT +0.1%p/크기 1.9배/A2 p99 개선 0/A3 WAL 0.99–1.00배
  - A4 호출 4.7–5.0배 감소(절대 약 3 호출/s)
- E2: 유휴 호출 0 대 1.0/s, 커밋 처리량 notify/plain 8 클라이언트 0.51, 32 클라이언트 0.49(각 n=3)
  - 체크아웃 경로는 worker 아님
- D1: 실제 n≤1,600에서 충돌 확률 7e-14 이하
- D2: 수정 전 코드 1500회 중 29건과 `pgrowlocks` 관측, 수정 뒤 1500회 0건, 회귀 시험은 수정 되돌리면 250쌍 중 7쌍 실패
- D4: 40001 89%, 95%, 과예약 0건
- 2PC: 고아가 vacuum 기준점 고정 20/20, 하이브리드 p50 1.34배(n=3)

## 결과 1: 큐 테이블 레이아웃 (E1)

### 실행한 칸

| 조건 | 실행 |
|---|---|
| A0 현행 | ✓ 동시 3 run(오염 표), A5 쌍 2 run, 6팔 window 3개(1·2 깨끗, 3 오염) |
| A1 `fillfactor=75` | ✓ 6팔 동시 window 3개(window 1·2 깨끗, window 3 오염) |
| A2 자동 vacuum 임계(`scale_factor` 0.02, 임계 50) | ✓ 동일 |
| A3 임대 열 분리(시제품) | ✓ 동일 |
| A4 배치 claim | ✓ 동일 |
| A5 부분 인덱스 2개 | ✓ 동시 3컨테이너 3 run(오염 표), A0와 쌍 2 run(깨끗), 6팔 동시 window 3개 |

#### 깨끗한 window의 수

- A0 대 A5: 쌍 run 2개 + window 1/2 = 4개, A1~A4: window 1/2 = 2개(n=2)
- window 3: 끝에 다른 에이전트 라벨 컨테이너(`eps`, `notify`)·load1 20.05, 오염
- window 4: 잠금 대기 후 추가 실행, 시작부터 같은 라벨 컨테이너·끝 load1 25.18, 오염
- A1~A4의 n=3 깨끗한 window: 미확보

- 재검토 조건(A1~A4 공통): 이력 행 수 또는 완료 일감/s가 이번 부하(결제 복구 60건/s)의 5배 초과
  - 또는 `n_dead_tup`이 `autovacuum_vacuum_threshold + 0.2 × n_live_tup`에 닿아 자동 vacuum 시작 후 claim p99 상승 시 같은 하네스로 재실행

### 실행 조건

- 일감: 결제 복구 60건/s(3%는 worker 경로: claim → 200 ms 처리 / `markForApplication` / 완료 또는 재예약)
- 일감: 재고 workflow 30건/s, webhook 5건/s, 지급 2건/s, 이벤트 릴레이 인스턴스 2개
- 이력 완료 행: 결제 복구 50만(대응 `payment_attempt` 50만), 지급 10만
- 구간: 워밍업 30초 뒤 600초, 자동 vacuum 기본값
- 컨테이너: CPU 2, 메모리 2 GB, PostgreSQL 18.6 기본 설정에 `pg_stat_statements`만 추가
- 오염 기준(사전 등록): run 시작·끝 `measure-lock.sh status`의 load1 > 12 또는 `atlasexp=queuetx` 외 컨테이너

### 쌍 run: A0 대 A5

- 두 조건을 같은 호스트 부하에서 동시 실행, 시작 load1 7.86(1분 평균), 끝 11.64, 라벨은 `queuetx`뿐(오염 기준 미해당)
- 범위는 두 run의 최소–최대

| 지표(10분, 워밍업 제외) | A0 현행 | A5 부분 인덱스 2개 |
|---|---|---|
| 결제 복구 `resumeExpiredApprovalWaits` 호출 지연 p50 (ms) | 69.9–71.8 | 1.2–1.2 |
| 같은 질의 p95 / p99 (ms) | 228.8–229.9 / 336.7–494.3 | 6.0–7.0 / 20.1–24.1 |
| 지급 `claim` 호출 지연 p50 (ms), n=73/run | 41.0–41.3 | 6.4–6.8 |
| 같은 질의 p95 / p99 (ms) | 149.7–211.8 / 209.9–320.1 | 25.1–38.7 / 60.9–104.4 |
| 결제 복구 claim p50 / p95 / p99 (ms), n=3,174–3,283/run | 1.6–1.8 / 9.9–11.1 / 31.1–33.6 | 1.7–1.8 / 11.1–11.7 / 30.5–35.2 |
| 서버 쪽 `resume` 평균 / 기준 문장(INSERT) 평균 | 265–287배 | 0.1–0.5배 |
| 서버 쪽 지급 `claim` 평균 / 기준 문장 평균 | 163–172배 | 18–21배 |
| WAL(KB/완료 일감) | 5.97–6.06 | 5.88–5.90 |
| `payment_recovery_job` HOT 비율 | 3.5–3.6% | 3.5–3.6% |
| `payment_recovery_job` 죽은 튜플 최대 / 자동 vacuum | 121693–123166 / 1회 | 122632–122792 / 1회 |

### 큐 테이블별 HOT·죽은 튜플 (A0, 1번 run)

- 3 run의 HOT 비율은 3.4% 범위 0.1%p 안

| 테이블 | 삽입 | 갱신 | HOT 비율 | 죽은 튜플 최대 | 자동 vacuum |
|---|---|---|---|---|---|
| `payment_recovery_job` (라이브 54만) | 35,957 | 74,773 | 3.4% | 75,753 | 0 |
| `paypal_webhook_retry` | 3,013 | 4,003 | 0.0% | 660 | 10 |
| `order_inventory_reservation_workflow` | 18,128 | 23,263 | 32.0% | 3,932 | 7 |
| `settlement_payout_dispatch_outbox` | 1,212 | 2,053 | 8.5% | 1,989 | 0 |
| `order_inventory_event_cursor` | 0 | 7,232 | 100.0% | 89 | 7 |

### 오염 표 (동시 3 run)

| 조건 | claim p50 / p95 / p99 (ms) | `resume` p50 (ms) | 지급 `claim` p50 (ms) | 기준 INSERT 평균 (ms) |
|---|---|---|---|---|
| A0 (n=3) | 11.4–11.9 / 67.0–70.4 / 145.1–161.4 | 207.6–227.6 | 202.0–247.3 | 1.15–1.17 |
| A5 (n=3) | 23.2–24.5 / 108.3–113.6 / 178.4–212.3 | 13.4–14.2 | 55.9–69.3 | 2.16–2.29 |

- A5 claim 지연의 원인은 인덱스 아님: 같은 run 기준 문장(INSERT, 인덱스 무관)이 A5 window에서 약 2배 느림
- 그래서 본표(같은 window 동시 실행)와 같은 run 안 비율로만 비교

### 6팔 동시 window (window 1·2 깨끗)

- window 1: 시작 load1 4.87(1분 평균)/ 끝 8.99/ window 2: 시작 8.06/ 끝 7.50/ 라벨은 `queuetx`뿐(오염 미해당)
- 값은 두 window의 최소–최대(n=2), 컨테이너 6개(CPU 2씩)를 한꺼번에 돌려 load1의 일부는 이 실험 자체

| 지표 | A0 현행 | A1 ff 75 | A2 vacuum | A3 임대 분리 | A4 배치 claim | A5 인덱스 |
|---|---|---|---|---|---|---|
| `payment_recovery_job` HOT % | 3.5–3.7 | 3.6–3.8 | 3.5–3.6 | 0.0–0.0 | 3.0–3.2 | 3.7–3.8 |
| WAL(KB/완료 일감) | 5.11–5.16 | 5.01–5.05 | 5.10–5.12 | 5.11–5.12 | 5.16–5.18 | 5.09–5.12 |
| claim p50 (ms) | 1.6–1.7 | 1.6–1.7 | 1.7–1.8 | 1.5–1.6 | 1.8–2.1 | 1.5–1.6 |
| claim p95 (ms) | 7.9–9.0 | 7.0–7.7 | 8.1–8.4 | 7.3–7.7 | 7.5–9.9 | 7.7–8.8 |
| claim p99 (ms) | 17.6–22.7 | 13.5–27.8 | 17.2–25.3 | 15.6–21.0 | 14.6–29.3 | 17.4–31.9 |
| 죽은 튜플 최대 | 75401–75587 | 76277–76608 | 17806–18163 | 76206–76234 | 75569–76247 | 75917–76326 |
| 죽은/라이브 % | 14.0–14.1 | 14.2 | 3.3–3.4 | 14.2 | 14.1–14.2 | 14.1–14.2 |
| `payment_recovery_job` 자동 vacuum | 0 | 0 | 5 | 0 | 0 | 0 |
| 표+인덱스 증가 (KB) | 8864–9520 | 17360–17512 | 8344–8472 | 8600–9344 | 9048–9272 | 8296–8696 |
| claim 질의 수 / 완료 일감 | 0.089–0.091 | 0.09 | 0.09 | 0.09 | 0.018–0.019 | 0.09 |
| `resume` p50 (ms) | 62.3–72.4 | 67.5–81.4 | 63.2–74.4 | 62.9–74.4 | 58.1–64.8 | 1.2–1.4 |
| 지급 `claim` p50 (ms) | 44.2–49.4 | 49.3–50.1 | 44.7–56.3 | 47.9–56.9 | 43.1–51.1 | 5.1–5.3 |

- 같은 window A0 대비 비(window별 최소–최대): claim p50 A1 0.95–1.00/A2 1.00–1.03/A3 0.92–0.94
  - A4 1.12–1.18/A5 0.91
- claim p99 비: A1 0.77–1.23/ A2 0.98–1.11/ A3 0.89–0.92/ A4 0.83–1.29/ A5 0.99–1.41
- WAL/일감 비: A1 0.98/ A2 0.99–1.00/ A3 0.99–1.00/ A4 1.00–1.01/ A5 0.99–1.00
- A4 질의 감소: window 1 5.0배(0.0913 → 0.0182), window 2 4.7배(0.0886 / 0.0189)
- A4 완료 일감: 36779 대 37299(−1.4%), 37053 대 37176(−0.3%)
- window 3(오염: 끝 load1 20.05, 라벨 `eps`·`notify`)
  - claim p50: 8.7(A0) 10.0(A5) 8.7(A1) 9.2(A2) 8.9(A3) 10.5(A4) ms
- window 3 p99: 179.7/ 218.7/ 193.6/ 186.1/ 203.1/ 258.7 ms/ 모든 조건 5~10배 느림
- window 3 서버 카운터는 깨끗한 window과 같음: HOT 3.3/3.6/3.2/3.2/0.0/2.9%
  - 죽은 튜플 비율 14.2/14.1/14.3/3.3/14.1/14.1%
- window 4(오염: 시작부터 `eps`·`notify`, 끝 load1 25.18, 모든 조건 새 컨테이너)
  - claim p50: 10.7(A0) 10.9(A5) 9.8(A1) 10.2(A2) 10.0(A3) 13.0(A4) ms
- window 4 p99: 291.5/ 234.6/ 235.4/ 256.2/ 289.5/ 339.6 ms
- window 4 서버 카운터: HOT 3.1/3.5/3.0/2.9/0.0/2.8%, WAL 4.61/4.57/4.57/4.61/4.61/4.64 KB/일감
- window 4: 죽은 튜플 비율 14.1/14.0/14.2/3.3/14.1/14.2%, 표+인덱스 9904/9304/19200/8776/11016/11080 KB
- window 4: claim 질의 수/완료 일감 0.07/0.08/0.07/0.07/0.07/0.01
  - `resume` p50 265.1/6.7/290.5/263.0/269.2/237.7 ms
  - 지급 `claim` p50 315.0/40.7/337.6/370.2/530.5/379.3 ms

### Q2 별도 시험: claim 문장 단독 HOT 비율 (부하 무관 개수)

- `payment_recovery_job`에 `PENDING` 1500행, claim SQL 하나씩 1500회, `fillfactor` 100 대 75 각 n=3, 직전 `VACUUM`

| `fillfactor` | HOT 비율 (3 run) |
|---|---|
| 100 | 78.3%, 78.4%, 78.0% |
| 75 | 100.0%, 100.0%, 100.0% |

### Q9, Q10 근거: 이력에 비례하는 질의

- 실제 앱 JAR을 PostgreSQL에 붙여 60초 유휴/`pg_stat_statements` 판독(결제 복구 이력 0 대 50만/지급 25만/workflow 10만 시드
  - 앱 기동 뒤 시드하고 재기동)
- 계획은 `EXPLAIN (ANALYZE, BUFFERS)`

| 질의 | 이력 0 | 이력 50만(지급 25만) | 인덱스 뒤 |
|---|---|---|---|
| 결제 복구 `resume`, 호출당 블록 | 0.0 | 9,091 | 7 (57.5만 행에서 10,584 → 7) |
| 지급 `claim`, 호출당 블록 | 0 | 9246 | 20만 행 7402 → 10, 100만 행 36030 / 11 |
| 앱 전체 DB 시간/s (유휴) | 2.9 ms/s | 95.8 ms/s | 설계상 제외(유휴 앱 전체 비교 밖) |

### 가설 결과

| # | 결과(수치, n) | 반증 발동 여부 | 해석 |
|---|---|---|---|
| Q1 | HOT 3.4%(동시 3 run), 3.5–3.6%(쌍 2 run) | 미발동(< 30%) | 정상 경로 두 갱신의 인덱스 열 변경, HOT 불가 |
| Q2 | claim 단독 HOT 78.0–78.4%(n=3, ff 100), 100%(ff 75) | 미발동(≥ 50%) | 실제 부하 3.4%, claim 대상은 방금 삽입된 꽉 찬 페이지 |
| Q3 | A1 HOT 3.6–3.8% 대 A0 3.5–3.7%(+0.1%p)/ WAL 0.98배/ 크기 1.9배 | 발동(HOT +20%p 미달/ WAL −15% 미달) | 새 페이지 25% 공백/ 크기 2배/ HOT 불변 |
| Q4 | A2 claim p99 비 0.98–1.11, 자동 vacuum 5회, 죽은 튜플 14.0 → 3.3% | 발동(p99 −20% 미달) | vacuum은 돌지만 p99 개선 0 |
| Q5 | A3 WAL/일감 0.99–1.00배, claim p50 비 0.92–0.94, HOT 0.0% | 발동(WAL −30% 미달) | 정상 경로 인덱스 열 갱신 유지, WAL 동일 |
| Q6 | A4 질의/완료 5.0배(window 1)/ 4.7배(window 2)/ 완료 −1.4%/ −0.3% | 발동(window 2 5배 미만/ 처리량 감소) | 절감 3400 → 670 호출(약 4.7 / 1.1 호출/s)/ 60건/s 대비 소폭 |
| Q7 | A5 p99 비 0.99, 1.41(window 1/2), 쌍 0.98/1.05 | A5/A1/A4 발동(1.10 초과) | 표본 약 3200 꼬리, p50 비 0.91–1.18 |
| Q8 | A0 `n_dead_tup` 최대 75753 / 라이브 537698 = 14.1% | 미발동(≤ 20%) | 문턱(약 10.8만) 미달, vacuum 0회, 죽은 튜플 적체 |
| Q9 | 블록 10배 이상 질의 2개(9,091·9,246 대 0) | 미발동 | 이력 비례 질의 2개 확인 |
| Q10 | resume 10584 → 7(99.93%), 지급 36030 / 11(100만), WAL −1% | 미발동 | 1% 이하 블록, WAL 증가 0건 |
| Q11 | resume 1.2–1.4 대 62.3–72.4 ms(1.7–2.2%), claim 10.7–16.6% | 지급 claim 발동 | 잔여 시간은 backlog(약 1,900행) 정렬 비용 |

- Q3: 표+인덱스 17360–17512 KB 대 8864–9520 KB(약 1.9배), 실제 부하 갱신은 `status`·`available_at` 인덱스 열 변경
- Q4: 죽은 튜플 최대 17,806–18,163, vacuum은 돌지만 claim p99 불변
- Q5: 본표 HOT 비율 0.0%(HOT였던 claim 갱신이 작은 표로 이동)
- Q7 다른 조건 p99 비: A1 0.77–1.23, A2 0.98–1.11, A3 0.89–0.92, A4 0.83–1.29
- Q7: A5 1.10 초과는 쌍 run 4개 중 1개(window 2), 같은 window A0도 17.6 → 22.7 ms로 흔들림
- Q9: 위험 지표 질의(지급 backlog 집계)도 9,246
- Q10: 지급 claim 7,402 → 10(99.86%, 20만 행), WAL 5.88–5.90 대 5.97–6.06 KB/일감(−1%)
- Q11: 지급 claim 쌍 run 15.6–16.6%, window 1 10.7%, window 2 11.5%
- Q11: A5 `EXPLAIN`은 due 인덱스 비트맵 스캔 3,361행, 힙 142블록, 실행 3.6 ms

### 결정 (영역 1)

- **A5(V8 부분 인덱스 2개)만 출하, A1~A4는 전부 반증 발동으로 미채택(A1~A4 깨끗한 window n=2, 오염 window 3·4 같은 방향)**
- A1 `fillfactor` 75: HOT +0.1%p, 크기 1.9배
- A2 자동 vacuum: p99 개선 0(죽은 튜플 14.0 → 3.3%)
- A3 임대 열 분리: WAL 변화 없음, 구현·SQL 변경 범위만 큼
- A4 배치 claim: 호출 4.7~5.0배 감소, 절대량 작고 호출당 지연 증가
- 규칙 이탈(숨기지 않음): 결정 규칙은 "Q9~Q11 모두 성립 + Q7 회귀 없음"
- Q11(지급 claim p50 ≤ A0의 10%): 쌍 run 15.6–16.6%, window 1/2 10.7%/11.5%로 발동
  - Q7은 A5 p99 비 1.41(한 window)
- 출하 이유 (a): 서버 카운터 결정적(블록 10584 → 7, 7402 / 10, 100만 행 36030 / 11)
- 출하 이유 (b): 지급 claim 잔여 시간은 이력 아닌 backlog(약 1,900행) 정렬 비용
- 출하 이유 (c): A5 claim p50 비 0.91–1.15, WAL 0.99–1.00, p99 1.41은 같은 window A0도 흔들리는 꼬리 표본
- 판단 근거를 ADR-0101에 동일 기록
- 출하: V8 부분 인덱스 2개(`ix_payment_recovery_job_waiting_for_buyer`, `ix_settlement_payout_dispatch_leased`)
- 검증: PostgreSQL 통합 시험 2개, 인덱스 제거 변이에서 둘 다 실패(확인)

## 결과 2: 깨우기 대 LISTEN/NOTIFY

### 실행 조건 (깨우기, 폴링 대 LISTEN)

- 실제 workflow 삽입, claim SQL(`LocationReservationRepository.claimNextDue`와 같은 문장)을 PostgreSQL 18.6 컨테이너(CPU 2)에 직접 실행
- 앱 코드 경로에 NOTIFY를 심은 변형은 미제작(아래 결정 이유)
- run마다 `workflow` 표를 비우고 시작
- 본표: 호스트 잠금 보유 재실행, run 시작 `measure-lock.sh status` load1 2.5~6.5(1분 평균), 라벨 컨테이너는 `queuetx`(이 실험)뿐으로 사전 등록 기준상 오염 아님
- 이전 잠금 밖 첫 시도(오염 표 아래): 하네스 결함으로 폐기

### 하네스 결함 찾기 (첫 시도 NOTIFY 표본 n=11, 0의 원인)

- 원인: psycopg `notifies()` 제너레이터는 **제너레이터 실행 중 도착한 알림만** 수신
- 첫 하네스: 알림 하나 수신 후 제너레이터 종료, claim 비우기, 새 제너레이터 개시 → 비우는 동안 도착 알림 폐기
  - 그 행은 안전망 폴링(30 s)에서야 claim
- 고침: 별도 스레드가 `notifies()`를 계속 실행하며 `Event` 설정, 워커는 `Event.wait(30 s)` 뒤 `clear()`하고 claim 비움(비우는 중 알림 도착 시 Event 재설정)
- 확인: 고친 하네스 NOTIFY run 3개가 도착 5/s × 20 s에서 n=67, 100, 96으로 모든 행 포착(폴링 run n=79~107)
- 설계 제약: **리스너는 알림 수신 제너레이터를 계속 열어 두고, 알림은 신호일 뿐이라 놓침 시 안전망 폴링이 복구**

### W1·W2 깨우기 지연 (n=3 run)

| 방식 | run | n | p50 (ms) | p95 (ms) | p99 (ms) | claim 호출 수 | 삽입 커밋 p50 (ms) |
|---|---|---|---|---|---|---|---|
| 폴링 1 s | 1 | 99 | 509.8 | 916.1 | 998.8 | 119 | 1.40 |
| 폴링 1 s | 2 | 86 | 421.1 | 950.5 | 988.2 | 106 | 1.33 |
| 폴링 1 s | 3 | 79 | 402.4 | 883.1 | 923.8 | 99 | 1.44 |
| 폴링 0.2 s | 1 | 93 | 108.6 | 201.0 | 205.2 | 190 | 1.32 |
| 폴링 0.2 s | 2 | 107 | 95.6 | 197.0 | 201.7 | 204 | 1.27 |
| 폴링 0.2 s | 3 | 98 | 99.4 | 192.0 | 204.6 | 195 | 1.38 |
| NOTIFY + 안전망 30 s | 1 | 67 | 0.77 | 1.05 | 1.89 | 134 | 2.61 |
| NOTIFY + 안전망 30 s | 2 | 100 | 0.69 | 0.97 | 1.48 | 200 | 2.63 |
| NOTIFY + 안전망 30 s | 3 | 96 | 0.74 | 1.56 | 2.04 | 192 | 2.65 |

- 오염 표(잠금 밖 첫 시도): 0.2 s 폴링 p95·p99 1.1~2.2 s가 1 s 폴링보다 큰 것은 호스트 부하와 앞 run의 행 적체
  - 재실행(0.2 s 폴링 p99 201.7~205.2 ms)으로 정정

### W3 유휴 질의 부하 (일감 0, 20초)

| 방식 | claim 호출 수 (20 s) | 호출/s |
|---|---|---|
| 폴링 1 s | 20 | 1.0 |
| 폴링 0.2 s | 98 | 4.9 |
| NOTIFY + 안전망 30 s | 0 | 0.0(30 s 안전망이 20 s 안에 발동하지 않음, 기대 0.033/s) |

- 실제 앱 JAR 60초 유휴 `pg_stat_statements`(이력 0): 앱 전체 48.5 호출/s, 이 중 workflow claim 0.98/s

### W4 NOTIFY 커밋 처리량 영향

| 클라이언트 | plain tps (3 run) | notify tps (3 run) | 평균 비 |
|---|---|---|---|
| 1 | 8029/8179/8214 | 6642/6735/6663 | 0.82 |
| 8 | 17764/18050/17556 | 10090/6973/10011 | 0.51 |
| 32 | 19840/20119/19638 | 9839/9640/9889 | 0.49 |

- NOTIFY: 커밋 때 전역 알림 큐 잠금, 알림 송신 커밋 전체 직렬화
- 클라이언트 1개 0.82: `pg_notify` 문장 하나의 왕복 혼입
- 오염 표(잠금 밖 첫 시도): 8 클라이언트 0.37, 32 클라이언트 0.21, 호스트 혼잡 시 직렬화 지점 확대

### W5 리스너 연결

- 리스너는 풀 밖 전용 연결 1개(풀 안 연결 사용 시 Hikari 10 중 1개 상시 점유, 요청 가용 연결 9개)
- 서버 백엔드 +1(`pg_stat_activity` 조회: 리스너 세션 1개), `max_connections` 기본 100에서 인스턴스당 1 사용
- 앱 변형 미제작(설계상 제외: 리스너 연결은 DB 세션만 측정)

### 가설 결과 (깨우기, 폴링 대 LISTEN)

| # | 결과(수치, n) | 반증 발동 여부 | 해석 |
|---|---|---|---|
| W1 | 1 s 주기 p50 402.4–509.8 ms(n=3), p99 923.8–998.8 ms | 미발동(350~650 ms 안) | 도착 균등, 주기 1초 모델 일치, 0.2 s 주기 p50 95.6–108.6 ms |
| W2 | NOTIFY p50 0.69–0.77 ms, p99 1.48–2.04 ms(n=3) | 미발동(≤ 50 ms, ≤ 200 ms) | 깨우기 지연은 폴링의 약 600분의 1 |
| W3 | 유휴 0.0/s 대 1.0/s(폴링), 4.9/s(0.2 s 폴링) | 미발동(≤ 10%) | 안전망 30 s는 유휴 질의를 사실상 제거 |
| W4 | 8 클라이언트 0.51배, 32 클라이언트 0.49배, 1 클라이언트 0.82배 | 발동(> 10% 하락) | 알림 송신 커밋 직렬화 |
| W5 | 풀 밖 전용 연결 +1, 서버 백엔드 +1 | 미발동 | 연결 비용 소폭 |

### 결정 (영역 2)

- **`LISTEN/NOTIFY` 깨우기 미출하, 폴링 유지**
- 근거: 지연(W2)/유휴 부하(W3)는 NOTIFY 우위, 결정 규칙은 W2/W3/W4 모두 성립 + 사용자 영향 경로 지연 단축 조건
- W4 발동: 8·32 클라이언트 커밋 처리량 약 절반
- 체크아웃 경로 지연은 worker 무관: `LocationReservationServiceImpl.submit`이 workflow를 곧바로 `process`(코드), 폴링 worker는 재시도·복구 경로만 담당
  - 1초 폴링 평균 약 0.4~0.5초 대기는 복구 지연
- 재검토 조건 ①: 복구 경로 재시도 지연의 사용자 영향 SLO(예: 재고 예약 복구 p99 < 200 ms) 발생 시
  - 근거는 W2(p99 2 ms), 알림 송신 동시 커밋 8 미만 제한(W4: 1 클라이언트 0.82배) 또는 0.2 s 폴링(p99 205 ms
  - 유휴 4.9 호출/s) 비교
- 재검토 조건 ②: 알림 커밋 동시성이 8 미만으로 구조적 제한 측정 시
- 앱 코드 경로 옵트인 리스너 변형 미제작, 제작 시 설계 제약(제너레이터 상시 유지, 안전망 폴링 필수, 풀 밖 전용 연결) 준수

### 주장 표 (영역 1·2)

| 주장 | 증거 | 확신도 |
|---|---|---|
| 폴링 질의 2개가 이력 행 수에 비례, 부분 인덱스로 차단 | 블록 10584 → 7(`EXPLAIN` BUFFERS), 유휴 앱 호출당 9091·9246 블록, 깨끗한 4쌍 p50 | 확인 |
| 실제 부하 `payment_recovery_job` HOT 3.4%, claim 단독 78% | 위 표, Q2 n=3+3 | 확인 |
| 10분 자동 vacuum 0회에도 claim p99 영향 0 | A0 14.1%, A2(vacuum 5회, 3.3%) p99 비 0.98–1.11 | 확인 |
| `fillfactor`/ 자동 vacuum/ 임대 분리/ 배치 claim는 현행 우위 아님 | 깨끗한 window n=2/ 오염 window 2개 같은 방향 | local-only(에이전트 보고) |
| NOTIFY는 커밋 처리량 하락(8 클라이언트 0.51, 32 클라이언트 0.49) | pgbench 각 n=3, 잠금 아래 | 확인 |
| NOTIFY 깨우기 p50 0.69–0.77 ms, 폴링 1 s p50 402–510 ms | 하네스 수정 뒤 n=3 | 확인(하네스 결함은 `notifies()` 제너레이터의 사이 알림 폐기) |

## 영역 3a·3b: advisory 락 키와 락 순서

### 3a 결과: advisory 락 키

#### 호출 지점 전수

- 근거: `git grep pg_advisory`·`pg_try_advisory` 결과 9줄, 8개 파일, 운영 코드

| 호출 지점 | 키 템플릿 | 자원 종류 | 범위 | 보유 경로 |
|---|---|---|---|---|
| `StockRepository.lockOrder` | `<orderId>` (36자 UUID, Hibernate `VERSION_7`) | 주문 단위 재고 예약/확정/해제/복원 직렬화 | xact | `InventoryServiceImpl` 4곳 |
| `PaymentRefundRepository.lockAttempt` | `<attemptId>` (36자 UUID, `JdkIdGenerator` = v4) | 결제 시도 단위 환불 예약 | xact | `PaymentRefundWorkflow.reserveRefundOperation` 1곳 |
| `OrderRefundRepository.lockIdempotencyKey` | `order-refund:<orderId>:<key>` (key는 자유 문자열 ≤128) | (주문, 환불 멱등 키) | xact | `OrderRefundServiceImpl.reserveRefund` 1곳 |
| `SettlementJournalRepository.lockSellerPayouts` | `settlement-payout:<sellerId>` | 판매자 지급 가능액 읽고 쓰기 | xact | `SettlementServiceImpl` 3곳 + `SettlementPayoutServiceImpl` 11곳 |
| `BuyerLockRepository.lockBuyer` | `<campaignId>:<buyerRef>` (`buyerRef`는 API 경계에서 `buyer_id::text`, UUID) | 캠페인 안 구매자 한도 | xact | `OrderServiceImpl` 2곳(주문 행 락 뒤) |
| `ExpirySweepLockRepository.runExclusive` | `expiry-sweep:<workflow>`/ workflow ∈ {`orders`/ `checkouts`} | 만료 sweep 단일 실행 | **session**(`pg_try_advisory_lock`/ `finally`에서 unlock/ 연결 점유) | `OrderServiceImpl`/ `CheckoutPaymentServiceImpl` sweep 각 1곳 |
| `CapacityAdjustmentRepository.lockAdjustmentKey` | 구 `<seller>:<scope>:<sku>:<key>`/ 신 `len:part` 연결(`InventoryAdvisoryLock.encode`)/ **둘 다 고정 순서(구→신)** | (판매자/ 위치/ SKU/ 조정 키) | xact | `InventoryCapacityAdjustmentServiceImpl` 2곳 |
| `LocationRepository.transfer` | 구 `<seller>:<sku>:<key>`/ 신 `encode(seller, sku, key)`/ 구→신 순 | (판매자/ SKU/ 이전 키) | xact | `InventoryServiceImpl.transfer` 1곳 |

- advisory 락 이름 공간은 데이터베이스 단위 분리
- `atlas-application`은 `atlas-inventory`를 포함해 order DB 하나에 재고 테이블도 보유(`V1__baseline.sql`의 `inventory_pool`, `inventory_reservation`)
- 이 구성에서 위 8개 템플릿은 모두 같은 락 공간 사용
- 위치 서비스 분리 시(`atlas-inventory-location`, 자체 DB) 재고 키 3개만 그 DB에 있고 다른 템플릿과 미충돌
- 아래 판정은 더 나쁜 쪽(단일 DB) 기준

#### 형식 언어 판정 (3a-1)

- 각 템플릿을 정규식으로 기술(UUID 36자 16진, 자유 문자열 인쇄 가능 ASCII, 콜론 포함)
  - 유한 오토마타 곱으로 모든 쌍 45개의 교집합 공집합 여부 계산

| 판정 수준 | 교집합이 있는 쌍 | 교집합 없는 쌍 |
|---|---|---|
| 형식(UUID는 버전 무관 36자 16진 문자열) | 5쌍: 주문 id×시도 id, 구 용량조정×이전, 구매자 자유 ref 2쌍, 구매자 ref 쌍 | 40쌍 |
| 생성기(주문 id는 v7, 시도 id는 v4: 버전 니블 `7` 대 `4`) | 4쌍: 위에서 주문 id×결제 시도 id만 제외 | 41쌍 |

- 가설 3a-1 후보(접두어 없는 UUID 문자열 키: 주문 id·결제 시도 id)는 **형식 수준 같은 언어**(둘 다 36자 UUID 문자열)
- 주문 id는 Hibernate `VERSION_7`(DB 기본값 `uuidv7()`), 시도 id는 `JdkIdGenerator`
- `JdkIdGenerator` 10만 개 버전 니블: v4 100000, v7 0, 기타 0, 두 생성기 출력 언어는 버전 니블 차이로 서로소
- 시도 id를 주문 id에서 유도 코드 부재(`ids.generateId()` 독립 생성)
- 교집합 나머지는 **자유 문자열 필드의 콜론 포함 구 구분자 형식**
- 구 용량조정 `<seller>:DEFAULT:<sku>:<key>`와 구 이전 `<seller>:<sku>:<key>`는 이전 sku `DEFAULT`, key `<sku2>:<key2>`일 때 동일 문자열
- 이것이 재고 모듈 `encode`(길이 접두) 도입, 구·신 두 키 동시 획득의 이유이며 이미 해결(`InventoryAdvisoryLockTest`가 신형 구분 고정)
- 구매자 키 자유 ref 교집합은 `campaignId == sellerId`(서로 다른 엔티티의 독립 v7 id) 필요 조건
- `AdmissionController`가 `requireOwnBuyerRef`(`buyer_id::text` 일치 검사)를 거쳐 티켓 생성, 이 경로 `buyerRef`는 UUID 문자열(콜론 없음), UUID ref 언어는 구 키와 교집합 0
- 다른 진입 경로의 자유 문자열 `buyerRef` 허용 여부는 `설계상 제외`(코드 읽기 미수행)
- 접두어 템플릿(`order-refund:`, `settlement-payout:`, `expiry-sweep:`)은 첫·둘째 글자가 UUID 언어와 달라 다른 모든 템플릿과 서로소
- 고정 폭 UUID 선행 템플릿(`order-refund:<UUID>:<key>`, `<UUID>:<UUID>`)은 파싱 유일, 키 내부 모호성 0

#### 해시 균일성과 충돌 개수 (3a-3)

- 템플릿 12개 × 1000000개(합 12000000개), 서로 다른 키 문자열 수는 템플릿마다 1000000(중복 키 0)

| 템플릿 | n | 서로 다른 키 | 길이 | 하위 32비트 쌍(관측 / 기대) z | 상위 32비트 쌍 z | 64비트 쌍 |
|---|---:|---:|---|---|---|---:|
| T1a_order_v7_burst | 1000000 | 1000000 | 36–36 | 126 / 116.4, z=+0.89 | 117 / 116.4, z=+0.05 | 0 |
| T1b_order_v7_year | 1000000 | 1000000 | 36–36 | 122 / 116.4, z=+0.52 | 134 / 116.4, z=+1.63 | 0 |
| T2_attempt_v4 | 1000000 | 1000000 | 36–36 | 111 / 116.4, z=-0.50 | 123 / 116.4, z=+0.61 | 0 |
| T3a_order_refund_return | 1000000 | 1000000 | 93–93 | 101 / 116.4, z=-1.43 | 116 / 116.4, z=-0.04 | 0 |
| T3b_order_refund_seq | 1000000 | 1000000 | 58–59 | 118 / 116.4, z=+0.15 | 109 / 116.4, z=-0.69 | 0 |
| T4_settlement_payout | 1000000 | 1000000 | 54–54 | 117 / 116.4, z=+0.05 | 103 / 116.4, z=-1.24 | 0 |
| T6a_buyer_uuid | 1000000 | 1000000 | 73–73 | 133 / 116.4, z=+1.54 | 123 / 116.4, z=+0.61 | 0 |
| T6b_buyer_seq | 1000000 | 1000000 | 44–47 | 124 / 116.4, z=+0.70 | 124 / 116.4, z=+0.70 | 0 |
| T7a_legacy_capacity | 1000000 | 1000000 | 63–69 | 106 / 116.4, z=-0.97 | 135 / 116.4, z=+1.72 | 0 |
| T7b_legacy_transfer | 1000000 | 1000000 | 86–86 | 124 / 116.4, z=+0.70 | 116 / 116.4, z=-0.04 | 0 |
| T8a_encoded_capacity | 1000000 | 1000000 | 70–77 | 120 / 116.4, z=+0.33 | 116 / 116.4, z=-0.04 | 0 |
| T8b_encoded_transfer | 1000000 | 1000000 | 93–93 | 121 / 116.4, z=+0.42 | 150 / 116.4, z=+3.11 | 0 |

- 32비트 절단 검정 24개(템플릿 12 × 하위·상위): 모두 `|z| ≤ 4`, 최대 `|z|` 3.11, 기대값 116.42는 `n(n-1)/2/2^32`
- 하위 16비트 65,536칸 카이제곱(자유도 65,535) 12개: `z` 범위 -0.64 ~ +1.07, 4σ 밖 0개
- 비트 64개 × 12집합 = 768개 편향 검정: 4σ 밖 0개, 최대 `|z|` 3.87
- 64비트 전체 해시 동일 서로 다른 키 쌍: 템플릿별 12개 모두 0, 12000000개 합산 0쌍(기대값 `N(N-1)/2/2^64` = 3.903e-06)
- 32비트 네이티브 `hashtext(key)`는 `hashtextextended(key,0)` 하위 32비트 쌍 수와 동일(`T1b` 122/ `T3a` 101/ `T7a` 106/ 세 템플릿 일치/ 기대 116.42)
- 검정력 확인(양성 대조): `T1a`(v7 앞 12글자는 시각뿐) 쌍 9,264,156,140개
- `T4`(앞 12글자 상수 접두) 쌍 `499,999,500,000`개, 4σ 밖
- 양성 대조 `T2`(v4 앞 12글자에 무작위 44비트 잔존)는 120개로 기대(116.42)와 같아 4σ 안, 이 통계는 약한 입력을 포착
- 다중 비교: 검정 24 + 12 + 768개, 최댓값 3σ대는 우연 범위(768개 중 최대 `\|z\|` 3.87 확률 약 0.08)
- 위치 쪽 `V2` 마이그레이션 tombstone 6행

#### 충돌 확률과 비용 (3a-2)

- 생일 한계 `P ≈ n²/2^65`, 사전 등록 `n = 10^4`: `P = 2.711e-12`(정확식 `n(n-1)/2/2^64` = 2.710e-12), 기준 `10^-11` 미만
- 실제 `n` 근거: 동시 보유 서로 다른 advisory 키 수 = (DB 연결 수) × (트랜잭션 하나 보유 advisory 키 수 ≤ 3, 여유 4)
- 연결 수 출처: `sizing-envelope.md` §3.4(T3 120 연결, RDS 기본 약 400), `capacity-model.md`(100만 DAU 36노드 × 10 = 360)
- 기본 `max_locks_per_transaction` 64 × `max_connections` 100 = 6,400칸, `n = 10^4`는 공유 락 테이블에도 미수용 값

| 가정 | n(최대) | P(동시 보유 키 중 충돌) |
|---|---:|---:|
| T1: 앱 2대 × Hikari 10 = 20 연결 | 80 | 1.713e-16 |
| T3: 120 연결 | 480 | 6.232e-15 |
| 100만 DAU: 360 연결 | 1,440 | 5.617e-14 |
| RDS 기본 400 연결 | 1,600 | 6.935e-14 |
| 사전 등록 값 | 10,000 | 2.710e-12 |

- 충돌 1회 비용: advisory 락은 상호 배제만 제공, 서로 다른 두 논리 키의 같은 64비트 값은 **서로 직렬화될 뿐** 직렬화 보장 불변
- 비용: 상대 트랜잭션 보유 시간(밀리초~초) 대기, `lock_timeout` 5 s 초과 시 요청 1건의 `55P03` 실패·재시도
- 거짓 공유의 교착화: 서로 다른 두 쌍의 동시 충돌 + 반대 순서 필요, 확률은 위 `P`의 제곱 이하
- 연간 기대 발생(가정, 측정 아님): T3 주문 300 TPS × 주문당 advisory 획득 8회 = 2,400/s
  - 평균 동시 보유 480 → 연 1.97e-06회
- 연간 기대: T2 주문 50 TPS(획득 400/s, 평균 200) → 연 1.36e-07회
- 대안 키 형식 충돌 확률(n = 480 / 10,000): 현행 64비트 6.2e-15 / 2.7e-12
- 대안: 분류 태그 + 32비트 해시(`pg_advisory_xact_lock(int,int)`) 2.7e-05 / 1.2e-02, 해시 56비트 + 타입 태그 8비트 1.6e-12 / 6.9e-10(기준 `10^-11` 초과)
- 자원 종류 간 충돌의 구조적 차단 태그 방식은 해시 비트 손실로 확률 증가

#### D1(advisory 키 통합) 결정: 현행 유지

- 실제 의미 충돌 없음: 서로 다른 자원 종류의 같은 키 문자열 쌍은 생성기 수준 구 구분자 재고 키 둘(용량조정×이전)뿐, `encode` + 구·신 이중 잠금으로 해결
- 주문 id(v7)와 결제 시도 id(v4)는 같은 언어 아님
- 이득 없음: 통합은 모든 키에 길이 접두·종류 태그 부착, 실제 `n` 충돌 확률 6e-15 이하, 태그 방식은 확률 증가
- 비용만 발생: 구·신 이중 잠금 전환, 혼재 시험
- 키 형식 불변, 롤링 배포 혼재 시험 미사용(사전 등록: 키 변경 결정 시에만)
- 뒤집을 증거 1: 주문 id/결제 시도 id 생성기가 같은 버전/언어 또는 한쪽 유도 시 접두어 없는 두 키가 충돌 후보, `attempt:` 접두를 구/신 이중 잠금으로 도입
- 뒤집을 증거 2: 구 재고 키(`legacyDelimited`)의 전 인스턴스 신 버전 후 다음 릴리스 제거 가능성
  - 제거 시 용량조정·이전마다 advisory 왕복 1회 감소(이득 계산 없음)

### 3b 결과: 락 순서 순열 시험

#### 경로별 락 획득 순서

- 기호: `A_idem` = `order-refund:<order>:<key>`, `A_att` = `<attemptId>`, `A_sell` = `settlement-payout:<seller>`, `A_stock(o)` = `<orderId>`(재고 모듈)
- 기호: `O` = `purchase_order` 행 `FOR UPDATE`, `Pool(k)` = `inventory_pool` 행 UPDATE(`(seller, sku, location)`), `Rsv` = `inventory_reservation` 행 `FOR UPDATE`
- 한 줄이 한 트랜잭션

| 경로 | 코드 | 트랜잭션별 획득 순서 |
|---|---|---|
| R 환불 | `OrderRefundServiceImpl.reserveRefund` → `PaymentRefundWorkflow.reserveRefundOperation` / `SettlementServiceImpl.reserveRefund` | tx1: `A_idem` / `O` / `A_att` / 환불 작업 행 / `A_sell` |
|  | `PaymentRefundWorkflow.executeRefundOperation` | tx2a/2b/2c 각 별도 트랜잭션, 락 1개씩(작업 행·시도 행 `FOR UPDATE`) |
| | `OrderRefundServiceImpl.applyConfirmedRefund` → `InventoryServiceImpl.restoreClaimed` / `SettlementServiceImpl.recordRefund` | tx3: `O` / `A_stock(o)` / `Rsv` / `Pool(k)` / `A_sell` |
| P 지급 | `SettlementPayoutServiceImpl.request/approve/cancelBeforeDispatch/beginDispatch/…`, `JdbcPayoutDispatchRepository.claim` | claim tx: 큐 행 `FOR UPDATE SKIP LOCKED`(대기 0), 나머지 `A_sell` → 지급 행 |
| S 정산 분개 | `SettlementServiceImpl.reserveRefund/releaseRefundReservation/recordRefund` | tx마다 `A_sell` 하나뿐, `recordCapture`는 락 미사용 |
| I 재고 배치 | `InventoryServiceImpl.reserveAll/claimAll/releaseAll/restoreClaimed` | tx마다 `A_stock(o)` → `Rsv` / `Pool(k)`(reserveAll은 `(seller, sku)` 정렬순) |
| (범위 밖) 주문 승인, 취소 | `OrderServiceImpl` 2곳 | `O` → `A_buyer`(구매자 키), 위 네 경로와 같은 자원 미충돌 |

- 관찰: `A_sell`은 R의 두 트랜잭션에서 **마지막** 락, P·S에서는 **첫** 락
- P/S는 `A_sell` 뒤 지급/분개 행만 잡고 `O`, `A_stock`, `Pool` 미획득, `A_sell` 보유 중 R의 락 대기 경로 부재
- R의 `A_stock(o)` → `Pool(k)` 방향은 I와 동일(`A_stock` / `Rsv` / `Pool`)
- 획득 순서만 보면 락 대기 그래프 순환 0, 가설 3b-1(교착 0건)은 이 추론의 예측
- 추출 한계: 같은 행에서 락 **모드**를 올리는 문장(UPDATE 뒤 `FOR UPDATE`, FK 갱신의 `FOR KEY SHARE` 뒤 `FOR UPDATE`) 미포함, 아래 무작위 겹침으로 반증 시도

#### 결과: 실코드 구동

| 조합 | 시도 | 경로 실행 | 40P01(SQLSTATE) | 55P03 | 기타 SQL, HUNG, HARNESS, BARRIER | 업무 예외(BIZ) | 서버 로그 deadlock | 서버 로그 lock timeout | 불변식 위반(조합 끝 검사 횟수) | 소요(s) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| RR | 100 | 200 | 1 | 0 | 0 | 0 | 1 | 0 | 0 (2) | 84 |
| PP | 800 | 1600 | 0 | 0 | 0 | 466 | 0 | 0 | 0 (2) | 98 |
| SS | 850 | 1700 | 0 | 0 | 0 | 0 | 0 | 0 | 0 (2) | 52 |
| II | 850 | 1700 | 0 | 0 | 0 | 0 | 0 | 0 | 0 (2) | 63 |
| RP | 200 | 400 | 0 | 0 | 0 | 139 | 0 | 0 | 0 (2) | 111 |
| RS | 200 | 400 | 0 | 0 | 0 | 0 | 0 | 0 | 0 (2) | 115 |
| RI | 200 | 400 | 0 | 0 | 0 | 0 | 0 | 0 | 0 (2) | 77 |
| PS | 850 | 1700 | 0 | 0 | 0 | 63 | 0 | 0 | 0 (2) | 46 |
| PI | 800 | 1600 | 0 | 0 | 0 | 0 | 0 | 0 | 0 (2) | 22 |
| SI | 850 | 1700 | 0 | 0 | 0 | 0 | 0 | 0 | 0 (2) | 12 |
| RPS | 120 | 360 | 0 | 0 | 0 | 81 | 0 | 0 | 0 (2) | 33 |
| RPI | 120 | 360 | 0 | 0 | 0 | 79 | 0 | 0 | 0 (2) | 32 |
| RSI | 120 | 360 | 0 | 0 | 0 | 0 | 0 | 0 | 0 (2) | 27 |
| PSI | 600 | 1800 | 0 | 0 | 0 | 62 | 0 | 0 | 0 (2) | 15 |
| RPSI | 120 | 480 | 0 | 0 | 0 | 97 | 0 | 0 | 0 (2) | 17 |
| **합계** | 6780 | 14760 | 1 | 0 | 0 | 987 | 1 | 0 | 0 (30) | 804 |

- 경로 실행 14760건/ 시도(겹침) 6780회/ `40P01` 1건/ `55P03` 0건/ 기타 SQL/HUNG/HARNESS/BARRIER 0건
- 서버 로그: `deadlock detected` 1줄, `due to lock timeout` 0줄, `still waiting for`(`deadlock_timeout` 1 s 초과 락 대기) 85줄
- 불변식 위반 0건(조합 끝마다 11개 검사, 검사 30회)
- 업무 예외 987건은 모두 `SettlementException`(클래스만 기록, 메시지 미기록)
- 발생 조건: 지급 가능액 0 이하(`Seller has no payable balance…`), 상태 전이 충돌
- P 실행은 항상 `A_sell` 보유 뒤 중단, 락 획득 순서 시험에는 포함
- 경로별 성공 실행: R 1279, P 3423, S 4560, I 4510
- 호스트 부하(load1 약 30)로 환불 1건 1 s 안팎, R 포함 조합의 시도 수가 R 미포함보다 소, 5,000회 이상은 실코드만으로 충족

#### 결과: 락 순서 복제 구동 (같은 지터·장벽, 병렬 8프로세스)

| 조합 | 완료한 워커 | 시도 | 경로 실행 | OK | 40P01 | 55P03 | 기타 |
|---|---:|---:|---:|---:|---:|---:|---:|
| RR | 8 | 440 | 880 | 880 | 0 | 0 | 0 |
| PP | 8 | 440 | 880 | 880 | 0 | 0 | 0 |
| SS | 8 | 440 | 880 | 880 | 0 | 0 | 0 |
| II | 8 | 440 | 880 | 880 | 0 | 0 | 0 |
| RP | 8 | 440 | 880 | 880 | 0 | 0 | 0 |
| RS | 8 | 440 | 880 | 880 | 0 | 0 | 0 |
| RI | 8 | 440 | 880 | 880 | 0 | 0 | 0 |
| PS | 8 | 440 | 880 | 880 | 0 | 0 | 0 |
| PI | 8 | 440 | 880 | 880 | 0 | 0 | 0 |
| SI | 8 | 440 | 880 | 880 | 0 | 0 | 0 |
| RPS | 8 | 320 | 960 | 960 | 0 | 0 | 0 |
| RPI | 8 | 320 | 960 | 960 | 0 | 0 | 0 |
| RSI | 8 | 320 | 960 | 960 | 0 | 0 | 0 |
| PSI | 8 | 320 | 960 | 960 | 0 | 0 | 0 |
| RPSI | 8 | 240 | 960 | 960 | 0 | 0 | 0 |
| **합계** |  | 5920 | 13600 | 13600 | 0 | 0 | 0 |

- 복제: 시도 5920회, 경로 실행 13600건에서 `40P01` 0건, `55P03` 0건, 기타 0건
- 복제 서버 로그 `deadlock detected`는 사전 점검 양성 대조 3건뿐, 본 구동 0줄
- 시도 합계: 실코드 6780 + 복제 5920 = 12700회(사전 등록 5,000회 이상은 실코드만으로 충족)

#### 교착 발견: 같은 멱등 키 동시 환불 (3b-1 반증 발동)

- 최초 발생: 실코드 구동 2차 묶음 RR 40회(80회 호출)에서 `40P01` 1건, 서버 로그 `deadlock detected` 1줄
- 서버 로그 미보존으로 원인 미판독, RR만 재실행
- 재현 구동(RR만, 시도의 절반은 같은 멱등 키 공유, 서버 로그 보존): 1차 1500회 서버 로그 `deadlock detected` 15줄(집계 {R:OK=2985
  - R:SQL:40P01=15})
- 2차(`log_statement=all`/ 프로세스/ xid 접두) 700회 4줄(집계 {R:OK=1396/ R:SQL:40P01=4})/ 둘 다 `deadlock_timeout` 1 s 뒤 한쪽 `40P01` 종료
- 서버 로그 판독: 교착 4건 모두 두 세션이 같은 문장 `SELECT * FROM payment_refund_operation WHERE refund_operation_id = $1 FOR UPDATE` 대기, 두 문장의 `refund_operation_id` 동일(같은 키 공유 쌍)
- 한 세션(finalize 트랜잭션, `OrderRefundServiceImpl.finalizeRefund`) 문장 순서: `UPDATE order_refund_request SET payment_refund_operation_id = $1 …` → 재고 복원 / `A_sell` / 정산 분개 / `order_refund_summary` / `SELECT … payment_refund_operation … FOR UPDATE`(`markRefundApplied`)
- 다른 세션(`PaymentRefundWorkflow.executeRefundOperation`) 순서: `UPDATE payment_refund_operation SET refund_state …`(`PaymentRefundRepository.updateResult`) → `SELECT … FOR UPDATE`(`findByOperationIdForUpdate`)
- 근본 원인: 같은 환불 작업 행의 **락 모드 올림**이 두 트랜잭션에서 겹침
- UPDATE는 `FOR NO KEY UPDATE`만 잡고 뒤 `FOR UPDATE`로 올림
- finalize는 `order_refund_request.payment_refund_operation_id`(FK) 갱신으로 그 행에 `FOR KEY SHARE` 보유 중 `FOR UPDATE`로 올림
- `FOR UPDATE`는 상대의 `FOR NO KEY UPDATE`, `FOR KEY SHARE` 둘 다와 충돌, 서로의 약한 락 대기
- `pg_locks` 스냅샷은 이 구동에서 미확보(아래 `교착의 락 모드 캡처`에서 관측), 문장 순서와 FK 정의(`order_refund_request_payment_refund_operation_id_fkey`, `payment_recovery_job_payment_refund_operation_id_fkey`)에서 도출
- FK `KEY SHARE`는 아래 캡처에서 관측
- 최소 수정: `PaymentRefundRepository.updateResult`가 UPDATE 앞에서 같은 행을 `SELECT 1 … FOR UPDATE`로 선획득
- 이후 문장(UPDATE/ `FOR UPDATE` 재조회)은 그대로/ 같은 트랜잭션 안이라 추가 대기 없음/ 동작 보존(행 갱신 순서만 변경)/ 커밋 `eaa293c743`
- 회귀 시험: `RefundOperationRowLockIntegrationTest`(PostgreSQL 18.6 Testcontainers, 실제 서비스 호출, `OwnerLockRegistry` 우회)
- 시험: 같은 멱등 키 환불 두 건을 장벽으로 동시에 250회 호출, 어떤 호출도 예외 없이 종료
- 수정 적용 시 통과, 수정 되돌린 변이 시 실패(250회 중 7회 `SQLSTATE 40P01`)
- 수정 뒤 같은 RR 구동: 시도 1500회, `40P01` 서버 로그 0줄, 집계 {R:OK=3000}
- 다른 곳 불변: finalize 쪽(`markRefundApplied`) 올림 유지, 두 트랜잭션 중 한쪽만 처음부터 `FOR UPDATE` 획득 시 올림 쌍 미성립

#### 양성 대조 (3b-2)

| 구동 | 조건 | n | 40P01 | 깨끗 | 기타 | 검출률 |
|---|---|---:|---:|---:|---:|---:|
| 실코드(저장소 메서드 호출) | 양성(반대 순서), 작업 window 20 ms | 200 | 197 | 3 | 0 | 0.985 |
| 실코드(저장소 메서드 호출) | 양성(반대 순서), 작업 window 0 ms | 200 | 166 | 34 | 0 | 0.830 |
| 실코드(저장소 메서드 호출) | 음성(같은 순서), 작업 window 20 ms | 200 | 0 | 200 | 0 | - |
| 실코드(저장소 메서드 호출) | 양성(반대 순서), 작업 window 100 ms | 150 | 150 | 0 | 0 | 1.000 |
| 실코드(저장소 메서드 호출) | 양성(반대 순서), 작업 window 0 ms | 150 | 147 | 3 | 0 | 0.980 |
| 실코드(저장소 메서드 호출) | 음성(같은 순서), 작업 window 100 ms | 150 | 0 | 150 | 0 | - |
| 복제(SQL만) | 양성(반대 순서), 작업 window 0 ms | 300 | 256 | 44 | 0 | 0.853 |
| 복제(SQL만) | 양성(반대 순서), 작업 window 5 ms | 300 | 274 | 26 | 0 | 0.913 |
| 복제(SQL만) | 양성(반대 순서), 작업 window 20 ms | 300 | 295 | 5 | 0 | 0.983 |
| 복제(SQL만) | 양성(반대 순서), 작업 window 100 ms | 300 | 299 | 1 | 0 | 0.997 |
| 복제(SQL만) | 음성(같은 순서), 작업 window 20 ms | 300 | 0 | 300 | 0 | - |
| 복제(SQL만) | 음성(같은 순서), 작업 window 0 ms | 300 | 0 | 300 | 0 | - |
| 복제 구동 안(지터, 장벽, 사고 시간만, 작업 window 따로 없음) | 양성 R 대 변이 | 240 | 203 | 37 | 0 | 0.846 |

- 실코드 20 ms window 197/200, window 없음 166/200, 147/150, window 100 ms 150/150
- 복제 `ctl` window별 검출: 0 ms 256/300, 5 ms 274/300, 20 ms 295/300, 100 ms 299/300
- 검출률은 두 트랜잭션의 실제 겹침에 비례, window 없음은 한쪽 종료 뒤 시작 시도로 반대 순서여도 교착 미발생

### 삭제한 파일의 내용 (영역 3a·3b)

- 원자료·구동 스크립트 미커밋, 아래가 재현에 필요한 전부
- 이 영역에서 바꾼 운영 코드는 `PaymentRefundRepository.updateResult` 한 곳

#### 3a 균일성 시험

- 컨테이너: `postgres:18.6`/ `fsync=off`/ `shared_buffers=512MB`/ 2 CPU/ 2 GB/ 타이밍이 아닌 개수 시험
- 키: **템플릿 12개 × 1000000개 = 12000000개**, 판매자 1000개, 주문 10000개
  - 캠페인 100개의 UUID 풀(`uuidv7()::text`)에서 실제 형식으로 생성

| 이름 | 생성 SQL(축약) |
|---|---|
| T1a 주문 id, 집중 | `uuidv7()::text` |
| T1b 주문 id, 1년에 분산 | `uuidv7(random()*31536000 * interval '1 second')::text` |
| T2 결제 시도 id | `gen_random_uuid()::text` |
| T3a 환불 키(반품) | `'order-refund:'\|\|주문\|\|':return-'\|\|gen_random_uuid()` |
| T3b 환불 키(순번) | `'order-refund:'\|\|주문\|\|':refund-'\|\|(g/10000)` |
| T4 지급 | `'settlement-payout:'\|\|uuidv7()` |
| T6a 구매자(UUID ref) | `캠페인\|\|':'\|\|gen_random_uuid()` |
| T6b 구매자(순번 ref) | `캠페인\|\|':buyer-'\|\|(g/100)` |
| T7a 구 용량조정 | `판매자\|\|':DEFAULT:SKU-'\|\|lpad(g,8,'0')\|\|':adj-'\|\|g` |
| T7b 구 이전 | `판매자\|\|':SKU-'\|\|lpad(g%5000,8,'0')\|\|':'\|\|gen_random_uuid()` |
| T8a, T8b 신 `encode` | `길이\|\|':'\|\|부분`을 부분마다 연결 |

- 해시: `hashtextextended(key, 0)`(운영 SQL과 같은 호출)를 `bigint`로 저장
- 하위 32비트(`h & 4294967295`), 상위 32비트(`(h >> 32) & 4294967295`) 절단 값의 같은 쌍 개수를 템플릿별 집계: `SELECT sum(c*(c-1)/2) FROM (SELECT <잘린 값> k, count(*) c FROM keys WHERE tpl=? GROUP BY 1) t`
- 기대값 `E = n(n-1)/2 / 2^32 = 116.42`(n = 10^6), `z = (관측 - E)/sqrt(E)`, 판정 `|z| ≤ 4`
- 64비트 충돌: 같은 `h`의 서로 다른 키 쌍을 템플릿별·12000000개 전체로 집계(`JOIN`으로 `count(DISTINCT key) > 1` 그룹), 합친 기대값 `N(N-1)/2/2^64`
- 보조 점검: 하위 16비트 65536칸 카이제곱(자유도 65535), 비트 64개별 편향 z
  - 양성 대조(키 앞 12글자만 해시 시 32비트 충돌 통계의 4σ 이탈), 32비트 네이티브 `hashtext(key)` 충돌
- 선행 시도: 컨테이너 중도 종료(호스트 도커 재시작)로 합친 64비트 질의를 끝내지 못함, 이 문서 표는 컨테이너 재생성 후 처음부터 재실행(키 재생성으로 숫자 상이)

#### 3a 형식 언어 판정

- 언어 정의: UUID `[0-9a-f]{8}-[0-9a-f]{4}-V[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}`(V는 v7이면 `7`, v4이면 `4`, 형식 수준 `[0-9a-f]`)
- 자유 문자열 `[ -~]+`(콜론 포함)/템플릿 10개(주문 id/시도 id/환불/지급/sweep/구매자 UUID ref/구매자 자유 ref/구 용량조정
  - 구 이전/`encode` 상위집합 `[0-9]+:[ -~]*`)
- 도구: `interegular` 0.3.3 유한 오토마타 곱, 모든 쌍 45개 교집합 공집합 계산

#### 3b 실코드 구동

- Spring Boot 통합 시험 한 클래스/ `PayPalIntegrationTestSupport` 상속/ 실제 서비스 빈(`OrderRefundService`/ `SettlementService`/ `SettlementPayoutService`/ `PayoutDispatchApprovalService`/ `PayoutDispatchWorker`/ `InventoryService`) 호출
- DB: Testcontainers `postgres:18.6`/ 연결 옵션은 앱 실제 값 `lock_timeout=5000`/ `statement_timeout=30000`/ `idle_in_transaction_session_timeout=60000`/ `deadlock_timeout` 기본 1 s/ `log_lock_waits=on`/ 컨테이너 2 CPU/ 2 GB
- 프로세스 안 `OwnerLockRegistry`(결제 소유자 단위 JVM 락)는 `@MockitoSpyBean`으로 우회, 복제본 동시 실행 흉내, 직렬화는 DB 락만 담당
- 준비: 판매자 1/SKU 2(`k1`/`k2`)/결제 완료 주문 2건(각 1500개)을 서비스 호출로 생성/지급 프로필 삽입
  - PayPal 지급 API는 실제 Sandbox 응답 모양 가짜 서버로 대체
- 시도 한 번: 조합 경로마다 스레드 하나, `CyclicBarrier` 정렬, 스레드마다 `{0, 0, 20µs, 100µs, 500µs, 2ms, 6ms, 15ms}` 중 하나 선택 후 `0~그 값` 균등 지연, 같은 판매자/결제 완료 주문/SKU 공유
- 경로: R = `OrderRefundService.refund`(1개 수량, RR 절반은 같은 멱등 키 공유)
- 경로: P = 무작위 변형 {지급 대기분 발송만(20%)/ 입금 기록 후 지급 요청/ 승인/ 발송(60%)/ 요청/ 승인/ 취소(20%)}
- 경로: S = `reserveRefund` 후 `releaseRefundReservation` 또는 `recordRefund`(+`recordCapture`), I = 두 SKU `reserveAll`(순서 섞음) 후 `releaseAll` 또는 `claimAll`(+`restoreClaimed`)
- 오류 분류: SQLSTATE(`SQLException` 원인 사슬 탐색: `40P01`, `55P03`, 기타), 서버 로그 `deadlock detected`·`due to lock timeout` 줄 수를 조합 전후 집계
- 조합 끝 불변식 SQL 11개
  - 전표 차대변 합 0, 재고 풀 음수 0, `initial_capacity = available + reserved + claimed`
  - `reserved`·`claimed` 예약 행 합 일치, 환불 수량 ≤ 주문 수량
  - 공급자 환불 합 ≤ 승인액, 환불 전표 중복 0, 완료 환불마다 전표 정확히 1개
  - 복원 수량 = 완료 환불 수량, 확정 지급마다 지급 전표 정확히 1개, 미확정 지급 전표 0건
- 양성 대조: 같은 DB 연결 설정에서 `OrderRefundRepository.lockIdempotencyKey`, `SettlementJournalRepository.lockSellerPayouts` 실제 호출 두 트랜잭션, 한쪽 실제 환불 순서(`A_idem` → `A_sell`), 다른 쪽 반대(`A_sell` / `A_idem`)
- 양성 대조: 락 사이 `pg_sleep` 작업 window 유무 변형, 같은 순서 음성 대조 각 200회, 5개씩 병렬
- 재현·진단 구동: RR만 1차 1500회, 2차 700회(`QT_ONLY=RR`, 결제 완료 주문 2~3건 × 3000개, 통제 구동 없음)
- 2차: `log_statement=all`, `log_line_prefix='%m [%p] x=%x '`, 교착 때 두 프로세스 직전 문장 순서를 서버 로그로 판독, 같은 환불 작업 지시는 `Parameters: $1 = '…'` 줄의 `refund_operation_id` 대조(4건 모두 같음)
- RR 시도 절반은 두 호출 같은 멱등 키 공유, 나머지는 다른 키
- 수정 검증 구동: 수정 적용 뒤 같은 RR 구동(1500회, 같은 매개변수) 1회 추가

#### 3b 복제 구동

- 실코드 구동은 load1 약 30에서 환불 1건 평균 1 s 안팎, R 포함 조합 시도 수 증가 어려움
- 같은 락 순서를 **복제**한 Python 구동, 같은 지터/장벽/병렬 8프로세스, R 조합 겹침 수 보충
- 복제는 표의 트랜잭션별 획득 순서 그대로 이식
- advisory 락: 운영과 같은 `SELECT pg_advisory_xact_lock(hashtextextended(?,0))`, 같은 키 문자열 형식
- 행 락: 시도별 단순 테이블 행에 `SELECT ... FOR UPDATE`, `UPDATE`, `FOR UPDATE SKIP LOCKED`
- 락 사이 무작위 사고 시간 `{0,0,0,0.5,2,5} ms`
- 복제는 실제 SQL/제약/불변식 미포함, 락 식별/순서만 동일, 불변식은 실코드 구동에서만 확인
- 복제 양성 대조 `ctl`: `R` 반대 순서 변이, 작업 window 0/5/20/100 ms 각 300회, 병렬 8
- 키는 운영 형식(`order-refund:<UUID>:ctl`, `settlement-payout:<UUID>`), 연결 옵션은 앱과 동일

### 가설 결과 (영역 3a·3b)

| # | 결과(수치, n) | 반증 발동 여부 | 해석 |
|---|---|---|---|
| 3a-1 | 45쌍: 형식 5/40, 생성기 4/41, 후보는 형식 교집합·생성기 공집합, `JdkIdGenerator` v4 100000 | 문자 그대로 발동(형식 수준 같은 언어)/ 생성기 수준 미발동 | 가설의 형식에 버전 니블 누락, 실제 값 집합 서로소, 의미 충돌은 구 재고 키 둘뿐 |
| 3a-2 | n=10^4에서 `P = 2.711e-12`, 실제 n ≤ 1600(연결 400 × 4)에서 6.935e-14 | 미발동(기준 1e-11 미만) | 충돌은 직렬화만 증가, 정확성 불변, 연간 기대 T3 1.97e-06회(가정) |
| 3a-3 | 32비트 검정 24개 4σ 밖 0개, 최대 3.11, 64비트 충돌 0쌍(`n=1000000`) | 미발동 | `hashtextextended(key,0)` 12개 형식 균일 가정 기각 불가/ 약한 입력 양성 대조 2/3에서 4σ 밖 |
| 3b-1 | 실코드 6780회(14760건): `40P01` 1건, `55P03` 0건, 위반 0건, 재현 15·4줄, 복제 0건 | 발동(`40P01` 1건 이상) | 교착 존재, 같은 멱등 키 동시 환불의 모드 올림, 정적 추출/복제는 미탐 |
| 3b-2 | window 20 ms 197/200, window 없음 166/200·147/150, window 100 ms 150/150, 복제 `0~100 ms 256/300~299/300` | 사전 등록(20 ms) 197/200 = 98.5% < 99% → 발동, 100 ms는 99% 이상 | 20 ms window 99% 미달, 3/200 미겹침, 3b-1 폐기 대상, 20 ms 이하 83~98% |

### 한계 (영역 3a·3b)

- 실코드 구동: load1 약 30, `nice 19`, 개수 시험이라 타이밍 미해석, 측정 잠금 미사용
- 실코드 시도 수는 R 포함 조합이 R 미포함보다 소(조합별 표), 5,000회 이상은 실코드만으로 충족, 복제에는 불변식 검사 미실시
- 프로세스 안 `OwnerLockRegistry` 우회, 네 경로 한 JVM 겹침은 복제본 다중 겹침의 대리일 뿐
- P 경로 987건은 업무 예외 중단(락 획득 뒤)/ 경로별 성공 실행 R 1279/ P 3423/ S 4560/ I 4510
- 복제는 락 식별/순서만 동일, 실제 SQL/제약/인덱스 락(유니크 인덱스 대기) 미재현, 유니크 키 충돌 대기는 실코드 구동에서만 겹침
- 양성 대조는 window 길이에 민감(window 없음 83.0%/5 ms 91.3%/20 ms 98.3~98.5%/100 ms 99.7~100%)
  - 짧은 겹침 교착은 미탐 여지
- 위치 서비스 분리 배포 구성(재고 DB 별도)의 락 공간 미시험, 단일 DB 구성이 더 나쁜 쪽이라 그 기준 판정
- 형식 언어 판정은 자유 문자열 필드를 인쇄 가능 ASCII 전체로 근사, 실제 허용 집합이 좁으면 교집합은 감소 방향
- 해시 균일성은 PostgreSQL 18.6 한 버전, 12개 형식 템플릿만, 키 실제 분포(판매자·주문 수)는 pool 크기 근사
- advisory 키 불변이므로 롤링 배포 혼재 시험 미사용, 락 순서 수정 검증은 위 회귀 시험
- 복제 구동은 락 모드 올림(UPDATE 뒤 `FOR UPDATE`, FK 갱신의 `FOR KEY SHARE` 뒤 `FOR UPDATE`) 미재현으로 이 교착 미탐, 실코드 구동만 포착
- 복제·실코드 컨테이너 `deadlock_timeout` 기본 1 s, 교착 검출 지연은 사전 점검 한 묶음 약 1~1.4 s 정도만 관측

### 주장 표 (영역 3a·3b)

| 주장 | 증거 | 확신도 |
|---|---|---|
| 운영 코드 advisory 호출은 8개 파일 9줄(`pg_advisory_xact_lock` 7, `pg_try_advisory_lock` 1, `pg_advisory_unlock` 1) | `git grep` 결과, 호출자 전수 확인 | 확인 |
| 주문 id는 v7, 결제 시도 id는 v4라 두 키 문자열 동일 불가 | `PurchaseOrder`의 `VERSION_7`, `JdkIdGenerator` 10만 개 v4 100,000 | 확인 |
| 구 구분자 재고 키 둘은 같은 문자열 생성 가능, `encode` + 이중 잠금으로 차단 | 오토마타 곱, `InventoryAdvisoryLockTest` | 확인 |
| `hashtextextended(key,0)`는 12개 실제 형식에서 균일(4σ 안) | 12000000개, 검정 24 + 12 + 768개 | local-only(에이전트 보고) |
| 동시 보유 키 n ≤ 1,600에서 64비트 충돌 확률 7e-14 이하 | 생일 한계 계산, 연결 수는 설계 문서 값 | 확인(연결 수는 문서 가정) |
| 네 경로 advisory·행 락 **획득 순서**에 순환 0 | 코드 추출 표 | 확인(획득 순서만, 같은 행 모드 올림은 추출 누락이고 교착 발생) |
| 실코드 겹침 6780회에서 `40P01` 1건(RR)/ `55P03` 0건/ 불변식 위반 0건 | 시도별 SQLSTATE 분류/ 서버 로그 줄 수/ 불변식 11개 | local-only(에이전트 보고) |
| 복제 겹침 5920회에서 `40P01`·`55P03` 0건 | 8프로세스 구동 집계 | local-only(에이전트 보고) |
| 반대 순서 변이는 window 100 ms에서 99% 이상, window 20 ms에서 98~98.5% 검출 | 실코드 150/150/197/200, 복제 299/300/295/300 | local-only(에이전트 보고) |
| window 20 ms 이하 구간 교착은 미탐 가능 | window 없음 166/200·147/150, 5 ms 274/300, 0 ms 256/300 | local-only(에이전트 보고) |
| 같은 멱등 키 동시 환불의 결제 환불 작업 행 락 모드 올림이 교착(40P01) 생성 | 재현 2회(1500회 중 15줄, 700회 중 4줄), 서버 로그 문장 순서, 같은 `refund_operation_id` | local-only(에이전트 보고) |
| 교착 두 락 모드는 한 세션 `For Key Share`, 다른 세션 `No Key Update`, 각자 같은 행에 `FOR UPDATE` 대기 | 수정 전 1500회 중 교착 29건 전부 `pgrowlocks`·`pg_locks` 표본(교착당 42~58개) | local-only(에이전트 보고) |
| `updateResult`의 FOR UPDATE 선행 변경 시 회귀 시험 통과, 되돌리면 실패 | 수정 통과, 변이 실패 | local-only(에이전트 보고) |

### 결정 (영역 3a·3b)

- **D1(advisory 키 통합): 현행 유지**
- 의미 충돌 쌍은 구 구분자 재고 키 둘뿐, `encode` + 구→신 고정 순서 이중 잠금으로 차단
- 주문 id(v7)·결제 시도 id(v4)는 값 집합 서로소, 실제 n ≤ 1,600 충돌 확률 7e-14 이하, 12000000개 키 64비트 충돌 0쌍
- 통합은 이득 없음(태그 방식은 확률 증가), 구/신 이중 잠금 전환/혼재 시험 비용만 발생, 코드 불변
- **락 순서: 교착 발견, 최소 수정 채택**
- 무작위 겹침 12700회 중 같은 키 동시 환불 `40P01`(실코드 1건 + RR 재현 15, 4줄), 수정은 `PaymentRefundRepository.updateResult` 한 곳(UPDATE 앞 `FOR UPDATE`)
- 기본 동작 보존, PostgreSQL 통합 시험 `RefundOperationRowLockIntegrationTest` 수정 통과·변이 실패
- 다른 영역 통합 시험은 이 문서 작성 시점 실행 제외(상위가 전체 검사)
- 3b-2는 문자 그대로 발동(window 20 ms 197/200), window 100 ms 대조 통과(실코드 150/150)
  - 이 교착은 실제 서비스 겹침에서 RR 시도당 0.6~1.0%(재현 2회)
- 롤백: `PaymentRefundRepository.updateResult`의 `SELECT 1 … FOR UPDATE` 한 문장 제거(마이그레이션/설정/키/스키마 불변), 되돌리면 같은 키 동시 환불 교착 재발, 회귀 시험 포착
- 뒤집을 증거: D1 항목 둘, 새 경로가 같은 행에서 약한 락(UPDATE, FK 갱신) 보유 중 `FOR UPDATE` 올림 시 같은 교착 재발, 그 경로 포함 순열 시험 재실행

### 교착의 락 모드 캡처

- 방법: 수정 전 코드(`PaymentRefundRepository.updateResult` 선행 `FOR UPDATE` 한 문장을 작업 트리에서만 rollback, 미커밋 후 복원, 수정 커밋 `eaa293c743` 유지)
- 같은 RR 구동(1500회/ 같은 멱등 키 공유 시도 포함/ `log_lock_waits=on`/ `deadlock_timeout=1s`/ 연결 옵션 앱 값)
- 별도 연결이 약 20 ms 간격으로 `pg_stat_activity`에서 `payment_refund_operation` `Lock` 대기 세션 탐색/ 있을 때만 `pg_blocking_pids`로 묶인 세션의 `pg_locks`(관련 3개 테이블/ `tuple`/ `transactionid`/ `advisory`)와 `pgrowlocks('payment_refund_operation')`(행 락 모드/ `pg_locks`에 미노출) 기록
- 표본 1,806개(오류 1개), 서로 막는 순환 표본 1,298개
- 결과: 서버 로그 `deadlock detected` 29건(집계 `R:OK=2971, R:SQL:40P01=29`)
- **29건 모두** 검출 직전 약 0.92~0.98 s 구간에 순환 표본 42~58개
  - 모든 표본에서 같은 행 행 락이 다중 트랜잭션(multixact), 보유자 정확히 둘: 한 세션 `For Key Share`만, 다른 세션 `No Key Update`만
- 둘 다 `SELECT * FROM payment_refund_operation WHERE refund_operation_id = $1 FOR UPDATE`로 상대 트랜잭션 id의 `ShareLock`(`transactionid`) 대기

| 항목(교착 29건 공통, 대표 표본) | 세션 A | 세션 B |
|---|---|---|
| 같은 행의 행 락 모드(`pgrowlocks`) | `For Key Share` (xid 862) | `No Key Update` (xid 863) |
| 대기 중인 문장 | `… FOR UPDATE` | `… FOR UPDATE` |
| 기다리는 락(`pg_locks`) | `transactionid ShareLock`/ 대상 863/ 허용 불가 | `transactionid ShareLock`/ 대상 862/ 허용 불가 |
| 보유 중인 락 | `transactionid ExclusiveLock` 862/ `payment_refund_operation` `RowShareLock`/ `order_refund_request` `RowExclusiveLock`/ `AccessShareLock` | `transactionid ExclusiveLock` 863/ `payment_refund_operation` `RowShareLock`/ `RowExclusiveLock`/ 새 행 버전의 `tuple AccessExclusiveLock` |
| 서버 로그 DETAIL | `Process 84 waits for ShareLock on transaction 863; blocked by process 83` | `Process 83 waits for ShareLock on transaction 862; blocked by process 84` |

- 해석: 세션 B는 UPDATE(`No Key Update`)로 새 행 버전 생성 후 `FOR UPDATE` 올림, 세션 A는 `order_refund_request`(FK 보유 테이블) 갱신으로 그 행에 `For Key Share` 보유 중 `FOR UPDATE` 올림
- `FOR UPDATE`는 상대의 `No Key Update`, `For Key Share` 둘과 충돌, 순환 성립(앞서 도출한 원인 동일)
- 세션 A·B의 코드 경로(`finalizeRefund`의 `markRefundApplied` 대 `executeRefundOperation`의 `updateResult`)는 문장 미로깅으로 직접 미부착
- 경로 대응 근거: 앞의 `log_statement=all` 구동(4건, 같은 `refund_operation_id`), `For Key Share`는 FK 갱신 쪽만 보유 가능, `order_refund_request` `RowExclusiveLock` 보유 세션이 `For Key Share` 보유자인 것은 표본에서 관측
- 한계: `pgrowlocks` 행 버전 주소(`(0,22)`)는 UPDATE 전 버전, 대기 문장 로그 `tuple (0,23)`은 새 버전(같은 행 두 버전)
- 표본 간격 20 ms라 락 획득 순간이 아닌 1 s 대기 구간 관측
- 처음 구간 1.4 s 분석은 직전 교착 꼬리 혼입으로 3건 역할 반전, 1.05 s로 줄이면 29건 모두 동일
- 수정 후 코드 같은 캡처 미실시(수정 후 RR 1500회 교착 0건)

## 영역 3c 결과: SERIALIZABLE 대 advisory 락 (D4)

### 가설별 결과

| # | 결과(수치, n) | 반증 발동 여부 | 해석 |
|---|---|---|---|
| 3c-1 | 초과 예약 라운드/라운드: A+B 0/13109, C 2000/2000, B2 1974/2000 | 미발동 | A/B 초과 0건, C는 전 라운드 초과(S1 12,000,000원/1,000,000원), B는 재시도 소진 포기 |
| 3c-2 | hot 16: A 235.7/s, B 82.8/s(0.351), 중단/커밋 8.77, 포기 1534 | 발동(처리량 90% 미만/ `40001` 5% 초과) | 현행 유지, A의 0.351배, 포기 1534건(A 0), 1/4 클라이언트 0.869·0.770 |

### 부가 관찰 (가설 밖, 같은 시나리오 표)

- 부분 도입(B2): 지급 `request`만 SERIALIZABLE+재시도, 락 없음, 환불은 현행 락+READ COMMITTED
  - S3 초과 예약 1974/2000(최대 1,400,000원 대 한도 1,000,000원), 락 없는 C의 1881/2000과 같은 부류
- SERIALIZABLE은 불변식 관련 경로가 모두 SERIALIZABLE일 때만 보장(PostgreSQL 13.2.3)
  - 환불 쪽 READ COMMITTED 시 읽기-쓰기 의존 미추적)
- 코드에서 `lockSellerPayouts` 호출 14곳과 바깥 트랜잭션(응용 계층 3개 클래스 `@Transactional` 18개)을 함께 변경 필요
- 논리 경쟁 없는 own 16에서도 B는 중단: 잠금 안 본표(n=1) 커밋당 2.02회/포기 62건, 구조 칸(잠금 밖, n=1) 2.80회/42건
- 구조 칸 절제: `findByIdempotencyKey`만 제거 3.33회(개선 없음), `findByIdempotencyKey`+`findBySellerAndPeriod` 제거 0.17회(포기 0건)(각 n=1)
- pg_locks 표본 SIRead 대상은 전부 페이지/튜플 단위(인덱스 페이지 포함)
  - 서로 다른 판매자 읽기/삽입의 같은 인덱스 페이지 겹침이 거짓 충돌로 보이나 페이지별 충돌 그래프 확인하지 못함, 절제에서도 0.17은 5% 초과
- `max_pred_locks_per_relation` 기본(-2/`max_pred_locks_per_transaction` 64의 절반=32페이지)에서 1000 상향 relation 승격 차단 구조 칸(own 16
  - n=1)은 커밋당 3.01회로 미감소(SIRead 표 최대 4409개/기본 127개)/relation 승격 설명은 지지 0

### 3c 방법

- 대상: 판매자 지급 요청 `SettlementPayoutServiceImpl.request`
- `lockSellerPayouts` 호출은 서비스 코드 14곳(지급 11, 정산 3), 모두 같은 판매자 불변식(대기 지급 + 환불 보류 ≤ 지급 가능액) 유지
- 코드 SQL 순서: 락 → `findByIdempotencyKey` / `findBySellerAndPeriod` / `sellerBalance`(원장 합) / `pendingAmount`(지급) / `pendingAmount`(환불 보류) / `INSERT … ON CONFLICT DO NOTHING RETURNING` / `find`
- 환불 경로 `reserveRefund`: 락 → `find` / 보류 INSERT / `find` / `cancelUnsentForRefund`, 정확한 문장은 `삭제한 파일의 내용`
- A = advisory 락 + READ COMMITTED(현행)
- B = SERIALIZABLE/ 락 없음/ `40001`/`40P01` 최대 10번 재시도(지연 0~min(2/ 2^n/ 20) ms 무작위)/ 참여 경로 전부 SERIALIZABLE
- C = READ COMMITTED, 락 미사용(변이 대조, 초과 예약 필수)
- B2 = 지급 쪽만 SERIALIZABLE+재시도, 락 없음, 환불 쪽 현행(락+READ COMMITTED)(부분 도입)
- 정확성 시나리오(락 없이/nice 19): S1 = 40 클라이언트가 지급 가능액 1,000,000원의 30%(300,000원) 각각 요청
  - 합 ≤ 1000000이면 3건만 성공
- S2 = 8 클라이언트 실제 모양(전액 쓸어 담기, 기간 상이), 1건만 성공
- S3 = 지급 1건(읽기·삽입 사이 `pg_sleep` 2 ms)과 환불 보류 400,000원 1건(0~4 ms 무작위 지연) 겹침
  - 불변식 대기 지급 + `RESERVED` 보류 ≤ 1000,000
- 처리량 시나리오(측정 잠금 안, 한 번 보유): 같은 판매자(hot) 클라이언트 1/4/16/32, 판매자별 따로(own) 16
- 각 클라이언트는 닫힌 고리로 100원 예약·커밋, 하네스가 곧바로 취소해 잔액 복원
- 구간 15 s(준비 1.5 s 제외), 잠금 보유 5분 제한, 결정 칸(hot 16) A·B 3회씩 선행 후 나머지 1회씩
- 실행하지 않은 칸: 표의 "예산 때문에 시작하지 않은 run"

### 주입 경쟁 정확성 (부하 무관, 잠금 없이 nice, shard 합산)

| 시나리오 | 방식 | shard | 라운드 | 스레드 | 초과 예약 라운드 | 과소 예약 라운드 | 최대 (대기 지급+보류) | 상태 건수 | 40001 | 40P01 | 시도 | 라운드 p50 ms(범위) | 라운드 p99 ms(최대) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| S1 | A | 14 | 2832 | 40 | 0 | 0 | 900000 | reserved 8496·rejected 104784 | 0 | 0 | 113280 | 726.0-6067.79 | 12440.37 |
| S1 | B | 4 | 2277 | 40 | 0 | 0 | 900000 | rejected 84249·reserved 6831 | 223917 | 0 | 314997 | 734.89-837.96 | 2622.8 |
| S1 | C | 1 | 2000 | 40 | 2000 | 0 | 12000000 | reserved 68075·rejected 11925 | 0 | 0 | 80000 | 45.52-45.52 | 327.45 |
| S2 | A | 1 | 2000 | 8 | 0 | 0 | 1000000 | rejected 14000·reserved 2000 | 0 | 0 | 16000 | 79.07-79.07 | 283.4 |
| S2 | B | 1 | 2000 | 8 | 0 | 0 | 1000000 | rejected 13998/reserved 2000/gave_up 2 | 14110 | 0 | 30108 | 18.23-18.23 | 82.43 |
| S2 | C | 1 | 2000 | 8 | 2000 | 0 | 8000000 | reserved 15815·rejected 185 | 0 | 0 | 16000 | 13.21-13.21 | 133.39 |
| S3 | A | 1 | 2000 | 2 | 0 | 0 | 1000000 | reserved 4000 | 0 | 0 | 4000 | 17.44-17.44 | 64.06 |
| S3 | B | 1 | 2000 | 2 | 0 | 0 | 1000000 | reserved 3999·gave_up 1 | 2190 | 0 | 6189 | 39.27-39.27 | 158.88 |
| S3 | B2 | 1 | 2000 | 2 | 1974 | 0 | 1400000 | reserved 4000 | 0 | 0 | 4000 | 18.21-18.21 | 86.52 |
| S3 | C | 1 | 2000 | 2 | 1881 | 0 | 1400000 | reserved 4000 | 0 | 0 | 4000 | 16.42-16.42 | 67.39 |

### 처리량·지연 본표 (오염 아닌 run만, 평균 [min~max])

| 프로필 | 클라이언트 | 방식 | n | 예약/s | p50 ms | p95 ms | p99 ms | 중단/시도 | 중단/커밋 | 성공당 재시도 | 첫 시도 실패율 | 포기(합) | 거절(합) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| hot | 1 | A | 1 | 211.5 [211.5~211.5] | 3.8 [3.8~3.8] | 6.1 [6.1~6.1] | 9.9 [9.9~9.9] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0 | 0 |
| hot | 1 | B | 1 | 183.8 [183.8~183.8] | 4.1 [4.1~4.1] | 9.1 [9.1~9.1] | 13.5 [13.5~13.5] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0 | 0 |
| hot | 4 | A | 1 | 297.7 [297.7~297.7] | 12.6 [12.6~12.6] | 15.4 [15.4~15.4] | 17.7 [17.7~17.7] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0 | 0 |
| hot | 4 | B | 1 | 229.4 [229.4~229.4] | 3.8 [3.8~3.8] | 70.1 [70.1~70.1] | 121.2 [121.2~121.2] | 0.5657 [0.5657~0.5657] | 1.3025 [1.3025~1.3025] | 1.2688 [1.2688~1.2688] | 0.2485 [0.2485~0.2485] | 116 | 0 |
| hot | 16 | A | 3 | 235.7 [227.3~249.5] | 59.6 [58.4~60.7] | 111.6 [82.7~140.9] | 173.8 [112.5~224.8] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0 | 0 |
| hot | 16 | B | 3 | 82.8 [76.5~92.0] | 81.1 [66.5~91.0] | 230.2 [208.8~245.7] | 277.9 [245.1~313.1] | 0.8976 [0.8953~0.8991] | 8.7680 [8.5500~8.9102] | 8.3556 [8.1464~8.4943] | 0.9011 [0.8936~0.9057] | 1534 | 0 |
| hot | 32 | A | 1 | 162.9 [162.9~162.9] | 183.9 [183.9~183.9] | 284.4 [284.4~284.4] | 368.1 [368.1~368.1] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0 | 0 |
| own | 16 | A | 1 | 1157.7 [1157.7~1157.7] | 10.5 [10.5~10.5] | 21.4 [21.4~21.4] | 32.4 [32.4~32.4] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0.0000 [0.0000~0.0000] | 0 | 0 |
| own | 16 | B | 1 | 253.5 [253.5~253.5] | 33.0 [33.0~33.0] | 182.2 [182.2~182.2] | 268.8 [268.8~268.8] | 0.6690 [0.6690~0.6690] | 2.0213 [2.0213~2.0213] | 2.0050 [2.0050~2.0050] | 0.6134 [0.6134~0.6134] | 62 | 0 |

### B/A 처리량 비율 (본표 run, 같은 rep끼리)

| 프로필 | 클라이언트 | n | B/A 비율 (run별) | 평균 | A 범위와 B 범위가 겹치는가 |
|---|---|---|---|---|---|
| hot | 1 | 1 | 0.869 | 0.869 | 비겹침 |
| hot | 4 | 1 | 0.770 | 0.770 | 비겹침 |
| hot | 16 | 3 | 0.332, 0.405, 0.320 | 0.352 | 비겹침 |
| own | 16 | 1 | 0.219 | 0.219 | 비겹침 |

### 오염 run 표

- 기준: load1 > 12 또는 queuetx 외 라벨 컨테이너가 시작·끝 status에 존재, 헤드라인 미사용
- 해당 run 0

### 오염 run의 B/A 비율

| 프로필 | 클라이언트 | n | B/A 비율 (run별) | 평균 | A 범위와 B 범위가 겹치는가 |
|---|---|---|---|---|---|

### 예산 때문에 시작하지 않은 run

- hot32Br1

### run별 요약 (전부)

| label | 예약/s | 커밋 | 시도 | 40001 | 40P01 | 포기 | load1 시작/끝 | 라벨 시작/끝 | 오염 |
|---|---|---|---|---|---|---|---|---|---|
| hot16Ar1 | 230.4 | 3456 | 3456 | 0 | 0 | 0 | 10.0/9.41 | queuetx/queuetx | False |
| hot16Br1 | 76.47 | 1147 | 11367 | 10220 | 0 | 477 | 9.41/8.72 | queuetx/queuetx | False |
| hot16Ar2 | 227.33 | 3410 | 3410 | 0 | 0 | 0 | 8.72/9.37 | queuetx/queuetx | False |
| hot16Br2 | 92.0 | 1380 | 13179 | 11799 | 0 | 557 | 9.37/8.57 | queuetx/queuetx | False |
| hot16Ar3 | 249.47 | 3742 | 3742 | 0 | 0 | 0 | 8.57/7.63 | queuetx/queuetx | False |
| hot16Br3 | 79.8 | 1197 | 11783 | 10586 | 0 | 500 | 7.63/9.73 | queuetx/queuetx | False |
| hot4Ar1 | 297.73 | 4466 | 4466 | 0 | 0 | 0 | 9.73/7.78 | queuetx/queuetx | False |
| hot4Br1 | 229.4 | 3441 | 7923 | 4482 | 0 | 116 | 7.78/6.92 | queuetx/queuetx | False |
| own16Ar1 | 1157.67 | 17365 | 17365 | 0 | 0 | 0 | 6.92/9.5 | queuetx/queuetx | False |
| own16Br1 | 253.47 | 3802 | 11487 | 7685 | 0 | 62 | 9.5/11.27 | queuetx/queuetx | False |
| hot1Ar1 | 211.47 | 3172 | 3172 | 0 | 0 | 0 | 11.27/9.56 | queuetx/queuetx | False |
| hot1Br1 | 183.8 | 2757 | 2757 | 0 | 0 | 0 | 9.56/8.52 | queuetx/queuetx | False |
| hot32Ar1 | 162.93 | 2444 | 2444 | 0 | 0 | 0 | 8.52/9.13 | queuetx/queuetx | False |

### SIRead 락 구조 칸

| label | 프로필 | 클라이언트 | 설정 | 커밋 | 중단/커밋 | SIRead 총합 최대 | 대상별 최대(상위) | 표본 수 | 포기 |
|---|---|---|---|---|---|---|---|---|---|
| structOwn16def | own | 16 | 기본(64 / -2 / 2) | 708 | 2.8008 | 127 | `page:settlement_entry_seller_account_side_idx=32/ page:settlement_entry=23/ page:settlement_payout_key_unique=19/ page:settlement_payout_seller_period_active_unique=18/ page:ix_settlement_payout_seller_state=18` | 66 | 42 |
| structHot16def | hot | 16 | 기본(64 / -2 / 2) | 307 | 11.9674 | 166 | `page:settlement_entry_seller_account_side_idx=75/ page:settlement_entry=27/ page:ix_settlement_payout_seller_state=22/ page:settlement_payout_key_unique=17/ page:settlement_payout_seller_period_active_unique=16` | 66 | 204 |
| structOwn16raised | own | 16 | max_pred_locks_per_relation=1000 | 861 | 3.0128 | 4409 | `page:settlement_entry=3852/ tuple:settlement_entry=504/ page:settlement_entry_seller_account_side_idx=31/ page:settlement_payout_key_unique=19/ page:ix_settlement_payout_seller_state=18` | 64 | 42 |
| structOwn16skipKey | own | 16 | 경로에서 key 조회 생략(절제) | 1242 | 3.3253 | 209 | `page:settlement_entry=144/ page:settlement_entry_seller_account_side_idx=29/ page:settlement_payout_seller_period_active_unique=18/ tuple:settlement_entry=18/ page:ix_settlement_payout_seller_state=18` | 66 | 102 |
| structOwn16skipKeyPeriod | own | 16 | 경로에서 key/ period 조회 생략(절제) | 6619 | 0.1713 | 238 | `page:settlement_entry=112/ page:ix_settlement_payout_seller_state=62/ page:settlement_entry_seller_account_side_idx=60/ relation:settlement_entry=34/ page:settlement_payout_pkey=34` | 66 | 0 |

### 한계 (사실)

- 호스트 공유: 처리량 칸(잠금 안) `load1` 6.9~11.3(오염 기준 12 이하), `atlasexp` 라벨 컨테이너는 `queuetx`뿐
- 라벨 없어 `status`가 못 보는 컨테이너(`atlas-prodlike-*` 묶음 등) 동시 실행: 보유 시작 표본 각각 3~4% 이하, 보유 끝 표본(10:19:52) `buildx_buildkit_pax-deploy0` 310%·`atlas-prodlike-kafka-1` 70%
- 이 시점은 마지막 run(hot 32 A)과 겹침, 그 run은 근거 미사용(본표 잔존, B 짝 없어 비율 없음)
- 호스트 CPU 11코어, 컨테이너 VM 8코어, 측정 대상 컨테이너 `--cpus 2`, 클라이언트(Python)도 같은 호스트
- S1 정확성 칸·구조 칸: 잠금 밖 `load1` 약 20~34, S2/S3/S1 C는 07:18~09:01에 `load1` 미기록
  - 정확성(초과 예약 수): 부하 무관으로 사용, 중단 횟수는 부하 의존
  - hot 16 중단/커밋: 구조 칸 11.97, 잠금 안 본표 8.77
  - 구조 칸 수치: 처리량·비율 주장 미사용
- 잠금 보유 4분 13초(상위 작업자 요청 5분 한도): hot 16 3회(A/B), hot 4/hot 1/own 16 1회
  - hot 32 A 1회, hot 32 B/`atlas_big` 칸은 이 보유에서 실행 제외(아래 "3c 추가 측정" 2차 보유 n=3)
- 처리량 예약은 100원 슬라이스 1건 커밋 후 즉시 취소(실제 코드는 전액 쓸어 담기)
- hot 프로필은 모든 클라이언트의 같은 지급 표 인덱스 구간 쓰기(최악 경쟁), own 프로필은 논리 경쟁 없는 대조
- 운영 실제 판매자별 요청 분포와 체크아웃 정산 기록(같은 `settlement_entry` INSERT) 겹침 혼합은 미재현
- 처리량 경로는 `request` 하나, `lockSellerPayouts` 호출 14곳 중 나머지 13곳(상태 전이/환불 보류/환불 기록 등) 경쟁 처리량 측정 없음(설계상 제외: request 경로만), 정확성 시나리오는 지급 `request`/`reserveRefund`만
- 재시도 정책은 한 가지(최대 10번/ 0~min(2/ 2^n/ 20) ms 무작위 지연)만 시험/ 지연 상한/횟수 변경 시 포기/처리량 변동 여지
- Spring 재시도 래퍼 시제품(43줄)은 컴파일·실행 미실시, Python 하네스가 같은 동작(트랜잭션 전체 재실행) 흉내, 줄 수만 집계
- PostgreSQL 18.6 단일 노드/복제본 없음/컨테이너 기본 설정/구조 칸(SIRead 표본)은 `max_connections=300`(술어 락 표 64×300)
  - 처리량 칸은 기본 100
- S1(40 클라이언트) A·B 라운드는 호스트 부하로 shard 분할, `DEADLINE`까지 실행, A 달성 라운드 수는 S1 행

### 주변 부하

```text
== ambient start 10:15:41 load: load averages: 11.03 11.67 16.00
atlas-prodlike-app1-1 3.65%
atlas-prodlike-app2-1 3.58%
atlas-prodlike-order-postgres-1 3.33%
atlas-prodlike-loc-b-postgres-1 3.22%
== ambient end 10:19:52 load: load averages: 9.13 10.01 14.10
buildx_buildkit_pax-deploy0 310.62%
atlas-prodlike-kafka-1 69.87%
```

### 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 현행(advisory 락 + READ COMMITTED)은 주입 경쟁에서 초과 예약 0건 | 정확성 표 A: 라운드 6832(S1 2832, S2 2000, S3 2000), 초과 0 | 확인 |
| 주입 경쟁은 실제 작동(검출력) | C(락 없는 READ COMMITTED): S1·S2 `2000/2000`, S3 `1881/2000` 초과 | 확인 |
| SERIALIZABLE+재시도(전 참여 경로 SERIALIZABLE)도 초과 예약 0건 | B: 라운드 6277, 초과 0, 재시도 소진 포기 3건 | 확인 |
| 일부 경로만 SERIALIZABLE이면 불변식 파손 | S3 B2: 초과 1974/2000 | 확인(시나리오 1개, 환불 대 지급 한 쌍) |
| hot 16에서 B는 A보다 처리량 미달 | 처리량 표 hot 16: A 235.7/s/ B 82.8/s/ B/A 0.351(A n=3/ B n=3) | 확인(n=3/ load1 6.9~11.3/ 한계 참조) |
| hot 16에서 B `40001` 중단은 커밋당 8.77회, 시도당 89.8%, 포기 1534건(요청 5258건 중) | 처리량 표 hot 16 B | 확인 |
| 논리 경쟁 없어도(own 16) B는 중단/포기 | 처리량 표 own 16 B: 커밋당 2.02회, 포기 62건, 절제 0.17·3.33 | 확인(구조 칸 n=1) |
| 거짓 충돌 인덱스 페이지(원인) | SIRead 대상 전부 페이지·튜플 단위, 절제는 기간 조회 제거 시에만 감소, 페이지별 그래프 확인 불가 | 재현 못 함(원인 미확정) |
| 재시도 래퍼 인프라 부재 | `git grep`: `40001`/`SerializationFailure`/`CannotSerialize` 0건, `RetryTemplate`/`@Retryable` 0건, 격리 1건, 문자열 2줄, 호출 14곳, `@Transactional` 18개 | 확인 |

### 결정 (3c-2, D4)

- **현행 유지**(advisory 락 + READ COMMITTED), SERIALIZABLE 채택 4조건 중 3개 불충족

| 채택 조건 | 측정값 | 충족 |
|---|---|---|
| 경쟁 16 클라이언트 처리량 ≥ A의 90% | A 235.7/s, B 82.8/s, B/A 0.351(n: A 3, B 3) | 불충족 |
| `40001` 비율 ≤ 5% | 중단/커밋 8.77회, 중단/시도 89.8%, 첫 시도 실패율 90.1% | 불충족 |
| 초과 예약 0건 | B 라운드 6277 중 0건(포기 3건 별도) | 충족 |
| 새 경로당 재시도 래퍼 증가 0건 | `40001` 인프라 0건, 14곳+18개 SERIALIZABLE 전환, 시제품 43줄, 일부만 변경 시 불변식 파손 | 불충족 |

- 경쟁별(같은 판매자 1/4/16, 32는 아래 추가 측정 B/A 0.185): B 중단/커밋 0.00 / 1.30 / 8.77회
- 포기(재시도 10번 소진): 0 / 116 / 1534건(각 칸 요청 2757 / 3557 / 5258건 중)
- 처리량 B/A: 0.869, 0.770, 0.351
  - B p50은 hot 4에서 A보다 낮고(3.8 대 12.6 ms) p95·p99는 높은 값(70.1/121.2 대 15.4/17.7 ms
  - 지연은 커밋 요청만)
- own 16에서도 B/A 0.219, 중단/커밋 2.02회
- 실패 경로(채택 시): 재시도 소진 요청은 호출자 실패, 불변식 유지(B 초과 0건)
- `GlobalExceptionHandler`는 `PessimisticLockingFailureException`, `55P03`, `40P01`을 503 + `Retry-After`로 변환, 같은 `Idempotency-Key` 재시도 안전 서술
- `40001`의 Spring 예외 타입은 `설계상 제외`(이 실험 범위 밖), 호출자 미재시도 시 요청 소실
- 결정 뒤집을 성질: B가 A에 가장 가까운 칸은 hot 1(0.869, 중단 0)·hot 4(0.770)(각 n=1), 어느 칸도 0.9 미달
- 뒤집기 조건: (1) 같은 판매자 동시 요청 사실상 1개, (2) 가드 읽기 집합이 인덱스 페이지 범위가 아닌 판매자별 한 행
  - (3) hot 1의 SERIALIZABLE 기록 비용(0.869배) 감소
- (1)은 락 경합 없음으로 이득 없음, (2)/(3)은 읽기 집합 축소 경로 재설계 선행
  - 이 표 절제(기간/키 조회 제거)에서도 own 16 중단 0.17회/커밋으로 5% 초과(구조 칸 n=1)
- 되돌리기: 코드 불변, 되돌릴 것 0건(측정 결과만)

### 삭제한 파일의 내용 (3c)

- 하네스(Python 3 + psycopg 3, 호스트에서 컨테이너 접속): 일회성 구동 스크립트로 저장소 제외, 아래 설명으로 재현
  - 파일은 로컬 작업 폴더 잔존
- SQL은 저장소 클래스에서 그대로 이전, 자리표시자 `%s`는 psycopg 형식

- `SQL_LOCK`

```sql
SELECT pg_advisory_xact_lock(hashtextextended(%s, 0))
```

- `SQL_BY_KEY`

```sql
SELECT payout_id/ seller_id/ period_start/ period_end/ amount_won/ settled_amount_won/ state/
 requested_at, sent_at, confirmed_at, cancelled_at FROM settlement_payout WHERE idempotency_key = %s
```

- `SQL_BY_PERIOD`

```sql
SELECT payout_id/ seller_id/ period_start/ period_end/ amount_won/ settled_amount_won/ state/
 requested_at, sent_at, confirmed_at, cancelled_at FROM settlement_payout
 WHERE seller_id = %s AND period_start = %s AND period_end = %s AND state NOT IN ('FAILED', 'CANCELLED')
```

- `SQL_BALANCE`

```sql
SELECT
 COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
  THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS payable,
 COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
  THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS reserve,
 COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
  THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS fee
 FROM settlement_entry WHERE seller_id = %s
```

- `SQL_PENDING_PAYOUT`

```sql
SELECT COALESCE(SUM(amount_won), 0) FROM settlement_payout
 WHERE seller_id = %s AND state IN (
 'REQUESTED'/ 'APPROVED'/ 'DISPATCHING'/ 'SENT'/ 'UNKNOWN'/ 'UNCLAIMED'/ 'NEEDS_REVIEW')
```

- `SQL_PENDING_REFUND`

```sql
SELECT COALESCE(SUM(amount_won), 0) FROM settlement_refund_reservation
 WHERE seller_id = %s AND status = 'RESERVED'
```

- `SQL_INSERT_PAYOUT`

```sql
INSERT INTO settlement_payout
 (seller_id/ period_start/ period_end/ amount_won/ state/ idempotency_key/ requested_at/ updated_at)
 VALUES (%s/ %s/ %s/ %s/ 'REQUESTED'/ %s/ %s/ %s)
 ON CONFLICT (seller_id, period_start, period_end) WHERE state NOT IN ('FAILED', 'CANCELLED') DO NOTHING
 RETURNING payout_id
```

- `SQL_FIND_PAYOUT`

```sql
SELECT payout_id/ seller_id/ period_start/ period_end/ amount_won/ settled_amount_won/ state/
 requested_at, sent_at, confirmed_at, cancelled_at FROM settlement_payout WHERE payout_id = %s
```

- `SQL_REFUND_FIND`

```sql
SELECT refund_id/ order_id/ seller_id/ amount_won/ status/ created_at/ updated_at
 FROM settlement_refund_reservation WHERE refund_id = %s
```

- `SQL_REFUND_INSERT`

```sql
INSERT INTO settlement_refund_reservation (
 refund_id/ order_id/ seller_id/ amount_won/ status/ created_at/ updated_at)
 VALUES (%s/ %s/ %s/ %s/ 'RESERVED'/ %s/ %s) ON CONFLICT (refund_id) DO NOTHING
```

- `SQL_CANCEL_UNSENT`

```sql
UPDATE settlement_payout SET state = 'CANCELLED', failure_code = 'REFUND_PREEMPTED',
 cancelled_at = %s, updated_at = %s WHERE seller_id = %s AND state IN ('REQUESTED', 'APPROVED')
```

- `SQL_CANCEL_ONE`

```sql
UPDATE settlement_payout SET state = 'CANCELLED', failure_code = %s, cancelled_at = %s, updated_at = %s
 WHERE payout_id = %s AND state IN ('REQUESTED', 'APPROVED')
```

#### 데이터

- 실제 스키마(`atlas-application` 마이그레이션 V1~V6, 새 마이그레이션 없음)를 `postgres:18.6` 컨테이너에 적용
- 컨테이너: `--cpus 2 --memory 2g`/ 라벨 `atlasexp=queuetx`/ 기본 설정(`shared_buffers=128MB`/ `max_pred_locks_per_transaction=64`/ `max_pred_locks_per_relation=-2`/ `max_pred_locks_per_page=2`)
- 연결: 처리량 칸/S1 외 정확성 칸 `max_connections=100`, S1 shard 칸/구조 칸 `max_connections=300`
- 템플릿 DB 생성 후 run마다 `CREATE DATABASE … TEMPLATE` 복제

- 성능 템플릿 `atlas`: `seller` 201행(핫 1 + 나머지 200)/정산 전표 캡처 51240건(핫 1240/나머지 판매자당 250
  - 시간순 혼합)마다 항목 4행(`PSP_CLEARING` 차변 100000/`SELLER_PAYABLE` 대변 85000/`PLATFORM_FEE` 대변 10000/`SELLER_RESERVE` 대변 5000)
- 이력 지급: `CONFIRMED` 2040건(핫 40/ 나머지 10씩)+지급 전표+`SELLER_PAYABLE` 차변 항목/ 환불 보류 25건(핫/ `POSTED` 20/ `RESERVED` 5)
- 결과: 핫 `settlement_entry` 5000행(질의 확인), 전체 207000행, `ANALYZE` 후 사용
- `atlas_big`: `atlas`에 `CONFIRMED` 지급 200000건(판매자 200 × 1000) 추가, `VACUUM (ANALYZE)`(지급 표 202040행), 생성 후 짧은 측정 window에서 실행 제외
- 정확성 템플릿 `race_tmpl`: 판매자 3000명(10000~12999)에 각 `SELLER_PAYABLE` 대변 1000,000원 전표 1건, 라운드마다 새 판매자로 독립
- 정확성 하네스(`race.py`): 스레드 N개, 장벽 두 개 동시 출발, 같은 판매자에 같은 트랜잭션 본문, 라운드 끝 별도 연결로 `SUM(amount_won)`(대기 지급 `REQUESTED/APPROVED/DISPATCHING/SENT/UNKNOWN/UNCLAIMED/NEEDS_REVIEW`)·`RESERVED` 합 판독
- 초과 예약 판정: `대기 지급 + 보류 > 1,000,000`, S1·S2는 `< 900,000`/`< 1,000,000`이면 과소 예약, S1 `pending` 900,000 미만이면 "3건 성공" 기대 어긋남
- 환불 본문(`reserveRefund`: 락 → `find` / INSERT / `find` / 미전송 지급 취소)은 S3만 사용
- 재시도: 40001/40P01 지연 `uniform(0, min(2·2^n, 20) ms)`, 최대 10번 후 포기
- S1 `DEADLINE`(에폭 초): shard별 계획 라운드(A 4×500/B 2×1000/이후 A 6×350) 미충족 시 중단/완료 라운드 보고
  - 한 프로세스(스레드 40개)가 한 DB 사용/shard별 DB 분리
- 처리량 하네스(`perf.py`): 클라이언트별 별도 프로세스(연결 2개: 트랜잭션 1/하네스 취소 autocommit 1)/장벽 뒤 0.3 s 동시 시작
  - 준비 1.5 s 제외/15 s 닫힌 고리
- 예약 1건 `reserve_body`(requested=100원, 슬라이스 모양), 커밋 시 하네스 즉시 `SQL_CANCEL_ONE` 취소(취소 시간 지연 미포함)
- 지연: 첫 시도 시작~커밋(재시도 포함) `perf_counter`, 집계: 예약/s = 커밋 수 / 15
- 집계: 중단/시도 = (40001+40P01)/시도, 중단/커밋 = (40001+40P01)/커밋
  - 성공당 재시도 = (시도 − 커밋 − 거절 − 포기)/커밋, 첫 시도 실패율 = 첫 시도 중단 요청/(커밋+거절+포기)
- 백분위: 정렬 지연 목록의 `round(p/100·(n−1))` 번째, `--locks`는 0.25 s마다 `pg_locks` `mode='SIReadLock'`을 `locktype, relation`별 집계
- 측정 잠금 구동(`timing.py`): 짧은 window 모드(실사용) hot 16 rep 1~3 × (A 다음 B)
  - 이어 hot 4/own 16/hot 1/hot 32 각 1회(A 다음 B), 긴 window 모드(미사용) rep 바깥/칸 안쪽
- 시작 전 `load1 ≤ 10`(짧은 window 최대 15 s 대기), run마다 시작/끝 `measure-lock.sh status`, `load1 > 12` 또는 `queuetx` 외 라벨 시 오염 표시
  - 예산(짧은 window 225 s) 초과 시 새 run 미시작/건너뛴 run 기록
- 구조 칸(`--locks`): 처리량 하네스를 잠금 밖 own 16·hot 16(B/기본)/`max_pred_locks_per_relation=1000`+`pg_reload_conf()` own 16(B)/문장 생략 own 16(B: `findByIdempotencyKey`만/`findByIdempotencyKey`+`findBySellerAndPeriod` 둘 다)
  - 각 1회 15 s
- 구조 칸 측정: 0.25 s마다 `SELECT locktype, relation::regclass, count(*) FROM pg_locks WHERE mode = 'SIReadLock' GROUP BY 1, 2` 최댓값, 대상별/총합 기록, 처리량/비율 주장 미사용
- 복원: 위 설명/SQL로 재현 가능, 구동 스크립트/결과 JSON 줄은 저장소 미포함

---

## 3c 추가 측정 (2차 보유)

- 기존 행 유지, 이 절의 행만 신규
- 잠금 1회 보유(11:10:10~11:15:49, 5분 39초, 18개 run 전부 15 s, 준비 1.5 s 제외)
- 컨테이너 재생성/ 같은 스키마(V1~V6)·같은 시드(`atlas`/ `atlas_big`/ 핫 `settlement_entry` 5000행/ `atlas_big` 지급 표 202040행)
- 보유 시작·끝 `load1` 5.88 / 7.10, run별 `load1`은 아래 표(최대 9.8)
- `atlasexp` 라벨 컨테이너는 `queuetx`뿐, 주변 컨테이너 CPU 3% 초과 표본 없음, 오염 run 0개, 보유 종료 직후 컨테이너 삭제

### 추가 처리량·지연 (새 run 18개, 모두 오염 아님)

| 프로필 | 클라이언트 | 방식 | n | 예약/s | p50 ms | p95 ms | p99 ms | 중단/시도 | 중단/커밋 | 성공당 재시도 | 첫 시도 실패율 | 포기(합) | 거절(합) |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| hot | 16 | A | 3 | 266.8 | 56.6 | 79.0 | 97.9 | 0.0000 | 0.0000 | 0.0000 | 0.0000 | 0 | 0 |
| hot | 16 | B | 3 | 109.0 | 55.5 | 190.3 | 230.8 | 0.8875 | 7.8897 | 7.5340 | 0.8720 | 1742 | 0 |
| hot | 32 | A | 3 | 210.0 | 142.0 | 229.7 | 302.0 | 0.0000 | 0.0000 | 0.0000 | 0.0000 | 0 | 0 |
| hot | 32 | B | 3 | 38.5 | 194.9 | 475.1 | 519.8 | 0.9498 | 18.9289 | 17.6258 | 0.9547 | 2258 | 0 |
| own(큰 payout 표) | 16 | A | 3 | 1218.7 | 10.0 | 19.8 | 30.5 | 0.0000 | 0.0000 | 0.0000 | 0.0000 | 0 | 0 |
| own(큰 payout 표) | 16 | B | 3 | 858.5 | 10.2 | 44.4 | 70.9 | 0.1772 | 0.2157 | 0.2156 | 0.1444 | 5 | 0 |

### 추가 B/A 비율

| 프로필 | 클라이언트 | n | B/A 비율 (run별) | 평균 | A 범위와 B 범위가 겹치는가 |
|---|---|---|---|---|---|
| hot | 16 | 3 | 0.419, 0.437, 0.371 | 0.409 | 비겹침 |
| hot | 32 | 3 | 0.215, 0.175, 0.167 | 0.185 | 비겹침 |
| own(큰 payout 표) | 16 | 3 | 0.663, 0.700, 0.756 | 0.706 | 비겹침 |

### 오염 run (추가 측정)

- 해당 run 0

| label | 예약/s | 커밋 | 시도 | 40001 | 포기 | load1 시작/끝 | 라벨 시작/끝 | 오염 |
|---|---|---|---|---|---|---|---|---|
| hot32Ar1n | 182.33 | 2735 | 2735 | 0 | 0 | 5.89/6.53 | queuetx/queuetx | False |
| hot32Br1n | 39.13 | 587 | 11597 | 11010 | 760 | 6.53/6.72 | queuetx/queuetx | False |
| hot32Ar2n | 220.2 | 3303 | 3303 | 0 | 0 | 6.72/6.34 | queuetx/queuetx | False |
| hot32Br2n | 38.47 | 577 | 11377 | 10800 | 739 | 6.34/7.39 | queuetx/queuetx | False |
| hot32Ar3n | 227.6 | 3414 | 3414 | 0 | 0 | 7.39/8.29 | queuetx/queuetx | False |
| hot32Br3n | 37.93 | 569 | 11558 | 10989 | 759 | 8.29/8.68 | queuetx/queuetx | False |
| own16Ar1bign | 1280.33 | 19205 | 19205 | 0 | 0 | 8.68/8.98 | queuetx/queuetx | False |
| own16Br1bign | 849.33 | 12740 | 15865 | 3125 | 3 | 8.98/9.23 | queuetx/queuetx | False |
| own16Ar2bign | 1240.93 | 18614 | 18614 | 0 | 0 | 9.23/8.39 | queuetx/queuetx | False |
| own16Br2bign | 868.4 | 13026 | 15767 | 2741 | 1 | 8.39/7.77 | queuetx/queuetx | False |
| own16Ar3bign | 1134.87 | 17023 | 17023 | 0 | 0 | 7.77/8.65 | queuetx/queuetx | False |
| own16Br3bign | 857.67 | 12865 | 15328 | 2463 | 1 | 8.65/9.8 | queuetx/queuetx | False |
| hot16Ar1n | 276.67 | 4150 | 4150 | 0 | 0 | 9.8/7.93 | queuetx/queuetx | False |
| hot16Br1n | 115.93 | 1739 | 15245 | 13506 | 605 | 7.93/8.9 | queuetx/queuetx | False |
| hot16Ar2n | 253.07 | 3796 | 3796 | 0 | 0 | 8.9/6.88 | queuetx/queuetx | False |
| hot16Br2n | 110.6 | 1659 | 14619 | 12960 | 576 | 6.88/8.07 | queuetx/queuetx | False |
| hot16Ar3n | 270.73 | 4061 | 4061 | 0 | 0 | 8.07/7.08 | queuetx/queuetx | False |
| hot16Br3n | 100.53 | 1508 | 13709 | 12201 | 561 | 7.08/7.1 | queuetx/queuetx | False |

### 새 행의 결과

| # | 결과(수치, n) | 반증 발동 여부 | 해석 |
|---|---|---|---|
| 3c-2 (hot 32/ 새) | hot 32: A 210.0/s, B 38.5/s(0.185), 중단/커밋 18.93, 포기 2258 | 발동(처리량 90% 미만/ 40001 5% 초과/ 16 기준 가설보다 악화) | 경쟁 증가에 B/A 하락: 1명 0.869, 4명 0.770, 16명 0.409, 32명 0.185 |
| 3c-2 (hot 16 반복/ 새) | n=3: A 266.8/s, B 109.0/s(0.409), 포기 1742, 합산 n=6 0.382 | 발동(기존과 같음) | 1차 결론 반복, B 6 run 최댓값 115.9/s가 A 최솟값 227.3/s의 절반 이하 |
| 큰 payout 표(`atlas_big`)/ own 16/ 새 | A 1218.7/s, B 858.5/s(B/A 0.706), 중단/커밋 0.22회, 포기 5건 | 해당 0(3c-2 기준은 hot 16) | 지급 표 202040행에서 B 중단 감소, 중단/시도 17.7%, B/A 0.706 |

- 3c-2 hot 16 n=6: A 251.3/s B 95.9/s 중단/커밋 7.89회 `포기` 3,276건(요청 11,906건 중 2차 6,648건)
- 3c-2 hot 32: 포기 2,258건(요청 3,991건 중)
- 큰 payout 표 own 16: 포기 5건(요청 38,636건 중)

### 결정 (변경 없음)

- **현행 유지**, 새 수치는 결정을 바꾸지 않고 강화
- hot 16 n=6 B/A 0.382, hot 32 n=3 0.185, 중단/시도 89.25%·94.98%(기준 90%/5%)
- 기본(작은) 표 own 16·큰 표 own 16도 5% 기준 미달(중단/시도 17.7% 이상), 코드 불변

### 새 행의 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| hot 32에서 B/A 0.185 | 새 표 hot 32(A n=3, B n=3, 오염 run 없음) | 확인 |
| hot 16 B/A는 반복에서도 0.4 안팎(0.382, n=6) | 1차 3 run + 새 3 run | 확인 |
| 큰 payout 표에서 own 16 B 중단이 기본 표보다 소 | 새 표 own 16(큰 표) n=3 대 1차 own 16 n=1 | 확인(비교 대상 n=1, 시기 상이) |
| 표 크기의 B 중단 감소 원인이 인덱스 페이지 분산 | 페이지·튜플 단위 SIRead 표본과 결과 방향 일치, 페이지별 그래프 확인 불가 | 재현 못 함(원인 미확정) |

## 영역 4 결과: 두 DB 원자성

- 대상: order DB(`order_inventory_*`)·location DB(`inventory_*`) 실제 마이그레이션(order `V1`~`V6`
  - location `V1`~`V4`) 적용 PostgreSQL 18.6 컨테이너 2개(`max_prepared_transactions=64`, 컨테이너당 2 CPU, 2 GB)
- 현행·2PC 모두 실제 저장소 SQL(`INSERT ... ON CONFLICT`/ `claim`/ `UPDATE ... available_quantity >= ?`/ 펜싱 `UPDATE`) 그대로 복사/ HTTP 호출만 같은 프로세스 DB 왕복 대체(방법 절 "HTTP 제외")

### 가설별 결과 (영역 4)

| # | 결과(수치, n) | 반증 발동 여부 | 해석 |
|---|---|---|---|
| X1 | 1 클라이언트 p50: 현행 7.6, 2PC 8.9 ms(1.12), 8 낮음 0.98, 8 높음 1.20 | 발동(1.5배 미만/ 1 클라이언트 기준) | 지연 비용 반박, 결정 로그 fsync 최대 0.31 ms, `PREPARE`/`COMMIT PREPARED` 왕복이 추가 비용 |
| X2 | `Z4`·`Z5` SIGKILL n=20, 55P03 60건(100%), 최소 5.073 s, p50 5.176 s | 미발동 | 락 유지 서술 일치, 영향은 고아의 SKU 행/같은 멱등 키 한정, 10.4 s는 load1 30 대 |
| X3 | `VACUUM` 미제거 20/20회 101행, 제거 0행, 해소 후 제거 102행, cutoff·xmin 20/20 | 미발동 | vacuum 정지 서술 일치, 고아 하나가 이후 죽은 행 제거 차단 |
| X4 | 주기 5 s, 사망 n=20(7/7/6), 해소 0.600~5.933 s, 5 s 초과 4건 | 미발동 | 주기+1 s 이하, sweep 1회 최대 0.253 s, 같은 구간 SKU 쓰기 40건 중 3건 55P03 |
| X5 | `docker pause`, 2 s 제한 시 락 2.011~2.040 s, 제한 없음 6.357~7.190 s, 현행 0.0 s | 미발동 | 2PC는 대기 시간만큼 order 락 보유, 현행 0 s, `C2b`는 0.006~0.039 s |

- X2 대조: 다른 SKU p50 0.121 s, 무관 order p50 0.148 s, 같은 키 재시도 5.070~5.571 s, 최대 10.419 s
- X4: sweep 1회 최대 0.253 s(n=28 tick), 해소 p50 3.447 s, p95 5.672 s

### 성공 경로 지연·처리량 (칸 a)

- 잠금 10:19:56~10:27:44(8분 보유 중 7분 48초, 만료 25 s 전 새 run 시작 중단), 15 s 측정(워밍업 1 s 제외)
- run당 클라이언트 1/8/32개, 라운드 로빈 3라운드, 지연은 예약 1건 전체(ms), run별 값 `/` 나열
- 오염 run: 시작/끝 load1 > 12 run 수(8 클라이언트 낮음/높음 라운드 1의 12.08~13.25, 외부 라벨 컨테이너 없음)
- 정합: run 뒤 order·location 건수와 재고 불변식 대조 통과 run 수

| 클라이언트 | 경합 | 방식 | runs | n_ok(합) | 처리량 tx/s (run별) | p50 ms (run별) | p95 ms (run별) | p99 ms (run별) | 오류 | 정합 | 오염 run |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | low | current | 3 | 5345 | 110.9/105.4/140.1 | 7.6/7.6/6.3 | 16.9/18.2/14.2 | 22.6/23.8/23.4 | 0 | 3/3 | 0 |
| 1 | low | 2pc | 3 | 4984 | 90.8/99.0/142.5 | 8.9/8.6/6.8 | 23.4/18.1/9.0 | 33.9/24.2/12.9 | 0 | 3/3 | 0 |
| 1 | low | hybrid | 3 | 4068 | 64.3/74.9/132.1 | 13.5/10.2/7.4 | 29.6/27.8/10.9 | 46.9/38.9/16.1 | 0 | 3/3 | 0 |
| 8 | high | current | 3 | 16815 | 351.5/279.7/489.7 | 20.1/24.3/15.1 | 39.7/54.3/26.3 | 63.2/87.5/35.1 | 0 | 3/3 | 1 |
| 8 | high | 2pc | 3 | 13384 | 392.9/287.9/211.5 | 17.7/24.0/31.3 | 39.5/54.5/82.1 | 56.2/73.6/123.5 | 0 | 3/3 | 1 |
| 8 | low | current | 3 | 19546 | 287.2/376.5/639.3 | 23.9/20.2/11.8 | 52.6/31.6/17.5 | 102.1/42.3/21.3 | 0 | 3/3 | 1 |
| 8 | low | 2pc | 3 | 18989 | 351.1/352.4/562.4 | 19.9/21.4/13.5 | 38.2/32.6/19.0 | 76.1/44.9/22.9 | 0 | 3/3 | 1 |
| 32 | high | current | 3 | 11194 | 270.9/266.6/208.8 | 76.8/81.4/100.4 | 358.0/352.3/461.6 | 613.2/542.7/708.2 | 0 | 3/3 | 0 |
| 32 | high | 2pc | 2 | 7617 | 212.6/295.2 | 104.2/73.0 | 431.1/315.1 | 708.2/517.3 | 0 | 2/2 | 0 |

- 중앙값 비(run별 p50의 중앙값끼리, 오염 run 포함)

| 클라이언트 | 경합 | 2PC/현행 p50 중앙값 비 | hybrid/현행 p50 비 | 2PC/현행 처리량 비 |
|---|---|---|---|---|
| 1 | low | 1.12 | 1.34 | 0.89 |
| 8 | high | 1.20 | - | 0.82 |
| 8 | low | 0.98 | - | 0.94 |
| 32 | high | 1.09 | - | 0.95 |

- 오염 run(8 클라이언트 낮음 `current`·`2pc` 라운드 1, 높음 라운드 1) 제외
  - 8 낮음 p50: 현행 16.0 ms, 2PC 17.5 ms(비 1.09, n=2씩)
  - 8 높음 p50: 현행 19.7 ms, 2PC 27.7 ms(비 1.40, n=2씩)
- 같은 방식·칸 run 처리량 편차(예: 1 클라이언트 현행 105~140 tx/s)가 방식 차이보다 큼
- 실행 칸: 1 클라이언트 낮은 값(현행/2PC/하이브리드 각 3 run), 8 클라이언트 낮은 값·높은 값(현행/2PC 각 3 run)
  - 32 클라이언트 높은 값(현행 3 run, 2PC 2 run: 라운드 3의 2PC는 잠금 만료 전 시작 중단)
- 실행하지 않은 칸: 32 클라이언트 낮음, 하이브리드 8·32 클라이언트(잠금 8분 제약), 1 클라이언트 높은 값(클라이언트 1이라 낮음과 동일)

### 코디네이터 사망 (칸 b)

| 항목 | 측정 | n |
|---|---|---|
| `pg_locks`(prepared/ `pid IS NULL`) | location `RowExclusiveLock` 보유, order 테이블·인덱스 보유, 가상 xid 고아마다 1개 | 첫 2회 |
| 대기 중 잠금 | 1 s 시점 `pg_locks` 미부여 3건(경쟁 쓰기 3개), `wait_event` `Lock/tuple` 2, `Lock/transactionid` 1 | 20회 모두 3건 |
| 고아 상태 | 1 s 시점 `pg_prepared_xacts` 양쪽 각 1건, 나이 1.100 s | 첫 회 |
| 최종 상태 | `Z4` abort(양쪽 none, `pg_prepared_xacts` 0건), `Z5` commit(order·location 둘 다 RESERVED) | 10+10 |
| 고아 해소(sweep 즉시 실행) | 0.017~0.079 s | 20회 |

- `pg_locks` 가상 xid 예: `69/5`, `71/4`(고아마다 1개)

### 참여자 느림·죽음 (칸 c)

| 시나리오(n=5씩) | 결과 | order 락 보유(장애 후) | 같은 키 재시도 | 최종 상태 |
|---|---|---|---|---|
| 2PC, `prepare` 직전 정지, 제한 시간 2 s | abort(`ParticipantTimeout`) 5/5 | 2.011~2.040 s | 1.86~1.91 s 후 성공 | order·location 둘 다 none 5/5 |
| 2PC, 같은 정지, 제한 0(정지 6 s) | 정지 해제 후 commit 5/5 | 6.357~7.190 s | 55P03 5/5(5.11~5.27 s) | 둘 다 RESERVED 5/5 |
| 2PC, 결정(C) 후 정지, location 선커밋 | 커밋 보류(location) 5/5, sweep 이어서 커밋 | 2.028~2.070 s | 1.88~1.93 s 후 성공 | 둘 다 RESERVED 5/5 |
| 2PC, 결정(C) 후 정지, order 선커밋 | 커밋 보류(location) 5/5 | 0.006~0.039 s | 0.088~0.305 s 성공 | 둘 다 RESERVED 5/5 |
| 2PC, 결정(C) 후 location `docker kill`, 재시작 | 커밋 보류 5/5, prepared 재시작 뒤 유지 5/5 | 0.018~0.041 s | 0.050~0.317 s 성공 | 둘 다 RESERVED 5/5 |
| 현행 `K2`(location 예약 호출 직전 정지, 제한 2 s) | `RETRY_PENDING` 5/5, 복구 0.168~0.456 s | 0.0 s | 0.082~0.206 s 성공 | 둘 다 RESERVED 5/5 |
| 현행 `K4`(location 커밋 직후 정지) | 정상 `RESERVED` 5/5 | 0.0 s | 0.089~0.321 s 성공 | 둘 다 RESERVED 5/5 |

- `docker kill` 시나리오 컨테이너 재시작 0.288~1.527 s, 재시작 뒤 prepared 해소 3.599~8.248 s(정지 해제 기준)
  - 재시작 직후 같은 SKU 쓰기 대기 0.360~4.711 s
- 정지 해제 후 location prepared 해소(prepared 잔존 세 시나리오 n=15, `kill` 제외) 0.519~2.700 s

### 충돌 지점 정합성 (칸 d)

| 설계 | N | 죽인 횟수 | 지점 분포 | 원자성 위반(order RESERVED ⇔ location RESERVED 불일치) | 재고 불변식 위반(`initial_capacity = available + reserved + claimed`, 예약 합과 `reserved` 일치) | 최종 RESERVED | 복구가 필요했던 회차의 복구 시간 |
|---|---|---|---|---|---|---|---|
| 현행(복구 워커 모사/ 임대 1 s) | 100 | 96 | `K0` 14/ `K1` 13/ `K2` 15/ `K3` 15/ `K4` 14/ `K5` 16/ `K6` 9/ 무사망 4 | 0 | 0 | 73(양쪽 일치)/ 27은 양쪽 none | n=60/ p50 1.30 s/ 최대 2.13 s(임대 대기 포함) |
| 2PC(결정 로그+sweep/ grace 1 s) | 100 | 89 | `Z0` 6/ `Z1` 14/ `Z2` 10/ `Z3` 10/ `Z4` 7/ `Z5` 12/ `Z6` 19/ `Z7` 11/ 무사망 11 | 0 | 0 | 53(양쪽 일치)/ 47은 양쪽 none | n=58/ p50 0.08 s/ 최대 1.38 s |

- 2PC `Z4`(7회)는 sweep abort, `Z5`(12회)·`Z6`(19회)는 commit 해소, 사전 상태 `P:o`(order만 prepared) 39회
  - 양쪽 prepared 19회
- 현행 `K0`·`K1`(27회)은 order 의도 커밋 전 사망으로 흔적 없음(클라이언트 같은 멱등 키 재시도), `K2`~`K5`(60회)는 복구가 `RESERVED`로 마무리

### 운영 복잡도 (칸 e)

| 항목 | 현행 | 2PC 시제품 |
|---|---|---|
| 추가 구성요소 | 미사용(기존 `LocationReservationWorker` 폴링 1 s) | 결정 로그(내구 저장소), 복구 sweep, 두 DB `max_prepared_transactions` |
| 설정 | 임대 30 s/ 최대 시도 8/ 연결 250 ms/ 읽기 2 s/ 배치 100 | 위 + sweep 주기/ grace/ `max_prepared_transactions`/ 결정 로그 fsync 정책 |
| 장애 시 수동 단계 | 자동 복구, `NEEDS_REVIEW` 상태 처리만 코드에 존재 | 고아 발견(`pg_prepared_xacts`) → 결정 로그 조회 / `COMMIT`/`ROLLBACK PREPARED` / vacuum 기준점 확인(4단계, 시제품 기준) |
| 상태/ 보상 코드(실측 행 수) | `LocationReservationServiceImpl` 732행, 보상 70행, 예약 138행, enum 7+10, 토큰 148행, tombstone 6행 | 결정 로그 57행, `sweep_once` 22행, prepare 25행, sweep 49행, 결정 17행, 합 148행 |

- `LocationReservation*`(order, application)와 location 예약 클래스 전체 11개 파일 1,989행(파일별 `wc -l` 합)

### 한계

- HTTP 호출 없이 같은 프로세스 DB 왕복 대체, 현행 복구는 `recoverDue` SQL 순서 모사(실제 Spring 코드 미호출), 지연 절대값은 HTTP 구간만큼 낮은 값
- 정합성 칸(b/c/d): load1 17~34(다른 에이전트 벤치마크), pass/fail·상태 칸이라 결과 영향 0
  - X2 경과 최대(10.4 s)/X4 상한(5.933 s)은 부하 값
- 결정 로그는 단일 파일 fsync(macOS `fsync`, `F_FULLFSYNC` 아님), 복제·장애 조치 없음, 코디네이터 노드의 로그 동반 소실은 설계상 제외(단일 노드)
- 칸 d 현행 복구 시간에 임대 1 s 대기 포함(운영 기본 30 s)
- 칸 c `docker kill`은 location 컨테이너만(order 사망·동시 사망은 측정하지 않음)
- 칸 c `재고 불변식 위반` 5건(`snapshot_counts`)은 경쟁 쓰기 탐침이 예약 행 없이 `reserved_quantity`만 올린 것, 시제품 결함 아님(칸 d·a 불변식 위반 0)

### 주장

| 주장 | 증거 | 확신도 |
|---|---|---|
| 고아 prepared 트랜잭션은 같은 SKU·같은 멱등 키 쓰기를 `lock_timeout`까지 차단 | X2: 55P03 60/60, 20/20 | 확인 |
| 고아 하나가 vacuum 제거 기준점을 자기 xid로 고정 | X3: 미제거 101행 20/20, cutoff=xid 20/20 | 확인 |
| sweep 주기 5 s에서 해소는 주기+1 s 이하 | X4: 최대 5.933 s, n=20(load1 30 대) | 확인 |
| 참여자 정지 시 2PC만 order 락을 대기 시간만큼 보유 | X5: 2.0 s / 6.4~7.2 s 대 0.0 s | 확인 |
| 두 설계 모두 충돌 지점 100회씩에서 원자성·재고 불변식 위반 0 | 칸 d 위반 0/100, 0/100 | 확인 |
| 성공 경로 p50·처리량 수치 | 칸 a 표(잠금 아래, load 표기) | local-only(에이전트 보고) |
| 결정 로그 노드 유실 시 2PC 해소 불가 | 구조상 추론, 측정 부재 | 재현 못 함(원인 미확정) |

### 결정

- **현행 유지, 시제품 경로 미제작(코드 출하 없음, 되돌릴 것 0건)**
- 사전 등록 결정 규칙 3조건 모두 미충족
- (i) 하이브리드 성공 경로 p50 증가 20% 이하: 1 클라이언트 낮은 경합 1.34(13.5/10.2/7.4 ms 대 7.6/7.6/6.3 ms
  - 각 n=3)
  - 2PC 단독 1.12, 하이브리드 order 의도 선커밋 가산으로 20% 초과
  - 편차 커 확정 불가, 1.34는 기준 밖
- (ii) 코디네이터 사망 시 경쟁 쓰기 대기 sweep 주기 이하: 주기 5 s에서 해소 최대 5.933 s
  - 5 s 초과 4/20회(load1 30 대), 같은 구간 같은 SKU 쓰기 40건 중 3건 55P03 실패, 미충족
- (iii) 제거 부분 실패 상태 코드가 sweep/결정 로그 추가 코드보다 큼: 보상 메서드 합 70행 대 시제품 sweep/결정 로그
  - prepare 보조 합 148행(하드닝 없는 최소 구현)
  - 하이브리드는 reserve 단계 밖 outbox/TCC 유지로 상태 enum(7개+10개) 미제거, 미충족
- 현행: 참여자 정지 시 order 락 0.0 s(2PC 2.0 s, 제한 없으면 6.4~7.2 s), 코디네이터 사망 고아 prepared 0
- 2PC 정합성은 충돌 지점 100회에서 현행과 같은 0 위반, 정합성은 결정 요인 아님
- **뒤집을 조건(측정 가능)**: 3조건 동시 성립 시에만 시제품 경로 생성
- (i) 깨끗한 window 하이브리드/현행 p50 비 ≤ 1.20(n≥10 run, 현재 1.34, n=3)
- (ii) 해소 지연 최대값 sweep 주기 이하, 경쟁 쓰기 대기 `lock_timeout` 미만(주기 축소·결정 로그 조회 즉시 해소, 현재 최대 5.933 s 대 주기 5 s)
- (iii) 하이브리드 도입 제거 상태·보상 코드 148행(시제품 최소 구현, 운영 하드닝 별도) 초과(현재 제거 가능 보상 메서드 70행)
- 외부 조건: 로그 저장소 복제 가능 내구 저장소 비용 별도

### 삭제한 파일의 내용 (영역 4 결과)

- 미커밋 하네스: Python(psycopg 3) 스크립트(공통 라이브러리/코디네이터/sweep/칸별 드라이버/측정 행렬 실행기)
  - 호스트에서 컨테이너 두 개의 임의 포트 접속
- 공통 라이브러리 접속 옵션: `statement_timeout=30000 idle_in_transaction_session_timeout=60000 lock_timeout=5000`
- 용량: `10,000,000`, 낮은 경합 SKU 1,000개, 높은 경합 SKU 1개
- 비즈니스 SQL은 실제 저장소 SQL 복사/ order: `INSERT INTO order_inventory_reservation_workflow ... ON CONFLICT (idempotency_key) DO NOTHING`/ 명령/ 항목 삽입/ 헤더/ 위치 조회/ `claim`(임대 토큰)/ 펜싱 `UPDATE ... WHERE lease_token = ?`
- location: `INSERT INTO inventory_reservation ... ON CONFLICT DO NOTHING`/ 재사용 시 `SELECT ... FOR UPDATE`/ `UPDATE inventory_location_stock SET available_quantity = available_quantity - ?, reserved_quantity = reserved_quantity + ? WHERE ... AND available_quantity >= ?`/ 항목 삽입/ 조회 2개/ `inventory_location_stock` 테이블
- 용량 10000,000, 낮은 경합은 SKU 1000개 균등 선택, 높은 경합은 SKU 1개
- 현행: order 의도(워크플로 `order_inventory_location_command`/`order_inventory_event`, 항목, `claim`) 커밋 → location 예약 커밋 / order 펜싱 완료 커밋(커밋 3번, 지점 `K0`~`K6`)
- 2PC: order 의도·완료 → `PREPARE TRANSACTION`
  - 이어 location 예약, `PREPARE TRANSACTION`, 결정 로그 `C` 줄 append+flock+fsync
  - 이어 location `COMMIT PREPARED`. order `COMMIT PREPARED`
  - order `COMMIT PREPARED`(지점 `Z0`~`Z7`)
- 하이브리드: order 의도 선커밋 뒤 같은 2PC
- 결정 로그: 줄 `C <wf>`/`A <wf>`, flock 아래 꼬리 판독 후 첫 결정 우선
- sweep: 양쪽 `pg_prepared_xacts`(`gid LIKE 'qt2pc.%'`) 수집, 로그 C면 commit, 아니고 나이 grace(1 s) 이상이면 A 기록 후 rollback
- 칸 a: 클라이언트별 프로세스(fork) 1/8/32개, 시작 동기화, 워밍업 1 s 제외 15 s 측정
- 칸 a 지연: 예약 전체(order 의도~마지막 커밋)를 `perf_counter`로 잰 ms, 백분위는 정렬 후 `round(p/100 × (n-1))` 번째, 처리량은 측정 구간 성공 수 ÷ 15 s
- 칸 a run 전: `TRUNCATE`/ 재고 재삽입/ `ANALYZE`/ `CHECKPOINT`/ run 뒤 order 워크플로/명령/location 예약 수와 재고 불변식 대조(정합 칸)
- 칸 a 순서: 라운드 로빈(현행/2PC/하이브리드 교대) 3라운드, 잠금 만료 25 s 전 새 run 시작 중단
- 칸 a 오염: 시작·끝 load1 > 12 또는 `queuetx` 외 라벨 컨테이너
- 칸 b: 코디네이터 별도 프로세스/지점 `SIGKILL`(표식 파일 fsync)/이후 쓰기 5개 동시 시작(location 같은 SKU `UPDATE` ×3
  - 다른 SKU 1/order 같은 멱등 키 삽입 1/무관 order 삽입 1)
- 칸 b: 1 s 뒤 `pg_locks`/ `pg_stat_activity`/ `pg_prepared_xacts`/ 죽은 행 100개 생성 후 `VACUUM (VERBOSE)`(autovacuum 끔)/ REPEATABLE READ 세션 `backend_xmin`/ sweep 후 `VACUUM` 재실행
- 칸 b 해소 시간: 별도 sweep(주기 5 s, grace 1 s) 실행 중 `pg_prepared_xacts` 20 ms 간격 폴링
- 칸 c: 코디네이터 프로세스가 지점(`Z2`/ `Z5`/ `K2`/ `K4`)에서 `docker pause qt-2pc-location`(또는 `docker kill`)/ 6 s 뒤 `docker unpause`(또는 `start`)
- 칸 c: 별도 스레드가 0.1 s마다 order `pg_prepared_xacts`와 0.3 s 초과 idle in transaction 세션 표본
  - 같은 키 재시도·무관 order 삽입 반복, 현행도 같은 읽기 제한 2 s
- 칸 d: 지점 무작위(`none` 포함), 코디네이터 사망 후 복구
  - 복구: 2PC는 sweep 0.25 s마다, 현행은 임대 1 s 만료 후 `recoverDue` 모사
  - 분류: order/command/location 예약 상태, 남은 prepared, 마지막 재고 불변식 질의
  - 시드: 21(2PC), 22(현행)
- 코드 규모: 파일별 `wc -l`/ 메서드 시작 줄 간격/ `git grep -c -E 'COMPENSAT|RELEASE_PENDING|RETRY_PENDING|CANCEL_PENDING|NEEDS_REVIEW|tombstone|Tombstone'`(order/ application/ inventory-location main)

### 삭제한 파일의 내용 (영역 1·2)

- 구동 스크립트·원자료(JSON, 로그) 미커밋(실험 산출물 규칙), 이력 복원 대상 아닌 아래 설명으로 재현

#### 영역 1 큐 하네스(Python, psycopg3 스레드)

- run 하나: PostgreSQL 18.6 컨테이너(CPU 2, 메모리 2 GB, `shared_preload_libraries=pg_stat_statements`, `log_autovacuum_min_duration=0`)에 V1~V6 적용 DB
- 준비: FK 3개(`payment_recovery_job`의 시도, 환불 FK, 지급 outbox의 `payout_id` FK)를 하네스 한정 제거
- 시드: `payment_attempt` 50만 행, 대응 완료 `payment_recovery_job` 50만 행, 완료 지급 outbox 10만 행
- 초기화: `VACUUM (ANALYZE)` 후 `pg_stat_reset()`, `pg_stat_statements_reset()`, `CHECKPOINT`
- 부하 프로세스 6개 동시: (1) 결제 복구 생애, 도착 포아송 60/s
  - `enqueueAttempt`(INSERT … ON CONFLICT DO NOTHING) → 50~300 ms 뒤 `markAttemptForApplication`, 20 ms 뒤 `markAttemptApplied`
  - 3%는 지연 2초 뒤 worker 경로
- (2) 결제 복구 worker 2개: 1초마다 `expireExhausted`, `resumeExpiredApprovalWaits(10)`, `claimNextDue(1)` 최대 10번(일감 없으면 중단)
- claim 일감: 200 ms 처리 뒤 80%는 `markForApplication`+`complete`, 나머지는 `reschedule`
- (3) workflow: 도착 30/s INSERT, worker 1초마다 `claimNextDue` 일감 없을 때까지 최대 100번, 10 ms 처리 뒤 90% `RESERVED` → `CLAIMED`, 10% `RETRY_PENDING`
- (4) webhook: 도착 5/s, worker 1초마다 reaper·`claimDue` 최대 10번, 30% 실패 재예약, 70% 완료(DELETE)
- (5) 지급: 도착 2/s, worker 5초마다 `claim(10)`, 증거 기록 뒤 60% `WAITING_PROVIDER`, 40% `COMPLETED`
- (6) 이벤트 릴레이 2개: 0.2초마다 `claimLease` → 이벤트 조회 / `advanceFenced` 또는 `releaseLease`
- SQL: 저장소 문장(`PaymentRecoveryRepository`/ `LocationReservationRepository`/ `PayPalWebhookRetryRepository`/ `JdbcPayoutDispatchRepository`/ `ReservationEventRepository`) 그대로/ 클라이언트 시각 인자만 서버 시각으로 변경
- 호출 지연: 호출 하나를 `time.perf_counter()`로 측정
- 스냅샷: 워밍업 끝·run 끝 `pg_stat_user_tables`(`n_tup_ins/upd/hot_upd/del`/ `n_live_tup`/ `n_dead_tup`/ `autovacuum_count`/ 크기)/ `pg_stat_wal`(`wal_bytes`/ `wal_fpi`)/ 15초마다 죽은 튜플 시계열/ 끝에 `pg_stat_statements` 상위 40개
- A5: 준비 단계 인덱스 2개 추가
- 쌍 run: A0 컨테이너 2개·A5 컨테이너 2개를 같은 잠금 보유 중 동시 시작(앞선 동시 3 run 컨테이너 재시작, 이력 약 57.5만 행)

#### Q2 시험

- 새 컨테이너에 V1~V6, `payment_recovery_job` 시도 FK 제거, `fillfactor` 100 또는 75
- 행 1500개(`PENDING`/ `available_at` 과거) 삽입/ `VACUUM`/ `pg_stat_reset_single_table_counters`/ `claimNextDue(1)` SQL을 일감 없을 때까지 반복(1500회)
- 1.5초 뒤 `n_tup_upd`, `n_tup_hot_upd` 조회, 설정마다 3회

#### 유휴 앱 시험

- 빌드 앱 JAR을 JDK 25(`-Xms512m -Xmx1g`)로 호스트 실행/ 컨테이너 PostgreSQL 접속(`max_connections=200`/ `statement_timeout=30000`/ `lock_timeout=5000`/ `idle_in_transaction_session_timeout=60000`)
- 워커: 결제 복구/ 이벤트 릴레이/ 지급(`atlas.payment.paypal.payouts.enabled`/ `…worker.enabled`/ 암호화 키·PayPal 자격 증명은 형식만 맞춘 더미)
- 기동 25초 후 `pg_stat_statements_reset()`, 60초 유휴
- 시드 칸: 앱 1회 기동으로 Flyway 적용 후 중단/ `payment_attempt`·완료 복구 일감 50만/ 완료 지급 25만/ 완료 workflow 10만 삽입/ `VACUUM ANALYZE`/ 재기동

#### 지급 claim 계획 확대

- 같은 컨테이너에 완료 지급 outbox 20만·100만 행까지 채우고 `ix_settlement_payout_dispatch_leased` 생성 전후 `EXPLAIN (ANALYZE, BUFFERS)` 판독(20만 행 7402 → 10 블록
  - 100만 행 36030, 11 블록, 인덱스 8 KB)

#### 영역 2

- 컨테이너에 V1~V6 적용/한 프로세스에서 producer 스레드(도착 5/s 포아송
  - 삽입 뒤 삽입 시각 기록)와 워커 스레드(폴링: 주기마다 claim 소진 반복/주기 1 s 또는 0.2 s) 실행/claim 시각에서 삽입 시각 차감
- run 시작: `DELETE FROM order_inventory_reservation_workflow`
- NOTIFY 변형: 삽입과 `pg_notify('wf_due','')`를 한 트랜잭션, 리스너 연결 하나를 별도 스레드가 `notifies()`(시간 제한 없음)로 계속 실행, 알림마다 `threading.Event` 설정, 워커는 `Event.wait(30)` 뒤 `clear()`하고 claim 소진
- 유휴 칸: producer 없는 같은 구조로 20초 동안 claim 호출 수만 집계
- W4: `pgbench -n -c {1,8,32} -T 5 -f`로 `BEGIN; INSERT INTO wk(p) VALUES ('x'); END;`와 같은 문장에 `SELECT pg_notify('wk','')`를 더한 스크립트 3회씩, `LISTEN wk` psql 연결 하나가 0.2초마다 질의로 알림 소진
- 폐기 첫 하네스: 알림 하나 수신 후 `notifies(timeout=30, stop_after=1)` 제너레이터 종료, claim 소진, 새 제너레이터 개시로 소진 중 도착 알림 폐기

### 실행 기록과 편차

- 사전 등록 이후 추가: Q9~Q11(큐 부하 측정 전 커밋), 조건 A5
- 사전 등록 규칙 이탈: Q11(지급 claim p50)/Q7(A5 p99 한 window) 발동에도 A5 출하(위 영역 1 결정/ADR-0101)
  - 영역 2는 규칙대로 미출하
- 호스트 잠금 중에도 6팔 동시 window은 컨테이너 6개 자체가 load1 상승(window 1 끝 8.99/window 2 끝 7.50)
  - 오염 기준은 다른 라벨 스택/load1 > 12/window 1/2는 둘 다 미초과/window 3은 끝에서 다른 에이전트 라벨 컨테이너
  - load1 20.05로 오염 표
- 깨끗한 window 수: A0 대 A5 4쌍(쌍 run 2 + window 1/2), A1~A4 n=2
  - window 3/4는 다른 에이전트 라벨 컨테이너/load1 20~25로 오염 표(window 4는 잠금 대기 후 추가 실행, 시작부터 오염)
- 영역 2 첫 시도(잠금 밖)는 하네스 결함으로 폐기, 잠금 아래 재실행 본표, 영역 3c hot-32 칸은 잠금 아래 추가 실행
- 마이그레이션 번호: order DB `V8`만 사용, V7(원장 가드, #716) 선병합·V8은 V7과 독립, location DB `V5` 미사용

## 검증 상태

- 측정: 큐, 깨우기, 락, 2PC 영역의 조건별 n=1~3(잠금 보유 구간, load1 기록)
- 계산: 확률 / 상한은 명시 가정으로 재계산(64비트 충돌 기대값, 해시 z)
- 설계상 제외: 앱 전체 유휴 DB 시간과 나머지 13개 `lockSellerPayouts` 호출 경로 — 이 비교의 측정 대상 밖, 정확성은 `request` / `reserveRefund`만
- 설계상 제외: 32 클라이언트 낮음, 하이브리드 8, 32, 1 클라이언트 높은 값 — 잠금 8분 제약과 동일 조건 중복, 3c 추가 측정 2차 보유 n=3
- `설계상 제외`: 페이지별 충돌 그래프와 `40001`의 Spring 예외 타입 — 원인 미확정, 재현 불가
