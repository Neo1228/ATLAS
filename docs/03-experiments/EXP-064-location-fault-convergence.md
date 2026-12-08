# EXP-064: 요청·응답 유실 혼재 시 주문·재고 수렴

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `12 threads`, S/P `-`

- 질문 1: coordinator의 location 호출 중 요청 유실, 응답 유실, 503 혼재 시 workflow 전건 종료 여부
- 질문 2: 그때 주문 예약과 location 예약의 불일치 여부
- 질문 3: 장애 장기화 시 workflow의 조용한 소실 없이 사람 확인 가능 상태 유지 여부
- 상태: 탐색 실험
- 대상: 실제 location 서비스 아님, 계약을 따르는 메모리 모델
- 변경 범위: 코드 동작 변경 0, 테스트 추가만
- 날짜: 2026-11-23
- 관련: [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0064](../02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md), [EXP-053](EXP-053-inventory-location-failure-load.md), 테스트 `LocationFaultConvergenceIntegrationTest`

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | - |
| VU/thread | 12 threads |
| duration | - |
| dataset | 100 orders; stock 40/location |
| 공식 | 공식 미적용 (rate 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Memory-model storm; no wall-clock load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 왜 했는가

- EXP-053 확인 범위: 응답 유실과 JVM 재시작 각 1회
- `추가 검증`(EXP-053 범위 밖): 장애 혼재 시 어긋남 발생 여부, 실패 유형 중첩 조합
- 기존 통합 테스트: 장애 하나를 정해 두고 결과 확인, 예상 밖 조합 확인 불가

## 환경과 방법

- PostgreSQL 18.6(Testcontainers), 주문 100건, location별 재고 40
- 주문 요구: location A의 `sku-a` 1개, B의 `sku-b` 1개
- location: `MockWebServer` 위 메모리 모델
- 모델 구현 규칙: 멱등 키 재호출, 취소 tombstone, 전이 3종
  - 전이: `claim`, `release`, `restore`
  - tombstone: 예약 전 취소 선도착 시 이후 예약 거절
  - claim된 재고의 취소 거절: `INVALID_STATE`
  - 구현 근거: 실제 서비스 구현 독해 후 같은 규칙 적용
  - 모델·실서비스 규칙 일치 자동 검증: 미실시
- 장애 폭풍: 요청마다 확률적 주입
  - (a) 미적용·무응답 연결 끊기 8%
  - (b) 503 5%
  - (c) 적용 후 무응답 연결 끊기 12%
- 동시 12개 스레드로 `submit`, workflow 분기: `claim` 약 50%, `cancel` 30%, 유지 20%
- 수렴: 장애 정지 후 `recoverDue` 실행, 이후 감사
- 감사 3종
  - (1) 주문의 `RESERVED`, `CLAIMED` 인식과 location 상태 불일치
  - (2) location이 `RESERVED`, `CLAIMED`로 쥔 재고의 주문 쪽 상태 불일치
  - (3) `available + 보유 = 초기 재고` 깨짐
- 감사 출력: 위 3종 카운트
- 재시도 간격 축소(테스트 속도): `base-backoff` 20ms, `max-backoff` 100ms
- 기본값: 1초, 1분
- seed 5개: 11 / 23 / 47 / 71 / 97
- 같은 클래스 5회 반복 실행, 불안정성 확인 병행

```mermaid
flowchart TD
    S["주문 100건 submit(동시 12 스레드)"] --> F["장애 폭풍 주입<br/>요청 유실 8%·503 5%·응답 유실 12%"]
    F --> W["workflow 진행<br/>claim 약 50%·cancel 30%·유지 20%"]
    W --> Q{"장애 정지 후 recoverDue 라운드"}
    Q -->|"2 라운드"| C["수렴<br/>어긋남 0·주인 없는 예약 0·NEEDS_REVIEW 0"]

    P["지속 장애<br/>location B 계속 503·주문 30건"] --> N["NEEDS_REVIEW 30건<br/>10 라운드·약 2.2초"]
    N --> R["운영자 해제"] --> X["전건 FAILED<br/>location A 재고 40/40"]
```

## 결과

| 항목 | 값 |
| --- | --- |
| 폭풍 중 주입된 장애(seed별) | 요청 유실 14~27, 응답 유실 25~32, 503 9~15 |
| 장애 정지 시점에 진행 중이던 workflow | 29~44건(100건 중) |
| 수렴까지 `recoverDue` 라운드 | 모든 seed에서 2 |
| 수렴 시간 | 797~913ms(축소한 backoff 기준) |
| 주문과 location 간 불일치 | 모든 seed에서 0 |
| location이 쥔 주인 없는 예약 | 모든 seed에서 0 |
| `NEEDS_REVIEW`로 남은 workflow | 모든 seed에서 0 |
| 클래스 5회 반복 | 5회 모두 통과 |

### 지속 장애 시나리오

- 조건: location B 계속 503, 주문 30건
- 30건 전건 `NEEDS_REVIEW` 식별(10 라운드, 약 2.2초, 축소 backoff 기준)
- 소실 workflow 0건
- 그 시점 location A 보유 재고 30개, 주문 쪽 자기 것 인식, 어긋남 0건
- B 복구 후 운영자 해제로 30건 전건 `FAILED`
- A 재고 40/40 복귀

## 감사가 실제로 결함을 포착하는가 (음성 대조군)

- 통과만 하는 테스트로는 감사의 결함 포착 여부 확인 불가
- 음성 대조군: "취소가 location에 적용되지 않았는데 성공 응답을 받는" 결함 의도 주입
- 같은 seed 5개 감사 결과: 주인 없는 예약 5건 탐지
- 5회 반복 실행 범위: 3~8건, 실행마다 상이
- 크기 참고 불가: 스레드 순서 의존 값

## 하네스 제약: 요청 유실의 구현

- `MockWebServer`(okhttp3 4.12.0)의 `DISCONNECT_AT_START`: 연결 수신 시점 1회 평가
- `dispatch()` 반환값 무시, 빈 200 응답 발생
- 이 실험의 "요청 유실": 요청 읽기 후 미적용·무응답 연결 끊기 정책으로 구현
- 구현 상수: `DISCONNECT_AFTER_REQUEST`
- 위 음성 대조군의 용도: 감사의 이 상태 탐지 확인

## 근거 보강

- 주장: 계약 준수 location 상대 요청 유실 8% / 503 5% / 응답 유실 12% 혼재에서 주문 100건 전건 종료, 주문 / location 어긋남 0건; - 측정 환경/표본: PostgreSQL 18.6 Testcontainers, 주문 100건, location별 재고 40, 12스레드, seed 5개(11/23/47/71/97), 클래스 5회 반복, macOS arm64 / JDK 25.0.5.1; - 가정: 메모리 모델이 실제 `InventoryReservationService` 규칙과 일치(코드 독해 수준), 장애율 8/5/12%는 임의 값, backoff 20ms/100ms는 축소 값; - 공식/재계산: 장애 정지 시 진행 중 29~44 ÷ 100 = 29~44%; 지속 장애 30건 / 10 라운드 / 약 2.2초 → 라운드당 약 220ms; 수렴 797~913ms는 축소 backoff 기준; - 신뢰도/한계: 실측(5 seed / 5 반복), 실제 location 미연동, 네트워크 분리 / DB 장애 / failover 미포함, 기본 backoff(1초/1분) 수렴 시간은 `추가 검증`(EXP-053 후속); - 연결: 재시도 / backoff 예산은 [external-capacity-review](../02-decisions/external-capacity-review.md) §4.2, 처리량 아닌 수렴 검증이라 [capacity-model](../02-decisions/capacity-model.md) RPS 공식 미적용; ## 이 결과가 증명하는 것과 아닌 것

- 증명: 계약 준수 location 상대의 요청 유실, 응답 유실, 503 혼재 100건
- 증명: 같은 조건 seed 5개에서 coordinator의 workflow 전건 종료
- 증명: 주문·location 상태 어긋남 0건
- 증명: 지속 장애 시 workflow의 `NEEDS_REVIEW` 노출
- 증명 미해당
  - 실제 location 서비스(`InventoryReservationService`) 연동
  - 모델·서비스 규칙 일치: 코드 독해 수준
  - 네트워크 분리, PostgreSQL 장애, failover
  - coordinator 프로세스 종료, [EXP-053](EXP-053-inventory-location-failure-load.md)의 JVM 재시작 1회 수준
  - 기본 backoff(1초~1분) 수렴 시간, 위 시간은 축소 값
  - 장애율 대표성: 8%, 5%, 12%는 임의 값
  - 실제 장애 분포와의 관계: 무관
  - 실패 주문 수의 원인 분리: 미실시
  - `FAILED` 38~45건에 장애·재고 부족 혼재(재고 40에 주문 100건)
- 이 실험의 신규 결함: 미발견
- 결함 부재 증거: 불충분
- 다음 단계: 장애 조합 확대, 실제 location 서비스 연동 실험

## 재현

- 실행 캡처: 아래 명령 재실행 터미널의 `vhs` 녹화
- 녹화 내용: 명령, Gradle 표준 출력, `build/fault-convergence/` 요약 파일 출력
- 편집: 0

![exp-064-location-fault-convergence](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-842/exp-064-location-fault-convergence.gif)

### 녹화 환경

- 도구: `vhs` 실제 터미널 녹화(1280×720)
- 테스트: `com.atlas.order.LocationFaultConvergenceIntegrationTest` 9개, 실패 0
- 호스트: macOS arm64, JDK 25.0.5.1, Testcontainers `postgres:18.6`
- location: `MockWebServer` 위 메모리 모델
- 화면 앞부분: 측정 잠금(`faultcapture`) 보유 상태, 커밋 `04082b5d`
- 화면 앞부분: JDK, `uptime`(load1 6.19, 잠금 취득 시 5.90)
- 화면 마지막: seed 5개와 지속 장애 요약 `cat`
- 보이는 값: dangling=0, orphan_holds=0, recovery_rounds=2
- 지속 장애 30건 `NEEDS_REVIEW` 뒤 운영자 해제로 30 `FAILED`, 재고 40/40
- 위 값의 출처: 이 실행의 출력
- 증명: 이 명령의 현 저장소 재현, 클래스 9개 테스트 통과, 혼합 장애 뒤 어긋남 0
- 증명 미해당: 위 표 정본 값(2026-11-23 실행)과 다른 실행
- 증명 미해당: 실제 location 서비스 아님(메모리 모델)
- 증명 미해당: 11:34~11:37 측정 잠금 실행, load1 5.9~6.4 환경이라 시간 값 근거 배제

```sh
./gradlew :atlas-application:test --tests com.atlas.order.LocationFaultConvergenceIntegrationTest
```

- seed별 요약: `atlas-application/build/fault-convergence/` 축적, git 제외
- 위 수치: 2026-11-23 실행의 표준 출력 발췌

## 검증 상태

- 주문 / 재고 수렴: `측정`(PostgreSQL 18.6 Testcontainers, 주문 100건, seed 5개, 클래스 5회 반복)
- 장애율 / backoff 값: `가정`(8/5/12% 임의 값, 20ms/100ms 축소 값)
- 실제 location 서비스 연동: `설계상 제외`(메모리 모델, `InventoryReservationService` 규칙은 코드 독해)
- 기본 backoff(1초/1분) 수렴 시간: `추가 검증`(EXP-053 후속)
- 네트워크 분리, DB 장애, failover: `설계상 제외`(하네스 범위 밖)

## 정정

- 정정: 구 `InventoryReservationServiceImpl`은 현재 `InventoryReservationService`
