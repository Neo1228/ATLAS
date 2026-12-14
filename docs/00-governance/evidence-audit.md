# 문서 근거 / 가정 감사

- 상태: ✓ 2026-12-05 정적 감사, 검증 상태 정규화(감사 스냅숏 `0116b9fb`)
- 기준: `main` `0116b9fb` — 감사 시점 스냅숏. 이후 커밋의 문서 상태는 이 감사의 0 표기에서 제외
- 범위: Markdown 276개, 실험 143개, ADR 122개(`0116b9fb`에서 2026-12-06 `git ls-tree` 재집계). 감사 당시 274 / 140 / 127 표기는 재집계와 불일치
- 목적: 수치 / 인프라 / 가설 / 공식이 본문에 있는데도 환경, 표본, 가정, 한계가 빠진 문서를 찾아 보강

## 검증 상태

- 감사 범위 / 기준: `측정`(`main` `0116b9fb`, Markdown 276개, 실험 143개, ADR 122개, `git ls-tree` 재집계)
- 보강 결과: `측정`(`## 근거 보강` 46개 추가, 기존 수치 삭제 / 변경 0건 — 2차 정리에서 ADR-0084 authorization 마진 산식 오류 1건을 28일로 정정)
- 선별 기준: `가정`(성능 / 인프라 단어 6회 이상 휴리스틱, 의미 판정 아님)
- 실제 운영 로그, 장기 반복, 다중 호스트: `설계상 제외`(정적 스캔, 별도 과제)
- 감사 대상 외 문서: `설계상 제외`(RPS/TPS / 인프라 주장 아님)

## 1. 감사 기준

- 성능 / 용량 / 장애 / 인프라 수치가 있는데 VM/컨테이너 스펙, 버전, 표본 수, 반복 조건이 없는가
- `p50/p95/p99`, RPS/TPS, CPU/GiB, 인스턴스 수가 있는데 계산식이나 재계산 가능한 입력이 없는가
- 결정 / 가설이 있는데 반증 조건, 민감도, 대안, 한계가 없는가
- 추정값이 측정값처럼 쓰이거나, 측정값이 일반화 가능한 목표처럼 쓰이는가

## 2. 결과 요약

- 감사 스냅숏 276개 전체 정적 스캔. 성능 / 인프라 단어 6회 이상이면서 환경 / 가정 표지가 약한 문서를 우선 선별
- 1차: 46개 문서에 `## 근거 보강` 추가
- 2차: 157개 문서에 `## 검증 상태` 추가 또는 갱신. 감사 스냅숏 `0116b9fb`에서 불완료 표기 다섯 개(`미측정`, `미확인`, `미실행`, `미검증`, `미완료`)를 `git grep -o`로 집계하면 835회 / 816줄 / 208문서였고, 정리 커밋 `35a4e61d`에서 다섯 표기 모두 0이며, 기존 664개 표기는 이 집계(835회)와 불일치
- 41개 문서는 직전 용량 감사(#1012)에서 `## 용량 가정` 보유
- 나머지는 기능 / UI / 정책 / 참고 문서로 RPS/TPS/서버 스펙 주장 대상 아님
- 기존 수치 삭제 / 변경 0. 환경 / 가정 / 공식 / 한계를 덧붙이는 방식

## 3. 보강 문서

| 문서 | 빠진 것 | 보강 |
| --- | --- | --- |
| [scaling-bottleneck-map](../02-decisions/scaling-bottleneck-map.md) | 가정 / 공식 / 한계 | 병목 순서, 입력 가정, 재계산 |
| [high-load-system-design](../02-decisions/high-load-system-design.md) | 가정 / 표본 | 측정 창, 환경, 일반화 한계 |
| [ADR-0045](../02-decisions/adr/ADR-0045-connection-cost-measurement.md) | 환경 / 대안 | 연결 비용 측정 조건, 대안 |
| [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md) | 환경 / 한계 | 202/polling 계약 가정, 검증 범위 |
| [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md) | 표본 / 한계 | Sandbox n, 응답 분포, 운영 비일반화 |
| [requirements-index](../01-requirements/requirements-index.md) | SLO 입력 | Q-008 가정 / 공식 / 한계 |
| EXP-013 | 환경 / 한계 | 20분 calibration 조건 |
| EXP-014 | 공식 | ID 크기 / 인덱스 비교 재계산 |
| EXP-027 | 환경 | k6 / 스택 / 버전 / n |
| EXP-028 | 한계 | 정렬 인덱스 측정 한계 |
| EXP-030 | 한계 | CI 러너 / 캐시 / n |
| [EXP-150](../03-experiments/EXP-150-hot-sku-polling-k6-memory.md) | 가정 | k6 메모리 / VU 상한 |
| [EXP-151](../03-experiments/EXP-151-hot-sku-2k-5s-polling-gui.md) | 가정 | GUI / 호스트 부하 |
| [EXP-152](../03-experiments/EXP-152-hot-sku-resource-webhook-batch.md) | 가정 | 자원 / webhook/batch |
| [EXP-154](../03-experiments/EXP-154-webhook-jitter-and-retry-budget.md) | 표본 / 한계 | claim 200, fault retry, 기본 budget DEAD e2e 측정 |
| [EXP-043](../03-experiments/EXP-043-settlement-db-failure-atomicity.md) | 환경 / 한계 | DB 장애 / 격리 조건 |
| [EXP-045](../03-experiments/EXP-045-settlement-balance-index.md) | 환경 | 인덱스 / 데이터 규모 |
| [EXP-046](../03-experiments/EXP-046-metrics-scrape-full-scan.md) | 환경 | scrape 비용 / 주기 |
| [EXP-047](../03-experiments/EXP-047-webhook-history-scan.md) | 환경 | 이력 스캔 조건 |
| [EXP-048](../03-experiments/EXP-048-refund-retry-and-error-details.md) | 환경 | 재시도 / 오류 표본 |
| [EXP-049](../03-experiments/EXP-049-domain-consistency-batch.md) | 환경 | batch / 불변식 |
| [EXP-064](../03-experiments/EXP-064-location-fault-convergence.md) | 한계 | 장애 수렴 창 |
| [EXP-066](../03-experiments/EXP-066-db-outage-convergence.md) | 가정 | DB 정지 / 복구 가정 |
| [EXP-067](../03-experiments/EXP-067-event-consumer-contract.md) | 한계 | consumer 계약 범위 |
| [EXP-077](../03-experiments/EXP-077-payout-dispatch-provider-integration.md) | 한계 | provider 통합 한계 |
| [EXP-078](../03-experiments/EXP-078-relay-lease-length.md) | 환경 | lease 길이 / n |
| [EXP-097](../03-experiments/EXP-097-ci-observation.md) | 한계 | CI runner / image |
| [EXP-107](../03-experiments/EXP-107-balance-report-import-scale.md) | 환경 | import 규모 |
| [EXP-120](../03-experiments/EXP-120-shopping-assistant-search-and-tool-safety.md) | 가정 | 검색 / 도구 안전 가정 |
| [EXP-132](../03-experiments/EXP-132-two-jvm-payment-capture-remeasurement.md) | 환경 | 2-JVM / 공유 DB |
| [EXP-136](../03-experiments/EXP-136-payment-failover-buyer-db-stop.md) | 환경 | failover 조건 |
| [EXP-143](../03-experiments/EXP-143-kafka-real-mode-repro.md) | 환경 | Kafka real-mode |
| [ADR-0004](../02-decisions/adr/ADR-0004-jpa-and-sql-boundary.md) | 대안 / 한계 | JPA/SQL 경계 |
| [ADR-0006](../02-decisions/adr/ADR-0006-v6-clean-start.md) | 대안 | clean start 대안 |
| [ADR-0007](../02-decisions/adr/ADR-0007-uuidv7-identifiers.md) | 대안 | ID 대안 / 측정 |
| [ADR-0011](../02-decisions/adr/ADR-0011-gross-capture-settlement-ledger.md) | 한계 | 원장 정합성 한계 |
| [ADR-0015](../02-decisions/adr/ADR-0015-initial-payment-progression.md) | 대안 / 한계 | 결제 진행 |
| [ADR-0035](../02-decisions/adr/ADR-0035-verified-buyer-product-reviews.md) | 대안 | review 검증 |
| [ADR-0047](../02-decisions/adr/ADR-0047-abandoned-approval-deadline.md) | 대안 / 한계 | 승인 deadline |
| [ADR-0050](../02-decisions/adr/ADR-0050-idempotency-key-limit.md) | 대안 | key limit |
| [ADR-0056](../02-decisions/adr/ADR-0056-seller-fulfillment-identifier-gaps.md) | 대안 / 한계 | 식별자 gap |
| [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md) | 표본 / 한계 | jitter/budget, fault path |
| [ADR-0099](../02-decisions/adr/ADR-0099-location-call-bulkhead-opt-in.md) | 가정 | bulkhead 가정 |
| [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md) | 가정 | gate timeout |
| [ADR-0084](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md) | 표본 | SLO 목표 vs 측정 |
| [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md) | 가정 | multi-instance 전제 |

## 4. 공통 표기

- 측정: 같은 조건에서 실제 실행한 값
- 추정: 입력 가정과 공식으로 계산한 값
- 가정: 운영 로그 / 측정 없이 정한 값
- 근거 부재: 문서에 근거가 없고 후속 실험 필요 수치, §6 상태 중 하나로 표기
- 목표: SLO / Tier 예산이며 현재 달성 증거 아님

## 5. 한계

- 정적 스캔은 단어 기반 선별이며, 문서 의미를 완전히 대체하지 못함
- 46개 외 문서도 수치가 있을 수 있으나 RPS/TPS/인프라 주장이 아니면 감사 대상 제외
- 각 `## 근거 보강`은 기존 수치의 재측정이 아니라, 환경 / 가정 / 공식 / 한계의 명시
- 실제 운영 로그, 장기 반복, 다중 호스트 검증은 별도 과제

## 6. 검증 상태 표준

- `측정`: 실행 조건과 표본이 있는 값
- `계산`: 측정값 또는 명시 가정으로 재계산 가능한 값
- `가정`: 입력과 민감도가 명시된 값
- `설계상 제외`: 이 실험·결정의 범위가 아니며, 대체 근거 또는 영향 범위가 있는 항목
- `운영 게이트`: 외부 환경, 자격, 운영 승인이 필요하며 수용 기준과 차단 대상을 명시한 항목
- `추가 검증`: 같은 저장소에서 실행 가능한 다음 실험이 issue·EXP로 연결된 항목

위 여섯 상태 밖의 표기 단독 사용 금지; 여섯 상태 중 하나와 이유를 함께 기록; 범위 제외를 완료로 오표기 금지

## 7. 2차 상태 정리

- 감사 스냅숏 `0116b9fb`의 다섯 불완료 표기(`미측정`, `미확인`, `미실행`, `미검증`, `미완료`)는 835회 / 816줄 / 208문서. 정리 커밋 `35a4e61d`에서 다섯 표기 0
- 이후 커밋은 이 0 표기에서 제외. 2026-12-06 재감사에서 EXP-154의 `미측정`은 기본 예산 DEAD 129초 측정으로 대체
- 1차 46개 근거 보강 문서와 157개 상태 정리 문서가 일부 중복
- 상태 어휘는 §6의 여섯 가지로 제한: 측정, 계산, 가정, 설계상 제외, 운영 게이트, 추가 검증
- `설계상 제외`는 실험·결정의 경계와 잔존 근거를 함께 기록
- `운영 게이트`는 외부 자격, 승인, 환경의 차단 대상과 수용 기준을 함께 기록
- 전체 변경 파일 223개, 기존 수치 삭제·변경은 상태 문장과 ADR-0084 authorization 마진 정정 1건에 한정

## 8. 2026-12-06 비판적 재감사

| 발견 | 근거 | 처리 |
| --- | --- | --- |
| 완료율이 k6 drain을 포함한 `testRunSeconds`를 분모로 사용 | EXP-150, 149, 151의 1,180/1,298/s가 offered window와 불일치 | report를 `iterations ÷ 60초`로 변경, 다섯 실험의 분모, 산식 재계산 |
| app CPU max가 warmup, JIT와 겹친 stack을 포함 | EXP-153 `648%` vs 측정 창 `194%`, `34e53c`가 `fa40b0`과 중첩 | `k6-window.txt` 필터, 모든 replica 샘플이 있는 시각만 합산, 오염 run 제외 |
| ADR-0032가 PayPal retry와 예약 outbox를 혼합 | PayPal은 claim 1, 절반 jitter, budget 없음, 예약은 claim 200, full jitter, budget 10% | ADR-0032에 적용 범위, 정책, 측정 대상 분리 |
| 2-instance webhook p95 14.8ms가 실제 병목으로 기록 | clean 재측정 p95 2.3ms, dropped 0 | 오염 측정 폐기, clean A/B와 2,610/s 경계 기록 |
| clean 기준, 반증 조건 부재 | EXP-153이 `clean 상한`만 선언 | dropped ≤1%, 5xx 0, p95 ≤10ms, p99 ≤1s 기준 명시 |
| warmup 100/s×10s는 target rate의 5% | harness `warmup_rate=100` | `warmup.txt`로 조건 기록, JIT 잔여 위험을 한계에 명시 |
| 다수 실험이 1회 표본 | 각 EXP의 `가정`·`한계` | 반복 표본 수를 표에 명시, 2회 이상 반복은 측정 0건으로 표기 |

- 이 재감사 수정 범위: 수치 재현과 문서 산식
- 2026-12-06 EXP-153 측정으로 3,000/s 4 generator는 3,000.1/s, dropped 0, submit p95 26.0ms(clean 기준 p95 ≤10ms 미달)로 대체
- 3,000/s 3 generator는 2,921.3/s, dropped 4,075, p95 836.5ms로 비단조를 측정
- 3부하(submit, webhook, batch) 2,000/s는 submit p95 5.8ms, batch p95 8.36ms, delivery p95 923.23ms로 측정
- 남은 `측정 0건`은 3,600/s의 4 generator 경계와 3부하 반복 표본
