# ADR-0185: 이벤트 DLQ, 공유 FX quote, 만료 cursor 정리

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [#1308](https://github.com/Neo1228/ATLAS/issues/1308), [ADR-0103](ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md), [ADR-0167](ADR-0167-settlement-projection-separate-database.md), [ADR-0168](ADR-0168-catalog-search-read-model-projection.md), [ADR-0184](ADR-0184-lease-clock-and-relay-fencing.md), [EXP-207](../../03-experiments/EXP-207-event-dlq-shared-fx-admission.md)

## 결정

- 정산 원장 이벤트와 상품 변경 이벤트 중 JSON 해석·필수 필드 검증에 실패한 레코드는 소비를 중단하지 않고 원문 key·value와 원본 topic·partition·offset header를 `<topic>.dlq`로 보존한 뒤 계속 진행한다. DLQ 전송이 실패하면 offset을 커밋하지 않고 재시도한다.
- 모르는 `schemaVersion`·`kind`는 ADR-0103대로 계속 정지한다. 의미를 모르는 계약을 자동으로 건너뛰지 않는다.
- 환율 quote는 `payment_fx_quote` 한 행에 Oracle(DB) 시각 `fetched_at`과 `retry_not_before`를 저장한다. replica는 로컬 캐시가 비거나 낡았을 때 공유 row를 먼저 읽어 같은 고시값과 backoff를 사용한다.
- 만료 sweep은 JVM-local cursor를 쓰지 않고 매 tick 만료 후보를 처음부터 조회한다. batch와 time budget으로 비용을 제한하고, 다른 replica가 진행한 위치를 건너뛰는 state를 없앤다.

## 근거

- DLQ 이전에는 정산 consumer의 파싱 예외가 batch 전체를 무한 재시도해 잘못된 이벤트 하나가 partition 뒤 정상 이벤트를 막았고, 상품 검색 consumer는 깨진 레코드를 집계만 하고 offset을 commit해 원문이 유실됐다.
- FX 캐시가 JVM마다 따로 있으면 외부 장애 중 replica별로 다른 환율·backoff가 선택돼 새 결제 시도의 금액이 갈릴 수 있었다.
- admission cursor가 replica마다 달라 BUSY 후보를 재시도하지 못하거나 중복 스캔이 생길 수 있었다.

- DLQ 운영 재처리 API와 보존 정책은 ADR-0187에서 보강했다.

## 대안과 한계

- Spring `DeadLetterPublishingRecoverer` 대신 consumer가 직접 KafkaProducer로 DLQ를 보낸다. 정산 batch listener에서 레코드 단위 실패를 분리하고 검색 consumer는 수동 KafkaConsumer라서 두 경로가 공유하는 작은 발행기를 둔 것이 더 단순했다.
- 만료 sweep은 cursor 최적화를 포기해 매 tick 후보 조회 비용이 늘 수 있다. 후보가 운영 규모에서 문제가 되면 DB 공유 cursor나 작업 claim을 측정 근거와 함께 도입한다.
- FX 공유 실패 backoff는 cold cache(row 없음)에서 기록할 수 없어 기존처럼 다음 요청이 재조회한다.

## 정정: 공유 환율의 저장소와 갱신 순서

- 이전 표기: Oracle(DB) 시각
- 실제 저장소: [V64](../../../Atlas-application/src/main/resources/db/migration/V64__payment_fx_quote.sql)의 PostgreSQL 단일 행
- 문제: 잠금 대기 뒤의 쓰기 시각을 새 성공으로 기록하거나 늦은 실패가 다른 노드의 성공을 덮을 위험
- 후보: DB 시각에서 성공 응답 이후의 단조 경과 시간을 빼고 마이크로초 미만 절삭
- 최초 삽입: 충돌 시 기존 값 유지, 재조회 1회
- 기존 행: 읽은 `fetched_at`과 같을 때만 갱신, 성공은 더 늦은 시각만 허용
- 장애 분리: 공유 저장 실패와 외부 조회 실패를 구분해 정상 조회 결과 보호
- 전제: 운영 중 행 삭제나 시각 되감기 금지, 구버전 쓰기 종료 후 [운영 절차](../../operations-guide.md#환율-인계와-신규-결제-차단) 적용
- 근거: [EXP-229](../../03-experiments/EXP-229-fx-freshness-handoff.md)의 단위 반례, 실제 동시 갱신 검증은 보류
