# EXP-070: 컨테이너 장애 주입 시 예약 상태 정합성

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `40/s`, VU `64 threads`, S/P `-`

- 질문: 실제 JVM 3개 + PostgreSQL 3개 스택의 컨테이너 장애 시 주문·창고 상태 불일치 여부
- 대상: order DB, location 서버, location DB
- 질문: 복구 소요 시간
- 상태: 탐색 실험, 조건별 n=1(복구 시간만 n=2~3), 하네스 저장소 미반영(아래 "코드를 올리지 않은 이유")
- 날짜: 2026-11-24
- 관련: [EXP-064](EXP-064-location-fault-convergence.md), [EXP-053](EXP-053-inventory-location-failure-load.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [EXP-071](EXP-071-production-like-fault-injection.md)(운영 형태 스택에서 같은 질문을 Pumba로 반복)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 40/s |
| VU/thread | 64 threads |
| duration | 14s |
| dataset | 560 orders; stock 40/location |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | n=1 per fault; no resource limits |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 배경

- EXP-064·EXP-066: location을 `MockWebServer` 메모리 모델로 대체
- 이전 범위 밖: 모델(MockWebServer)의 실제 서비스 규칙 부합, 실제 DB/JVM/네트워크 결과
- 이 실험: 로컬 실제 스택으로 위 빈칸 보완

## 환경과 방법

- 호스트: Apple 실리콘 Mac, Colima Docker VM
  - 호스트 CPU·메모리 한도 미기록, 컨테이너 자원 한도 미적용
- 구성(Docker Compose, 로컬 전용)
  - application JVM 1개(`eclipse-temurin:25-jre`, 2026-11-24 main의 `bootJar`)
  - inventory-location JVM 2개(창고 A·B)
  - PostgreSQL 18.6 3개(order 1, 창고별 1), mailpit
  - application → 두 location HTTP 호출, 결제는 `disabled`
- 부하: 초당 40건 × 14초 = 총 560건
  - 경로: `POST /api/internal/order-inventory/reservations`, 주문마다 창고 A·B에 SKU 1개
  - 시작 시각 일정 속도, 스레드 64개
- 장애: 시작 3초 뒤 `docker pause`/`stop`/`kill`, 6초 뒤 `unpause`/`start`
  - `pause`: TCP 연결 유지·응답만 정지
  - `kill`: SIGKILL
- 감사: 실행 생성 SKU만 대상, order DB workflow 상태·두 location DB 예약 수량 `psql` 직접 집계
  - `RESERVED` 응답 요청의 최종 `RESERVED` 잔존 여부(`lost`)
  - order `RESERVED` 수와 location 보유 수 일치 여부
- 설정: 전부 기본값(Hikari 풀 10, connection-timeout 500ms, 복구 worker 활성, lease 30초)

## 결과: 컨테이너 장애 6가지(각 n=1, 560건)

| 장애 대상과 방식 | 장애 구간에 시작한 요청 | 클라이언트 결과 | 응답받은 예약 유실 | order 대 location 일치 |
| --- | --- | --- | --- | --- |
| order DB `pause` | 245 | 201 342, 503 218 | 0 | 342 = 342 = 342 |
| order DB `stop` | 253 | 201 284, 500 7, 503 269 | 0 | 285 = 285 = 285 |
| order DB `kill` | 256 | 201 280, 500 4, 503 276 | 0 | 282 = 282 = 282 |
| location B 서버 `kill` | 252 | 201 205, 202 355 | 0 | 560 = 560 = 560 |
| location B 서버 `pause` | 225 | 201 366, 202 194 | 0 | 560 = 560 = 560 |
| location B DB `kill` | 154 | 201 431, 202 129 | 0 | 560 = 560 = 560 |

- 일치 열: order `RESERVED` 수 = 창고 A 보유 수 = 창고 B 보유 수
- location 장애: `202 RETRY_PENDING` 응답 후 복구 worker 완료, 560건 전부 `RESERVED` 수렴, 대기 0.1~4.3초
- order DB 장애
  - `503` 요청: order DB workflow 행 부재·location 흔적 부재(DB 도달 전 거절)
  - `stop`·`kill` `500` 응답: order DB `RESERVED` workflow 1~2건 잔존(`stop` 285 대 응답 284, `kill` 282 대 응답 280)
  - 응답을 받지 못한 요청의 실제 성공 사례, 두 location 보유량과 정확히 일치
- `pause`: 장애 구간 요청 최대 6.19초 지연(Hikari 대기 후 실패)
- `stop`·`kill`: 약 0.5초 빠른 실패, 연결 거절과 응답 정지의 상이한 관측
- 응답 예약 소실: 6가지 모두 0건

## 발견: 복구 지연 10초(DNS 부정 캐시)

- 측정: order DB `kill` 직후 `start`, 첫 `201`까지 시간
  - `kill` 직후 또는 0.3초 뒤 `start`, 이후 0.5~0.8초 간격 요청
  - 두 측정의 대기 간격 상이

| 조건 | 첫 `201`까지 | 횟수 |
| --- | --- | --- |
| DB를 호스트 이름(`order-postgres`)으로 접속(기본) | 10.0초, 9.8초 | n=2 |
| DB를 컨테이너 IP(`172.25.0.4`)로 접속 | 0.2초, 0.3초, 1.3초 | n=3 |
| 호스트 이름 접속 + `networkaddress.cache.negative.ttl=0` | 0.5초, 1.3초, 0.2초 | n=3 |

- 재시작 전후 컨테이너 IP 동일(`172.25.0.4`, kill·stop 각 시도 확인)
  - 이름 해석 결과 불변, 재시작 직전·직후 이름 조회 실패의 JVM 캐시가 원인
- 해당 JRE `java.security`: `networkaddress.cache.negative.ttl=10`(컨테이너 내 직접 확인)
  - 실패 이름 조회 10초 기억·신규 연결 미시도 설명, 관측 10초 지연 일치
- IP 전환·부정 TTL 0: 지연 소멸, 두 개입 동일 효과 → 부정 캐시 가설 지지
  - 단, 측정·개입 축소 결론, JVM 내부 조회 실패 직접 관측(조회 로그) 0건
- 동일 부하(560건, `kill`) TTL 0 재실행: 종료 후 진행 중 workflow 소멸 대기 **21.1초 → 0.1초**(각 n=1)
  - `503` 수 276건·277건 유사
  - 지속 부하에서 첫 실패 후 풀·worker 재시도 상태 → 클라이언트 이득 작음, 차이 완전 설명 미실시
- TTL은 JDK 기본값 → 호스트 이름 접속 전 JVM 적용 대상
  - 영향 환경: 이름 조회 일시 실패(컨테이너 재시작, DNS 전환, 장애 조치)

## 결과: 네트워크 지연·손실(각 n=1, 560건)

- 방법: 대상 컨테이너 `eth0` 송신 `tc qdisc netem`(컨테이너 내 실행, `NET_ADMIN`)
  - 적용 확인: application 컨테이너 → order DB TCP 연결 5회 시간(적용 전 19ms, 지연 200ms 중 1,009ms, 해제 후 4ms)
  - 호스트 포트 포워딩 경유 연결: 지연 미관측, 방법 배제

| 조건 | 장애 구간에 시작한 요청 | 구간 내 결과 | 전체 결과 | 지연 p50/p95/max | 진행 중 소멸 대기 | 응답받은 예약 유실 | order 대 location |
| --- | --- | --- | --- | --- | --- | --- | --- |
| order DB 송신 지연 300ms±50ms, 13초 | 360 | `503` 351, `201` 9 | `201` 206, `503` 354 | 0.50초, 3.60초, 6.99초 | 27.5초 | 0 | 236 대 236 |
| location B 송신 패킷 손실 30%, 9초 | 264 | `201` 61, `202` 203 | `201` 355, `202` 205 | 0.23초, 3.12초, 3.24초 | 2.4초 | 0 | 560 대 560 |

- 지연 조건 `503` 354건 = 324건 + 30건
  - 324건: order DB workflow 행 부재(요청 거부)
  - 30건: 행 존재, order `RESERVED` 확정(order 236 = `201` 206 + 30)
  - 클라이언트 실패 인식과 예약 성립 요청의 공존
  - 동일 idempotency key 재요청 재생 여부는 미확정
- 지연 조건 `503`: 용량 계산 일치, 가설
  - DB 왕복당 300ms → 요청당 연결 0.3초 이상 점유
  - 초당 40건 → 동시 연결 12개 이상 요구
  - 풀 10개, connection-timeout 500ms
  - 요청당 DB 왕복 수·풀 대기 시간은 가정(측정 0건)
- 손실 조건: 실패 대신 `202 RETRY_PENDING` 접수, 전 workflow `RESERVED` 수렴
  - coordinator 설계대로 접수·수렴, 손실 비율 한계 탐색 미실시

## 증명 범위

- 증명
  - 이 스택과 조건의 order DB/location 서버/location DB 컨테이너 `pause`/`stop`/`kill` 중 응답 예약 소실 0
  - 주문·창고 상태 불일치 0
  - 메모리 모델 기반 [EXP-064](EXP-064-location-fault-convergence.md) 결론의 실제 서버 동일성
- 미증명
  - 조건별 n=1, 장애 구간 시작 요청 수·결과의 실행별 편차
  - PostgreSQL SIGKILL 후 데이터 디렉터리 재사용 크래시 복구 정합성
  - 이번 `kill`은 같은 볼륨 재시작과 커밋 행 보존만 확인, fsync 설정/WAL 손상은 설계상 제외
  - 네트워크 분리(양방향 부분 장애), CPU, 메모리 압박
  - 지연/손실은 두 조건만 n=1, 크기/비율/대상 조합 미확대
  - 이 실험은 `docker pause/stop/kill`·`tc netem`만 사용, Pumba 미사용([EXP-071](EXP-071-production-like-fault-injection.md)이 Pumba로 반복)
  - Kafka 중단: relay 미가동, [EXP-072](EXP-072-kafka-outage-relay.md)가 담당
  - 장애 구간 6초 단기, lease(30초) 초과 장애 동작은 EXP-066 메모리 모델 결과(복구 약 29초)만 근거
  - 호스트 자원 미통제, 처리량·지연 수치 일반화 불가
- 장애 구간 시작 요청 중 일부 성공(`pause` 23~27건, `stop` 2건, `kill` 1건)
  - 장애 시작 순간·요청 중첩 정도 제어 미실시

## 검증 상태

- 측정: 컨테이너 장애 6조건 각 n=1(560건), 네트워크 지연 / 손실 2조건 각 n=1, 복구 지연 n=2~3
- 계산: 지연 조건 `503` 354건 = 324(행 부재) + 30(행 존재), 236 = 206 + 30
- 가정: 지연 조건 용량 계산(DB 왕복 300ms, 풀 10, connection-timeout 500ms), 요청당 DB 왕복 수 / 풀 대기 시간은 측정 0건
- 설계상 제외: PostgreSQL 크래시 복구 정합성(같은 볼륨 재시작만 확인), 네트워크 분리, CPU, 메모리 압박, 6초 초과 장애
- 추가 검증: 운영 형태 스택 Pumba 반복은 [EXP-071](EXP-071-production-like-fault-injection.md), Kafka 중단은 [EXP-072](EXP-072-kafka-outage-relay.md)
- 운영 게이트: `networkaddress.cache.negative.ttl` 하향은 JVM 기동 설정 변경, 별도 ADR 대상

## 하네스 조건(결과 해석에 필요한 것)

- 부하: 14초 일정 속도, 장애 구간 **시작 요청 수** 기록
  - 40건을 0.2초에 전송 시 요청이 장애 전 종료 → 장애 구간 요청 0건, "유실 0건" 무검증
- `location_held`: 실행 생성 SKU만 집계, location DB 이전 실험 예약 혼입 방지
- 복구 지연 원인 후보: Hikari 풀 회복, lease 만료, 이름 조회 캐시
  - 컨테이너 IP 불변, IP 접속, 부정 TTL 0 개입 결과로 이름 조회 캐시만 잔존
  - 풀 상태·lease 만료 시각은 직접 측정하지 않음, 나머지 둘 배제는 설계상 제외

## 코드를 올리지 않은 이유

- 실행 도구(compose, 감사, 장애 주입 스크립트): 컨테이너 6개와 `docker`/`psql` 의존 로컬 실험용, CI 부적합
- 저장소 밖 보관, 구성/파라미터/감사 방법 문서 기록
- 저장소만으로 재현 불가

## 후속 제안(적용하지 않음)

- DB 접속 JVM `networkaddress.cache.negative.ttl` 하향
  - 수단: `java.security` 오버라이드(`-Djava.security.properties`) 또는 기동 시 `Security.setProperty`
  - 검증: 전자만 컨테이너 검증, 후자는 설계상 제외
  - 부작용: 이름 조회 실패 시 조회 빈도 증가(가정, 측정 없음)
  - 운영 설정 변경 = 별도 ADR 대상
- 조건별 반복 확대, 6초 초과 장애, 지연·손실 크기별 비교, 네트워크 분리 추가
