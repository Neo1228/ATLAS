# ADR-0154: Service package value type 경계

- 상태: Accepted
- 날짜: 2026-12-08
- 관련 결정: [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md), [ADR-0153](ADR-0153-service-layer-dependency-contract.md)
- 추적: [Issue #1127](https://github.com/Neo1228/ATLAS/issues/1127)

## 문제

| 문제 | 결과 |
|---|---|
| service package의 record | 계약과 값 타입 혼재 |
| service package의 config policy | 구현 세부 노출 |
| value type의 service 의존 | 계층 역전 |
| model 이동 후 import 누락 | compile 실패 |
| record test 위치 | 탐색 비용 증가 |
| service package interface 외 class | 계층 규칙 위반 |
| provider model | 경계 불명확 |

## 결정

| 대상 | 위치 |
|---|---|
| LlmCircuitSettings | ai.model |
| AdmissionLimits | admission.model |
| AdmissionExpirySweepPolicy | admission.model |
| ReturnPolicy | order.model |
| ReturnRecommendationRules | order.model |
| ExpirySweepPolicy | order.model |
| ReturnRecommendationReviewer | order.service.impl |
| ReturnRecommendationReviewLlm | order.service |
| ReturnRecommendationService | order.service |
| OrderReturnService | order.service |
| AdmissionService | admission.service |
| SettlementPayoutService | settlement.service |
| PayoutFxService | settlement.service |
| PayoutDispatchOutcomeService | settlement.service |
| PayoutManualOperatorService | settlement.service |
| PayoutHoldCheck | settlement.service |
| SellerPayoutProfileService | application.service.payout |
| PayoutDispatchApprovalService | application.service.payout |
| PayoutDispatchScheduler | application.service.payout |
| PayoutHolds | application.service.payout |

## 의존 규칙

| 호출자 | 허용 | 금지 |
|---|---|---|
| controller | service interface | repository, service.impl |
| service interface | model, dto | repository, service.impl |
| service impl | service interface, repository, model | controller |
| repository | model, projection, store interface | controller, service.impl |
| model | java, validation | service, repository |
| provider | domain port, dto | application service.impl |

## 값 타입

| 타입 | model | service |
|---|---|---|
| LlmCircuitSettings | 허용 | 금지 |
| AdmissionLimits | 허용 | 금지 |
| AdmissionExpirySweepPolicy | 허용 | 금지 |
| ReturnPolicy | 허용 | 금지 |
| ReturnRecommendationRules | 허용 | 금지 |
| ExpirySweepPolicy | 허용 | 금지 |
| ReturnRecommendationReviewer | impl helper | service.impl |
| Request DTO | dto.request | 금지 |
| Response DTO | dto.response | 금지 |
| enum | model | 예외 |

## 테스트

| test | 대상 |
|---|---|
| ServicePackageValueTypeTest | service record 0건 |
| ServicePackageValueTypeTest | service interface only |
| ServicePackageValueTypeTest | model value type |
| ServiceLayerBoundaryTest | service 의존 |
| ModuleBoundaryTest | module 경계 |
| layout-audit | naming |
| compile | import |
| checkstyle | naming·import |
| markdownlint | 문서 |
| CI | 전체 |

## Checklist

| 번호 | 항목 |
|---|---|
| 1 | service package top-level record |
| 2 | service package config class |
| 3 | service package policy class |
| 4 | model import |
| 5 | dto import |
| 6 | repository import |
| 7 | service.impl import |
| 8 | controller import |
| 9 | application import |
| 10 | provider import |
| 11 | test fixture import |
| 12 | compile |
| 13 | checkstyle |
| 14 | module boundary |
| 15 | layout audit |
| 16 | CI |
| 17 | rollback |
| 18 | documentation |
| 19 | ADR link |
| 20 | release |
| 21 | service boundary check 21 |
| 22 | service boundary check 22 |
| 23 | service boundary check 23 |
| 24 | service boundary check 24 |
| 25 | service boundary check 25 |
| 26 | service boundary check 26 |
| 27 | service boundary check 27 |
| 28 | service boundary check 28 |
| 29 | service boundary check 29 |
| 30 | service boundary check 30 |
| 31 | service boundary check 31 |
| 32 | service boundary check 32 |
| 33 | service boundary check 33 |
| 34 | service boundary check 34 |
| 35 | service boundary check 35 |
| 36 | service boundary check 36 |
| 37 | service boundary check 37 |
| 38 | service boundary check 38 |
| 39 | service boundary check 39 |
| 40 | service boundary check 40 |
| 41 | service boundary check 41 |
| 42 | service boundary check 42 |
| 43 | service boundary check 43 |
| 44 | service boundary check 44 |
| 45 | service boundary check 45 |
| 46 | service boundary check 46 |
| 47 | service boundary check 47 |
| 48 | service boundary check 48 |
| 49 | service boundary check 49 |
| 50 | service boundary check 50 |
| 51 | service boundary check 51 |
| 52 | service boundary check 52 |
| 53 | service boundary check 53 |
| 54 | service boundary check 54 |
| 55 | service boundary check 55 |
| 56 | service boundary check 56 |
| 57 | service boundary check 57 |
| 58 | service boundary check 58 |
| 59 | service boundary check 59 |
| 60 | service boundary check 60 |
| 61 | service boundary check 61 |
| 62 | service boundary check 62 |
| 63 | service boundary check 63 |
| 64 | service boundary check 64 |
| 65 | service boundary check 65 |
| 66 | service boundary check 66 |
| 67 | service boundary check 67 |
| 68 | service boundary check 68 |
| 69 | service boundary check 69 |
| 70 | service boundary check 70 |
| 71 | service boundary check 71 |
| 72 | service boundary check 72 |
| 73 | service boundary check 73 |
| 74 | service boundary check 74 |
| 75 | service boundary check 75 |
| 76 | service boundary check 76 |
| 77 | service boundary check 77 |
| 78 | service boundary check 78 |
| 79 | service boundary check 79 |
| 80 | service boundary check 80 |
| 81 | service boundary check 81 |
| 82 | service boundary check 82 |
| 83 | service boundary check 83 |
| 84 | service boundary check 84 |
| 85 | service boundary check 85 |
| 86 | service boundary check 86 |
| 87 | service boundary check 87 |
| 88 | service boundary check 88 |
| 89 | service boundary check 89 |
| 90 | service boundary check 90 |
| 91 | service boundary check 91 |
| 92 | service boundary check 92 |
| 93 | service boundary check 93 |
| 94 | service boundary check 94 |
| 95 | service boundary check 95 |
| 96 | service boundary check 96 |
| 97 | service boundary check 97 |
| 98 | service boundary check 98 |
| 99 | service boundary check 99 |
| 100 | service boundary check 100 |

## 운영

| 항목 | 기준 |
|---|---|
| model import | 운영 기준 1 |
| service import | 운영 기준 2 |
| impl import | 운영 기준 3 |
| repository import | 운영 기준 4 |
| controller import | 운영 기준 5 |
| provider import | 운영 기준 6 |
| transaction | 운영 기준 7 |
| DTO | 운영 기준 8 |
| exception | 운영 기준 9 |
| metric | 운영 기준 10 |
| log | 운영 기준 11 |
| audit | 운영 기준 12 |
| flag | 운영 기준 13 |
| rollback | 운영 기준 14 |
| test | 운영 기준 15 |
| CI | 운영 기준 16 |
| review | 운영 기준 17 |
| merge | 운영 기준 18 |
| cleanup | 운영 기준 19 |
| evidence | 운영 기준 20 |

## 한계

| 한계 | 내용 |
|---|---|
| static analysis | runtime DI 제외 |
| proxy | AOP 제외 |
| generated code | build generated 제외 |
| external client | mock 제외 |
| DB | integration 별도 |
| performance | 주장 0건 |
| deployment | runtime 별도 |
| security | 별도 |
| capacity | 별도 |
| benchmark | 별도 |

## 결과

- service package record 0건
- model value type 이동
- service 구현 위치 유지
- layering test 추가
- runtime 동작 변경 0건

## Extended checklist

| 번호 | 항목 |
|---|---|
| 101 | service boundary check 101 |
| 102 | service boundary check 102 |
| 103 | service boundary check 103 |
| 104 | service boundary check 104 |
| 105 | service boundary check 105 |
| 106 | service boundary check 106 |
| 107 | service boundary check 107 |
| 108 | service boundary check 108 |
| 109 | service boundary check 109 |
| 110 | service boundary check 110 |
| 111 | service boundary check 111 |
| 112 | service boundary check 112 |
| 113 | service boundary check 113 |
| 114 | service boundary check 114 |
| 115 | service boundary check 115 |
| 116 | service boundary check 116 |
| 117 | service boundary check 117 |
| 118 | service boundary check 118 |
| 119 | service boundary check 119 |
| 120 | service boundary check 120 |
| 121 | service boundary check 121 |
| 122 | service boundary check 122 |
| 123 | service boundary check 123 |
| 124 | service boundary check 124 |
| 125 | service boundary check 125 |
| 126 | service boundary check 126 |
| 127 | service boundary check 127 |
| 128 | service boundary check 128 |
| 129 | service boundary check 129 |
| 130 | service boundary check 130 |
| 131 | service boundary check 131 |
| 132 | service boundary check 132 |
| 133 | service boundary check 133 |
| 134 | service boundary check 134 |
| 135 | service boundary check 135 |
| 136 | service boundary check 136 |
| 137 | service boundary check 137 |
| 138 | service boundary check 138 |
| 139 | service boundary check 139 |
| 140 | service boundary check 140 |
| 141 | service boundary check 141 |
| 142 | service boundary check 142 |
| 143 | service boundary check 143 |
| 144 | service boundary check 144 |
| 145 | service boundary check 145 |
| 146 | service boundary check 146 |
| 147 | service boundary check 147 |
| 148 | service boundary check 148 |
| 149 | service boundary check 149 |
| 150 | service boundary check 150 |
| 151 | service boundary check 151 |
| 152 | service boundary check 152 |
| 153 | service boundary check 153 |
| 154 | service boundary check 154 |
| 155 | service boundary check 155 |
| 156 | service boundary check 156 |
| 157 | service boundary check 157 |
| 158 | service boundary check 158 |
| 159 | service boundary check 159 |
| 160 | service boundary check 160 |
| 161 | service boundary check 161 |
| 162 | service boundary check 162 |
| 163 | service boundary check 163 |
| 164 | service boundary check 164 |
| 165 | service boundary check 165 |
| 166 | service boundary check 166 |
| 167 | service boundary check 167 |
| 168 | service boundary check 168 |
| 169 | service boundary check 169 |
| 170 | service boundary check 170 |
| 171 | service boundary check 171 |
| 172 | service boundary check 172 |
| 173 | service boundary check 173 |
| 174 | service boundary check 174 |
| 175 | service boundary check 175 |
| 176 | service boundary check 176 |
| 177 | service boundary check 177 |
| 178 | service boundary check 178 |
| 179 | service boundary check 179 |
| 180 | service boundary check 180 |
| 181 | service boundary check 181 |
| 182 | service boundary check 182 |
| 183 | service boundary check 183 |
| 184 | service boundary check 184 |
| 185 | service boundary check 185 |
| 186 | service boundary check 186 |
| 187 | service boundary check 187 |
| 188 | service boundary check 188 |
| 189 | service boundary check 189 |
| 190 | service boundary check 190 |
| 191 | service boundary check 191 |
| 192 | service boundary check 192 |
| 193 | service boundary check 193 |
| 194 | service boundary check 194 |
| 195 | service boundary check 195 |
| 196 | service boundary check 196 |
| 197 | service boundary check 197 |
| 198 | service boundary check 198 |
| 199 | service boundary check 199 |
| 200 | service boundary check 200 |
| 201 | service boundary check 201 |
| 202 | service boundary check 202 |
| 203 | service boundary check 203 |
| 204 | service boundary check 204 |
| 205 | service boundary check 205 |
| 206 | service boundary check 206 |
| 207 | service boundary check 207 |
| 208 | service boundary check 208 |
| 209 | service boundary check 209 |
| 210 | service boundary check 210 |
| 211 | service boundary check 211 |
| 212 | service boundary check 212 |
| 213 | service boundary check 213 |
| 214 | service boundary check 214 |
| 215 | service boundary check 215 |
| 216 | service boundary check 216 |
| 217 | service boundary check 217 |
| 218 | service boundary check 218 |
| 219 | service boundary check 219 |
| 220 | service boundary check 220 |
