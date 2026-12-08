# EXP-107: 잔액 보고서 가져오기 한도 크기 측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `S4/P5`

- 질문: Spring Batch 도입 근거가 되는 곳이 있는가
- 후보 중 유일한 유한 데이터셋 작업인 PayPal 잔액 보고서 가져기는 한도 크기(9,999행)에서 얼마나 걸리고, 중간 실패 시 무엇이 남는가
- 관련: [ADR-0096](../02-decisions/adr/ADR-0096-do-not-adopt-spring-batch.md), [Issue #689](https://github.com/Neo1228/ATLAS/issues/689), [ADR-0095](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md)
- 상태: 완료(단일 호스트, 한도 크기 n=5, 작은 크기 n=1)
- 날짜: 2026-11-26

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 10-9,999 rows |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Import benchmark; computed 4,719 rows/s |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- 9,999행 가져오기 시간: `측정`(중앙값 2,119ms, 913~3,579ms, n=5, 별도 gradle, 컨테이너, JVM)
- 처리량 계산: `계산`(9,999 ÷ 2.119 ≈ 4,719행/s, 행당 ≈ 0.212ms)
- 중간 실패 원자성: `측정`(500행째 주입, 잔존 0건, n=1)
- 실제 PayPal 보고서 시간: `가정`(합성 CSV, 수수료 / 다중 통화 미반영)
- Spring Batch 비교: `설계상 제외`(미설치 / 직접 시험 0건, ADR-0096 판단 근거)

## 사전 등록

- H1: 9,999행 가져오기의 10초 내 종료. 반증 조건: 중앙값 10초 초과 시 Batch 도입 근거 재검토
- H2: 중간 실패 시 부분 실행 0건(원자성). 반증 조건: 실패 뒤 실행 수·행 수 증가 시 방어 장치 도입 대상
- H3: 같은 보고서 재업로드 시 새 행 0건. 반증 조건: 행 수 증가는 중복 방지 결함

## 구성

- 대상: `PayPalBalanceReportRunIngestionService.reconcile(byte[])`, 실제 `CsvPayPalBalanceReportParser`, 실제 `JdbcPayPalBalanceReportRepository`, PostgreSQL 18.6(Testcontainers). 일치 후보 조회(`PayPalReportMatchQuery`)만 mock
- 데이터: 합성 CSV, 모든 행 `Sale`, `Record ID` 상이
  - 크기: 10행과 1,000행
  - 크기: 5,000행과 9,999행(한도 10,000행)
  - 9,999행: 518,147바이트(한도 10 MiB의 약 5%)
- 측정 항목: 첫 가져오기 시간, 같은 바이트 재업로드 시간
  - 저장된 행 수, 가져오기 전후 힙 사용량 차(`System.gc()` 뒤 측정, 거친 값)
- 실패 주입: 행 번호 500 예외 `BEFORE INSERT` 트리거, 2,000행 보고서 업로드
- 저장소: Spring 컨텍스트(`@EnableTransactionManagement`, `DataSourceTransactionManager`) 획득, 프록시 적용 상태
- 호스트: Apple Silicon Mac, Colima VM. 다른 에이전트 실험 컨테이너와 같은 머신, load average 9~30 변동
- 실행: `./gradlew :atlas-application:test --tests <임시 클래스>`
- 9,999행 값 5개: 서로 다른 gradle 실행(컨테이너와 JVM 새로)에서 획득

## 결과

| 행 수 | 첫 가져오기(ms) | 다시 올림(ms) | 저장된 행 | 힙 증가(MiB) | n |
|---|---|---|---|---|---|
| 10 | 119 | 140 | 10 | 4 | 1 |
| 1,000 | 553 | 230 | 1,000 | 25 | 1 |
| 5,000 | 1,783 | 356 | 5,000 | 27 | 1 |
| 9,999 | 2,901 / 2,119 / 3,579 / 913 / 1,084 | 301 / 605 / 362 / 339 / 382 | 9,999(5/5) | 60 / 59 / 67 / 12 / 62 | 5 |

- 9,999행 첫 가져오기 load1: 약 9/15/28/30/28(실행 순서, 일부는 시작 직후 기록)
- 중앙값 2,119ms, 범위 913~3,579ms

| 실패 주입 | 가져오기 전 | 가져오기 후 |
|---|---|---|
| 실행 수(`paypal_balance_report_run`) | 4 | 4 |
| 행 수(`paypal_balance_report_row`) | 16,009 | 16,009 |
| 던져진 예외 | | `UncategorizedSQLException` |

저장소의 프록시 확인(`AopUtils.isAopProxy` true)

## 해석

- H1 지지: 중앙값 2.1초, 최대 3.6초(n=5, 부하가 높은 호스트)
- H2 지지: Spring 트랜잭션 안에서 500행째 실패 뒤 실행 수와 행 수 불변(n=1)
- H3 지지: 다시 올린 보고서는 `duplicateUpload=true`이고 저장 행 수 불변(크기 4종, 각 n=1~5)
- 정정: 처음 실패 주입은 저장소를 `new`로 생성, `@Transactional` 미적용, 실행 +1·행 +255 잔존
- 원인: 시험 도구 문제, 운영 코드 결함 아님
- 운영 빈은 프록시 경유로 원자적
- 다만 `JdbcPayPalBalanceReportRepository`를 프록시 없이 만드는 기존 통합 테스트는 원자성 증명 불가(아래 후속)
- 결론: Batch 청크 재시작 절감 시간은 최악 약 4초 이하, 실패 시 잔존 상태 0건, 도입 근거 부재

## 근거 보강

- **주장/결정**: 9,999행 가져오기 중앙값 2,119ms(913~3,579ms, n=5), 중간 실패 시 잔존 0건, 같은 보고서 재업로드 행 증가 0건, Spring Batch 도입 근거 부재(ADR-0096)
- **측정 환경/표본**: Apple Silicon Mac + Colima VM, PostgreSQL 18.6 Testcontainers, 합성 CSV(9,999행 518,147바이트, 10 MiB 한도 약 5%), 호스트 load average 9~30; 9,999행 n=5(별도 gradle / 컨테이너 / JVM), 10/1,000/5,000행 각 n=1, 실패 주입 n=1
- **가정**: 합성 CSV(전 행 `Sale`, `Record ID` 상이), 일치 후보 조회 mock, 실제 PayPal 행 구성(수수료 행 / 다중 통화) 미반영, 호스트 부하 변동으로 시간은 맥락값, 힙 차는 거친 값
- **공식/재계산**: 처리량 = 9,999행 ÷ 2.119초 ≈ 4,719행/s, 행당 ≈ 0.212ms, 행당 크기 = 518,147 ÷ 9,999 ≈ 51.8바이트; 한도 10,000행 환산 시 약 2.12초, Batch 청크 재시작 절감 상한은 최대 3.579초
- **신뢰도/한계**: measured(단일 호스트, n=5), 부하 높은 호스트에서 시간 신뢰도 제한, 실패 주입 한 지점 / n=1, 동시 업로드 경쟁 범위 밖, Spring Batch 미설치; RPS/TPS 주장 미해당(`S4`/`P5`)
- **연결**: 시나리오 / 프로필 정의 [capacity-claim-register](../02-decisions/capacity-claim-register.md), DB 시간 / 연결 예산 공식 [capacity-model](../02-decisions/capacity-model.md); ## 한계

- 합성 CSV
- 실제 PayPal 보고서의 행 구성(수수료 행, 다중 통화)과 일치 후보 조회 비용 미반영(일치 후보 조회는 mock)
- 호스트 부하가 높고 흔들려 시간은 맥락용
- 힙 증가는 GC 시점에 흔들려(12~67MiB) 거친 값
- 실패 주입: 한 지점(500행째 삽입), n=1. 다른 지점(파싱 단계, 실행 행 삽입 직후) 실패는 `설계상 제외`(한 지점 주입 범위)
- 한 번에 가져오기 1건만 측정
- 같은 보고서 동시 업로드 경쟁은 이번 범위 밖
- Spring Batch 자체는 설치·실행 0건. 비교는 현재 구현 측정과 공식 문서 요약 기반

## 후속

- 후속 1(2026-11-26 완료): 프록시를 적용한 PostgreSQL 시험 `midInsertFailureRollsBackTheRunAndItsRowsTogether`를 `PayPalBalanceReportReconciliationWorkflowIntegrationTest`에 추가
- 3번째 행 삽입 실패 시 실행 수와 행 수 모두 0
- `createRunIfAbsent`의 `@Transactional` 제거 시 이 시험만 실패(변이 확인, 복원 뒤 `cmp` 동일)

## 삭제한 파일의 내용

- 임시 측정 클래스 `BalanceReportImportScaleExperiment`(약 130줄)를 `atlas-application/src/test/java/com/atlas/experiment/`에 복사, 1회 실행 후 삭제(PR 미포함). 로컬 사본은 작성자의 `~/atlas-local-experiment-drivers/`
- 동작: Testcontainers PostgreSQL 18.6 위에 `BaselineSchema` 적용
- 크기별 합성 CSV로 `reconcile`을 두 번 호출, 시간, 저장 행 수, 힙 차 기록
- 실패 주입: `fail_row_500` 트리거 함수를 만들고 Spring 컨텍스트의 프록시 저장소로 2,000행 보고서 업로드, 실행 수와 행 수 변화 집계
- 결과는 `$TMPDIR` 파일에 기록

## 주장 표

| 주장 | 확신도 | 근거 |
|---|---|---|
| 9,999행 가져오기 중앙값 2.1초(0.9~3.6초) | confirmed(n=5, 부하 높음) | 위 표 |
| 중간 실패 시 부분 실행 잔존 0건 | confirmed(n=1, 한 지점) | 위 표 |
| 같은 보고서 재업로드 시 행 증가 0건 | confirmed | 위 표 |
| 처음 실패 주입의 부분 상태는 도구 문제 | confirmed | 프록시 적용 뒤 0 변화 |
| Spring Batch의 이 저장소 이점 부재 | 판단(근거: 측정 + 코드 읽기 분류) | ADR-0096 |
| 실제 PayPal 보고서에서도 같은 시간 | not confirmed | 합성 CSV만 사용 |
| Spring Batch 6 동작 상세 | not confirmed | 직접 시험 0건 |
