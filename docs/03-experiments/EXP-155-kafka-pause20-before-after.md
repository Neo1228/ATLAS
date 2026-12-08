# EXP-155: Kafka pause20 BEFORE/AFTER

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `20 workflows/s`, VU `VU 미해당: 20 workflows/s producer`, S/P `-`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 날짜: 2026-12-07
- 관련:
  - [#1056](https://github.com/Neo1228/ATLAS/issues/1056)
  - [#1059](https://github.com/Neo1228/ATLAS/issues/1059)
  - [EXP-089](EXP-089-kafka-outage-repeated.md)
- 상태: 완료(제한 있음)

## 질문

- reservation event relay의 격리, 재전송 변경(#1059) 전후에 Kafka broker `pause20` 장애에서 event 손실, 중복, 첫 전달 순서가 달라지는가
- unpause 뒤 producer 재연결과 relay drain 시간이 재현되는가

## 조건

| 항목 | BEFORE | AFTER |
|---|---|---|
| 코드 | 2026-12-06 main, #1059 이전 | 2026-12-07 main, #1059 이후 |
| 실행 | BEFORE spread (evidence `load-tests/evidence/kafka-1056/before-summary.md`) | AFTER spread (evidence `load-tests/evidence/kafka-1056/after-summary.md`) |
| 조건 | `pause20` 20초 pause | 동일 |
| rate / duration | 20 workflows/s, 50초 | 동일 |
| run 수 | 3 | 3 |
| host load(1m, 시작) | 3.65 | 4.96 |
| stack | 주문 PostgreSQL 1, Kafka 1, app JVM 2 | 동일 compose |

- 실행 명령: `CONDITIONS=pause20 RUNS=3 RATE=20 load-tests/kafka-outage/run-kafka-outage.sh`
- 측정: broker와 주문 DB의 event log를 전수 비교, topic distinct와 first-delivery 순서 확인
- 제한: BEFORE와 AFTER는 시간대가 다른 순차 block, 교차 실행 미해당, host load 1m: AFTER 4.96, BEFORE 3.65

## 결과

| 지표 | BEFORE (3 runs) | AFTER (3 runs) | 판단 |
|---|---|---|---|
| pass | 3/3 | 3/3 | 손실·first-delivery 위반 0 |
| db events / topic distinct | 2000 / 2000 each | 2000 / 2000 each | 전달 완전 |
| lost | 0, 0, 0 | 0, 0, 0 | 손실 0 |
| duplicates | 2 / 8 / 10 | 108 / 108 / 108 | AFTER 10.8~54배 증가 |
| max copies | 2 | 3 | AFTER 3 copies |
| first-delivery violations | 0 | 0 | first-delivery 위반 0 |
| redelivered after higher | 0 / 0 / 5 | 34 / 30 / 30 | AFTER 증가 |
| cursor moved while down | 0 | 0 | down 중 cursor 전진 0 |
| drain after recovery (s) | 0.5 / 0.5 / 0.5 | 0.7 / 0.8 / 0.8 | 0.2~0.3초 증가 |
| peak lag | 772 / 814 / 774 | 818 / 818 / 816 | 유사 |

- 실패 0/3의 exact 95% 상한: 약 63.2%(Clopper-Pearson), rule-of-three 근사 3/3=100%는 표본 3에서 비유용
- AFTER 중복 108: 3 runs 모두 같은 값, quarantine replay와 run별 재전송 크기 분리 대상
- `pause20` 20초 중 producer request timeout: 로그의 5초 단위 기록
- unpause 뒤 relay drain: 1초 이내
- 1,000 workflows/s 보조 실행: rate 불일치(환경 변수 `RATE=1000`)로 비교표 제외, 3 runs 중 1 run의 topic distinct 0과 lost 100,000

## 해석

- #1059 이후 `pause20` 20 workflows/s: 손실 0, first-delivery 위반 0
- 중복과 redelivery after higher: 증가, at-least-once 범위이나 소비자 event id 멱등 없으면 중복 처리 위험 확대
- reconnect 지연: host CPU, Kafka metadata backoff, 앱 스레드 starvation으로 미분리
- 로그 근거: 5초 request timeout과 재bootstrap만 확인

## 다음

- 동일 host의 BEFORE/AFTER 교차 block 재실행: host load 차이 축소
- AFTER 중복 108의 근거 분리: quarantine replay와 consumer fetch position
- reconnect 시간 계측: app log timestamp 필드 추가
