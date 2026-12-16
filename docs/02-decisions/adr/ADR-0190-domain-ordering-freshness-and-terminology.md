# ADR-0190: 도메인별 처리 순서·조회 최신성 계약과 한국어 용어 표기

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [ADR-0124](ADR-0124-hot-sku-admission-queue-and-waiting-ux.md), [ADR-0168](ADR-0168-catalog-search-read-model-event-sync.md), [ADR-0187](ADR-0187-eda-event-contract-dlq-replay-and-owner-reads.md), [ADR-0188](ADR-0188-eda-polling-ordering-dlq-retry-and-schema-contracts.md), [ADR-0189](ADR-0189-scale-out-lifecycle-and-lease-durability.md), [도메인별 처리 순서와 조회 최신성](../domain-ordering-and-freshness.md), [EXP-211](../../03-experiments/EXP-211-domain-ordering-and-terminology-correction.md)
- 관련 결정: [D-283](../00-governance/decision-log.md)
- 외부 자료: REF-173, REF-174

## 문제 정의

- `hot SKU`는 국내 이커머스·기술 블로그에서 관습적으로 쓰는 표기로 확인되지 않았다. 국내 사례는 "이벤트 또는 인기 있는 상품"과 "대기열"로 설명하고, 엔지니어링에서는 트래픽 집중 대상을 "핫스팟"으로 부른다(REF-173, REF-174).
- 도메인별 처리 순서와 조회 최신성 계약이 ADR과 실험에 흩어져 있었다. 장애 내구성은 있어도 다음 경우 오래된 데이터나 잘못된 사용자 상태가 노출될 수 있었다.
  - 상품 카테고리 변경은 목록 projection만 갱신하고 검색 read model outbox를 기록하지 않아 primaryCategoryId가 낡았다.
  - 상품 변경 consumer가 모르는 schemaVersion을 만나면 예외로 같은 batch를 영원히 되감아, 뒤의 정상 상품 변경까지 막혔다.
  - scale-out 보강에서 공개 상품 목록·상세까지 read replica 기본 routing에 넣었지만, replica lag 중 오래된 상태·가격을 보여 줄 수 있었다.
  - 알림 이벤트가 중복·DLQ replay로 늦게 도착하면 더 새로운 요청 뒤에 새 action token을 발급해 최신 메일 링크를 끊을 수 있었다.
- 문서 보정이 "무엇을 고쳤다"만 남기고 개선 전·후 상태와 측정 근거를 빠뜨린 경우가 있었다.

## 개선 전후

| 대상 | 개선 전 | 개선 후 | 증거 |
|---|---|---|---|
| 문서 용어 | 34개 문서 68줄에 `hot SKU`/`핫 SKU` 표기 | 문서 산문 사용 0줄. 문제 정의·결정·검증 기록 8줄에 이전 표기를 설명으로만 남김 | EXP-211 검색 건수 |
| 상품 카테고리 변경 | `outbox 행 0`, 검색 read model의 category stale | 같은 transaction에서 outbox 1행 기록 | 실패 테스트 1 → 통과 |
| 상품 변경 consumer schema | 모르는 schemaVersion에서 예외→batch 되감기→partition 정지 | DLQ 보존 뒤 뒤의 정상 이벤트 계속 반영 | 통합 테스트 추가 |
| 공개 상품 read replica routing | 기본 routed transaction 3개(`searchProducts`, `listProductsPage`, `findProduct`) | 검색 1개만 기본 routing. 목록·상세는 primary | 설정 diff, ADR-0189 정정 |
| 알림 action token 순서 | 오래된 이벤트가 늦게 와도 새 토큰을 발급해 최신 링크를 무효화 | `requestedAt` 기준 생성 시각과 최신 토큰 비교, 오래된 요청은 `skipped` | 단위 테스트 2건 통과, 통합 테스트 추가 |

## 결정

1. **문서 용어**
   - 문서 산문의 `hot SKU`/`핫 SKU`는 `인기 상품`으로 쓴다. 정의는 [용어 표기 기준](../00-governance/terminology.md)에 둔다.
   - 코드 식별자·API 필드·migration column·파일명의 `hotSku`, `hot-sku`, `HotSku*`는 외부 계약과 링크 호환성을 위해 유지한다. 코드 문자열·API 필드까지 바꾸는 별도 API versioning은 이번 범위 밖이다.
2. **조회 최신성 등급을 경로별로 고정**
   - 강한 일관성: 주문·결제·재고·권한·상세 가능 판정과 쓰기 직후 응답은 primary DB transaction에서 읽는다.
   - version-gated eventual: 상품 검색 read model은 product version이 더 클 때만 반영한다. 상품 카테고리 변경도 같은 outbox 계약을 탄다.
   - xmin-safe ordered log: 예약 workflow·정산 원장·감사 로그는 `(tx_id, event_seq)`와 `pg_snapshot_xmin`으로 commit 안전 horizon을 지킨다.
   - lease/fencing: worker lease·claim은 DB 시계와 fencing 조건부 update를 쓰고, 늦은 worker 쓰기는 무시한다.
   - inbox·idempotency: Kafka 소비 효과는 eventId·ledger id·aggregate version·workflowId:version 같은 멱등 키로 중복을 흡수한다.
3. **이벤트 처리 순서와 실패 경계**
   - 같은 aggregate의 이벤트는 Kafka key와 aggregate version 또는 xmin-safe cursor 중 하나로 순서를 보장한다.
   - 해석할 수 없는 schemaVersion·malformed 레코드는 partition 전체를 영원히 막지 않는다. payload 계약상 소비자가 정지해야 하는 경우(정산 원장 unknown version)는 ADR-0103에 따라 정지하고, 상품 검색 consumer처럼 계속 진행할 수 있는 경로는 DLQ로 보존한 뒤 다음 레코드를 처리한다.
   - 알림처럼 이벤트 body에 토큰을 넣지 않는 경로는 요청 순서 판별용 `requested_at`과 실제 토큰 발급 시각(`created_at`·`expires_at`)을 분리한다. 순서 비교는 발급된 토큰과 pending outbox 행의 `requested_at`을 합쳐 판단해 더 새로운 요청이 대기 중일 때도 오래된 요청을 skip하고, 지연 전달된 요청의 링크 만료는 실제 발급 시각부터 계산한다.
4. **read replica 기본 routing 제한**
   - 공개 목록·상세는 가격·판매 상태·노출 여부가 사용자 행동에 바로 영향을 주므로 기본 primary를 유지한다. replica를 쓰려면 `routed-transactions`에 명시적으로 추가하고 lag 허용 정책을 문서화한다.
   - 검색 read cache/read model은 version·TTL로 stale 범위를 계량하며 주문 가능 판정과 분리한다.
5. **기록 형식**
   - 모든 변경 문서·PR은 [변경 증거 기록 기준](../00-governance/change-evidence-standard.md)에 따라 문제 정의, 개선 전, 변경, 개선 후, 검증, 한계를 남긴다.

## 도메인별 계약

상세 표와 각 경로의 실패 시 동작은 [도메인별 처리 순서와 조회 최신성](../domain-ordering-and-freshness.md)에 둔다.

## 후속 정정: 지연 비밀번호 재설정 메일 링크

- **문제**: 초기 구현은 요청 순서 판별을 위해 `requestedAt`을 토큰 `created_at`·`expires_at`에 그대로 사용했다. outbox backlog이 비밀번호 재설정 lifetime(30분)을 넘기면 첫 전달 시점에 이미 만료된 링크를 보내면서 `sent`로 기록했다.
- **개선 전**: `expires_at = requestedAt + 30m`; 31분 지연 전달 시 `sent` 후 링크 검증 실패.
- **개선 후**: `account_action_token.requested_at`을 요청 순서 판별에만 쓰고, `created_at`·`expires_at`은 실제 발급 시각(`clock.instant()`) 기준으로 기록한다. 기존 토큰은 `requested_at`이 null이므로 조회에서 `created_at`으로 fallback한다. 대량 UPDATE·SET NOT NULL migration을 피해 잠금 시간을 늘리지 않는다.
- **검증**: `ActionTokenIssuerTest`에 31분 지연 요청의 `requested_at`·`issuedAt`·`expiresAt` 분리 검증 추가, `AccountNotificationOutboxIntegrationTest`에 31분 backlog 뒤 메일 링크로 `resetPassword` 성공 시나리오 추가. 로컬 Docker(Colima)에서 통합 테스트 포함 전부 통과(`delayedPasswordResetEmailLinkStillResetsPassword`, `staleNotificationEventDoesNotReplaceNewerActionToken`).
- **한계**: 지연 전달 중 새 요청이 끼어들면 오래된 요청은 skip된다. 이는 최신 링크 보호를 위한 의도된 동작이다.

## 검증과 한계

- 카테고리 outbox 회귀 테스트는 변경 전 실패(`WantedButNotInvoked`)에서 변경 후 통과를 확인했다.
- 알림 토큰 순서 단위 테스트 2건과 기존 `ProductCategoryProductServiceTest`, `ActionTokenIssuerTest`가 통과했다.
- 로컬 실행: 알림 통합 테스트 `AccountNotificationOutboxIntegrationTest`는 Colima 통과, 상품 consumer 통합 테스트는 로컬 미실행이며 PR CI 통과
- read replica lag 실측, Kafka rebalance 부하 실험, queue age 운영 분포는 이번 변경의 측정 대상이 아니다.
- 문서 검색 건수는 산문 기준이며 코드 식별자·파일명·API 필드에는 기존 `hotSku` 표기가 남는다.
