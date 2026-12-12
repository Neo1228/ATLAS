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
