# 도메인별 처리 순서와 조회 최신성

- 상태: 설계 계약(P0 기준, 동기 API·이벤트 분류 포함)
- 날짜: 2026-12-17
- 관련: [ADR-0206](adr/ADR-0206-eda-transition-program-and-boundaries.md), [EDA 전환 배포 경계와 기준선](eda-transition-boundaries.md), [EDA 이벤트 계약 목록](eda-event-contracts.md), [ADR-0190](adr/ADR-0190-domain-ordering-freshness-and-terminology.md), [변경 증거 기록 기준](../00-governance/change-evidence-standard.md)

## 원칙

- 도메인마다 먼저 **이 기능이 사용자·후속 처리에 무엇을 보장해야 하는지** 정하고 그에 맞는 순서·최신성 장치를 고른다. 모든 경로에 같은 강도를 적용하지 않는다.
- 순서 키는 commit 순서를 보장하지 않는 `sequence`·`timestamp` 단독 정렬을 쓰지 않는다. transaction 로그는 `(tx_id, event_seq)`와 `pg_snapshot_xmin` 안전 horizon을 쓰고, aggregate 이벤트는 version을 쓴다.
- 사용자에게 금전·재고·권한·주문 상태를 보여 주거나 그 판단에 쓰는 읽기는 primary DB의 최신 transaction을 본다. 검색·집계 projection·캐시는 명시적인 지연 허용 범위를 가진다.
- 실패 시 오래된 데이터를 덮어쓰지 않도록 fencing·version·상태 조건을 SQL에 넣는다. 해석 불가 레코드는 partition을 영구 정지시키지 않거나, 정지가 계약인 경로는 ADR에 이유를 남긴다.

## 동기 API와 이벤트 전환 분류 (P0)

| 기능,계약 | 소유 경계 | 동기 유지(primary read/API) | 이벤트,비동기 전환 | 최신성 보장 | 분류 이유 |
|---|---|---|---|---|---|
| 상품 목록,상세,가격,판매 가능성 | catalog | 공개 목록,상세와 판매 가능성은 primary | 상품 변경 outbox → 검색 read model | 목록,상세는 최신 primary, 검색은 version-gated | 가격,상태 오노출 방지 |
| 상품 검색 | catalog | 검색 read model 조회는 허용된 지연 | `ProductChangeResponse` consumer, 검색 cache version key | version-gated upsert, TTL,projection lag 한계 명시 | 검색 fanout은 eventual 허용 |
| 입장 대기열,checkout slot | admission | join,승격,slot 보유,만료 판정은 primary | campaign,policy 변경은 P3 후보 fanout | ticket,counter row 잠금으로 직렬화 | 대기 공정성,slot 경합은 동기 판정 |
| 재고 예약,claim,release | inventory,inventory-location | 재고 가용성,예약,claim,release 명령은 owning primary/API | P2 command/result event와 process manager | lease,idempotency key,보상 상태 | overselling,이중 차감 방지 |
| 주문 생성,취소,환불 요청 | order | 주문,장바구니,checkout,환불 접수 API는 primary | P2 process manager가 payment,inventory,settlement 후속 단계 조정 | idempotency key,상태 조건부 전이,read-after-write | 주문 결과를 사용자에게 즉시 약속 |
| 결제 준비,승인,capture,void | payment | 결제 상태 조회와 provider 명령은 owning primary/API | P2 payment result event, provider webhook adapter | provider call claim,recovery,동일 request ID | 금액,provider 불명 결과 보호 |
| 정산 원장,잔액,payout | settlement | 원장,판매자 잔액,payout 명령은 primary | 원장 ENTRY,CHECKSUM event, 조회 projection | xmin-safe cursor,ledgerEntryId 유일 제약,checksum 대사 | 금전 합계,지급 판단 보호 |
| 광고 입찰,노출,클릭,전환 | ad | 입찰 결정,이벤트 API와 예산 예약은 primary | P3 과금,전환,일별 마감 fanout 후보 | eventId hash 멱등,예산 shard,전환 대조 | 광고 과금,중복 전환 방지 |
| 계정 인증,세션,알림 요청 | account | 로그인,토큰,세션,알림 요청은 primary | 알림 outbox → Kafka, 감사 event | 토큰 `requested_at`,outbox lease,inbox | 계정 안전,메일 링크 순서 보호 |
| AI assistant 대화,도구 호출 | ai | 요청,응답과 도구 호출 계약은 동기 API | 장기 작업,관측 fanout은 후속 이벤트 후보 | LLM 호출을 transaction 밖으로 분리 | 외부 provider 지연 격리 |

- 동기 primary read 유지 원칙 대상: `금액,재고,권한,read-after-write`. 이벤트 전환은 외부 공개 projection, 검색, 집계, 비핵심 fanout으로 한정
- `202 + polling` 후속 처리는 owning boundary가 상태 조회 API와 terminal, retry 계약을 먼저 정의한 뒤 이벤트 소비 연결

## 도메인 계약표

| 도메인·기능 | 역할 | 순서·최신성 장치 | 사용자·후속 처리 보장 | 한계·검증 |
|---|---|---|---|---|
| Catalog 상품 등록·수정 | 상품 원본과 목록·검색 projection 갱신 | 같은 transaction에서 listing projection refresh와 product change outbox 기록. `product.version` 증가 | 목록 projection은 즉시, 검색 read model은 version-gated outbox로 수렴 | 상품 카테고리 변경도 outbox 기록. 통합·단위 테스트 |
| Catalog 검색 read model | 검색 전용 복제 데이터 | Kafka key `productId`, consumer batch에서 product별 최고 version 선택, 저장소 version-gated upsert. 모르는 schemaVersion은 DLQ | 오래된 version이 늦게 와도 최신 문서를 덮지 않음. 한 poison record가 뒤 상품 갱신을 막지 않음 | consumer 중단·rebalance 중 중복은 version 규칙으로 흡수. Kafka 통합 테스트 |
| Catalog 검색 cache | 공개 검색 응답 캐시 | 상품 변경 commit 뒤 catalog version 증가, cache key에 version 포함, TTL 30초 | write 직후 새 version key로 이전 cache 응답 회피 | Redis 장애 중 version 증가 실패 시 TTL 상한까지 stale 가능. 부하 실험에서 검증 |
| Catalog 공개 목록·상세 | 사용자 상품 탐색 | 기본 primary DB 조회. 검색 전용 read pool/read replica는 `routed-transactions` 명시 추가 시에만 적용 | 가격·상태·노출 여부를 오래된 replica에서 보여 주지 않음 | replica lag 실측 전. ADR-0189 정정 |
| Admission 대기열 | 인기 상품·Campaign checkout 진입 제한 | Seller-SKU counter row 잠금으로 join·승격·만료 직렬화. ticket TTL·slot 보유 조건 확인 | 새 join이 기존 대기를 추월하지 않고, slot 없는 checkout이 주문 행을 만들지 않음 | 다중 인스턴스 통합·부하 실험 |
| Inventory location·예약 workflow | 재고 점유와 해제 | workflow lease token·만료 조건부 update, 원격 idempotency key, `FAILED`/`CANCELLED`/`NEEDS_REVIEW` terminal 보호 | 늦은 lease 소유자 요청이 이미 취소·보상된 재고를 부활시키지 않음 | 원격 응답 불명은 retry·review. lease fencing 테스트 |
| Reservation workflow 이벤트 | 예약 상태 후속 처리 | `order_inventory_event` xmin-safe cursor, `(tx_id, event_seq)` 정렬, `workflowId:aggregateVersion` 멱등 키 | commit 역전 이벤트를 건너뛰지 않고 aggregate version으로 낡은 상태를 거름 | quarantine은 운영자 명시 조치. 통합 테스트 |
| Order·Checkout | 주문 생성·취소·환불·이행 상태 | primary transaction, idempotency key, cart/order row 조건부 상태 전이, 가격·재고 재확인 | 주문 성공 응답과 후속 조회가 같은 최신 상태를 보고 중복 요청이 새 side effect를 만들지 않음 | 외부 provider 호출은 transaction 밖. 통합 테스트 |
| Payment webhook·환불 | PSP 사실 반영과 복구 | `event_id` 유일 제약, owner lock, capture 금액·통화·FX 일치 검사, 환불 `COMPLETED`/`FAILED` terminal 고정 | 늦은 PENDING·중복 webhook이 완료 상태를 되돌리지 않음. 금액 불일치는 반영하지 않고 기록 | provider가 보내는 이벤트 순서 보장은 가정하지 않음. webhook 통합 테스트 |
| Settlement 원장·projection | 판매자 잔액·기간 조회 | 원장 이벤트는 xmin-safe cursor, projection은 `ledger_entry_id` 유일 제약 + 교환 법칙 합계 + `GREATEST` watermark. checksum 구간 대사 | 항목 순서가 바뀌어도 합계가 맞고, 늦게 커밋된 낮은 tx 이벤트를 건너뛰지 않음 | projection은 eventual이며 `lastEventSeq`·`lastRecordedAt`로 watermark 노출. 정산 통합 테스트 |
| Account 알림 outbox | 가입·비밀번호 재설정 메일 전송 | DB 시계 lease, 같은 계정·목적 한 행, Kafka key accountId, inbox eventId 중복 제거. token `requested_at`과 pending outbox `requested_at`으로 오래된 요청 skip, `created_at`·`expires_at`은 실제 발급 시각 기준 | 중복·replay·역전 이벤트가 최신 메일 링크를 무효화하지 않고, 지연 메일 링크도 발급 시각부터 유효 | SMTP 전달과 inbox 완료 사이 프로세스 사망 시 최소 한 번 중복 메일 window 유지. 단위·통합 테스트 |
| Audit 로그 | 운영 변경 추적 | `domain_audit_event` xmin-safe cursor, `event_id` inbox 중복 제거, aggregateId key | commit 순서대로 외부 fanout하고 중복을 한 번만 기록 | audit 소비자는 side effect 없는 기록. 통합 테스트 |
| Ad 입찰·예산·전환 | 광고 노출 과금·성과 귀속 | 예약 상태 조건부 전이, 예산 shard 조건부 차감, eventId hash 멱등, 전환은 prior click·PAID·금액 일치·last-click window 확인, reconciliation keyset | 중복·늦은 이벤트가 이중 과금하거나 잘못된 전환 가치를 추가하지 않음 | click/conversion 도착 역전은 거절 후 재시도 계약. 광고 통합 테스트 |

## 경로별 실패 시 동작

- **오래된 상품 version**: 저장소 version 조건으로 무시하고 현재 최신 문서를 유지한다.
- **모르는 schemaVersion**: 정산 원장 consumer는 ADR-0103에 따라 정지, 상품 검색 consumer는 DLQ 보존 뒤 진행한다.
- **lease 상실**: lease token 조건부 update가 0행이면 늦은 worker 결과를 버린다.
- **오래된 알림 요청**: 새 토큰을 발급하지 않고 `skipped`로 완료해 최신 요청 토큰을 유지한다.
- **read replica lag**: 기본 목록·상세·주문 가능 판정은 primary라 노출하지 않는다. 운영자가 replica routing을 명시하면 lag 허용 범위를 별도 측정한다.

## 검증 상태

- P0 분류와 경계는 [EDA 전환 배포 경계와 기준선](eda-transition-boundaries.md), [EDA 이벤트 계약 목록](eda-event-contracts.md)에 연결
- P2 설계 이벤트는 구현 전, 기존 경로의 search projection과 정산 projection domain 계약 유지

- `계약 검증`: 카테고리 outbox 단위 테스트, 알림 토큰 순서 단위 테스트, 기존 EDA·상품·알림 계약 테스트
- `추가 검증`: Docker 기반 통합 테스트는 CI 환경에서 실행하고 결과를 PR에 기록
- `설계상 제외`: read replica lag 분포·Kafka rebalance 부하·queue age 운영 실측은 이번 문서 범위 밖
