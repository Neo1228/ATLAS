# EXP-091: broker pause 뒤 같은 키의 높은 버전이 낮은 버전보다 먼저 첫 전달되는 원인은 무엇이고 어디서 막아야 하는가

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `20 workflows/s`, VU `VU 미해당: producer 1, consumer group 1`, S/P `-`

- 질문: [#644](https://github.com/Neo1228/ATLAS/issues/644)에서 `pause20`을 새 스택에서 처음 도는 실행(run-1)에 한해 같은 workflow의 v2가 v1의 첫 전달보다 앞선 offset에 쌓인 사례(보조 실행 39회 중 3회, 누락 0). 원인(producer, relay, 감사 도구, broker 중 어느 층)은 무엇이고, 가장 단순한 올바른 층에서 어떻게 막는가? 그리고 같은 consumer group의 소비자 둘 사이에 리밸런스가 일어나도 `(workflowId, version)` 단위의 실효 1회 적용이 유지되는가?
- 상태: 완료(로컬). 가설 절과 "수정 이력"은 실행 전 커밋(git 이력이 증거, 수정 1~5는 해당 캠페인 결과를 보기 전의 커밋). 결과, 결론 절은 실행 뒤 추가. 사전 등록한 설계 두 개(음성 대조군, 노출 정의)는 오판이었고 수정 이력에 기록. 원인 메커니즘은 로그와 세그먼트 덤프로 확인, 수정은 운영 코드로 144 시행-단계에서 위반 0. 원자료는 저장소 미보관(`$TMPDIR`, 커밋하지 않음), 집계값과 방법은 이 문서에 기록
- 날짜: 2026-11-25
- 관련: [EXP-089](EXP-089-kafka-outage-repeated.md)(발견), [EXP-082](EXP-082-event-consumer-contract.md)(소비자 참조 구현), [EXP-072](EXP-072-kafka-outage-relay.md), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0082](../02-decisions/adr/ADR-0082-relay-batch-size-and-producer-log.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 20 workflows/s |
| VU/thread | VU 미해당: producer 1, consumer group 1 |
| duration | pause 20s |
| dataset | 1,000 workflows/run; 2,000 events |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | R-condition matrix; no S/P profile |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제 (한 문장)

relay가 보낸 이벤트를 `aggregateVersion` 없이 도착 순서대로 적용하는 소비자는, broker가 20초 멈췄다 풀린 뒤 상태를 거꾸로 되돌릴 가능성에 노출. 관측 빈도는 보조 실행 39회 중 3회(7.7%), 한 실행의 workflow 1,000개 중 14~20개(1.4~2%) 영향, 누락 0. 원인 층은 미확정인 채 `aggregateVersion` 검사에만 의존(수치는 모두 [EXP-089](EXP-089-kafka-outage-repeated.md)에서, "첫 실행에서만"이라는 패턴은 사후 발견)

## 기존 증거의 재검산 (EXP-105)

- 위반 실행의 파티션 0은 offset 0~132가 seq 10~392, offset 133~157이 seq 387~415와 764~798, offset 158부터 seq 387~2000
- 실행함: seq를 초당 40건으로 환산하면 부하 10초 지점은 약 seq 400. 이는 387~798 범위와 pause 시작의 맥락 설명일 뿐 정확한 batch 생성, 만료 시각과는 무관. 결정: 한 번의 offset trace와 고정 생산율만으로 batch별 시간 순서를 확정하는 일은 범위 밖, producer DEBUG 시간표를 모든 위반에 연결하는 대안은 아래 재검토 조건까지 보류. 재검토 조건: 향후 첫 전달 위반 1건 이상에서 producer DEBUG의 send, timeout, epoch 시각과 broker offset을 함께 보존하면 재분석
- relay 코드: 한 묶음을 `kafka.send`로 전부 낸 뒤 `allOf(...).get(전송한도+1초)` 대기. 시간이 지나 예외를 던져도 이미 낸 레코드는 producer 안에 잔존, 취소 경로 부재. producer는 `acks=all`, `enable.idempotence=true`, `delivery.timeout.ms=10000`, `request.timeout.ms=5000`, `linger.ms=5`이고 `max.in.flight.requests.per.connection`은 기본값(5). kafka-clients 4.2.2, broker는 `apache/kafka:3.9.1`

## 가설 (실행 전에 적음)

각 가설에는 틀렸다고 판정할 관측(반증 조건)을 함께 기록. 판정에는 개수와 불변식만 사용, 시간 값은 맥락 전용

| 가설 | 내용 | 반증 조건 | 지표 | 기대 | 결정에 미치는 영향 |
| --- | --- | --- | --- | --- | --- |
| HA | 감사가 거짓 경보를 내는 경우(감사 논리나 읽기 방식 오류) | (1) 합성 토픽에 역행을 넣었을 때 감사가 못 잡는 경우(그러면 감사는 신뢰 불가, 반대로 잡으면 감사 논리는 정상). (2) 재현 실행에서 broker 세그먼트 직접 덤프(`kafka-dump-log.sh`)가 감사와 다른 순서를 보이는 경우 | 합성 대조군 검출 수, 세그먼트 덤프와 감사의 일치 | 합성 역행 N건 입력에 N건 검출, 정상 재전달만 있는 입력에 0건, 덤프와 감사 일치 | 반증 시 도구 문제로 종결, relay는 미변경 |
| HB | 한 producer 안에서 idempotent producer가 전송 시한 만료 뒤 epoch를 올리고 sequence를 다시 매기는 경로가, 한 파티션에 여러 batch가 걸려 있을 때(`max.in.flight`>1) batch 순서를 뒤집는 경우 | relay와 같은 설정에서 **producer를 하나만** 쓰는 조건이 N=36회 동안 위반 0이고, `max.in.flight=1`과 위반 수 차이가 없는 경우. 또는 위반 구간의 세그먼트 덤프가 전 구간 같은 producerId, epoch에서 baseSequence 오름차순인 경우 | 위반 실행 수(조건별 n), 위반 구간의 producerId, epoch, baseSequence | 1 producer, `max.in.flight=5`에서 위반이 나오고 `max.in.flight=1`에서는 0 | 맞으면 `max.in.flight.requests.per.connection=1`이 가장 작은 수정 |
| HC | 실패한 시도의 레코드가 producer 안에 남아(future.get 시한이 지나도 취소되지 않음) 다음 시도 및 다른 replica의 producer가 보낸 레코드와 broker에서 섞이는 경우(전송 겹침) | producer 하나(replica 1대)에서도 같은 빈도로 위반이 나오고, 위반 구간의 producerId가 하나뿐인 경우. 반대로 producer를 시도마다 새로 만들거나 실패 시 닫는 조건이 위반을 없애지 못하는 경우 | 위반 실행 수(replica 1대 대 2대), 위반 구간의 producerId 수 | replica 2대에서 위반, producerId가 2개 | 맞으면 실패한 시도의 producer를 닫거나(재시작), 시도 사이 이전 레코드 전부 완료 확인 |
| HD | "새 스택 첫 실행에서만"은 producer가 차가운 상태(pid epoch 0, 메타데이터 미적재, 첫 InitProducerId)라서 생긴다는 가설 | 같은 producer가 이미 한 번 pause를 겪은 두 번째 장애에서 위반 빈도가 첫 장애와 같은 경우(n 충분) | 첫 장애 위반 비율 대 두 번째 장애 위반 비율 | 첫 장애에서 위반, 두 번째에서 0 | 맞으면 cold producer 초기화(워밍업)가 아니라 같은 수정(HB 또는 HC 대응)이 원인 층에서 차단. 틀리면 "첫 실행에서만"은 표본 크기 탓으로 기록 |
| HE | relay의 cursor 전진, 재읽기 로직(DB 쪽)이 순서가 어긋난 묶음을 만드는 경우(예: 건너뛰고 읽음) | producer API 호출 순서(`send` 호출 전 순서)를 기록했을 때 위반 구간이 호출 순서에서도 이미 거꾸로인 경우. 반대로 호출 순서는 키별로 단조인데 로그 순서만 거꾸로면 relay 논리는 무죄 | `send` 호출 시점 순서의 키별 단조성 위반 수 | 0(호출 순서는 단조) | 맞으면(호출 순서 위반이 있으면) relay 쪽 수정이 우선 |
| HG | (스모크 실행의 producer 로그에서 나온 가설, 수정 이력 2) 부분 만료 경쟁. 실패한 시도의 묶음이 파티션마다 producer batch 여러 개로 나뉘면 batch마다 `delivery.timeout.ms`가 따로 흐르는 구조. 전송 중이던 앞 batch는 broker가 돌아온 뒤 늦게 기록되고, 중간 batch는 만료돼 버려지고, 더 늦게 만든 뒤 batch는 broker가 돌아온 시점에 아직 살아 있어 전송되는 경로. idempotence는 sequence 단위로만 빈틈을 막고 레코드 단위로는 막지 못하는 한계(만료로 epoch가 오르면 sequence가 0부터 재시작). 그래서 시도의 앞과 뒤만 기록되고 낮은 버전이 있는 중간이 빠지며, 이어지는 재시도가 중간을 다시 보내면 뒤쪽 v2가 중간 v1보다 먼저 첫 전달되는 경로 | (1) replica 1대(`R1`)에서 위반이 0이면 기각(producer 하나로 충분하다는 예측). (2) 파티션당 batch가 하나뿐인 `R2b100`(묶음 100건 약 11KB < `batch.size` 16KB)이 `R2`와 같은 빈도로 위반하면 기각. (3) pause 길이를 15, 25초로 바꿔도 20초와 같은 빈도면 기각(예측은 위반이 두 번째 시도의 batch 만료 시각과 unpause가 겹치는 20초 부근에서만 나옴). (4) 위반 구간 세그먼트 덤프에서 앞부분과 뒷부분이 같은 producerId, epoch의 연속 baseSequence이면 기각(예측은 epoch가 다르거나 baseSequence가 0으로 되돌아감) | 위반 시행 수(조건, pause 길이별), 위반 구간의 producerId, epoch, baseSequence | `R1`은 `R2`와 같다, `R2b100`은 0, pause 15, 25초는 0, 덤프에서 epoch 변화 | 맞으면 수정은 "한 시도가 파티션당 producer batch 하나를 넘지 않게 나눠 보내고 앞 묶음이 끝난 뒤 다음을 보낸다"(F3) 또는 "실패 시 producer를 닫는다"(F2)이며, `max.in.flight=1`(F1)은 차단 실패 예측 |

가설은 서로 배타적이지 않은 목록. 반증 조건이 맞으면 해당 가설은 기각, 둘 이상이 같이 맞아 보이면 세그먼트 덤프의 producerId, epoch, baseSequence로 구분. 원인이 이 목록에 없으면 "원인 미확정"으로 기록

## 설계

### 재현기 (결정적 재현이 아니라 고빈도 재현)

실제 relay 경로(DB, lease, 앱 두 대)는 실행 한 번이 스택 기동까지 합쳐 수 분이라 위반 빈도 0.2 수준의 사건을 여러 번 보기에 비싼 경로. 같은 층(producer와 broker)만 떼어 낸 재현기(Java 단일 파일, 저장소 `load-tests/kafka-outage/` 아래) 사용. 재현기는 relay의 읽기→전송→대기→cursor 전진 루프를 메모리 이벤트 로그 위에서 그대로 재현

- producer 설정: `ReservationEventConfiguration`과 같은 값 그대로(acks=all, idempotence, delivery.timeout 10초, request.timeout 5초, linger 5ms, max.in.flight 기본 5)
- relay 루프: 0.2초 간격 poll, 묶음 500, 전송 후 `allOf.get(11초)`, 실패하면 lease를 풀고 다음 poll에서 replica 중 하나가 무작위 획득(replica 1대 조건은 항상 같은 producer)
- 부하: 초당 20 workflow, workflow마다 v1과 약 1초 뒤 v2(실행 한 번당 이벤트 2,000건), 부하 10초 뒤 broker를 `docker pause` 20초(EXP-089 `pause20`과 동일)
- broker: `apache/kafka:3.9.1` 단일 노드 KRaft, 토픽 파티션 3개, 복제 1개, 컨테이너 하나(`atlasexp=h1` 라벨)
- 판정: 각 시행의 토픽 내용을 파티션, offset 순서로 읽어 `outage_audit.delivery_order`(하네스 감사와 같은 함수)에 넣는 방식. 위반 시행은 세그먼트를 `kafka-dump-log.sh`로 덤프해 batch 단위 producerId, epoch, baseSequence, offset 확인
- 시행(trial) 하나는 독립된 토픽과 producer(들). 한 라운드에서 시행 여러 개를 한 broker 위에서 동시 실행(broker pause는 라운드 단위 공유), 라운드는 broker 새로 기동. 시행마다 장애 두 번(첫 장애는 cold, 두 번째는 warm). 시행 사이는 서로 다른 토픽, producer라 독립이지만 같은 broker, 같은 장애 시각을 공유하므로, 보고에는 시행 단위와 라운드 단위를 병기

### 조건

| 조건 | 내용 | 역할 |
| --- | --- | --- |
| `R2` | replica 2대, relay 설정 그대로 | 원래 조건의 재현 |
| `R1` | replica 1대, 나머지 동일 | HC 판별 |
| `R2mif1` | `R2`에 `max.in.flight.requests.per.connection=1` | HB 판별, 후보 수정 |
| `R2b100` | `R2`에서 relay 묶음만 100(현재 main 기본값, 수정 이력 1) | 현재 기본값에서도 나오는지 |
| 각 조건의 두 번째 장애 | 같은 producer에서 두 번째 pause | HD 판별 |

수정안 후보(원인 확인 뒤 같은 재현기로 비교. 후보와 결정 기준은 이 문서의 "수정 이력"에 그 시점의 커밋으로 기록):

- F1 `max.in.flight.requests.per.connection=1`
- F2 relay의 전송 실패 시 producer 종료로 남은 레코드 폐기(재시작)
- F3 묶음마다 이전 묶음의 모든 레코드 완료(성공이나 실패) 확인 뒤에만 다음 묶음 전송
- F0 변경 없이 소비자 계약(`aggregateVersion` 기준 적용)에만 의존(do nothing)

### 대조군

- 무변경 대조군: `R2` 원래 설정에서 장애를 넣지 않은 시행(위반 기대 0, 0이 아니면 재현기나 감사 오류)
- 음성 대조군(검출기가 반드시 울려야 하는 경우): (1) 합성 토픽에 키별 v2를 v1보다 앞에 쓴 입력으로 감사가 위반 집계. (2) 정상 재전달(같은 묶음이 순서대로 다시 옴)만 있는 합성 입력은 첫 전달 위반 0, 재전달 역행 수만 집계. (3) 실제 broker에 producer 두 개로 레코드를 일부러 엇갈려 보낸 토픽(알려진 역행)이 감사와 세그먼트 덤프에서 모두 위반으로 검출
- 전후 비교: 같은 재현기, 같은 broker 이미지, 같은 부하이고 시행 순서는 라운드마다 조건 혼합. 첫 20초(워밍업)는 판정 제외

### 표본 크기와 종료 기준

- 원래 관측은 첫 장애에서 중복이 생긴 16건 중 3건(약 0.19, 사후에 찾은 값이라 가정). 조건당 첫 장애 시행이 n=18이면 p=0.19일 때 1회 이상 관측 확률 1−0.81^18≈0.98
- 조건당 n=18에서 0건이면 3/n=0.167(95% 상한, rule of three)이라 0.19와 구별 불가. 이때는 라운드를 6까지 늘려 n=36(상한 0.083)에서 종료. 그래도 0건이면 "재현하지 못함, 위반 확률 상한 8.3%"로 기록하고 원인은 미확정으로 표기
- 수정안은 수정 전 조건에서 위반이 확인된 뒤에만 같은 n으로 시험하고, 위반 0이면 3/n 상한 병기
- 시행이 라운드 안에서 같은 pause를 공유하므로 효과적 독립 단위는 라운드와 시행 사이 어딘가. 상한은 시행 단위와 라운드 단위(더 보수적)를 병기

### 층별 조사 순서

앱 로그, relay 시도 기록 → producer debug 로그(epoch, sequence, batch id) → broker 로그, 세그먼트 덤프 → 필요하면 tcpdump → 그 아래(런타임 thread dump, GC, cgroup)는 증거가 거기를 가리킬 때만. 멈춘 층과 이유는 결과에 기록

### 소비자 리밸런스(두 번째 질문)

EXP-082의 시험용 참조 소비자(`ReservationEventReferenceConsumer`)를 확장해 같은 group에 소비자 둘을 두고, 전달 도중 하나를 죽이거나 하나를 추가하는 구성. 불변식: (a) 모든 `(workflowId, version)`의 최종 적용, (b) 어떤 workflow도 낮은 버전이 높은 버전 뒤에 적용되지 않는 순서, (c) 같은 `(workflowId, version)`의 1회 적용(한계: 적용 기록과 offset commit이 한 트랜잭션이라는 전제). 반복 n≥5, 가설 HF는 "리밸런스를 가로질러도 위 세 불변식이 유지된다"이고 반증 조건은 하나라도 어긋난 시행. 첫 전달 역행이 있는 입력(합성)에서도 같은 불변식 유지 여부 확인

## 사전 위험과 중단 조건

- 재현기와 실제 relay의 동작 차이로 현상 미출현 가능 → 재현기에서 안 나오면 실제 하네스(`run-kafka-outage.sh`)를 `pause20`으로 반복해 같은 조건 시험(n과 중단 기준은 동일)
- 호스트 공유로 pause 시각 변동 → 판정은 개수와 불변식 전용. 시작, 종료 시 `uptime` 기록
- 컨테이너는 라벨 `atlasexp=h1`로만 만들고 끝에 라벨로 0개 확인

## 수정 이력

- 수정 1(첫 라운드 실행 전, 같은 커밋): (a) 조건 `R2b100` 추가. 코드 확인 중 `origin/main`의 relay 묶음 기본값이 이미 100으로 바뀐 사실([ADR-0082](../02-decisions/adr/ADR-0082-relay-batch-size-and-producer-log.md)) 확인. 이슈의 위반은 모두 묶음 500, 2,000에서 나왔으므로 현재 기본값에서의 상태를 따로 볼 필요. 가설과 판정 기준은 미변경. (b) 재현기 기계 동작 확인용 사전 등록 라운드 전 선행 스모크 실행 1회(`R2` 1시행, 장애 1회). 이 실행은 위반 19건이었고 표본 n 제외(결정에 쓰지 않음). 그 실행에서 broker 세그먼트 덤프가 비어(로그 경로 설정 누락) 수정, 시험 코드의 음성 대조군 기대값 하나가 틀려 수정(감사 함수는 그대로)
- 수정 2(첫 라운드 실행 전): 스모크 실행의 producer DEBUG 로그에서 가설 HG 수립. 근거 관찰 세 가지: 같은 시도의 batch 다섯 개가 요청 시한(5초)으로 한꺼번에 연결이 끊기고 `Reordered incoming batch with sequence ...`로 재정렬. 그 뒤 `ProduceResponse returned SUCCEEDED ... after batch with base offset ... had already been FAILED`(실패 처리한 batch를 broker가 나중에 기록) 관측. 두 번째 시도 시작 시각에 전송 한도(10초)를 더한 시각이 unpause 시각(pause 20초)과 겹치는 시점. 이 관찰들은 한 번의 스모크 실행에서 나온 것이라 가설일 뿐이고, 판정은 사전 등록된 라운드의 숫자 전용. 조건 `R2b100`에 "파티션당 batch 하나" 예측이 걸려 있어 새 조건은 불필요. pause 길이 스윕(15, 18, 20, 22, 25초)을 `R2`, `R2b100`에 추가(시행 n은 표와 같은 방식으로 라운드당 6)
- 수정 3(첫 라운드 실행 전): 장애 없는 대조 라운드(`ctl1`: `R2nofault` 시행 3, `NEGreverse` 시행 3, 장애 단계 2회씩) 선행. 장애 없는 `R2nofault`는 위반 0, 중복 0, 누락 0(무변경 대조군 통과). 그러나 `NEGreverse`(묶음을 거꾸로 보내는 음성 대조군)도 장애가 없으면 **위반 0**. 원인: v1과 v2는 약 1초(20건) 떨어져 만들어지고 relay는 0.2초마다 몇 건씩 읽으므로 둘이 같은 묶음에 들어가지 않아 묶음을 뒤집어도 순서 불변. 이 음성 대조군은 장애 없이는 설계 오류(감사 미검출이 아니라 역행 자체 부재). 고침: `NEGreverse`는 장애를 건 라운드(밀린 묶음에 v1, v2가 함께 있음)에 배치. 이 조건에서 위반이 크게 나와야 음성 대조군 통과이고, 위반 0이면 라운드 전체 결과는 신뢰 불가. 추가 음성 대조군으로 감사 함수 단위 시험(합성 입력)은 이미 등록
- 수정 4(캠페인 1 결과를 본 뒤, 캠페인 2 실행 전): 캠페인 1(`main1`~`main3`, 라운드 3개, 조건당 시행 6, 장애 2회, 시행 총 90)의 결과가 사전 등록된 표본 계획과 맞지 않아 설계 변경. **관측**: 음성 대조군 `NEGreverse`는 36회(시행 18 × 단계 2) 전부 위반 검출(최소 약 360건). 장애 없는 대조군은 위반 0. 원래 조건 `R2`는 첫 장애 18시행 중 위반 0(3/18=0.167 상한)이었고 `R1`도 0/18, `R2b100`도 0/18, 위반은 `R2mif1`의 첫 장애 18시행 중 1건(최대 in-flight 1에서도 검출). 이 1건의 세그먼트 덤프는 아래 "결과"에 기록. 이 시점에 HG는 덤프로 지지, HB의 예측(`max.in.flight=1`이 막는다)은 이 1건으로 반박. 그러나 위반 빈도가 너무 낮아(스모크 1건 포함 2건) 조건 간 비교 불가. **사후 분석(탐색, 판정 아님)**: 위반 두 건(스모크 `+18ms`, `R2mif1-t18` `+11ms`)은 모두 장애 구간의 마지막 실패한 시도 종료 시각이 unpause 시각보다 11~18ms 늦은 시행. 이 값이 [0, 100)ms인 시행 14개 중 2건, 나머지 구간 105개 중 0건. **설계 변경**: (1) 노출 정의 사전 등록: 장애 단계마다 시행의 마지막 실패 시도(이벤트 10건을 넘는 시도)의 끝 시각 − unpause 시각 `W`가 [0, 60]ms이면 그 단계를 "노출"로 집계. 판정은 (조건별) 위반 수 / 노출 수 기준. (2) 시행의 relay poll 위상(0.2초 주기 안의 시작 위치)을 조건 안에서 고르게 나눠 `W`가 넓게 퍼지게 배치(주기와 설정은 relay와 동일). (3) 단계를 3회로 늘리고 조건 12시행씩 라운드 2종을 각 3회: 라운드 A는 `R2`, `R1`, `R2mif1`, 라운드 B는 `R2`, `R2chunk`(F3), `R2reset`(F2). **캠페인 2 예측**: (a) `R2`의 노출 단계 중 위반 비율 ≥ 0.3이고 노출이 아닌 단계는 위반 0. (b) `R1`과 `R2mif1`의 노출 단계 위반 비율이 `R2`와 동일(producer 수와 `max.in.flight`가 무관). (c) `R2chunk`는 노출 단계 위반 0(노출 수 E일 때 상한 3/E를 같이 기록). (d) `R2reset`은 위반이 줄지만 0이 아닌 가능성(예측 약함: 닫는 시각과 unpause 시각의 경쟁). **반증 조건**: `R2` 노출 단계에서 위반 비율 < 0.1이면 노출 정의(타이밍)가 틀린 것이고 HG의 시간 의존 설명은 기각. `R1`이 노출 단계에서 위반 0(E≥10)이면 producer 하나로는 안 된다는 뜻이라 HG 기각. `R2chunk`가 위반하면 F3 미채택
- 수정 5(캠페인 3 시작 직후, 어느 라운드의 결과도 보기 전. 캠페인 3 스크립트는 17:04:37에 시작했고 이 수정은 그 직후 커밋): 캠페인 2(`c2A1~3`, `c2B1~3`, 라운드 6, 시행 총 216, 시행×장애 단계 648) 종료. (1) 수정 4의 예측 (a)는 **반증**: 노출 정의 `W`∈[0,60]ms인 단계 17개 중 위반 0건이고, 위반 40건 중 `W`>600ms가 37건(위반 단계의 마지막 실패 시도는 unpause 뒤 평균 수 초 뒤 종료). 수정 4의 사후 패턴(11~18ms)은 우연. 이 정의는 폐기, 판정 제외. (2) 같은 단계 pooled 비율: `R2` 14/216(6.5%), `R1` 14/108(13%), `R2mif1` 3/108(2.8%), `R2reset` 10/108(9.3%), `R2chunk` 0/108(상한 3/108=2.8%). `R2`와 `R2chunk`의 Fisher 정확 검정 양쪽 p=0.006(탐색, 보정 없음). 예측 (b)(`R1`, `R2mif1`이 `R2`와 같다)는 `R1`, `R2mif1` 모두 위반이 0이 아니어서 적중(`R1` 대 `R2` p=0.26, `R2mif1` 대 `R2` p=0.19, 차이 구별 불가). (3) 위반 325키(스모크와 캠페인 1~2 전체)를 broker 세그먼트에서 batch 단위로 분류한 결과 287키(88%)에서 높은 버전이 실린 batch가 epoch가 오른 직후(baseSequence 0) 첫 batch. 이 분류와 위반 한 건의 producer 로그 추적은 결과 절에 기록. **캠페인 3(실행 중)의 설계**: 사전 예측의 검증을 운영 코드 그대로로 수행. 재현기 `real` 모드는 운영 `KafkaReservationEventPublisher`와 `ReservationEventConfiguration`(producer 설정) 클래스를 그대로 쓰고, 수정 전(`base`, `origin/main`)과 수정 후(`fix`, 이 PR) 클래스를 각각 같은 재현기, 같은 broker 이미지, 같은 부하에서 비교. 수정 내용은 PR에 있다: 묶음을 64KB 이하의 덩어리로 나눠 덩어리마다 `flush`하고 모든 ack(또는 실패)를 받은 뒤 다음 덩어리 전송(수정안 F3), producer `batch.size`를 덩어리의 두 배로. **조건**: 라운드 8개(`base` 4, `fix` 4, 순서 base, fix, fix, base, base, fix, fix, base로 교차), 라운드마다 relay 묶음 500, replica 2대, 시행 12, 장애 단계 3 = 36 시행-단계. 그리고 장애 없는 라운드(`base`, `fix` 각 1, 시행 12, 단계 2)로 전송 시도 지속시간 분포 비교(맥락용). **예측**: `base`는 pooled 위반 비율이 `R2`와 유사(약 5~10%, 144개 중 7~14개), `fix`는 0(144개 중 0이면 상한 3/144=2.1%). **반증 조건**: `fix`에서 한 건이라도 위반이면 F3는 원인을 다 막지 못한 것이고 미채택. `base`가 144개 중 3개 미만이면 재현기의 `real` 모드가 위반 빈도를 못 만든 것이라 미판정(그때 `fix`의 0은 증거 아님). 음성 대조군(`NEGreverse`)이 `real` 라운드 첫 2개에서 전부 울리지 않으면 라운드 전체 폐기. 호스트 부하는 `uptime`을 남기지만 판정 제외

```mermaid
sequenceDiagram
    participant Relay as relay 루프
    participant Producer as idempotent producer
    participant Broker as broker
    Relay->>Producer: 묶음 500 전송, kafka.send
    Producer->>Producer: 파티션마다 batch 여러 개 생성, batch.size 16KB, linger 5ms
    Producer->>Broker: batch 동시 전송, max.in.flight=5
    Note over Broker: docker pause 20초
    Producer->>Producer: request.timeout.ms 5000 연결 끊김, batch 큐 재정렬과 재시도
    Note over Producer: delivery.timeout.ms 10000은 batch마다 생성 시각 기준
    Broker-->>Producer: unpause, 먼저 만든 batch 만료와 폐기
    Producer->>Producer: epoch 증가, sequence 0부터 재매김
    Producer->>Broker: 생존한 뒤 batch 먼저 기록, 높은 버전 v2
    Relay->>Relay: allOf.get(11초) 실패, lease 반환
    Relay->>Producer: 같은 묶음 재전송, 앞부분 v1
    Producer->>Broker: 앞부분 v1 기록, v2 뒤 offset
    Note over Broker: 첫 전달 순서 역행, v2가 v1보다 앞선 offset
```

## 결과

모든 수치는 로컬 단일 Docker 호스트(Colima, 다른 실험이 동시에 돌아 `uptime` load average 20~30, 시간 값은 맥락용)의 재현기 실행. 재현기는 relay의 전송 루프를 메모리 이벤트 로그 위에서 흉내 내며(DB, lease는 같은 규칙, 단일 파일 `load-tests/kafka-outage/RelayOrderRepro.java`), `real` 모드는 운영 `KafkaReservationEventPublisher`, `ReservationEventConfiguration` 클래스를 그대로 사용. 용어: **시행-단계** = 시행 하나가 겪은 장애(pause 20초) 한 번. 위반 = 키별 첫 전달 순서 위반이 1건 이상인 시행-단계. 토픽은 시행마다 따로(3 파티션), broker 하나를 시행들이 공유하고 pause 시각은 동일

### 1. 재현과 대조군

| 실행 | 설정 | 시행-단계 | 위반 | 해석 |
| --- | --- | --- | --- | --- |
| 장애 없음, `R2`(스모크 `ctl1`) | replica 2, 묶음 500 | 6 | 0 | 무변경 대조군 통과(중복, 누락도 0) |
| 장애 없음, 운영 클래스 `base`, `fix`(캠페인 3) | 시행 12 × 단계 2씩 | 각 24 | 각 0 | 중복 0, 누락 0 |
| 음성 대조군 `NEGreverse`(묶음을 거꾸로 전송) 장애 포함 | 캠페인 1(36)과 3(72)의 모든 라운드 | 108 | 108 전부 검출(시행-단계마다 위반 356~550건) | 감사가 알려진 역행을 반드시 검출. 장애 없는 `NEGreverse`는 위반 0(v1, v2가 같은 묶음에 없어 뒤집어도 역행 부재, 수정 3) |
| 감사 함수 합성 입력 | 역행 입력, 정상 재전달 입력, 정상 입력 | 3 | 기대대로(2건/0건/0건) | 감사 논리 단위 대조 |
| `R2` 원래 설정 | replica 2, 묶음 500 | 216(캠페인 2의 `R2` 조건 두 종류의 라운드 합) | 14 (6.5%) | 이슈의 현상 재현 |

### 2. 조건별 위반 비율 (n = 시행-단계, 같은 재현기·같은 broker 이미지·같은 부하)

| 조건 | n | 위반 | 비율 | 95% 상한(0건일 때 3/n) |
| --- | --- | --- | --- | --- |
| `R2` (replica 2, 묶음 500, 현재 설정 모사) | 216 | 14 | 6.5% | |
| `R1` (replica 1) | 108 | 14 | 13% | |
| `R2mif1` (`max.in.flight=1`) | 108 | 3 | 2.8% | |
| `R2reset` (실패 시 producer 교체) | 108 | 10 | 9.3% | |
| `R2b100` (묶음 100, 캠페인 1 n=36) | 36 | 0 | 0% | 8.3% |
| `R2chunk` (덩어리 전송, 모사) | 108 | 0 | 0% | 2.8% |
| 운영 클래스 `base`(수정 전) | 144 | 11 | 7.6% | |
| 운영 클래스 `fix`(수정 후) | 144 | 0 | 0% | 2.1% |

- Fisher 정확 검정(양쪽, 탐색, 다중 비교 보정 없음): `R2` 대 `R2chunk` p=0.006, 운영 `base` 대 `fix` p=0.0008. `R2` 대 `R1` p=0.26, `R2` 대 `R2mif1` p=0.19, `R2` 대 `R2reset` p=0.38(차이 구별 불가)
- 운영 클래스 `base`와 `fix`는 라운드 8개를 base, fix, fix, base, base, fix, fix, base 순으로 교차(라운드마다 12시행 × 3단계). 두 쪽 모두 누락 0
- 현재 기본값(묶음 100, [ADR-0082](../02-decisions/adr/ADR-0082-relay-batch-size-and-producer-log.md))의 모사 `R2b100`은 36 시행-단계에서 0. 이 n으로는 상한이 8.3%라 "이미 막혔다"는 판정 불가. 묶음 100(약 11KB)은 파티션 3개에 나뉘어 batch가 대부분 하나이므로 확률만 낮은 상태(운영 클래스 `base`는 묶음 500에서 측정, 묶음 100은 운영 클래스로 설계상 제외(n=36 상한 8.3%로 판정 불가))

### 3. 메커니즘 (로그와 세그먼트 덤프)

한 위반 시행의 producer DEBUG 로그, 같은 시행의 broker 세그먼트 덤프(`kafka-dump-log.sh`: batch마다 producerId, epoch, baseSequence), relay 시도 기록을 맞춘 결과:

1. relay가 500건 묶음을 보내면 producer는 한 파티션에 batch를 여러 개(16KB `batch.size`, linger 5ms) 만들어 `max.in.flight=5`로 동시 전송
2. broker가 pause되면 요청 시한(5초)에 연결이 끊기고(`Disconnecting ... due to request timeout`) batch가 큐에서 재정렬되며(`Reordered incoming batch`) 재시도. `delivery.timeout.ms`(10초)는 **batch마다 생성 시각 기준**. unpause가 이 시한 근처에서 오면 먼저 만들어진 batch는 만료, 폐기, 나중에 만든 batch는 아직 생존
3. 만료로 producer는 `No inflight batches remaining ... Going to bump epoch and reset sequence numbers`로 epoch 상향과 sequence 0부터 재부여. 살아남은 뒤 batch가 broker에 먼저 기록(`ProduceResponse returned SUCCEEDED ... after batch ... had already been FAILED`는 스모크에서 관찰)
4. relay는 시도 전체를 실패로 보고 같은 묶음 재전송. 다시 보낸 묶음은 처음부터이므로 이미 기록된 뒤쪽 v2 다음에 앞쪽 v1(첫 전달 순서 역행). 이슈 #644의 형태(offset 133~157에 seq 387~415와 764~798, 그다음 offset 158에서 387부터 다시)와 일치. 위반 시행 하나의 batch 목록에서도 같은 형태: 한 파티션에서 epoch 1의 batch 뒤에 baseSequence 0의 epoch 2 batch(seq 673~777)가 먼저 오고 그다음에 같은 relay 시도의 앞부분(seq 376~)을 다시 보낸 batch

원래 집계 범위는 325키였고 19키는 dump 미분류. EXP-105가 보관된 토픽 TSV와 `dumplog.txt`를 다시 대조: 325는 `c2A1`, `c2A3`, `c2B1`, `c2B2`, `main3`의 비-NEG 라운드에서 재현, 원문이 쓴 “스모크와 캠페인 1~2의 모든 라운드”는 이 표본 범위보다 넓어 정정. `smoke1`은 19건 모두 첫 전달 역행이지만 `dumplog.txt`가 71바이트 오류 문구뿐이라 batch 분류 불가

| 분류 | 키 수(전체 325) |
| --- | --- |
| v1과 v2가 모두 하나의 **실패한 relay 시도** 안에 존재 | 325 (100%) |
| 높은 버전이 실린 batch가 epoch가 오른 직후 첫 batch(epoch>0, baseSequence 0) | 287 (88%) |
| 두 버전이 같은 producerId | 181 (56%) |
| 높은 버전 batch가 epoch 0 | 15 |
| 낮은 버전 batch의 epoch가 더 높은 경우 | 59 |

재검산 결과: 지정된 다섯 라운드에서 덤프로 분류된 325키의 287(88.3%)은 높은 버전 batch가 epoch 증가 직후(`epoch>0`, `baseSequence=0`), 181(56%)은 같은 producerId, 15는 높은 버전 batch `epoch=0`, 59는 낮은 버전 batch의 epoch가 더 높은 상태. 따라서 부분 만료, epoch 증가 메커니즘의 큰 줄기는 지지, batch별 시한이 앞 batch만 만료시킨 정확한 시간 경로는 스모크 DEBUG 1회에서만 관찰. 결정: 시간 경로 세부는 현재 근거로 일반화 보류. 대안은 위반별 DEBUG timestamp 대조, 재검토 조건은 향후 위반 1건 이상에서 해당 timestamp와 dump를 함께 보존하는 경우. 전체 보관 archive에는 비-NEG 역행 648건, 629건은 dump batch에 연결, 19건은 `smoke1` dump 부재로 미연결. batch 내 `eventSeq` 감소 10건은 260,925 batches가 아니라 아래의 여섯 모드 합계 기준

### 4. 수정 (F3, 이 PR)

`KafkaReservationEventPublisher.publish`가 묶음을 64KB 이하의 덩어리로 나눠 덩어리마다 `flush`하고 모든 ack(또는 실패)를 받은 뒤 다음 덩어리 전송. producer `batch.size`는 덩어리의 두 배(128KB), linger는 1초(덩어리는 flush가 즉시 내보냄)로 해 덩어리 하나가 파티션마다 batch 하나에 담기는 구성. 한 파티션에 batch가 하나만 걸려 있으면 그 batch는 기록되거나 폐기되는 둘뿐이라 "뒤만 기록되는" 경우 부재. 전송 한도(`send-timeout`)는 묶음 전체의 한도에서 덩어리 한 개의 한도로 바뀌어 최악 소요가 2배가 되므로 `ReservationEventScheduler`의 lease 검사를 `send-timeout`×2+5초로 상향(기본 PT30S ≥ 25초라 통과, 운영 설정 무변경)

### 5. 조사한 층과 멈춘 이유

앱(relay 시도 기록) → producer debug 로그(epoch, sequence, batch 재정렬) → broker 세그먼트 덤프(batch 순서, producerId, epoch, baseSequence) 까지 확인. tcpdump, thread dump, GC, cgroup은 미조사: 덤프가 순서 역행이 broker에 기록되는 시점에 이미 생김을 보였고(broker가 요청 순서대로 기록한 결과), 수정이 그 층(producer batch 수)에서 위반을 없앴기 때문

### 6. 가설 판정

| 가설 | 판정 | 근거 |
| --- | --- | --- |
| HA 감사가 거짓 경보 | **기각** | 음성 대조군 108/108, 장애 없는 대조군 0. 독립 dump에서 원래 분류 표본 325키 확인, 추가 재검산에서는 629/648키 연결. 나머지 19키는 모두 `smoke1`이며 dump 파일이 없어 batch 식별 불가로 결정. 재검토 조건: 이후 위반을 dump와 연결하지 못한 사례가 1건이라도 생기면 해당 run의 dump 생성 경로를 수정해 재측정 |
| HB `max.in.flight`가 원인 | **원인으로 기각; 효과 크기 미입증은 결정으로 종결** | `R2mif1` 3/108, `R2`와 구별 불가(p=0.19), 위반도 잔존. 결정: 설정 변경 대안 미채택. 재검토 조건: producer 설정 변경 뒤 같은 `pause20` 조건에서 위반 1건 이상이 재현되면 사전등록 후 비교 |
| HC 두 producer 겹침이 원인 | **기각** | `R1` 14/108(13%)로 `R2`와 같거나 더 높은 수준 |
| HD 새 스택 첫 장애에만 | **일반 규칙 미채택** | 최초 EXP-089 3/19 대 0/71의 초기하 확률은 0.00825(사후 탐색). 독립 재현기 자료: 캠페인 2 첫 9/180 대 이후 32/360(Fisher p=0.1225), 캠페인 3 `base` 첫 0/48 대 이후 11/96(p=0.0161, 반대 방향), EXP-100 BEFORE 첫 2/7 대 이후 0/28(p=0.0353, 사후 탐색). 방향 재현 부재로 cold-producer 원인 미지지. 결정: 워밍업 미추가. 대안은 새 stack의 첫/두 번째 `pause20`을 짝지은 재현. 재검토 조건: 독립 fresh stack 20개 이상에서 첫 실행 위반률이 이후 실행률보다 높고, 사전 등록 Fisher 검정 p<0.05이면 재검토 |
| HE cursor 전진, 재읽기가 원인 | **결정: 범위 밖** | 보관된 629개 dump 연결 위반은 실패 시도에 속하고 relay 로그 읽기는 `event_seq` 순. producer API 호출 직전 순서를 기록한 trace는 부재. 대안은 `send` 호출 전 key/version trace. 재검토 조건: future/dump 상의 감소 1건이 DB cursor, event_seq의 역행과 동반되면 trace 추가 |
| HG 부분 만료(한 partition에 batch 여럿) | 큰 줄기 지지; 시간 순서 세부는 결정: 일반화 보류 | 원래 325 sample 중 287(88.3%) epoch increment 직후 batch; 144-step fix 0 vs base 11. Smoke producer DEBUG 1회만 batch별 timer 경로를 보였으며 all violations에 timestamp trace 부재. 대안은 per-violation DEBUG/send timing; 재검토 조건: future violation 1건에서 dump+timestamp 보존 |
| (수정 4) 마지막 실패 시도 종료와 unpause의 근접(W∈[0,60]ms) | **반증** | 17개 중 위반 0, 위반 40건 중 37건이 W>600ms |
| F2 producer 교체 | **결정: 범위 밖, 미채택** | `R2reset` 10/108로 `R2`와 구별 불가. 기존 chunk fix가 재현기 0/144 및 실제 스택 0/35이며 producer 교체보다 직접적인 대안. 재검토 조건: 같은 fix에서 첫 전달 위반이 1회 이상 발생하면 producer reset을 새 비교군으로 등록 |

### 7. 대안 비교

| 대안 | 비용 | 위험 | 증거 |
| --- | --- | --- | --- |
| F0 아무것도 안 함, 소비자 계약에 의존 | 0 | `aggregateVersion`을 안 보는 소비자는 상태 역행. 반복 가능(위 7.6%, 단계마다 약 1~2%의 workflow) | 이 실험 |
| F1 `max.in.flight=1` | 설정 한 줄 | 차단 실패(위반 잔존), 처리량 감소 | `R2mif1` 3/108 |
| F2 실패 시 producer 교체 | 코드 약간, 연결 재생성 | 차단 실패 | `R2reset` 10/108 |
| 묶음 100(ADR-0082가 이미 채택) | 0 | 확률만 저감(batch가 하나일 때가 많음), 보장 부재 | `R2b100` 0/36(상한 8.3%) |
| **F3 덩어리 전송(채택)** | 코드 40줄, lease 규칙 ×2 | 묶음 전체가 아니라 덩어리마다 ack를 기다려 왕복 증가. 최악 소요 2배(lease 검사로 반영) | 운영 클래스 11/144 → 0/144 |
| 소비자 쪽 단독 차단(ADR-0087) | 소비자별 | 소비자 측 의무이고 relay가 순서를 보장하지 않는 구조 | EXP-082와 아래 리밸런스 시험, **F3와 함께 채택** |

반대 입장의 최대 강도(F0): ADR-0067이 이미 소비자에게 `aggregateVersion` 정렬을 요구했고 누락이 없으므로 relay 변경 불필요. 이를 기각한 이유는 (1) 보장 범위가 소비자 구현이 아니라 relay의 문서화된 계약(키별 순서, 클래스 javadoc "같은 파티션에서 순서가 유지된다")과 실제의 불일치라는 점, (2) 수정 비용이 작고 위반 0을 144 시행-단계에서 확인했다는 점. 그래도 소비자 규칙(ADR-0087)은 유지: 재시작, 재분배, 중복은 relay 순서와 무관하게 존재

### 8. 사전 부검: production 실패 형태

| 실패 형태 | 탐지 |
| --- | --- |
| 덩어리 왕복이 늘어 relay 처리량이 부족해 lag 적체 | gauge와 정상부하(40 events/s)만으로 saturation 상한 평가 배제. 실제 포화 backlog-drain ratio는 EXP-100 EXP-105 closure에 기록. 결정: 64KB 외 다른 chunk size 비용은 범위 밖; 재검토 조건은 EXP-100의 ratio <0.8 또는 운영 20% throughput 저하 |
| 큰 묶음(500)에서 한 덩어리가 파티션 3개에 나뉘어 batch가 여럿으로 분할되는 경우(덩어리 64KB, batch 128KB는 한 파티션 쏠림까지 담지만 레코드 크기 추정이 틀리면 깨짐) | 단위 시험(레코드가 64KB를 넘지 않음)과 `RelayOrderRepro`의 위반 감사. 추정 오차는 batch 크기를 덩어리의 두 배로 둔 이유 |
| lease가 덩어리 소요보다 짧아 두 replica가 겹쳐 전송 | `ReservationEventScheduler` 생성자가 `lease ≥ 2×send-timeout+5s`를 검사하고 기동 실패로 검출. 운영 기본값(PT30S, PT10S)은 통과 |
| 실패가 반복되어 시한 두 배(약 20초) 동안 scheduler thread 점유 | 전용 scheduler thread 하나(기존), `relay.failed` counter와 1분 throttle WARN(기존) |

### 9. 소비자 그룹 리밸런스 (두 번째 질문)

테스트 전용 참조 소비자(`ReservationEventReferenceConsumer`, [EXP-082](EXP-082-event-consumer-contract.md))를 확장: 상태를 더 높은 `aggregateVersion`으로만 상향(`reservation_event_state`, 조건부 UPSERT), 이미 지난 낮은 버전은 부수 효과 없이 통과. 새 통합 시험 `rebalanceWithACrashedInstanceAndInvertedFirstDeliveryKeepsStateMonotonicAndEffectsOnce`: 합성 토픽(파티션 3, workflow 30개: 홀수 번째는 v2를 v1보다 먼저 싣고, 앞 10개는 통째로 한 번 더 실음), 같은 group의 소비자 A가 먼저 일부 적용(commit 없음), B 합류로 파티션 분할 뒤 A가 그룹에서 나가지 않은 채 종료(세션 6초), B가 모든 파티션을 이어받아 끝까지 읽는 구성. 단언: 모든 workflow의 최종 상태가 v2, 효과 행이 `(workflowId, version)`마다 정확히 하나(낮은 버전이 높은 버전 뒤에 도착한 경우는 효과 없음), 건너뛴 stale 전달 수가 역행 workflow 수와 동일, commit이 토픽 끝까지 도달

| 실행 | 결과 | 비고 |
| --- | --- | --- |
| 수정 전 시험 코드 4회(A가 일부를 적용하는지 기다리지 않던 판) | 2 통과, 2 실패 | 실패는 시험의 경쟁(`A가 죽기 전에 이미 일부를 적용`이 0)이고 불변식 위반 부재. 원인 확인 후 수정 |
| 고친 시험 7회 연속 | 7 통과 | 같은 코드. 시간(17~47초)은 맥락용 |
| 변이: 상태 조건부 UPSERT에서 `WHERE aggregate_version <` 제거 | 시험 실패(원본 복원 후 `cmp` 일치) | 단언이 실제로 상태 역행 검출 |

한계: 소비자 인스턴스 2개, 죽는 1회, 파티션 3개, 이벤트 60건대. 적용 표시, 상태, 효과가 한 DB 트랜잭션인 경우만 대상. 효과가 DB 밖(HTTP 호출 등)이면 이 결과는 성립 범위 밖. n=7(연속 통과)이므로 실패 확률의 95% 상한은 3/7=43%로 느슨(결정적 시험이라 확률 주장이 아니라 시나리오 확인)

### 10. 변이 검증과 되돌리기 시험

| 변경한 규칙(임시) | 시험 | 결과 |
| --- | --- | --- |
| 덩어리 상한을 사실상 무제한(`CHUNK_BYTES = 1 << 30`) | `KafkaReservationEventPublisherTest` 2건 | 2건 모두 실패, 복원 후 `cmp` 일치 |
| 덩어리 사이 `awaitChunk`(flush와 ack 대기) 제거 | 같은 시험 | 실패, 복원 후 `cmp` 일치 |
| 상태 조건부 UPSERT의 `<` 조건 제거 | `rebalanceWith...` | 실패, 복원 후 `cmp` 일치 |
| (첫 시도는 `sed`가 바뀐 줄을 못 찾아 변이가 미적용, 시험은 통과. 이 결과는 폐기, python으로 다시 적용해 위 첫 행 도출) | | |

되돌리기 시험(가능한 범위): 기능 플래그나 migration이 없어 되돌리기는 이 PR의 revert(재배포). 재현기의 운영 클래스 시험에서 `fix` 클래스를 `base` 클래스로 교체한 라운드(순서 base, fix, fix, base, base, fix, fix, base)가 되돌리기의 동작 확인: 교체 뒤 위반 재발(`base` 11/144). git revert 자체를 별도 환경에 배포하는 시험은 미실시. 되돌리면 `lease-duration` 검사도 함께 되돌아가므로 운영 환경 변수 변경 불필요.

## 삭제한 파일의 내용

이 실험의 원자료(시행별 토픽 판독 TSV, producer DEBUG 로그, 세그먼트 덤프 약 8~9MB/라운드)와 재현기 구동 스크립트, 분석 스크립트는 저장소 미보관(`$TMPDIR`와 홈 디렉터리 작업 영역 전용). 증거가 되는 집계값은 위 표에 있고, 재현은 `load-tests/kafka-outage/RelayOrderRepro.java`(단일 파일) 머리말의 명령 사용. 사용한 분석: 시행, 장애 단계별로 `outage_audit.delivery_order`와 같은 규칙(키별 첫 전달 버전이 엄격히 증가하는가) 적용, 세그먼트 덤프의 batch 헤더(`baseOffset`, `baseSequence`, `producerId`, `producerEpoch`)를 offset으로 토픽 판독과 결합한 분류
시험 환경 값: broker `apache/kafka:3.9.1` KRaft 단일 노드(토픽 3 파티션, 복제 1), client kafka-clients 4.2.2, producer 설정은 운영과 같음(acks=all, idempotence, delivery.timeout 10초, request.timeout 5초, linger 5ms; `fix`는 batch.size 128KB, linger 1초), 부하 초당 20 workflow(v1, 1초 뒤 v2), 단계당 부하 50초, 부하 10초 뒤 broker `docker pause` 20초, 단계 사이 10초 간격, 라운드마다 broker를 새로 띄움, poll 위상은 시행마다 균등 분산, 컨테이너는 라벨 `atlasexp=h1`로만 만들고 끝나고 0개 확인

도구 캡처: [PR #660의 evidence 브랜치](https://github.com/Neo1228/ATLAS/tree/evidence)(2026-12-01 확인 시 `pr-660/` 디렉터리 미게시, 화면 캡처 0건)

## 2026-12-01 재현 시도와 차이 분석

원래 캠페인 조건(부하, pause, producer 설정)에 맞춘 `RelayOrderRepro` `none` 조건 재실행

- 조건: broker `apache/kafka:3.9.1` 단일 KRaft, 토픽 3 파티션, producer `acks=all`, idempotence, delivery 10초, request 5초, linger 5ms, max.in.flight 5, relay 묶음 500, 초당 20 workflow(v1, 1초 뒤 v2), 부하 10초 뒤 `docker pause` 20초, 시행 18개가 pause 공유, 6 phase
- 호스트 부하: 원 캠페인 load1 20~30. 이번에는 인위적 CPU 부하로 1분 load1 12.99에서 시작해 실행 중 20~36 구간 형성(원래 범위 이상)
- 결과: 108 시행-phase에서 위반 0, phase별 중복 412~434건, 유실 0. 95% 상한 약 2.8%(rule of three). 같은 날 음성 대조군(`reverse`) 120/120 검출

### 차이 원인

1. 확인: 144회 비교의 11/144는 재현기 `none` 모드가 아니라 운영 publisher 클래스(`real` 모드) 실행. `real` 모드 구동 스크립트는 저장소에 없어 이번에 재실행 불가. `none` 모드는 relay 루프를 메모리 이벤트 로그 위에서 흉내 내므로 같은 조건이라도 다른 층의 측정
2. 확인: 이 재현기는 producer를 시행마다 고정. 실제 스택의 2/35는 앱 2대, lease, DB cursor가 있고, 실패한 묶음을 든 producer가 lease를 놓은 뒤 다른 replica가 cursor부터 이어 보내는 경로 존재. 이 경로의 부재로 epoch 증가와 교차 producer 순서 역전이 생길 조건 미형성
3. 추정: 호스트 부하의 성질 차이(원 캠페인 I/O, 스케줄링 압력, 이번 CPU spin). load1은 더 높지만 pause/unpause와 delivery timeout이 겹치는 시각 분포는 확인 0건
4. 확인: 이번 결과는 `none` 모드의 위반 확률 ≤2.8% 상한이며, 원래 관측(3/16, 11/144)의 반증 근거로는 부적합

정본은 아래 표(운영 클래스 11/144, 실제 스택 2/35) 유지. `none` 모드 0/108은 재현기 단순화로 미재현으로 기록

## 이 결과가 증명하는 것과 아닌 것

- 증명한 것: 이 스택에서 broker pause 뒤 relay 묶음 하나가 한 파티션에 producer batch 여럿으로 걸린 상태에서 실패하면, 높은 버전이 낮은 버전보다 먼저 첫 전달되는 일이 약 6~8%의 시행-단계(한 단계 안에서 workflow의 약 1~2%)에서 일어나고, 묶음을 batch 하나 크기의 덩어리로 나눠 하나씩 끝내면 운영 클래스 144 시행-단계에서 0(95% 상한 2.1%)
- 증명하지 못한 것:
  - 실행함: 부분 만료가 먼저, 뒤 batch의 순서를 바꾼 사례는 producer DEBUG 1회에서 관찰. 결정: 모든 위반에 일반화하는 batch별 deadline 세부는 범위 밖, 10건은 [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md)에서 실제 broker batch 내부 두 구간으로 재현. 분모 260,925는 여섯 사전 수정 모드만의 batch 수로 정정(아래 종결 결과)
  - "새 스택 첫 실행만"은 일반 규칙 미채택(HD 표). 원래 3/3이 첫 실행일 확률은 19/90 기준 초기하 0.00825이나, 사후 패턴 선택과 캠페인 2, 3 및 EXP-100의 반대 방향 자료 때문에 cold producer 원인으로 결론 보류
  - 실행함: [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md)의 실제 DB, 앱 2대, lease 스택에서 BEFORE 2/35, AFTER 0/35(p=0.49). 실제 스택 단독으로는 차이를 유의하게 구별하지 못했지만, 재현기 `base` 13/179 대 `fix` 0/179(p=0.0002)와 방향 일치. 결정은 EXP-100 종결 결과에 기록
  - 처리량은 [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md)의 포화 backlog-drain 측정으로 종결(아래 링크). 결정: 10분 이상 중단, 다중 broker, 복제, `min.insync.replicas`는 단일 노드, 복제 1 설정으로 장애 복구 검증 불가이므로 범위 밖. 대안은 3 broker KRaft와 replication factor 3. 재검토 조건: 운영 배포가 replication factor 3 또는 10분 이상 broker outage SLO를 채택하면 해당 조건 각 n≥3으로 실행
  - 시행 간 독립성: 시행은 같은 broker와 같은 pause 시각을 공유하므로 효과적 독립 단위는 시행-단계보다 적은 수준(라운드 단위로 보면 운영 `base` 4 라운드, `fix` 4 라운드). p 값은 시행-단계를 독립으로 본 값
  - consumer rebalance 증거는 파티션 3개, consumer 2개, crash 1회, session timeout 6초에 한정(n=7 통합 시나리오). 결정: 장시간, 반복 rebalance는 범위 밖, 기존 `(workflowId,version)` 적용 보장은 이 설정에서만 주장. 재검토 조건: 배포 session timeout이 6초를 넘거나 rebalance 관련 중복 적용 1건이 생기면 실 DB 통합 시나리오 추가

## 검증 상태

- `측정`: 여섯 사전 수정 mode 260,925 batch 중 eventSeq 감소 10건(0.00383%), 325키 분류 5라운드 재현 287/325
- `계산`: 3/3 first-run 초기하 0.00825, 캠페인 2 / 3 합산 Fisher p=0.0094
- `설계상 제외`: 묶음 100 운영 클래스 측정(n=36 상한 8.3%), 64KB 이외 chunk 비용(동일 조건 비교 부재)
- `추가 검증`: 실제 스택 처리량은 [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md) "EXP-105 종결 결과"가 대체
- `가정`: cold producer 일반 규칙 미채택(추가 fresh stack 짝비교 전)

## 주장 표

| 주장 | 근거 | 확신 |
| --- | --- | --- |
| 첫 전달 순서 역행은 실패한 relay 시도와 연관 | 원래 분류 325/325; 전체 재검산 648건 중 629건 dump 연결, 모두 attempt range 안 | confirmed(보관 범위). 19 smoke1 키는 dump 부재로 batch 연결 불가; 일반화는 재검토 조건 참조 |
| 높은 버전 batch가 epoch 증가 직후에 기록되는 메커니즘 | 재현 표본 287/325(88.3%), fix 0/144; 정확한 batch별 만료 시점은 스모크 DEBUG 1회만 관찰 | 큰 줄기 confirmed; 시간 세부는 결정: 일반화 보류. 재검토 조건: 향후 위반의 producer timestamp+dump 동시 보존 |
| 덩어리 전송이 위반을 없애는 효과 | 운영 클래스 `fix` 0/144(상한 2.1%) 대 `base` 11/144, p=0.0008, 교차 라운드; 실제 스택 EXP-100 BEFORE 2/35, AFTER 0/35, p=0.49 | 재현기 효과 confirmed; 실제 스택 방향 일치, 단독 차이는 분리 불가(자세한 표본 수, 재검토 기준은 EXP-100) |
| `max.in.flight=1`은 차단 실패 | 3/108, `R2`와 p=0.19 | 이 조건에서 차단 실패. 설정 효과 크기는 결정: 미변경; 재검토 조건은 새 producer 설정 비교가 필요한 경우 사전 등록 |
| 새 스택 첫 실행 한정 현상 | 최초 3/19 대 0/71(p_hypergeom=0.00825, 사후); 재현 캠페인 2 p=0.1225, 캠페인 3은 반대 방향 p=0.0161, EXP-100 p=0.0353 사후 | 결정: 일반 규칙 미채택; fresh-stack paired 재검토 조건은 가설 표 |
| 누락 0 | 모든 시행에서 누락 0 | confirmed(로컬) |
| 리밸런스 뒤 `(workflowId, version)` 실효 1회 적용 | 통합 시험 7회 통과, 변이로 실패 확인 | 해당 시나리오에서 confirmed(n=7). DB 밖/다른 session timeout 효과는 결정: 범위 밖; 재검토 조건은 결과 제한 bullet 참조 |
| 실제 앱, DB, lease 조합에서 fix의 위반 감소 효과 | EXP-100 BEFORE 2/35, AFTER 0/35; Fisher p=0.49, AFTER 0/35 상한 8.6% | 실제 스택 단독으로 차이 미분리; 재현기 pooled 13/179 대 0/179 p=0.0002와 방향 일치. 표본 수 결정은 EXP-100 |
| relay 처리량 영향 부재 | 정상 40 events/s에서 39.9 대 39.9; saturated backlog-drain ratio는 EXP-100 종결 표 | 정상, 포화 각 지표의 측정 결과를 EXP-100이 보고; 64KB 외 다른 chunk 크기 비용은 별도 결정 참조 |
| batch 내부 10개 eventSeq 감소 | 여섯 사전 수정 모드의 batch 260,925개에서 10개(모두 c2A3: R1 4, R2 4, R2mif1 2); 전체 archive는 468,193 batches | 10건, 분모 재현; 10건의 두 구간 원인은 사후 탐색으로 confirmed. EXP-100 상세 |

## EXP-105 종결 결과

재실행 표기: 보관 원자료 재분석(분모 260,925, 325키 분류 재현)은 이전 에이전트 보고 값이며 이 에이전트는 원자료를 다시 읽지 않은 상태: local-only(이전 에이전트 보고). 이 에이전트가 직접 다시 계산한 것은 아래 G16의 초기하 확률과 Fisher p(0.0082, 0.0353)

### 1. 재현 가능한 dump 분류와 분모

실행함: 보관한 `dumplog.txt`, `*.topic.tsv`, `*.attempts.tsv`를 입력으로, 토픽 offset에서 첫 v1/v2를 고르고 세그먼트 batch의 `[baseOffset,lastOffset]`와 producerId/epoch/baseSequence를 결합. 보관 archive 전체는 2,788,082 records, 468,193 batches. 비-NEG 첫 전달 역행 648건 중 629건은 dump batch 확인, 19건은 모두 `smoke1`. `smoke1/dumplog.txt`는 71 bytes(“Dumping” 오류 문구)여서 그 19건의 batch 분류 불가. 결정: 19건의 batch 상세는 과거 원자료 부재로 범위 밖; 대안은 새 실행에서 broker dump 경로 확인, 재검토 조건은 향후 1건이라도 dump 미연결이면 dump 설정을 고친 뒤 재실행

원래 325키의 분류표는 다섯 라운드(`c2A1`, `c2A3`, `c2B1`, `c2B2`, `main3`)에서 재현: 287/325(88.3%) 높은 버전 batch가 epoch 증가 후 첫 batch, 181/325(55.7%) 동일 producerId, 15건은 높은 batch epoch 0, 59건은 낮은 batch의 epoch가 더 높은 상태. 원문 “스모크와 캠페인 1~2의 모든 라운드”는 이 다섯 파일의 범위와 불일치하므로 위와 같이 정정; 전체 archive 집계는 629 found + 19 no-dump

batch 내 `eventSeq` 감소 분모는 **전체 archive 468,193 batch가 아니라 여섯 사전 수정 mode의 260,925 batch**: `R1` 36,565 + `R2` 85,194 + `R2mif1` 45,530 + `R2chunk` 38,343 + `R2reset` 37,810 + `R2b100` 17,483 = 260,925. 10건/260,925 = **0.00383%**이고, 10건은 모두 `c2A3`의 R1 4, R2 4, R2mif1 2. 원래 분모는 여섯 mode의 batch 합으로 재현되며 전체 archive 분모 오독 방지를 위해 정정

집계 절차(실제 명령/입력): `nice python3 recount.py`로 archive round의 `dumplog.txt`에서 mode별 batch header `count`를 합산하고, `nice python3 viol5.py`로 같은 root의 `*.topic.tsv`와 dump offset을 결합; 입력 root는 위 round 디렉터리, 각 trial의 `dumplog.txt`, topic TSV, attempts TSV. 첫 명령은 batch header의 `count`로 mode별 batch/record 합산, 두 번째는 같은 batch offset에서 이웃 `eventSeq` 감소 집계. 260,925용 입력 mode 목록은 위 6개이며 NEG, Rreal, R2nofault, Rfix 등 나머지 모드는 제외. 325 분류 재현 입력은 위에 적은 5개 round, 19건은 `smoke1`. 분석 스크립트는 일회용으로 저장소 미등록

### 2. “첫 실행만” 가설 G16

실행함: 원래 3/3 first-run concentration의 확률은 90 duplicate-runs 중 19 first-runs일 때 초기하 `C(19,3)/C(90,3)=0.00825` (이항 근사 `(19/90)^3=0.00941`). 다만 사후 패턴 선택. 재현기 자료는 캠페인 2 9/180 대 32/360(p=0.1225), 캠페인 3 base 0/48 대 11/96(p=0.0161, 반대 방향), EXP-100 BEFORE 2/7 대 0/28(p=0.0353, 탐색). 캠페인 2, 3을 단순 합산한 first 9/228 대 later 43/456는 양측 Fisher p=0.0094이며 첫-run rate가 더 낮은 방향이고, EXP-100 추가 합산은 스택, 실험 단위 차이로 주 판정 미사용. 결정: “cold producer 때문에 새 stack 첫 장애에서만 난다”는 일반 규칙 미채택, producer warm-up 미추가. 대안은 fresh stack별 first/second `pause20` 짝비교. 재검토 조건: 독립 fresh stack 20개 이상에서 first-run 비율이 later-run보다 높고, 사전등록 Fisher p<0.05이면 재평가

### 3. 실제 스택 처리량 연결

실행함: 실제 PostgreSQL, Kafka, 앱 2대, lease 경로의 saturation 측정과 64KB chunk throughput 결과는 [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md)의 `EXP-105 종결 결과` 참조. 이 문서의 이전 “측정하지 않음” 문장은 해당 결과 링크로 종결. 결정: 64KB 이외의 chunk 크기 비용은 동일 backlog, rate, host 조건의 비교 부재로 미변경. 재검토 조건: saturation AFTER/BEFORE ratio <0.8이거나 chunk 변경 후 동일 조건의 throughput가 20% 이상 감소하면 chunk 크기 비교

### 4. 명령과 실행 범위

실제 집계 명령은 `nice python3 recount.py`(mode별 dump batch 수)와 `nice python3 viol5.py`(토픽 TSV, dump offset을 결합한 325-key 분류), `nice python3 viol4.py`(attempt range 결합)였고 input은 저장된 round의 `dumplog.txt`, `*.topic.tsv`, `*.attempts.tsv`. 집계 스크립트, 원자료는 저장소 미등록. (추가 가설: 사전 등록 이후 추가—원래 325 표본의 round 묶음 재현 여부, dump 누락 19건의 단일 smoke round 여부 확인.)

## 2026-12-06 부하 일치 재실행

- 목적: 최근 재현 시도가 `load1 4~5`에서 순서 역전 0/120이던 조건을, 원 캠페인과 비슷한 `load1 20~36`으로 올려 다시 확인
- 수치 정본: 기존 `11/144`(운영 publisher 클래스), `2/35`(실제 스택) 유지. 이 절은 새 실행 결과만 추가
- 재현기: `load-tests/kafka-outage/RelayOrderRepro.java` 단일 파일, 조건 `R2:2:500:5:none`, `TRIALS=18`, `PHASES=6`
- broker: `apache/kafka:3.9.1` 단일 KRaft 컨테이너, 3 파티션 토픽, 시행마다 별도 토픽
- pause: 매 단계 부하 10초 뒤 20초 pause, 단계 사이 10초
- 부하: `yes` 프로세스 수를 5초마다 조정하는 폐루프(목표 22~34). 84개 `load1` 표본의 중앙값 24.1, 최대 39.2
  - 20~36 구간 52/84(61.9%), 예열 10개를 뺀 74개 중 52개(70.3%)
  - 10개는 4.2~19.4로 예열 구간, 7개는 36~39.2로 목표 상한 초과
- 음성 대조군: `NEG:1:500:5:reverse`, `TRIALS=3`, `PHASES=1`을 같은 broker와 같은 pause로 실행

### 재실행 결과

| 조건 | 시행-단계 | 위반 시행-단계 | 위반 이벤트 | 중복 min/max | 누락 |
| --- | --- | --- | --- | --- | --- |
| `R2` phase 1 | 18 | 0 | 0 | 4/422 | 0 |
| `R2` phase 2 | 18 | 0 | 0 | 4/422 | 0 |
| `R2` phase 3 | 18 | 0 | 0 | 4/420 | 0 |
| `R2` phase 4 | 18 | 0 | 0 | 4/406 | 0 |
| `R2` phase 5 | 18 | 0 | 0 | 6/420 | 0 |
| `R2` phase 6 | 18 | 0 | 0 | 4/408 | 0 |
| `R2` 합계 | 108 | 0 | 0 | 4~6/phase | 0 |
| `NEG` 음성 대조군 | 3 | 3 | 1,089 | 8/10 | 0 |

- `R2` 0/108의 95% 상한(rule of three): 2.8%
- 음성 대조군: 3/3 시행-단계에서 1,089건 검출. 감사 함수의 알려진 역행 검출 확인
- 위반 0: 시행별 중복은 정상 재전달 범위(4~6/phase), 누락 0

### 해석

- 확인한 사실: `load1` 중앙값 24.1에서 `R2` 위반 0/108. 95% 상한 2.8%는 기존 `R2` 점추정 6.5%보다 낮은 수준
- 확인한 사실: 같은 실행의 음성 대조군 3/3, 1,089건 검출
- 증명하지 못한 것:
  - 현재 코드·재현기 조합의 원래 6.5% 미재현 원인 A/B 미분리. relay 묶음 기본값, Kafka client, broker 이미지, 재현기 버전 중 변경 지점 판정 불가
  - 실제 스택(PostgreSQL, lease, 두 앱 JVM)의 같은 부하 순서 역전 재측정 0건
  - `load1` 표본 7개 36 초과, 예열 10개 20 미만. 목표 구간 100% 만족 실행 아님
- 결정: 기존 정본 수치·결론 유지. 이 결과는 현재 재현기에서 부하를 올려도 원래 비율이 재현되지 않는다는 반증 시도로만 기록

### 재실행 명령

```sh
docker run -d --name atlasexp-order-kafka --label atlasexp=order-repro -p 19092:19092 \
  -e KAFKA_NODE_ID=1 -e KAFKA_PROCESS_ROLES=broker,controller \
  -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER \
  -e KAFKA_LISTENERS=PLAINTEXT://:19092,CONTROLLER://:9093 \
  -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://localhost:19092 \
  -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT \
  -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093 \
  -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 \
  -e KAFKA_AUTO_CREATE_TOPICS_ENABLE=false apache/kafka:3.9.1

CONDITIONS="R2:2:500:5:none" TRIALS=18 PHASES=6 \
  java -cp kafka-clients-4.2.2.jar:slf4j-api-2.0.20.jar \
  load-tests/kafka-outage/RelayOrderRepro.java

CONDITIONS="NEG:1:500:5:reverse" TRIALS=3 PHASES=1 \
  java -cp kafka-clients-4.2.2.jar:slf4j-api-2.0.20.jar \
  load-tests/kafka-outage/RelayOrderRepro.java
```

- 부하 프로세스는 실행 전후 모두 종료. 측정은 `.omp/scripts/measure-lock.sh acquire exp835-load6 60`으로 단독 실행
- `load1`은 5초 간격 `uptime` 표본. 원자료는 저장소 밖 측정 작업 영역에 두고 저장소에는 요약만 기록
