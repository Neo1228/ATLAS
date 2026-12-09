# ADR-0165: Idempotency-Key 계약의 공통 규칙과 endpoint별 예외

- 상태: Accepted
- 날짜: 2026-12-10
- 관련:
  - [#1232](https://github.com/Neo1228/ATLAS/issues/1232)
  - [ADR-0050](ADR-0050-idempotency-key-limit.md), [ADR-0077](ADR-0077-keep-reorder-idempotency-records.md), [ADR-0134](ADR-0134-idempotency-request-facts.md)
  - 근거: [EXP-185](../../03-experiments/EXP-185-idempotency-contract-conformance.md)

## 배경

- `Idempotency-Key`를 받는 쓰기 endpoint 40개(method+path). 키를 저장하는 테이블 23개
- 기존 결정 3건은 조각별: 길이 상한(ADR-0050), reorder 보존(ADR-0077), 비교 fact(ADR-0134)
- 같은 시나리오 행렬(R1~R7)을 12개 endpoint에 실제 PostgreSQL과 실제 JWT로 돌린 결과, 대부분 하나의 계약을 따르고 3건이 어긋남(EXP-185)
- 어긋난 3건: 계정 정지·해제가 같은 key에 다른 action을 조용히 수락, 같은 key 동시 요청의 패자가 500, key 128자 초과가 500

## 결정

### 1. key 점유를 side effect보다 앞세우고, 비교 사실을 같은 행에 기록

- 저장 table이 있는 endpoint: key를 먼저 `INSERT ... ON CONFLICT (범위) DO NOTHING`으로 점유
- 상태 변경·원장 기록: 점유 성공 뒤 같은 트랜잭션
- 점유 실패 시 기존 행의 사실을 읽어 비교. 같으면 재시도(응답만 재생, 변화 0), 다르면 `409`
- 이유: 선조회·후삽입 순서의 경쟁 구간. 계정 정지는 그 구간에서 패자의 unique 위반 → `500`(16-way 중 8건, EXP-185 R3)
- 적용: `AccountSuspensionRepository`(이번 수정). 그 밖 endpoint는 기존 `ON CONFLICT DO NOTHING`·advisory lock·row lock으로 같은 순서

### 2. 사실 불일치는 `409 CONFLICT`, draft의 `422` 미도입

- 저장된 사실과 다른 payload는 `409`와 `code=CONFLICT`
- IETF draft 2.7의 `422` 권고. 도입 비용은 새 status와 client 분기
- 측정 12개 endpoint 중 `422` 요구 0건. 모든 client가 이미 `409` 한 분기로 처리
- 대안과 버린 이유
  - `422` 신설: 이득은 wire 수준 구분, 비용은 client·문서·테스트 전면 수정. 그 구분을 쓰는 호출자 0건
  - 별도 `code`(`IDEMPOTENCY_CONFLICT`)의 전 endpoint 적용: admission은 이미 `IDEMPOTENCY_PAYLOAD_MISMATCH`(응답 `code`는 `CONFLICT`) 사용. 응답 `code` 통일 이득 미미
- 재검토 조건: client의 "재시도 가능"·"payload 오류" wire 수준 구분 요구

### 3. 동시 같은 key는 차단 후 재생(draft의 "처리 중 409" 미적용)

- 승자의 DB 잠금을 패자가 기다린 뒤 커밋된 행을 읽어 같은 응답 반환
- 측정: 16-way 같은 key의 side effect 1건, 응답 식별자 1종(12개 endpoint 전부, EXP-185 R3)
- 비용: 패자의 커넥션 점유 대기. 기본 구성(부하 차단 12, pool 10)에서 16-way 중 4건 `503 LOAD_SHED` 반감, order-refund는 16건 전부 `503`(advisory lock·provider 호출 점유 + pool 30초 대기)
- 즉시 `409`로 돌려주는 대안을 버린 이유
  - client의 재시도 루프 직접 구현 필요. 현재 client 전제는 "같은 key 재전송 = 같은 결과"
  - 반감의 주체는 idempotency 계층이 아니라 부하 차단 계층(측정: `atlas.load-shedding.high-limit=12`)
- 재검토 조건: 중복 재시도의 유의미한 비중 + pool 대기로 인한 다른 요청 반감

### 4. 실패한 첫 시도 뒤 재시도의 기본은 "실행", 실패 replay는 예외 2건

- 롤백된 실패는 key 행 부재 → 재시도 실행(측정 6 endpoint: 첫 시도 4xx, 재시도 2xx, key당 side effect 1)
- 예외 (a) 지급 요청: `FAILED` 지급 row 유지, 같은 key 재시도는 `FAILED` 그대로 replay. 새 지급은 새 key
- 예외 (b) 환불: `order_refund_request` row 유지, 같은 key 재시도는 provider 환불 **재개**(PENDING → COMPLETED, 금액 재기록 0건)
- Stripe v1("실행 시작 후 오류를 캐시해 replay")과 차이. ATLAS는 돈이 움직이지 않은 실패를 캐시하지 않는 대신 복구 경로 유지

### 5. 보존은 무기한 유지, 만료 계약 미도입

- key table 23개 중 삭제 경로는 `admission_ticket` tombstone 1개(기본 활성, `P30D`, 하한 1일). 코드와 `application.yml`이 이 보존을 "같은 key 재요청이 기존 ticket을 돌려받는 기간"으로 명시
- 나머지 22개는 만료 0건, 정리 job 0건. reorder record 보존 결정([ADR-0077](ADR-0077-keep-reorder-idempotency-records.md)) 유지
- 이유: 정리 뒤 같은 key 재사용의 이중 효과(EXP-083에서 cart 수량 5→7 중복 합산 측정). 만료 계약 없는 삭제는 정확성 상실
- 재검토 조건: [ADR-0077](ADR-0077-keep-reorder-idempotency-records.md)의 4개 조건

### 6. key 범위는 자원 범위, 운영자 감사 table만 전역

| 범위 | endpoint | 판정 |
|---|---|---|
| buyer + key | cart checkout | 재사용은 `409`, 다른 buyer의 같은 key는 독립 |
| buyer + key | hot SKU 대기열 join | 독립 |
| campaign + key | campaign 대기열 join | **buyer 미포함**. 다른 buyer가 key를 선점하면 원래 buyer가 `409`(EXP-185 R5) |
| order + key | 환불, 반납, 배송 | 다른 주문의 같은 key는 독립 |
| seller + buyer + key | reorder | 독립 |
| seller + key | 지급 요청, 지급 프로필 | 독립 |
| seller + location + sku + key | 재고 용량 조정 | 다른 SKU·location의 같은 key는 별 조정 실행 |
| payout + key | 지급 운영자 행위 9종 | 독립 |
| **전역 key** | 잔액 보고 disposition, webhook requeue 감사 | 다른 자원의 같은 key는 `409` |
| account + key | 계정 정지·해제 | 독립 |

- 전역 key 2개(운영자 감사)의 전제: 운영자 한 명이 사건마다 새 key 사용. 다른 사건의 같은 key는 `409`(측정)
- campaign join의 buyer 미포함은 알려진 결함으로 유지
  - 영향: 가용성(다른 buyer의 key 선점 시 해당 key 사용 buyer 차단). 응답 유출·중복 효과 0건(측정: `leaked=false`, ticket 1건)
  - 수정 비용: unique 제약 `(campaign_id, buyer_ref, key)` 마이그레이션 + replay 조회 경로 변경. 대기열은 핫 경로
  - 재검토 조건: 예측 가능한 key client 확인 또는 선점 `409` 관측
- key는 UUID 권고를 문서화(draft 2.2). 예측 가능한 key는 이 범위 문제를 악화

### 7. 길이 검증은 서비스에서 컬럼 폭 이하로 강제, 상한은 endpoint별 유지

- 3개 상한: 128(컬럼 폭 128인 6개 endpoint), 221(checkout 3개 진입점, [ADR-0050](ADR-0050-idempotency-key-limit.md)), 256(컬럼 256인 4개 endpoint)
- 계정 정지·해제만 검증 부재로 129자 이상이 DB 컬럼 초과 → `500`(측정). 서비스 검증 추가 → `400`
- 상한 통일 미적용: 221은 checkout 내부 suffix 여유(ADR-0050), 128은 감사·환불 컬럼 폭. 통일에는 endpoint 10개의 컬럼 확장 마이그레이션 필요, 이득은 문서 단순화뿐
- 재검토 조건: client의 endpoint별 상한 분기 요구

## 결과

- 계정 정지·해제: 같은 key 다른 action `409`, 동시 같은 key 전원 `204`, 129자 `400`(격리 구성 16/16 재생, 회귀 테스트 3건)
- 나머지 11개 endpoint: 수정 전후 값 동일(계약 위반 0건). 위 수정의 호환성 손실 0건(정상 replay 그대로)
- 문서화만 한 것: campaign join key 선점, 전역 key 2개, 상한 3종, 실패 replay 예외 2건

## 실패 경로

| 상황 | 동작 |
|---|---|
| 같은 key·같은 payload 순차 | 첫 응답 재생, side effect 1 |
| 같은 key·다른 payload | `409 CONFLICT`, side effect 0 |
| 같은 key·동시 | 승자 1건 커밋, 패자 재생. 기본 부하 차단 구성에서 일부 `503 LOAD_SHED` |
| 첫 시도 실패(롤백) | key 행 부재, 재시도 실행 |
| 첫 시도 실패(row 유지) | 지급: `FAILED` replay. 환불: provider 재개 |
| 다른 tenant 경로에 같은 key | 소유 검증 `403`, 내부 식별자 0건 |
| 상한 초과 key | `400 INVALID_REQUEST` |

## 검증

- `IdempotencyConformanceIntegrationTest`: 12개 endpoint × R1~R7 계약 단정 + `IDEM-MATRIX`/`IDEM-SCHEMA` 관측 출력
- `AccountSuspensionOperatorIntegrationTest`: 같은 key 다른 action `409`, 8-way 동시 전원 `204` + 감사 1행, 129자 `400`
- 수정 전 측정값은 [EXP-185](../../03-experiments/EXP-185-idempotency-contract-conformance.md) "결과" 절(수정 전 `204`·`500`·`500`)
