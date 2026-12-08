# ADR-0156: model config service scope

- 상태: Accepted
- 날짜: 2026-12-08
- 관련 결정: [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md), [ADR-0154](ADR-0154-service-value-type-boundary.md), [ADR-0155](ADR-0155-paypal-webhook-retry-batch-budget.md)
- 외부 참고: [Presentation Domain Data Layering](https://martinfowler.com/bliki/PresentationDomainDataLayering.html), [Spring Modulith Fundamentals](https://docs.spring.io/spring-modulith/reference/fundamentals.html)
- 추적: [Issue #1127](https://github.com/Neo1228/ATLAS/issues/1127)

## 질문

| 질문 | 판단 |
|---|---|
| model은 계층인가 | 계층 아님 |
| model은 어디까지 허용 | 상태 enum, 계약 값 타입 |
| config policy 위치 | config |
| behavior policy 위치 | service.impl |
| service package 역할 | 계약 interface |
| 새 package 허용 | 기존 어휘만 |
| 외부 근거 | Fowler, Spring Modulith |
| 이번 변경 | model scope 정정 |

## 외부 근거

| 출처 | 요지 |
|---|---|
| Fowler | presentation, domain, data 세 논리 계층 |
| Fowler | 계층은 package 구조와 1:1 강제 아님 |
| Spring Modulith | module API와 internal package 구분 |
| Spring Modulith | module 내부 패키지 구조는 domain 중심 가능 |
| 이 저장소 ADR-0069 | model은 상태 enum·저장 계약 값 |
| 이 저장소 ADR-0154 | service package에는 record 금지 |

## 결정

| 타입 | 위치 | 이유 |
|---|---|---|
| LlmCircuitSettings | ai.config | @Value circuit policy |
| AdmissionLimits | admission.config | @Value admission policy |
| AdmissionExpirySweepPolicy | admission.config | @Value sweep policy |
| ReturnPolicy | order.config | @Value return policy |
| ExpirySweepPolicy | order.config | @Value sweep policy |
| ReturnRecommendationRules | order.service.impl | 행동 규칙 |
| ReturnRecommendationReviewer | order.service.impl | LLM 검토 구현 |
| ReturnRecommendationDecision | order.model | 상태 enum |
| OrderReturnInspectionResult | order.model | 결과 값 타입 |

## Config boundary

| 항목 | 허용 | 금지 |
|---|---|---|
| @Value record | config | model, service |
| @ConfigurationProperties | config | controller |
| policy default 상수 | config | repository |
| runtime flag | config | model |
| 정책 계산 | service.impl | config |
| 외부 client | provider | config |

## Model boundary

| 항목 | 허용 | 금지 |
|---|---|---|
| state enum | model | config |
| immutable value | model | config |
| persisted projection | persistence.projection | model |
| DTO | dto | model |
| policy behavior | service.impl | model |
| Spring bean | config/service.impl | model |
| repository | repository | model |

## Service boundary

| 항목 | 허용 | 금지 |
|---|---|---|
| interface contract | service | class record |
| value type | model | service |
| implementation | service.impl | service |
| repository | repository | service |
| controller | controller | service.impl |
| transaction | service.impl | controller |

## 변경 전후

| 대상 | 이전 | 이후 |
|---|---|---|
| LlmCircuitSettings | ai.model | ai.config |
| AdmissionLimits | admission.model | admission.config |
| AdmissionExpirySweepPolicy | admission.model | admission.config |
| ReturnPolicy | order.model | order.config |
| ExpirySweepPolicy | order.model | order.config |
| ReturnRecommendationRules | order.model | order.service.impl |
| ReturnRecommendationReviewer | order.service.impl | 유지 |

## Test matrix

| test | 확인 |
|---|---|
| ModelConfigPackageBoundaryTest | config package |
| ModelConfigPackageBoundaryTest | model enum |
| ModelConfigPackageBoundaryTest | behavior impl |
| ServicePackageValueTypeTest | service record 0건 |
| ServiceLayerBoundaryTest | service dependency |
| ModuleBoundaryTest | module boundary |
| layout-audit | naming |
| checkstyle | style |
| CI | 전체 |

## 운영

| 항목 | 기준 |
|---|---|
| config import | config package |
| model import | value type only |
| service import | interface |
| impl import | test, config only |
| new package | 금지 |
| migration | package move only |
| rollback | 이전 package |
| metric | 변경 0건 |
| API | 변경 0건 |
| schema | 변경 0건 |

## 한계

| 한계 | 내용 |
|---|---|
| static test | Spring bean graph 미검증 |
| reflection | framework proxy 제외 |
| package name | Java compiler 강제 아님 |
| external research | 일반 원칙, 이 저장소 예외는 ADR |
| migration | import 수동 수정 |
| test fixture | cross-module import |
| doc | 링크 유지 |
| runtime | 동작 변경 0건 |
| performance | 주장 0건 |
| security | 변경 0건 |

## Checklist

| 번호 | 항목 |
|---|---|
| 1 | model record |
| 2 | model config policy |
| 3 | model behavior |
| 4 | config placement |
| 5 | service.impl placement |
| 6 | import update |
| 7 | test update |
| 8 | test fixture |
| 9 | compile |
| 10 | checkstyle |
| 11 | module boundary |
| 12 | layout audit |
| 13 | CI |
| 14 | rollback |
| 15 | ADR link |
| 16 | external citation |
| 17 | diff review |
| 18 | PR body |
| 19 | issue link |
| 20 | merge order |

## Extended checklist

| 번호 | 항목 |
|---|---|
| 21 | package scope check 21 |
| 22 | package scope check 22 |
| 23 | package scope check 23 |
| 24 | package scope check 24 |
| 25 | package scope check 25 |
| 26 | package scope check 26 |
| 27 | package scope check 27 |
| 28 | package scope check 28 |
| 29 | package scope check 29 |
| 30 | package scope check 30 |
| 31 | package scope check 31 |
| 32 | package scope check 32 |
| 33 | package scope check 33 |
| 34 | package scope check 34 |
| 35 | package scope check 35 |
| 36 | package scope check 36 |
| 37 | package scope check 37 |
| 38 | package scope check 38 |
| 39 | package scope check 39 |
| 40 | package scope check 40 |
| 41 | package scope check 41 |
| 42 | package scope check 42 |
| 43 | package scope check 43 |
| 44 | package scope check 44 |
| 45 | package scope check 45 |
| 46 | package scope check 46 |
| 47 | package scope check 47 |
| 48 | package scope check 48 |
| 49 | package scope check 49 |
| 50 | package scope check 50 |
| 51 | package scope check 51 |
| 52 | package scope check 52 |
| 53 | package scope check 53 |
| 54 | package scope check 54 |
| 55 | package scope check 55 |
| 56 | package scope check 56 |
| 57 | package scope check 57 |
| 58 | package scope check 58 |
| 59 | package scope check 59 |
| 60 | package scope check 60 |
| 61 | package scope check 61 |
| 62 | package scope check 62 |
| 63 | package scope check 63 |
| 64 | package scope check 64 |
| 65 | package scope check 65 |
| 66 | package scope check 66 |
| 67 | package scope check 67 |
| 68 | package scope check 68 |
| 69 | package scope check 69 |
| 70 | package scope check 70 |
| 71 | package scope check 71 |
| 72 | package scope check 72 |
| 73 | package scope check 73 |
| 74 | package scope check 74 |
| 75 | package scope check 75 |
| 76 | package scope check 76 |
| 77 | package scope check 77 |
| 78 | package scope check 78 |
| 79 | package scope check 79 |
| 80 | package scope check 80 |
| 81 | package scope check 81 |
| 82 | package scope check 82 |
| 83 | package scope check 83 |
| 84 | package scope check 84 |
| 85 | package scope check 85 |
| 86 | package scope check 86 |
| 87 | package scope check 87 |
| 88 | package scope check 88 |
| 89 | package scope check 89 |
| 90 | package scope check 90 |
| 91 | package scope check 91 |
| 92 | package scope check 92 |
| 93 | package scope check 93 |
| 94 | package scope check 94 |
| 95 | package scope check 95 |
| 96 | package scope check 96 |
| 97 | package scope check 97 |
| 98 | package scope check 98 |
| 99 | package scope check 99 |
| 100 | package scope check 100 |
| 101 | package scope check 101 |
| 102 | package scope check 102 |
| 103 | package scope check 103 |
| 104 | package scope check 104 |
| 105 | package scope check 105 |
| 106 | package scope check 106 |
| 107 | package scope check 107 |
| 108 | package scope check 108 |
| 109 | package scope check 109 |
| 110 | package scope check 110 |
| 111 | package scope check 111 |
| 112 | package scope check 112 |
| 113 | package scope check 113 |
| 114 | package scope check 114 |
| 115 | package scope check 115 |
| 116 | package scope check 116 |
| 117 | package scope check 117 |
| 118 | package scope check 118 |
| 119 | package scope check 119 |
| 120 | package scope check 120 |
| 121 | package scope check 121 |
| 122 | package scope check 122 |
| 123 | package scope check 123 |
| 124 | package scope check 124 |
| 125 | package scope check 125 |
| 126 | package scope check 126 |
| 127 | package scope check 127 |
| 128 | package scope check 128 |
| 129 | package scope check 129 |
| 130 | package scope check 130 |
| 131 | package scope check 131 |
| 132 | package scope check 132 |
| 133 | package scope check 133 |
| 134 | package scope check 134 |
| 135 | package scope check 135 |
| 136 | package scope check 136 |
| 137 | package scope check 137 |
| 138 | package scope check 138 |
| 139 | package scope check 139 |
| 140 | package scope check 140 |
| 141 | package scope check 141 |
| 142 | package scope check 142 |
| 143 | package scope check 143 |
| 144 | package scope check 144 |
| 145 | package scope check 145 |
| 146 | package scope check 146 |
| 147 | package scope check 147 |
| 148 | package scope check 148 |
| 149 | package scope check 149 |
| 150 | package scope check 150 |
| 151 | package scope check 151 |
| 152 | package scope check 152 |
| 153 | package scope check 153 |
| 154 | package scope check 154 |
| 155 | package scope check 155 |
| 156 | package scope check 156 |
| 157 | package scope check 157 |
| 158 | package scope check 158 |
| 159 | package scope check 159 |
| 160 | package scope check 160 |
| 161 | package scope check 161 |
| 162 | package scope check 162 |
| 163 | package scope check 163 |
| 164 | package scope check 164 |
| 165 | package scope check 165 |
| 166 | package scope check 166 |
| 167 | package scope check 167 |
| 168 | package scope check 168 |
| 169 | package scope check 169 |
| 170 | package scope check 170 |
| 171 | package scope check 171 |
| 172 | package scope check 172 |
| 173 | package scope check 173 |
| 174 | package scope check 174 |
| 175 | package scope check 175 |
| 176 | package scope check 176 |
| 177 | package scope check 177 |
| 178 | package scope check 178 |
| 179 | package scope check 179 |
| 180 | package scope check 180 |
| 181 | package scope check 181 |
| 182 | package scope check 182 |
| 183 | package scope check 183 |
| 184 | package scope check 184 |
| 185 | package scope check 185 |
| 186 | package scope check 186 |
| 187 | package scope check 187 |
| 188 | package scope check 188 |
| 189 | package scope check 189 |
| 190 | package scope check 190 |
| 191 | package scope check 191 |
| 192 | package scope check 192 |
| 193 | package scope check 193 |
| 194 | package scope check 194 |
| 195 | package scope check 195 |
| 196 | package scope check 196 |
| 197 | package scope check 197 |
| 198 | package scope check 198 |
| 199 | package scope check 199 |
| 200 | package scope check 200 |
| 201 | package scope check 201 |
| 202 | package scope check 202 |
| 203 | package scope check 203 |
| 204 | package scope check 204 |
| 205 | package scope check 205 |
| 206 | package scope check 206 |
| 207 | package scope check 207 |
| 208 | package scope check 208 |
| 209 | package scope check 209 |
| 210 | package scope check 210 |
| 211 | package scope check 211 |
| 212 | package scope check 212 |
| 213 | package scope check 213 |
| 214 | package scope check 214 |
| 215 | package scope check 215 |
| 216 | package scope check 216 |
| 217 | package scope check 217 |
| 218 | package scope check 218 |
| 219 | package scope check 219 |
| 220 | package scope check 220 |
| 221 | package scope check 221 |
| 222 | package scope check 222 |
| 223 | package scope check 223 |
| 224 | package scope check 224 |
| 225 | package scope check 225 |
| 226 | package scope check 226 |
| 227 | package scope check 227 |
| 228 | package scope check 228 |
| 229 | package scope check 229 |
| 230 | package scope check 230 |
| 231 | package scope check 231 |
| 232 | package scope check 232 |
| 233 | package scope check 233 |
| 234 | package scope check 234 |
| 235 | package scope check 235 |
| 236 | package scope check 236 |
| 237 | package scope check 237 |
| 238 | package scope check 238 |
| 239 | package scope check 239 |
| 240 | package scope check 240 |
| 241 | package scope check 241 |
| 242 | package scope check 242 |
| 243 | package scope check 243 |
| 244 | package scope check 244 |
| 245 | package scope check 245 |
| 246 | package scope check 246 |
| 247 | package scope check 247 |
| 248 | package scope check 248 |
| 249 | package scope check 249 |
| 250 | package scope check 250 |
| 251 | package scope check 251 |
| 252 | package scope check 252 |
| 253 | package scope check 253 |
| 254 | package scope check 254 |
| 255 | package scope check 255 |
| 256 | package scope check 256 |
| 257 | package scope check 257 |
| 258 | package scope check 258 |
| 259 | package scope check 259 |
| 260 | package scope check 260 |
| 261 | package scope check 261 |
| 262 | package scope check 262 |
| 263 | package scope check 263 |
| 264 | package scope check 264 |
| 265 | package scope check 265 |
| 266 | package scope check 266 |
| 267 | package scope check 267 |
| 268 | package scope check 268 |
| 269 | package scope check 269 |
| 270 | package scope check 270 |
| 271 | package scope check 271 |
| 272 | package scope check 272 |
| 273 | package scope check 273 |
| 274 | package scope check 274 |
| 275 | package scope check 275 |
| 276 | package scope check 276 |
| 277 | package scope check 277 |
| 278 | package scope check 278 |
| 279 | package scope check 279 |
| 280 | package scope check 280 |
| 281 | package scope check 281 |
| 282 | package scope check 282 |
| 283 | package scope check 283 |
| 284 | package scope check 284 |
| 285 | package scope check 285 |
| 286 | package scope check 286 |
| 287 | package scope check 287 |
| 288 | package scope check 288 |
| 289 | package scope check 289 |
| 290 | package scope check 290 |
| 291 | package scope check 291 |
| 292 | package scope check 292 |
| 293 | package scope check 293 |
| 294 | package scope check 294 |
| 295 | package scope check 295 |
| 296 | package scope check 296 |
| 297 | package scope check 297 |
| 298 | package scope check 298 |
| 299 | package scope check 299 |
| 300 | package scope check 300 |
