# ADR-0072: 인프라 목록, 문서 근거, 저장소 반입 기준

- 상태: Accepted(조사 결과 기록, 후속 정비는 아래 목록)
- 날짜: 2026-11-24
- 관련 결정: [ADR-0053](ADR-0053-shared-infra-adoption-gates.md), [ADR-0066](ADR-0066-redis-admission-gate.md), [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0070](ADR-0070-parallel-backend-ci.md)
- 근거 실험: [EXP-064](../../03-experiments/EXP-064-location-fault-convergence.md), [EXP-066](../../03-experiments/EXP-066-db-outage-convergence.md)

## 검증 상태

- 인프라 목록 / 파일 집계: `측정`(main `1386fc3`~`ebb5209`, 추적 파일 985개, 파일 52개 중 문서 미언급 18개)
- `pgbouncer-exporter` 불일치: `측정`(`git ls-files` / compose 검색, 서비스 0건)
- 장애율, backoff, 단일 호스트, 반복 횟수: `가정`(가정 대장 등록, 근거 0건, 검정 0건)
- 일회성 하네스 반입: `설계상 제외`(로컬 보관, 문서에 재현 절차 기록)
- 문서별 재분류 23개 / `node-exporter`: `설계상 제외`(후속 정비 목록, 이번 결정 범위 밖)

## 문제

- 실험과 CI 누적에 따른 인프라 증가
- 인프라별 정의 위치, 필요 이유, 전제 수치와 가정의 통합 시야 부재
- 재현용 하네스의 지속 누적에 따른 main 무게 증가
- 저장소 반입 대상과 로컬 보관 대상의 판단 기준 부재

## 조사 방법

- 대상: 추적 파일 985개(조사 시점), `git ls-files` 기준
- 파싱: compose 5개, 워크플로 4개
- 인프라 이름 집계: 문서 대상 정규식
  - 오탐과 누락 가능성 잔존(예: 한글 문장 속 표기)
- 수치 성격: 방향 제시용

## 인프라 목록

| 구분 | 구성요소 | 정의 위치 | 용도 |
| --- | --- | --- | --- |
| 실행 | PostgreSQL 18.6 | `compose.yaml`, 각 `load-tests/compose-*.yaml`, Testcontainers | 주 저장소. order DB와 location DB를 분리해 실험에서는 최대 3개 |
| 실행 | `eclipse-temurin:25-jre` | `compose-inventory-location.yaml`, `compose-hot-sku-coordinator.yaml` | 독립 location 서비스, application 실행 |
| 실험 | Redis 7.4-alpine | `compose-hot-sku-coordinator.yaml`(profile `gate`) | admission gate. 옵트인([ADR-0066](ADR-0066-redis-admission-gate.md)) |
| 실험 | Kafka 3.9.1 | Testcontainers(`ReservationEventKafkaIntegrationTest`)만 | 이벤트 relay 검증. 상시 컨테이너 0건([ADR-0067](ADR-0067-event-log-kafka-relay.md)) |
| 부하 | k6 2.3.0 | `compose.yaml`(profile `loadtest`), `compose-hot-sku-coordinator.yaml`(profile `load`) | 부하 생성 |
| 장애 | Toxiproxy 2.12.0 | `compose.toxiproxy.yaml`, 테스트 | PostgreSQL, PayPal, SMTP 앞 TCP 프록시 |
| 관측 | Prometheus, Grafana, renderer, exporter 2종 | `compose.yaml`(profile `observability`), `observability/`, `grafana/` | 메트릭 수집과 패널 |
| 보조 | Mailpit 1.34.0, nginx 1.29-alpine | `compose.yaml`, 각 compose | 메일 수신 확인, 카탈로그 edge cache 실험 |
| 빌드 | GitHub Actions | `.github/workflows/` 4개 | [ADR-0070](ADR-0070-parallel-backend-ci.md) |

- 관측 구성요소 버전
  - Prometheus 3.5.0, Grafana 12.1.1, grafana-image-renderer
  - postgres-exporter 0.17.1, node-exporter 1.8.2

- compose 5개: 서비스 26개, 이미지 13종
- 자원 한도 설정 파일: `compose-hot-sku-coordinator.yaml` 1개
  - order DB 2 CPU/2 GiB, location DB 1 CPU/1 GiB
  - Redis 1 CPU/512 MiB, application 3 CPU/2 GiB, k6 1 GiB
- 나머지 compose: 자원 한도 0건
  - 실험 결과의 CPU 경합 통제 불가
- 한도 값 적용 범위: 한도 설정 compose 사용 실험(EXP-053, EXP-060~063)

## 문서 근거 현황

| 항목 | 값 | 해석 |
| --- | --- | --- |
| 인프라 관련 파일(6종) | 52개 | |
| 이름으로 문서에 한 번도 언급되지 않은 파일 | 18개 | 아래 목록 |
| 문서 한 곳에서만 언급되는 파일 | 16개 | 근거가 한 문서에 집중 |
| 실험 문서 55개 중 "CPU" 단어로 호스트 자원을 서술한 것 | 32개(`vCPU`, `GiB` 수치 명시 24개) | 나머지 23개: 호스트 자원 서술 0건, 계산 전용 실험은 대상 외 |
| `node-exporter`를 다루는 ADR/EXP | 0개 | compose에는 있으나 도입 이유 기록 0건 |

- 인프라 관련 파일 52개의 6종 구성
  - compose, workflow, load-tests
  - observability, grafana, scripts

- 문서 미언급 파일 18개
  - `grafana/dashboards/atlas-checkout.json`, `grafana/provisioning/dashboards/provider.yml`, `grafana/provisioning/datasources/prometheus.yml`
  - `load-tests/catalog-listing.js`, `load-tests/hot-sku-coordinator-report.py`, `load-tests/hot-sku-coordinator.js`
  - `load-tests/paypal-real-fault/package-lock.json`, `load-tests/paypal-real-fault/package.json`, `load-tests/redis-gate/queue.sh`
  - `load-tests/settlement-statement.js`, `load-tests/toxiproxy/paypal-capture-proxy.json`, `load-tests/toxiproxy/paypal-latency-250ms.json`
  - `load-tests/toxiproxy/paypal-proxy.json`, `load-tests/toxiproxy/postgres-proxy.json`, `load-tests/toxiproxy/postgres-reset.json`
  - `load-tests/toxiproxy/smtp-proxy.json`, `observability/prometheus.yml`, `scripts/verify-edge-cache.sh`

- 표의 "문서 미언급 18개": 이 ADR 병합 전 기준
- 병합 뒤 같은 방법 재측정: 0개
  - 문서화 성취가 아니라 목록이 이 문서에만 있다는 뜻(다른 문서 언급 0회)
  - 재측정 시 이 ADR 제외 대상

## 확인된 불일치

- `observability/prometheus.yml`: scrape 대상 `pgbouncer-exporter:9127` 설정
  - 어떤 compose에도 `pgbouncer-exporter` 서비스 0건
  - PgBouncer 관련 실험(EXP-037~039)의 실행 스크립트: `.gitignore` 제외로 저장소 0건
  - `observability` profile 활성화 시 이 대상은 항상 내려간 상태
  - 조치: 코드 변경 없이 여기 기록
- 같은 증상의 문서 쪽 원인: `.gitignore`의 `load-tests/run-exp03[5-9]-*.sh`, `load-tests/*single-to-distributed*.sh` 제외
  - EXP-035~039의 재현 스크립트: 저장소 0건
  - 해당 실험 문서의 명시 여부: 이 감사에서 확인 대상 아님(문서 판독 0건)

## 올릴 것과 로컬에 둘 것의 기준

- 원칙: main 경량 유지
- 미반입 조건(하나 이상 해당): 코드 미반입, 결과와 가정과 파라미터만 문서 기록

1. 실행에 추가 컨테이너나 외부 도구 필요, CI 불안정 가능성(예: DB 끊김 주입)
2. 일회성 측정 목적, 회귀 방지 테스트 대상 외
3. 결과가 호스트 자원에 크게 의존, CI runner의 동일 값 기대 불가

- 저장소 보관 대상
  - 불변식의 빠른(수 초) 결정적 확인 테스트
  - 재현 절차가 문서에 있는 부하 스크립트
- 적용 사례: [EXP-066](../../03-experiments/EXP-066-db-outage-convergence.md) 하네스(759줄) 저장소 미반입
  - 저장소 밖 보관, 로컬 `exclude`로만 제외
  - 문서에 "저장소만으로 재현되지 않는다" 명시

## 가정 대장

| 가정 | 쓰인 곳 | 근거 | 약한 지점 |
| --- | --- | --- | --- |
| location 서비스의 멱등 키, 취소 tombstone, 상태 전이 규칙 준수 | EXP-064, 065, 066의 메모리 모델 | `InventoryReservationService` 코드 판독, 같은 규칙 구현 | 모델과 실제 서비스 일치 자동 검증 0건 |
| 장애율 8%, 5%, 12% | EXP-064, 065, 066 | 근거 0건(임의 값) | 실제 장애 분포와 상이 |
| backoff 20~100ms, lease 6초 | EXP-064, 066 | 테스트 속도 목적의 축소, 기본값 1초~1분, 30초 | 수렴 시간의 운영 설정 직접 적용 부적합 |
| 단일 호스트(Apple 실리콘, Colima VM) | 모든 부하 실험 | 실행 환경 | 다중 노드와 네트워크 분리 검증 0건 |
| 조건당 반복 1~6회 | 모든 실험 | 시간 제약 | 신뢰구간과 검정 0건 |

## 후속 정비 목록(이번에 하지 않음)

1. 문서 미언급 18개 파일 정비
   - 재현 필요 파일: 해당 실험 문서에 연결
   - 불필요 파일: 저장소 제거 여부 판단
   - `load-tests`: 파일 38개, 192KB, 워크플로 참조 1개
   - 제거 시 실험 재현성 감소 → 문서별 판단 선행
2. 호스트 자원 서술 없는 실험 문서 23개 재분류(부하 실험, 순수 계산 실험, 사람 판독)
3. `node-exporter` 도입 이유 기록 또는 profile 제거
4. 자원 한도 없는 compose(`compose.toxiproxy.yaml` 포함)의 한도 설정 효과 비교(동일 입력)

## 한계

- 기준 시점: main `1386fc3`, 이후 `ebb5209`까지 추적
  - 재확인 값: 서비스 26개, 이미지 13종, 파일 52개 중 문서 미언급 18개
- 문서 성격: 조사 시점 스냅샷
- 수치 집계: 정규식과 `git ls-files`
  - 사람의 문서 판독·판정 0건

## 정정

- 정정: 구 `InventoryReservationServiceImpl`은 현재 `InventoryReservationService`
- ADR-0191 정정: base `observability/prometheus.yml`의 `pgbouncer-exporter:9127` target을 제거했다. pooler overlay에서 exporter를 띄울 때만 별도 scrape 설정을 추가한다. `node-exporter`는 부하 실험의 호스트 load·메모리 압박을 기록하는 이유로 observability profile에 유지한다.
