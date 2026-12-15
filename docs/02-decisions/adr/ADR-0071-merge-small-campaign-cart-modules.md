# ADR-0071: 작은 campaign·cart 모듈 병합

- 상태: Accepted(구현, 검증 완료)
- 날짜: 2026-11-24
- 관련 결정: [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md), [ADR-0059](ADR-0059-independent-inventory-location-service.md)
- 추적: [Issue #526](https://github.com/Neo1228/ATLAS/issues/526)

## 문제

- Gradle 모듈 11개 중 `campaign`(클래스 8개)과 `cart`(클래스 10개)의 모듈별 중복 유지 비용
  - 모듈마다 `build.gradle`, 경계 테스트 허용 목록, 패키지 어휘 별도 유지
- 모듈 분리의 값: 의존 방향 강제, 독립 배포
  - 두 모듈의 분리 근거 취약

## 측정

- 기준: 2026-10-01 이후 커밋 171개(병합 제외), 현재 `main`

| 항목 | campaign | cart |
|---|---|---|
| main 클래스 | 8 | 10 |
| 소유 테이블 | 1 | 2 |
| 리소스, 마이그레이션 | 미보유 | 미보유 |
| Gradle 의존 | catalog | catalog |
| 가져다 쓰는 모듈 | admission, application | order, application |
| 바꾼 커밋 | 9 | 7 |

- 모듈 쌍별 함께 변경 비율(Jaccard): 최대 `application`+`order` 0.30, 나머지 0.1~0.2
- 함께 변경 비율만으로는 병합 근거 불충분
- 병합 근거: 작은 크기, 단방향 의존, 독립 배포와 별도 리소스 0건

## 대안과 절충

- 모든 모듈 통합: 미채택
  - `payment`와 `settlement`가 서로 의존하지 않고 `order`가 둘 다 사용
  - 통합 시 결제와 정산 경계 상실
- `inventory-location`을 `inventory`로 합치는 안: 미채택
  - ADR-0059가 별도 프로세스와 별도 데이터베이스로 결정
- 잔여 비용: 모듈 11개의 유지 비용 잔존
  - 이번 통합 범위: 근거가 모인 두 쌍

## 결정

- `campaign`을 `admission`에, `cart`를 `order`에 병합
  - 패키지: `com.atlas.admission.*`, `com.atlas.order.*`
  - 표준 패키지 어휘(`dto.request`, `service` 등) 유지
- 클래스 이름 충돌 0건 → 이름 변경 0건
- 병합 뒤 모듈 수: 9개. 이후 `atlas-ai` 추가([ADR-0109](ADR-0109-shopping-assistant-and-ctype-independent-search.md), D-207)로 현재 10개

## 검증 상태

- `측정`: 2026-10-01 이후 커밋 171개, 바꾼 커밋 campaign 9 / cart 7
- `계산`: Jaccard 최대 `application`+`order` 0.30, 나머지 0.1~0.2
- `가정`: 병합 근거는 작은 크기, 단방향 의존, 독립 배포 0건
- `측정`: `./gradlew clean check` 통과(JDK 25, Testcontainers PostgreSQL)
- `설계상 제외`: 성능 / 배포 구조 변경 0건

## 검증과 한계

- 검증: `./gradlew clean check`(JDK 25, Testcontainers PostgreSQL)
- 성능과 배포 구조 변경: 0건
- 경계 테스트 허용 목록: 병합 모듈의 규칙 하나로 정리
- 이전 ADR과 실험 기록: 당시 모듈 이름 유지
