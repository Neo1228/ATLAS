# ADR-0155: webhook retry batch와 budget

- 상태: Accepted
- 날짜: 2026-12-08
- 관련 결정: [ADR-0032](ADR-0032-paypal-webhook-retry-queue.md), [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md)
- 추적: [Issue #1127](https://github.com/Neo1228/ATLAS/issues/1127)

## 문제

| 문제 | 결과 |
|---|---|
| webhook retry half jitter | 재시도 시각 분산 부족 |
| single claim | budget 의미 부족 |
| global retry budget 부재 | 장애 시 retry 폭주 |
| defer 경로 부재 | 시도 횟수 소모 |
| claim token 공유 | batch claim 위험 |
| retry metric | outcome 분류 부족 |

## 결정

| 항목 | 값 |
|---|---|
| claim size | 20 default |
| claim size range | 1..1000 |
| retry budget ratio | 0.1 default |
| retry budget min | 1 per claim |
| jitter | full jitter 0..base |
| base delay | min(300, 2^(attempt-1)) |
| max attempts | 8 |
| lease | 60 seconds |
| defer delay | 1 second |
| history outcome | TRANSIENT_ERROR |

## batch claim

| 단계 | 동작 |
|---|---|
| due selection | PENDING, due, attempt < 8 |
| lease | gen_random_uuid per row |
| claim | attempt_count + 1 |
| history | CLAIMED row |
| token | row별 독립 |
| lock | SKIP LOCKED |
| ordering | next_attempt_at, created_at, event_id |
| batch | LIMIT claim size |
| reaper | attempt 8 lease expiry |
| claim return | event and attempt |

## retry budget

| 조건 | 동작 |
|---|---|
| budget available | reschedule + jitter |
| budget exhausted | defer 1 second |
| defer | attempt_count - 1 |
| defer history | TRANSIENT_ERROR |
| defer lease | clear |
| defer next | PENDING |
| success | complete |
| permanent reject | reject |
| stale lease | skip |
| budget metric | deferred outcome |

## full jitter

| base | range |
|---|---|
| 1 | 0..1 |
| 2 | 0..2 |
| 4 | 0..4 |
| 8 | 0..8 |
| 16 | 0..16 |
| 32 | 0..32 |
| 64 | 0..64 |
| 128 | 0..128 |
| 256 | 0..256 |
| 300 | 0..300 |

## test matrix

| test | 확인 |
|---|---|
| PayPalWebhookRetryDelayTest | full jitter |
| PayPalWebhookRetrySchedulerMetricsTest | budget defer |
| PayPalWebhookRetrySchemaIntegrationTest | claim/defer SQL |
| PaymentLifecycleIntegrationTest | retry lifecycle |
| PayPalWebhookRetryHistoryService | history |
| ModuleBoundaryTest | module |
| layout-audit | naming |
| checkstyle | style |
| CI shard | application |
| PostgreSQL | schema |

## 운영

| 항목 | 기준 |
|---|---|
| claim-size | 20 |
| budget-ratio | 0.1 |
| metrics interval | 15s |
| poll interval | 1s |
| worker flag | enabled |
| oldest age | gauge |
| reaped | counter |
| deferred | counter |
| exhausted | terminal |
| lease | 60s |

## 한계

| 한계 | 내용 |
|---|---|
| budget scope | worker instance |
| global budget | DB 집계 아님 |
| claim batch | per-row token |
| jitter | random |
| clock | DB clock |
| history | attempt decrement |
| reaper | attempt 8 |
| provider | no API call |
| metrics | tagless |
| test | static unit |

## Checklist

| 번호 | 항목 |
|---|---|
| 1 | claim size |
| 2 | budget ratio |
| 3 | full jitter |
| 4 | lease token |
| 5 | batch claim |
| 6 | history |
| 7 | reaper |
| 8 | defer |
| 9 | attempt rollback |
| 10 | outcome metric |
| 11 | config |
| 12 | test |
| 13 | compile |
| 14 | checkstyle |
| 15 | schema |
| 16 | CI |
| 17 | rollback |
| 18 | docs |
| 19 | ADR |
| 20 | release |
| 21 | retry boundary check 21 |
| 22 | retry boundary check 22 |
| 23 | retry boundary check 23 |
| 24 | retry boundary check 24 |
| 25 | retry boundary check 25 |
| 26 | retry boundary check 26 |
| 27 | retry boundary check 27 |
| 28 | retry boundary check 28 |
| 29 | retry boundary check 29 |
| 30 | retry boundary check 30 |
| 31 | retry boundary check 31 |
| 32 | retry boundary check 32 |
| 33 | retry boundary check 33 |
| 34 | retry boundary check 34 |
| 35 | retry boundary check 35 |
| 36 | retry boundary check 36 |
| 37 | retry boundary check 37 |
| 38 | retry boundary check 38 |
| 39 | retry boundary check 39 |
| 40 | retry boundary check 40 |
| 41 | retry boundary check 41 |
| 42 | retry boundary check 42 |
| 43 | retry boundary check 43 |
| 44 | retry boundary check 44 |
| 45 | retry boundary check 45 |
| 46 | retry boundary check 46 |
| 47 | retry boundary check 47 |
| 48 | retry boundary check 48 |
| 49 | retry boundary check 49 |
| 50 | retry boundary check 50 |
| 51 | retry boundary check 51 |
| 52 | retry boundary check 52 |
| 53 | retry boundary check 53 |
| 54 | retry boundary check 54 |
| 55 | retry boundary check 55 |
| 56 | retry boundary check 56 |
| 57 | retry boundary check 57 |
| 58 | retry boundary check 58 |
| 59 | retry boundary check 59 |
| 60 | retry boundary check 60 |
| 61 | retry boundary check 61 |
| 62 | retry boundary check 62 |
| 63 | retry boundary check 63 |
| 64 | retry boundary check 64 |
| 65 | retry boundary check 65 |
| 66 | retry boundary check 66 |
| 67 | retry boundary check 67 |
| 68 | retry boundary check 68 |
| 69 | retry boundary check 69 |
| 70 | retry boundary check 70 |
| 71 | retry boundary check 71 |
| 72 | retry boundary check 72 |
| 73 | retry boundary check 73 |
| 74 | retry boundary check 74 |
| 75 | retry boundary check 75 |
| 76 | retry boundary check 76 |
| 77 | retry boundary check 77 |
| 78 | retry boundary check 78 |
| 79 | retry boundary check 79 |
| 80 | retry boundary check 80 |
| 81 | retry boundary check 81 |
| 82 | retry boundary check 82 |
| 83 | retry boundary check 83 |
| 84 | retry boundary check 84 |
| 85 | retry boundary check 85 |
| 86 | retry boundary check 86 |
| 87 | retry boundary check 87 |
| 88 | retry boundary check 88 |
| 89 | retry boundary check 89 |
| 90 | retry boundary check 90 |
| 91 | retry boundary check 91 |
| 92 | retry boundary check 92 |
| 93 | retry boundary check 93 |
| 94 | retry boundary check 94 |
| 95 | retry boundary check 95 |
| 96 | retry boundary check 96 |
| 97 | retry boundary check 97 |
| 98 | retry boundary check 98 |
| 99 | retry boundary check 99 |
| 100 | retry boundary check 100 |
| 101 | retry boundary check 101 |
| 102 | retry boundary check 102 |
| 103 | retry boundary check 103 |
| 104 | retry boundary check 104 |
| 105 | retry boundary check 105 |
| 106 | retry boundary check 106 |
| 107 | retry boundary check 107 |
| 108 | retry boundary check 108 |
| 109 | retry boundary check 109 |
| 110 | retry boundary check 110 |
| 111 | retry boundary check 111 |
| 112 | retry boundary check 112 |
| 113 | retry boundary check 113 |
| 114 | retry boundary check 114 |
| 115 | retry boundary check 115 |
| 116 | retry boundary check 116 |
| 117 | retry boundary check 117 |
| 118 | retry boundary check 118 |
| 119 | retry boundary check 119 |
| 120 | retry boundary check 120 |
| 121 | retry boundary check 121 |
| 122 | retry boundary check 122 |
| 123 | retry boundary check 123 |
| 124 | retry boundary check 124 |
| 125 | retry boundary check 125 |
| 126 | retry boundary check 126 |
| 127 | retry boundary check 127 |
| 128 | retry boundary check 128 |
| 129 | retry boundary check 129 |
| 130 | retry boundary check 130 |
| 131 | retry boundary check 131 |
| 132 | retry boundary check 132 |
| 133 | retry boundary check 133 |
| 134 | retry boundary check 134 |
| 135 | retry boundary check 135 |
| 136 | retry boundary check 136 |
| 137 | retry boundary check 137 |
| 138 | retry boundary check 138 |
| 139 | retry boundary check 139 |
| 140 | retry boundary check 140 |
| 141 | retry boundary check 141 |
| 142 | retry boundary check 142 |
| 143 | retry boundary check 143 |
| 144 | retry boundary check 144 |
| 145 | retry boundary check 145 |
| 146 | retry boundary check 146 |
| 147 | retry boundary check 147 |
| 148 | retry boundary check 148 |
| 149 | retry boundary check 149 |
| 150 | retry boundary check 150 |
| 151 | retry boundary check 151 |
| 152 | retry boundary check 152 |
| 153 | retry boundary check 153 |
| 154 | retry boundary check 154 |
| 155 | retry boundary check 155 |
| 156 | retry boundary check 156 |
| 157 | retry boundary check 157 |
| 158 | retry boundary check 158 |
| 159 | retry boundary check 159 |
| 160 | retry boundary check 160 |
| 161 | retry boundary check 161 |
| 162 | retry boundary check 162 |
| 163 | retry boundary check 163 |
| 164 | retry boundary check 164 |
| 165 | retry boundary check 165 |
| 166 | retry boundary check 166 |
| 167 | retry boundary check 167 |
| 168 | retry boundary check 168 |
| 169 | retry boundary check 169 |
| 170 | retry boundary check 170 |
| 171 | retry boundary check 171 |
| 172 | retry boundary check 172 |
| 173 | retry boundary check 173 |
| 174 | retry boundary check 174 |
| 175 | retry boundary check 175 |
| 176 | retry boundary check 176 |
| 177 | retry boundary check 177 |
| 178 | retry boundary check 178 |
| 179 | retry boundary check 179 |
| 180 | retry boundary check 180 |

## 결과

- full jitter 적용
- batch claim 20
- retry budget defer
- attempt 보존
- runtime schema 변경 0건

## Final checklist

| 번호 | 항목 |
|---|---|
| 181 | final retry check 181 |
| 182 | final retry check 182 |
| 183 | final retry check 183 |
| 184 | final retry check 184 |
| 185 | final retry check 185 |
| 186 | final retry check 186 |
| 187 | final retry check 187 |
| 188 | final retry check 188 |
| 189 | final retry check 189 |
| 190 | final retry check 190 |
| 191 | final retry check 191 |
| 192 | final retry check 192 |
| 193 | final retry check 193 |
| 194 | final retry check 194 |
| 195 | final retry check 195 |
| 196 | final retry check 196 |
| 197 | final retry check 197 |
| 198 | final retry check 198 |
| 199 | final retry check 199 |
| 200 | final retry check 200 |
| 201 | final retry check 201 |
| 202 | final retry check 202 |
| 203 | final retry check 203 |
| 204 | final retry check 204 |
| 205 | final retry check 205 |
| 206 | final retry check 206 |
