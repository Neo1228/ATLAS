# ADR-0030: PayPal 통화 경계

- 상태: 채택
- 날짜: 2026-11-13

## 배경

- 주문, 결제, 환불, 정산 원장: KRW 유지
- PayPal: USD 지원, KRW 미지원
- 외부 결제 통화 변환은 재시도와 환불에서도 동일한 환율 근거 재현
- 구현 추적: [Issue #254](https://github.com/Neo1228/ATLAS/issues/254)

## 결정

- PayPal 경계의 일별 USD/KRW 기준환율 source는 명시적으로 선택
  - 기본 provider는 한국은행 ECOS(731Y001, 항목 0000001)
  - local/Sandbox에서는 API key가 필요 없는 Frankfurter/ECB provider 선택 가능([ADR-0065](ADR-0065-frankfurter-sandbox-fx-provider.md))
- PaymentAttempt 저장: 환율, 출처, 기준일
- USD 금액과 통화
- 저장 후 PayPal 주문 생성
- 재시도와 환불: 저장된 동일 스냅샷 사용
- 계산식은 `KRW / KRW-per-USD`이며 USD는 소수 둘째 자리까지 HALF_UP 반올림
- 환율 누락, 유효하지 않음, 기준일에서 7일 초과, USD 0.01 미만 금액은 거부하며 1:1 또는 고정/모의 환율 대체는 미허용
- 환불: 동일 환율 스냅샷 계산
- 센트 반올림 초과 환불 방지: 잔여 캡처 USD 센트 이하 제한
- PayPal return/cancel URL은 `ATLAS_PUBLIC_BASE_URL` 기준. Compose host port와 callback URL의 일치 필수
- Capture 결과가 `UNKNOWN`이면 PayPal order 재조회. Capture ID, 금액, 통화가 저장된 스냅샷과 일치할 때만 `CAPTURED` 반영
- 승인 상태 확인 후에만 기존 PayPal request ID로 capture 재시도. 불명확한 결과는 `UNKNOWN` 유지
- `BOK_ECOS_API_KEY`: 환경 변수 전용
- BOK ECOS 선택 시 key 부재: Frankfurter 자동 fallback 없이 실패
- no-key Sandbox 옵션: provider 명시 선택 (ADR-0065)
- BOK 기준환율: 가격 산정 참고값
- PayPal FXaaS·실현환율 회계: 미해당
- 환차손익 원장: 부재

## 흐름

```mermaid
flowchart LR
    A["주문 금액 (KRW)"] --> B["결제 시도에 FX 스냅샷 저장"]
    B --> C["PayPal 요청 (USD cents)"]
    C --> D{"금액·통화 일치"}
    D -->|예| E["결제·환불 반영"]
    E --> F["내부 원장 (KRW)"]
    D -->|아니오| G["보류·재대사"]
```

## 결과

- 내부 원장 금액: KRW 유지
- PayPal 요청 한정 USD 금액 사용
- 결제 시점 환율 스냅샷 고정
- 이후 환율 변동: 기존 재시도와 환불 금액에 무영향

## 참고 자료

- [PayPal 지원 통화](https://developer.paypal.com/reference/currency-codes/)
- [한국은행 ECOS API](https://ecos.bok.or.kr/api)
