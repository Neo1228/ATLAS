# EXP-063: Redis gate fail-open 진단, 짝 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000/s`, VU `VU 미해당: EXP-060 paired baseline`, S/P `-`

- 질문 1: [EXP-062](EXP-062-admission-gate-paired-comparison.md)의 Redis 조건 2000/s 두 run의 gate `fail_open` 지연 원인
- 질문 2: 반환 경로(`confirm`/`release`)와 pending 반영 재시드 jar에서의 재현 여부
- 질문 3: 재현 실패 시 `fail_open` 발생 조건
- 질문 4: 보강 jar의 Redis gate와 precheck의 동일 조건 차이
- 관련: [EXP-062](EXP-062-admission-gate-paired-comparison.md), [EXP-060](EXP-060-hot-sku-admission-gate.md), [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [점검표](experiment-checklist.md)
- 상태: 단일 호스트 탐색 실험, 조건당 n=1~4
- 수치: 이 문서 run의 직접 측정값, 범위 밖 항목은 `설계상 제외` 또는 `가정` 표기
- 날짜: 2026-11-23(보강 jar 빌드 10:19 이후 실행, 분석 파일 11:05)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 2,000/s |
| VU/thread | VU 미해당: EXP-060 paired baseline |
| duration | 10s warmup + 30s |
| dataset | 1 SKU; stock 100 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | n=1-4; fail-open cause unconfirmed |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- 진단: `측정`(보강 jar 2000/s 30초 13 run, `fail_open` 0회, 단일 호스트)
- 짝 비교: `측정`(ABBA 4회+대조 2, 처리량 범위 겹침), knee는 `설계상 제외`
- 결함 주입: `측정`(timeout 5ms, 유효 1 run), 5ms~200ms 경계는 `설계상 제외`
- EXP-062 원인: `가정`(당시 WARN 클래스 / 로그 부재, 같은 빌드 재현 실패)
- `BREAKER_COOLDOWN`: `측정`(PT2S 한 점), PT0.5S / PT5S는 `설계상 제외`

## 요약

- 보강 jar Redis gate: 2000/s 30초 13회(진단 3, 가설 6, 짝 비교 4)에서 `fail_open` 0회
- 동일 13회 앱 ERROR 0줄, workflow 행 100. EXP-062의 `fail_open` 309·440회 **재현 실패**
- 명령 timeout 5ms 결함 주입: EXP-062 동일 증상 재현
- 증상 목록: `fail_open`↑/앱 ERROR↑/workflow 행 추가/k6 CPU 포화/처리량 하락
- 연쇄 1: Redis 명령 timeout → `fail_open`
- 연쇄 2: `fail_open`의 PostgreSQL 경로 부하, 이후 지연
- 대조 arm: 기본 timeout 조건
- EXP-062 두 run의 명령 timeout 원인: **확정 불가**. 당시 WARN 예외 클래스 미기록, 같은 빌드 재현 실패
- 짝 비교(ABBA 4회) 처리량: precheck 1974/s 대 Redis 1964/s, 차이 미검출
- 비용 카운트: Redis 우위. location 호출 0.0042 대 0.0133/요청, workflow 행 추가 0 대 약 28
- `COMMAND_TIMEOUT`: **PT0.2S 유지** 지지 자료만 존재, 변경 지지 자료 부재
- `BREAKER_COOLDOWN`: PT2S 한 점 측정, **미결**

## 설계

- 하네스: 같은 jar·compose 스택, run마다 새 프로젝트
- 조건: 2000/s, 워밍업 10초(100/s), 측정 30초, 재고 100 SKU 1개 및 location CPU 한도 2
- 코드 변경: 하네스 한정
- 설정 추가: `load-tests/compose-hot-sku-coordinator.yaml`과 `load-tests/run-hot-sku-coordinator.sh` 두 파일
- 설정 키: `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_COMMAND_TIMEOUT`(기본 PT0.2S)
- 설정 키: `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_BREAKER_COOLDOWN`(기본 PT2S)
- 기본값: 앱 기본값과 동일
- 값 형식: `PT<숫자>[S|M]`만 허용
- 설정 기록: run마다 `gate-config.txt`에 timeout, cooldown, k6 CPU 한도
- 검사: `shellcheck -S warning` 경고 0
- 관측 도구: [`load-tests/redis-gate/`](../../load-tests/redis-gate/)
- 수집 1: 1초 주기 앱 `atlas_order_admission_gate_total{result}`(actuator prometheus)
- 수집 2: Redis `INFO commandstats`(eval, exists 호출, usec)
- 로그: `docker logs -f` 앱 로그 수집
- run 종료: Redis `SLOWLOG GET 20`과 `INFO commandstats` 저장
- 시작 설정: `slowlog-log-slower-than` 2000µs 하향(기본 10000µs)
- 단계(실제 큐 순서):
  1. 진단: Redis, 기본 timeout, k6 CPU 1, 3회
  2. 가설: (a) `COMMAND_TIMEOUT=PT1S`(k6 CPU 1)와 (b) k6 CPU 2(기본 timeout) 교대, 각 3회
  3. 짝 비교(k6 CPU 2): `P R R P R P P R`(P=precheck, R=Redis) 각 4회
  4. 대조: P/P 2회(`p4-aa`), 큐 동봉 항목으로 그대로 보고
  5. 결함 주입: Redis, `COMMAND_TIMEOUT=PT0.005S`, k6 CPU 2, 2회 시도
  6. 결함 주입 제외: 1회는 k6 측정 중간 종료로 요약 부재
- 가설 선택: (b) 채택. 처리량 범위가 (a)보다 좁고 중앙값 상위
- 판정 한계: 두 가설 모두 `fail_open` 0, 감소 효과 판정 불가(해석 절)

## 환경

- 호스트: Apple M3 Pro, macOS 27.2.1, Colima VM 8 vCPU
- 호스트 자원: 13GiB, Docker 29.5.2
- 이미지 1: postgres:18.6, eclipse-temurin:25-jre(JDK 25.0.5)
- 이미지 2: redis:7.4-alpine, grafana/k6:2.3.0
- 저장소 HEAD: 9362d27
- 앱 jar: 이 커밋 이후 빌드(2026-11-23 10:19)
- 키 확인: `confirm`/`release`/pending 포함, 클래스 문자열 기준
- location jar: 기존 빌드
- 한도 1: app 3, order-postgres 2, location 2, location-postgres 1
- 한도 2: k6 1(진단, 가설 a) 또는 2(그 외), Redis 1, mailpit 0.25
- 한도 합계: 11.25(Redis 조건, k6 2) / 10.25(precheck 조건), VM 8 vCPU 초과
- 점검표 "합계 ≤ vCPU−2" 미준수
- 호스트 상태: 다른 작업과 공유, 측정 구간 평균 load1 4.3~12.5
- 동시 실행: 다른 작업 gradle, Docker 컨테이너
- 기록: 측정 직전 `uptime`과 구간 평균 load1을 run마다 저장
- k6 CPU 단위: `docker stats` 코어 단위 %, 한도 2 기준 환산은 2로 나눔

## 결과 1: 진단, fail_open 발생 지점 (n=3)

| 지표 | run 1 | run 2 | run 3 | 중앙값 (최소~최대) |
| --- | ---: | ---: | ---: | --- |
| completed/s | 1,944 | 1,924 | 1,962 | 1,944 (1,924~1,962) |
| dropped | 1,516 | 2,230 | 908 | 1,516 (908~2,230) |
| gate `fail_open` | 0 | 0 | 0 | 0 |
| 앱 ERROR 줄 | 0 | 0 | 0 | 0 |
| 추가 workflow 행(정상 100) | 0 | 0 | 0 | 0 |
| k6 CPU 평균/최대 (한도 100%) | 79.5/91.9 | 75.0/100.7 | 56.0/79.5 | 평균 75 (56~80) |
| Redis `eval` µs/호출 | 23.9 | 24.4 | 19.0 | 약 19~24 |
| 시드 경로 진입(`exists` 호출) | 190 | 234 | 180 | 약 180~234 |
| 느린 명령(>2ms) 건수 | 17 | 19 | 24 | 17~24 |
| 느린 명령 상위 20개 중 최대 | 5.0ms | 24.0ms | 8.3ms | 5.0~24.0ms |

- **시작 시점**: 시드 폭주(t=0)와 정상 부하 모두 `fail_open` 증가 0
- 1초 시계열: 워밍업 전후/측정 구간 내내 0
- 답 대상: 이 조건에서 "언제 시작하는가"의 답 부재
- 시드 폭주: 첫 평가 미시드(-1) 반환으로 시드 경로 진입 run당 약 180~234건
- 시드 경로 호출: `exists` 호출 수 기준, 전부 timeout 없이 종료
- 재시드: stock TTL 5초, 30초 구간 여러 번 통과
- 앱 WARN: run마다 정확히 1줄
- WARN 클래스: `ConnectionWatchdog`(lettuce 재연결 시도, "Connection refused")
- WARN 시점: k6 종료 후 약 6초, compose 종료로 인한 Redis 하강 로그
- gate WARN(`Admission gate unavailable`/`settle failed`): 0줄
- 서버 측 명령 시간(진단 3회): `eval` 호출당 평균 19~24µs
- `commandstats` 범위: 워밍업 포함 누적, 호출 59,239~60,516건
- >2ms 느린 명령: run당 17~24건(약 6만 호출 중)
- 상위 20개 최대: run별 5.0, 24.0, 8.3ms
- `slowlog` 범위: 서버 실행 시간만. 클라이언트 대기/큐잉/네트워크는 `설계상 제외`(slowlog 수집 범위 밖)

## 결과 2: 가설 검정 (각 n=3, 2000/s)

| 가설 | 바꾼 것 | completed/s | dropped | `fail_open` | k6 CPU 평균 (한도) |
| --- | --- | --- | --- | --- | --- |
| 기준(진단) | 미적용 | 1,944 (1,924~1,962) | 1,516 (908~2,230) | 0/0/0 | 75 (56~80) / 100% |
| (a) timeout 1초 | `COMMAND_TIMEOUT=PT1S` | 1,765 (1,691~1,967) | 6,975 (932~9,195) | 0/0/0 | 75 (50~86) / 100% |
| (b) k6 CPU 2 | `K6_CPUS=2` | 1,970 (1,940~1,977) | 829 (634~1,745) | 0/0/0 | 70 (40~71) / 200% |

- 두 가설 모두 `fail_open` 0: 방지 효과 판정 불가
- 관측 항목: 처리량 흩어짐뿐
- (a) 낮은 두 run(1765, 1691): `fail_open` 0, ERROR 0, workflow 행 추가 0에도 지연
- 해당 run load1: 8.9, 12.5(13개 Redis run 중 최고)
- 1924/s(load1 6.8)와 1931/s(5.0)도 낮은 편
- 호스트 부하 상관: 일관 관계 단정 불가, 원인 미규명
- (b): 기준과 범위 겹침(1940는 1924~1962 안)
- (b) 판정: 효과 단정 불가, 흩어짐 축소만 3단계 사용 근거

## 결과 3: 보강 jar 짝 비교 (k6 CPU 2)

run 순서별 개별 값

| 순서 | run | 조건 | completed/s | dropped | k6 CPU 평균/최대 (한도 200%) | 구간 load1 | 추가 workflow 행 |
| ---: | --- | --- | ---: | ---: | --- | ---: | ---: |
| 1 | p4-precheck-1 | precheck | 1,965 | 998 | 63.7/124.3 | 4.70 | 26 |
| 2 | p4-redis-1 | Redis | 1,967 | 941 | 50.2/108.9 | 4.92 | 0 |
| 3 | p4-redis-2 | Redis | 1,961 | 1,054 | 81.8/126.6 | 10.44 | 0 |
| 4 | p4-precheck-2 | precheck | 1,970 | 838 | 35.0/42.2 | 8.02 | 26 |
| 5 | p4-redis-3 | Redis | 1,979 | 510 | 60.1/112.5 | 7.01 | 0 |
| 6 | p4-precheck-3 | precheck | 1,977 | 653 | 39.6/64.7 | 4.26 | 30 |
| 7 | p4-precheck-4 | precheck | 1,982 | 497 | 43.2/51.9 | 4.49 | 33 |
| 8 | p4-redis-4 | Redis | 1,931 | 1,989 | 55.3/96.3 | 5.02 | 0 |
| 9 | p4-aa-1 | precheck | 1,937 | 1,838 | 63.0/117.2 | 7.92 | 27 |
| 10 | p4-aa-2 | precheck | 1,966 | 968 | 52.3/72.7 | 6.15 | 29 |

순서 1~8 ABBA 짝 비교, 9~10 precheck 대 precheck 대조

중앙값(최소~최대):

| 조건 | n | completed/s | dropped(요청 60,000) | 주문DB tx/요청 | location 호출(tx)/요청 | 추가 workflow 행 | k6 CPU 평균 (한도 200%) |
| --- | ---: | --- | --- | --- | --- | --- | --- |
| precheck | 4 | 1,974 (1,965~1,982) | 746 (497~998) | 0.0271 (0.0269~0.0275) | 0.0133 (0.0125~0.0146) | 28 (26~33) | 41 (35~64) |
| Redis | 4 | 1,964 (1,931~1,979) | 998 (510~1,989) | 0.0246 (0.0238~0.0256) | 0.0042 (0.0041~0.0044) | 0 (0~0) | 58 (50~82) |
| precheck(대조 2회) | 2 | 1,952 (1,937~1,966) | 1,403 (968~1,838) | 0.0277 (0.0266~0.0287) | 0.0140 (0.0139~0.0140) | 28 (27~29) | 58 (52~63) |

- 불변식: 전 run(진단 3, 가설 6, 짝 비교 10) RESERVED=100
- 응답: 201/409만(`other` 0), 비종결 workflow 0
- Redis 13회(진단 3, 가설 6, 짝 비교 4): gate `fail_open` 0, 앱 ERROR 0
- "추가 workflow 행" 정의: workflow 행 수 − 정상값 100
- completed/s 비: 중앙값 0.995(범위 0.974~1.007)
- P/P 대조: 두 값 차 1.5%, 잡음 범위
- dropped: 두 조건 요청 60,000건 대비 0.8~3.3%, 점검표 0.1% 기준 초과
- knee: 두 조건 offered load 근처로 `설계상 제외`(부하 탐색 범위 밖)
- 카운트 차이: 잡음 초과
- location 호출/요청: Redis 0.0042 대 precheck 0.0133(범위 비겹침, 약 3.2배)
- workflow 행: Redis 0, precheck 26~33
- 원인: precheck 음성 캐시 충전 전 통과 요청의 durable 경로 하강
- 주문DB tx/요청: Redis 0.0246 대 precheck 0.0271(범위 비겹침)

## 결과 4: 결함 주입, timeout 5ms (k6 CPU 2)

| 지표 | 값 |
| --- | ---: |
| completed/s | 268 |
| dropped | 49,900 |
| gate admitted / rejected / `fail_open` | 0 / 17 / 10,016 |
| workflow 행(정상 100) | 10,015 |
| 주문DB tx/요청 | 6.09 |
| location 호출(tx)/요청 | 1.03 |
| 앱 ERROR 계열 줄 | 205 |
| k6 CPU 평균/최대 (한도 200%) | 103/137 |
| 주문DB CPU 평균, location CPU 평균 | 96, 109 |
| 느린 명령(>2ms) 건수 | 0 (slowlog 길이) |
| 불변식 | RESERVED=100, 비종결 0, 201/409 외 응답 3건 |

- 앱 WARN 예외 클래스(이름만): `RedisCommandTimeoutException` 158줄, `RedisConnectionException` 1줄
- `RedisConnectionException`: 첫 요청 연결
- 나머지 WARN: `org.hibernate.orm.jdbc.error` 등 PostgreSQL 경로 과부하 로그
- `fail_open` 시계열: 측정 시작 1초 뒤부터 매초 증가
- 초별 값: 1초째 40, 2초째 457, 3초째 263, 4초째 597 …
- 일부 0인 초: 5/6/8초째 등
- 측정 전(워밍업, idle) 누적: 870회
- 5ms timeout: 부하 시작과 함께 즉시 발생
- 무증가 초 원인 1: breaker 쿨다운(2초) 동안 Redis 재시도 없는 즉시 통과 구간
- 무증가 초 원인 2: 시계열 샘플 간격(최대 2.8초 공백)
- Redis 서버 상태: 한가한 상태(Redis CPU 평균 14%, 느린 명령 0)
- 원인 추정: Redis 서버 지연이 아니라 클라이언트 timeout 한도(5ms)의 실제 응답 시간 미달
- 추정 근거: 클라이언트 지연 수집 0건(서버 실행 시간만)
- 같은 조건 두 번째 run: k6가 측정 약 21초 지점에서 요약 없이 종료(로그 70%에서 끊김)
- 두 번째 run 처리: 원인 미규명, 결과 제외
- n=1, 증상 유무: 방어 가능(대조 짝 비교 Redis 4회 `fail_open` 0)
- 크기(268/s, 10016회)는 절대값 사용 배제

## 해석

- **측정 항목**: 보강 jar 기본 timeout(200ms)에서 2000/s Redis 명령 timeout 0(13 run, `fail_open` 0)
- 추가 측정: WARN 클래스 timeout 0
- timeout 5ms 하향 시 EXP-062 증상 묶음 재현
- 증상 묶음 1: `fail_open`↑, 앱 ERROR↑, workflow 행↑
- 증상 묶음 2: 주문DB/location CPU↑, k6 CPU 포화, completed/s↓
- **추론 항목**: EXP-062 두 run도 같은 연쇄(명령 timeout → `fail_open`, 이후 PostgreSQL 경로)로 보는 해석이 가장 자연
- 규모 차이: EXP-062 `fail_open` 309/440회, workflow 행 409/540으로 이번 결함 주입(10016회, 10015행)보다 훨씬 작은 규모
- 형태 추정: 짧은 timeout 묶음 한두 번의 breaker 쿨다운(2초) 통과 형태, 지속 장애 아님
- 확정 한계: 당시 로그 부재로 **확정 불가**
- **재현 실패 이유 ①**: 당시 Redis 조건은 반환 경로/pending 반영 이전 빌드
- ① 검토: 그 빌드 Lua 스크립트가 더 가벼워 빌드 차이만으로 timeout 증가를 보기 어려운 구조
- **재현 실패 이유 ②**: 호스트 간섭. 당시 k6 CPU 평균 86~92%(한도 100%)로 포화, 호스트 공유 상태
- ② 검토: 이번 run에서는 load1과 처리량의 일관 관계 확인 불가(가설 a)
- **재현 실패 이유 ③**: 우연한 stall(GC, 컨테이너 CPU 쿼터 스로틀 등)
- 분리 실험: 세 원인의 분리 실험 미실시
- **breaker 구조 약점**: 코드 읽기 확인, 동작은 결과 4에서 관찰
- 약점 1: timeout 1회로 쿨다운 2초 동안 모든 요청 통과
- 약점 2: 2000/s에서 timeout 1회당 약 4000건의 PostgreSQL 경로 하강 허용
- 약점 3: 통과 요청은 기존(gate 없는) 경로 비용 그대로 부담
- 기존 경로 비용: 요청당 DB tx 약 6, 결과 4의 6.09
- **처리량 비교**: 보강 jar에서 Redis와 precheck는 2000/s에서 차이 미검출
- 미검출 한계: 두 조건의 offered load 부착 가능성(knee는 `설계상 제외`)
- 구분 항목: 비용 카운트
- 비용: Redis는 location 호출/durable 행 절감, 대가로 Redis 의존과 breaker 약점 부담

## 권장 기본값

- **`COMMAND_TIMEOUT`: PT0.2S 유지**
- 지지 자료: 13개 run gate `eval` 약 77만 번(`commandstats` 누적 합 769035, 워밍업 포함), timeout 0회
- 느린 명령(>2ms) 상위 20개 최대: slowlog 항목 수신 10개 run에서 2.1~50.1ms
- 분포: 2.1~24.0ms 7회, 39.9~50.1ms 3회
- 여유: 최대 50.1ms는 200ms의 4분의 1, 서버 실행 시간 기준 약 4배
- slowlog 미수신: 13 run 중 3 run(p4-redis-4, t3a-timeout1s-2, t3b-k6cpu2-1)의 마지막 샘플
- PT1S 상향: 개선 미검출. 가설 a, 중앙값 1765로 기준 1944 미달, `fail_open` 0
- 5ms: 폭주 유발
- 5ms~200ms 한계 지점: **미결**(미탐색)
- **`BREAKER_COOLDOWN`: 미결**
- 근거: PT2S 한 점 측정. 결과 4의 쿨다운 통과 구간 장기화 정성 관찰만 확인
- `설계상 제외`: PT0.5S, PT5S(이번 범위는 PT2S 한 점)
- 한계: 이 권장은 단일 SKU, 단일 앱 인스턴스, 단일 Redis 노드, 호스트 load1 4~12 조건의 값
- `설계상 제외`: 다중 인스턴스 동시 연결, timeout 분포

## 보강 설계안 (제안, 측정 0건)

fail-open 제거 대신 fail-open 발생 시 비용 제한 방향. 구현은 이 작업 범위 밖

1. **precheck 폴백** — breaker 열림 시 workflow 직행 대신 `PrecheckStockAdmissionControl` 경유
   - 구성: location 읽기 + 품절 음성 캐시
2. 폴백 이점: Redis 정상 시 낮은 location 호출, 장애 시 durable 쓰기 차단
3. 폴백 검증: `REDIS_KILL_AFTER`나 timeout 5ms 결함 주입에서 `fail_open` 구간 workflow 행/주문DB tx 비교
4. **계수 기반 breaker** — timeout 1회 대신 짧은 window N회 연속/비율 초과 시 개방
5. 계수 breaker 목적: 일시 stall 1회의 쿨다운 2초 전체 소모 방지
6. **통과 동시성 상한(bulkhead)** — 통과 요청 수를 세마포어로 제한해 PostgreSQL 경로 붕괴 방지
7. bulkhead 정책: 초과분은 짧은 대기 후 거절(503/409 재시도 안내), 정책 선택 미결
8. **관측 보강** — `fail_open`을 사유(`timeout`, `unseeded`, `breaker_open`)별 태그로 분리
   - 이번 구분 수단: 로그 WARN 클래스
   - 2026-11-26 구현: 총계(`atlas.order.admission.gate{result=fail_open}`) 유지, 사유별 계수기 추가
   - 계수기 이름: `atlas.order.admission.gate.fail_open{reason=breaker_open|unseeded|timeout|error}`
   - 이름 분리 이유: 총계 태그 변경 시 `load-tests/redis-gate/analyze.py`의 `result` 라벨당 단일 값 읽기 파손
   - `breaker_open`/`error` 확인: 연결 불가 Redis 시험
   - `timeout` 확인: Lettuce `RedisCommandTimeoutException`, Redis `CLIENT PAUSE` 서버 정지 시험
   - 변이 확인: 두 시험 모두 포함
   - `unseeded` 확인: 자동 시험 부재. 결정적 유발 방법 미발견, 시드 직후 키 소멸 경쟁에서만 발생

## 남은 과제 (이 실험 범위 밖)

- 결함 주입 timeout 5ms 재시도(1회 k6 조기 종료 제외), 5ms~200ms 경계 탐색. `설계상 제외`
- `BREAKER_COOLDOWN` 다른 값(PT0.5S, PT5S) 비교. `설계상 제외`
- 샘플러 미가동 대조 run, 다수 SKU, 다수 앱 인스턴스, 처리량 knee(2000/s 초과) 측정. `설계상 제외`
- 보강 설계안의 precheck 폴백, 계수 기반 breaker, bulkhead 구현/검증. 미착수(정책 선택 미결)
- 사유별 계수기: 2026-11-26 구현 완료
- 점검표 n≥5 반복, 부호 검정, 신뢰구간. `설계상 제외`(탐색 조건 n=3~4)

## 한계

- 조건당 n: 진단 3, 가설 각 3, 짝 비교 4+4(대조 2), 결함 주입 유효 1
- 통계: 신뢰구간/부호 검정 미실시
- 점검표 n≥5(효과 30% 미만이면 10 이상) 미충족
- 순서: 고정 ABBA. 호스트 공유로 load1 4~12.5 변동, 시간 추세/호스트 부하 직접 통제 실패
- 샘플러 비용 미비교: Redis 팔만 `docker exec redis-cli INFO` 호출 초당 3회 추가(precheck 조건 없음)
- 대조 부재: 샘플러 미가동 대조 run 부재. Redis 조건 불리 방향 비대칭, 크기는 `가정`
- CPU 한도 합: VM vCPU 초과(10.25~11.25 대 8)
- k6 CPU 한도: 진단/가설 a 1, 나머지 2
- 짝 비교 k6 CPU: 최대 코어 환산 127%로 한도 2 대비 63%, 평균 최대 82%(한도 2 대비 41%)
- 워밍업: 10초, 100/s로 점검표 권장(목표의 50%, 30~60초) 미달
- 측정: 30초, 5초 버킷 정상상태 확인 미실시
- 재시드: stock TTL(5초), 구간 포함(시드 경로 진입 수 확인)
- 미기록: Hikari 풀 변동, checkpoint 포함 여부
- 표본: 재고 100 단일 SKU, 요청의 99.8% 이상 설계상 거절
- `설계상 제외`: 다수 SKU, 꼬리 SKU gate 오버헤드. 단일 SKU는 "메커니즘 확인" 한정
- dropped: 두 조건 모두 0.1% 기준 초과
- completed/s: offered 2000 부착으로 knee 이하 차이 구분 불가
- p99: 드롭 반복 제외 완료분 값으로 표 미수록(결함 주입 p99 11.5초도 같은 이유의 하한)
- 결함 주입 두 번째 run: k6 비정상 종료로 제외
- 느린 명령 통계: 서버 실행 시간만. 클라이언트 지연(lettuce 대기, 스레드 큐잉)은 `설계상 제외`(slowlog 범위 밖)

## 주장 등급

| 주장 | 등급 | 근거 |
| --- | --- | --- |
| Redis gate workflow 행 100(추가 0), precheck 26~33 추가 | A | 결정론적 카운트, 짝 비교 8 run 전부 |
| location 호출/요청 0.0042 대 0.0133, 약 3.2배(n=4+4) | A(카운트) | 호출 수 카운트. 배율은 이 단일 SKU 조건 한정 |
| 불변식(오버셀 0, RESERVED=100, 비종결 0) | A | 유효 run 20개 전부(결함 주입 run은 201/409 외 응답 3건 있음) |
| timeout 5ms의 `fail_open` 연쇄, EXP-062 증상 묶음 재현 | A(정성적 메커니즘) | 대조 arm(기본 timeout)에서 증상 0 |
| 기본 timeout 200ms, 2000/s 13 run 동안 timeout 0 | A | gate 카운터와 WARN 클래스 |
| Redis와 precheck의 2000/s 처리량 차이 미검출 | B(하한/상한만) | 범위 겹침, A/A 잡음 1.5%, offered 부착 |
| EXP-062 `fail_open`의 명령 timeout 원인 | 추정 | 당시 로그 없음, 재현 실패 |
| 최적 timeout 값 | 주장 배제 | 5ms와 200ms, 1초 3점만 측정 |
| 처리량 절대값, p99, 개선 퍼센트 | C | 사용 배제 |

## 재현

```bash
GATE=redis RATES=2000 DURATION=30s \
  LOCATION_CPUS=2 K6_CPUS=2 \
  load-tests/run-hot-sku-coordinator.sh
# 변형: GATE=precheck
#       ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_COMMAND_TIMEOUT=PT0.005S   (결함 주입)
#       ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_BREAKER_COOLDOWN=PT2S      (기본값)
```

결과 원본은 로컬 디렉터리(Git 제외)의 `redis-failopen/exp061/<라벨>/`(`analysis.json`/`series.csv`/`app.log`/`redis-slowlog.last`)와 각 run의 k6 요약에 있어 저장소만으로는 재현·검증 불가. 디렉터리 이름 `exp061`은 작업 당시 이름이며 [EXP-061](EXP-061-event-log-fanout-and-replay.md)과 무관. 집계 도구는 `load-tests/redis-gate/`의 `aggregate.py`, `analyze.py`, `sampler.py`

## 정정

- 정정: 구 `PrecheckStockAdmissionService`는 현재 `PrecheckStockAdmissionControl`
