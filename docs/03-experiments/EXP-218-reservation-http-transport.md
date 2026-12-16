# EXP-218 위치 예약의 완료 처리량과 전송 비용

- 추적: Refs #1333, [이슈](https://github.com/Neo1228/ATLAS/issues/1333), [계획과 판정표](../plans/issue-1333-reservation-http-transport.md), [트래픽 인벤토리](traffic-scenario-inventory.md)
- 기준 커밋: `5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 상태: 합성 기능 검증과 GUI 캡처 완료, 정본 성능 미측정, 기본값 `simple` 유지

[EXP-214](EXP-214-low-level-communication-protocol-evaluation.md)의 S3/P2는 내부 위치 예약 경로다. 아래 실험 입력과 판정선은 추정치이며, 운영 용량이나 개선 폭을 뜻하지 않는다.

## 문제와 기준선

접수됐지만 재고가 확보되지 않은 주문이 쌓이면 구매자는 기다린다. [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md)의 202를 완료로 세면 이 대기시간과 비용을 놓친다. [ADR-0194](../02-decisions/adr/ADR-0194-http-request-total-deadline.md) 뒤 두 조건의 JDK HTTP 팩터리는 같다. A는 HTTP/1.1을 강제하고 B는 HTTP/2를 선호한다. 같은 두 애플리케이션 JAR로 이 차이만 비교한다.

먼저 같은 연결로 나간 위치 예약 POST가 겹치는지 본다. 예약 복구는 한 번에 한 건씩 처리하므로 실제 요청이 겹치지 않을 수 있다. 그 경우 CPU 차이가 나도 다중화의 효과라는 근거는 부족하다. worker 증설과 gRPC 도입은 비교 변수를 더하므로 제외했다.

## 구현 범위

| 구성 | 변경 |
|---|---|
| [기존 진입점](../../load-tests/run-hot-sku-coordinator.sh), [k6](../../load-tests/hot-sku-coordinator.js) | `TRANSPORT_AUDIT=1`일 때만 전용 실행기로 분기, 도착 순번마다 합성 키로 논리 요청 한 번 |
| [실행기](../../load-tests/reservation-transport/run.py), [스택 관리](../../load-tests/reservation-transport/stack.py) | 로컬 소켓과 자원 확인, 조건별 새 프로젝트와 DB, 동일한 JAR 및 한도 확인 |
| [Compose 설정](../../load-tests/reservation-transport/compose.audit.yaml), [JVM 계측](../../load-tests/reservation-transport/ProcessProbe.java) | 합성 주문 PG의 커밋 시각 기록, 두 JVM의 CPU 누적값과 GC 및 연결 풀 대기 |
| [DB 조회](../../load-tests/reservation-transport/audit.sql), [분석기](../../load-tests/reservation-transport/analyze.py) | 독립된 DB 스냅샷에서 주문 이벤트와 위치 재고 대사, 마감 뒤 커밋의 분모 제외 |
| [장애 대조](../../load-tests/reservation-transport/faults.py), [분석기 시험](../../load-tests/reservation-transport/test_analyze.py), [예약 통합 시험](../../Atlas-application/src/test/java/com/atlas/order/LocationReservationServiceIntegrationTest.java) | 재시작과 동시 요청, 동일 키 재시도, 2초 지연과 TTL 경계 |

계측은 두 JVM을 부팅 세대별로 구분하며 heap과 cgroup v2 제한 시간도 수집한다. 시각 조회 포트는 실험 전용 네트워크와 호스트의 임시 루프백(loopback) 포트에만 제공한다. 원격 JMX나 클래스 변환을 쓰지 않고, 애플리케이션 JAR에도 넣지 않는다. 기존 실행기의 오류 무시와 조기 종료는 감사 경로에 적용하지 않는다.

## 실험 환경과 절차

- 요구 환경: Python 3.10 이상, JDK 25, Compose v2, 독점 로컬 Docker Unix 소켓, cgroup v2 권장
- 컨테이너 한도(CPU/GiB): 앱 3/2, 위치 1/1, 주문 PG 2/2, 위치 PG 1/1, k6 1/3
- Mailpit 한도: CPU 0.25, 메모리 128MiB
- VM 하한: CPU 합계 8.25에 여유 2를 반영해 11 vCPU 이상, 메모리 10GiB 이상
- 배타 실행: 로컬 포트 33371의 bind만 사용, 다른 프로젝트 종료와 볼륨 제거 금지

### 탐색과 교차 비교

1. 웜업: 재고 부족 5초와 정상 경로 60초(`ceil(rate/2)`), 별도 SKU 사용
2. 웜업 분리: 재고 만료 대기 125초, 수량 복원 확인 뒤 추가 12초 중 마지막 10초의 유휴 CPU 기록
3. 공통 속도 탐색: 초당 300, 150, 75, 50, 25건 순서; 입력 120초와 추가 관찰 60초
4. 정상 상태 기준: 완료 5초 버킷의 전후 절반 차이 <5%, 미종결 0, 드롭 <0.1%
5. 발생기 한도: 300 VU 선할당, 최대 500 VU, 발생기 CPU 평균과 최대 각각 ≤80%
6. 본 비교: A 계측 끔/켬 1쌍, A/A 3쌍, 고정 시드로 섞은 AB 및 BA 각 5쌍
7. 재시도: 증거 누락 등 장비 문제만 같은 순서로 1회, 정합성 위반은 중단

한 조건에 SKU 1개와 초기 수량 1,000,000개를 준비하고 주문당 1개를 예약한다. 앱, 위치 서비스와 부하 발생기는 각각 1개이며 조회, callback, admission gate(주문 진입 전 대기열과 수용량 제한)는 사용하지 않는다. 공통 안정 속도가 없으면 실패를 보존한 뒤 더 낮은 속도를 별도 사전 등록한다.

계측을 꺼도 시계와 집계는 남긴다.
접수 p99의 절대 변화율이 10%를 넘거나 완료율 차이가 0.5%p를 넘으면 결과를 보류한다.
드롭과 포화도 남긴다. 응답 오류나 포화가 생긴 회차를 유리한 결과만 고를 목적으로 버리지 않는다.

### 장애 대조

- 경합과 소진: 동일 키 동시 요청 및 본문 변경 거절, 마지막 1개에 서로 다른 두 주문
- 타임아웃과 TTL: 두 전송 설정의 2초 지연 뒤 동일 키 재시도, 잔여 9,999/10,000/10,001ms
- 재시작: 실험 주문 DB의 최초 RESERVED 기록만 롤백, 위치 예약 한 건 및 잔존 lease(일정 시간 점유권) 확인 뒤 주문 앱만 재시작
- 폴백: h2c를 끈 B에서 실제 HTTP/1.1 확인, 주 비교에서는 동일 결과 무효
- 보고: 완료된 쌍 및 장애 증거 재계산, `review-only`여도 기본값 유지

### 고정 마감과 판정

- 마감: 실제 k6 시작 `S`, `C=S+180초`; 마감까지 최초 RESERVED를 커밋한 고유 workflow 수 `R`
- 시각 한도: 시계 상한 5ms, CPU 표본 간격 2초 이하, 부팅 세대와 CPU 카운터 연속성 확인
- 분모: `offered=고유 입력+드롭`, 스케줄 끝점 ±1건 허용, 시작·종료 및 상태 합계 일치
- 상태 집계: HTTP 응답과 업무 상태 교차, 최초 완료 p50/p95/p99, 미종결 수와 최고 연령 별도 기록
- 주 비용: `(ΔappCpuNs + ΔlocationCpuNs) / (1,000,000 × R)` core-seconds/완료 1천 건
- CPU 보간: `S`와 `C`의 양옆 1초 표본 사용, 최저·최고 민감도 보관, `R=0`은 판정 보류
- 프로토콜 확인: 합성 위치 키와 Tomcat `%H`로 실제 POST 대사, A=HTTP/1.1 및 B=HTTP/2.0
- 중첩 확인: 접속 포트별 시작과 종료 비교, 동일 ms에 종료 우선, 1ms 미만을 중첩 증거에서 제외
- 재고 대사: 초기 수량 = 가용 + 예약 + 확정, 확정 0, 음수 0, 활성 예약 수량과 예약 잔고 일치
- 채택 검토선: 쌍별 비용 절감률 중앙값 ≥10%, 10,000회 복원 추출의 95% 구간 하한 >0
- 보호선: p95/p99 악화 중앙값 ≤5%/10%, 완료율 하락 및 오류율 증가 ≤0.5%p
- 보류 조건: A/A 잡음, 순서별 방향 역전, 반복된 보호선 위반 또는 포화

마감 뒤 효과는 원자료에 남기고 완료 수에 더하지 않는다. 먼저 완료됐지만 나중에 만료 또는 해제된 예약은 완료 수에 남겨 현재 재고와 구분한다. 선호 설정값과 health GET은 실제 전송 증거가 아니다. 두 JVM에서 시각 왕복 상한을 구하고 호스트 기준 주문 PG의 왕복 상한을 반영한다.

최초 h2c 요청의 Tomcat 로그에는 실제 응답과 별도로 HTTP/1.1 101 전환이 남는다.
같은 포트와 합성 위치 키의 HTTP/2.0 요청이 2초 안에 이어지면 전환만 따로 센다.
전환은 완료나 동시 요청에 더하지 않는다. 짝 없는 101, 중복 전환이나 실제 HTTP/1.1 응답은 B의 협상 실패로 처리한다.

- 세션 산출물: `session.json`, `pilot.json`, `assignment.json`
- 조건별 산출물: `<pair>/attempt-N/<순서>-<조건>/`의 manifest, 요청, 이벤트와 재고 CSV, 접근 로그와 자원 표본
- 장애 산출물: `faults/`의 JUnit XML과 합성 스택 결과
- 기록 제외: 자격증명, 응답 본문, 실사용자 데이터

## 로컬 검증 결과

2026-12-16 구현 커밋 `fa540e74d787e38c89c8e98c28f59fd474e3a2c9`에서 Temurin 25.0.5+8과 Gradle 9.8.2를 사용해 계약과 구성을 검증했다. 성능은 측정하지 않았다.

| 검증 | 결과 |
|---|---|
| Boot JAR 2개 생성, 두 모듈 테스트 소스 컴파일 | exit 0, 18초 |
| 클라이언트, 컨트롤러와 모듈 경계 JUnit | 5개 suite의 26건 모두 통과, 실패/오류/건너뜀 0, exit 0, 25초 |
| 분석기 고정 데이터 | 최초 13건 및 전환 로그 보정 후 14건 통과, exit 0 |
| PostgreSQL 통합 JUnit | 4개 suite의 52건 통과, 실패/오류/건너뜀 0, exit 0, 47초 |
| JVM 계측 `javac --release 25`와 JAR 생성 | exit 0, `ProcessProbe.class` 포함 |
| 진입점 `--help`, Compose 설정 검사 | exit 0, A/B 및 계측 끔과 h2c 끔 4조건 |
| 격리·용량 확인 | 읽기 전용 확인에서 외부 PostgreSQL과 buildkit 발견, 공유 엔진 가드 차단 |

실행 명령은 아래와 같다. Compose 설정 검사는 실행기가 만드는 격리 프로젝트의 인자에 `config --quiet`만 붙여 수행했다. Gradle과 Python 원자료는 이 작업트리의 `ATLAS_LOCAL` 아래 `out/issue-1333/verification-20261216T1059Z/`에 보존했다.

```sh
./gradlew --offline --no-daemon --max-workers=2 --console=plain \
  :Atlas-application:bootJar :Atlas-inventory-location:bootJar \
  :Atlas-application:compileTestJava :Atlas-inventory-location:compileTestJava
./gradlew --offline --no-daemon --max-workers=2 --console=plain :Atlas-application:test --rerun \
  --tests '*RemoteLocationClientTest' --tests '*RemoteLocationClientCellGuardTest' \
  --tests '*LocationReservationControllerTest' --tests '*ModuleBoundaryTest' \
  --tests '*ModularDataOwnershipTest'
python3 -B -m unittest discover -s load-tests/reservation-transport -p 'test_*.py'
export ATLAS_LOCAL="$PWD/.local"
OUT="$ATLAS_LOCAL/out/issue-1333/verification-20261216T1059Z"
javac --release 25 -d "$OUT/probe-classes" load-tests/reservation-transport/ProcessProbe.java
jar --create --file "$OUT/probe.jar" --manifest "$OUT/probe.mf" -C "$OUT/probe-classes" .
jar --list --file "$OUT/probe.jar"
TRANSPORT_AUDIT=1 bash load-tests/run-hot-sku-coordinator.sh --help
docker --context colima info --format 'cpus={{.NCPU}} mem={{.MemTotal}} cgroup={{.CgroupVersion}}'
docker --context colima ps --format '{{.Image}}'
```

### PostgreSQL 통합 검증

예약 서비스 34건과 이벤트 트리거 1건, 위치의 HTTP/2 4건과 재고 13건을 실행했다. 새 시험 5건은 잔여 9,999/10,000/10,001ms 경계와 두 클라이언트의 지연 응답 재시도다. 테스트 직후 첫 가드의 exit 6은 해당 시험의 Ryuk 정리 구간이었다. 직접 정리하지 않고 Ryuk 종료와 실제 가드 exit 0을 확인한 뒤 기능 스택을 시작했다.

```sh
./gradlew --offline --no-daemon --max-workers=2 --console=plain \
  :Atlas-application:test --rerun --tests '*LocationReservationServiceIntegrationTest' \
  --tests '*ReservationEventTriggerIntegrationTest' \
  :Atlas-inventory-location:test --rerun --tests '*InventoryLocationHttp2Test' \
  --tests '*InventoryReservationIntegrationTest'
```

## 코드 경계 검토

- 모듈과 이름: `Atlas-application`의 기존 예약 통합 시험에 사례 추가, 새 Java 패키지와 DTO 0개
- 거래 경계: 기존 서비스와 저장소 재사용, 요청 키와 lease 획득 및 트랜잭션 경계 유지
- API와 오류: 기존 URL, 상태, 재시도와 오류 코드 유지
- 설정과 스키마: 실험용 Compose와 합성 PostgreSQL만 변경, 프로덕션 설정과 Flyway 변경 0건
- 접근 로그 보정: 임시 스택에서 날짜 파일명 관찰, Spring Boot 4.1.2 설정 메타데이터의 `server.tomcat.accesslog.rotate` 사용
- 회귀 확인: 기준 커밋 대비 프로덕션 소스와 빌드 파일 차이 0개, `ModuleBoundaryTest`와 `ModularDataOwnershipTest` 통과

## 기능 재현과 GUI 증거

정본 부하 실험의 11 vCPU 및 10GiB 조건은 그대로 두었다.
A/B 각 1건/s 및 30초의 합성 기능 재현은 주문 접수, 실제 위치 전송과 재고만 확인하는 별도 절차다.
주문당 1개, 시작 재고 100개, 시작 뒤 50초 마감이다. admission gate는 꺼 두어 Redis가 없는 구성이며, 위치 재고는 PostgreSQL에서 대사했다.

| 조건 | 실제 접수와 위치 전송 | 마감과 재고 |
|---|---|---|
| A / `simple` | 202 응답 30건, 드롭 0, HTTP/1.1 예약 성공 30건 | 최초 RESERVED 30건, 가용 70 및 예약 30, 확정 0 |
| B / `jdk` 탐색 | 202 응답 31건, 드롭 0, HTTP/2.0 성공 30건과 HTTP/1.1 101 전환 1건 | 고정 30건 검사에서 중단, 마감 대사와 GUI 미완료 |
| B / `jdk` GUI 회차 | 202 응답 31건, 드롭 0, HTTP/2.0 성공 31건과 101 전환 1건 | 최초 RESERVED 31건, 가용 69 및 예약 31, 확정 0 |

A의 마감은 `1797425817131` epoch ms, 네 시계 비교의 최대 상한은 3.211ms 이하다.
A에서는 날짜가 붙은 원본 로그를 읽기용 별칭으로 분석했다. 설정 속성을 `server.tomcat.accesslog.rotate`로 고친 새 B 스택에서 `reservation.log` 생성을 확인했다.
첫 B는 Prometheus가 준비되기 전에 API 응답을 읽어 중단했다. 준비를 기다린 뒤 다시 실행하자 k6의 스케줄 끝점 때문에 31건이 접수됐다.
이를 고정된 30건 가정에서 제외했고, 예정 건수 ±1과 실제 시작, 응답, 마감, 재고 일치를 확인하는 후속 조건으로 바꿨다.

탐색 뒤 처음 마감 대사를 통과한 B 회차에서는 Grafana 기본 15초 간격 때문에 2초 원자료 중 3점만 그렸다.
좌우 빈 구간이 24% 및 11%로 8% 한도를 초과해 첫 이미지를 제외했다. GUI 회차는 실제 스크랩과 Grafana 최소 간격을 2초로 맞췄다.
새 PNG의 표본은 같은 세션의 앱에서 수집했다. A와 B는 기능 경로를 확인한 별도 회차이며, 제공 건수 차이를 성능 차이로 해석하지 않는다.

- B 마감: `1797427324186` epoch ms, 최대 시계 상한 3.348ms
- 표본: `atlas_inventory_location_calls_total{outcome="success"}`의 양수 원자료 24개, 1에서 31까지 증가
- 대사: 2초 간격 range API 값과 원자료 일치, 주문 완료와 재고는 PostgreSQL에서 별도 확인
- Prometheus 원자료 sha256 `2f97caab61fb420bdb376340c105efbebdede77bf2e2b4a809e3e4687a4edc67`
- 캡처: Grafana 공식 Image Renderer, 1600×720 PNG, 13:21:16.449~13:22:02.450 UTC
- 경계: `from=1797427276449`, `to=1797427322450`, 첫 표본과 마지막 표본의 범위 안
- 파일: `issue-1333-http2-functional-location-calls.png`, sha256 `080788d865e3a09ccc4f15bdf504c186b0d7db1024a2718f9a1fc4311e68572a`
- 공개 전 점검: 직접 열람, 오프라인 검사 exit 0, 계정과 토큰 및 로컬 경로 미노출

y축은 위치 서버 호출의 누적 성공 응답 수다. 101 전환을 더하지 않은 예약 완료 수와 재고는 위 표의 독립 검증 값이다.
이미지는 기능 검증의 증거이며 처리량, 지연 개선, CPU 비용의 측정 결과가 아니다. 실행 중단 없이 이 PNG를 생성하고 측정 순번을 반납했다.

```sh
RENDER_TZ=UTC RENDER_WIDTH=1600 RENDER_HEIGHT=720 \
  bash load-tests/evidence/render-panel.sh issue-1333-transport 1 \
  1797427276449 1797427322450 "$PNG"
PYTHONDONTWRITEBYTECODE=1 python3 -B "$EVIDENCE_CHECK" --offline --repo "$PWD" --files "$PNG"
```

## 미실행 검증과 한계

Colima는 4 vCPU와 6,198,632,448B로 사전 등록한 11 vCPU 및 10GiB보다 작다.
앞선 재시도에서 호스트 load 11.24가 가드 상한 8을 넘어 기동 없이 순번을 반납했다. GUI 회차는 가드 통과와 load 3.60 확인 뒤에 시작했다.
전체 `check`와 정본의 `pilot/pairs/faults/report`는 실행하지 않았다.
포화 속도와 CPU 비용, A/B 우위, 장애 수렴의 실험 결과는 미확인이다.

새 환경에서 앱과 JVM을 띄우기 전에 아래의 별도 RUN을 준비한다. 세션 중 소스, JAR과 환경은 그대로 둔다. 비정상 종료 뒤에는 증거를 보존하고 프로젝트 이름과 컨테이너 라벨을 대조한다. #1334, #1336, #1337과 같은 호스트에서 부하를 동시에 실행하지 않는다.

```sh
export ATLAS_LOCAL="$PWD/.local"
RUN="$ATLAS_LOCAL/out/issue-1333/$(date -u +%Y%m%dT%H%M%SZ)"
export TRANSPORT_AUDIT=1
bash load-tests/run-hot-sku-coordinator.sh --phase pilot --rates 300,150,75,50,25 --seed 20261216 --out "$RUN"
bash load-tests/run-hot-sku-coordinator.sh --phase pairs --pairs 10 --seed 20261216 --out "$RUN"
bash load-tests/run-hot-sku-coordinator.sh --phase faults --seed 20261216 --out "$RUN"
bash load-tests/run-hot-sku-coordinator.sh --phase report --seed 20261216 --out "$RUN"
unset TRANSPORT_AUDIT
./gradlew --no-daemon check
```
