# EXP-218 위치 예약의 완료 처리량과 전송 비용

- [#1333](https://github.com/Neo1228/ATLAS/issues/1333) · [계획·근거·판정표](../plans/issue-1333-reservation-http-transport.md) · 기준 `5d9d63ac27686c341274003c651ff2b2214ff9a0`
- **상태: 하네스 작성. 빌드·테스트·서버 기동·부하·장애 주입·측정 실행하지 않음.** 결과 미정, 기본값 `simple` 유지.
- S3/P2는 [EXP-214](EXP-214-low-level-communication-protocol-evaluation.md)의 내부 위치 예약 시나리오 분류다. 아래 숫자는 별도 표기가 없으면 **추정 실험 입력 또는 목표**이며 실제 사용량·운영 용량이나 예상 개선률이 아니다.

## 문제와 기준선

접수는 끝났지만 재고가 확보되지 않은 주문이 쌓이면 구매자는 기다린다. [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md)의 202를 완료로 세면 전송 최적화가 이 대기시간과 자원 비용을 줄였는지 알 수 없다. [ADR-0194](../02-decisions/adr/ADR-0194-http-request-total-deadline.md) 뒤 두 설정 모두 같은 JDK HTTP 팩터리다. A는 HTTP/1.1 강제, B는 HTTP/2 선호다. 운영 설정을 바꾸지 않고 같은 두 애플리케이션 JAR로 비교한다.

첫 반증은 위치 예약 POST의 동시성이다. 같은 예약 poll은 순차 실행이라 동시 POST가 관측되지 않을 수 있다. 이때도 효과가 없었다는 판정은 유용하지만 CPU 차이를 다중화의 효과로 단정할 수 없다. worker 증설이나 gRPC 도입은 비교 변수를 더하므로 이번 범위에서 제외했다.

## 변경과 실험 경계

| 구성 | 책임과 확인 지점 |
|---|---|
| [기존 진입점](../../load-tests/run-hot-sku-coordinator.sh) · [k6](../../load-tests/hot-sku-coordinator.js) | `TRANSPORT_AUDIT=1`만 전용 실행기로 분기한다. 기존 종료 코드 무시, 조기 정착, 공유 계측 정리 로직을 통과하지 않는다. 도착 순번으로 합성 키·주문 ID를 만들며 한 회차의 각 논리 요청은 한 번만 보낸다. |
| [run.py](../../load-tests/reservation-transport/run.py) · [stack.py](../../load-tests/reservation-transport/stack.py) | 로컬 소켓과 여유 자원 확인, 배타 실행, 고유 Compose 프로젝트, 소스·JAR·VM·이미지·한도 고정, 각 구간 증거 저장. 한 쌍은 동등한 입력이나 프로젝트·DB·JVM은 각각 새로 생성한다. |
| [Compose override](../../load-tests/reservation-transport/compose.audit.yaml) · [ProcessProbe](../../load-tests/reservation-transport/ProcessProbe.java) | 합성 주문 PG에만 커밋 시각을 켠다. 두 JVM에 같은 premain을 마운트해 누적 CPU·주 풀 대기·heap·GC·cgroup v2 제한 시간을 기록한다. 기동 세대별로 구분한다. 시간만 반환하는 별도 포트는 내부망과 임시 loopback 바인딩뿐이다. JMX 원격 노출, 클래스 변환, 애플리케이션 JAR 포함 없음. |
| [audit.sql](../../load-tests/reservation-transport/audit.sql) · [analyze.py](../../load-tests/reservation-transport/analyze.py) | 두 DB를 독립된 읽기 문장으로 내보낸다. 주문 이벤트의 버전·커밋과 위치 예약 ID·키·재고를 로컬에서 대사한다. 마감 뒤 커밋도 원자료에는 남기되 비용 분모에서 제외한다. |
| [faults.py](../../load-tests/reservation-transport/faults.py) · [분석기 고정 데이터](../../load-tests/reservation-transport/test_analyze.py) · [예약 통합 시험](../../Atlas-application/src/test/java/com/atlas/order/LocationReservationServiceIntegrationTest.java) | 실제 위치 POST의 정상·경합·판매 소진·재시작·버전 폴백, 2초 지연 복구와 TTL 9,999/10,000/10,001ms를 정적 시계로 분리한다. |

## 환경과 재현 순서

이 작업트리 루트에서 Python 3.10 이상, JDK 25(기본 JDK가 다르면 PATH를 이 명령 세션에서만 설정), Compose v2, 독점 로컬 Docker Unix 소켓과 cgroup v2를 권장한다. 앱 3 CPU/2GiB, 위치 1/1GiB, 주문 PG 2/2GiB, 위치 PG 1/1GiB, Mailpit 0.25/128MiB, k6 1/3GiB. 계산한 CPU 합계 8.25와 여유 2를 반영해 11 vCPU 이상, 메모리 10GiB 이상에서만 진행한다. 다른 컨테이너가 있으면 소유자와 조율해 별도 환경을 쓴다. 타 프로젝트 종료·볼륨 정리 금지.

아래는 **후속 검증 명령이며 실행하지 않음**이다. 깨끗한 현재 브랜치와 같은 커밋에서 두 JAR을 새로 생성한다. `RUN`은 아직 존재하지 않는 경로여야 한다. 명령 사이에 소스·환경·커밋·JAR을 바꾸지 않는다.

```sh
./gradlew --no-daemon :Atlas-application:bootJar :Atlas-inventory-location:bootJar
python3 -B -m unittest discover -s load-tests/reservation-transport -p 'test_*.py'
RUN="$PWD/.local/out/issue-1333/$(date -u +%Y%m%dT%H%M%SZ)"
export TRANSPORT_AUDIT=1
bash load-tests/run-hot-sku-coordinator.sh --phase pilot --rates 300,150,75,50,25 --seed 20261216 --out "$RUN"
bash load-tests/run-hot-sku-coordinator.sh --phase pairs --pairs 10 --seed 20261216 --out "$RUN"
bash load-tests/run-hot-sku-coordinator.sh --phase faults --seed 20261216 --out "$RUN"
bash load-tests/run-hot-sku-coordinator.sh --phase report --seed 20261216 --out "$RUN"
unset TRANSPORT_AUDIT
./gradlew --no-daemon check
```

1. **탐색:** 1개 SKU에 재고 1,000,000개, 주문당 1개, 앱·위치·발생기 각각 1개, 조회·callback·gate 없음. 별도 SKU에서 재고 부족 경로 5초와 성공 경로 60초(`ceil(rate/2)`)를 예열한다. 대기열을 비우고 동일한 125초를 더 기다려 예열분의 만료와 잔고를 확인한다. 재고가 돌아오면 12초를 더 두고 마지막 10초의 유휴 CPU를 별도 기록한다. 미종결이 계속되면 해당 속도를 포화로 남긴다.
2. **측정:** 초당 300→150→75→50→25건 순으로 120초 입력, 추가 60초는 새 주문 없이 관찰한다. 300 VU 선할당, 최대 500. 두 조건의 완료 5초 버킷 전후 절반 차이 <5%, 마감 미종결 0, 드롭 <0.1%, 표본 생성기 CPU 평균·최대 각각 ≤80%, 필요한 VU ≤500인 가장 높은 공통 속도를 고정한다. 임계점에 걸리면 별도 사전 등록으로 더 낮은 속도를 검증한다.
3. **비교:** A 계측 끔/켬 1쌍, A/A 3쌍, 시드로 섞은 AB·BA 5쌍씩이다. 끔은 시계와 집계만 남기고 개별 요청·접근 로그·JVM 주기 샘플·호스트 샘플러를 끈 상태다. 완전 무계측과 동치가 아니다. 접수 p99 절대 변화율 >10% 또는 완료율 차이 >0.5%p, 드롭·포화가 감지되면 판정을 보류한다. 잘못된 증거는 쌍 단위로 한 번만 같은 순서로 재시도하고 제외 사유를 보존한다. 정합성 위반은 중단하고 응답 오류와 포화는 좋은 회차만 남기기 위해 제외하지 않는다.
4. **장애:** 별도 테스트와 합성 스택만 사용한다. 동일 키 동시 전송과 다른 본문 거부, 마지막 수량 1개에 두 주문, 동일 키 재시도를 대조한다. 재시작은 격리된 주문 DB에서 첫 RESERVED 기록만 롤백하는 실험 전용 트리거로 원격 성공·주문 미확정 경계를 만든다. lease 잔존과 위치 예약 한 건을 먼저 확인한 뒤 주문 앱만 재시작하고 최종 workflow와 위치 효과를 확인한다. B에서 h2c를 끈 음성 대조는 HTTP/1.1로 관찰되어야 한다. 주 비교에서는 같은 결과를 유효한 B로 인정하지 않는다.
5. **보고:** `report`는 세션과 양쪽 입력, 원자료 재계산, 완료된 쌍과 장애 대조를 요구한다. `review-only`도 전환 결정이 아니다. 환경·형상 변경 또는 중단 후에는 기존 증거를 보존하고 새 RUN으로 다시 시작한다. 배타 잠금은 로컬 포트 33371의 bind만 사용하고 프로세스 종료 시 해제된다. 비정상 종료로 남은 경우 manifest의 프로젝트 ID와 컨테이너 라벨을 먼저 대조한다.

## 검증 기준과 증거

- `S`는 k6 시나리오의 실제 시작, `C=S+180초`. `offered=고유 입력+드롭`. 시작·드롭 합은 도착 스케줄 끝점의 ±1건까지 허용하되 시작·종료·상태 합계는 일치해야 한다. 네트워크 오류도 영속화될 수 있어 입력을 왼쪽에 두고 POST 결과와 업무 상태를 교차 집계한다. 최초 예약 커밋까지 p50·p95·p99, `C`에서 미완료인 수와 최고 연령, 120초 내 지속 완료율, 마감까지 완료율을 분리한다.
- `R`은 C까지 최초 RESERVED에 도달한 고유 workflow 수다. 비용 단위는 `(ΔappCpuNs + ΔlocationCpuNs) / (1,000,000 × R)` core-seconds/완료 1천 건이다. S와 C 양쪽의 1초 표본을 보간하고 최저·최고 민감도도 저장한다. R=0·시계 불확실성 >5ms·CPU 리셋·2초 초과 공백·부팅 세대 변경은 판정 보류다. JVM·k6 간 왕복과 호스트 기준 주문 PG·JVM 왕복의 상하한을 합산한다.
- 접근 로그는 합성 위치 키로 대사한다. `%H`가 실제 예약 POST에서 A=HTTP/1.1, B=HTTP/2.0인지 확인한다. 포트별 동시성은 종료를 먼저 처리하며 1ms 미만 구간은 중첩의 증거로 쓰지 않는다. 클라이언트 선호 설정이나 health GET은 증거가 아니다.
- 위치의 단일 스냅샷에서 초기 수량 = 가용 + 예약 + 확정, 확정 0, 음수 0, 활성 예약 수량 = 예약 잔고를 검사한다. 만료·해제된 최초 완료도 R에 반영한다. 장애·지연으로 늦게 들어온 효과를 임의로 되돌리지 않는다.
- 비용 절감률 쌍별 중앙값 ≥10%, 10,000회 쌍 복원추출 95% 구간 하한 >0, p95·p99 악화 중앙값 ≤5%·10%, 완료율 손실·오류율 증가 ≤0.5%p가 목표다. A/A 잡음, 순서별 방향 역전, 반복된 보호선 위반 또는 포화가 있으면 미확정이다.
- `session.json`, `pilot.json`, `assignment.json`과 `<pair>/attempt-N/<순서>-<조건>/`의 manifest·요청 CSV·이벤트·재고·접근 로그·JVM CSV·DB/발생기 표본·상태 판정을 함께 보관한다. `faults/`는 별도 JUnit XML과 시나리오 결과다. 자격증명·응답 본문·실사용자 데이터는 증거에 쓰지 않는다.

## 결과와 한계

**실행하지 않음.** 완료 처리량, 비용 변화, 포화 속도와 장애 수렴 여부는 미확인이다. 정적 문법 확인만으로 Docker 이미지의 접근 로그 형식, Hikari MBean·Prometheus 지표 노출, k6 CPU 여유, 5ms 시계 상한 충족, 테스트 통과를 주장하지 않는다. 한 호스트의 실험이며 쌍 사이 CPU 잡음, 스케줄러 대기와 모니터링 오버헤드를 분리해 검토해야 한다. #1334·#1336·#1337과 동일 장비에서 동시에 부하를 실행하지 않는다. 기본값 변경은 유효한 대조와 별도 결정이 필요하다.
