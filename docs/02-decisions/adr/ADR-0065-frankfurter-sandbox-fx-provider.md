# ADR-0065: 무가입 Frankfurter FX provider

- 상태: 채택(구현 완료, 단위 테스트 1건 통과, 실 endpoint 호출은 [EXP-102](../../03-experiments/EXP-102-payout-sandbox-e2e-and-q013-closure.md)에서 검증, [D-262](../../00-governance/decision-log.md))
- 날짜: 2026-11-22
- 관련 결정: [ADR-0026](ADR-0026-paypal-sandbox-payments.md), [ADR-0030](ADR-0030-paypal-currency-boundary.md), [FR-002](../../01-requirements/requirements-index.md)

## 문제

- 원장 통화: 주문, 결제, 환불, 정산 원장 KRW 유지
- PayPal 요청: USD 변환
- 환율 근거 고정: source와 기준일을 payment attempt에 고정, 재시도와 환불에서 같은 근거 사용([ADR-0030](ADR-0030-paypal-currency-boundary.md))
- 기본 BOK ECOS provider: API key 요구
- 사용자 요청: 회원가입이나 API key 없는 무료 환율 API로 PayPal Sandbox 실행
- [`FrankfurterExchangeRateProvider`](../../../Atlas-payment/src/main/java/com/atlas/payment/provider/exchange/FrankfurterExchangeRateProvider.java): keyless ECB 일별 기준환율 endpoint 기존 제공
- 주의: 이 값은 실시간 PayPal quote나 은행 체결률 아님

## 결정

- `ATLAS_EXCHANGE_RATE_PROVIDER` 기본값: `bok-ecos` 유지
- local/Sandbox 한정: `ATLAS_EXCHANGE_RATE_PROVIDER=frankfurter` 명시로 Frankfurter USD/KRW 일별 기준환율 선택
- Provider 선택: 명시 지정 한정
  - BOK key 누락이나 provider 장애의 Frankfurter 자동 전환: 배제
  - 유효 quote 미확보: 결제 fail-closed
- Frankfurter quote의 source와 기준일: 기존 payment attempt 환율 snapshot에 저장
- quote 거부 조건: 누락, 0 이하, 허용 범위 초과 미래 날짜(내일 초과), 기준일 7일 초과
- 고정 환율과 1:1 fallback: 사용 배제
- FX provider의 API key 불요 조건에서도 검증 유지
  - PayPal Sandbox client credentials: 계속 필수
  - 기존 amount/currency 검증: 계속 필수

## 대안과 trade-off

| 대안 | 채택하지 않은 이유 |
| --- | --- |
| BOK ECOS만 사용 | API key 발급 필수. key 없는 환경에서 Sandbox 결제 흐름 실행 불가. 기본값 유지 |
| 고정 환율 상수 | 오래된 값과 누락 감지 불가. 환율 스냅샷 검증(stale/missing fail-closed) 우회 |
| Frankfurter(ECB 일별 기준환율, key 불요) | 선택. 명시 선택 시에만 사용, 유효성 실패나 7일 초과 quote 거부 |

## 결과와 검증

- Sandbox FX 검증: 회원가입이나 추가 API key 없이 실행
- ECB 일별 기준환율: 영업일 갱신
- 실거래 환율과 상이 가능: 운영 환율 해석 배제
- Provider timeout, 오류, stale response: 기존 결제 금액의 임의 생성 없이 실패 노출
- 코드 timeout: 연결 2초, 읽기 3초
- 기존 BOK ECOS 기본 설정과 secret 취급: 변경 배제
- 검증: `FrankfurterExchangeRateProviderTest`(1건)의 MockWebServer 확인
  - 전일 기준일 quote(1328.45 KRW/USD) 파싱
  - 30일 지난 quote 거부
- 단위 테스트 부재 경로
  - 입력 결함: 누락 필드, 0 이하 값, 미래 날짜
  - 전송 결함: HTTP 오류 응답, timeout
- `운영 게이트`: 공개 endpoint 가용성과 SLA(외부 제공자 의존, 실 endpoint 확인은 D-128)
- 실 endpoint 호출 확인: [D-128](../../00-governance/decision-log.md#d-128) 참조

## 참고

- [FR-002](../../01-requirements/requirements-index.md)
- [ADR-0026](ADR-0026-paypal-sandbox-payments.md)
- [ADR-0030](ADR-0030-paypal-currency-boundary.md)
- [Decision log D-128](../../00-governance/decision-log.md#d-128)

## 검증 상태

- Quote 파싱 / 30일 경과 거부: `측정`(전일 기준일 quote 1328.45 KRW/USD)
- 입력, 전송 결함 경로: `측정`(단위 테스트: 누락 필드, 0 이하, 미래 날짜, HTTP 오류, timeout)
- 공개 endpoint 가용성 / SLA: `운영 게이트`(외부 제공자 의존, D-128)
- 실제 FX 변동 분포: `가정`(고시 주기 기반 TTL 판단)
