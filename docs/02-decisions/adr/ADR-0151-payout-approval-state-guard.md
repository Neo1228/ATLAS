# ADR-0151: Payout 승인 상태 guard의 계층 위치

- 상태: Accepted
- 날짜: 2026-12-08
- 관련 결정: [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md)
- 추적: [Issue #1127](https://github.com/Neo1228/ATLAS/issues/1127)

## 결정

- payout 승인 가능 상태 판정은 settlement service가 소유
- application은 plan 준비, profile 확인, outbox orchestration 담당
- controller는 HTTP binding과 response mapping 담당
- repository는 영속화만 담당
- port와 adapter 추가 0건
- 별도 state machine class 0건

## 계층

| 계층 | 책임 | 금지 |
|---|---|---|
| Controller | HTTP binding, validation, response | payout 상태 판정 |
| Application service | plan 준비, profile 확인, outbox, audit | settlement repository 직접 접근 |
| Settlement service | payout 상태, 금액, seller invariant | account, HTTP, provider network |
| Repository | SQL과 row mapping | service 판정 |

## 상태 guard

| method | 허용 상태 | 거절 상태 | 호출자 |
|---|---|---|---|
| requireApprovalCandidate | REQUESTED, APPROVED | terminal, provider active | approval commit |
| requireRequestedForDispatch | REQUESTED | APPROVED, terminal, provider active | approval preparation |
| requireApprovedForReplay | APPROVED | REQUESTED, terminal, provider active | approval replay |

## 상태 matrix

| payout state | approval candidate | requested dispatch | approved replay |
|---|---|---|---|
| REQUESTED | 허용 | 허용 | 거절 |
| APPROVED | 허용 | 거절 | 허용 |
| SENT | 거절 | 거절 | 거절 |
| UNKNOWN | 거절 | 거절 | 거절 |
| NEEDS_REVIEW | 거절 | 거절 | 거절 |
| CONFIRMED | 거절 | 거절 | 거절 |
| FAILED | 거절 | 거절 | 거절 |
| CANCELLED | 거절 | 거절 | 거절 |

## 오류 문구

| 조건 | code | 문구 |
|---|---|---|
| APPROVED without outbox | CONFLICT | Approved payout has no durable provider intent and requires operator review |
| non-REQUESTED dispatch | CONFLICT | Only a requested payout can be approved for provider dispatch |
| non-APPROVED replay | CONFLICT | Payout approval is already terminal or in provider reconciliation |
| missing payout | NOT_FOUND | Payout not found |
| missing seller | INVALID_REQUEST | Payout and Seller are required |

## Application 위임

| application method | settlement method | 후속 |
|---|---|---|
| approve preparation | requireRequestedForDispatch | profile, FX, plan |
| approval commit | requireApprovalCandidate | approve, enqueue, audit |
| approval replay | requireApprovedForReplay | replay audit |
| dispatch status | find | response mapping |

## 금지 사항

- application service의 state enum 직접 분기
- settlement service의 account module 의존
- settlement service의 HTTP DTO 의존
- application service의 settlement repository 의존
- controller의 payout domain 판정
- port interface와 application 구현의 교차 의존
- 짧은 상태 판정 class의 별도 생성

## Test matrix

| 대상 | test | 확인 |
|---|---|---|
| candidate requested | SettlementPayoutApprovalCandidateTest | 허용 |
| candidate approved | SettlementPayoutApprovalCandidateTest | 허용 |
| candidate amount | SettlementPayoutApprovalCandidateTest | 거절 |
| candidate seller | SettlementPayoutApprovalCandidateTest | 거절 |
| requested guard approved | SettlementPayoutStateGuardTest | operator review 문구 |
| requested guard terminal | SettlementPayoutStateGuardTest | 거절 |
| replay guard approved | SettlementPayoutStateGuardTest | 허용 |
| replay guard non-approved | SettlementPayoutStateGuardTest | 거절 |
| approval delegation | PayoutApprovalStateDelegationTest | settlement 호출 |
| profile skip | PayoutApprovalStateDelegationTest | profile 상호작용 0건 |
| FX skip | PayoutApprovalStateDelegationTest | provider quote 상호작용 0건 |
| replay audit skip | PayoutApprovalStateDelegationTest | audit 기록 0건 |
| approval plan | PayoutDispatchApprovalServiceTest | FX, recipient, hash |
| dispatch status | PayoutDispatchApprovalServiceTest | provider facts |
| needs review | PayoutDispatchApprovalServiceTest | limit, offset |

## Transaction 경계

| 경계 | 시작 | 끝 |
|---|---|---|
| approval preparation | provider quote 조회 전 | commit 호출 전 |
| approval commit | payout row read | audit 기록 |
| provider call | commit 이후 | worker transaction 밖 |
| outcome 반영 | provider 결과 수신 | settlement transaction |
| replay | action 조회 | replay audit |

## Rollback

- approval commit 실패 시 payout 전이와 outbox, audit를 함께 rollback
- provider 호출 실패 시 outbox 상태를 유지
- flag off 시 approval bean과 worker bean 생성 금지
- 기존 outbox row는 reconciliation 대상으로 보존

## 결과

- application payout class의 state 분기 감소
- settlement service의 payout invariant 집중
- 계층 방향 application → settlement → repository 유지
- port와 adapter 없는 기존 구조 유지
- #1127의 application state machine 제거 기준 충족

## 용어

| 용어 | 의미 |
|---|---|
| candidate | provider dispatch plan과 비교할 payout snapshot |
| requested dispatch | REQUESTED 상태의 payout |
| approved replay | APPROVED payout의 승인 재전송 |
| terminal | CONFIRMED, FAILED, CANCELLED 상태 |
| provider active | SENT, UNKNOWN, NEEDS_REVIEW 상태 |
| guard | 허용 상태와 금액·seller invariant 검사 |
| delegation | application service의 settlement method 호출 |

## 연동

| 연동 | 입력 | 출력 |
|---|---|---|
| approval preparation | payoutId, operator, idempotency key | plan, provider intent |
| approval commit | plan, recipient snapshot | approved payout |
| distribution worker | outbox record | provider result |
| outcome service | provider result | dispatch·payout transition |
| manual operator | operator evidence | payout transition |
| dispatch status | payoutId | provider facts |
| needs review | limit, offset | review page |

## 운영

| 항목 | 기준 |
|---|---|
| flag off | approval·worker bean 0건 |
| transaction failure | partial outbox 0건 |
| replay | audit 중복 0건 |
| terminal state | approve 0건 |
| stale recipient | approve 0건 |
| missing payout | NOT_FOUND |
| missing seller | INVALID_REQUEST |
| provider call | DB transaction 밖 |
| recipient log | plaintext 0건 |
| audit log | recipient email 0건 |

## 비목표

- provider network 변경
- HTTP API 변경
- DB schema 변경
- outbox table 이동
- settlement repository 공개
- application controller 분리
- 별도 approval module 생성
- 별도 state machine framework 도입
- port와 adapter 도입
- 짧은 guard class 생성

## 검증 명령

| 명령 | 목적 |
|---|---|
| `./gradlew :atlas-settlement:test --tests '*SettlementPayoutApprovalCandidateTest'` | candidate 경계 |
| `./gradlew :atlas-settlement:test --tests '*SettlementPayoutStateGuardTest'` | state guard |
| `./gradlew :atlas-application:test --tests '*PayoutApprovalStateDelegationTest'` | delegation |
| `./gradlew :atlas-application:test --tests '*PayoutDispatchApprovalServiceTest'` | plan 준비 |
| `./gradlew :atlas-application:test --tests '*PayoutDispatchApprovalCommitServiceTest'` | commit·replay |
| `./gradlew :atlas-application:checkstyleMain` | main style |
| `./gradlew :atlas-application:checkstyleTest` | test style |
| `./gradlew :atlas-settlement:check` | settlement check |

## 후속

| 후속 | 기준 |
|---|---|
| rollback metric | approval transaction 실패율 |
| stale outbox alert | oldest row age |
| recipient verifier metric | profile mismatch 수 |
| replay metric | replay 대비 신규 승인 비율 |
| provider outcome metric | UNKNOWN 비율 |
| integration test | 실제 PostgreSQL 승인 경계 |
| capacity test | approval p95와 lock wait |
| documentation | ADR-0057 ownership 링크 |
| rollback drill | flag off와 bean 부재 |
| security review | ciphertext·PII log 0건 |
| approval latency | commit p95 |
| audit retention | action partition |
| outbox visibility | pending row metric |
| operator action | audit row count |
| replay rate | replay count |
| approval success | approved count |
