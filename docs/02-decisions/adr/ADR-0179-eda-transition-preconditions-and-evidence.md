# ADR-0179: EDA 전환 전제와 도입 근거 재조사

- 상태: 대체됨, 현재 결정은 [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md). 과거 조사 기록은 증거로 유지
- 날짜: 2026-12-15
- 관련: [#1299](https://github.com/Neo1228/ATLAS/issues/1299), [ADR-0103](ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md), [ADR-0141](ADR-0141-module-table-ownership.md), [ADR-0160](ADR-0160-capacity-model-and-saga-boundaries.md), [ADR-0163](ADR-0163-service-split-scoring-and-saga-pattern.md), [ADR-0177](ADR-0177-event-outbox-fencing-and-over-split-consolidation.md), [ADR-0178](ADR-0178-module-casing-and-config-cleanup.md), 후속 [ADR-0181](ADR-0181-event-boundary-backlog-inbox-observability.md), [ADR-0188](ADR-0188-eda-polling-ordering-dlq-retry-and-schema-contracts.md)
- 관련 결정: [D-272](../00-governance/decision-log.md)
- 관련 실험: [EXP-200](../../03-experiments/EXP-200-eda-boundary-ownership-and-fairness-metric.md)
- 관련 자료: [reference-register](../../00-governance/reference-register.md) REF-141~REF-146

## 문제

- EDA 전환 근거의 ADR-0103, ADR-0163, EXP-183, 로컬 메모 분산과 Why, What, Who, When, Where, How 단일 문서 부재
- 원문 확인 없는 외부 사례 도입 계기·수치 인용 위험
- 현재 모듈 결합, table 소유권 예외, transaction 공유 구간과 EDA 전제의 정적 수치 부재
- `Atlas-application`이 다른 도메인 소유 table을 SQL로 직접 쓰는 예외 3건과 데이터 소유권 경계 불완전

## 조사 방법

- 외부 자료는 `python3 .omp/scripts/fetch-doc.py <url>`로 원문 열람, 2026-12-15 확인분만 인용
- 현재 수치는 `python3 scripts/coupling-audit.py imports`, `tx-static`, `sql`과 Gradle test 결과로 고정
- 신규 부하 실험 0건, 기존 EXP-183, EXP-114, EXP-190, EXP-191 수치 재사용, 실행한 검증은 EXP-200에 기록
- 외부 수치는 ATLAS 성능 목표가 아니라 전환 판단 참고값으로 한정

## 육하원칙

### Why: 왜 EDA를 검토하는가

- 외부 사례 공통 계기: 측정된 경합, 장애, 운영 비용, 조직 확장
- DoorDash: 2018년 신뢰성 문제와 2019년 급성장 뒤 모놀리스 결합, 테스트 대기, 배포 취약성, 2019년 말 신규 기능 개발 동결과 도메인 분리 착수
- Modern Treasury: 동기 응답 요구 유지, 목표 1,200 transactions/s(4,800 entries/s) 쓰기와 3,600 reads/s 읽기, p90 쓰기 297ms와 읽기 89ms
- RudderStack: Kafka로 교체하지 않고 100,000행 dataset 상한, dataset 분할, 상태 표 압축, autovacuum 조정으로 100,000 events/s 규모 운용
- Zapier: Kafka 장애와 producer 지연 중 이벤트 수용, 로컬 SQLite outbox 50 shard, 피크 약 15,000 events/s, StatefulSet과 EBS와 backlog 복구와 동기 emit 비용, S3/SQS 기반 fallback 이전
- Shopify: Black Friday 2025 피크 매출 $5.1M/min 환경에서 Redis 예약과 MySQL 원장의 비원자성 제거, 재고 예약의 MySQL 한 행 단위 구조 이동
- ATLAS 현재 실측은 전환 트리거 미달
  - 서비스 분리 후보 6개 점수 1, C1(데이터 소유권 분리, transaction 공유 0건) 불성립(ADR-0163)
  - saga 대안 Kafka command/reply, choreography, outbox+inbox의 X1, X3, X9 우위 0건, X6 중복 효과만 outbox+inbox 0건(EXP-183)
  - 외부 공개 이벤트 소비자 0개, Kafka relay 4종 기본 꺼짐
  - 판매자 정산 투영 A3는 현 규모에서 p95 이득과 비용이 기준 미달, 옵트인 유지(ADR-0167)

### What: 무엇을 EDA로 바꾸려는가

- 대상: 도메인 간 업무 이벤트 계약, transactional outbox, idempotent inbox, read model 투영, 선택적 Kafka relay
- 이벤트 소싱: 현 저장 원천의 이벤트 스토어 교체 별개 결정, 현 범위 밖
- 보존 기반: 12개 이벤트, outbox, inbox, cursor table, `schemaVersion` 계약, `event-id` header, inbox 중복 제거, lease fencing
- 전환 후보 경계: settlement, notification+audit, catalog search, admission, refund/return, payment 6개

### Who: 누가 생산·소비·소유하는가

- ATLAS: 단일 팀, 단일 배포, 내부 소비자 중심
- Kafka consumer: notification·audit listener 2개, settlement projection listener 1개, product change consumer thread 1개, 외부 소비자 0개
- 이벤트 table과 DTO 계약 소유 모듈: `config/module-table-ownership.txt`와 `ModuleBoundaryTest`로 고정
- 서비스 분리 시 새 소유 조직, 운영 책임, on-call 경계 부재로 분리 이득보다 운영 비용 우위(Azure 공식 지침)

### When: 언제 전환하는가

- 전환 재검토: 아래 수치 트리거와 ADR-0163의 C1 조건 모두 성립 때만

| 후보 | 현재값 | 재검토 트리거 |
|---|---|---|
| K1 settlement | 공유 transaction 모양 4, 독립 변경 59% | 공유 transaction 모양 0, 독립 변경 70% 이상 |
| K2 notification+audit | 공유 transaction 모양 2, outbox와 audit trigger | 모양 0, 가장 오래된 PENDING 행 나이 300초 초과 10분 지속 |
| K3 catalog search | cross FK 12, 권장 구성 p95 비 0.82~1.09(30 rps) | cross FK 0, 300 rps A0c→A2 p95 1.30배와 +20ms 이상 |
| K4 admission | cross FK 4, gate service time 미측정 | cross FK 0, 2,000/s gate 호출 p95 6ms 이상(L_c ≥ 12) |
| K5 refund/return | 공유 transaction 모양 4, λ_c 0.0139/s | 모양 0, 환불 1.2/s 이상(103,680건/일, 현재 가정 약 86배) |
| K6 payment | 공유 transaction 모양 6, bulkhead 켠 D 0.000 | 모양 0, bulkhead 켠 상태 비결제 API p95 +30%와 +20ms 이상 |
| 공통 | 도메인 모듈 양방향 import 0쌍, 외부 소비자 0개 | 양방향 import 1쌍 이상 또는 외부 공개 이벤트 소비자 등장, Kafka consumer fanout 3개 이상 |
| 정산 조회 | 잔액 p95 23.83ms, A3 옵트인(ADR-0167) | 판매자 잔액 조회 p95 50ms 초과 15분 지속 또는 판매자 항목 4만 행 초과 |

- 수치 출처: ADR-0163 채점 rubric, ADR-0103 전환 신호, ADR-0167 재검토 조건, `scripts/coupling-audit.py` 현재 출력
- 운영 환경 측정값 부재 항목은 운영 계측 전까지 전환 결정 자료 사용 금지

### Where: 어디서 분리·유지하는가

- 현재 modular monolith와 `Atlas-*` 11개 모듈 유지
- 이번 PR: `AdmissionFairnessMetricsRepository`, `ReservationWebhookOutboxRepository`, `PayPalReconciliationCheckpointRepository`의 데이터 접근을 각 소유 모듈의 service·repository 계약으로 이동
- `ModularDataOwnershipTest` application write 예외 3건→1건 축소, 남은 예외 `admission_ticket` tombstone purge
- 남은 교차 소유권 SQL: application read 11지점, write 1지점, reconciliation과 tombstone purge 조립 책임
- 현재 정적 결합 수치(EXP-200): 모듈 쌍 18개, 양방향 import 0쌍, application fan-out 8모듈 342 import, transaction 영역 중 타 모듈 호출 포함 application 12/20, order 19/127, admission 3/18
- 공유 transaction 모양 보유 payment, order, settlement: 별도 DB·프로세스 분리 대상 제외

### How: 어떻게 전환·검증·되돌리는가

- 1단계: 데이터 소유권 경계 완성, cross-owner SQL 예외 목록과 소유 모듈 service 계약 고정
- 2단계: 도메인 이벤트 계약 `schemaVersion`, event-id, dedup key, replay, 순서 규칙의 producer·consumer 계약 test 고정
- 3단계: outbox+inbox 소비자 내부 도입, consumer fanout 3개 이상과 외부 소비자 등장 시 Kafka relay 기본 경로 승격
- 4단계: eventual consistency 허용 read model 비동기 투영, read-after-write 경로 원본 DB 유지
- 브로커 방식 비교
  - 현행 DB outbox+폴링: 업무 transaction 같은 원자성, 추가 인프라 0, 폴링 지연과 table bloat 비용
  - Kafka relay: 외부 소비자, 재생, fanout 유리, broker 운영과 consumer lag, DLQ, 순서, 중복 책임 증가
  - CDC(Debezium 등): 앱 outbox 코드 감소, 복제 슬롯 WAL 보존 운영 책임과 스키마 이벤트 계약 검증 별도
- 공통 안전장치
  - 업무 변경과 발행 의도는 같은 transaction outbox 기록(AWS 공식 outbox 지침)
  - 소비자 idempotent, 중복, 역순, 재전송, lease 상실, poison event test 고정
  - 이벤트 correlation ID와 event ID 포함, consumer lag, DLQ, projection lag 지표 설계 초기 포함(Azure 공식 지침)
  - 공유 transaction 구간 로컬 ACID 유지, 외부 PayPal·location 경계만 보상 transaction 적용
- 되돌림: 신규 consumer 기능 flag off와 기존 동기 경로 유지, Kafka relay 기본 false 롤백, outbox·inbox table shadow 비교 기간 뒤 정리

## 외부 근거 확인

| REF | 출처 | 확인한 문장·수치 | ATLAS 적용과 한계 |
|---|---|---|---|
| REF-141 | [Microsoft Azure Architecture Center, Event-Driven Architecture Style](https://learn.microsoft.com/en-us/azure/architecture/guide/architecture-styles/event-driven) | 단순 request-response는 동기 호출로 충분하면 broker와 비동기 오류 처리와 eventual consistency 운영 부담 정당화 부족, 서비스 간 강한 일관성 요구 부적합, 분리 소비자 디버깅과 testing 복잡성 | Why, When, How 안전장치 참고, 벤더 일반 지침이고 ATLAS 측정 대체 0 |
| REF-142 | [AWS Prescriptive Guidance, Transactional outbox pattern](https://docs.aws.amazon.com/prescriptive-guidance/latest/cloud-design-patterns/transactional-outbox.html) | DB 쓰기와 이벤트 알림 dual write 불일치, 중복 메시지 consumer idempotency, rollback 시 이벤트 미발행, 서비스 간 transaction saga orchestration | How outbox·inbox 원칙, AWS 서비스 예시와 ATLAS 구현 별개 |
| REF-143 | [Zapier, Lessons from using the outbox pattern at scale](https://zapier.com/blog/lessons-from-using-outbox-pattern-at-scale) | Kafka 장애와 지연 중 이벤트 수용, SQLite 50 shard, 피크 약 15,000 events/s, StatefulSet과 EBS와 VACUUM과 동기 emit 비용, S3/SQS fallback 이전 | outbox 한계와 운영 비용 참고, Zapier SQLite 환경 수치의 ATLAS 이식 0 |
| REF-144 | [DoorDash, How DoorDash transitioned from a code monolith to microservices](https://doordash.engineering/2020/12/02/how-doordash-transitioned-from-a-monolith-to-microservices) | 2018년 신뢰성 문제, 2019년 성장 뒤 모놀리스 결합과 테스트 대기와 배포 취약성, 2019년 말 신규 기능 동결, 도메인 격리와 조직 확장 | Why·Who 계기 참고, 미국 배달 도메인 정성 사례, ATLAS 처리량 수치 0 |
| REF-145 | [Modern Treasury, Behind the Scenes: How We Built Ledgers for High Throughput](https://www.moderntreasury.com/journal/behind-the-scenes-how-we-built-ledgers-for-high-throughput) | 목표 1,200 transactions(4,800 entries)/s 쓰기와 3,600 reads/s 읽기, p90 쓰기 297ms와 읽기 89ms, 동기 응답 요구 유지 | Why·Where 참고, 벤더 부하 시험, ATLAS 단일 PostgreSQL과 workload 차이 |
| REF-146 | [RudderStack, Lessons from scaling PostgreSQL queues to 100k events per second](https://www.rudderstack.com/blog/scaling-postgres-queue) | dataset 상한 100,000행, 100,000 jobs×10 retries×2 status rows=2,000,000행 bloat, 물리 쓰기 약 3배 증폭, PostgreSQL 큐 유지 | When·How outbox polling tradeoff 참고, RudderStack 환경 수치의 ATLAS 일반화 0 |

- Shopify 재고 예약의 같은 DB ACID 선택은 기존 [REF-023](../../00-governance/reference-register.md)과 [REF-070](../../00-governance/reference-register.md) 등록
- 외부 수치는 회사별 하드웨어와 업무와 부하 조건 차이로 ATLAS SLO와 용량 산식 복사 금지

## 결정

1. **EDA 메시징 전환 구현 0건**: modular monolith, `Atlas-*` 11개 모듈, DB outbox+폴링, 기본 꺼진 Kafka relay 유지
2. **데이터 소유권 경계 강화**: application write 예외 3건→1건 축소와 남은 예외 ADR-0141 기록
3. **전환 전제 4가지 순서 확인**
   - C1 데이터 소유권 분리와 transaction 공유 0건
   - 트리거 표 수치의 운영 환경 충족
   - 이벤트 계약 version, idempotency, 순서, replay 계약 test 통과
   - 운영 consumer lag, DLQ, projection lag, blurring 비용 측정
4. **재검토 조건**: 트리거 중 하나라도 운영 충족과 소유 팀, 외부 소비자, SLO 결정 시 해당 경계만 ADR 결정
5. **분리 원칙**: 이벤트 메시징 도입 전에도 모듈은 소유 service 계약만으로 다른 모듈 데이터 접근

## 대안과 trade-off

- 즉시 Kafka/CDC 전환: fanout 1, 외부 소비자 0, 공유 transaction 유지 필요성으로 기각
- 이벤트 소싱 도입: 감사·재생 이점보다 스키마 진화, 재투영, 운영 부담 우위로 기각
- 물리 DB 분리: C1 불성립과 cross FK, 공유 transaction으로 기각
- 문서만 갱신과 ownership 예외 유지: application 직접 SQL 결합 잔존으로 기각, 3개 저장소의 소유 모듈 이동

## 결과

- EDA 검토 Why, What, Who, When, Where, How와 외부 검증 수치 확보
- application write 예외 3→1, application 교차 소유 table read 14→11, write 3→1
- 새 의존 방향: application → order.service, payment.service, admission.service 공개 계약, 각 도메인 모듈 자기 repository 소유
- Kafka relay와 consumer 기본값, external API 계약 변경 0건

## 검증

- `python3 scripts/coupling-audit.py imports`, `tx-static`, `sql` 결과 EXP-200 기록
- `ModularDataOwnershipTest`, `ModuleBoundaryTest`, impacted module·integration test 통과
- 상세 명령과 Grafana 캡처는 EXP-200 참고

## 한계

- 외부 사례 수치는 회사별 환경 값이고 ATLAS 부하 실험 재현 0건
- 운영 환경 consumer lag, DLQ, projection lag 측정 0건
- 남은 application cross-owner read 11지점과 write 1지점: reconciliation과 tombstone 조립 책임
- 트리거 표 일부 수치는 모델 가정과 기존 로컬 실험 기반
