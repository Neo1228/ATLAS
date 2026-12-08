# EXP-055: 재고 행 동시 차감 방식 3종 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `100 and 32 threads`, S/P `-`

- 질문: 세 동시성 제어 방식의 초과 판매 차단 여부
- 질문: 차단 시 비용 차이
- 질문: 기존 조건부 UPDATE 유지 근거
- 배경: 원래 계획 2단계("로컬 transaction 해결 범위 확인")
- 상태: 일회성 탐색 실험(방식별 3회 반복, 단일 호스트), harness 미보존으로 재실행 불가
- 날짜: 실행일 미기록
- 기록: 원본 표준 출력 미보존, 이 문서 표가 유일 기록
- 관련: [ADR-0059](../02-decisions/adr/ADR-0059-independent-inventory-location-service.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | - |
| VU/thread | 100 and 32 threads |
| duration | - |
| dataset | stock 1 and 2,000 |
| 공식 | 공식 미적용 (rate 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Harness removed; not reproducible |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 환경과 입력

- 대상: 재고 행 하나(`available`, `version`)의 1개씩 차감
  - 조건부 UPDATE: `UPDATE … SET available = available - 1 WHERE available >= 1` 한 문장
  - 비관적 잠금: transaction 내 `SELECT … FOR UPDATE` 후 확인과 차감
  - 낙관적 잠금: version 읽기와 `WHERE version = ?` 차감, 실패 시 재시도
- 입력: 두 시나리오, 방식별 실행
  - 마지막 1개: 재고 1에 100 스레드 1회씩 경쟁
  - 지속 경쟁: 재고 2000에 32 스레드 100회씩(총 3200회), 성공 최대 2000건·실패 1200건
- 반복: 방식별 두 시나리오 각 3회(n = 3), 신뢰구간 계산에 부족
- 환경: Apple M3 Pro(11 CPU), Colima Docker PostgreSQL 18.6 Testcontainers, JDK 25
- 연결: 풀 없이 스레드당 1개
- harness: `StockLockStrategyExperimentTest` 일회성 탐색 test, production 코드 아님, 저장소에서 제거
- 단언 범위: 불변식(초과 판매 0)만, 시간은 표준 출력 기록
- 지표 정의:
  - "성공/실패": 차감 시도 중 재고 1 감소 건수와 재고 부족 거절 건수
  - "소요": 전 스레드 동시 출발부터 32개 스레드 100회 시도 완료까지 경과 시간(ms), 스레드별 연결 생성 시간 포함
  - "처리율": 성공 2,000건 ÷ 소요(초) 재계산 값(예: 2,000 ÷ 1.838초 = 1,088/초)
  - "재시도": 낙관적 잠금의 version 충돌 재시도 횟수, 조건부 UPDATE와 비관적 잠금은 0

## 결과

| 방식 | 마지막 1개: 성공/실패 | 지속 경쟁: 성공/실패 | 지속 경쟁 소요(3회) | 처리율(성공/초) | 재시도 |
|---|---|---|---|---:|---:|
| 조건부 UPDATE | 1/99 (3회 동일) | 2000/1200 | 1838 / 1386 / 690 ms | 1088 / 1443 / 2899 | 0 |
| 비관적 잠금(`FOR UPDATE`) | 1/99 | 2000/1200 | 7166 / 12447 / 8331 ms | 279 / 161 / 240 | 0 |
| 낙관적 잠금(version) | 1/99 | 2000/1200 | 5310 / 6109 / 4283 ms | 377 / 327 / 467 | 27954 / 27704 / 28109 |

- 세 방식: 매회 마지막 1개 1건 성공, 지속 경쟁 2,000건 성공, 최종 재고 0과 초과 판매 0
- 조건부 UPDATE: 3회 모두 최속
- 지속 경쟁 소요(조건부 UPDATE): 690–1,838 ms
- 지속 경쟁 소요(낙관적 잠금): 4,283–6,109 ms
- 지속 경쟁 소요(비관적 잠금): 7,166–12,447 ms
- 소요 범위: 각 3회
- 처리율(조건부 UPDATE): 1,088–2,899/초
- 처리율(낙관적 잠금): 327–467/초
- 처리율(비관적 잠금): 161–279/초
- 비관적 잠금: 확인과 차감을 transaction 1회로 처리, 행 잠금을 왕복 2회 점유
- 낙관적 잠금: 성공 1건당 약 14회 재시도(27,704–28,109회 ÷ 성공 2,000건 = 13.9–14.1)
- 마지막 1개 시나리오 소요: 스레드별 연결 생성 시간 지배, 방식 비교 제외

## 해석과 판단

- 조건부 UPDATE 유지 타당: 동일 정합성을 최소 DB 왕복으로 확보, 재시도 루프와 transaction 경계 불필요
- 성립 조건: "한 행 수량 비교 후 차감"처럼 조건이 한 문장으로 표현되는 경우
- 비관적 잠금 필요 조건: 읽은 값으로 여러 테이블 갱신 등 판단이 한 문장으로 끝나지 않는 경우
- 현행 적용: 예약 item 여러 줄과 tombstone 확인은 이미 reservation 행 `FOR UPDATE`로 직렬화
- 낙관적 잠금: hot row 재시도 폭증으로 부적합, 충돌 드문 데이터에 적합

## 한계

- 비교 범위: 단일 행, 단일 DB 차감
- 다중 location 예약: 로컬 transaction 묶음 불가, [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md) workflow로 처리, 원래 계획 3단계 진입 근거
- 조건부 UPDATE 소요: 반복 순서대로 감소(1,838 / 1,386 / 690 ms)
- 다른 두 방식: 동일 경향 부재, warm-up만으로 설명 불가
- 편차: 반복 간 편차 큼(비관적 잠금 7,166–12,447 ms)
- 신뢰구간: 3회로 부족
- 공유 호스트 부하 배제 불가
- connection pool 미사용: 실제 애플리케이션의 Hikari 대기, `lock_timeout`, deadlock 재시도 제외
- 실제 HTTP 경로 측정: [EXP-053](EXP-053-inventory-location-failure-load.md)

## 재현

- 재현 불가: harness(`StockLockStrategyExperimentTest`)와 원본 표준 출력 저장소 미보존, git-ignore 로컬 디렉터리에도 원본 부재
- 표 수치: 당시 기록 이관, 동일 조건 재측정 시 소요와 처리율 변동
- 재확인 조건(부하): 재고 1에 100 스레드 1회씩, 재고 2,000에 32 스레드 × 100회, 방식별 3회
- 재확인 조건(연결): 풀 없이 스레드당 연결 1개
- 저장소 잔여: 조건부 UPDATE 재고 서비스 동시성 회귀 `InventoryReservationIntegrationTest`(2026-11-23 no-cache 실행 13건 통과)만 잔존
- 위 test: 세 방식 비용 비교 아님
