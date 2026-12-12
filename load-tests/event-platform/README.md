# 이벤트 기반 분산 실험(A~D) 측정 환경: 자원 한도와 시작 게이트

이슈 [#1255](https://github.com/Neo1228/ATLAS/issues/1255)의 측정 환경 교정. 한도, 힙, 시작 게이트의 정본은 이 문서와 같은 폴더의 compose 파일, `run-gate.sh`다. 시나리오별 결과와 재측정 계획은 [EXP-189](../../docs/03-experiments/EXP-189-settlement-projection-distributed.md), [EXP-190](../../docs/03-experiments/EXP-190-catalog-search-read-model.md), [EXP-191](../../docs/03-experiments/EXP-191-notification-consumer-group-inbox.md), [EXP-192](../../docs/03-experiments/EXP-192-choreography-3broker-recheck.md)의 "측정 환경 교정(규칙 밖 판단)"과 "재측정 계획" 절에 있다

## 교정 배경

- 호스트 18 GiB 메모리, 11 core(성능 5, 효율 6). Colima VM은 10 CPU, 13 GiB(이슈 #1255 교정 작업의 측정값, EXP-190, EXP-191, EXP-192의 기록은 같은 VM의 12.6 GiB, 예산은 13 GiB로 계산하고 약 410 MiB 차이는 여유로 둠)
- 한 스택 기동 때 VM 안 메모리 사용 약 7.7 GiB, buff/cache 5.4 GiB, 호스트 free page 약 80 MB로 압박
- 이전 compose: B만 일부 한도 보유, A, C, D는 컨테이너 한도 0건, B는 후보 3개 동시 기동으로 한도 합이 VM 메모리와 CPU 초과
- 관측된 장애: OpenSearch `OOMKilled=true`(힙 1 GiB, 한도 2 GiB), C의 `kafka-1` `OOMKilled`(exit 137, 해당 run 폐기), B 시드 생성 중 PostgreSQL crash recovery 1회(원인 확정 불가)
- 게이트 결함: run 시작 게이트가 "호스트 load1 < 8"이고 스택 기동 직후에 평가되어, 자기 스택의 기동과 시드 부하가 기준을 넘겨 run 반복 폐기(C burst 3회, B replay 2회). 다른 프로젝트 컨테이너(aiops-*)의 상시 부하도 호스트 load1에 합산

## 예산 산식(사전 고정)

| 항목 | 산식 | 값 |
|---|---|---|
| VM 메모리 | 이슈 #1255 교정 작업의 측정값 | 13 GiB = 13,312 MiB |
| 커널, 캐시, 도커 데몬 여유 | 고정 | 2 GiB = 2,048 MiB |
| 관측 도구(Prometheus, Grafana, exporter) | 고정 | 0.7 GiB = 717 MiB |
| **스택 메모리 예산** | 13,312 − 2,048 − 717 | **10,547 MiB** |
| JVM 컨테이너 한도 | `힙 × 1.6 + 128 MiB`를 32 MiB 단위로 올림 | 힙 256 MiB → 544m, 512 MiB → 960m, 768 MiB → 1,376m |
| OpenSearch 한도(예외) | 힙 1 GiB의 3배 | 3 GiB(산식 값 1,766 MiB는 힙 1 GiB에 한도 2 GiB에서 `OOMKilled=true`로 반증) |
| VM CPU | `docker info` | 10 CPU |
| **스택 CPU 예산** | 컨테이너 `cpus` 합 ≤ VM CPU의 80% | **8.0 CPU** |

- 예산에 넣지 않는 컨테이너: Prometheus, Grafana, Image Renderer, node-exporter, postgres-exporter, kafka-exporter, cadvisor, k6(run 동안만 뜸), mailpit(C만 512m 한도), 일회성 topic 생성. 한도 미설정, VM 여유 2 GiB와 CPU 여유 2.0에서 흡수
- `kafka-ui`: JVM이라 한도 544m 설정, profile(`kafka-ui`, D는 `evidence`)로 분리, 측정 창 밖(GUI 증거 캡처)에만 기동
- 한도 값의 성격: 상한, 관측 사용량이 한도의 80% 초과 시 한도 상향과 이 표 수정

### 산식의 외부 근거(열람해 확인한 문장만 적음)

| 근거 | 확인한 내용 | 출처 |
|---|---|---|
| JVM 컨테이너의 힙 밖 메모리 | Paketo Java Memory Calculator: `Non-Heap = Direct Memory + Metaspace + Reserved Code Cache + (Thread Stack × Thread Count)`, 코드 캐시 기본 240 MB, 스레드 스택 1 MB × 250 | <https://paketo.io/docs/reference/java-reference/> |
| Elasticsearch 힙은 물리 메모리의 50% 이하 | "Set Xms and Xmx to no more than 50% of the total memory available to each Elasticsearch node", 나머지는 off-heap 버퍼와 파일 시스템 캐시, 메모리 제한 컨테이너에서 OOM kill 가능 | <https://www.elastic.co/guide/en/elasticsearch/reference/current/advanced-configuration.html> |
| OpenSearch 힙 권장 | "We recommend setting the heap size to half of the system RAM" | <https://docs.opensearch.org/latest/install-and-configure/install-opensearch/index/> |
| Kafka 브로커 힙은 6 GiB 이하, page cache 확보 | "Kafka uses heap space very carefully and does not require setting heap sizes more than 6 GB", 데이터는 파일 시스템 page cache에 먼저 기록 | <https://docs.confluent.io/platform/7.7/kafka/deployment.html> |
| Kafka page cache | "data written to the filesystem is maintained in pagecache until it must be written out to disk" | <https://kafka.apache.org/43/operations/hardware-and-os> |

- 한계: `× 1.6 + 128 MiB` 계수는 이번 교정에서 고정한 규칙, 위 출처의 계수 직접 제시 0건, 출처의 근거 범위는 "힙 밖 메모리가 별도로 필요"에 한정
- 계수 대비 관측: C의 앱 JVM 힙 512 MiB에서 컨테이너 사용 약 0.6~0.7 GiB(산식 한도 960 MiB 안), B의 indexer 힙 384 MiB에서 329~330 MiB, OpenSearch는 1.46~1.59 GiB

## 컨테이너별 한도 전수 표

- 열 의미: 힙은 `-Xmx`, 한도는 `mem_limit`, cpus는 `cpus`, "이전"은 이 교정 전 `main` 또는 B, C 브랜치 값, 줄 번호는 이 문서 작성 시점의 파일 기준

### 공통 Kafka

- 파일: `compose.kafka.yaml`(A, B, C, D 공유)

| 컨테이너 | 이전 | 이후 | 파일:줄 | 이유 |
|---|---|---|---|---|
| kafka-1, 2, 3 | 한도 0건, cpus 0건, 힙은 `kafka-server-start.sh` 기본 1 GiB(B만 오버레이로 512 MiB) | 힙 512 MiB, 한도 960m, cpus 0.75 | `compose.kafka.yaml:21-24` | 산식 512 × 1.6 + 128 = 947 → 960m. 한도 없는 broker 3대가 VM 메모리를 다퉈 C의 `kafka-1`이 OOMKilled(exit 137). B가 쓰던 힙 512 MiB를 공통값으로 승격 |
| kafka-ui | 한도 0건, 항상 기동 | 힙 256 MiB, 한도 544m, profile `kafka-ui`·`evidence` | `compose.kafka.yaml:77-83` | JVM이 측정 중 상시 메모리를 씀. 캡처 때만 기동 |
| kafka-exporter | 한도 0건 | 한도 0건(관측 도구 예산) | `compose.kafka.yaml:95` | Go 바이너리 |

### 시나리오 A(EXP-189) 실스택

- 파일: `a-settlement-projection/compose.a.yaml`

| 컨테이너 | 이전 | 이후 | 파일:줄 | 이유 |
|---|---|---|---|---|
| postgres(원본) | 한도 0건 | 1536m, cpus 1.5 | `compose.a.yaml:121-123` | 한도 합을 예산 안으로 조정, 사용량 관측 0건이라 B 관측(609 MiB, shared_buffers 512MB)의 2.5배 |
| projection-postgres | 한도 0건 | 1536m, cpus 1.5 | `compose.a.yaml:62-66` | postgres 행과 동일 |
| application(원본 앱 JVM) | 힙 지정 0건(JVM 기본 MaxRAMPercentage 25%라 VM 13 GiB의 약 3.2 GiB가 상한), 한도 0건 | 힙 512 MiB, 960m, cpus 0.75 | `compose.a.yaml:106-111` | relay와 대사만 맡는 JVM |
| projection-1, 2(투영 JVM) | 힙 512 MiB, 한도 0건 | 힙 512 MiB 유지, 960m, cpus 1.0 | `compose.a.yaml:23-24,29` | 산식 947 → 960m |
| 투영 DB 풀(`..._PROJECTION_DB_POOL_MAX`) | 기본 20 | 10 | `compose.a.yaml:53` | consumer thread 6 + 조회 여유 4. 20은 cpus 1.5 DB 앞에서 대기만 늘림(HikariCP pool sizing) |
| 앱 DB 풀(`ATLAS_DB_POOL_MAX`) | 2(원본 앱 연결 용도) | 2 유지 | `compose.a.yaml:33` | 투영 JVM은 앱 DB를 기동에만 씀 |
| Tomcat 스레드 | 기본 40 | 40 유지 | `application.yml`의 `server.tomcat.threads.max` | 조회 50건/s × 응답 15 ms = 0.75 동시 요청 |
| Kafka broker 3대 | 위 공통 표 | 위 공통 표 | | |

- 비교 하네스(`a-settlement-projection/compare/run.sh`): 단일 PostgreSQL 컨테이너 `--cpus 4 --memory 6g`, `shared_buffers=2GB`, Kafka 0개, 한도 기존 보유와 스택 합 아님으로 한도 변경 0건
- 스택 한도 합: 메모리 8,832 MiB, cpus 8.0

### 시나리오 B(EXP-190) 검색 read model

- 파일: `b-catalog-read-model/compose.b.yaml`(B 브랜치 38459bc7 기준)

| 컨테이너 | 이전 | 이후 | 파일:줄 | 이유 |
|---|---|---|---|---|
| postgres(쓰기 DB, 후보 A 저장소) | 2g, cpus 4 | 2g, cpus 2 | `compose.b.yaml:67-70` | 세 서버 cpus 4 × 3 = 12가 VM 10 CPU 초과, 서버 크기 통일 조건은 유지(2 vCPU, 2 GiB) |
| search-postgres(후보 B) | 2g, cpus 4 | 2g, cpus 2, profile `cand-b` | `compose.b.yaml:96-102` | postgres 행과 동일, 후보 순차 기동 |
| opensearch(후보 C) | 힙 1 GiB, 2g(2차 창은 환경 변수로 3g), cpus 4 | 힙 1 GiB, 3g, cpus 2, profile `cand-c` | `compose.b.yaml:117-127` | 1차 창 OOMKilled 반영, 3g를 기본으로 |
| indexer-pg, indexer-os | 힙 384 MiB, 640m, cpus 0건 | 힙 512 MiB, 960m, cpus 0.75, Tomcat 150 | `compose.b.yaml:29-46` | 합친 풀 앱 이미지라 기동 직후 RSS 523 MiB / 640 MiB(한도의 82%). 산식 947 → 960m |
| indexer 검색 DB 풀(`..._DB_POOL_MAX`) | 기본 20(명시 0건) | 20(명시) | `compose.b.yaml:46` | cpus 2 인 PostgreSQL에는 큰 값이지만 B 쪽 대기 상한이며 C(OpenSearch)는 풀을 안 씀 |
| indexer 앱 DB 풀(`ATLAS_DB_POOL_MAX`) | 2 | 2 유지 | `compose.b.yaml:42` | 앱 DB 전용, 재색인 읽기에만 사용, 검색 저장소 풀은 별도 설정 |
| indexer Tomcat 스레드 | 기본 40 | 150 | `compose.b.yaml:44` | Little의 법칙: steady 500건/s × 0.1 s = 50(40 초과), burst 1,500건/s × 0.1 s = 150 |
| application(후보 A, 원본 앱 JVM) | 힙 768 MiB(`env.sh`), 한도 0건, cpus 0건 | 힙 768 MiB(compose로 이동), 1376m, cpus 0.75 | `compose.b.yaml:72-77` | 산식 1,357 → 1376m. 후보 A는 출하 기본값(Tomcat 40, DB 풀 10)이 측정 대상이라 변경 0건 |
| Kafka broker 3대 | 힙 512 MiB, 한도 0건(오버레이로 힙만 지정) | 공통 표(960m, cpus 0.75) | | 오버레이의 힙 지정 3블록 삭제(정본 1곳) |
| 후보 기동 방식 | 3개 동시 | profile `cand-b`, `cand-c` 순차 | `compose.b.yaml:6-12` | 아래 합계 표 |

### 시나리오 C(EXP-191) consumer group

- 파일: `c-notification-consumer/compose.c.yaml`

| 컨테이너 | 이전 | 이후 | 파일:줄 | 이유 |
|---|---|---|---|---|
| postgres | 한도 0건 | 1g, cpus 1.25 | `compose.c.yaml:85-87` | C 관측: PostgreSQL 약 90% CPU. cpus 합 8.0에 맞춤 |
| mailpit | 한도 0건 | 512m | `compose.c.yaml:76-78` | `MP_MAX_MESSAGES=0`으로 메일 무제한 보관 |
| application | 힙 지정 0건, 한도 0건 | 힙 512 MiB, 960m, cpus 0.75 | `compose.c.yaml:89-96` | 앱 JVM 5대 힙 통일 |
| application-2 | 힙 512 MiB, 한도 0건 | 힙 유지, 960m, cpus 0.75 | `compose.c.yaml:44,51-52` | 산식 947 → 960m(관측 약 0.7 GiB) |
| consumer-1, 2, 3 | 힙 512 MiB, 한도 0건 | 힙 유지, 960m, cpus 1.0 | `compose.c.yaml:44,51-52,120` | 관측 약 0.6 GiB. consumer 가 측정 대상이라 cpus 를 앱보다 높게 |
| consumer-4~6(`consumer-scale`) | consumer-1 행과 동일 | consumer-1 행과 동일 | `compose.c.yaml:138-146` | rebalance 시험은 consumer-3 정지 뒤 consumer-4 기동이라 동시 3개 |
| DB 풀, Tomcat | 기본(10, 40) | 유지 | `application.yml` | consumer concurrency 4 이하 + 여유가 풀 10 안 |
| Kafka broker 3대 | 한도 0건, 힙 1 GiB, 관측 약 1.0 GiB씩 | 공통 표 | | OOMKilled 원인 후보를 한도·힙으로 정리 |

- 스택 한도 합: 메모리 9,216 MiB, cpus 8.0(mailpit 제외)

### 시나리오 D(EXP-192) choreography

- 파일: `d-choreography-recheck/compose.saga.yaml`

| 컨테이너 | 이전 | 이후 | 파일:줄 | 이유 |
|---|---|---|---|---|
| pg-orch, loc, pay, led, ntf(5개) | 한도 0건 | 각 512m, cpus 0.4 | `compose.saga.yaml:19-20` | 컨테이너 17개를 CPU 8.0 안에 넣어야 함. 사용량 관측 0건이라 첫 run에서 확인 |
| svc-orch(오케스트레이터 + 부하 생성기) | 한도 0건 | 768m, cpus 0.5 | `compose.saga.yaml:50-51,89` | Python이라 한 프로세스는 CPU 1개 이하(GIL) |
| svc-location, payment, ledger, notify 각 2개(8개) | 한도 0건 | 각 384m, cpus 0.5 | `compose.saga.yaml:50-51` | svc-orch 행과 동일 |
| Kafka broker 3대 | 힙 1 GiB 기본, 한도 0건 | 힙 512 MiB, 960m, cpus 0.5(공통 0.75를 덮음) | `compose.saga.yaml:66-68` | 컨테이너 17개 |
| Prometheus, Grafana, Renderer, Jaeger(evidence profile) | 한도 0건 | 변경 0건 | | 증거 캡처 때만 기동 |

- 스택 한도 합: 메모리 9,280 MiB, cpus 8.0
- 서비스 instance를 줄이는 대안은 쓰지 않음: X11(rebalance 중 kill)의 서비스당 2 instance 전제
- `saga-patterns/compose.yaml`(EXP-183, Kafka 1 broker, PostgreSQL 2개, runner): 변경 0건, #1255 재측정 대상 아님, 컨테이너 5개라 관측 사용량이 예산 안, 한도 0건과 broker 힙 1 GiB 기본값은 유지, EXP-183 재사용 시 같은 산식으로 교정

## 스택별 합계와 예산 비율

| 스택 | 이전 한도 합 | 이후 메모리 합 | 예산(10,547 MiB) 대비 | VM(13,312 MiB) 대비 | 이후 cpus 합 | VM CPU 대비 |
|---|---|---|---:|---:|---:|---:|
| A 실스택 | 한도 0건(무제한) | 8,832 MiB | 83.7% | 66.3% | 8.00 | 80% |
| B 후보 A만(기본) | 한도 합 산정 불가 | 6,304 MiB | 59.8% | 47.4% | 5.00 | 50% |
| B 후보 B 기동(`cand-b`) | 동일 | 9,312 MiB | 88.3% | 70.0% | 7.75 | 78% |
| B 후보 C 기동(`cand-c`) | 동일 | 10,336 MiB | 98.0% | 77.6% | 7.75 | 78% |
| B 후보 3개 동시(이전 방식) | 한도 있는 5개 7,424 MiB + Kafka·앱 무제한, cpus 12 | 13,344 MiB | 126.5% | 100.2% | 10.50 | 105% |
| C | 한도 0건(무제한) | 9,216 MiB | 87.4% | 69.2% | 8.00 | 80% |
| D | 한도 0건(무제한) | 9,280 MiB | 88.0% | 69.7% | 8.00 | 80% |

- 합의 출처: `docker compose config --format json`의 `mem_limit`, `cpus` 합(기동한 profile의 컨테이너만, 관측 도구 제외)
- 이전 B의 한도 있는 컨테이너: postgres 2,048 + search-postgres 2,048 + opensearch 2,048 + indexer 640 × 2 = 7,424 MiB
- B 후보 C 98.0%: 여유 2.0%, 후보 C 기동 중 Grafana 렌더(Image Renderer) 같은 큰 도구 동시 기동 금지(1회차 창의 OpenSearch OOMKilled가 Grafana 렌더 시도 2건과 같은 시각이었고 원인은 확정 불가)

### 예산을 넘는 스택의 구성 축소(대안과 적용)

| 대안 | 효과 | 적용 |
|---|---|---|
| B 후보를 한 번에 하나만 기동(profile `cand-b`, `cand-c`, 전환 함수 `cand_up`/`cand_down`) | 13,344 → 9,312/10,336 MiB, cpus 10.5 → 7.75 | 적용(`b-catalog-read-model/compose.b.yaml`, `rerun-lib.sh`) |
| kafka-ui를 profile로 분리 | 측정 중 544 MiB 절감 | 적용(`compose.kafka.yaml`) |
| 관측 도구(Prometheus, Grafana, Renderer) 측정 중 중지 | 약 0.7 GiB 절감 | 미적용: 실제 GUI 증거가 측정 구간의 Prometheus 시계열을 필요로 함 |
| D 서비스 instance 축소 | cpus 절감 | 미적용: X11이 instance 2개를 전제 |

- B 순차 기동의 부작용: 멈춘 후보의 consumer group에 backlog 누적, 대응은 `cand_up`의 새 기동마다 lag 0 대기 후 warmup, 저장소 볼륨은 `stop`으로 유지
- B의 전체 스캔(H6)과 replay: 이전 창은 두 후보 동시 실행, 교정 뒤는 후보별 개별 측정, 이전 창 값과 직접 비교 불가

## 시작 게이트(`run-gate.sh`)

- 이전 규칙: "run 시작 시 호스트 load1 < 8"(A, B, C), D는 VM load1 < 4와 호스트 load1 < 12(이후 재측정에서 둘 다 8)

| 단계 | 시점 | 규칙 | 구현 |
|---|---|---|---|
| (가) 기준선 | 스택 기동 전 | 호스트 load1 < 8(최대 300초 대기), `measure-lock.sh guard <tag>` 종료코드 0. 못 넘기면 스택 기동 중단(종료코드 3, 6, 7) | `run-gate.sh pre`, A `e2e.sh up`, A `compare/run.sh up`, B `stack_up`, D `run.py up` |
| (나) 워밍업 | 기동과 시드 뒤 | 시나리오별 고정 시간: A 300초, B 240초(후보 전환마다), C 180초, D 60초. 호스트 load1은 기록만 | `run-gate.sh warmup`, A `e2e.sh warmup`, B `cand_up`·`warmup`, C `scenario.sh` 머리 주석, D `run.py up --warmup-s` |
| (다) run 시작 | 매 run 직전 | `guard <lock-tag>` 종료코드 0 + 이 스택 컨테이너의 유휴 CPU 합이 VM CPU의 25% 미만(10 CPU면 250%). 호스트와 VM load1은 기록만. `--gate-wait` 안에 못 넘기면 DIRTY(폐기, 재실행) | `run-gate.sh start`, A `e2e.sh gate`·`compare/run.sh one_run`, B `wait_clean`, C `scenario.sh`, D `run_one` |

- 근거: guard는 다른 프로젝트 컨테이너(aiops-*)를 제외한 실험 컨테이너와 잠금 소유자를 확인, 스택 유휴 CPU는 자기 스택의 기동과 시드 잔여 부하를 직접 측정, 호스트 load1은 두 요인과 다른 프로젝트 부하의 합산이라 폐기 기준으로 부정확
- 한계: 호스트 load1을 기준에서 제외하므로 호스트 쪽 프로세스(다른 에이전트의 gradle 빌드, Testcontainers)와 aiops 컨테이너 부하는 게이트의 관측 밖, 원인은 guard의 `aiops-*` foreign 제외와 컨테이너 밖 프로세스 비관측
- 사례: EXP-190 보충 창의 VM load1 4.9~6.6 대 호스트 load1 10.99~16.34
- 대응: gate 기록의 `host_load1`로 사후 확인, 호스트 load1이 높은 채 CLEAN인 run은 결과 표에서 별도 표기
- 기록: `~/.cache/atlas-evidence/gate/gate.tsv`(저장소 밖), `measure-lock.sh` 수정 0건
- 이전 결과: 삭제 0건, 옛 규칙의 run은 각 EXP의 "측정 환경 교정(규칙 밖 판단)" 표에서 폐기 또는 재실행 대상으로 분류

## 재이행 창 순서

우선순위 P0만 확정한 8개 창. 순서는 A-1, B-1, B-2, B-3, C-1, C-2, D-1, D-2. 창마다 스택 down과 `measure-lock.sh release` 뒤 다음 창을 `acquire`(대기자가 있으면 3분 쿨다운). P0 밖 항목은 아래 "P0 밖 항목" 표에 재검토 조건과 함께 둠

| 창 | 잠금 tag = `atlasexp` 라벨 | 항목 | 소요(분) | `acquire` 분 | 스택 한도 합(예산 대비) |
|---|---|---|---:|---:|---|
| A-1 | `eva` | H1, H2 steady 4 + 가동 직후 1 | 46 | 60 | 8,832 MiB(83.7%) |
| B-1 | `evb` | 적재와 전체 스캔, 후보 3개 100건/s p95 각 3회 | 61 | 80 | 후보 A 6,304 / B 9,312 / C 10,336 MiB |
| B-2 | `evb` | replay B, C 각 1, burst A 1 | 69 | 90 | B-1과 동일 |
| B-3 | `evb` | burst C, B 각 1 | 58 | 80 | B-1과 동일 |
| C-1 | `c1` | burst 1(GUI), rebalance 3(H2 n=3) | 41 | 60 | 9,216 MiB(87.4%) |
| C-2 | `c1` | 오염 run 재측정: peak 3, provider 1, saturate 2 | 41 | 60 | 9,216 MiB(87.4%) |
| D-1 | `d192` | burst (a)(c)(d) 각 3 | 60 | 90 | 9,280 MiB(88.0%) |
| D-2 | `d192` | X7r (c)(c0)(d)(d0) 각 3 | 78 | 110 | 9,280 MiB(88.0%) |
| 합계 | | 8개 창 | 454 | | |

- 소요의 근거: EXP-189, EXP-190, EXP-191, EXP-192 각 "재측정 계획" 절의 환산값(기동과 시드 시간은 기록 0건이라 가정, 첫 창에서 실측해 갱신)
- 이전 계획 대비: 14개 창, 725분에서 P0 8개 창, 454분으로 축소

### 모든 창의 공통 절차

```bash
M=.omp/scripts/measure-lock.sh; TAG=<잠금 tag>          # 위 표의 tag. 스택 tag(EV_TAG)와 같아야 guard 가 내 컨테이너로 인식
git fetch -q origin; bash $M status                      # 대기열과 라벨 컨테이너 확인
bash $M acquire $TAG <acquire 분>                        # 창 시간 전체를 한 번에 잡는다(쿨다운 때문에 중간 해제 금지)
( while sleep 1500; do bash $M heartbeat $TAG; done ) & HB=$!    # 25분마다
bash load-tests/event-platform/run-gate.sh pre $TAG      # (가) 기준선 8 미만 + guard 0, 아니면 스택을 올리지 않는다
#   ... 창별 명령(아래) ...
kill $HB; <스택 down>; bash $M release $TAG
```

- (나) 워밍업과 (다) run 시작 게이트는 창별 명령 안에 포함(`e2e.sh`의 `warmup`과 `gate`, `rerun-lib.sh`의 `cand_up`과 `wait_clean`, `scenario.sh`, `run.py`)
- DIRTY 또는 DISCARD 출력: 그 run 폐기, 같은 셀 재시도(최대 3회), 계속 실패하면 실행 0건으로 기록
- 앱 이미지: 창 전에 한 번 `bash load-tests/evidence/stack.sh image <commit>`(빌드 시간은 창 소요에 불포함), `<commit>`은 이 브랜치의 HEAD
- 원자료는 저장소 밖: A `~/atlas-eva-out/e2e-1255env`, B `~/atlas-evb-out/<창>`, C `~/atlas-c1-out/<창>`, D `~/.cache/atlas-ev-d192/results-1255-env`
- 캡처 도구: `bash load-tests/evidence/render-panel.sh <uid> <panelId> <from_ms> <to_ms> $PNG/<이름>.png`(Kafka UI는 `capture-url.sh`)
- 캡처 위치: `PNG=~/.cache/atlas-evidence/png/1255-env`(저장소 밖)
- 캡처 검증: 창 끝에 `python3 .omp/scripts/evidence-check.py --files $PNG/<창>-*.png`와 `read`로 직접 열어 확인한 뒤 `publish.sh`
- Kafka UI는 창 끝에서만 기동: `bash load-tests/evidence/stack.sh compose <tag> --profile kafka-ui up -d kafka-ui`(D는 `up --evidence`)

### A-1: H1, H2 steady(EXP-189)

```bash
export TAG=eva LOCK_TAG=eva COMMIT=<sha> OUT=$HOME/atlas-eva-out/e2e-1255env
E="bash load-tests/event-platform/a-settlement-projection/e2e.sh"
$E up && $E seed && $E enable && $E warmup               # up 안에 run-gate pre, warmup 300초
steady() { for t in 1 2 3; do $E gate "$1" && break; sleep 30; done || return 1
           { $E reads "$2" 50 "$1" & $E load 100 "$2" "$1"; wait; }; $E verify "$1"; }
steady warm 60                                           # 가동 직후 run(판정 제외로 별도 표기)
for s in s1 s2 s3 s4; do steady $s 120; done            # 게이트 통과 steady 3개 이상 필요, 최대 6회 시도
$E down
```

- 판정 입력: k6 p95(`$OUT/<label>.k6.out`), lag p99(Prometheus `atlas_settlement_projection_lag_seconds` histogram `increase`, run 창에서 앞 15초 제외), `verify`의 `differing_lines`와 `drift_rows`
- 소요 46분: 기동과 시드 20(가정), 워밍업 5, 측정 21(이전 창 `events.log`의 `trigger_enabled`부터 s4 종료까지 1,260초)
- 산출물 캡처 4장(`a1-*`): `a1-lag-p99.png`(uid `atlas-a-projection` panel 1), `a1-read-p95.png`(panel 4), `a1-group-lag.png`(panel 2), `a1-kafkaui-group.png`(`http://127.0.0.1:28080/ui/clusters/ev/consumer-groups/atlas-settlement-projection`). 범위는 `$OUT/events.log`의 `load_start label=s1`부터 `load_end label=s4`까지 epoch ms

### B-1: 적재, 후보 3개 100건/s p95(EXP-190)

```bash
source load-tests/event-platform/b-catalog-read-model/env.sh evb
export EVB_COMMIT=<sha> EVB_OUT=$HOME/atlas-evb-out/b1
B=load-tests/event-platform/b-catalog-read-model
source $B/run-lib.sh; source $B/rerun-lib.sh
stack_up && bash $B/import-dashboard.sh                  # stack_up 안에 run-gate pre
seed_db                                                  # 300,120건
scan_fill                                                # 후보 B 후 C 순차 적재(H6 전체 스캔), 후보마다 wait_clean, 워밍업 240초
hotset
p95_series C; write_path_check; check_consistency p100-c os
p95_series B; check_consistency p100-b pg
p95_series A
stack_down
```

- 판정 입력: `$EVB_OUT/{c,b,a}100-{1,2,3}.search`(p95, 오류율, dropped), `.write`, 판정 규칙은 EXP-190 사전 등록의 C100 행(후보별로 같은 규칙 적용)
- 소요 61분: 기동 3, 시드 10(가정), 스캔 18(B 4.2 + C 1.5 + 후보 전환 12), 핫셋 1, C100 9 run 18, 후보 전환 B 6, A 1 + 여유
- 산출물 캡처 4장(`b1-*`, uid `atlas-b-catalog-read-model`): `b1-search-p95.png`(panel 1), `b1-write-p95.png`(panel 7), `b1-container-cpu.png`(panel 8), `b1-container-mem.png`(panel 9). 범위는 `$EVB_OUT/marks.tsv`의 `c100-1-start`부터 `a100-3-end`까지

### B-2: replay B, C와 burst A(EXP-190)

```bash
source load-tests/event-platform/b-catalog-read-model/env.sh evb
export EVB_COMMIT=<sha> EVB_OUT=$HOME/atlas-evb-out/b2
B=load-tests/event-platform/b-catalog-read-model
source $B/run-lib.sh; source $B/rerun-lib.sh
stack_up && bash $B/import-dashboard.sh
seed_db; hotset
stats_loop replay 1800 & SL=$!                           # docker stats 5초 간격(메모리 시계열, 3회차 창 OOMKilled 원인 분리용)
replay r1                                                # 후보 B, C 순차, 후보마다 wait_clean
kill $SL
burst A application:8080 /api/products/search
stack_down
```

- OOMKilled 재발 시: `docker inspect -f '{{.State.OOMKilled}}' atlas-ev-evb-indexer-pg-1`로 확인, `stats` 마지막 사용량을 기록하고 `EV_INDEXER_MEM=1280m`(힙은 그대로 512 MiB)로 같은 창 안에서 `replay r2`를 한 번 더 실행(스택 한도 합 +640 MiB, 후보 B 기준 9,952 MiB 94.4%로 README 합계 표에 병기)
- 3회차 창의 근거: 한도 640m, 힙 384 MiB의 indexer 2개가 replay 중 `OOMKilled=true`(B 245,500행, C 240,500행에서 정지). 이번 값 960m, 힙 512 MiB는 산식 값이고 이 구간 사용량 시계열은 이번 창이 처음
- 판정 입력: `$EVB_OUT/replay.tsv`, `REPLAY`·`BOOT` 출력, B-1의 전체 스캔 소요(`scan-pg.ms`, `scan-os.ms`)와 비교(H6: replay < 전체 스캔), burst A의 `.search` 한 줄과 `LAGMAX`
- 소요 69분: 기동, 시드, 핫셋 18, replay 45(채움 1 + 후보별 최대 20 + 전환과 게이트 4), burst A 6
- 산출물 캡처 4장(`b2-*`): `b2-replay-group-lag.png`(panel 4, `replay-b-start`부터 `replay-c-end`), `b2-container-mem.png`(panel 9, 같은 범위), `b2-burst-a-search-p95.png`(panel 1), `b2-burst-a-write-p95.png`(panel 7)

### B-3: burst C, B(EXP-190)

```bash
source load-tests/event-platform/b-catalog-read-model/env.sh evb
export EVB_COMMIT=<sha> EVB_OUT=$HOME/atlas-evb-out/b3
B=load-tests/event-platform/b-catalog-read-model
source $B/run-lib.sh; source $B/rerun-lib.sh
stack_up && bash $B/import-dashboard.sh
seed_db; scan_fill; hotset
burst C indexer-os:8080 /api/read-model/products/search
burst B indexer-pg:8080 /api/read-model/products/search
bash load-tests/evidence/stack.sh compose evb --profile cand-b --profile cand-c --profile kafka-ui up -d kafka-ui
stack_down
```

- 판정 입력: `burst` 출력(`RESULT`, `RECOVERY`, `LAGMAX`, `LAG_P99_150S`), H2(p95 100 ms 이하, 오류율 0.1% 이하, dropped 1% 이하), H5(종료 뒤 lag 0까지 120초 이내, 정합 어긋남 0)
- 소요 58분: 기동, 시드, 스캔, 핫셋 36, burst 2 × 5 + 후보 전환 12
- 산출물 캡처 4장(`b3-*`): `b3-burst-search-p95.png`(panel 1), `b3-burst-lag-p99.png`(panel 3), `b3-burst-outbox.png`(panel 5), `b3-kafkaui-groups.png`(`http://127.0.0.1:28080/ui/clusters/ev/consumer-groups`). 범위는 `marks.tsv`의 `burst-C-start`부터 `burst-B-end`까지

### C-1: burst와 rebalance(EXP-191)

```bash
export EV_COMPOSE_FILES=$PWD/load-tests/event-platform/compose.kafka.yaml:$PWD/load-tests/event-platform/c-notification-consumer/compose.c.yaml
export EV_PROFILES="consumer fault" ATLAS_SMTP_HOST=toxiproxy ATLAS_SMTP_PORT=11026 EV_CONSUMER_CONCURRENCY=4
C=load-tests/event-platform/c-notification-consumer; S="bash load-tests/evidence/stack.sh"
bash load-tests/event-platform/run-gate.sh pre c1 && $S up c1 <commit>
python3 $C/harness.py c1 seed 50000
bash load-tests/event-platform/run-gate.sh warmup 180 c1
OUT=$HOME/atlas-c1-out/c1; mkdir -p $OUT
bash $C/scenario.sh c1 burst | tee -a $OUT/results.jsonl             # 종료코드 3 = 게이트 폐기, 다시 실행
for i in 1 2 3; do
  bash $C/scenario.sh c1 rebalance | tee -a $OUT/results.jsonl
  $S compose c1 stop consumer-4; $S compose c1 up -d consumer-3; sleep 60   # 다음 rebalance 전에 consumer 3대로 복귀
done
$S compose c1 --profile kafka-ui up -d kafka-ui
$S down c1
```

- `EV_CONSUMER_CONCURRENCY=4`: H3와 H5의 12 thread 값과 동일. 이전 창의 peak, burst, rebalance는 이 값의 기록이 0건이라 재측정에서 4로 고정하고 결과 표에 병기
- 판정 입력: burst의 lag 0까지 초와 중복, 누락, `failed`(규칙 120초 이하), rebalance 3 run의 중복 메일과 `failed`(H2 n=3)
- 소요 41분: 기동, 시드, 워밍업 14, burst 9.2 + 캡처 5, rebalance 3 × 4.2
- 산출물 캡처 4장(`c1-*`, uid `atlas-event-c`): `c1-burst-lag.png`(panel 1), `c1-burst-outcomes.png`(panel 2), `c1-rebalance-jvm.png`(panel 4, 마지막 rebalance run), `c1-kafkaui-group.png`(`http://127.0.0.1:28080/ui/clusters/ev/consumer-groups/atlas-notification-consumer`). 범위는 `results.jsonl`의 `start_ms`, `end_ms`

### C-2: 오염 run 재측정(EXP-191)

```bash
# 스택 기동과 seed 는 C-1과 같음(EV_CONSUMER_CONCURRENCY=4)
OUT=$HOME/atlas-c1-out/c2; mkdir -p $OUT
for i in 1 2 3; do bash $C/scenario.sh c1 peak | tee -a $OUT/results.jsonl; done          # H4, kafka-1 OOM run 대체
bash $C/scenario.sh c1 provider | tee -a $OUT/results.jsonl                                  # provider-1(오염) 대체
bash $C/scenario.sh c1 saturate | tee -a $OUT/results.jsonl                                  # 3대 x thread 4 = 12 thread
EV_CONSUMER_CONCURRENCY=1 $S compose c1 up -d --force-recreate consumer-1 consumer-2 consumer-3; sleep 90
bash $C/scenario.sh c1 saturate | tee -a $OUT/results.jsonl                                  # 3대 x thread 1 = 3 thread
$S compose c1 --profile kafka-ui up -d kafka-ui; $S down c1
```

- 대상: 1차 오염 run 중 clean 창에서 대체되지 않은 칸과 `kafka-1` OOM으로 폐기된 peak(H4), 한도 0건 포화에서 얻은 H5 Tc, provider-1
- 제외(P1): dup, kill9, broker, poison(불변식 칸, 한도 영향 작음), baseline(DB worker 경로, 별도 스택)
- 판정 입력: peak 3 run의 전달 지연 p99(규칙 10초 이하), saturate 2 run의 처리량과 Tc(예측 ±20%), provider의 DLQ와 누락
- 소요 41분: 기동, 시드, 워밍업 14, peak 3 × 3.7, provider 9, saturate 2 × 2.6 + 재기동 2
- 산출물 캡처 4장(`c2-*`, uid `atlas-event-c`): `c2-peak-lag.png`(panel 1), `c2-peak-outcomes.png`(panel 2), `c2-peak-process-time.png`(panel 5), `c2-provider-dlq.png`(panel 4)

### D-1: burst(EXP-192)

```bash
export EV_D_TAG=d192 EV_D_RESULTS=results-1255-env
R="python3 load-tests/event-platform/d-choreography-recheck/run.py"
$R up --lock-tag d192 --warmup-s 60                      # 안에 run-gate pre, 이미지 빌드
$R run --patterns a,c,d --scenarios burst --reps 3 --seed 192 --strict-gate --gate-wait 120 --lock-tag d192 --budget-min 75 --idx-base 2000
$R summary
$R up --evidence --lock-tag d192 --warmup-s 0 && $R evidence-load      # 캡처 때만 Grafana, Jaeger, Kafka UI 기동
$R down
```

- 예산이 끝나면 같은 명령으로 재개(결과가 있는 run은 건너뜀)
- 판정 입력: R6(burst 300/s 60초, 수렴 대기 180초 안 stuck 0), 규칙은 EXP-192 사전 등록 그대로. `contaminated` 필드는 게이트 결과
- 소요 60분: 기동·워밍업 5, run 9 × 6.1(재측정 32 run의 인접 run 간격 중앙값 368초)
- 산출물 캡처 4장(`d1-*`, uid `saga-recheck-192`, Grafana `127.0.0.1:23192`): `d1-stuck.png`(panel 3), `d1-latency-p95.png`(panel 5), `d1-tconv-p95.png`(panel 6), `d1-kafkaui-groups.png`(`http://127.0.0.1:28080`)

### D-2: X7r n=3(EXP-192)

```bash
export EV_D_TAG=d192 EV_D_RESULTS=results-1255-env
R="python3 load-tests/event-platform/d-choreography-recheck/run.py"
$R up --lock-tag d192 --warmup-s 60
$R run --patterns c,c0,d,d0 --scenarios X7r --reps 3 --seed 192 --strict-gate --gate-wait 120 --lock-tag d192 --budget-min 95 --idx-base 3000
$R summary
$R up --evidence --lock-tag d192 --warmup-s 0 && $R evidence-load
$R down
```

- 판정 입력: R2((d0) X7r 중복 효과 saga 1건 이상 2 run 이상이고 (d) 3 run 모두 0이면 인과 성립), R3((c)와 (c0) 중앙값 차이 10% 이내)
- 소요 78분: 기동·워밍업 5, run 12 × 6.1. 12 run이 한 창에 들어가지 않으면 같은 명령으로 두 번째 창에서 재개
- 산출물 캡처 3장(`d2-*`, uid `saga-recheck-192`): `d2-duplicate-effects.png`(panel 4), `d2-stuck.png`(panel 3), `d2-latency-p95.png`(panel 5)

### P0 밖 항목(범위 밖 결정)

| 항목 | 이유 | 재검토 조건 |
|---|---|---|
| A: H4b 쌍 6개, A0h, A1, A2, A4 칸 | 쓰기 쌍 비와 암별 칸은 상대값이라 컨테이너 한도 영향이 작음, 판정 입력 아님 | H1, H2 재측정 뒤 쓰기 경로 판정이 바뀌는 근거가 생길 때 |
| B: REL(관련도 일치율) | 저장소 내용 비교라 자원 비의존 | C 도입 판정 때 분석기 설정 조정 후 |
| C: dup, kill9, broker, poison, baseline | 건수와 불변식 칸, 한도 0건 환경의 값이 clean 창에서 이미 통과 | H3, H6, H7 판정이 흔들리는 run이 P0 창에서 나올 때, H9는 H4 peak가 뒤집힐 때 |
| D: X3, X6, base, (c0)(d0) X7 | 위반 건수 0 또는 기제가 같음, 실행 0건 셀은 판정 입력 아님 | burst나 X7r 결과가 R1, R5를 뒤집을 때 |
