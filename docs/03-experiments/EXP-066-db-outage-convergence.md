# EXP-066: order DB 반복 단절 시 예약 유실·수렴

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `12 threads`, S/P `-`

- 질문: coordinator–order DB 연결 반복 단절·복구 시 `RESERVED` 응답 예약의 소멸 여부
- 질문: location의 무주 재고 보유 여부, 모든 workflow 종료 여부
- 상태: 탐색 실험, 조건별 n=1
- 실험 코드: 저장소 미업로드(아래 "코드를 올리지 않은 이유")
- 날짜: 2026-11-24
- 관련: [EXP-064](EXP-064-location-fault-convergence.md), [EXP-053](EXP-053-inventory-location-failure-load.md), [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | - |
| VU/thread | 12 threads |
| duration | - |
| dataset | 80 orders; stock 40/location |
| 공식 | 공식 미적용 (rate 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | n=1 per condition; state convergence |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 왜 했는가

- [EXP-064](EXP-064-location-fault-convergence.md): location 쪽 장애(요청 유실, 응답 유실, 503)만
- order DB 쪽 장애 선행 확인: [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md) 커밋 경계 단일 쿼리, [EXP-053](EXP-053-inventory-location-failure-load.md) JVM 재시작 1회
- `설계상 제외`: 연결 반복 단절 중 다중 workflow 동시 진행 여부(단일 workflow 조건)

## 환경과 방법

- 환경: Apple 실리콘 Mac, Colima Docker VM
- runtime: JDK 25.0.5.1, PostgreSQL 18.6(Testcontainers), Toxiproxy 2.12.0
- 호스트 CPU·메모리 상세: 미기록
- 시간 값: 처리량 아닌 상태 수렴 실험이라 참고용
- 구성: 애플리케이션 JDBC – Toxiproxy – PostgreSQL
- `enabled=false`: listen 소켓 닫힘, 열린 연결 전체 단절
- 재활성화: 새 연결 수립
- PostgreSQL: 계속 가동, 커밋 데이터 유지, 커밋 중 트랜잭션만 결과 불명
- location: [EXP-064](EXP-064-location-fault-convergence.md)와 같은 메모리 모델(계약 준수 `MockWebServer`)
- 재고: location별 40, 주문 80건의 두 location 각 1개 요구
- 동시성: 12스레드 `submit`
- 장애: 별도 스레드의 80~300ms(`80 + random(220)`, seed 5) 주기 프록시 on/off
- 조건 1: location 장애 미적용
- 조건 2: EXP-064와 같은 location 장애 폭풍(seed 31, 32) 동시
- 복구 worker: 장애 중 `recoverDue` 20회
- 설정: Hikari `connection-timeout` 1초, `read-timeout` 1초, `lease-duration` 6초
- 설정 계속: `base-backoff` 20ms, `max-backoff` 100ms
- 기본값(lease 30초, read-timeout 2초): 기대 결과 미도출(아래)
- 확인 항목
  - 응답 `RESERVED` 주문의 최종 `RESERVED` 유지(`lost_acknowledged`)
  - `RESERVED` 주문 대비 location 미보유(`dangling`)
  - location 보유 예약 주인의 `RESERVED` workflow 일치(`orphan_holds`)
  - 진행 중 workflow 0
  - 재고 보존
- 장애 종료 후: `SELECT 1` 연속 25회 성공까지 풀 회복 확인(시도 25~28회), `recoverDue` 실행으로 수렴

## 결과 (조건별 1회)

| 항목 | location 장애 미적용 | location 장애 동시 |
| --- | --- | --- |
| DB 끊김 횟수 / 전환 횟수 | 5 / 10 | 8 / 16 |
| 장애 구간 길이 | 2,156ms | 3,523ms |
| `submit`이 응답을 돌려준 주문 / 그중 `RESERVED` | 61 / 38 | 60 / 24 |
| 호출자에게 예외로 전달된 횟수(`submit`, `recoverDue`) | 26 | 38 |
| 장애 종료 뒤 복구 라운드 / 시간 | 135 / 4,459ms | 149 / 5,150ms |
| `NEEDS_REVIEW` | 0 | 0 |
| 최종 상태 | `RESERVED` 40, `FAILED` 37 | `RESERVED` 40, `FAILED` 33 |
| 응답받은 `RESERVED`가 사라진 수 | 0 | 0 |
| 주문 쪽 `RESERVED`인데 location이 쥐지 않은 수 | 0 | 0 |
| 주인 없는 location 보유 | 0 | 0 |
| location별 보유 재고 | 40 / 40 | 40 / 40 |

- 전달 예외: 모두 `DataAccessResourceFailureException`(연결 I/O 오류)
- 80건 중 약 20건: `submit` 응답 없는 예외 종료, 결과 불명
- 재호출: 같은 멱등 키로 기존 workflow 승계
- 최종 `RESERVED` 40: location당 재고 40의 정확한 소진
- `FAILED` 37·33건: 재고 부족 실패, 장애 실패 혼재, 미분리

## 설정과 복구 시간의 관계

- 전제: 단절 호출 보유 lease 해제 후 다른 worker의 workflow 인수
- 근거: `LocationReservationRepository` due 조회·claim 쿼리의 `lease_until <= now` 행만 선택
- 설정 검증(`LocationReservationConfiguration.validateLeaseTiming`): lease의 절반 > connect + read timeout + 1초
- 하한: 기본 connect 250ms, read-timeout 2초에서 lease 약 6.5초
- 측정 설정: read-timeout 1초, lease 6초 / 기본값(read-timeout 2초, lease 30초)
- 단절 직후: 풀 내 단절 연결 잔존으로 초기 몇 회 호출 실패
- 복구 측정 조건: `SELECT 1` 연속 25회 성공 확인 후(시도 25~28회)

| lease | read-timeout | 복구 시간(location 장애 미적용 / 동시) |
| --- | --- | --- |
| 6초 | 1초 | 4,459ms / 5,150ms |
| 30초(기본) | 2초(기본) | 28,777ms / 29,404ms |

- 기본 lease 측정: 조건별 n=1, 복구 대기 상한 120초
- 복구 시간: lease 길이에 거의 비례
- 비교 범위: lease 6초·30초 두 값만, 중간 값은 `설계상 제외`(복구 시간이 lease 길이에 비례한다는 두 점 근거)

## 근거 보강

- 주장: order DB 연결 반복 단절(5~8회)과 location 장애 동시 조건에서 응답 `RESERVED` 소멸 0, 무주 보유 0, 전 workflow 종료; - 측정 환경/표본: Apple 실리콘 / Colima, JDK 25.0.5.1, PostgreSQL 18.6, Toxiproxy 2.12.0, 주문 80건 / 재고 40, 12스레드, 조건별 n=1; - 가정: Toxiproxy `enabled=false` = 열린 연결 전체 단절, PostgreSQL은 계속 가동, 결과 불명 트랜잭션의 실제 커밋 여부 미구분; - 공식/재계산: lease 검증 `lease/2 > connect + read + 1s` → 6/2=3 > 0.25+1+1=2.25, 30/2=15 > 0.25+2+1=3.25; 복구 시간/lease = 4,459/6,000≈0.74, 28,777/30,000≈0.96; lease 5배(6→30초) / read-timeout 2배(1→2초)에 복구 6.5배(4,459→28,777ms); - 신뢰도/한계: 조건별 n=1, 타이밍 의존 변동, lease 6 / 30초 두 값만, 주문 80건 한정, PostgreSQL 재기동 / WAL 재생 미포함; - 연결: 연결 예산은 [capacity-model](../02-decisions/capacity-model.md) §5, timeout / 재시도 기준은 [external-capacity-review](../02-decisions/external-capacity-review.md) §4.2; ## 이 결과가 증명하는 것과 아닌 것

- 증명: 위 조건(80건, 반복 끊김, 축소 timeout·lease)의 응답 예약 유지
- 증명 세부: 양쪽 상태 일치, 장애 종료 후 전체 workflow 종료
- 미증명
  - 조건별 n=1, 끊김 횟수 5회·8회 차이처럼 타이밍 의존 변동 가능성
  - lease 6초·30초 이외 값 수렴 시간, DB 단절 중 주문 적체 규모 증가 시 복구 시간(주문 80건)
  - PostgreSQL 서버 재기동(WAL 재생, 커밋 유실 가능성), 이 실험의 PostgreSQL은 계속 가동
  - 장애 중 결과 불명 트랜잭션의 실제 커밋 여부 미구분, 결과적 어긋남 없음만 확인
  - location = 메모리 모델, 실제 `InventoryReservationService` 동작은 코드 열람 기반 일치로 검증 배제
- 신규 결함: 미발견, 결함 부재 증거 배제

## 검증 상태

- `측정`: 주문 80건, 재고 40, 12스레드, 조건별 n=1, lease 6초 / 30초 복구 4,459ms와 28,777ms
- `계산`: `lease/2 > connect + read + 1s` 검증식, 복구시간/lease 비율 0.74 / 0.96
- `가정`: Toxiproxy `enabled=false` = 열린 연결 전체 단절, PostgreSQL 계속 가동
- `가정`: 결과 불명 트랜잭션의 실제 커밋 여부는 미구분
- `설계상 제외`: lease 중간 값, 다중 workflow 동시 진행, PostgreSQL 재기동 / WAL 재생

## 코드를 올리지 않은 이유

- Testcontainers 2개(PostgreSQL, Toxiproxy) 추가 기동, DB 단절 타이밍 의존으로 CI 불안정 가능성
- 목적: 1회 실행 증거, 회귀 방지 목적 배제 → 저장소 테스트 배제
- 하네스 소스(Java 4개 파일, 759줄): 저장소 밖 `~/Documents/ATLAS-backups/fault-injection-local/` 보관, `.git/info/exclude` 로컬 격리
- 재현: 이 문서 수치는 **저장소만으로 재현 불가**
- 파라미터 전체 기재 목적: 같은 실험 재구현

## 도구 조사와 현재 상태

| 필요 | 도구 | 현재 상태 |
| --- | --- | --- |
| TCP 수준 연결 끊김, 지연 | Toxiproxy 2.12.0 | 사용 중([EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md), 이 실험), 상세 아래 |
| 컨테이너 kill, pause, stop, rm, 지연, 손실(netem), CPU, 메모리 스트레스 | Pumba(`alexei-led/pumba`) | 설치·실행 0건, 절차 확인만, 상세 아래 |
| Kubernetes 장애 주입 | Chaos Mesh | 대상 배제(Kubernetes 미사용), 일반 지식 근거 |
| 스레드 덤프, JFR | `jcmd`, `jstack`, `jfr`, `jhsdb`(JDK 25.0.5.1 포함) | 사용 가능 확인, hang 미관찰로 미사용 |

- Toxiproxy: 프록시 `enabled` 토글 = 끊김, toxic = 지연, reset
- Pumba: README상 Docker, containerd, Podman 컨테이너 대상 `kill`/`stop`/`pause`/`rm`/`netem delay`/`loss`/`stress` 제공
- Pumba 확인 범위: Colima Docker VM 특권 컨테이너(`alpine` + `iproute2`)의 `tc qdisc add dev lo root netem delay 1ms` 성공까지만
- Chaos Mesh: Kubernetes 전용, 이 세션 재확인 없는 일반 지식
- `jcmd`/`jstack`/`jfr`/`jhsdb`: 이번 실험 hang 미관찰로 실제 미사용
- hang 관찰 시 절차(실행 계획, 이번 조건에서는 미해당)
  - 테스트 JVM 설정 시간 초과 시 `jcmd <pid> Thread.print` 스레드 덤프 5초 간격 3회
  - 풀 고갈 시 `Hikari` 메트릭(active, pending) 병기
  - 도구 추가: 절차 필요 상황 전까지 배제

## 재현

- 재현: 저장소만으로 불가, [EXP-064](EXP-064-location-fault-convergence.md) location 모델·위 파라미터로 재구현

## 정정

- 정정: 구 `InventoryReservationServiceImpl`은 현재 `InventoryReservationService`
