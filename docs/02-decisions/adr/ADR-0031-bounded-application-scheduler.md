# ADR-0031: 애플리케이션 스케줄러 동시성 상한

- 상태: ✓ 확정
- 날짜: 2026-11-11

## 배경

- `AtlasApplication`: Spring scheduling 활성화
- `AdmissionServiceImpl`: 만료 작업 주기 실행, `atlas.admission.expiry-poll-interval` 기본값 `PT1S`
- 애플리케이션 `TaskScheduler` bean 미정의
- Spring `ThreadPoolTaskScheduler` 기본 스레드 1개
  - 별도 설정 부재 시 스케줄 작업의 단일 스레드 공유
- Spring Framework [ThreadPoolTaskScheduler Javadoc](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/scheduling/concurrent/ThreadPoolTaskScheduler.html): 기본 pool size 1
- Spring Boot [스케줄링 문서](https://docs.spring.io/spring-boot/reference/features/task-execution-and-scheduling.html): 기본 scheduler와 `spring.task.scheduling.pool.size` 설정
- 보고 전용 측정 이슈 [#95](https://github.com/Neo1228/ATLAS/issues/95): PostgreSQL 만료 주문 300건 sweep 중앙값 약 5.225초
- admission ticket 300건 sweep: 약 20.1 ms
- 로컬 측정값, 운영 지연 목표·처리량 추정치 미해당
- 근거: 긴 만료 작업 1건의 1초 간격 독립 작업 지연

## 결정

- 애플리케이션 `taskScheduler` bean: `ThreadPoolTaskScheduler` 정의
- 스레드 3개, 식별 가능한 스레드 이름 접두사
- 현재 애플리케이션: 독립 fixed-delay 만료 작업 3개
- 한 작업 지연 시 나머지 작업 계속 실행
- 개별 만료 로직, 1초 polling 간격: 불변

## 검증

- [`SchedulingConcurrencyTest`](../../../atlas-application/src/test/java/com/atlas/application/config/SchedulingConcurrencyTest.java): 설정 pool 3과 테스트용 pool 1/3 latch 실행 비교
- 동시 실행·대기 동작만 검증, 처리량 benchmark 미해당
- 500 ms: 동기화 대기 구간, SLO 미해당
- 구현: [SchedulingConfiguration](../../../atlas-application/src/main/java/com/atlas/application/config/SchedulingConfiguration.java), [AdmissionServiceImpl](../../../atlas-admission/src/main/java/com/atlas/admission/service/impl/AdmissionServiceImpl.java)
- 테스트: [SchedulingConfigurationTest](../../../atlas-application/src/test/java/com/atlas/application/config/SchedulingConfigurationTest.java)

## 결과와 한계

- 스레드 3개: 현재 독립 스케줄 작업 수 근거 상한, 부하 측정 기반 최적 처리량 미해당
- 작업 수 변경, 운영 scheduler 지연·DB pool 측정 결과 변경 시 재검토
- `ThreadPoolTaskScheduler` 작업 queue 크기: 미제한
- 일반 작업 제출용 bounded queue 미해당
- 만료 작업 내부 병렬 처리·처리량: 미증가
- DB transaction·잠금 동작: 불변
- Same fixed-delay 작업: 이전 실행 종료 후 다음 실행 예약
- Scheduler: 프로세스 단위
- 여러 애플리케이션 인스턴스: 각자 만료 작업 실행
- 분산 리더 선출·인스턴스 간 조정: 미추가
- 예약 작업 동시 실행 증가 시 DB 경합 증가
- pool 크기: JDBC connection 용량 설정·보장 미해당
- 후속 PostgreSQL 측정: [EXP-026](../../03-experiments/EXP-026-scheduler-expiry-multi-instance.md) 참고
- 두 Spring context 경합: Admission 만료만 검증
- Order, BuyerCheckout multi-instance 실행: 측정 범위 밖

## Issue #277: scheduler capacity

- Issue [#277](https://github.com/Neo1228/ATLAS/issues/277): 독립 fixed-delay PayPal webhook 재시도 작업 추가
- 기존 expiry 3개와 재시도 동시 실행: 제한 scheduler pool 4개 확장
- DB 연결 수·처리량 보장 미해당
- 여러 인스턴스 실제 조정: DB claim/lease 담당
