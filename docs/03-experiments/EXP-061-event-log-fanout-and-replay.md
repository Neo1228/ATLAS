# EXP-061: 독립 consumer N개와 재생을 PostgreSQL 이벤트 로그가 감당하는가

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `500-10,000 writes/s`, VU `VU 미해당: writer 4 connections, consumer 3-12`, S/P `P5/S4`

- 질문: 예약 상태 변경을 settlement ledger, availability projection, audit이 각자 offset으로 100% 받고 버그 수정 뒤 과거부터 다시 읽는 상황에서 PostgreSQL의 append-only 로그와 consumer group별 cursor의 충분성, 충분하지 않은 지점
- 상태: 탐색 실험(구성당 1~2회, 단일 호스트, 합성 이벤트). 제품 요구 수치(consumer 3개, 초당 500건, 7일 재생)는 **제안값**, 실측 운영 비율은 설계상 제외(합성 이벤트로 처리량 상한만 측정)
- 날짜: 2026-11-23(fanout 실행 03:42~03:50, 로컬 시각)
- 관련: [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md)(브로커 도입 조건)

## 정정(2026-11-23): lag 측정만, 무손실 미증명

- 아래 결과의 offset은 `event_seq`(identity)다
- PostgreSQL 시퀀스 번호의 INSERT 시점 할당과 행의 COMMIT 시점 가시성
- 번호가 작은 트랜잭션의 늦은 커밋 시 `event_seq > cursor` consumer의 해당 행 영구 건너뜀([Dudycz](https://event-driven.io/en/ordering_in_postgres_outbox/), [Sequin](https://blog.sequinstream.com/postgres-sequences-can-commit-out-of-order))
- lag(`max(event_seq) − min(cursor)`)의 건너뛴 행 미포착
- writer도 pgbench 단문 autocommit이라 재정렬 window 최소의 최선 조건

재현(`load-tests/event-log-gap-check.sh`, 쓰기 8개가 각 400건(합계 3,200건)에 번호를 받은 뒤 0~150ms 임의 지연 후 커밋, 쓰기 종료 뒤 consumer를 모두 비운 최종 상태 기준, n=1):

| consumer 방식 | 쓴 이벤트 | 놓친 이벤트 |
| --- | ---: | ---: |
| 현행(`event_seq > cursor`) | 3,200 | 1,013 |
| xmin 안전(`tx_id < pg_snapshot_xmin(pg_current_snapshot())`) | 3,200 | 0 |

- 아래 표의 lag, 재생 수치는 **처리량 상한의 참고값**, "PostgreSQL이 offset, fan-out, 재생을 충족한다"는 근거로는 부족
- 1회 실행, 합성 지연이라 놓친 비율 자체(1,013/3,200 = 31.7%)의 일반화 배제
- 의미 있는 항목은 현행 방식의 손실 재현과 xmin 방식의 미재현
- 이 재현의 출력은 파일로 남기지 않고 스크립트 출력으로만 확인

## 환경과 방법

- `load-tests/run-event-log-fanout.sh`: throwaway PostgreSQL 18.6 컨테이너(2 CPU/2 GiB). 이벤트 로그는 `event_seq`(identity, 단조 증가 offset), `workflow_id`, `aggregate_version`(유일), `event_type`, `occurred_at`, consumer cursor는 group별 `last_event_seq`
- writer는 pgbench로 연결 4개에서 초당 고정 속도로 1건씩 insert, consumer는 연결당 1 group으로 `poll`(cursor 이후 batch만큼 읽고 cursor 전진)을 sleep과 반복. lag = 최신 `event_seq` − 가장 느린 cursor, 1초 간격 샘플링
- 종료 후 새 group의 처음부터 끝까지 읽기 시간으로 재생 속도 측정(행 수만 계수, payload 전송, 역직렬화, 네트워크 제외)
- 이벤트는 합성이며 앱 workflow trigger 미경유, 앱 경로 이벤트 적재 오버헤드는 설계상 제외(합성 이벤트를 직접 insert)
- 실행 길이 30초(500/s 2회째만 45초), lag은 1초 간격 표본 30개(45개). 표본 부족으로 p99는 사실상 최댓값(p50은 정렬 후 n/2번째 값, p99는 최근접 순위). 03:42 첫 실행은 pgbench 스크립트 오류(empty command list)로 쓰기 0건이라 제외. Docker VM vCPU는 미기록

## 결과

| 목표 쓰기/s | 실제 쓰기/s | consumer | batch / poll | 길이(s) | lag p50 / p99 / 최대(건) | 종료 시 lag(건) |
| ---: | ---: | ---: | --- | ---: | --- | ---: |
| 500 | 503.8 | 3 | 500 / 200 ms | 30 | 35 / 98 / 98 | 5 |
| 500(2회째) | 497.9 | 3 | 500 / 200 ms | 45 | 43 / 104 / 104 | 29 |
| 2,000 | 1,996.2 | 3 | 500 / 200 ms | 30 | 160 / 384 / 384 | 20 |
| 5,000 | 4,993.1 | 3 | 500 / 200 ms | 30 | 43,887 / 75,276 / 75,276 | 75,276 |
| 5,000 | 5,011.4 | 12 | 500 / 200 ms | 30 | 44,280 / 76,284 / 76,284 | 76,284 |
| 10,000 | 10,029.5 | 12 | 500 / 200 ms | 30 | 131,864 / 226,209 / 226,209 | 226,209 |
| 10,000 | 9,995.3 | 12 | 5,000 / 100 ms | 30 | 579 / 1,229 / 1,229 | 951 |
| 10,000(2회째) | 9,994.6 | 12 | 5,000 / 100 ms | 30 | 377 / 968 / 968 | 90 |

- 5,000/s 이상 batch 500, poll 200ms의 lag 지속 증가는 PostgreSQL 한계가 아니라 연결당 500건/0.2초 = 2,500건/s consumer 상한에서 생긴 harness 한계. 세 실행 모두 30초 동안 가장 느린 cursor의 읽기량 74,054~74,627건(2,468~2,488건/s)으로 이 상한에 근접, consumer 3개에서 12개로 늘려도 lag은 75,276건에서 76,284건으로 거의 동일
- batch 5,000, poll 100ms 전환 시 10,000/s에서도 lag 1,229건(약 0.12초치) 이하(두 번 모두 968~1,229건)
- 쓰기는 4개 연결, 2 CPU에서 10,000건/s(30초에 299,797~300,836건, 실제 9,994.6~10,029.5건/s)까지 목표 속도 달성
- 재생: 약 15만~30만 건의 새 group 읽기에 0.1초 안팎(행 수 기준 약 80만~330만 건/s), payload 전송 제외 값이라 상한 추정
- 재생 시간은 스크립트 출력으로만 확인, 원본 미보관으로 이 문서에서 재검증 불가
- 저장: 이벤트당 약 171바이트(인덱스 포함, 원본 미보관). 제안 7일×500건/s = 302,400,000건(500 × 86,400초 × 7일)은 약 52 GB(302,400,000 × 171바이트 ≈ 51.7 GB) **계산**(선형 외삽, 171 B/건 측정값 기반). 파티션 없는 단일 테이블의 vacuum, 삭제, 백업 비용은 설계상 제외(30~45초 실행, 단일 테이블)

## 이 결과가 증명하는 것과 아닌 것

- 증명: 단문 autocommit 쓰기 10,000건/s, 12개 consumer까지 읽기 쪽 처리량(행 수 기준)의 PostgreSQL 감당. **무손실은 미증명**, 위 정정대로 현행 cursor의 손실 재현
- 미증명: 앱 경로 이벤트 적재 trigger/outbox 오버헤드, consumer의 다른 서비스·DB 위치 시 전달, 실제 payload 크기, 7일 보관의 vacuum/파티션 운영, 다중 노드와 장애 시 consumer 재시작
- 위 항목 중 하나라도 요구가 되면 이 결론의 재검토 대상

## 용량 가정

- 프로필: `P5` / `S4`; 등록부 [exp-061](../02-decisions/capacity-claim-register.md#5-문서별-등록)
- 프로필 불일치: 컨테이너 `2 CPU/2GiB`, 데이터는 합성 이벤트 3,200~300,836건; `S4`의 392k seller/9.7M row와 `P5`의 4 vCPU/6GiB에 미해당, 처리량은 상한 참고값
- 조건: writer 4연결, consumer 3~12, batch 500/poll 200 ms 또는 batch 5,000/poll 100 ms, 초당 500~10,000건, 30~45초, 반복 1~2회
- 산정: consumer 상한 `batch ÷ poll`; `500 ÷ 0.2 s = 2,500건/s/연결`, 3연결 7,500건/s → 5,000/s lag 증가는 harness 상한; `5,000 ÷ 0.1 s = 50,000건/s/연결`
- 산정 2: 저장 `302,400,000건 × 171 bytes ≈ 51.7 GB`(7일 × 500건/s, 선형 외삽 추정); 재생 `0.1초 안팎 / 15만~30만건`(행 수 기준 상한)
- 신뢰도: 측정(lag / 쓰기 상한, 합성), 저장 / 재생은 추정; 빠진 가정: 앱 trigger / outbox 오버헤드, payload 크기, 다중 노드, consumer 재시작, 무손실(현행 cursor 손실 1,013/3,200)

## 재현

- 정정 재현: `load-tests/event-log-gap-check.sh`(writer 8개 × 400건)
- lag, fan-out: `RATE=<쓰기/s> DURATION=<초> CONSUMERS=<n> BATCH=<n> POLL_MS=<ms> load-tests/run-event-log-fanout.sh`(기본값 RATE=500, DURATION=60, CONSUMERS=3, BATCH=500, POLL_MS=200)
- lag 표본과 writer, consumer 로그는 Git 제외 로컬 디렉터리의 `event-log-fanout/fanout-<시각>/`에 있고 git 제외라 저장소만으로는 재현·검증 불가
- 재생 시간과 이벤트당 바이트는 스크립트 표준 출력으로만 확인, 원본 파일 부재

## 검증 상태

- `측정`: lag / 처리량, throwaway PostgreSQL 18.6(2 CPU/2 GiB), 30~45초, 합성 이벤트 3,200~300,836건, 구성당 1~2회
- `계산`: 저장 `302,400,000건 × 171 bytes ≈ 51.7 GB`(7일 × 500건/s 선형 외삽), consumer 상한 `batch ÷ poll`
- `설계상 제외`: 앱 trigger/outbox 오버헤드, payload 전송 / 역직렬화, 7일 보관 vacuum / 파티션 운영, 다중 노드 / consumer 재시작
- `가정`: 제품 요구 수치(consumer 3개, 초당 500건, 7일 재생)는 제안값, 1회 실행 합성 지연
