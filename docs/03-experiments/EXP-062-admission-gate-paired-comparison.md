# EXP-062: 품절 음성 캐시와 Redis gate 교차 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `1,000 and 2,000 orders/s`, VU `VU 미해당: EXP-060 paired baseline`, S/P `-`

- 질문: 같은 세션과 조건에서 precheck(품절 음성 캐시)와 Redis gate의 처리량·비용 차이, 이 호스트의 run 간 잡음
- 관련: [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [EXP-060](EXP-060-hot-sku-admission-gate.md), [점검표](experiment-checklist.md), [ADR-0068](../02-decisions/adr/ADR-0068-external-research-direction-review.md)
- 상태: 탐색 실험, 팔당 3~6회, 단일 호스트
- 보강: EXP-060의 약점(세션이 다른 기준선, gate 실행이 도착률당 1~2회)을 점검표대로 보완한 설계
- 날짜: 2026-11-23(결과 파일 시각 09:46까지)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 1,000 and 2,000 orders/s |
| VU/thread | VU 미해당: EXP-060 paired baseline |
| duration | 10s warmup + 30s |
| dataset | 1 SKU; stock 100 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | Baseline from another session; CPU overcommit |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 설계

- run마다 새 compose 스택, 같은 세션
- 순서: 1,000/s `A B B A B A A B A B B A`, 2,000/s `A B B A B A`(A=precheck / B=Redis)로 교차
- A/A 대조: precheck를 2,000/s에서 연속 2회 추가
- 회차: 1,000/s 12회 / 2,000/s 6회 / 대조 2회 / 합계 20회
- 환경: Apple M3 Pro, Docker VM 8 vCPU
- 컨테이너 CPU 한도: app 3, order-postgres 2, **location 2**(EXP-060은 1)
- 나머지 CPU 한도: location-postgres 1, k6 1, Redis 1
- CPU 한도 합계가 VM vCPU 초과(precheck 9.25, Redis 10.25)
- 입력: 재고 100인 SKU 1개, 워밍업 10초, 측정 30초
- 도착률: 1,000/s와 2,000/s
- 반복: 1,000/s는 팔당 6회, 2,000/s는 팔당 3회(남은 블록은 시간 때문에 생략)
- jar: precheck는 품절 음성 캐시(기본 TTL 1초) 포함 빌드. Redis 팔은 이 시점의 Redis gate(반환 경로 `confirm`/`release` 추가 **이전** 빌드)
- 재현: `GATE=precheck|redis RATES=<rate> DURATION=30s LOCATION_CPUS=2 load-tests/run-hot-sku-coordinator.sh`
- 원본: 결과 원본은 Git 제외 로컬 디렉터리의 `hot-sku-coordinator/paired/<순번>-<팔>-<도착률>/`에 있고 git 제외 대상이라 저장소만으로는 재현·검증 불가

## 결과(중앙값, 괄호는 최소~최대)

| 도착률(주문/s) | 팔 | n | completed/s | dropped(요청 도착률×30초) | 주문DB tx/요청(유휴 미차감) | location 호출(tx)/요청 | location CPU 평균 |
| ---: | --- | ---: | --- | --- | --- | --- | --- |
| 1,000 | precheck | 6 | 988 (937~996) | 314 (95~1,826) | 0.048 | 0.0255 | 17% (한도 200%) |
| 1,000 | Redis | 6 | 996 (982~999) | 60 (3~448) | 0.040 | 0.0082 | 3% |
| 2,000 | precheck | 3 | 1,964 (1,956~1,974) | 1,023 (727~1,274) | 0.023 | 0.0130 | 11% |
| 2,000 | Redis | 3 | 1,683 (1,501~1,944) | 9,384 (1,550~14,864) | 0.067 | 0.0133 | 28% |

- 처리량 비 Redis/precheck: 1,000/s 중앙값 1.007(범위 0.986~1.066), 2,000/s 0.857(0.760~0.994)
- 범위 정의: Redis 최소/precheck 최대부터 Redis 최대/precheck 최소까지
- 2,000/s precheck 행(n=3)은 교차 3회만, 아래 A/A 대조 2회는 제외
- A/A 대조(precheck 대 precheck, 2,000/s, n=2)
  - 처리량: 1,977/s와 1,894/s, 차이 4.2%
  - dropped: 654와 3,119, 약 4.8배 차이
- 1,000/s precheck 6회도 937~996/s로 6% 분포, 이것이 이 호스트의 run 간 잡음
- 불변식: 20개 run 모두 RESERVED=100, 용량 보존, 응답은 201/409뿐, 비종결 workflow 0
- 기준선 대비: [EXP-060](EXP-060-hot-sku-admission-gate.md)의 주문당 DB tx 5.75~5.94, 1,000/s completed/s 383.0~525.0 포화, n=3
- 공통 효과: 두 방식 모두 거절 주문의 durable 쓰기와 order DB 부하 제거
- 단서: 이 실험의 기준선은 같은 세션 밖

## 해석

- **1,000/s: 두 방식 동일(잡음 내)**
  - 비 1.007은 위 잡음(4~6%) 안
  - 차이는 처리량이 아니라 비용에서 일관
  - Redis location 호출 요청당 0.0082, precheck 0.0255보다 낮고 location CPU도 낮은 수준
  - precheck는 TTL마다 인스턴스당 location 1회 읽기 대가
- **2,000/s: precheck가 더 안정적**
  - precheck 5회: 1,894~1,977/s의 좁은 범위
  - Redis: 1,501~1,944/s의 넓은 범위
  - Redis 낮은 2회(1,501/s와 1,683/s): gate `fail_open` 309회와 440회, 앱 ERROR 로그
  - 같은 run의 workflow 행 409·540(정상 100)
  - k6 CPU 평균 92%·86%
  - 추정: 높은 부하·CPU 과할당에서 Redis 명령 시간 초과(기본 200ms), 통과 처리로 거절 대상 주문이 DB까지 하강
  - 근거 한계: 로그·증상 일치 기반 추정, 명령 지연 별도 측정 0건
  - 나머지 1회(1,944/s, fail_open 0)는 precheck와 같은 수준
- 판단 범위: 이 결과로 Redis의 구조적 한계 판정 불가, 부하 시 fail-open 회피가 과제

## 이 실험에서 정해진 것

1. 기본 gate 후보: **precheck(품절 음성 캐시)** — 추가 인프라 없이 거절 주문의 durable 쓰기 제거, 2,000/s에서 더 안정적
2. Redis gate: location 호출을 한 자릿수 배 줄이는 이점, 인스턴스가 많거나 location 읽기 비용이 클 때의 옵션. 선택 기준은 "TTL마다 인스턴스당 location 읽기 1회"가 문제가 되는 규모
3. Redis gate 보강 과제
   - 부하 시 fail-open 원인을 명령 지연으로 분리, 재고 timeout·breaker 값 결정
   - 반환 경로(`confirm`/`release`)와 pending 반영 빌드로 같은 짝 비교 반복
   - 시계열(5초 버킷)로 fail-open 시작 도착률 탐색

## 한계

- 팔당 3~6회, A/A 2회뿐. 고정 ABBA 순서로 완전 무작위가 아닌 설계, 시간 추세는 교차로 상쇄했을 뿐 직접 측정 0건
- CPU 한도 합이 VM vCPU 초과로 두 팔 모두 과할당, Redis 팔이 더 큼
- k6 CPU 평균 80% 초과 run: 14(92%), 17(86%), 최대가 80%를 넘은 run도 있어 부하 생성기 영향 가능성
- 재고 100 단일 SKU, 30초 구간. 다수 SKU(Zipf)의 음성 캐시·Redis 카운터 이득 차이 측정 0건
- p99는 드롭된 반복이 빠진 완료분 값이라 표에 미기재

## 검증 상태

- `측정`: 1,000/s 12회, 2,000/s 6회, A/A 2회, 합계 20회(단일 호스트)
- `계산`: 처리량 / 비용 중앙값과 최소~최대, offered 대비 완료분 비율
- `가정`: 고정 ABBA 순서의 교차가 시간 추세를 상쇄
- `설계상 제외`: 시간 추세 직접 측정 0건, 다수 SKU(Zipf) 이득 차이, p99(드롭 반복 제외)
- `운영 게이트`: Redis 명령 지연과 fail-open 회피는 별도 부하 조건에서 확인 대상
