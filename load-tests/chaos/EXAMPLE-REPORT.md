# 예시 리포트 (합성 입력)

**측정값 아님**

- 내용: `load-tests/chaos/matrix.py`가 만드는 `report.md`의 형식 예시
- 수치: 손으로 넣은 합성 값, 실제 실행 결과 아님
- 실제 결과 위치: `~/.cache/atlas-chaos/results/<timestamp>-<mode>/report.md`

## 요약

| 시나리오 | 불변식 | p95 ms | p99 ms | 오류율 | 완료율 | 복구 s | fault s |
|---|---|---|---|---|---|---|---|
| control | PASS | 118.0 | 240.0 | 0.00% | 100.00% | 1.2 | 10.0 |
| db-stop | PASS | 131.0 | 260.0 | 0.83% | 94.10% | 8.4 | 10.3 |
| redis-stop | PASS | 126.0 | 251.0 | 0.00% | 99.80% | 0.0 | 10.1 |
| paypal-timeout | PASS | 129.0 | 271.0 | 0.41% | 96.70% | 2.1 | 14.2 |
| rolling-restart | PASS | 135.0 | 288.0 | 1.20% | 91.30% | 0.0 | 63.8 |

## 시나리오별

### db-stop

- 구성: SKU `chaos-<timestamp>-db-stop` (location B)
- fault: `db-stop` 10.3s
- k6 exit 0, 수렴 대기 12.0s, 잔여 pending 0
- load1 전/후 4.20/5.10, 오염 False

| phase | sessions | completed | error rate | p95 ms | p99 ms |
|---|---|---|---|---|---|
| warmup | 40 | 40 | 0.00% | 112.0 | 201.0 |
| fault | 21 | 12 | 42.86% | 130.0 | 250.0 |
| recovery | 39 | 39 | 0.00% | 128.0 | 255.0 |
| after | 40 | 40 | 0.00% | 131.0 | 260.0 |

- 계획 세션: 140, 완료 131/140 (완료율 93.57%)
- HTTP 요청 실패율: 0.83%, dropped iterations 7
- 복구 시간(해제 뒤): 8.4초
- RTO(장애 시작 뒤 첫 연속 성공): 17.1초

| 불변식 | 값 | 판정 |
|---|---|---|
| oversell | 0 | PASS |
| duplicate_payment | 0 | PASS |
| reservation_converged | 0 | PASS |
| duplicate_remote | 0 | PASS |
| stuck_workflow | 0 | PASS |
| payment_effects | 0 | PASS |

- checkout: `{'PAID': 131, 'CANCELLED': 0, 'FAILED': 9}`
- attempt: 다중 capture id 0, 다중 CAPTURED 0
- journal: PAID 131, journal 1건 131, 0건 0, 2건 이상 0, 불균형 0
- workflow: `{'CLAIMED': 131, 'RESERVED': 9}`
- provider: capture 131, authorize 131, moneyEffects 131, paidCheckouts 131
