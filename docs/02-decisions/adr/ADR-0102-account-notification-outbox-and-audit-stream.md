# ADR-0102: 알림 outbox와 감사 스트림

- 상태: Accepted(사용자 승인 전 에이전트 제안; 승인 여부는 확인하지 못함)
- 날짜: 2026-11-27
- 관련 결정: [ADR-0067](ADR-0067-event-log-kafka-relay.md)(예약 이벤트 로그), [ADR-0099](ADR-0099-location-call-bulkhead-opt-in.md)(옵트인 기본값 규칙), D-181
- 근거: [EXP-113](../../03-experiments/EXP-113-account-notification-delivery-and-audit-stream.md), 이슈 [#718](https://github.com/Neo1228/ATLAS/issues/718)

## 문제

- 범위 3건: 인증 메일 발송 경로, SMTP timeout, 운영자 조치 감사 로그
- 인증 메일 기본값: 계정 transaction과 같은 transaction의 알림 outbox
- rollback 경로: DB 연결 반환 뒤 요청 스레드 직접 전송
- 감사 로그: 트리거로 모으는 추가 전용 로그
- 현행 발송: 계정 transaction 커밋 뒤 `afterCommit` 콜백, 요청 스레드가 SMTP 전송
- 발송 대상: 이메일 확인, 비밀번호 재설정 메일
- 현행 실패 처리: WARN 한 줄, 재시도 0건
- JavaMail timeout: 설정 0건, SMTP 정지 시 무기한 대기
- 평문 토큰: 메모리에만 보관, 전송 실패 시 같은 메일 재생성 불가
- 측정(EXP-113) 확인 결과
  - 커밋 직후 `kill -9`: 커밋된 메일 30/30 유실
  - SMTP 오류 30초: 요청 메일 60/60 유실, 재시도 0건
  - SMTP 정지: 메일 요청 10건이 Hikari 연결 10개 전부 점유
    - 원인: Spring `afterCommit`이 연결 반환 전에 실행
    - 파급: 무관한 `GET /api/products`까지 10/10 503

## 결정

1. **기본값: 알림 outbox**
   - 플래그: `atlas.account.notification.outbox.enabled` 기본 `true`
   - 쓰기: 요청 transaction이 `account_notification_outbox`(V9)에 (계정, 목적) 행만 기록
   - 전송: 전용 scheduler 스레드 worker가 행을 하나씩 claim, 토큰 발급 뒤 전송
   - 실패: 지수 backoff(5초부터 두 배, 상한 5분), 10회 뒤 `FAILED` 잔존
   - 중복 억제: 같은 (계정, 목적) 재요청은 대기 행 하나로 합침
   - 지표: `atlas.account.notification.*`
   - 채택 규칙(측정 전 고정): 직접 전송(A1b)의 유실(H19, H20) 확인 시 outbox 기본
   - A1b 결과: C1 60/60, C3 60/60 유실
2. **rollback 경로와 SMTP timeout**
   - 플래그 `false`: rollback 스위치
   - 동작: `TransactionTemplate.execute` 종료와 DB 연결 반환 뒤 같은 요청 스레드에서 전송
   - 실패: WARN 한 줄, 풀 고갈 0건, 유실 잔존
   - JavaMail 연결, 읽기, 쓰기 timeout 5초(`spring.mail.properties`): 두 경로 공통 기본값
3. **토큰 저장**
   - outbox 열: 토큰, 토큰 해시, 암호문, 수신 주소 0개(참조 방식)
   - worker: 전송 직전 토큰 발급, 해시만 `account_action_token`에 기록
   - 암호화 저장 비용: 키 관리 추가
     - 위험: DB 사본 + 키 유출 시 살아 있는 재설정 링크 복원
   - 참조 방식 비용: 응답 유실 뒤 재전송 시 앞 메일 토큰 무효
     - 수용 근거: 사용자 재요청 때와 같은 동작
4. **쓰지 않는 조합**: `@TransactionalEventListener(AFTER_COMMIT)` + `@Async`
5. **통합 감사, 도메인 이벤트 로그(항상 켜짐)**
   - `domain_audit_event`(V9, 추가 전용): 운영자 조치 6개 테이블 기록
     - 방식: `AFTER INSERT` 트리거가 같은 transaction에서 행 하나씩 기록
   - 제외 대상: 원장 분개, 재고 조정, 재고 이동
   - 열: 행위자, 집계(대상), 이벤트 종류, `tx_id`
   - `payload` 제외: 자유 문자열 `reason`, 멱등 키, 요청 해시
   - 상세: 아래 감사·분석 스트림 절

## 근거 (EXP-113)

| 칸 | A0 현행 | A1 timeout | A1b timeout + 연결 반환 뒤 전송 | A2 outbox | A3 AFTER_COMMIT + @Async |
|---|---|---|---|---|---|
| C1 커밋 직후 종료, 유실/커밋 | 30/30 | 30/30 | 60/60 | 0/60 | 60/60 |
| C2 SMTP 정지, 무관 탐침 성공(3 run 합) | 0/30 | 18/30 | 30/30 | 30/30 | 30/30 |
| C2 가입 503(3 run 합) | 114 | 114 | 0 | 0 | 0 |
| C2 SMTP에 묶인 스레드(10초 시점) | Tomcat 10 | 0(5초에 풀림) | Tomcat 8 | worker 1 | 새 스레드 48 |
| C3 SMTP 오류 뒤 전달 | 0/60 | 0/60 | 0/60 | 60/60(복구 뒤 ≤ 7.2초) | 0/60 |
| C4 정상, 요청 p95 중앙값 | 114.3 ms | 101.9 ms | 59.2 ms | 76.2 ms | 112.6 ms |
| C4 전달 p95 중앙값 | 108.9 ms | 100.4 ms | 57.2 ms | 2405.9 ms | 130.4 ms |
| C5 응답 유실 뒤 종료, 중복 | - | - | - | run마다 1(최신 토큰만 유효) | - |

- 조건: n = 3 run, 단일 호스트, 잠금 아래
- 환경: PostgreSQL 18.6, 가짜 SMTP
- 시간 값: 맥락용, 결론은 건수 기준

## 대안과 기각 사유

- A0 현행 유지
  - 커밋 직후 종료, SMTP 오류에서 메일 유실
  - SMTP 정지가 DB connection pool을 고갈, 무관 API까지 503(EXP-113 C1, C2, C3)
- A1 timeout만
  - 무한 대기 종료, 전송 동안 DB 연결 점유
  - SMTP 정지 동안 풀 고갈 지속, 유실 그대로
- A3 Spring 내부 이벤트
  - 요청 지연 감소, 이벤트가 메모리에만 있어 프로세스 종료 시 유실
  - 재시도 0건, 실행기 설정 부재 시 전송마다 새 스레드 생성(EXP-113 C2 스레드 덤프)
- 암호화 payload outbox: 결정 3번 참조
- 외부 메일 큐, 브로커: 인프라 추가, 이번 측정에서 필요 확인 0건
- outbox 옵트인 + 직접 전송 기본(이 PR의 이전 안)
  - 직접 전송: 풀 고갈 해결(C2 503 0건)
  - 유실: 커밋 직후 종료와 SMTP 오류에서 120/120
  - 기본 변경 판단: outbox 비용(전달 p95 약 2.4초) < 유실
  - outbox 중복 비용: 응답 유실 뒤 종료 시 1통
  - 측정 0건: 다중 인스턴스 worker 경합, 실제 메일 제공자 지연

## 감사·분석 스트림 (리뷰 3.3)

- 요구 출처: 2026-11-27 사용자 지시 "감사 도메인 이벤트 로그는 필요해 도입해도 괜찮아"
  - 등급: ✓ 확정(사용자 승인)
- 저장소 문서: 교차 조회 요구 0건(EXP-113 H11)
- 확정 범위: 도입 자체는 위 지시로 확정
- 가정 범위: 대상 범위, 트리거 방식, payload 제외 열, 색인
  - 등급: ✓ 결정(가정), 재검토 조건 준수
- 원장 제외: `settlement_journal`은 V7로 이미 추가 전용, 돈의 정본
  - 질문 범위: 운영자별 조치, 대상별 조치 이력 — 분개 행 불필요
  - 판단: 두 번째 사본 0건
  - 지급 분개 조회: `payout` 집계 ID로 원장 검색
- 재고 제외: 판매자 재고 조정 쓰기(`CapacityAdjustmentRepository.record`의 SQL) 트리거 비용
  - c = 1: p99 +44.8%, p50 +48.7%
  - c = 8: p99 +136.3%
  - `(tx_id)` 색인 제외 시: c = 1 p50 +49.0%
  - 사전 등록 임계(p50 ≤ +25%, +0.3 ms, p99 ≤ +25%): 초과(EXP-113 H21)
  - 판단: `inventory_capacity_adjustment`, `inventory_transfer`는 원본 테이블 조회
  - 나머지 6개: 운영자 예외 조치, 요청 경로 쓰기 0건
    - 근거: 같은 함수의 행당 비용 동일, 드문 쓰기
- 방식: 원본 테이블의 `AFTER INSERT` 트리거(`record_domain_audit_event`)
  - 장점: 쓰기 코드 무수정, 새 쓰기 경로 누락 0건
  - 장점: 원본 쓰기 롤백 시 로그 0건
  - 기각(앱 코드 기록): 쓰기 경로마다 수정과 모듈 공용 기록기
  - 기각(`order_inventory_event` 재사용): 예약 workflow 전용 열 구조
  - 기각(CDC, Kafka): 인프라 추가
  - consumer 연결: `tx_id` + ADR-0067의 xmin 안전 cursor, consumer는 이번 범위 밖
- 한계
  - `actor` 열: 원본에 행위자가 있는 행만 채움
  - 원본 UPDATE, DELETE 가드: 일부 테이블 0건(후속 [#720](https://github.com/Neo1228/ATLAS/issues/720))
  - 원본 변경 시: 로그는 처음 값 유지
  - V11([ADR-0105](ADR-0105-audit-table-append-only-guards.md))부터: 원본 6개 모두 UPDATE, DELETE, TRUNCATE 거절
  - 로그 INSERT 실패: 원본 쓰기도 실패
- 근거 수치: EXP-113 H14~H18, H21

## 롤백

- SMTP timeout: `ATLAS_SMTP_*_TIMEOUT_MS` 값 변경
  - 무한 대기 복귀: 권장 0건
- 연결 반환 뒤 전송: rollback 경로 코드라 유지, 데이터 변화 0건
- outbox: `ATLAS_ACCOUNT_NOTIFICATION_OUTBOX_ENABLED=false` + 재시작
  - 결과: 연결 반환 뒤 직접 전송 복귀, 잔여 행은 미발송 상태로 잔존
  - 이 경로의 유실: 종료, SMTP 오류
  - 테이블: 유지
  - `flyway_schema_history` V9 행 삭제: 금지 — 감사 로그 포함, 다음 기동에서 V9 재실행 실패
- 감사 로그 트리거 중지: `DROP TRIGGER <table>_audit ON <table>;` 6개
  - 전부 제거: `DROP TABLE domain_audit_event; DROP FUNCTION record_domain_audit_event(); DROP FUNCTION reject_domain_audit_event_mutation();`
  - 원본 테이블: 그대로
- V9 독립성: V8(#717) 의존 0건 — 새 테이블 2개와 새 트리거, 적용 순서 무관
  - 병합 순서: V8 뒤 — Flyway 순서 검증

## 재검토 조건

- 알림: `atlas.account.notification.failed > 0` 지속 시 SMTP 제공자, backoff 상한 재검토
- 알림: worker 재시작 뒤 중복 메일 문의 발생 시 폴링 주기, worker 병렬도 우선 검토
- 알림: `atlas.account.notification.delivery.delay` p95가 사용자 흐름 한도 초과 시 플래그 `false`
  - 플래그 해제: 유실 수용 결정이므로 기록
- 알림: SMS, 푸시 채널 추가 시 outbox 채널 열 또는 채널별 테이블 결정
- 감사: 로그 행 하루 100만 건 초과 또는 표 크기 10 GB 초과 시 월 단위 분할과 보존 기간 결정
- 감사: 외부 감사, 분석 consumer 발생 시(리뷰 T3) `tx_id` cursor consumer 또는 Kafka relay(ADR-0067) 확장
- 감사: 새 감사 테이블 시 `record_domain_audit_event` 매핑 추가, 시험 대상 목록 수정
- 감사: 요청마다 쓰는 테이블(재고 조정 등) 편입 시 H21 방식으로 쓰기 비용 재측정
  - 조건: 임계 안일 때만 편입

## 검증 상태

- 측정: EXP-113 n=3, 커밋 직후 30/30 유실, SMTP 오류 60/60 유실, outbox 0/60
- 계산: C2 503 114→0, C3 복구 뒤 ≤7.2초, 재고 trigger c=1 p99 +44.8%와 c=8 +136.3%
- 가정: 시간 값은 맥락, 결론은 건수, 재고 조정은 원본 테이블 조회
- 설계상 제외: 다중 인스턴스 worker 경합, 실제 메일 제공자 지연, 감사 consumer
- 운영 게이트: 사용자 승인 확인, 재검토 조건 지표
- 추가 검증: [#718](https://github.com/Neo1228/ATLAS/issues/718), [#720](https://github.com/Neo1228/ATLAS/issues/720), EXP-113
