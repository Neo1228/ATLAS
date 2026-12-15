# EXP-034: 정상 부하·자원 효율 중심 SRE 신뢰성 검증 계획

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2.78 sessions/s`, VU `VU 미해당: plan only`, S/P `-`

**상태:** 계획 초안, 운영 목표·배포 설정은 서비스 담당자 확인 대상
**추적 이슈:** [#337](https://github.com/Neo1228/ATLAS/issues/337)

**결정:** 기존 애플리케이션, PostgreSQL, Prometheus 활용한 관측·실패 복구 검증 보완
**결정 범위:** 근거 없는 인프라 추가, 최대 처리량 목표 튜닝 배제

## 검증 상태

- 성격: 계획 문서, 새 실행 결과 0건, 인용 수치는 기존 EXP / 코드 근거
- 가용성 / 지연 SLO: `설계상 제외`(서비스 담당자 목표 부재, 임의 생성 배제)
- 운영 목표, 배포 설정, alert 임계치: `운영 게이트`(담당자 승인, 현재 승인 임계치 0, 차단 대상 paging coverage 주장)
- webhook lease 경계 다중 instance: `추가 검증`(#339)
- 부하 프로파일 대표성: `운영 게이트`(트래픽 담당자 확인 전 부하 실행 배제)

## 1. 목적과 제약

- 목표: 기록적 처리량이 아닌 의도된 정상 부하에서의 신뢰성
- 저장소 한계: 실제 운영 트래픽, 제품 SLO, 운영 DB 한계, 온콜 알림 경로 확정 불가
- 원칙: 측정된 사실과 가설의 분리, 가용성·지연 SLO 임의 생성 배제
- 고부하·로컬 스트레스 테스트: 이번 작업의 추가 실행 배제
  - EXP-033의 44.48 sessions/s = 경계 관측, 운영 목표·최대 용량 주장 아님
- 우선순위
  - 기존 저부하 측정·결정론적 통합/실패 테스트
  - 부하 실행 필수 시 트래픽 담당자 대표성 확인 + 격리 remote runner의 2.78 sessions/s 프로파일만
- 설정 변경 보류: 지속 장애 징후·하위 시스템 여유 확인 전
  - Hikari pool 크기, retry claim 수
  - lease 기간, cache 동작, scheduler 주기
- 인프라 추가 배제: Redis, broker, Alertmanager, 새 telemetry 서비스
- metrics 원칙
  - poll·scrape별 추가 SQL 배제
  - 기존 처리 경로에 저카디널리티 metrics만 추가

## 2. 근거 목록: 확인된 사실과 가설

| 영역 | 확인된 근거 | 열린 질문, 가설 | 다음 확인 |
|---|---|---|---|
| 정상 부하 checkout | EXP-033 4-vCPU, 120초, 334/334 | 운영 대표성, 5초 표본 한계 | 담당자 확인 후 저부하 재실행 |
| 높은 부하 경계 관측 | 44.48 sessions/s, 26/5,338 dropped | drop 원인, runner 경합 | 승인 질문 전 peak test 배제 |
| Hikari / DB | pending·timeout 0, pool max 10 | 운영 max, `max_connections`, DB 여유 | 배포 설정 확인, DB 한계 대조 |
| Payment recovery | poll당 10건 claim, 기존 metrics | alert, runbook, 배포 override | flag 확인, due-job 통합 테스트 |
| PayPal webhook retry | `FOR UPDATE SKIP LOCKED`, poll 1초 | counter·arrival rate 부재 | metrics 추가, 실패 시나리오 테스트 |
| Expiry worker | run/duration/changed metrics | alert, runbook, age 목표 부재 | counter 확인 후 alert 결정 |
| 계정 이메일 | commit 후 전송, 예외 기록 | outbox 부재, 장애 시 지연 | resend 테스트, 제품 요구 확인 |
| Read cache | `EXISTS` 0.064ms, 조합 0.289ms | QPS, hit ratio, freshness | 대표 프로파일 전 보류 |
| Monitoring / 운영 | Compose scrape 5초, 내부 제한 | production alert, SLO, runbook | 배포, monitoring 담당자 확인 |

- 정상 부하 상세
  - EXP-033 remote 4-vCPU runner, 부하별 120초 실행
  - 2.78 sessions/s: 334/334 완료, dropped 0, HTTP 오류 0
  - 5초 주기 Hikari 표본: active=1, pending=0, max=10, timeouts=0
  - `추가 검증`(#337): 생성 checkout 시나리오, 요청률 대표성, 5초 표본의 peak 누락, PostgreSQL CPU/lock wait/connection 여유
  - 다음 확인: 담당자 트래픽 형태 확인, 대표성 확인 시 저부하 재실행 + DB-side 지표 수집
- 높은 부하 상세
  - 44.48 sessions/s에서 계획 5,338개 중 26개 dropped(0.49%), HTTP 오류 0
  - EXP-033도 capacity ceiling 주장 아님
  - `추가 검증`(#337): drop 원인 미분리, runner 경합·짧은 표본 주기 = 교란
  - 다음 확인: 더 싼 근거 불가능 승인 질문 전 추가 peak test 배제
- Hikari / DB 상세
  - 낮은 부하 표본: pending connection·timeout 0, 해당 테스트 pool max 10
  - `운영 게이트`: 운영 Hikari max, PostgreSQL `max_connections`, 다른 client 사용량, DB 여유 확인
  - 다음 확인: 실제 배포 설정 확인, 애플리케이션 pool 총량·비애플리케이션 연결의 DB 한계 대조
- Payment recovery 상세
  - 기존 worker: poll당 최대 10건 제한 claim
  - 기존 worker metrics: run/outcome/duration, job state, oldest due age
  - 저장소 기본값 worker 활성화, 배포 override 확인 대상
  - `운영 게이트`: alert rule·운영 runbook 부재, 대응 임계치 미정; metric 부재 ≠ queue 정체
  - 다음 확인: 배포 worker flag 확인, 통제된 due-job 통합 테스트의 oldest-due/state metrics 검증
- PayPal webhook retry 상세
  - retry row의 PostgreSQL 저장; claim = `FOR UPDATE SKIP LOCKED`, poll 1회당 due row 1건 선택
  - 기본 poll interval 1초
  - `추가 검증`(#337): worker 전용 counter/duration/backlog age, 실제 arrival/service rate
  - 다음 확인: 추가 SQL 없는 저카디널리티 claim/outcome/poll metrics
  - 다음 확인: reschedule, stale lease, poll failure 테스트
  - 추가: cadence/batch 변경 전 실제 arrival rate·oldest-due age 확보
- Expiry worker 상세
  - 기존 expiry sweep: run/duration/changed metrics, batch/time budget·progress key 제한
  - `운영 게이트`: alert 임계치, 운영 runbook, 운영 backlog-age 목표
  - 다음 확인: 기존 테스트의 counter, progress 동작 확인, 담당자의 age 목표, paging 경로 결정 후 alert 결정
- 계정 이메일 상세
  - transaction commit 이후 이메일 전송, 전송 예외 기록
  - 사용자 replacement token 요청 가능성
  - `설계상 제외`: durable email outbox 부재 → commit 후 프로세스 장애 시 사용자 재요청까지 전송 지연 가능성, 전달 보장은 범위 밖
  - 허용 여부 = 제품 결정, 장애율 근거는 `운영 게이트` 확인 대상
  - 다음 확인: SMTP 실패 후 resend 테스트, outbox 검토 전 제품 담당자 확인: 전달 시간·복구 요구사항
- Read cache 상세
  - EXP-032 synthetic SQL-only `EXISTS` query 약 0.064ms, 세 query 조합 약 0.289ms
  - end-to-end cache 효과 측정 아님, 상품 availability 변경 가능성
  - `추가 검증`(#337): read QPS/key 편향, cache hit ratio
  - `추가 검증`(#337): end-to-end latency 효과, invalidation, 허용 stale-read 시간
  - 다음 확인: 대표성 있는 read-heavy 프로파일·freshness 계약 전 cache/Redis 보류
- Monitoring / 운영 상세
  - Compose: 로컬/격리 측정용 Prometheus/Grafana, capacity probe scrape interval 5초
  - 해당 설정의 management endpoint 내부 네트워크 제한
  - `운영 게이트`: 체크인 alert rule, Alertmanager routing, production scrape target
  - `운영 게이트`: SLO, runbook 담당자, backup/restore 목표, 배포 manifest
  - 로컬 Compose ≠ production monitoring 증거
  - 다음 확인: production 배포/monitoring 설정, 서비스, 온콜 담당자 확인, 검증 전 production alert coverage 주장 배제

## 3. 검증 순서

### 단계 A — 서비스 목표와 실제 설정 확정

- 선행 조건: Alert 생성·운영 준비 완료 선언 전 서비스/제품 담당자의 다음 항목 제공

1. 사용자 관점 availability·latency 목표(대상 route/workload, 측정 기간 포함)
2. webhook·email 전달 기한/복구 기대치, payment, expiry backlog-age 목표
3. PostgreSQL durable job의 RTO/RPO, backup/restore 담당자
4. 유효 배포값
   - 운영 Hikari max pool, PostgreSQL connection limit
   - scheduler replica/flag, management bind/scrape 경로
   - SMTP 설정, alert notification route

- 정보 부재 시 추측 SLO 생성 배제, 명시적 운영 준비 격차 기록

### 단계 B — 저비용 코드 정확성 및 관측

1. 주입된 `MeterRegistry` 사용한 기존 webhook retry poll 기록 항목
   - duration, poll failure, claimed count, 제한 outcome counter
   - label 허용: 고정 소수 outcome
   - label 배제: event ID, order ID
   - label 배제: exception 메시지, URL, 고객 정보
2. metric series 5개
   - `atlas.paypal.webhook.retry.runs{outcome=success|failure}`, `atlas.paypal.webhook.retry.claimed`
   - `atlas.paypal.webhook.retry.outcomes{outcome=accepted|duplicate|rescheduled|rejected|transient_failure|stale_claim|record_failure}`
   - `atlas.paypal.webhook.retry.duration`, `atlas.paypal.webhook.retry.attempt.duration`
   - 갱신 범위: 기존 poll 경로 한정
   - 배제: 주기적 SQL query 추가, label의 event/order ID, exception text
3. poll·scrape별 별도 query 추가 배제
   - 담당자의 delivery 목표상 backlog age 요구 시에만 후속 검토
   - index/query 비용 선입증
4. 테스트 항목
   - due event 없는 poll의 claim 0 관측
   - claim 수 1회 증가
   - success/duplicate, transient reschedule, permanent rejection
   - stale lease, repository poll failure의 의도 outcome 기록
   - metrics의 retry/lease 의미 불변
5. Prometheus 확인
   - 기존 내부 endpoint metrics 확인
   - management port 신규 외부 노출 부재 검증
6. worker 복구 확인: 기존 통합 테스트 환경의 제한된 repository/process interruption
   - idempotency·lease ownership 유지
   - 테스트용 claim 크기·주기 증가 배제

### 단계 C — 필요할 때만 대표 정상 부하 검증

- 격리 remote runner 한정
  - 트래픽 담당자 대표성 확인 시에만 2.78 sessions/s 프로파일
- 기존 120초 프로파일 = smoke/regression check, SLO·용량 보장 아님
  - 결과 변동 큼·코드 변경 end-to-end 확인 필요 시에만 반복
- 동시 수집 지표
  - HTTP errors/drops/latency, Hikari active/pending/max/timeouts
  - PostgreSQL connections/CPU/locks
  - worker outcomes·oldest-due metrics, Prometheus scrape health
- 추가 기록: runner CPU/memory·scrape window, 표본 누락의 여유 오해 방지
- 중단 조건: 로컬 자원 사용의 예상 밖 증가
- 로컬 Docker 부하 생성 불필요

### 단계 D — 실패 복구 및 운영 임계치

1. Webhook
   - transient failure reschedule, stale lease의 다른 worker claim: `추가 검증`(#339)
   - restart 후 durable row 유지, business effect 중복 0
2. Payment recovery/expiry: 제한 실패 이후 retry/progress 검증, 기존 metrics 결과 반영 확인
3. Email
   - SMTP 실패 시 commit 계정 상태 rollback 부재, 사용자 resend 동작 확인
   - 사용자 복구 경로 문서화
4. Alert rule: 담당자 목표·notification route 결정 후 도입
   - 검토 후보: 지속 pool pending/timeout, worker poll failure
   - 검토 후보: due-backlog age, Prometheus target down, expiry run failure
   - 현재 승인 임계치 0

### 추가 검증: webhook lease 만료 경계

**후속 검증:** [#339](https://github.com/Neo1228/ATLAS/issues/339)

- `PayPalWebhookRetryRepository`: 최대 8회 시도, 60초 lease, claim 시 시도 횟수 증가
- `PayPalWebhookRetryScheduler`: `processVerified` 동기 실행, 처리 중 lease 갱신 부재
- 경계 위험: 처리 시간 > lease 시 다른 instance의 동일 이벤트 재claim 가능; 만료된 8번째 lease의 `EXHAUSTED` 전환(원 worker 종료 전)
- 근거 수준: 코드 확인 가능성, 실측 장애 아님

- `PaymentServiceImpl` capture 반영
  - event ID 기반 중복 적용 차단
  - `PayPalWebhookService`의 transaction 이후 order/checkout reconciliation 실행
  - 후속 동작 재실행 안전성 별도 검증 대상
- 기존 통합 테스트
  - 만료 lease 재claim, stale owner 차단, 8회 시도 소진
  - 처리 중 handler의 lease 경계 초과 다중 instance 시나리오: `추가 검증`(#339)
- `atlas.paypal.webhook.retry.duration`: claim query 포함 전체 poll 시간 = lease 사용 구간의 보수적 상한
- `atlas.paypal.webhook.retry.attempt.duration`
  - claim 결과 수신 후 outcome 기록까지 처리 시간
  - claim query 시간 제외 → 실제 lease 시간보다 짧을 가능성
- 비교 방법: 두 지표 + `atlas.paypal.webhook.retry.claimed`로 60초 경계 위험 확인
- 현재 한계
  - `EXHAUSTED` 건수·queue age = worker metrics 부재
  - claim 0 ≠ exhausted row 부재
- 결정론적 통합 테스트: 60초 sleep·부하 테스트 대신 lease timestamp 통제
  - Worker A 처리 hold, lease 만료 후 Worker B claim
  - 확인 항목: capture/reconciliation 멱등성, stale owner 차단
  - 확인 항목: 시도 횟수, 최종 상태
- 대표 정상 조건의 poll 시간·60초 lease 여유 확인
  - 안전 margin 측정 전 lease 연장·renewal 추가 배제
  - 초과 관측 시 multi-instance 실패 의미 포함 bounded timeout·lease renewal 비교

## 4. 인프라 및 튜닝을 위한 명시적 결정 기준

- **Hikari 증가**
  - 조건: 지속 pending connection/timeout 또는 설정 한도 근접 active connection
  - 조건: 측정 PostgreSQL 여유의 전체 connection 증가 감당
- **Cache**
  - 조건: 대표 read workload의 hot-key/query 병목 확인
  - 조건: end-to-end A/B test의 합의 SLI 유의미 개선
  - 조건: memory budget·freshness/invalidation 수용
  - SQL microbenchmark 단독 통과 불가
- **Queue/broker/outbox**
  - 조건: 전달 기한 또는 측정 durable backlog의 기존 PostgreSQL worker/resend 복구 경로 미충족
  - 선계량: event rate, oldest-age 분포, retention
  - 선계량: 실패 모드, 운영 비용
- **새 alerting service**
  - 조건: SLO 임계치, routing, acknowledgement 기대치, 운영 담당자 확정
  - Alert route 없는 Prometheus metric 단독 = paging coverage 아님

## 5. 완료 조건

- Webhook metrics·결정론적 실패 테스트 구현
- 정상 부하 프로파일 대표성 확인 또는 `운영 게이트` 표시
- 실제 배포/monitoring 담당 공백 기록
- 각 용량·인프라 변경의 측정 가능 trigger 보유
- 주장 배제: 누락 담당자/설정 근거 없는 SLO, production readiness, 최대 용량, production alert coverage
