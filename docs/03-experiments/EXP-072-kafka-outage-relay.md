# EXP-072: Kafka 장애 시 relay 이벤트 유실과 응답 영향

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `30 reservations/s (~60 events/s)`, VU `VU 미해당: producer 1`, S/P `-`

- 질문: order DB 로그 → Kafka relay([ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md)) 운영형 스택에서 Kafka `pause`·`kill` 시 이벤트 유실 여부
- 질문: 중복·순서 뒤바뀜의 형태, 예약 요청 응답 영향, 복구 소요 시간
- 상태: 탐색 실험, 시나리오별 n=1, 하네스 저장소 미반영(아래 "코드를 올리지 않은 이유")
- 날짜: 2026-11-24
- 관련: [EXP-071](EXP-071-production-like-fault-injection.md)(같은 스택), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), 소비자 계약 EXP-067(PR #518)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 30 reservations/s (~60 events/s) |
| VU/thread | VU 미해당: producer 1 |
| duration | 70s |
| dataset | 2,100 reservations |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | n=1 per Kafka scenario |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 배경

- relay 안전성: 기존 확인은 단위·통합 테스트뿐
- `ReservationEventKafkaIntegrationTest`: 전송 강제 실패 시 cursor 유지·재시도 전체 전달 단언, 실패 묶음 중복 전달 단언
- 이전 범위 밖 조건: Kafka 실제 정지·사망, application 2대 동시 relay, 지속 부하
- 이 실험의 대상: 위 세 조건의 실제 동작

## 환경과 방법

- 구성: EXP-071 운영형 스택(nginx, application 2대, location 2대, PostgreSQL 3개) + Kafka 1대
  - Kafka: `apache/kafka:3.9.1` / KRaft 단일 노드 / 1 CPU / 768MiB / 재시작 정책 `unless-stopped`
  - relay: 두 application에서 활성
  - 토픽: 자동 생성, 파티션 1개, 복제 1개(`kafka-topics --describe` 확인)
- relay 설정: 기본값(묶음 500건, 폴링 0.2초, 전송 제한 10초, cursor lease 30초)
- producer: `acks=all`, 멱등 활성, 두 application의 동일 cursor lease 경쟁 → 한 쪽만 전송
- 부하: 신규 예약 초당 30건 × 70초 = 2,100건, 예약당 이벤트 2건 → 초당 약 60건, 장애 주입은 시작 15초 뒤
- 대조군: 40초, 1,200건
- 장애 시나리오
  - `pause30`: Kafka 30초 `docker pause`
  - `kill20`: SIGKILL 후 20초 뒤 `start`
  - `stop10x2`: 10초 `stop` 후 `start`, 15초 간격 2회
- 감사
  - workflow 이벤트 집합: order DB 읽기 + 토픽 처음부터 읽은 메시지 대조
  - 누락: DB 존재·토픽 부재
  - 예상 밖 메시지: 별도 집계
  - 중복: 동일 `workflowId`·`aggregateVersion`
  - 순서 뒤바뀜: 같은 키 첫 전달의 버전 역순 횟수
  - relay lag: 2초마다 `이벤트 로그 최대 seq - cursor`

## 결과

| 시나리오 | 장애 구간 | DB 이벤트 | 토픽 메시지(고유) | 누락 | 중복 | lag 최대 | 재개 뒤 lag ≤ 50까지 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| control | 미주입 | 2,400 | 2,400(2,400) | 0 | 0 | 11 | 미해당 |
| pause30 | 15.0~45.1초 | 4,200 | 4,289(4,200) | 0 | 89 | 1,586(표본) | 0.5초 이내 |
| kill20 | 15.0~35.3초 | 4,200 | 4,200(4,200) | 0 | 0 | 2,086 | 18.6초 |
| stop10x2 | 15.0~25.9초, 40.9~51.7초 | 4,200 | 4,200(4,200) | 0 | 0 | 843 | 6.3초 |
| app1kill | application 1을 15.0초에 kill, 25.2초에 start | 4,198 | 4,198(4,198) | 0 | 0 | 12 | 영향 0 |
| app2kill | application 2를 15.0초에 kill, 25.2초에 start | 4,200 | 4,200(4,200) | 0 | 0 | 13 | 영향 0 |
| pausekill1 | pause 15.0초, app1 kill 20.0초, start 30.3초, unpause 40.3초 | 4,198 | 4,210(4,198) | 0 | 12 | 1,834(표본) | **9.4초**(표본 간격 4초) |
| pausekill2 | 위와 같고 app2를 kill | 4,200 | 4,212(4,200) | 0 | 12 | 1,344(표본) | 1.1초 |

- 공통 결과: 전 시나리오 누락 0, 예상 밖 메시지 0
- 응답: 전 예약 요청 `201 RESERVED`(대조군 1,200건, 장애 시나리오 각 2,100건)
- 지연: p95 0.015~0.023초, 최대 대조군 0.143초·장애 시나리오 0.033~0.057초
- 요청 경로: 이벤트가 workflow 상태와 같은 트랜잭션으로 DB 적재 → Kafka 장애 무관
- lag 증가: 장애 중 초당 약 60건(`pause30` 60.1, `kill20` 60.2), 이벤트 생산 속도와 동일 → 장애 중 relay 전송 0
- 중복: `pause`에서만 발생
  - `pause30`: 89건(키 42개) 2회 도착
  - 그중 44건: 상위 버전 전달 후 하위 버전 재도착
  - 전체 15,089건 중 키별 첫 전달 역순 0건
  - 역순처럼 보이는 건 전부 중복 재전달
- 중복 원인 해석(가설)
  - `pause`: TCP 연결 유지·응답만 정지
  - 10초 제한 초과 → 실패 처리, cursor 미이동
  - broker 도달 요청은 해제 뒤 기록, relay는 같은 묶음 재전송
  - `kill`·`stop`: 연결 단절로 요청 미기록 → 중복 0
  - 코드 의도·테스트 단언("실패한 묶음은 중복 전달된다")과 일치
  - 결함 아닌 최소 한 번 전달의 모습
- application kill: 평소 영향 0, Kafka 정지 중에는 별개
  - `app1kill`/`app2kill` lag 최대 12/13, 대조군 11과 동일
  - 중복·누락 0
  - `502`: `app1kill` 1건(죽은 application 기전달 요청 추정, 미확정)
  - `app2kill`: 2,100건 전부 `201`
  - `pausekill` 두 실행: `502` 각 1건
- lease 동작(코드)
  - `ReservationEventServiceImpl.relay`: 묶음마다 `claimLease` 후 읽기, 전송, 성공 시 `advanceFenced` cursor 이동·lease 해제
  - 실패·빈 묶음: 즉시 `releaseLease`
  - 정상 lease 보유 시간 = Kafka 왕복, kill 순간 보유 확률 저하
  - Kafka 정지 시 전송 10초 제한 → lease 보유 시간 증가
- `pausekill1` 직접 관측
  - Kafka 정지 상태 app1 kill 후 해제 / lag 1,586에서 1,834로 상승 / 9.4초 뒤 10
  - `pausekill2`(app2 kill): 해제 1.1초 만에 회복
  - 죽은 application lease: 만료(기본 30초) 후 다른 replica 인계
  - 20.0초 사망 시 lease 만료 최대 약 50초, 관측 일치(lag 45.6초 정점, 49.7초 10)
  - lease 보유자 app1: 직접 관측 아님, 한쪽 지연 사실에서 추정(보유자 열 DB 부재)
  - 두 실행 중복 12건, 키별 첫 전달 역순 0건
- 복구 시간: 장애 종류 의존
  - `pause`: 해제 후 0.5초 내 lag ≤ 50(2초 표본, 최대 1,586, 해제 후 첫 표본 50 이하)
  - `kill`: `start` 시점부터 18.6초
  - 18.6초 구성: broker 기동, producer 메타데이터 재조회, relay 재시도 간격 혼재, 분해 미실시

## 증명 범위

- 증명
  - 이 스택과 조건의 `pause`(30초), `kill`(20초), `stop`(10초 2회) 동안 이벤트 누락 0
  - 지속 부하 중 클라이언트 응답 영향 0
  - 장애 후 전 이벤트 전달
  - 중복 가능, 하위 버전의 상위 버전 후 도착 포함
  - 소비자의 `aggregateVersion`과 `eventId` 중복·구버전 필터 부재 시 상태 역행 가능(소비자 계약 EXP-067)
- 미증명
  - 시나리오별 n=1, 중복 89건의 실행별 편차
  - 파티션 1개, 다중 파티션의 키별 순서·처리량은 설계상 제외
  - 장애 20~30초 단기, 장기 중단의 로그 적재(초당 약 60행 = 10분 약 36,000행)·복구 DB 부하는 추가 검증(아래 "후속 제안")
  - 소비자 부재, 토픽 독자는 감사용 콘솔 소비자뿐
  - lease 인계 n=1, 보유자 직접 관측은 하지 않음, 만료 인계 해석은 시각 일치 근거
  - lease 15초 축소 시 회복 단축 여부 미시험, EXP-071 application kill은 relay off 상태
  - Kafka·DB 동시 장애는 설계상 제외
  - 호스트 자원 미통제, 처리량·지연 절댓값 일반화 불가

## 검증 상태

- 측정: 시나리오 8개 각 n=1, 장애 시나리오당 약 4,200 이벤트, 대조군 2,400
- 계산: lag 증가 초당 약 60건 = 이벤트 생산 속도, 중복 89건 중 44건이 상위 버전 뒤 하위 버전 도착
- 가정: `pause` 중복 원인(10초 전송 제한 초과→cursor 미이동→같은 묶음 재전송) — 코드 의도와 일치하나 실행 중 직접 관측 0건
- 설계상 제외: 다중 파티션 키별 순서 / 처리량(파티션 1개 환경), 소비자 측 상태 역행, Kafka와 DB 동시 장애
- 추가 검증: 장기 중단 10분 로그 증가 / 복구 DB 부하, lease 15/30/60초 비교는 이 문서 "후속 제안"
- 가정: 호스트 자원 미통제로 처리량 / 지연 절댓값 일반화 불가

## 코드를 올리지 않은 이유

- compose/부하/감사 스크립트: Docker 소켓/Colima VM 의존 로컬 실험용
- 저장소 밖 보관, 문서에 구성/파라미터/감사 방법 기록
- 저장소만으로 재현 불가

## 후속 제안(적용하지 않음)

- lease 보유 중 사망 회복의 `lease-duration` 비례 여부 비교(15/30/60초)
  - 설정 문서의 "send-timeout보다 5초 이상 길게" 제약 내 적정값 근거
- 장기 중단(10분) 로그 증가·복구 DB 부하 측정
  - 로그 보관 정책 판단 근거
- `pause` 중복 조건 축소 검토
  - 후보: 전송 제한(10초)·producer 타임아웃 관계 조정
  - 효과는 측정하지 않음, 최소 한 번 전달 계약 → 중복 제거는 소비자 책임이 기존 설계 부합
