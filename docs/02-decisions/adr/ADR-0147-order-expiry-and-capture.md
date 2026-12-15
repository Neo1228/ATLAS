# ADR-0147: Order expiry·capture 분리

- 상태: 철회, ADR-0150
- 날짜: 2026-12-08
- 관련:
  - [#1128](https://github.com/Neo1228/ATLAS/issues/1128)
  - [ADR-0106](ADR-0106-payment-db-sync-replication.md)

## 맥락

`OrderServiceImpl` 627줄은 주문 API, 결제 반영, 만료 sweep, capture settlement 기록을 함께 담고 있었다. 만료 sweep과 capture 기록은 각각 독립 변경 이유가 있다.

## 결정

- `OrderExpirySweeper` package-private class
  - 만료 candidate 조회, one-replica lock, 시간 예산, 만료 callback
- `OrderCaptureRecorder` package-private class
  - 캡처 시 item 합계, 단일 seller 검증, settlement capture 기록
- `OrderServiceImpl`은 공개 API, 주문 상태 전이, 응답 mapping, owner lock을 소유
- 만료 callback `expire`와 transaction 경계는 service에 유지

## 결과

- `OrderServiceImpl`: 627 -> 587줄
- `OrderExpirySweeper`: 61줄
- `OrderCaptureRecorder`: 39줄
- 공개 API, 결제 상태 전이, inventory release, settlement capture 계약 변경 0건
- 기존 order tests 통과

## 대안

| 대안 | 판정 |
|---|---|
| nested class | 파일 627줄 유지, 변경 이유 분리 이득과 비용 비교 필요 |
| scheduler로 이동 | transaction·repository 결합, module 경계 이득 0 |
| public interface | 구현 교체 요구 0, 계약만 증가 |

## 검증

- `./gradlew :Atlas-order:test`
- `./gradlew :Atlas-order:checkstyleMain :Atlas-order:checkstyleTest`
- 만료 sweep, capture settlement, order state tests
- 한계: 성능 측정 아님, 구조 분리
