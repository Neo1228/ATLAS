# ADR-0146: Admission expiry sweeper 분리

- 상태: 철회, ADR-0150
- 날짜: 2026-12-08
- 관련:
  - [#1128](https://github.com/Neo1228/ATLAS/issues/1128)
  - [ADR-0132](ADR-0132-admission-fifo-promotion.md)

## 맥락

`AdmissionServiceImpl` 602줄은 입장 정책·queue 승격과 만료 sweep을 함께 담고 있었다. 만료 sweep은 cursor, 별도 transaction, candidate window라는 독립 변경 이유가 있다.

## 결정

- `AdmissionExpirySweeper`를 `service.impl` package-private class로 추가
- sweeper 책임
  - due candidate 조회와 cursor
  - seller-SKU별 `REQUIRES_NEW` transaction
  - counter lock, 만료 처리, 승격 callback
- service 책임
  - join, policy, checkout slot, promotion
  - `expireDueTickets()`: sweeper 호출
- transaction 경계
  - 만료 candidate마다 `REQUIRES_NEW`
  - counter lock 유지
  - promotion callback은 service의 기존 `promote` 그대로

## 결과

- `AdmissionServiceImpl`: 602 -> 521줄
- `AdmissionExpirySweeper`: 120줄
- 공개 API, FIFO 우선순위, checkout slot, TTL 변경 0건
- 기존 `AdmissionServiceTest` 18건과 admission test 36건 통과

## 대안

| 대안 | 판정 |
|---|---|
| nested class | 파일 602줄 유지, 변경 이유 분리 이득과 비용 비교 필요 |
| expiry를 scheduler로 이동 | transaction·repository 결합, module 경계 이득 0 |
| public interface | 구현 교체 요구 0, 계약만 증가 |

## 검증

- `./gradlew :Atlas-admission:test`
- `./gradlew :Atlas-admission:checkstyleMain :Atlas-admission:checkstyleTest`
- `AdmissionServiceTest`: join, promotion, slot, expiry
- `AdmissionExpirySweepPolicyTest`: batch/time budget
- 한계: 성능 측정 아님, 구조 분리
