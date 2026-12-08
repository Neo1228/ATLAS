# EXP-071: 운영 근접 스택의 컨테이너 장애와 예약 상태

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `50/s`, VU `VU 미해당: harness not in repo`, S/P `-`

- 질문: 운영 근접 스택(nginx, application 2대, 자원 한도, 재시작 정책)의 컨테이너 장애
  - 장애 대상: order DB, location 서버, location DB, application
  - 확인 1: 응답받은 예약 유실 여부
  - 확인 2: 주문과 창고 상태 불일치 여부
  - 확인 3: 장애의 클라이언트 노출 형태
- 상태: 탐색 실험, 시나리오별 n=1(pool 크기 비교만 같은 시나리오 2회)
- 하네스: 저장소 미업로드(아래 "코드를 올리지 않은 이유")
- 날짜: 2026-11-24
- 관련: [EXP-070](EXP-070-real-stack-fault-injection.md), [EXP-064](EXP-064-location-fault-convergence.md), EXP-066(PR #515), [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 50/s |
| VU/thread | VU 미해당: harness not in repo |
| duration | 40s fault window |
| dataset | stock 1,000,000 per warehouse |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | 재측정 가능성/실행 단위 확인 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- `측정`: 시나리오별 n=1, 장애 9종 / 풀/지연 비교 3종, 표 13개 실행, 스레드 덤프 2회
- `계산`: 연결 점유 모델 16~24 왕복, 상한 (앱 수×풀)÷점유 시간, 관측 대 상한 0.09~0.10
- `가정`: 관찰 1 회복 지연 원인, 평균 왕복 수 입력, docker stats CPU 산출 방식
- `설계상 제외`: n=1 반복 / 오차, 네트워크 분리/CPU/메모리 압박, 6초/40초 초과 장애, 결제 연동, Kafka(EXP-072)
- `추가 검증`: 같은 시나리오 3회 반복, 풀 대기 시간 / 요청당 트랜잭션 수 시간축 기록

## 왜 했는가

- EXP-070 구성: application JVM 1개, 자원 한도 없음, 장애 수동 복구
- 확인 대상 1: 운영 근접 구성(복제본, 부하 분산, 한도, 재시작 정책)의 불변식 유지
- 확인 대상 2: 표준 장애 주입 도구의 동일 불변식
- 확인 대상 3: 장애의 클라이언트 노출 형태

## 도구 선택

| 후보 | 판단 |
| --- | --- |
| EXP-070의 직접 `docker pause/kill`과 `tc` | 시작, 종료 시각과 해제의 수동 정렬, 타인 재현 곤란 |
| Chaos Mesh | Kubernetes 필요, 이 저장소에 매니페스트 0개(추적 파일 965개), compose 파일 5개 |
| Toxiproxy([EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md)) | 프록시 경유 연결 한정, 프로세스 kill과 컨테이너 pause 표현 불가 |
| **Pumba 1.6.0**(선택) | Docker 컨테이너 대상 `kill`, `pause`, `netem`(지연·손실) 시간 지정과 자동 해제, 명령 한 줄 재현 |

- Pumba 방식: `docker kill`과 동일, 재시작 정책 미적용(아래 하네스 조건)

## 환경과 방법

- 호스트: Apple 실리콘 Mac, Colima Docker VM(8 vCPU, 12.6GiB, Docker 29.5.2)
  - VM 내 무관 컨테이너 19개, 유휴 상태(CPU 합 14%/800%)
  - 부하기: 호스트 Mac의 Python
- 구성(Docker Compose, 로컬 전용): nginx 1개 → application JVM 2대
- 다음 단계: order PostgreSQL 1개, inventory-location JVM 2대(창고 A, B)
  - 창고별 PostgreSQL 1개, mailpit
- compose CPU 한도 합 9.75, VM 8 vCPU 초과
  - application 1.5 CPU, 1280MiB ×2
  - location 1 CPU, 768MiB ×2
  - order DB 2 CPU, 1536MiB
  - location DB 1 CPU ×2, nginx 0.5 CPU
  - 한도 적용 확인: cgroup `cpu.max`
    - location 100000/100000, application 150000/100000, order DB 200000/100000
- 설정
  - Hikari 풀 10(application당), connection-timeout 500ms
  - PostgreSQL `max_connections=100`, `synchronous_commit=on`
  - 재시작 정책 `unless-stopped`
  - nginx 업스트림 `max_fails=2 fail_timeout=5s`, `proxy_read_timeout` 10초
  - 전달된 POST의 타 서버 재시도 배제(`non_idempotent` 미지정)
- 부하: 초당 50건, 신규 예약 70%, 취소 20%, 같은 idempotency key 재전송 10%
  - SKU: 실행마다 신규 생성, 창고당 재고 1,000,000
  - 장애 시점: 시작 15초 뒤
- 장애(Pumba)
  - `kill`, `pause --duration 40s`
  - `netem --duration 40s delay --time 250 --jitter 100`(order DB)
  - `netem loss --percent 20`(location A)
  - PostgreSQL 내부 크래시: 컨테이너 내 checkpointer 프로세스 SIGKILL
- 감사: 이 실행의 SKU만 대상, order DB workflow 상태와 두 location DB의 예약·재고 `psql` 직접 집계
  - `LOST`: `201 RESERVED` 응답 요청의 최종 `RESERVED` 부재
  - `NOT_CANCELLED`: 취소 확정 응답 요청의 실제 취소 부재
  - `replay_mismatch`: 같은 key 재전송 응답의 원본 불일치
  - 일치: order의 `RESERVED` 수와 location 보유 수
- 지표 정의: "마지막 오류" = 오류 응답 요청의 **시작 시각**(inject 기준)
  - `kill`, `crash`의 "장애 구간": inject 직후 3초(150건)
  - 나머지 장애 구간: 40초(약 2,000건)

## 결과(각 n=1, 장애 구간 응답)

| 시나리오 | 장애 | 장애 구간 응답 | 마지막 오류 | 응답받은 예약 유실 | order 대 location |
| --- | --- | --- | --- | --- | --- |
| control | 무장애 | 성공 140, `202` 10 | 8.8초(`503` 1건) | 0 | 1541 대 1541 |
| order-db-crash | order DB 내부 프로세스 SIGKILL | 성공 127, `500` 11, `503` 9, `202` 3 | 0.6초 | 0 | 1888 대 1888 |
| order-db-kill | order DB `kill`, 감독자 3초 간격 `start`(3.7초 뒤) | 성공 90, `500` 13, `503` 42, `202` 5 | 3.8초 | 0 | 1844 대 1844 |
| app1-kill | application 1대 `kill`(3.7초 뒤 `start`) | 성공 141, `502` 2, `202` 7 | 1.4초 | 0 | 1898 대 1898 |
| loc-b-kill | location B `kill`(약 6.9초 뒤 `start`) | 성공 147, `202` 3 | 40.3초 | 0 | 1917 대 1917 |
| loc-a-db-crash | location A DB 내부 프로세스 SIGKILL | 성공 134, `202` 16 | 23.5초(`503` 1건) | 0 | 1898 대 1898 |
| order-db-pause40 | order DB `pause` 40초 | 성공 146, `503` 1798, `502` 45, `504` 7, `202` 4 | 42.6초 | 0 | 1649 대 1649 |
| loc-b-pause40 | location B `pause` 40초 | 성공 138, **`202` 1852**, `503` 9 | 63.6초 | 0 | 2628 대 2628 |
| loc-a-loss | location A 송신 패킷 손실 20%, 40초 | 성공 222, `202` 1261, `503` 306, `504` 8, `502` 8 | 46.0초 | 0 | 2530 대 2530 |
| order-db-delay | order DB 송신 지연 250ms±100ms, 40초 | 성공 177, **`503` 1815**, `202` 8 | 47.3초 | 0 | 1770 대 1770 |
| order-db-delay, 풀 30 | 위와 같고 application 풀만 30 | 성공 367, `503` 415, **`502` 1002**, `504` 179, `202` 37 | 43.2초 | 0 | 2115 대 2115 |
| order-db-delay, 풀 30, 스레드 덤프 2회 포함 재실행 | 위와 같고 장애 중 SIGQUIT 2회 | 성공 359, `503` 438, `504` 221, `502` 233, `202` 24(1275건) | 38.5초 | 0 | 2558 대 2558 |
| order-db-delay 100ms±20ms, 풀 30 | 지연만 100ms | 성공 1320, `503` 70, `202` 65(1455건) | 41.9초 | 0 | 2648 대 2648 |

- 전 실행 공통 1: `NOT_CANCELLED` 0, `replay_mismatch` 0
- 전 실행 공통 2: 부하 종료 뒤 진행 중 workflow 0, `NEEDS_REVIEW` 0
- 전 실행 공통 3: 주문 수와 location 보유 수 일치
- `202` 성격: location 응답 지연 시 복구 worker 위임 접수, 최종 `RESERVED`나 취소로 수렴
  - 예: loc-b-kill 즉시 확정 1327건, 최종 `RESERVED` 1917건

## 관찰

- 관찰 1: `202` 경로의 location 장애 흡수, 회복 시간 > 장애 시간
  - loc-b-pause40: 요청 1999건 중 `202` 1852건(실패 아님, 접수)
  - `pause` 종료 뒤 오류 21.5초 지속(마지막 오류 63.6초, Pumba 종료 42.1초)
  - loc-b-kill: location B 재시작 약 6.9초, 장애 이후 구간 2850건 중 `202` 1859건, 마지막 오류 40.3초
  - 원인: `가정`(아래 후보 3개, 후보 검증 0건)
  - 후보: location JVM 기동 시간, location DB 경합(같은 구간 loc-a-postgres 피크 101%)
  - 후보 2: application HTTP 클라이언트와 스레드 적체
  - 후보 검증: 0건
- 관찰 2: order DB 지연의 클라이언트 노출 > `kill`/`crash`
  - 250ms 지연: 장애 구간의 91%(1815/2000)가 `503`
  - `kill`: 장애 구간 150건 중 55건(`500`+`503`) 실패, 3.8초 종료
  - 내부 크래시: 20건 실패, 0.6초
  - 해석: 느린 의존성 > 죽은 의존성
  - EXP-070 300ms 조건(`503` 351/360)과 같은 방향
- 관찰 3: 연결 점유 시간 설명 > pool 크기 단독 설명
  - EXP-070 가설: `503` = connection pool 고갈 후 500ms connection-timeout
  - 재실행: 풀 10→30, 같은 시나리오(풀 30 선행 실행은 Pumba 주입 실패로 무효, 폐기)
  - `503`: 1815건→415건
  - 성공: 177건→367건
  - 비율: 9%→18%
  - 실패 이동: 느린 `504` 179건, 즉시 반환 `502` 1002건
  - 재실행(스레드 덤프 포함): 성공 28%(359/1275), n=1, 반복 간 폭 큼
  - 스레드 덤프(장애 시작 약 20초, 33초 뒤 app1 SIGQUIT)
    - 요청 스레드 40개 중 29개가 PostgreSQL 소켓 응답 대기(모두 트랜잭션 안)
    - 대상: `LocationReservationRepository`의 `claim`, `updateLocation`, `findHeaderByWorkflowId`, `save`
    - 11개: 풀 연결 대기
    - 두 덤프 동일 수치, 29는 pool 크기 30에 근접
  - 정상 예약 1건: 같은 백엔드 연결에서 문장 23~26개(`log_statement` 6건 측정, BEGIN·COMMIT 8개 포함)
  - 무요청 시: 스케줄러와 복구 worker 초당 약 56문장(4초 223건)
  - 모델: 연결 점유 시간 ≈ 왕복 수 × 지연
    - `가정` 입력: 평균 왕복 수(혼합 부하 신규 70%, 취소 20%, 재전송 10%), 문장당 왕복 수
    - 가정: 평균 16~24회 → 250ms 지연 시 점유 4~6초
    - 상한: (application 수 × 풀) ÷ 점유 시간
    - 예측: 풀 10 3.3~5.0건/초, 풀 30 10~15건/초
    - 관측: 풀 10 (177+8)÷40초 ≈ 4.6건/초, 풀 30 (367+37)÷40초 ≈ 10.1건/초
    - 단서: 관측 뒤 맞춘 계산, 독립 검증 아님
  - 100ms 시험: 모델 예측 25~37건/초, 관측 (1320+65)÷40초 ≈ 34.6건/초
    - 교란: 지연 p50 4.77초, 폐쇄 루프 부하기 160 worker 상한 160÷4.77 ≈ 33.5건/초
    - 판정: 부하기 한계와 겹침, 모델 지지·반박 불가
  - 개방 루프 재시험 조건: 요청 시각 고정, 시작 지연 최대 0.01초
  - 조건 2: application 2대, 풀 10, order DB 송신 지연 40초
    - 단건 지연 기울기: 100/175/250ms 중앙값 1.99/3.38/4.80초(무지연 0.022초), 왕복 N 19.6/19.2/19.1(각 8건)
    - 상한: 20(2대 × 풀 10) ÷ 점유 시간 → 100ms 10.2건/초, 175ms 6.0건/초, 250ms 4.2건/초
    - 요청률 시험(각 40초, n=1): 4/8건/초 성공 100%
    - 위 조건의 중앙값 1.95/2.12초, 점유 1.96초
    - 15건/초: 성공 38%(5.7건/초)
    - 50건/초: 성공 2.1%(1.0건/초)
    - 175/250ms 50건/초: 성공 0.55/0.42건/초, 상한의 약 10%
    - 관측 대 상한: 세 지연 모두 0.09~0.10
  - 상한 초과 시: 처리량 상한의 10%까지 하락, 상한 정확 일치 의미 아님
    - 15건/초(상한 1.5배): 상한의 56%
    - 50건/초(상한 5배): 상한의 10%
    - 가설: 요청의 트랜잭션 다중 분할(`transactions.execute` 경계), 앞 단계 연결 점유 낭비
    - 가설 검증: 풀 대기 시간과 요청당 트랜잭션 수 `가정`(측정 0건)
  - 무효 실행: 250ms에서 성공 59% — `netem` 조기 종료(부하 40초 중 일부만 장애 구간)
    - 재실행 조건: 장애 지속 시간을 프로브 단계 길이에 맞춤, 부하 종료 시점 `netem` 생존 확인
- 관찰 4: 느린 DB의 업스트림 제외 → 장애 증폭
  - 풀 30: `502` 1002건, 지연 p50 0.007초(거의 즉시 반환)
  - 같은 시간 window(112초) nginx 로그: `no live upstreams` 1044건 = 클라이언트 `502` 1044건(1002+42)
  - `upstream timed out` 179건 = `504` 179건
  - 순서 1: 첫 `upstream timed out`
  - 순서 2: 타임아웃 29건 누적 → 5초 뒤 첫 `no live upstreams`
  - 해석: `proxy_read_timeout` 10초 초과 응답이 `max_fails=2` 충족, 두 application `fail_timeout` 5초 제외, nginx 즉시 거부
  - 단서: nginx 제외 규칙 해석, 제외 시작·해제 시각 직접 대조 미실시
  - 풀 10: `502` 0건, `504` 0건, 500ms 내 `503` 반환으로 제외 조건 미형성 추정, 로그 확인 0건
- 관찰 5: application 1대 장애의 부하 분산 흡수
  - `kill`: `502` 2건, 마지막 오류 1.4초
  - 잔여 실패: 전달 직후 끊긴 POST(재시도 없음)

## 이 결과가 증명하는 것과 아닌 것

- 증명 1: 위 장애 9종(대조군 1회 제외), 풀과 지연 비교 3종의 전 실행
- 증명 2: 예약 유실 0, 취소 확정 유실 0, 주문·창고 상태 불일치 0(표 13개 실행)
- EXP-070 결론과 동일: 복제본, 부하 분산, 한도
- 동일 조건 2: 무작위 혼합 부하(신규, 취소, 재전송)
- 미증명
  - 시나리오별 n=1, 응답 건수·시각의 실행 간 변동, 오차 미상
  - 같은 조건(풀 30, 250ms) 2회: 성공 18%와 28%
  - 부하기 폐쇄 루프(스레드 160개), 느린 응답 시 실제 요청률 초당 50건 미만(스레드 덤프 실행 1275건)
  - 장애 구간 건수의 실행 간 기준 불일치, 느린 응답 실행의 요청 감소
  - control 1회 `503` 5건, 기동 직후(JVM 예열 전)
  - 예열 스택과 control의 소음 기준 불대응, "마지막 오류" 수 초 이내 시나리오(crash, loc-a-db-crash)의 소음 구별 불가
  - 장애 시작·종료 시각 부정확: inject는 Pumba 기동 직전, 종료는 `fault_done`
  - 간격 초과: 40초 대비 2~8초(`pause` 42.1~43.5초, `netem` 45.2~48.0초)
  - 원인 후보: `netem` 헬퍼 컨테이너, `가정`(측정 0건)
  - 마지막 오류가 장애 종료 전인 실행: order-db-pause40 42.6초, loc-a-loss 46.0초, order-db-delay 47.3초
  - 의미: 해제 뒤 오류 미관측
  - CPU 피크 미해석: `loc-a-loss`의 `docker stats` 359%(한도 1 CPU), application 375%(한도 1.5), cgroup 한도 적용 중, 산출 방식 `가정`(docker stats와 application 수치 불일치)
  - PostgreSQL 크래시 = 프로세스 SIGKILL, 전원 차단·디스크 손상 미포함
  - checkpointer 종료 뒤 복구 시작~접속 수락 0.3초(별도 단건)
  - EXP-070 DNS 부정 캐시 10초 지연: 재확인·반증 모두 미실시
  - EXP-070 order DB `kill` 뒤 workflow 소멸 21.1초
  - 이 실험의 지표: 마지막 클라이언트 오류 시각(inject 3.7초 재시작, 마지막 오류 3.8초)
  - 신규 요청 경로 즉시 회복과 백그라운드 경로 지연의 설명 부재
  - 미포함 1: 네트워크 분리, CPU, 메모리 압박
  - 미포함 2: 6초, 40초 초과 장애, 결제 연동
  - Kafka 중단: relay 끔 상태, [EXP-072](EXP-072-kafka-outage-relay.md) 별도

## 하네스 조건(결과 해석에 필요한 것)

- Docker 29.5.2 `docker kill`(Pumba `kill` 포함): `restart: unless-stopped` 미재시작(`restarts=0`, exit 137)
- 컨테이너 내 PID 1 SIGKILL: 재시작(`restarts=2`)
- `kill` 시나리오: 감독자 스레드 3초 주기 `start`
  - 복구 시간 포함: 최대 3초 간격, 오케스트레이터 의존
- 감독자 없는 order DB `kill`: 컨테이너 사망 지속, 이후 2850건 전부 `503`(결과 제외)
- Pumba `netem`: 헬퍼 이미지 다운로드, 첫 실행 전 같은 명령 1회 예열
- `fault_done` 종료 코드 ≠ 0: `INVALID_RUN` 출력
  - 풀 30 첫 실행: Pumba exit 78("refusing to replace a foreign or stale root qdisc")
  - 이후 짧은 `netem` 2회: 모두 성공, "두 번째 주입 거부" 가설 기각, 거부 원인 미확정
  - 표 반영 조건: 실행 직전 root qdisc 기본값(`noqueue`), Pumba 컨테이너 부재 확인
- CPU 한도 합 9.75 > VM 8, 부하기 동일 호스트, 처리량·지연 절댓값 일반화 불가

## 코드를 올리지 않은 이유

- 대상: compose 파일, nginx 설정, 부하
- 대상 2: 감사, 장애 주입 스크립트
- 의존: Docker 소켓, `docker`, `psql`
- 의존 2: Colima VM, 로컬 실험 전용
- 제약: CI 안정 실행 대상 아님
- 보관: 저장소 밖, 구성, 파라미터, 감사 방법은 문서 기록
- 한계: 저장소만으로 재현 불가

## 후속 제안(적용하지 않음)

- 관찰 4 증폭 완화 비교 후보 1: nginx `max_fails=0`(수동 제외 해제), `proxy_read_timeout` 단축
- 후보 2: application 쿼리·트랜잭션 타임아웃, 요청당 문장 수와 트랜잭션 내 왕복 수 감소
  - 검증: 같은 입력 지연 시나리오, 성공 비율과 `502` 건수·`504` 건수 비교
  - 미상: 후보별 효과
  - 전제: 운영 설정 변경, 효과 측정 뒤 ADR 결정
- 상한 초과 붕괴 원인 분리: 가설은 요청 중 연결 미획득으로 앞 단계 점유 낭비
  - 측정: 풀 대기 시간, 요청당 트랜잭션 수의 시간축 기록
  - 비교: 연결 확보 후 작업 시작, 풀 포화 시 요청 거부
- 관찰 1 회복 지연 원인 측정: application HTTP 클라이언트 상태, location JVM 기동 시각, location DB 활성 연결 수
- 반복: 같은 시나리오 3회 이상, 분산 우선 확인
  - 현황: 시나리오 간 차이와 소음의 비교 근거는 control 1회뿐
