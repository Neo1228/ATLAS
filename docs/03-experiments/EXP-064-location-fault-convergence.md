# EXP-064: location 요청·응답 유실이 섞여도 주문과 재고 상태가 수렴하는가

- 질문: coordinator가 location을 호출하는 중 요청 유실, 응답 유실, 503이 섞여도 장애가 멈춘 뒤 workflow가 모두 끝나고, 주문이 가진 예약과 location이 가진 예약이 어긋나지 않는가? 장애가 길어지면 workflow가 조용히 사라지지 않고 사람이 확인 가능한 상태로 남는가?
- 상태: 탐색 실험. 실제 location 서비스가 아니라 계약을 따르는 메모리 모델 대상. 코드 동작 변경 없이 테스트만 추가.
- 날짜: 2026-11-23
- 관련: [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0064](../02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md), [EXP-053](EXP-053-inventory-location-failure-load.md), 테스트 `LocationFaultConvergenceIntegrationTest`

## 왜 했는가

[EXP-053](EXP-053-inventory-location-failure-load.md)은 응답 유실과 JVM 재시작을 각각 1회 확인. 장애 혼재 시 어긋남 발생 여부, 실패 유형이 겹치는 조합은 미확인. 기존 통합 테스트는 장애 하나를 정해 두고 결과를 확인하는 방식이라, 예상하지 못한 조합은 확인 불가.

## 환경과 방법

- PostgreSQL 18.6(Testcontainers), 주문 100건, 모든 주문이 location A의 `sku-a` 1개와 B의 `sku-b` 1개를 요구. location별 재고는 40.
- location은 `MockWebServer` 위의 메모리 모델. 멱등 키 재호출, 취소 tombstone(예약 전 취소가 먼저 도착하면 이후 예약을 거절), `claim`·`release`·`restore` 전이, 이미 claim된 재고의 취소 거절(`INVALID_STATE`)을 실제 서비스 구현을 읽고 같은 규칙으로 구현. 모델과 실제 서비스의 규칙 일치 여부는 자동 검증 미실시.
- 장애 폭풍: 요청마다 확률적으로 (a) 적용하지 않고 응답 없이 연결 끊기 8%, (b) 503 5%, (c) 적용한 뒤 응답 없이 연결 끊기 12%를 주입. 동시 12개 스레드로 `submit` 후, 같은 방식으로 workflow의 약 50%는 `claim`, 30%는 `cancel`, 20%는 유지. 장애 정지 후 `recoverDue` 실행으로 수렴시킨 뒤 감사.
- 감사: (1) 주문이 `RESERVED`·`CLAIMED`라고 믿는데 location이 그렇지 않은 경우, (2) location이 `RESERVED`·`CLAIMED`로 쥔 재고를 가진 주문이 주문 쪽에는 그런 상태가 아닌 경우, (3) `available + 보유 = 초기 재고`가 깨진 경우의 카운트.
- 재시도 간격은 테스트 속도를 위해 `base-backoff` 20ms, `max-backoff` 100ms로 축소(기본값은 1초, 1분).
- seed 5개(11, 23, 47, 71, 97). 같은 클래스를 5회 반복 실행해 불안정성도 확인.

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

지속 장애 시나리오(location B가 계속 503, 주문 30건):

- 30건 모두 `NEEDS_REVIEW`로 식별(10 라운드, 약 2.2초, 축소한 backoff 기준). 사라진 workflow 0건.
- 그 시점에 location A는 30개 재고를 계속 보유, 주문 쪽은 이를 자기 것으로 인식해 어긋남 0건.
- B 복구 후 운영자 해제로 30건 모두 `FAILED`, A의 재고는 40/40으로 복귀.

## 감사가 실제로 결함을 포착하는가 (음성 대조군)

통과만 하는 테스트로는 감사의 결함 포착 여부 확인 불가. 그래서 "취소가 location에 적용되지 않았는데 성공 응답을 받는" 결함을 의도적으로 주입. 같은 seed 5개에서 감사는 주인 없는 예약 5건을 탐지(5회 반복 실행에서 3~8건, 실행마다 상이. 스레드 순서에 따라 달라지는 값이라 크기는 참고 대상 아님).

## 하네스 제약: 요청 유실의 구현

`MockWebServer`(okhttp3 4.12.0)의 `DISCONNECT_AT_START`는 연결을 받는 시점에 한 번만 평가되고 `dispatch()`가 돌려주는 값에서는 무시되어 빈 200 응답 발생. 따라서 이 실험에서 "요청 유실"은 요청을 읽되 적용하지 않고 응답 없이 연결을 끊는 정책(`DISCONNECT_AFTER_REQUEST`)으로 구현. 위 음성 대조군(적용되지 않은 취소에 성공 응답을 주는 결함)은 감사의 이 상태 탐지 확인 용도.

## 이 결과가 증명하는 것과 아닌 것

- 증명한 것: 계약을 지키는 location을 상대로, 요청 유실·응답 유실·503이 섞인 100건과 같은 조건 5개 seed에서 coordinator가 모든 workflow를 종료, 주문과 location의 상태 어긋남 0건. 지속 장애에서는 workflow가 `NEEDS_REVIEW`로 노출.
- 증명하지 못한 것:
  - 실제 location 서비스(`InventoryReservationServiceImpl`)와의 연동. 모델과 서비스의 규칙 일치는 코드를 읽어 맞춘 수준.
  - 네트워크 분리, PostgreSQL 장애·failover, coordinator 프로세스 종료. [EXP-053](EXP-053-inventory-location-failure-load.md)이 JVM 재시작을 1회 다룬 수준.
  - 기본 backoff(1초~1분)에서의 수렴 시간. 위 시간은 축소 값.
  - 장애율의 대표성. 8%·5%·12%는 임의로 정한 값이며 실제 장애 분포와 무관.
  - 실패한 주문 수가 장애 때문인지 재고 부족 때문인지는 미분리(`FAILED` 38~45건에는 둘 혼재. 재고 40에 주문 100건).
- 이 실험에서 새로운 결함은 미발견. 결함 부재 증거로는 불충분. 장애 조합 확대와 실제 location 서비스 연동 실험이 다음 단계.

## 재현

실행 캡처: 아래 명령을 그대로 다시 돌린 터미널을 `vhs`로 녹화했다. 명령, Gradle 표준 출력, 테스트가 남긴 `build/fault-convergence/` 요약 파일 출력이 편집 없이 보인다.

![exp-064-location-fault-convergence](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-842/exp-064-location-fault-convergence.gif)

*도구: `vhs` 실제 터미널 녹화(1280×720). 테스트 `com.atlas.order.LocationFaultConvergenceIntegrationTest` 9개(실패 0), 호스트 macOS arm64, JDK 25.0.5.1, Testcontainers `postgres:18.6`, location은 `MockWebServer` 위 메모리 모델. 화면 앞부분에 측정 잠금(`faultcapture`) 보유 상태, 커밋 `04082b5d`, JDK, `uptime`(load1 6.19, 잠금 취득 시 5.90)이 보이고 마지막에 seed 5개와 지속 장애 요약을 `cat`한다. 보이는 값(dangling=0, orphan_holds=0, recovery_rounds=2, 지속 장애 30건 `NEEDS_REVIEW` 뒤 운영자 해제로 30 `FAILED`, 재고 40/40)은 이 실행의 출력이다. 증명하는 것: 이 명령이 지금 저장소에서 재현되어 클래스 9개 테스트가 통과하고 혼합 장애 뒤 어긋남이 0이라는 것. 증명하지 못하는 것: 위 표의 정본 값(2026-11-23 실행)과 같은 실행이 아니고, 실제 location 서비스가 아니라 메모리 모델이며, 11:34~11:37 창에 측정 잠금을 잡고 실행했지만 load1 5.9~6.4에서 잰 실행이라 시간 값은 근거로 쓰지 않는다.*

```sh
./gradlew :atlas-application:test --tests com.atlas.order.LocationFaultConvergenceIntegrationTest
```

seed별 요약은 `atlas-application/build/fault-convergence/`에 쌓이며 git에서 제외. 위 수치는 2026-11-23 실행의 표준 출력 발췌.
