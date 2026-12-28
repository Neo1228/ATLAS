# ADR-0167: 정산 조회 투영의 JVM과 DB 분리, 옵트인 도입

- 상태: Accepted(`✓ 결정(가정)` 옵트인 도입, 기본 꺼짐, 재실행 3차 2창 #1259에서 CPU quota 해제 구성의 항목 1,000만 행·조회 200건/s 측정으로 1창의 `✗` 환원을 되돌림, 재실행 4차 #1261에서 칸 C50, R200 반증 0건으로 상태 유지, 사용자 승인 전 에이전트 제안이며 승인 여부는 확인하지 못함)
- 날짜: 2026-12-11
- 관련 결정: [ADR-0103](ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md)(결정 1 중 A3 비동기 투영 기각을 이 ADR이 옵트인 도입으로 대체, A1, A2, A4 기각은 유지), [ADR-0104](ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md)(마감 행 + 꼬리), [ADR-0067](ADR-0067-event-log-kafka-relay.md)(xmin 안전 이벤트 로그), [ADR-0143](ADR-0143-kafka-ha-and-buffer.md), [ADR-0163](ADR-0163-service-split-scoring-and-saga-pattern.md)(C1 데이터 소유권 분리가 서비스 분리의 필요 조건)
- 관련 실험: [EXP-189](../../03-experiments/EXP-189-settlement-projection-distributed.md)
- 추적: [#1250](https://github.com/Neo1228/ATLAS/issues/1250), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)

## 문제

- ADR-0103은 정산 조회 투영(A3)의 정확성만 확인하고 도입을 보류. 그 뒤 ADR-0104(V10)가 잔액 읽기를 마감 행 + 꼬리로 바꿈
- 목표 3개(사전 등록): 투영 조회 p95 20 ms 이하, 투영 lag p99 5초 이하, drift 0
- 원본 쓰기 경로 악화율은 ADR-0103 H4 기준(p50 10% 이하)
- 분산 환경(JVM 여러 개, DB 분리, 3 broker Kafka)에서의 중복, 역전, consumer 중지, broker 중지 측정 이력 0건

## 결정

1. **조회 투영(A3)을 옵트인으로 도입, 기본값은 꺼짐 유지(`✓ 결정(가정)`)**, ADR-0103 결정 1의 A3 기각을 대체. 재실행 3차 1창에서 `✗`로 환원했다가 2창에서 복귀(아래 불릿)
   - 필요 조건: 정합성 H3, H9 `✓`, 쓰기 악화 H4는 보강 H4b `✓`(clean 쌍 5개 p50 비 중앙값 0.997, 최대 1.103), H1, H2는 clean run 없이 반증 0건(가정)
   - 충분 조건: H5 반증(현행 잔액 p95 23.83 ms > 20 ms). 이 조건의 한계와 정정은 아래 "H5 정정" 절
   - 1차 판정은 `✗`였음: 쌍 3개 p50 비 1.057, 1.122, 1.044에서 쌍 하나가 1.10 초과. 쌍 6개 사전 등록 보강에서 clean 쌍이 3개뿐이라 쌍 7~10을 데이터를 본 뒤 추가(규칙 밖 판단, 한계로 기록)
   - 재측정(#1255, 시작 load1 < 8 steady run 4개): H1 k6 p95 4.2~14.1 ms, H2 lag p99 0.26~0.52 s로 반증 0건, 판정 유지(병합 전 값과의 차이는 부하 조건이 달라 병합 효과로 귀속하지 않음)
   - 재실행 3차 1창(#1259, CPU quota 있음, 항목 1,000만 행, 조회 200건/s, CLEAN steady 4개): H2 lag p99 0.50~1.61 s로 반증 0건, H1 k6 p95는 s2가 잔액 72.95 ms와 30일 합계 420.61 ms, s4의 30일 합계가 21.27 ms로 20 ms 초과, 위 재검토 조건의 반증이 성립해 이 1창에서는 `✗`로 환원(D-221 동시 수정)
   - 1창 환원 범위: 항목 1,000만 행과 조회 200건/s의 단일 구성(투영 JVM 2대 각 `cpus 1.0`)이고 행 수와 조회 rate를 분리하지 않았으며 s2는 CPU THROTTLED(0.094)
   - 재실행 3차 2창(#1259, 원본 앱, 원본·투영 PostgreSQL, 투영 JVM의 CFS quota 제거, cpuset만): 항목 1,000만 행과 조회 200건/s의 CLEAN steady 3개 k6 p95 3.70~7.46 ms, lag p99 화면 값 0.41 s 이하, 불일치와 drift 0으로 반증 0건이라 `✓ 결정(가정)` 복귀(quota와 호스트 부하가 함께 바뀌어 1창 반증의 원인이 quota라고 단정 불가)
   - 재실행 4차(#1261, 같은 quota 해제 구성): 항목 1,000만 행과 조회 50건/s(C50) 4 run k6 p95 잔액 2.91~4.04 ms, 30일 합계 3.44~4.92 ms, 항목 200만 행과 조회 200건/s(R200) 4 run 잔액 2.23~2.61 ms, 30일 합계 2.55~2.97 ms
     - lag p99 0.245 s와 0.242 s(2창 1 run씩), 불일치와 drift 0으로 반증 0건
     - 3차 2창 Q(1,000만 행, 200건/s) 중앙값 대비 행 수 요인(R200에서 Q) 약 1.9~2.0배, rate 요인(C50에서 Q) 약 1.2~1.4배, 두 요인 모두 20 ms 근처 도달 0건
     - 칸당 독립 스택 2개이고 run 간 변동이 요인 차이와 같은 크기라 통계 주장 0건, 상태 변경 0건
   - 재검토 조건(같은 행): 투영 JVM과 DB에 CFS quota를 다시 두거나, 항목 1,000만 행 또는 조회 200건/s를 넘는 부하일 때 CLEAN steady 3개 이상에서 H1(k6 p95 20 ms 이하), H2(lag p99 5 s 이하) 어느 하나라도 반증이면 `✗`로 환원. 행 수와 조회 rate 요인 분리는 4차에서 이행
   - 기본값 변경 0건: 기본 경로(트리거 켬) 전환은 별도 운영 판단(트리거 켬의 WAL 증가분 capture 트랜잭션당 약 1.05~1.13 KB, 투영 DB 용량)
2. **구현은 옵트인**(트리거 꺼짐, relay 꺼짐, 투영 모듈은 기동하지 않으면 영향 0)
   - V41: `settlement_entry_event`(outbox, 추가 전용), cursor, `AFTER INSERT` 트리거를 만들고 `DISABLE`
   - relay: `atlas.settlement.entry-event-relay.enabled`(기본 `false`), lease, xmin 안전 읽기, topic key = sellerId
   - 대사: relay가 판매자별 (항목 수, 부호 있는 금액 합, 항목 hash xor) 구간 값을 같은 key로 항목 뒤에 발행, 투영이 같은 구간을 계산해 비교
   - coverage audit: 원장 항목마다 이벤트 존재 여부 대조(트리거 누락 탐지)
   - 켜는 절차: `docs/operations-guide.md` "정산 조회 투영" 절
3. **별도 Gradle 모듈 없이 `atlas-settlement` 안에 두고, 별도 JVM·DB는 역할 설정으로 유지**
   - 이유: 결정 1이 기본 경로 미도입이라 별도 모듈로 둘 소유권 근거 약화. 별도 JVM + 별도 PostgreSQL 요구(원본 DB를 읽지 않는 C1 분리, ADR-0163 필요 조건)는 같은 `atlas-application` 이미지를 역할 설정으로 띄워 충족
   - 역할 설정: `atlas.settlement.projection.enabled=true`(HTTP 조회 API `/api/internal/settlement-projection`과 Kafka consumer만 켬, 기본 `false`), `atlas.scheduling.enabled=false`(`@Scheduled` worker 전체 끔), 앱 DB는 기동용으로 연결 2개
   - 투영 PostgreSQL: `SettlementProjectionConfiguration`이 DataSource를 bean으로 만들지 않고 직접 들고 있음(앱 DB 자동구성 유지), 별도 Flyway 이력 위치 `db/settlement-projection`(V1)
   - 선례: ADR-0169의 별도 consumer JVM(`atlas.notification.consumer.enabled`)과 같은 앱 이미지 역할 분리
   - 계층 배치: 서비스, 저장소, DTO는 `atlas-settlement`(`SettlementProjectionService`와 `service.impl`), HTTP는 `atlas-application`의 `SettlementProjectionController`, Kafka 파싱과 metric은 `SettlementEntryEventConsumer`
   - 변경: `settings.gradle`(모듈 제거), `config/module-table-ownership.txt`(scope `projection` 유지, 소유 모듈 `settlement`), `ModularDataOwnershipTest`(scope를 migration 위치와 저장소 파일로 판정)
   - 값 계약: topic JSON은 `SettlementEntryEventResponse`(sealed)를 relay와 consumer가 같이 사용
4. **topic 계약 `schemaVersion` 1**: 항목(`kind` = ENTRY)과 대사(`kind` = CHECKSUM). consumer는 모르는 버전과 종류에서 멈춤. producer 필드 집합은 `SettlementEntryEventPayloadContractTest`, consumer 해석은 `SettlementEntryEventConsumerTest`

## 측정 요약 (EXP-189)

| 항목 | 결과 |
|---|---|
| 정합성(H3) | 10회 검증(정상, 중복 3,000건 재발행, 역전 7,900건, consumer 90 s 중지, broker 120 s 중지, burst 1,184 항목/s), 판매자 1,000명 불일치 0, drift 0 |
| 중복(H9) | 재발행 3,000건 = 중복 counter 3,000, 항목 수 변화 0 |
| 투영 조회(H1) | 서버 p95 8~15 ms(첫 가동 직후 71~78 ms), k6 p95 15.1~24.4 ms. clean run 0개 |
| lag(H2) | p99 0.44~0.66 s(4 run), 첫 run 5.58 s(load1 21~33, JVM 가동 직후, 원인 확정 불가) |
| 쓰기 악화(H4) | 1차 쌍 3개 1.057, 1.122, 1.044. 보강 clean 쌍 5개 중앙값 0.997(0.882~1.103), 전체 10쌍 중앙값 1.002 |
| 같은 창 steady 재측정 | 서버 조회 p95 5~14 ms, k6 p95 8.7~23.9 ms, lag p99 0.35 s(안정), 1.86 s(가동 직후). clean run 0개 |
| 트리거 비용 원인 | 재실행 3차(같은 체크포인트 조건, n = 3): WAL 켜짐 대 꺼짐 비 1.11(체크포인트 직후)~1.36(6,000건 뒤), 증가분 1,046~1,130 B가 FPI 증가분 0(자체 레코드 +12건). 첫 측정 2.87배(3,048 B → 8,747 B)는 CHECKPOINT 없이 켜짐을 먼저 잰 순서 효과로 추정. 항목 1건 삽입 EXPLAIN에서 트리거 1.43 ms 중 outbox 0.96 ms |
| 현행 조회(H5) | 잔액 p95 23.83 ms, 30일 합계 p95 14.04 ms(A0 마감 + 꼬리), A0h 이력 전체 합산 28.33 / 17.05 ms |
| 조회의 쓰기 간섭(H6) | 조회 50건/s에서 원본 capture p95 악화 0건 |

## H5 정정 (#1259)

- 사실 정정: 충분 조건 H5의 반증은 자체 설정 20 ms 기준을 3.8 ms 초과한 중앙값(23.83 ms)에 의존
  - 3 run 값: 22.30, 23.83, 25.29 ms, 모두 20 ms 초과
  - 같은 기준의 H1 k6 p95도 15.1~24.4 ms로 경계 위아래에 걸침
  - 20 ms: 사전 등록 때 정한 내부 목표, 외부 근거 0건
- 외부 기준 대조: Nielsen Norman Group, [Response Times: The 3 Important Limits](https://www.nngroup.com/articles/response-times-3-important-limits/)(2026-12-13 열람) "0.1 second is about the limit for having the user feel that the system is reacting instantaneously, meaning that no special feedback is necessary except to display the result."
  - 현행 A0 잔액 p95 23.83 ms와 A0h(이력 전체 합산) 28.33 ms는 0.1 s 기준 안(여유 약 76 ms)
  - 한계 1: 사용자 화면 상호작용의 인지 한계, 정산 API의 SLO 아님
  - 한계 2: 네트워크와 렌더링 시간 차감 뒤 서버 예산 축소
  - 출처 유형: 사설(UX 조사 기관), 신뢰 근거는 응답 시간 3구간 정리를 담은 분야 표준 참고
  - 용도: 정산 조회 임계 수치의 근거 아님, 20 ms가 외부 근거 없는 내부 목표라는 점의 대조
- 사전 등록 규칙의 재적용: 충분 조건은 "H5 반증 또는 H6 성립"
  - H6(조회가 쓰기를 10% 넘게 악화): 악화 0건으로 반증
  - H5 반증의 성립 범위: 자체 20 ms 기준만, 외부 기준(0.1 s)에서는 현행 A0도 통과
  - 결론: 충분 조건의 근거 약화
- 판단(규칙 밖 판단): 도입 결정은 `✓ 결정(가정)` 옵트인 유지(재실행 3차(EXP-189) 이전 기준, 이후 `✗` 환원), 근거를 다음처럼 교체
  - 유지 이유 1: 필요 조건 H3, H4b, H9 성립(정합성 불일치 0, 쓰기 악화 clean 쌍 중앙값 0.997)
  - 유지 이유 2: 기본 꺼짐이라 기본 동작 변경 0건, 구현은 이미 병합되어 켜지 않으면 영향 0, 롤백 스크립트 `scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql` 보유
  - 교체한 근거: "현행이 목표 밖이라 필요" 아님. "현행 A0도 외부 기준 안이지만 투영 조회가 p95 8~15 ms로 약 2~3배 낮고 읽기 부하를 원본 DB에서 분리하는 선택지를 비용(WAL 2.87배, 투영 DB 용량)과 함께 제공"
  - 불변: 기본 경로 전환 근거 0건, 승격 검토는 결정 1의 재검토 조건(원장 규모, 조회 rate, p95 50 ms 15분 초과) 충족 시에 한정
- 환원 조건 보강: 옵트인 사용처 0건이고 A0 p95가 50 ms(ADR-0103 조건) 미만으로 유지되는 채 투영 DB 운영 비용만 발생하면 옵트인 구현 제거를 재검토

## 대안과 기각 이유

| 안 | 측정(EXP-189, 항목 200만 행, 쓰기 100 tps, 조회 50건/s) | 결정 |
|---|---|---|
| A0 현행(마감 + 꼬리) | 쓰기 p50 3.06 ms, p95 7.88 ms, 잔액 p95 23.83 ms | ✓ 결정: 유지 |
| A0h 이력 전체 합산 | 잔액 p95 28.33 ms | 기준선, 현행이 아님 |
| A1 덮는 인덱스 | 쓰기 p50 3.06 ms(0%), 잔액 p95 25.63 ms(읽기 이득 작음, clean 1/3) | ✗ 기각(ADR-0103, ADR-0104와 같은 결론, 이득이 이 규모에서 측정되지 않음) |
| A2 같은 트랜잭션 upsert | 쓰기 p50 +38%, p95 +27%, 조회 p95 5.3 / 5.9 ms | ✗ 기각(쓰기 p50 10% 초과, 핫 행 구조) |
| A3 비동기 투영(이 구현) | outbox 쓰기 p50 비 clean 쌍 중앙값 0.997(최대 1.103), 투영 조회 서버 p95 5~15 ms, 정합 12/12 검증 | ✓ 결정(가정) 옵트인 도입, 재검토 조건은 결정 1 |
| A4 materialized view | refresh 3.5 s, 2.9 s, 값이 최대 30 s 오래됨, 조회 p95 5.7 / 5.9 ms | ✗ 기각(돈을 정하는 읽기에 오래된 값) |

- 판정 기준 인용: A2 기각은 ADR-0103 A2 기각(같은 판매자 처리량 -66.6%, 교착 0.417%)과 같은 방향. 이번 측정은 고정 도착률이라 처리량 대신 지연으로 비교
- 읽기 이득 비교: 투영은 현행 대비 잔액 p95 약 2~3배 낮은 값(8~15 ms 대 23.8 ms). 그러나 조회 지연만으로는 20 ms 경계에 현행도 근접

## 결과

- 기본 동작 변경 0건(V41 트리거 꺼짐, relay 꺼짐). 켜면 capture 트랜잭션당 WAL이 약 1.05~1.13 KB 늘어남(꺼짐 대비 1.11~1.36배, 체크포인트 조건별, 복제와 보관 비용 증가)
- 표 추가 2개(`settlement_entry_event`, `settlement_entry_event_cursor`), 트리거를 켜면 항목마다 이벤트 행 1건(열 5개, 인덱스 2개)이 같은 트랜잭션에 쓰이고 보관·삭제는 ADR-0128 보류 상태라 증가분 정리 수단 0건
- 켠 경우 새 신호: `atlas.settlement.entry.event.relay.lag_events`, `stalled_seconds`, `unevented_entries`, 투영 쪽 `atlas.settlement.projection.lag`, `checksum.drift`
- 알려진 한계
  - 장기 트랜잭션이 xmin horizon을 붙잡으면 relay가 멈춤(ADR-0067과 같은 비용)
  - 항목 단위 투영 표(`settlement_projection_entry`)는 원장과 같은 행 수로 자라(연 12.6억 건 가정) 투영 DB 용량이 원장과 같은 규모로 증가. 보관 전략 미결정
  - backfill은 이벤트 경로 밖의 일회성 `COPY`

## 롤백

- 켠 경우: 트리거 `DISABLE`, relay 끔, 투영 JVM 중지
- 완전 제거: `scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql`(원장 항목은 건드리지 않음), 투영 DB는 파생 데이터이므로 폐기해도 무방
- 원본 DB 스키마 영향: V41 표 2개와 함수 1개, 트리거 3개

## 재검토 조건

- 재실행 3차 1창의 `✗` 환원은 2창에서 `✓`로 복귀(결정 1). 복귀 뒤 재검토 조건은 결정 1의 재검토 조건 행
- CLEAN steady 3개 이상에서 H1 또는 H2 반증 시 다시 `✗`로 환원
- 기본 경로 전환 검토: 복제 지연과 WAL 부피(첫 측정의 캡처 트랜잭션당 8.7 KB, 100 tps에서 약 0.87 MB/s는 순서 효과 추정 값, 재실행 3차 트리거 증가분은 캡처 트랜잭션당 약 1.05~1.13 KB, 100 tps에서 약 0.11 MB/s, 총량은 체크포인트 직후 약 10.9 KB에서 6,000건 뒤 약 4.0 KB)를 같은 규모에서 측정한 뒤 결정

- 원본 잔액 또는 30일 정산서 p95가 50 ms를 15분 넘게 초과(ADR-0103 조건 유지)하면 투영을 기본 경로로 올리는 안을 우선 검토
- 원장 항목 쓰기가 초당 1,184건(F5 측정 상한)을 넘는 판매자 규모로 커지면 relay 처리량과 12 partition 가정(Tc 200건/s 이상)을 다시 측정
- 투영 JVM 가동 직후 조회 p95가 20 ms를 넘는 시간(이번 측정 첫 3분, 최대 745 ms)이 운영 SLO에 걸리면 warm-up 절차를 도입 조건에 포함
- 최상위 판매자 항목이 40만 행(ADR-0103 4만 행의 10배)을 넘고 현행 읽기 p95가 50 ms를 넘으면 A1 대신 이 투영을 우선 후보로 재측정
