# ADR-0075: 결제 모듈 경계 유지

- 상태: Accepted
- 날짜: 2026-11-25
- 관련 결정: [ADR-0026](ADR-0026-paypal-sandbox-payments.md), [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md), [ADR-0046](ADR-0046-order-payment-transactional-outbox.md)
- 근거: [EXP-050](../../03-experiments/EXP-050-toxiproxy-postgres-fault-probe.md), [EXP-068](../../03-experiments/EXP-068-stage-evidence-map.md)

## 검증 상태

- 결합 계수: `측정`(2026-11-25 main `95519599`, 결제 모듈 87개 파일, 타 모듈 import 0회)
- 결과 불명 / 복구 수렴: `측정`(EXP-050, capture 12초 지연, 조건별 n=3)
- 결제 전용 부하 증가: `가정`(단일 DB / 현재 부하 기준, 재검토 조건 1)
- 프로세스 내외 호출 지연 차: `가정`(측정 0건, 재검토 조건 1 선행)
- 독립 서비스 분리: `설계상 제외`(문제 근거 0건, 재검토 조건 2 / 3)

## 문제

- 처음 계획 5단계: 결제 시스템에 별도 상태 저장소 부여
  - 재현 대상: 타임아웃, 지연 성공, 중복 통지
  - 목표: 결과 불명 상황의 중복 capture와 잘못된 출고 방지
- 현재 결제 위치: 같은 애플리케이션, 같은 PostgreSQL
- 외부 결제 시스템: 실제 PayPal Sandbox
- 질문: 독립 결제 서비스 생성 여부

## 결정

- 결론: 독립 결제 서비스 미생성
- 결제 위치: `atlas-payment` 모듈
- 경계 강제: 지금처럼 코드 기준
- 재판단 시점: 아래 재검토 조건 중 하나의 측정 확인
- 근거 측정 기준: 2026-11-25 main `95519599` 결합 계수

| 측정 | 값 |
| --- | --- |
| 결제 모듈(Java 87개 파일)의 타 모듈 import 횟수 | 0 |
| 결제 모듈 import 모듈 | application 16개 클래스 47회, order 5개 클래스 14회 |
| 결제 모듈 전용 테이블 | 8개 |
| 타 모듈 SQL의 결제 테이블 직접 읽기 | 0곳(주석 2곳 제외) |
| 경계 강제 | `ModuleBoundaryTest`: 자기 자신, Java, 영속성, Jackson |

- settlement의 `paypal_balance_report_*` 3개 테이블: 이름이 `paypal_`로 시작하나 settlement 저장소 전용
- 결제 모듈 성질: 이미 나가는 의존이 없는 잎(leaf) 모듈
  - 들어오는 호출: 서비스 인터페이스 한정
  - 분리 시 변경 호출 지점: order 5개 클래스, application 16개 클래스
- 주문과 결제 일관성: 서비스 사이 경계 가정 방식으로 기해결
  - 순서: 결제 의도 PostgreSQL 선기록, provider 호출, 주문 쪽 결과 적용
  - 같은 DB 트랜잭션 단일 의존: 미해당([ADR-0046](ADR-0046-order-payment-transactional-outbox.md))
- 결과 불명 상황: 실제 Sandbox 확인 완료
  - capture 응답 12초 지연(클라이언트 read timeout 10초 초과) 시 ATLAS `PAYMENT_UNKNOWN`, PayPal capture 1건
  - 복구 worker 활성 조건: 3/3 수동 개입 없이 `PAID` 수렴
  - capture와 settlement journal: 각 1건([EXP-050](../../03-experiments/EXP-050-toxiproxy-postgres-fault-probe.md), 조건별 n=3)

## 대안과 버린 이유

| 대안 | 버린 이유 |
| --- | --- |
| 결제를 별도 프로세스와 별도 DB로 분리 | 문제 근거 0건. 병목 측정, 독립 배포 요구, 주문 차단 경로 부재. 인증과 버전, 추적, 배포 비용 신규 |
| 가상 결제 시스템을 독립 서비스처럼 사용 | 가상 응답 규칙이 실제 PayPal과 다르면 5단계 근거는 가짜 가정. 실제 Sandbox가 같은 장애 재현 |
| 분리 가능성만 코드로 확인(경계 강제) | **채택**. 이미 `ModuleBoundaryTest`로 강제 |

## 결과와 한계

- 5단계의 "독립 결제 서비스": 미생성으로 잔존
- 문서와 README 표기: "부분", 이유는 이 결정 참조
- 한계: 단일 팀, 단일 DB, 현재 부하 기준 판단
- 결제 전용 부하 증가: `가정`(단일 팀, 단일 DB, 현재 부하 기준, 재검토 조건 1)
- 결합 계수 범위: `import`와 SQL 문자열 검색
  - 미포함: 리플렉션과 설정 문자열 경유 결합
- 타 모듈의 결제 테이블 직접 읽기: 검색상 0곳
  - 검색 한계: 테이블 이름 문자열 일치, 동적 조립 SQL 미포함
- 성능 비용(프로세스 내외 결제 호출 지연 차): `가정`(측정 0건, 재검토 조건 1 선행)

## 실패 경로와 되돌리기

- 코드 변경: 0건, 되돌릴 대상 부재
- 분리 결정 시 선행 작업 1: order 5개 클래스와 application 16개 클래스를 서비스 호출로 변경
- 분리 결정 시 선행 작업 2: 결제 테이블 외부 읽기 0곳 재검색

## 후속

- 재검토 조건 1: 결제 경로 지연 또는 장애의 주문 처리량 제한 측정
- 재검토 조건 2: 결제 전용 독립 배포와 확장 요구
- 재검토 조건 3: 결제 DB 분리 규제 또는 보안 요구
- 재검토 선행: 타 모듈의 결제 테이블 직접 접근 0곳 재계수
