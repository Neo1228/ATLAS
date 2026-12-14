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
| **스택 CPU 예산** | 컨테이너 `cpus` 합 ≤ VM CPU의 80%, 또는 CFS quota 없이 SUT를 cpuset 0-7(8 CPU)에 한정 | **8.0 CPU** |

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
| kafka-1, 2, 3 | 한도 0건, cpus 0건, 힙은 `kafka-server-start.sh` 기본 1 GiB(B만 오버레이로 512 MiB) | 힙 512 MiB, 한도 960m, CFS quota 해제, cpuset 0-7 | `compose.kafka.yaml:21-24` | 산식 512 × 1.6 + 128 = 947 → 960m. 한도 없는 broker 3대가 VM 메모리를 다퉈 C의 `kafka-1`이 OOMKilled(exit 137). B가 쓰던 힙 512 MiB를 공통값으로 승격 |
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
| search-os(#1261, 검색 전용 JVM) | 0개(없음) | 힙 384 MiB, 768m, cpus 0.75, profile `cand-c`, 포트 28103 | `compose.b.yaml`의 `search-os` | 같은 이미지에 `search-only` 역할(기본 꺼짐)만 켠 JVM. 산식 384 × 1.6 + 128 = 742 → 768m. 후보 C 위에 더하면 11,104 MiB(예산의 105.3%)라 예산 초과(EXP-190 "검색 전용 JVM 사전 등록"의 규칙 밖 판단), CFS quota 합 6.25 |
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
| pg-orch, loc, pay, led, ntf(5개) | 한도 0건 | 각 512m, cpuset 0-7, CFS quota 0건 | `compose.saga.yaml:19-20` | 17개 컨테이너에 `cpus` 0.4를 나누면 Python 서비스가 throttle로 꼬리 지연을 만들어 패턴 차이와 구분 불가 |
| svc-orch(오케스트레이터) | 한도 0건, 부하 생성기와 한 컨테이너(`ROLES: orch+client`) | 512m, cpuset 0-7, `ROLES: orch` | `compose.saga.yaml:91-94` | 부하 생성기를 SUT 프로세스와 분리 |
| svc-client(부하 생성기, 신규) | 0개(svc-orch 안에서 실행) | 384m, cpuset 8-9, `ROLES: client` | `compose.saga.yaml:96-101` | 생성기와 SUT의 CPU 경쟁 제거 |
| svc-location, payment, ledger, notify 각 2개(8개) | 한도 0건 | 각 384m, cpuset 0-7, CFS quota 0건 | `compose.saga.yaml:50-52` | svc-orch 행과 동일 |
| Kafka broker 3대 | 힙 1 GiB 기본, 한도 0건 | 힙 512 MiB, 960m, `cpus` 해제(`!reset`), cpuset 0-7 | `compose.saga.yaml:66-71` | 위와 동일 |
| Prometheus, Grafana, Renderer, Jaeger(evidence profile) | 한도 0건 | 변경 0건 | | 증거 캡처 때만 기동 |

- 스택 한도 합: 메모리 9,408 MiB(예산의 89.2%), CPU는 quota 합 0건이고 SUT 17개가 cpuset 0-7(VM CPU의 80%)을 공유
- quota를 뺀 근거: `--cpus`는 CFS quota, 평균 사용률이 한도 안이어도 100 ms 주기 안의 순간 초과가 throttle 발생(Docker 문서의 CFS 설명, USE 방법의 평균 대비 순간 포화 사례)
- 확인 방법: run마다 `run-gate.sh end`가 `cpu.stat`의 `nr_throttled`를 기록, 0 기대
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
| D | 한도 0건(무제한) | 9,408 MiB | 89.2% | 70.7% | quota 0건, cpuset 8 CPU | 80% |

- 합의 출처: `docker compose config --format json`의 `mem_limit`, `cpus` 합(기동한 profile의 컨테이너만, 관측 도구 제외)
- CPU 분리(전 스택 공통): SUT 컨테이너 cpuset 0-7, 부하 생성기(A, B의 k6, D의 svc-client) cpuset 8-9. A의 pgbench와 C의 `ev_load`는 postgres 컨테이너 안에서 돌아 이 분리 밖(한계는 아래 "측정 방법의 한계와 근거")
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
| (나) 부하 워밍업 | 기동과 시드 뒤 | 부하 하에서 15초 윈도를 반복, 첫 윈도 폐기, 이어진 3 윈도 p95의 범위(최대와 최소의 차를 평균으로 나눈 값) 0.15 이하와 기울기 0.05/윈도 이하이면 안정(최대 8 윈도, 초과 시 UNSTABLE), 부하 없는 sleep 대기 폐기, 안정 판정의 범위값이 그 창의 A/A 노이즈 하한 | `run-gate.sh`의 `warmup`과 `settle-check`, A `e2e.sh warmup`, B `warm-window.sh`와 `cand_up`, C `warm-window.sh`, D `run.py warmup` |
| (다) run 시작 | 매 run 직전 | `guard <lock-tag>` 종료코드 0 + 이 스택 컨테이너의 유휴 CPU 합이 VM CPU의 25% 미만(10 CPU면 250%). 호스트와 VM load1은 기록만. `--gate-wait` 안에 못 넘기면 DIRTY(폐기, 재실행) | `run-gate.sh start`, A `e2e.sh gate`·`compare/run.sh one_run`, B `wait_clean`, C `scenario.sh`, D `run_one` |
| (라) run 끝 | 매 run 직후 | 컨테이너 `cpu.stat`의 `nr_throttled`와 `nr_periods` 증가량을 기록, 비율 0.05 초과이면 THROTTLED 표기(그 run의 꼬리 지연은 quota 효과로 해석) | `run-gate.sh end`, A `e2e.sh endrun`·`compare/run.sh`, B `pair_run`, C `scenario.sh`, D `run.py` |

- 근거: guard는 다른 프로젝트 컨테이너(aiops-*)를 제외한 실험 컨테이너와 잠금 소유자를 확인, 스택 유휴 CPU는 자기 스택의 기동과 시드 잔여 부하를 직접 측정, 호스트 load1은 두 요인과 다른 프로젝트 부하의 합산이라 폐기 기준으로 부정확
- 한계: 호스트 load1을 기준에서 제외하므로 호스트 쪽 프로세스(다른 에이전트의 gradle 빌드, Testcontainers)와 aiops 컨테이너 부하는 게이트의 관측 밖, 원인은 guard의 `aiops-*` foreign 제외와 컨테이너 밖 프로세스 비관측
- 사례: EXP-190 보충 창의 VM load1 4.9~6.6 대 호스트 load1 10.99~16.34
- 대응: gate 기록의 `host_load1`로 사후 확인, 호스트 load1이 높은 채 CLEAN인 run은 결과 표에서 별도 표기
- 기록: `$ATLAS_LOCAL/cache/evidence/gate/gate.tsv`(저장소 밖), `measure-lock.sh` 수정 0건
- 이전 결과: 삭제 0건, 옛 규칙의 run은 각 EXP의 "측정 환경 교정(규칙 밖 판단)" 표에서 폐기 또는 재실행 대상으로 분류

## 측정 방법의 한계와 근거

비판 검토(ExpCritic) 결과를 반영한 측정 규칙. 출처는 이 절에서 열람해 확인한 문장에 한정

| 쟁점 | 규칙 | 출처 |
|---|---|---|
| 부하 모델 | 판정 값은 도착률 고정(open model) 부하에서 측정. k6는 arrival-rate executor가 open model이고 VU 기반 executor는 이전 iteration이 끝나야 다음이 시작하는 closed model | <https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/open-vs-closed/> |
| coordinated omission | closed model과 느린 응답 뒤 송신 지연은 지연 분포를 낮게 만듦. B의 k6 `constant-arrival-rate`는 `dropped_iterations`로 누락을 기록하고 판정 규칙에 포함 | <https://www.scylladb.com/2021/04/22/on-coordinated-omission/> |
| 자원 포화 | 자원마다 utilization, saturation, errors 3종을 기록. 평균 사용률이 낮아도 짧은 구간의 포화가 지연을 만듦. 그래서 run마다 컨테이너 유휴 CPU(게이트), throttle(`end`), 오류를 함께 기록 | <https://www.brendangregg.com/usemethod.html> |
| 도착률 대 처리율 | queueing 지연은 도착률 λ가 처리율 μ를 넘는 구간(ρ = λ/μ ≥ 1)에서 run 길이에 비례해 커짐. 평균 동시성 L = λW도 같은 관계로 Tomcat 스레드와 pool 크기 산정에 사용 | <https://en.wikipedia.org/wiki/Little%27s_law> |
| 0건/n의 상한 | 0건이 n번 관측되면 사건률의 95% 상한은 약 3/n(rule of three). 소표본의 정확한 단측 상한은 1 − 0.05^(1/n): n=2 77.6%, n=3 63.2%, n=4 52.7%, n=10 25.9% | <https://en.wikipedia.org/wiki/Rule_of_three_(statistics)> |
| consumer lag | offset lag는 건수 차이이고 지연 시간이 아님. 판정은 종단 시각 지표(요청 시각에서 도착 시각까지)를 우선하고 offset lag는 보조 | <https://docs.confluent.io/platform/current/monitor/monitor-consumer-lag.html>, <https://github.com/linkedin/Burrow/wiki> |
| CPU 한도 | `--cpus`는 CFS quota(`--cpu-period`, `--cpu-quota`)이고 cpuset은 코어 고정. 코어 고정으로 부하 생성기와 SUT를 분리 | <https://docs.docker.com/engine/containers/resource_constraints/> |

- 열람 범위: 위 URL 8개의 본문을 `fetch-doc.py`로 열어 표의 요지를 확인. Docker 문서에서 throttle 계수(`nr_throttled`)를 직접 설명하는 문장은 확인하지 못했고, 이 계수는 cgroup `cpu.stat` 필드명으로만 사용

### 워밍업과 A/A 노이즈

- 이전 방식: 스택 기동과 시드 뒤 고정 시간 sleep, 부하 0건이라 JIT, DB shared_buffers, Kafka page cache, connection pool 미가열
- 교정: 부하 윈도를 반복, 첫 윈도 폐기, 이어진 3 윈도의 p95 안정(범위 0.15 이하, 기울기 0.05/윈도 이하)일 때 종료
- D 서비스는 Python이라 JIT 워밍업은 없고 PostgreSQL과 Kafka의 cache, connection pool만 대상. D는 (d) base 윈도 4개 이상을 `run.py warmup`으로 실행
- A/A 노이즈 하한: 안정 판정에 쓴 마지막 3 윈도의 범위값, 후보 간 또는 팔 간 차이가 하한 이내이면 "차이 0건"으로 기록(순위 해석 0건), 값의 위치는 `gate.tsv`의 `warmup` 행과 `settle-<label>.tsv`
- A-2의 쌍 비교는 `CELLS="a0:W" ROUNDS=2`로 같은 암을 두 번 돌려 A/A 하한을 별도로 기록

### 통계 해석 한계

- 중복 인과(c0, d0 대 c, d): 팔당 n=3에서 3 대 3 완전 분리의 Fisher 정확 검정은 단측 p=0.05, 양측 p=0.10. 유의수준 0.05의 양측 판정에는 팔당 n ≥ 4가 필요(n=4 완전 분리는 양측 p=0.029)
- 0건 결과의 해석: n=3의 "0건"은 95% 상한 63.2%까지의 사건률과 양립. 그래서 "재현 0건, 근거 0건"을 "발생 0"으로 단정하는 표현 금지
- n=3 표현 정정: 앞 절의 R2 인과 "n=3", R1 "영구 stuck 근거 0건", H2 "중복 0건"은 표본 한계 안의 관측으로 해석. 재측정 계획의 팔당 n은 4로 올림
- 효과 크기가 작은 값(saga 1,123~1,142건 중 2~3건)은 검정력이 낮아 n 확대 외에 해소 수단 0건
- 단측과 양측의 구분: 3 대 3 완전 분리의 Fisher 정확 검정은 단측 p=0.05, 양측 p=0.10(위 첫 항목과 같은 값). 방향을 사전에 정한 가설(예: key 고정이 중복을 줄임)만 단측을 쓰고 사전 등록에 방향이 없으면 양측으로 판정
- 팔당 n과 검정력: 0.9 대 0 사건률 차이를 양측 0.05로 검출할 검정력은 팔당 n=4에서 0.66, n=6에서 0.89. n=4는 탐색 수준, n=6부터 판정 수준으로 취급
  - n 부족 셀: 판정 대신 상한 표기(0건/n의 95% 상한 3/n)
- 외부 근거: Elastic, [Seven tips for better Elasticsearch benchmarks](https://www.elastic.co/blog/seven-tips-for-better-elasticsearch-benchmarks)(2026-12-13 열람) "you need to repeat the same experiment multiple times and conduct a statistical significance test."

### 도착 간격과 queueing 지연

- C의 `ev_load`는 100 ms마다 한 묶음을 commit하고 D의 부하 생성기도 고정 간격: 도착이 등간격이라 포아송 도착보다 queueing 지연이 낮게 나옴(M/D/1 쪽 하한)
- 결론: ρ < 1에서 잰 p99도 실제 도착 분포에서는 더 클 가능성. 판정은 "이 도착 모델에서"로 한정해 기록
- C의 이전 peak(알림 200건/s, 감사 300건/s): 처리율 μ 99~195건/s 대비 ρ > 1이라 전달 지연 p99 61.6초와 60.4초는 queue 누적이 run 길이(60초)에 비례해 생긴 값. 교정 환경에서는 saturate로 μ를 먼저 재고 λ = 0.5μ(감사 100건/s)에서 peak를 재측정, 부하 구간 마지막 30초의 consumer lag 증가가 0이면 ρ < 1 확인, 증가하면 λ를 0.7배로 낮춰 재실행

### lag 표본과 종단 지표

- C의 `watch`는 1초, B의 lag 표본은 3초 간격: offset lag는 표본 사이의 변동 누락과 시간 지연 미반영
- 판정 우선순위: C는 전달 지연(`delivery_delay_s`, 요청 시각부터 Mailpit 도착까지), B는 색인 지연(`catalog_search_index_lag_seconds`, 변경 시각부터 저장소 반영까지)과 `lag0_since`(부하 종료부터 반영 완료까지 초), A는 투영 지연(`atlas_settlement_projection_lag_seconds`). offset lag는 보조 지표

### CPU 분리의 한계

- SUT cpuset 0-7, 부하 생성기 cpuset 8-9. 부하 생성기가 postgres 컨테이너 안에서 도는 A의 pgbench와 C의 `ev_load`(SQL 프로시저)는 SUT의 CPU와 분리 불가, 해당 PostgreSQL 컨테이너의 `cpus` 안에서 DB와 경쟁
- 모든 run에서 `run-gate.sh end`의 THROTTLED 표기를 확인하고, 표기가 있는 run은 꼬리 지연을 quota 효과로 분리해 표에 기록
- D 서비스 분리(svc-orch와 svc-client)는 `docker compose config -q` 통과까지만 확인, 컨테이너 기동과 run 실행은 0건. 첫 창 D-1의 `run.py warmup`이 첫 실행 스모크

## 재이행 창 순서

비판 검토를 반영한 9개 필수 창과 조건부 1개 창, 합계 402분(이전 계획: 14개 창, 725분). 창당 기본 30~46분에 신규 항목 5~7분. 신규 항목: 부하 워밍업과 A/A 노이즈 하한, saturation sweep(C의 saturate와 B의 후보 전환), throttle 기록. 순서는 A-1, A-2, B-1, B-2, C-1, C-2, D-1, D-2, D-3(조건부 D-4). 창마다 스택 정지 또는 down 뒤 `measure-lock.sh release`, 다음 창은 새로 `acquire`(대기자가 있으면 3분 쿨다운)

| 창 | 잠금 tag = `atlasexp` 라벨 | 항목 | 기본(분) | 신규(분) | 합(분) | `acquire` 분 |
|---|---|---|---:|---:|---:|---:|
| A-1 | `eva` | H1, H2 steady 3(부하 워밍업 윈도 포함) | 40 | 7 | 47 | 60 |
| A-2 | `eva-cmp` | H4b 쌍 6(12 run), A/A 2 run | 30 | 5 | 35 | 50 |
| B-1 | `evb` | 적재, 전체 스캔, 핫셋, C100 후보 C 연속 3회 | 46 | 6 | 52 | 70 |
| B-2 | `evb` | 이어받은 스택에서 C100 후보 B, A 각 3회, BURST C, B, A 각 1 | 46 | 5 | 51 | 70 |
| C-1 | `c1` | saturate 2, peak(ρ < 1) 3, rebalance 2 | 40 | 6 | 46 | 60 |
| C-2 | `c1` | burst 1(GUI), rebalance 1, baseline 2 | 40 | 5 | 45 | 60 |
| D-1 | `d192` | burst (a)(c)(d) 각 1, (d) X3 3 | 45 | 6 | 51 | 70 |
| D-2 | `d192` | X7r (d)(d0) 각 2 | 32 | 5 | 37 | 50 |
| D-3 | `d192` | X7r (d)(d0) 각 2(팔당 누적 4) | 33 | 5 | 38 | 50 |
| 합계 | | 9개 창 | 352 | 50 | 402 | |
| D-4(조건부) | `d192` | burst (c)(d) stuck 0이면 각 2 추가 | 33 | 5 | 38 | 50 |

- 창 소요 실측(B): B-1 38분(기동, 시드, B 스캔 123 s, C 스캔 23 s, C100 3회, 캡처 포함, 폐기 run 2건과 하네스 수정 포함), B-2 26분(후보 B, A 각 3회, burst 3회, 캡처 포함)
- 영역별 기본 합: A 70, B 92, C 80, D 110
- A 창 실측: A-1 잠금 취득부터 release까지 약 22분(예상 47분, 기준선 대기 220초와 `seed` 실패 재개 포함), A-2 약 14분(예상 35분), 두 창 모두 예상보다 짧은 소요
- 소요의 근거: 각 EXP "재측정 계획" 절의 환산값, 기동과 시드 시간은 기록 0건이라 가정, 첫 창에서 실측해 갱신
- 스택 한도 합(예산 10,547 MiB 대비): A 8,832(83.7%), B 후보 A 6,304, 후보 B 9,312, 후보 C 10,336(98.0%), C 9,216(87.4%), D 9,408(89.2%)

### 모든 창의 공통 절차

```bash
M=.omp/scripts/measure-lock.sh; TAG=<잠금 tag>          # 위 표의 tag. 스택 tag(EV_TAG)와 같아야 guard 가 내 컨테이너로 인식
git fetch -q origin; bash $M status                      # 대기열과 라벨 컨테이너 확인
bash $M acquire $TAG <acquire 분>                        # 창 시간 전체를 한 번에 잡는다(쿨다운 때문에 중간 해제 금지)
( while sleep 1500; do bash $M heartbeat $TAG; done ) & HB=$!    # 25분마다
bash load-tests/event-platform/run-gate.sh pre $TAG      # (가) 기준선 8 미만 + guard 0, 아니면 스택을 올리지 않는다
#   ... 창별 명령(아래) ...
kill $HB; <스택 down 또는 정지>; bash $M release $TAG
```

- (나) 부하 워밍업, (다) run 시작, (라) run 끝 throttle 기록은 창별 명령 안에 포함(`e2e.sh`의 `warmup`, `gate`, `endrun`, `rerun-lib.sh`의 `cand_up`, `wait_clean`, `pair_run`, `scenario.sh`, `run.py`)
- 판정 값에 붙이는 표기: 각 run의 `THROTTLED` 여부, 창의 A/A 노이즈 하한(`gate.tsv`의 `warmup` 행), 호스트 load1(기록만)
- DIRTY 또는 DISCARD 출력: 그 run 폐기, 같은 셀 재시도(최대 3회), 계속 실패하면 실행 0건으로 기록
- 앱 이미지: 창 전에 한 번 `bash load-tests/evidence/stack.sh image <commit>`(빌드 시간은 창 소요에 불포함), `<commit>`은 이 브랜치의 HEAD
- 원자료는 저장소 밖: A `$ATLAS_LOCAL/out/eva/e2e-1255env`, B `$ATLAS_LOCAL/out/evb/b12`, C `$ATLAS_LOCAL/out/c1/<창>`, D `$ATLAS_LOCAL/cache/d192/results-1255-env`
- 캡처 도구: `bash load-tests/evidence/render-panel.sh <uid> <panelId> <from_ms> <to_ms> $PNG/<이름>.png`(Kafka UI는 `capture-url.sh`)
- 캡처 위치: `PNG=$ATLAS_LOCAL/cache/evidence/png/1255-env`(저장소 밖)
- 캡처 검증: 창 끝에 `python3 .omp/scripts/evidence-check.py --files $PNG/<창>-*.png`와 `read`로 직접 열어 확인한 뒤 `publish.sh`
- Kafka UI는 창 끝에서만 기동: `bash load-tests/evidence/stack.sh compose <tag> --profile kafka-ui up -d kafka-ui`(D는 `up --evidence`)

### A-1: H1, H2 steady(EXP-189)

```bash
export TAG=eva LOCK_TAG=eva COMMIT=<sha> OUT=$ATLAS_LOCAL/out/eva/e2e-1255env
E="bash load-tests/event-platform/a-settlement-projection/e2e.sh"
$E up && $E seed && $E enable
$E warmup                                                # 부하 윈도(쓰기 100건/s + 조회 50건/s 15초) 반복, 첫 윈도 폐기, 3 윈도 안정까지. 이전 "가동 직후 run"을 대체
steady() { for t in 1 2 3; do $E gate "$1" && break; sleep 30; done || return 1
           { $E reads 120 50 "$1" & $E load 100 120 "$1"; wait; }; $E endrun "$1"; $E verify "$1"; }
for s in s1 s2 s3; do steady $s; done                    # 게이트 통과 steady 3개 필요, 최대 5회 시도
$E down
```

- 판정 입력: k6 p95(`$OUT/<label>.k6.out`), lag p99(Prometheus `atlas_settlement_projection_lag_seconds` histogram `increase`, run 창에서 앞 15초 제외), `verify`의 `differing_lines`와 `drift_rows`
- 해석 표기: steady 3개의 p95 범위가 창의 A/A 하한 이내이면 "run 간 차이 없음"
- 소요 47분: 기동과 시드 20(가정), 부하 워밍업 7, 측정 20(이전 창 `events.log` 구간 1,260초에서 s4 제외)
- 산출물 캡처 4장(`a1-*`): `a1-lag-p99.png`(uid `atlas-a-projection` panel 1), `a1-read-p95.png`(panel 4), `a1-group-lag.png`(panel 2), `a1-kafkaui-group.png`(`http://127.0.0.1:28080/ui/clusters/ev/consumer-groups/atlas-settlement-projection`). 범위는 `$OUT/events.log`의 `load_start label=s1`부터 `load_end label=s3`까지 epoch ms

### A-2: H4b 쓰기 쌍 6개와 A/A(EXP-189)

```bash
export LOCK_TAG=eva-cmp OUT=$ATLAS_LOCAL/out/eva/cmp-1255env JOURNALS=500000
RUN="bash load-tests/event-platform/a-settlement-projection/compare/run.sh"
$RUN up                                                  # 안에 run-gate pre. 컨테이너 라벨 eva-cmp
CELLS="a0:W" ROUNDS=2 $RUN cells                         # A/A: 같은 암 2회(a0_W_r1, a0_W_r2). 노이즈 하한 = |p50 차|/평균
mv $OUT/a0_W_r1 $OUT/aa_r1; mv $OUT/a0_W_r2 $OUT/aa_r2
PAIRS=6 PAIR_START=21 PAIR_SEED=3191 $RUN pairs          # 쌍 21~26(a0 대 a3, 순서 AB/BA 균형)
$RUN summary; $RUN down
```

- 판정 입력: H4b 규칙(clean 쌍 ≥ 5, p50 비 중앙값 ≤ 1.10, 최대 ≤ 1.15)을 쌍 6개에 같은 규칙으로 적용, 기존 clean 쌍과 합산하지 않고 새 표로 기록. 비가 A/A 하한 이내이면 "차이 없음"
- 소요 35분: 기동, 마이그레이션, 시드 16(가정), A/A 2 run 3, 쌍 12 run 8(이전 `cmp3`의 run당 약 39초), 쌍 사이 DB 복사 5, 신규 항목 5 중 일부 포함
- 산출물: 캡처 0장(상대값 표가 정본, GUI 화면은 pgbench 단일 컨테이너라 Grafana 대상 아님). 표는 `summarize.py` 출력

### B-1: 적재, 전체 스캔, C100 후보 C(EXP-190)

```bash
source load-tests/event-platform/b-catalog-read-model/env.sh evb
export EVB_COMMIT=<sha> EVB_OUT=$ATLAS_LOCAL/out/evb/b12
B=load-tests/event-platform/b-catalog-read-model
source $B/run-lib.sh; source $B/rerun-lib.sh
stack_up && bash $B/import-dashboard.sh                  # stack_up 안에 run-gate pre
seed_db                                                  # 300,120건
scan_fill                                                # 후보 B 후 C 순차 적재(전체 스캔), 후보마다 cand_up 의 부하 워밍업과 wait_clean
hotset
p95_series C; write_path_check; check_consistency p100-c os
stack_stop                                               # 볼륨과 데이터 유지, 창 끝 release
```

- 판정 입력: `$EVB_OUT/c100-{1,2,3}.search`(p95, 오류율, dropped), `.write`, C100 규칙은 EXP-190 사전 등록 그대로. 3회 중 p95 > 100 ms가 1회라도 있으면 C100 ✗, 3회 모두 이하이면 3회 연속 통과(통계 해석: 3회 통과는 p95 100 ms 초과 확률의 95% 상한 63.2%와 양립)
- 이전 창에서 B와 C를 동시에 채운 전체 스캔 소요(B 254.4초, C 89.9초)와 이번 후보별 개별 값은 직접 비교 불가
- 소요 52분: 기동 3, 시드 10(가정), 스캔 18, 핫셋 1, C100 후보 C 3 run 6, 후보 C 부하 워밍업과 A/A 6 + 여유
- 산출물 캡처 4장(`b1-*`, uid `atlas-b-catalog-read-model`): `b1-search-p95.png`(panel 1), `b1-write-p95.png`(panel 7), `b1-container-cpu.png`(panel 8), `b1-container-mem.png`(panel 9). 범위는 `marks.tsv`의 `c100-1-start`부터 `c100-3-end`까지

### B-2: C100 후보 B, A와 BURST(EXP-190)

```bash
source load-tests/event-platform/b-catalog-read-model/env.sh evb
export EVB_COMMIT=<sha> EVB_OUT=$ATLAS_LOCAL/out/evb/b12     # B-1과 같은 디렉터리(hotset.json 재사용)
B=load-tests/event-platform/b-catalog-read-model
source $B/run-lib.sh; source $B/rerun-lib.sh
stack_resume                                             # run-gate pre, 정지한 기본 컨테이너 재기동, 응용 부하 워밍업. 재적재 생략
p95_series B; check_consistency p100-b pg
p95_series A
burst C indexer-os:8080 /api/read-model/products/search
burst B indexer-pg:8080 /api/read-model/products/search
burst A application:8080 /api/products/search
bash load-tests/evidence/stack.sh compose evb --profile cand-b --profile cand-c --profile kafka-ui up -d kafka-ui
stack_down
```

- 재적재 절감: B-1과 B-2가 데이터 볼륨을 공유해 기동, 시드, 스캔 약 31분을 한 번만 수행(이전 계획은 창마다 재적재)
- 판정 입력: `burst` 출력(`RESULT`, `RECOVERY`, `LAGMAX`, `LAG_P99_150S`), H2(p95 100 ms 이하, 오류율 0.1% 이하, dropped 1% 이하), H5(종료 뒤 lag 0까지 120초 이내, 정합 어긋남 0). 종단 지표(`LAG_P99_150S`, `RECOVERY`)를 offset lag 표본보다 우선
- 소요 51분: 재개와 워밍업 6, C100 후보 B 3 run 6 + 전환 6, C100 후보 A 3 run 6 + 전환 3, burst 3 × 5 + 전환 6, 캡처 3
- 산출물 캡처 4장(`b2-*`): `b2-burst-search-p95.png`(panel 1), `b2-burst-lag-p99.png`(panel 3), `b2-burst-outbox.png`(panel 5), `b2-kafkaui-groups.png`(`http://127.0.0.1:28080/ui/clusters/ev/consumer-groups`). 범위는 `marks.tsv`의 `burst-C-start`부터 `burst-A-end`까지

### B-3: 공정 대안 비교(EXP-190 #1259)

```bash
export EVB_COMMIT=<sha>                                  # 이 브랜치의 이미지 커밋
B=load-tests/event-platform/b-catalog-read-model
bash $B/window-b3.sh c                                   # acquire evb 110분. 안에서 stack_resume, replica 초기화, 후보 C 적재, W0, A, A-S, A-P, A-R, C, (조건부) A-PS, A-RS
bash $B/window-b3-topup.sh                               # 후보 C 보충 run(연속 run을 못 채웠을 때), 끝에 status-breakdown.py. 캡처 단계는 대시보드 미적재로 실패. 증거 창은 `window-b3-evidence.sh`(EXP-190 "GUI 증거")
python3 $B/summarize-variants.py $EVB_OUT/variants.tsv   # 사전 등록 규칙(연속 3회 통과) 판정 표
```

- 창 `a`(`window-b3.sh a`): 기동, 시드, 핫셋, replica 초기화, DB 단 비교(`sql_bench`)까지 하고 스택을 정지. 창 `c`가 그 볼륨을 이어받는 구조
- 판정 입력: `variants.tsv`(run 줄), `status-breakdown.tsv`(응답 상태와 Hikari 대기), `*.repl`(`pg_stat_replication`의 `replay_lag` 표본), `sql-bench.report`
- 후보 전환: `variants-lib.sh`의 `app_variant <A|AS|AP|APS|AR|ARS>`가 같은 이미지의 `application` 컨테이너를 환경 변수(`EV_SRP_*`, `EV_SQL_S1`)만 바꿔 다시 만들고 replica는 AR 계열에서만 기동(profile `cand-r`)
- 자원: A 기본 6,304 MiB에 replica 2,048 MiB를 더해 8,352 MiB(예산 10,547 MiB의 79.2%), `cpus` 7.0
- 실측 소요: 창 `c` 1시간 10분(기동 재개 2분, 후보 C 스캔 41초, W0 4분, 후보 6종 run 3개씩과 전환 워밍 약 50분), 보충 창 8분. 1차 시도 2회는 유효 run 0건(EXP-190 "공정 대안 비교의 환경과 폐기 run")
- 교훈: heartbeat는 4분 간격(25분은 세션 무활동 15분 규칙에 걸려 잠금 회수), 창 스크립트는 환경 변수를 직접 지정(`ATLAS_APP_IMAGE` 잔존 방지), 쓰기 k6의 토큰은 run 직전에 취득

### B-4: 검색 전용 JVM과 요인 분리(EXP-190)

```bash
export EVB_COMMIT=<sha>                                  # 이 브랜치의 커밋
bash load-tests/event-platform/b-catalog-read-model/window-b4.sh   # acquire evb 35분. 기동, 시드, W0, 후보 C 적재, search-os, 칸 7종, 캡처, stack_down
python3 load-tests/event-platform/b-catalog-read-model/summarize-split.py $EVB_OUT/variants.tsv $EVB_OUT/os-stats.tsv
```

- 칸: SPLIT(판정), W1(검색 0건/s), REFRESH(`refresh_interval` 5s), TRANSLOG(`translog.durability` `async`), LATER(기본값, 워밍 3쌍 뒤), UNSPLIT(검색을 `indexer-os`로). 설정은 `PUT product_search/_settings`로 한 번에 하나만 바꿈
- 실측 소요: 잠금 29분 19초(기동 56초, 시드 3분 31초, W0 4분 25초, 후보 C 기동과 적재 1분 39초, `search-os` 기동과 워밍업 2분 3초, 칸 7종 약 15분, 캡처와 정리 약 40초)
- 이미지 빌드는 같은 커밋의 캐시가 있으면 0초. 창 시작에서 빌드하면 잠금 시간에 포함되므로 사전 `stack.sh image <commit>`을 권장
- 산출물 캡처 3장(`b4-*`): 검색 p95(패널 1), 쓰기 API p95(패널 7), `application` CPU flamegraph(`capture-url.sh`로 HTML을 높이 3,420 px로 캡처)

### C-1: saturate, peak, rebalance(EXP-191)

```bash
export EV_COMPOSE_FILES=$PWD/load-tests/event-platform/compose.kafka.yaml:$PWD/load-tests/event-platform/c-notification-consumer/compose.c.yaml
export EV_PROFILES="consumer fault" ATLAS_SMTP_HOST=toxiproxy ATLAS_SMTP_PORT=11026 EV_CONSUMER_CONCURRENCY=4
C=load-tests/event-platform/c-notification-consumer; S="bash load-tests/evidence/stack.sh"
bash load-tests/event-platform/run-gate.sh pre c1 && $S up c1 <commit>
python3 $C/harness.py c1 seed 50000
bash load-tests/event-platform/run-gate.sh warmup c1 8 -- bash $C/warm-window.sh c1     # 부하 윈도(알림 40건/s + 감사 40건/s 15초), 첫 윈도 폐기
OUT=$ATLAS_LOCAL/out/c1/c1; mkdir -p $OUT
bash $C/scenario.sh c1 saturate | tee -a $OUT/results.jsonl     # 3대 x thread 4 = 12 thread. μ = 3,000건 / (주입 5초 + drain 초)
#   λ = 0.5 x μ 알림(정수 내림), 감사 100건/s 로 PEAK_* 를 정한다(예: μ 140 이면 PEAK_NOTIF=70)
export PEAK_NOTIF=<0.5 x μ> PEAK_AUDIT=100 PEAK_SECS=60
for i in 1 2 3; do bash $C/scenario.sh c1 peak | tee -a $OUT/results.jsonl; done
bash $C/scenario.sh c1 saturate | tee -a $OUT/results.jsonl     # 같은 스택에서 한 번 더(μ 재현성 확인, 같은 thread 4)
for i in 1 2; do
  bash $C/scenario.sh c1 rebalance | tee -a $OUT/results.jsonl
  ATLAS_APP_IMAGE=atlas-application:ev-<sha12> $S compose c1 --profile consumer-scale stop consumer-4; ATLAS_APP_IMAGE=atlas-application:ev-<sha12> $S compose c1 up -d --no-build consumer-3; sleep 60   # 다음 rebalance 전에 consumer 3대로 복귀
done
$S down c1
```

- 이전 run과 달라진 점: 도착률이 이전 peak(알림 200건/s + 감사 300건/s)가 아니라 μ의 절반. 이 변경은 사전 등록(200건/s) 대비 규칙 밖 판단이며 H4의 p99 10초 기준은 그대로 적용하되 "측정한 μ의 0.5배 도착률에서"로 한정
- ρ < 1 확인: 각 peak run의 `lag.csv`에서 부하 구간 마지막 30초의 consumer lag 기울기가 0 이하. 위반 시 그 run은 ρ ≥ 1 인공물로 표기, λ × 0.7로 같은 셀 재실행
- saturate의 thread 3 값은 이전 창 결과(약 68건/s)를 인용하고 재측정 0건: 같은 H5 규칙의 Tc 확인은 thread 12 한 점으로 수행, 한 점이므로 산식 ±20% 검증은 한 점 비교에 한정
- 판정 입력: peak 3 run의 전달 지연 p99(종단 시각 지표), saturate의 μ, rebalance 2 run의 중복 메일과 `failed`(C-2와 합쳐 n=3)
- 소요 46분: 기동, 시드 14, 부하 워밍업 6, saturate 2 × 2.6, peak 3 × 3.7, rebalance 2 × 4.5 + 게이트 3
- 산출물 캡처 4장(`c1-*`, uid `atlas-event-c`): `c1-peak-lag.png`(panel 1), `c1-peak-outcomes.png`(panel 2), `c1-peak-process-time.png`(panel 5), `c1-rebalance-jvm.png`(panel 4, 마지막 rebalance run)

### C-2: burst, rebalance, baseline(EXP-191)

```bash
# 기동, seed, 부하 워밍업은 C-1과 같음(EV_CONSUMER_CONCURRENCY=4, PEAK_* 는 C-1에서 정한 값 재사용)
OUT=$ATLAS_LOCAL/out/c1/c2; mkdir -p $OUT
bash $C/scenario.sh c1 burst | tee -a $OUT/results.jsonl                                    # 종료코드 3 = 게이트 폐기, 다시 실행(burst 는 의도된 과부하 ρ > 1)
bash $C/scenario.sh c1 rebalance | tee -a $OUT/results.jsonl                                 # rebalance 누적 n=3
$S compose c1 --profile kafka-ui up -d kafka-ui                                              # burst GUI 캡처는 이 시점
EV_RELAY_ENABLED=false EV_DB_WORKER=true $S compose c1 up -d --force-recreate application application-2
$S compose c1 stop consumer-1 consumer-2 consumer-3                                          # DB worker 경로 전환
bash load-tests/event-platform/run-gate.sh warmup c1 8 -- bash $C/warm-window.sh c1
for i in 1 2; do bash $C/scenario.sh c1 baseline | tee -a $OUT/results.jsonl; done          # peak 와 같은 PEAK_* 도착률
$S down c1
```

- 판정 입력: burst의 전달 지연과 lag 0까지 초(종단 시각 지표 우선), 중복, 누락, `failed`, rebalance 3 run의 중복 메일과 `failed`(H2, 0건이 3번이면 사건률 95% 상한 63.2%와 양립), baseline 2 run과 peak 3 run의 같은 도착률 대조(H9)
- 소요 45분: 기동, 시드, 부하 워밍업 19(기동 14 + 5), burst 9.2 + 캡처 5, rebalance 1 × 4.5, 경로 전환 3, baseline 2 × 1.5 + 게이트
- 산출물 캡처 4장(`c2-*`, uid `atlas-event-c`): `c2-burst-lag.png`(panel 1), `c2-burst-outcomes.png`(panel 2), `c2-burst-jvm.png`(panel 4), `c2-kafkaui-group.png`(`http://127.0.0.1:28080/ui/clusters/ev/consumer-groups/atlas-notification-consumer`). 범위는 `results.jsonl`의 burst run `start_ms`, `end_ms`

### D-1: burst와 X3(EXP-192)

```bash
export EV_D_TAG=d192 EV_D_RESULTS=results-1255-env
R="python3 load-tests/event-platform/d-choreography-recheck/run.py"
$R up --lock-tag d192                                    # 안에 run-gate pre, 이미지 빌드. svc-orch 와 svc-client 가 분리되어 올라옴
$R warmup --lock-tag d192 --max-windows 8                # (d) base 윈도 반복, 첫 윈도 폐기, 3 윈도 안정. 분리된 구성의 첫 기동 스모크 겸용
$R run --patterns a,c,d --scenarios burst --reps 1 --seed 192 --strict-gate --gate-wait 120 --lock-tag d192 --budget-min 40 --idx-base 2000
$R run --patterns d --scenarios X3 --reps 3 --seed 192 --strict-gate --gate-wait 120 --lock-tag d192 --budget-min 40 --idx-base 2100
$R summary
$R up --evidence --lock-tag d192 && $R evidence-load      # 캡처 때만 Grafana, Jaeger, Kafka UI 기동
$R down
```

- 예산이 끝나면 같은 명령으로 재개(결과가 있는 run은 건너뜀)
- 판정 입력: R6(burst 300/s 60초, 수렴 대기 180초 안 stuck 0)과 R1((d) X3 3 run), 규칙은 EXP-192 사전 등록 그대로
- throttle 표기: 각 run의 `throttle` 필드가 THROTTLED이면 그 run의 지연 값은 quota 효과로 분리
- 통계 해석: burst (c)(d) n=1은 가설 검정이 아닌 존재 확인, stuck 0이면 D-4에서 각 2회 추가(0건 3번이면 재발률 95% 상한 63.2%와 양립)
- X3 해석: (d) X3 3 run이 모두 stuck 0이어도 "영구 stuck 근거 0건"은 같은 상한 안의 관측
- 소요 51분: 기동 5, 부하 워밍업 6, run 7 × 6.1 = 43 중 예산 안 일부(burst 3 run + X3 3 run = 6 run 37) + 캡처 3
- 실측(#1255 재이행, D-1 창): 잠금 07:00~07:43 KST 43분에 D-1, D-4, D-2, D-3 18 run과 캡처까지 완료(기동 15초(이미지 캐시), 워밍업 윈도 4개 150초, burst run 약 144초, X3 run 약 42초, X7r run 약 38초), 계획의 run당 6.1분(burst stuck 포화 포함 값)보다 짧았고 값은 이 환경 한정
- 산출물 캡처 4장(`d1-*`, uid `saga-recheck-192`, Grafana `127.0.0.1:23192`): `d1-stuck.png`(panel 3), `d1-latency-p95.png`(panel 5), `d1-tconv-p95.png`(panel 6), `d1-kafkaui-groups.png`(`http://127.0.0.1:28080`)

### D-2, D-3: X7r (d)(d0) 팔당 n=4(EXP-192)

```bash
export EV_D_TAG=d192 EV_D_RESULTS=results-1255-env
R="python3 load-tests/event-platform/d-choreography-recheck/run.py"
$R up --lock-tag d192
$R warmup --lock-tag d192 --max-windows 8
# D-2
$R run --patterns d,d0 --scenarios X7r --reps 2 --seed 192 --strict-gate --gate-wait 120 --lock-tag d192 --budget-min 30 --idx-base 3000
# D-3(다른 창): --seed 193 --idx-base 4000 으로 같은 명령을 한 번 더(팔당 누적 4)
$R summary
$R up --evidence --lock-tag d192 && $R evidence-load
$R down
```

- 판정 입력: R2 재정의, 사전 등록의 "(d0) 3 run 중 2 이상, (d) 3 run 모두 0"을 "(d0) 4 run 중 2 이상, (d) 4 run 모두 0"으로 변경(규칙 밖 판단, 사유는 통계 해석 한계: 3 대 3 완전 분리 Fisher 양측 p=0.10, 4 대 4는 0.029). 두 arm이 두 창에 걸쳐 있으므로 창은 배치 변수로 기록하고 창별로 (d), (d0) 각 2 run씩 균형 배치
- 효과 크기: (d0) 이전 값 saga 1,123~1,142건 중 2~3건. A/A 하한과 별개로 건수가 작아 n 확대가 유일한 수단
- (c)(c0) X7r는 생략(아래 범위 밖 결정)
- 소요 D-2 37분, D-3 38분: 기동 5, 부하 워밍업 5, run 4 × 6.1 = 24 + 캡처 3
- 산출물 캡처 3장(`d2-*`, uid `saga-recheck-192`): `d2-duplicate-effects.png`(panel 4), `d2-stuck.png`(panel 3), `d2-latency-p95.png`(panel 5). D-3 창에서 갱신 캡처 1세트

### D-4(조건부): burst (c)(d) 추가 2회씩

- 조건: D-1의 burst (c)(d) run이 stuck 0이면 실행, 1건 이상이면 실행 0건(이미 재현)
- 명령: `$R run --patterns c,d --scenarios burst --reps 2 --seed 194 --strict-gate --gate-wait 120 --lock-tag d192 --budget-min 35 --idx-base 5000`
- 소요 38분: 기동 5, 부하 워밍업 5, run 4 × 6.1 + 캡처 3

### 생략(범위 밖 결정)

| 항목 | 생략 이유 | 재검토 조건 |
|---|---|---|
| A: A0h, A1, A2, A4 칸 | 상대 비교라 판정 입력 제외, 환경 의존 낮은 칸 | H4b 쌍 중앙값이 1.10 초과 또는 A2, A4 채택 논의가 생길 때 |
| B: REPLAY(H6) | 소요 45분 대비 판정 영향 작음(H6는 범위 밖 결정으로 유지 중), 3회차 창의 OOMKilled는 한도 교정으로 대응 | indexer 한도 960m에서 짧은 스모크(상품 수 축소)로 OOMKilled 0건 확인 뒤, 또는 운영 reindex 절차 결정 때 |
| B: REL(관련도 일치율) | 저장소 내용 비교라 자원 비의존 | C 도입 판정 때 분석기 설정 조정 후 |
| C: kill9, broker, poison, dup | 건수와 불변식 칸이라 환경 비의존이고 이전 clean 창에서 성립, dup은 통합 테스트로 대체(해당 테스트 대조는 이 문서 작성 시 수행 0건) | H3, H6, H7 판정이 흔들리는 run이 P0 창에서 나올 때 |
| D: (c)(c0) X7r | key 무관 판정(R3)은 앞 절 3 대 3에서 1,129 대 1,138로 차이 0.8% | (d)(d0) X7r 결과가 앞 절과 반대로 나올 때 |
| D: X6 | 위반 기제가 EXP-183과 동일 | (d) X7r 재현이 깨질 때 |
| D: (c) X3, X8b, X11 반복 | 위반 건수 0 또는 기제 동일 | burst 재측정에서 (c) 결과가 뒤집힐 때 |
| D: (c0)(d0) base, X7 | 실행 0건 셀, 판정 입력 아님 | R4 판정이 필요해질 때 |
