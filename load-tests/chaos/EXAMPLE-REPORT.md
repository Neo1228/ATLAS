## 실제 기준선 실행 (control, 2026-12-02)

- 내용: 로컬 2-instance 스택의 실제 `control` 실행 결과
- 용도: 형식 예시, 운영 SLO 승인 값 아님
- 조건: EXP-146
- 대표값: 17:15 실행(load1 7.51/10.90, 오염 `false`)
- 17:30 재실행은 p99 계측용 재실행, load1 12 초과로 오염 표시, 대표값 아님(아래 `p99 계측 재실행`)

## 요약

| 시나리오 | 불변식 | p95 ms | p99 ms | 오류율 | 완료율 | 복구 s | fault s |
|---|---|---|---|---|---|---|---|
| control | PASS | 1,285.6 | - | 0.21% | 98.74% | 4.0 | 10.0 |

## 시나리오별

### control (17:15, 대표값)

- 구성: SKU `chaos-<timestamp>-control` (location A)
- fault: `none` 10.0s
- load1 전/후 7.51/10.90, 오염 `false`, `atlasexp` 라벨 `atlas-chaos` 1개
- HTTP 요청 실패율: 0.21%, 완료율 98.74%
- 복구 시간(해제 뒤): 4.0초
- RTO(장애 시작 뒤 첫 연속 성공): 2.0초
- p99는 이 실행에서 미계측, 빈 값

| 불변식 | 값 | 판정 |
|---|---|---|
| progress | 0 | PASS |
| oversell | 0 | PASS |
| duplicate_payment | 0 | PASS |
| reservation_converged | 0 | PASS |
| duplicate_remote | 0 | PASS |
| stuck_workflow | 0 | PASS |
| payment_effects | 0 | PASS |

- checkout: PAID 275
- attempt: CAPTURED 275
- journal: 275
- provider: capture 275, authorize 275, money effect 275

### p99 계측 재실행 (17:30, 오염 · 대표값 아님)

- load1 전/후 14.16/17.42, 오염 `true`, `atlasexp` 라벨 `atlas-chaos` 1개
- k6 exit 0, 수렴 대기 0.0s, 잔여 pending 0

| phase | sessions | completed | error rate | p95 ms | p99 ms |
|---|---|---|---|---|---|
| warmup | 60 | 60 | 0.00% | 1,249.8 | - |
| fault | 19 | 18 | 5.26% | 851.2 | - |
| recovery | 40 | 39 | 2.50% | 4,217.7 | - |
| after | 120 | 115 | 4.17% | 1,423.6 | 1,885.3 |

- 계획 세션: 240, 완료 224/235 (완료율 95.32%)
- HTTP 요청 실패율: 0.79%, dropped iterations 5
- 복구 시간(해제 뒤): 0.4초
- RTO(장애 시작 뒤 첫 연속 성공): 1.4초
- checkout: `{'PAID': 261, 'RESERVED': 13}`
- attempt: `CAPTURED` 261, 다중 capture id 0, 다중 CAPTURED 0
- journal: PAID 261, journal 1건 261, 0건 0, 2건 이상 0, 불균형 0
- workflow: `{'CLAIMED': 261, 'RESERVED': 13}`
- provider: capture 261, authorize 261, moneyEffects 261, paidCheckouts 261
