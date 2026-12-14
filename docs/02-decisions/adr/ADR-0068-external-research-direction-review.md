# ADR-0068: 외부 조사 기반 약점 보강 방향

- 상태: Accepted — 외부 지적 약점의 설계 요구 반영, 외부 주장은 코드와 재현 실험 확인 후 반영
- 날짜: 2026-11-23
- 관련: [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [ADR-0066](ADR-0066-redis-admission-gate.md), [ADR-0067](ADR-0067-event-log-kafka-relay.md)
- 관련: [EXP-060](../../03-experiments/EXP-060-hot-sku-admission-gate.md), [EXP-061](../../03-experiments/EXP-061-event-log-fanout-and-replay.md), [실험 점검표](../../03-experiments/experiment-checklist.md)

## 배경

- Redis gate, 이벤트 로그 자체 측정 후 약점 점검: 외부 1차 자료 기준
- 지적 약점: 접기 사유 아닌 보강 설계 요구로 취급
- 점검 4갈래: (1) Redis 사전 차감 (2) 이벤트 로그와 Kafka 판단 (3) saga/예약 구조 (4) 부하 측정 방법
- 각 갈래 방식: 반증 탐색
- 출처 날짜·본문 확인 한계 항목: 해당 줄 `가정` 또는 `설계상 제외`로 표시

## 1. 이벤트 로그: 손실 재현과 안전 cursor

- 사실: PostgreSQL 시퀀스 번호 INSERT 시점 할당, 행은 COMMIT 시점 노출
- `event_seq > cursor` consumer: 늦게 커밋된 낮은 번호 영구 누락
- 출처: [Dudycz 2022-10-28](https://event-driven.io/en/ordering_in_postgres_outbox/), [Sequin 2024-07](https://blog.sequinstream.com/postgres-sequences-can-commit-out-of-order), [PostgreSQL 시퀀스 문서](https://www.postgresql.org/docs/current/functions-sequence.html)
- 직접 재현: `load-tests/event-log-gap-check.sh`, 쓰기 8개, 번호 수신 후 0~150ms 임의 지연, n=1
  - 현행 방식: 3,200건 중 1,013건(31.7%) 누락
  - xmin 안전 방식: `tx_id < pg_snapshot_xmin(pg_current_snapshot())` 기준 누락 0건
  - EXP-061: lag만 측정, 누락은 `추가 검증`(EXP-061 재검증, 후속 작업 2)([정정](../../03-experiments/EXP-061-event-log-fanout-and-replay.md))
- 결정
  - 로그 `tx_id xid8` 추가, xmin 상한 아래만 읽는 cursor 교체(V75)
  - 같은 로그의 Kafka relay: 옵트인 기능 구현(ADR-0067)
  - consumer 배치: 외부 Kafka, DB 안 안전 cursor
  - 알려진 비용: 장기 idle-in-transaction 트랜잭션의 xmin 점유, 전체 consumer 정지([PgQ](https://github.com/pgq/pgq))
  - 비용 대응: stall gauge, `idle_in_transaction_session_timeout`
- 논란 지점: logical replication slot은 라이브 스트림 전용
  - 7일 재생 해결 불가: slot의 WAL 계속 점유([PostgreSQL 문서](https://www.postgresql.org/docs/current/logicaldecoding-explanation.html))
- 보존: 시간 단위 파티션 `DETACH CONCURRENTLY` 후 `DROP`([문서](https://www.postgresql.org/docs/current/ddl-partitioning.html))

## 2. Redis admission gate: 지적 결함 보강

- 반증 근거: Shopify 재고 예약 Redis 사용 후 두 시스템(Redis, MySQL ledger) 비원자성
  - 결과: oversell·undersell 양방향 가능, MySQL(SKIP LOCKED) 회귀([2026-05-12](https://shopify.engineering/scaling-inventory-reservations))
  - 우리 gate: 정본 아닌 효율용 필터, 비판의 직접 적용 배제
  - 함의: Redis 도입 근거 약화
- 코드 결함(코드 경로 확인, 영향 크기는 `설계상 제외`: 크기 측정은 부하 실험 범위, 반환 경로 0건은 코드 확인)
  - 반환 경로 부재: 예약 실패, 취소, 만료 시 차감 수량 반환 0건
  - 치유 수단: 5초 TTL 재시드 한정
  - 반환 지연 구간: 과잉 거절(stale-low) 발생
  - 응답 혼동: 근사값 기반 거절과 DB 확정 소진의 동일 409
  - 재시드 기준: `availableStock` 사용, "승인 후 DB 미기록 건" 누락
  - 재시드 결과: 주기적 과다 승인(stale-high), DB 거절로 안전하나 낭비
  - 대형 재고 SKU: 거절 0건, 보호 효과 0건
  - 혼재 구조: 재고 카운팅과 용량 기반 shedding([Amazon Builders' Library](https://aws.amazon.com/builders-library/using-load-shedding-to-avoid-overload), [Stripe](https://stripe.com/blog/rate-limiters))
- Redis 복제·AOF: 확인된 쓰기도 유실 가능([복제 문서](https://redis.io/docs/latest/operate/oss_and_stack/management/replication/))
- 정확성 장치 사용 금지: 효율 필터 한정([Kleppmann](https://martin.kleppmann.com/2016/02/08/how-to-do-distributed-locking.html))
- 더 단순한 후보: 품절 음성 캐시
  - 동작: location 부족 통보 SKU만 짧은 TTL 기억
  - 효과: 거절 비용(workflow 행, DB 트랜잭션, location 호출) 소멸
  - 선례: [RFC 2308](https://www.rfc-editor.org/rfc/rfc2308), [RFC 5861](https://www.ietf.org/rfc/rfc5861)
- 조치(구현 완료)
  - ① 반환 경로: 예약 실패·취소 시 `release`, 예약 확정 시 `confirm`
  - ① 세부: 멱등 Lua, 확정 건 반환 제외
  - ② 재시드: "승인 후 예약 전" 수량 제외용 pending 계정 추가
  - ③ 거절 메시지: DB 확정 소진과 구분
  - ④ Redis 미사용 변형(`PrecheckStockAdmissionControl`): 품절 음성 캐시(기본 1초)
- 짝 반복 비교([EXP-062](../../03-experiments/EXP-062-admission-gate-paired-comparison.md), 같은 세션, 조건당 n=6)
  - 1,000/s: 잡음 범위 내 동일(처리량 비 중앙값 1.007)
  - 2,000/s: precheck 안정 우위, 기본 gate 후보 precheck 선정
- 보강 jar 재비교([EXP-063](../../03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md), 2,000/s, 조건당 n=4)
  - 처리량 구분 0건: 중앙값 Redis 1,964/s, precheck 1,974/s

## 3. saga/예약 구조: 구조 유지와 운영 공백 보완

- 적합 요소
  - 오케스트레이터 + 내구 workflow 행
  - 멱등키와 파라미터 불일치 거절
  - TTL 예약, cancel-before-reserve tombstone([Seata fence](https://seata.apache.org/blog/seata-tcc-fence), [AWS 멱등 API](https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/))
  - 외부 호출의 트랜잭션 밖 실행([Brandur 2017-10-27](https://brandur.org/idempotency-keys))
  - claim을 capture 앞에 두는 pivot 배치([Microsoft Saga 문서](https://learn.microsoft.com/en-us/azure/architecture/patterns/saga))
  - 같은 행 CAS lease fencing, SKIP LOCKED
- 공백(우선순위순)
  - 우선순위 1: `NEEDS_REVIEW` 미관측: 원격 재고 CLAIMED 잔류 시 TTL 구제 불가, 영구 차감
    - 결제 쪽 운영자 API 존재, 예약 쪽 부재
    - 이번 추가: gauge 2개(`atlas.order.inventory.needs_review`, `..needs_review_claimed`)
    - 잔여: 운영자 조회, 재시도, 강제 해제 API
  - 우선순위 2: cancel `INVALID_STATE` 거절 시 "이미 claim됨" 추정 restore: 오류 코드 기반 상태 추론
    - 대안: location의 상태 의존형 멱등 `release` API
    - 제약: restore는 결제 쪽 "capture 확정 실패" 기록 후 호출, 호출 전 기록 코드는 `설계상 제외`(결제 쪽 기록 존재만 확인, location 코드는 이 조사 범위 밖)
  - 우선순위 3: tombstone 보존·정리 정책 부재(location 모듈 삭제 쿼리 0건)
  - 우선순위 4: 주문당 DB 트랜잭션 5.6~5.9건([EXP-060](../../03-experiments/EXP-060-hot-sku-admission-gate.md) 기준선 n=3), 일부만 본질적
    - 하한 근사: 외부 호출 수 + 1
    - 추정: 읽기 트랜잭션 혼재
    - 선행 조건: 읽기/쓰기 분리 재측정 전 상태 수 감축 리팩터링 배제
- 방향
  - 범용 saga 프레임워크 배제, 현재 DB lease queue 강화
  - workflow 엔진 평가 조건: lease 큐 5개 초과, 장기 타이머, 사람 승인, 이력 UI 요구 중복
  - 엔진 처리량 이득 부재: 상태 전이마다 DB 쓰기([Temporal](https://temporal.io/blog/scaling-temporal-the-basics))
  - Redis: 재고 정본 배제, 효율 필터 한정(Shopify 사례)

## 4. 측정 방법: 주장 등급과 설계 보강

- 외부 방법론: [Tene](https://videog.infoq.com/downloads/pdfdownloads/presentations/QConSF2015-GilTene-HowNOTtomeasureLatency.pdf), [k6 dropped_iterations](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/dropped-iterations/)
- 외부 방법론: [Gregg](https://www.brendangregg.com/activebenchmarking.html), [Kalibera & Jones](https://www.cs.kent.ac.uk/pubs/2012/3233/content.pdf), [Mytkowicz](https://eecs481.org/readings/producing-wrong-data.pdf)
- 방어 가능 등급: 병목의 질적 식별, 거절 주문의 durable 쓰기 생성, 자릿수 비율
- 참고 수준 등급: 절대 처리량, p99, 퍼센트 개선
  - EXP-053 개선치(+25.5%/+7.1%/+9.0%): 같은 조건 반복 변동
  - 변동 크기 비교: EXP-060 기준선 1,000/s 최대/최소 1.37배(383.0~525.0, n=3) 미만
  - 추가 한계: 서로 다른 세션 기준선과 gate 비교, n=1~2
- 결함 등급
  - 호스트 vCPU 한도 합: VM vCPU 초과 여지
  - 사례: EXP-060 Redis 포함 9.25 CPU, 같은 날 EXP-062 VM 8 vCPU
  - k6 CPU: 80% 미만 보장 0건
  - 워밍업 20초·10초: JIT, autovacuum 효과 미포괄
  - 재고 100·SKU 1개 시나리오: 운영형 다수 SKU 분포(Zipf) 미대표
- 조치: 점검표([experiment-checklist.md](../../03-experiments/experiment-checklist.md)) 기준
- 조치: 같은 세션 교차 실행(ABBA), A/A 대조, n≥3 중앙값, 범위 한정 주장
- 조치: 기존 EXP 수치의 정성적 결론 근거 한정 사용

## 후속 작업(우선순위)

1. 짝 반복 측정 결과로 ADR-0066 확정 또는 하향(측정 중)
2. EXP-061 재검증: xmin 안전 cursor, 무손실 단언
   - 단언 범위: 16 writer, 롤백, 지연 커밋
   - 추가 항목: consumer 재시작, replay
3. Redis gate 유지 시: 반환 경로(멱등 INCRBY) 또는 pending 반영 추가
   - 거절 구분: "재시도 가능" 표기
4. 예약 `NEEDS_REVIEW` 운영자 API(구현 완료: 조회, `release` 재실행, README 참조)
   - 잔여: location 상태 의존형 `release` API, tombstone 정리
5. 읽기/쓰기 트랜잭션 분리 계측 후 5.6~5.9 재해석

## 한계

- 출처 대부분: 벤더·엔지니어링 블로그, 일부 게시일은 `가정`(인용 URL 접근 시점 기준, 게시일과 무관한 요지만 인용)
  - 본문 접근 불가: Queue-it 문서, AWS Builders' Library 두 글, Helland — `설계상 제외`(제목·요지만 인용, 수치 인용 0건)
- Coupang/Taobao Redis 사전 차감 1차 자료: 미발견
- 결제 쪽 restore 호출 전 기록 코드, Uber 재고 예약 자료: 미열람
- Kafka 이전 임계값(consumer 5~10개, 수천 건/s 등): 조사자 제안, 출처 값 부재

## 검증 상태

- 이벤트 로그 손실: `측정`(로컬 재현 n=1, 3,200건 중 1,013건 누락)
- gate 짝 비교: `측정`(EXP-062/063, 같은 세션)
- gate 반환 경로 결함: `설계상 제외`(코드 확인 0건, 크기 측정은 부하 실험 범위)
- restore 호출 순서: `설계상 제외`(결제 쪽 기록 확인, location 코드 열람 범위 밖)
- EXP-061 무손실 단언: `추가 검증`(EXP-061 재검증, 후속 작업 2)
- 외부 출처 본문: `설계상 제외`(접근 불가 3건, 제목 / 요지만 인용)

## 정정

- 정정: 구 `PrecheckStockAdmissionService`는 현재 `PrecheckStockAdmissionControl`
