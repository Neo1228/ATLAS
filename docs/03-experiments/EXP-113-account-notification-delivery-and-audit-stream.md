# EXP-113: 인증 메일 유실·스레드 점유와 감사 스트림 판정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `0.116 TPS assumed`, VU `VU 미해당: signup counts`, S/P `P2/S1`

- 상태: ✓ 완료
  - 환경: PostgreSQL 18.6 / 단일 호스트 / 가짜 SMTP / n = 3(칸·안마다) / 잠금 아래
  - 가설·반증 조건: 첫 측정 전 커밋(`6e0c87dd`)으로 고정
  - 측정 전 커밋: 정정 1건, 사후 안 A1b, 사용자 지시 감사 로그 가설, A1b 유실 칸·재고 트리거 비용 가설(`428c8d4f`)
  - 반증된 가설: H4, H5, H6(C2)
  - 반증된 가설: H8, H21
  - 결정: outbox 기본 켜짐, 감사 로그 대상은 운영자 조치 6개
- 날짜: 2026-11-27
- 관련: [#718](https://github.com/Neo1228/ATLAS/issues/718), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), ADR-0102, D-181

## 문제 한 문장

- 계정 transaction 커밋 뒤 요청 스레드에서 SMTP 전송
- 전송 실패는 WARN 한 줄로 삼킴, 재시도, 지표, 영속 기록 0
- 커밋 직후 프로세스 사망 또는 SMTP 오류 시 메일 유실
- SMTP 정지 시 timeout 부재, 요청 스레드(최대 40개) 무기한 점유

## 코드 읽기 (측정 전, `origin/main` d2c8395f)

- `AccountServiceImpl.registerBuyer`, `requestPasswordReset`, `requestEmailVerification`: `TransactionTemplate` 안에서 토큰 생성
- `account_action_token`: SHA-256 해시만 저장
- 전송 등록: `sendAfterCommit` → `TransactionSynchronization.afterCommit`
- 전송 실행: 요청 스레드 동기, `RuntimeException`은 WARN 한 줄로 종료
- WARN 문구: `"Account email delivery failed; user can request a replacement token"`
- 재시도, 지표, 영속 기록: 0건
- 평문 토큰: 메모리와 메일 본문에 한정
- 전송 실패 시 DB에는 해시만 잔존, 같은 메일 재생성 수단 0
- 복구 수단: 사용자 재요청(`POST /api/auth/email-verification/request`, `POST /api/auth/password-reset/request`)뿐
- `application.yml`, `compose.yaml`: `spring.mail.properties` 0건
- JavaMail `mail.smtp.connectiontimeout`, `mail.smtp.timeout`, `mail.smtp.writetimeout` 기본값: 무한
- 기본값 미설정 시 소켓 timeout 미적용
- 현재 SMTP 정지: 요청 스레드 무기한 점유 가능(측정 대상)
- Tomcat `server.tomcat.threads.max`: 40
- 가입·재설정 요청 40개가 SMTP에 묶이면 다른 HTTP 요청 처리 스레드 0(측정 대상)
- 내부 이벤트(`ApplicationEventPublisher`, `@TransactionalEventListener`, `@Async`, `@EnableAsync`) 사용처: 운영 코드 0곳
- 기존 DB 큐 패턴: `paypal_webhook_retry`(임대, 재예약, 완료)
- 기존 DB 큐 패턴: `settlement_payout_dispatch_outbox`, `payment_recovery_job`
- worker 위치: `atlas-application/service`, 전용 scheduler: `SchedulingConfiguration`

## 비교할 안

| 안 | 내용 | 바뀌는 것 |
|---|---|---|
| A0 | 현행: 커밋 뒤 요청 스레드 동기 전송, 실패 삼킴, timeout 0 | 변경 0건 |
| A1 | A0 + JavaMail 연결, 읽기, 쓰기 timeout 5초 | 설정만 |
| A2 | outbox 행 기록, worker 전송, 재시도, 병합, 결과 지표 | 테이블 1개(V9), worker 1개, 플래그 |
| A3 | `@TransactionalEventListener(AFTER_COMMIT)` + `@Async`(Spring Boot 기본 실행기) | 이벤트, 리스너, `@EnableAsync` |

- 전제: 평문 토큰 저장 금지
- 후보 (가): 참조만 저장, worker가 전송 직전 토큰 발급
- 후보 (나): 요청 transaction 토큰을 대칭키로 암호화해 저장
- (가) 장점: DB에 살아 있는 자격 증명 0
- (나) 위험: 키 관리 부담, 키 유출 시 DB 사본에서 재설정 링크 복원
- (가) 비용: 전송 후 완료 기록 전 사망 시 재전송이 새 토큰 발급, 앞 메일 링크 무효(사용자 재요청과 같은 동작)
- 비용 측정: C5

- A3 패치·측정 구동기: 저장소 미게시(실험 전용)
- 결과 기록 위치: `삭제한 파일의 내용` 절

## 측정 방법 (사전 등록)

- jar: bootJar 1개(A0~A2는 설정 선택, A3는 실험 패치 추가)
- DB: PostgreSQL 18.6 컨테이너(라벨 `atlasexp=notify`)
- 런타임: JDK 25, 결제 provider 비활성
- SMTP: Python 가짜 서버, 모드 전환
- 모드 `ok`: 즉시 250, `slow`: 응답마다 1초 지연
- 모드 `hang`: 연결 수락·인사말 미전송, `err`: MAIL FROM에 451
- 모드 `acklost`: DATA 본문 기록 뒤 250 미전송
- `ok` 전환 시 묶인 연결 종료(서버 재시작과 동일)
- 수신 기록: 수신자, 시각, 토큰
- 인증 시도 제한: 출처 한도 상향으로 측정 방해 제거
- 시간 측정: 호스트 잠금(`measure-lock.sh`) 안에서만, run마다 잠금 상태(load1, 다른 라벨 컨테이너) 기록
- 오염 판정: load1 > 12 또는 다른 라벨 스택 존재 시 본표 제외
- 결론 기준: 건수, 시간은 맥락용

| 칸 | 조건 | run당 요청 | 지표 |
|---|---|---|---|
| C1 커밋 직후 종료 | SMTP `hang`, 가입 20건 동시, 커밋 확인 뒤 `kill -9`, `ok` 재기동, A0/A1/A3 60초, A2 120초 | 20 | 유실 건수(커밋 계정 중 메일 0통) |
| C2 SMTP 정지 | SMTP `hang`, 가입 48건 동시, 3초 뒤 5초 timeout 탐침 10번, 10초 뒤 스레드 덤프 | 48 | 요청 지연 p50/p95, timeout 수, 탐침 성공 수, SMTP 점유 Tomcat·실행기 스레드 수 |
| C3 SMTP 오류와 복구 | SMTP `err` 상태에서 가입 20건(c = 4), 30초 유지 뒤 `ok`, 180초 대기 | 20 | 복구 후 전달 건수, 복구 시각부터 전달까지 시간, 실패 지표 |
| C4 정상 | SMTP `ok`, 가입 50건(c = 4), 받은 토큰으로 `POST /api/auth/verify-email` | 50 | 요청 지연 p50/p95, 전달 시간 p50/p95, 중복 수, 토큰 확인 성공 수 |
| C5 응답 유실 후 종료(A2) | SMTP `acklost`. 가입 5건, 첫 메일이 기록되면 `kill -9`, `ok`로 재기동 120초 | 5 | 수신자별 메일 수(중복), 최신 토큰 확인 성공, 앞 토큰 거절 |
| C6 SMTP 지연 | SMTP `slow`, 가입 20건(c = 4) | 20 | 요청 지연 p50/p95, 전달 건수 |

- 반복: 칸·안마다 n = 3 run(C5는 A2만 n = 3)
- 안 순서: 칸마다 고정(A0, A1, A2, A3)

- 감사·행동 기록 테이블 전수 조사(3.3): 열, 불변 보호
- 조사 대상: 쓰는 곳, 읽는 곳, 색인
- 요구 출처 탐색: 요구사항, ADR, 운영 문서, 컨트롤러
- 탐색 대상: 여러 테이블을 가로지르는 감사 질의 요구
- 요구 존재 시: 현재 테이블 질의 가능성·비용 측정
- 요구 부재 시: 미구현, 재검토 조건만 기록

## 가설과 반증 조건 (측정 실행 전 등록)

| # | 가설 | 반증 조건 | 지표 |
|---|---|---|---|
| H1 | C1에서 A0·A1은 SMTP에 묶인 커밋 메일 전부 유실(유실률 100%) | 3 run 합계에서 묶인 메일 1통이라도 재기동 뒤 전달 | 유실 건수/커밋 건수 |
| H2 | C1에서 A3도 유실(run마다 유실 ≥ 1, 기대 100%) | 어느 run이든 유실 0 | 유실 건수 |
| H3 | C1에서 A2는 잃지 않는다(60건 중 유실 0), 마지막 전달은 재기동 후 120초 안 | 유실 ≥ 1, 또는 120초 초과 | 유실 건수, 재기동→마지막 전달 시간 |
| H4 | C2 A0: Tomcat 40개 점유, 탐침 ≤ 2/10(5초), timeout ≥ 40건 | 탐침 성공 ≥ 5번 또는 timeout < 20건 | 탐침 성공 수, timeout 수, 점유 스레드 수 |
| H5 | C2에서 A1: p50 4.5~8초(읽기 timeout 5초), 탐침 ≥ 8/10, 복구 뒤 전달 0 | p50 < 4.5초 또는 > 8초, 탐침 성공 < 8, 전달 ≥ 1 | p50, 탐침, 전달 수 |
| H6 | C2·C6에서 A2 요청 p95 ≤ C4 A0 p95 2배, 300 ms 이하(SMTP 요청 경로 제외) | 둘 중 하나라도 초과 | p95 |
| H7 | C3에서 A0/A1/A3: 복구 뒤 전달 0. A2: 60건 전달, 복구→마지막 ≤ 90초 | A0/A1/A3 전달 ≥ 1, A2 < 60, 90초 초과, 실패 지표 0 | 전달 수, 시간, 지표 |
| H8 | C4에서 A2의 중복은 0이고 전달 시간 p95 ≤ 2초(폴링 1초), 토큰 확인 150/150 성공 | 중복 ≥ 1, p95 > 2초, 확인 실패 ≥ 1 | 중복, p95, 확인 수 |
| H9 | C5에서 A2는 응답 유실 run마다 중복 최대 1건, 최신 토큰 확인 성공·앞 토큰 거절 | run당 중복 > 1, 최신 토큰 거절, 앞 토큰 성공 | 중복 수, 확인 결과 |
| H10 | A2의 outbox 행에 토큰, 토큰 해시, 이메일 0건 | outbox 열에 그중 하나라도 1건 이상 | 스키마 |
| H11 | 교차 감사 질의 요구 0건 / 최근접 질문(행위자별 조치)은 현재 UNION ALL로 충족 | 그런 요구 1건 이상, 현재 테이블로 답 불가(행위자/시각/대상 열 부재) | 조사 결과 |

- A1: H5 성립 시 기본값 채택(무한 대기를 유한으로 바꾸는 안전 기본값)
- A2: H3, H7, H8 성립 시 옵트인 플래그, 기본값 전환은 운영 문서 조건
- A3: H2 성립 시 기각
- 감사 스트림: H11 성립 시 미구현

## 사전 등록 정정 (측정 구동기 시운전 뒤, 본 측정 전)

- 시운전(run 1회씩, 잠금 밖, 본표 제외)으로 구동기 확인 뒤 수정
- 가설·반증 조건: 변경 0

- 대기 시간: 재시도 경로 없는 A0/A1/A3는 복구·재기동 뒤 C1 30초, C2 20초, C3 30초
- A2 대기: C1 120초, C2·C3 180초 또는 전량 도착까지
- A2 임대 30초: C1 포함 모든 칸 동일(한 프로세스로 칸 연속 실행)
- 정상·지연 칸: 임대 종료 전 전송 완료, 결과 영향 0
- C5: 재기동 뒤 수신자 5명 도착에도 미종료
- 응답 유실 메일 재전송(임대 만료 뒤)까지 최대 120초 대기
- 근거: 시운전에서 임대 만료 전 종료로 중복 미집계
- C6: 첫 요청부터 최소 10초 또는 요청 종료까지를 window으로 설정
- window 안 전달 수 집계 뒤 SMTP `ok` 전환, 남은 전달 집계

## 사후 추가 안 A1b (시운전에서 본 현상, A1b 측정 전 등록)

- 시운전 C2(A0, n = 1, 잠금 밖): 가입 48건 중 커밋 10건, 나머지 38건·탐침 10건 모두 503
- SMTP에 묶인 스레드: Tomcat 스레드 10개
- Spring `afterCommit` 콜백: transaction 자원 정리(연결 반환) 전 실행
- 추정: 현행 경로는 SMTP 대기 동안 Hikari 연결(풀 10개) 점유
- 조치: 사전 등록 밖 안 A1b 추가, 결과는 별도 표

- A1b: A1 + `TransactionTemplate.execute` 종료(연결 반환) 뒤 같은 요청 스레드에서 전송
- 순서, 스레드, 실패 처리: A1과 동일
- H12: C2에서 A1b 탐침 성공 ≥ 8/10, 가입 응답 503 = 0
- 반증: 탐침 성공 < 8 또는 503 ≥ 1
- H13: C4에서 A1b 요청 p95 ≤ A1의 1.5배(전송 위치만 변경)
- 반증: 초과
- 측정: C4, C6, C2를 n = 3, 같은 잠금 조건

## 사용자 지시 추가: 통합 감사 로그 (측정 전 등록)

- 2026-11-27 측정 중 사용자 지시: "감사 도메인 이벤트 로그는 필요해 도입해도 괜찮다"
- H11(요구 문서 0건): 저장소 문서 기준 판정, 이 지시가 그 요구
- 조치: 미구현 결정 대신 아래 설계 구현·측정

- 설계 D1: 추가 전용 테이블 `domain_audit_event`(V9 포함)
- 열: `event_id`(uuidv7), `tx_id`(`pg_current_xact_id()`, ADR-0067과 같은 xmin 안전 cursor용)
- 열: `occurred_at`, `source_table`, `source_id`
- 열: `event_type`, `aggregate_type`, `aggregate_id`
- 열: `actor`(없으면 NULL), `payload`(원본 행 jsonb에서 자유 문자열 `reason`, `idempotency_key`, `request_facts_sha256` 제외)
- 쓰기: 원본 테이블 `AFTER INSERT` 행 트리거, 같은 transaction(쓰기 코드 수정 0, 이후 쓰기 경로 포함)
- UPDATE, DELETE, TRUNCATE: 거절
- 색인: `(actor, occurred_at DESC)`(actor 존재 행), `(aggregate_type, aggregate_id, occurred_at)`, `(tx_id)`
- 대상 9개, 운영자 조치 6개: `account_suspension_action`, `payment_recovery_operator_action`
- 운영자 조치 6개: `paypal_webhook_retry_operator_audit`, `seller_payout_profile_action`
- 운영자 조치 6개: `settlement_payout_operator_action`, `paypal_balance_report_disposition`
- 재고 감사 2개: `inventory_capacity_adjustment`, `inventory_transfer`
- 돈 도메인 이벤트 1개: `settlement_journal`(capture, checkout capture, 환불, 지급 분개)
- 대안 (가): 서비스마다 앱 코드 기록(9곳 수정, 새 쓰기 경로 누락 가능, 모듈 간 공용 기록기 필요)
- 대안 (나): 기존 `order_inventory_event` 재사용(예약 workflow 전용 열 구조)
- 대안 (다): CDC, Kafka(인프라 추가)
- 트리거 선택 이유: 원자성·누락 방지, 비용은 원본 INSERT마다 행 1개 추가

| # | 가설 | 반증 조건 | 지표 |
|---|---|---|---|
| H14 | 대상 9개 INSERT마다 로그 1행, 같은 transaction. 롤백 시 0행, 행위자 기록 | 테이블 하나라도 0개/2개 이상, 롤백 뒤 로그 행 존재, 행위자 누락 | 시험 |
| H15 | 로그의 UPDATE, DELETE, TRUNCATE 거절 | 하나라도 성공 | SQLSTATE |
| H16 | 트리거 추가 시간 p50 ≤ 0.3 ms(`settlement_journal`, pgbench c = 1, 10초, n = 3) | 중앙값 차이 > 0.3 ms | pgbench 지연 |
| H17 | 행위자별 조치 질의(최근 100건): 20만 행/테이블, 통합 로그가 10배 이상 빠름 | 10배 미만 | 실행 시간 중앙값 |
| H18 | 로그 `payload`에 `reason`, `idempotency_key`, `request_facts_sha256`, 이메일 열 0건 | 하나라도 존재 | 시험 |

## 추가 등록: A1b 유실 칸·트리거 비용 (2026-11-27)

- A1b 측정 범위: C2, C4, C6, H16은 대상에서 뺀 `settlement_journal`로 측정
- 조치: 기본 경로 선택 전 두 항목 보충

- A1b C1/C3: 위 C1/C3 절차대로, 최종 코드 bootJar(outbox 꺼짐), n = 3
- 트리거 비용 대상: `inventory_capacity_adjustment`
- 선정 이유: 대상 8개 중 판매자 재고 조정 API(입고, 차감)가 SKU마다 호출하는 쓰기 경로
- 나머지 6개: 운영자 예외 조치, `inventory_transfer`는 위치 간 이동이라 호출 빈도가 이보다 낮은 편으로 판단(운영 빈도 자료 미확보)
- 측정 SQL: 실제 `CapacityAdjustmentRepository.record`(`inventory_pool` UPDATE + 조정 행 INSERT 1문장)를 V9 스키마에 그대로 실행
- 트리거 토글: `ALTER TABLE ... DISABLE/ENABLE TRIGGER inventory_capacity_adjustment_audit`로 무·유 교대
- 조건: pgbench 10초, c = 1·8, 칸마다 n = 3
- 제외: 클라이언트별 다른 SKU 행, 행 잠금 경합
- run 전 `CHECKPOINT`
- advisory lock 2개: 양쪽 동일하여 제외(비율 보수적 상향 방향)
- WAL: run 앞뒤 `pg_current_wal_lsn()` 차이를 처리 건수로 나눈 값

| # | 가설 | 반증 조건 | 지표 |
|---|---|---|---|
| H19 | C1에서 A1b는 커밋 메일 전부 유실(전송 기록 없이 메모리만) | 3 run 합계에서 커밋 메일 1통이라도 재기동 뒤 전달 | 유실/커밋 |
| H20 | C3에서 A1b는 오류 중 요청 메일 복구 뒤 전달 0 | 전달 ≥ 1 | 전달 수 |
| H21 | 트리거 추가 시간: c = 1·8 모두 p50 ≤ +25%/+0.3 ms, p99 ≤ +25% | 칸 하나라도 셋 중 하나 초과 | pgbench 지연, WAL 바이트/건(맥락) |

- 채택 규칙(측정 전 고정): H19 또는 H20 성립(A1b 유실 잔존) 시 outbox(A2) 기본값 전환, 플래그는 rollback 스위치
- 둘 다 반증 시: A1b 기본값 유지
- H21 반증 시: `domain_audit_event`의 `(tx_id)` 색인(소비자 cursor 0) 제거 후 동일 절차 재측정
- 재측정도 반증 시: 재고 2개 테이블 대상 제외

## 용량 가정

- 프로필: `P2` / `S1` 등록; 실제 조건은 단일 호스트 PostgreSQL 18.6 컨테이너, 가짜 SMTP, 칸 / 안마다 n=3, 가입 20 / 48 / 50건, c=4
- 실측: C2 A2 요청 p95 388~473 ms / SMTP 점유 worker 1개; C4 A1b 요청 p95 59.2 ms, A2 전달 p95 2.37~2.43초; A2 재기동→마지막 전달 23.3초
- 산정: `전달 p95 = queue_wait p95 + SMTP p95`; SMTP 즉시 250 조건에서 폴링 1초 / 전달 p95 2.37~2.43초 → 대기 우세, worker claim 크기 미기재로 drain 초 산출 불가
- 시나리오: `S1` 0.116 TPS 대비 알림 발생률 / 감사 쓰기 비중 `설계상 제외` → `S1` 처리량 주장 미해당; 수치는 경로별 지연 / 유실 측정
- 신뢰도: 측정(경로 / 유실 / 지연, n=3); 누락 가정: 지속 부하, worker claim 크기, 다중 인스턴스, 실제 SMTP 지연
- 상세: [capacity-claim-register](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 한계 (실행 전에 알고 있는 것)

- 단일 호스트, Colima VM, Apple Silicon, 가짜 SMTP
- 실제 메일 제공자 지연·오류 분포: 범위 밖
- C1 "커밋 직후 종료": SMTP 정지 중 `kill -9`로 재현
- 커밋·전송 사이 수 ms window의 정밀 조준 없이 같은 상태(커밋됨, 전송 전)를 재현
- A2 임대 시간: C1만 실험값 30초, 운영 기본값은 더 긴 값
- C1 전달 시간: 임대 값에 비례

## 결과

- 측정 시각: 2026-11-27 12:16~12:54, 잠금 `notify` 아래 안마다 재획득
- run별 load1: 2.96~10.08(전부 ≤ 12)
- 다른 에이전트 라벨 컨테이너 `eps-pg` 1개 상시 존재, 표본 CPU 0.00%
- 사전 등록 규칙 문자 그대로는 "다른 라벨 스택 존재"라 모든 run이 오염 후보
- 결론: 유실, 중복, 전달, 탐침 성공
- 결론: 503 건수, 시간 값은 맥락용
- 시운전 run(n = 1): 표 제외
- jar: A1·A2는 커밋 2ece01e5(전송 `afterCommit` 내부), A1b는 fcc6c55f(연결 반환 뒤 전송)

### C1 커밋 직후 종료 (H1·H2·H3)

- A0·A1: SMTP 정지 요청 10개가 Hikari 연결 10개 전부 점유
- 결과: 나머지 가입 10개는 커밋 전 503(커밋 10건)
- 커밋된 메일: 전부 유실

| 안 | run | 커밋 | 종료 시 SMTP 연결 | 재기동 뒤 전달 | 유실 | 중복 | 재기동→마지막 전달 s |
|---|---|---|---|---|---|---|---|
| A0 | 1 | 10 | 10 | 0 | 10 | 0 | - |
| A0 | 2 | 10 | 10 | 0 | 10 | 0 | - |
| A0 | 3 | 10 | 10 | 0 | 10 | 0 | - |
| A0 | 합 | 30 | | 0 | 30 | 0 | |
| A1 | 1 | 10 | 10 | 0 | 10 | 0 | - |
| A1 | 2 | 10 | 10 | 0 | 10 | 0 | - |
| A1 | 3 | 10 | 10 | 0 | 10 | 0 | - |
| A1 | 합 | 30 | | 0 | 30 | 0 | |
| A2 | 1 | 20 | 1 | 20 | 0 | 0 | 23.1 |
| A2 | 2 | 20 | 1 | 20 | 0 | 0 | 23.2 |
| A2 | 3 | 20 | 1 | 20 | 0 | 0 | 23.3 |
| A2 | 합 | 60 | | 60 | 0 | 0 | |
| A3 | 1 | 20 | 20 | 0 | 20 | 0 | - |
| A3 | 2 | 20 | 20 | 0 | 20 | 0 | - |
| A3 | 3 | 20 | 20 | 0 | 20 | 0 | - |
| A3 | 합 | 60 | | 0 | 60 | 0 | |

### C2 SMTP 정지 (H4·H5·H6, H12)

- 조건: 가입 48건 동시(Tomcat 40 초과), 클라이언트 timeout 30초

| 안 | run | 상태 | p50 ms | p95 ms | timeout | 탐침 성공/10 | 탐침 상태 | SMTP 대기 스레드(10초) | 커밋 | 복구 뒤 전달 |
|---|---|---|---|---|---|---|---|---|---|---|
| A0 | 1 | timeout: 10, 503: 38 | 785.6 | 30002.3 | 10 | 0 | 503: 10 | http-nio-127.0.0.1-48180-exec: 10 | 10 | 0 |
| A0 | 2 | timeout: 10, 503: 38 | 742.9 | 30003.5 | 10 | 0 | 503: 10 | http-nio-127.0.0.1-48180-exec: 10 | 10 | 0 |
| A0 | 3 | timeout: 10, 503: 38 | 770.1 | 30003.5 | 10 | 0 | 503: 10 | http-nio-127.0.0.1-48180-exec: 10 | 10 | 0 |
| A1 | 1 | 202: 10, 503: 38 | 804.8 | 5306.9 | 0 | 6 | 200: 6, 503: 4 | 0 | 10 | 0 |
| A1 | 2 | 202: 10, 503: 38 | 763.6 | 5246.0 | 0 | 6 | 200: 6, 503: 4 | 0 | 10 | 0 |
| A1 | 3 | 202: 10, 503: 38 | 833.1 | 5311.6 | 0 | 6 | 200: 6, 503: 4 | 0 | 10 | 0 |
| A1b | 1 | 202: 48 | 5325.5 | 10391.6 | 0 | 10 | 200: 10 | http-nio-127.0.0.1-48180-exec: 8 | 48 | 0 |
| A1b | 2 | 202: 48 | 5334.0 | 10354.9 | 0 | 10 | 200: 10 | http-nio-127.0.0.1-48180-exec: 8 | 48 | 0 |
| A1b | 3 | 202: 48 | 5316.5 | 10325.5 | 0 | 10 | 200: 10 | http-nio-127.0.0.1-48180-exec: 8 | 48 | 0 |
| A2 | 1 | 202: 48 | 368.0 | 389.5 | 0 | 10 | 200: 10 | atlas-account-notification: 1 | 48 | 48 |
| A2 | 2 | 202: 48 | 366.5 | 388.0 | 0 | 10 | 200: 10 | atlas-account-notification: 1 | 48 | 48 |
| A2 | 3 | 202: 48 | 445.5 | 472.8 | 0 | 10 | 200: 10 | atlas-account-notification: 1 | 48 | 48 |
| A3 | 1 | 202: 48 | 398.2 | 457.5 | 0 | 10 | 200: 10 | SimpleAsyncTaskExecutor: 48 | 48 | 0 |
| A3 | 2 | 202: 48 | 336.6 | 368.4 | 0 | 10 | 200: 10 | SimpleAsyncTaskExecutor: 48 | 48 | 0 |
| A3 | 3 | 202: 48 | 794.8 | 899.6 | 0 | 10 | 200: 10 | SimpleAsyncTaskExecutor: 48 | 48 | 0 |

- A0·A1: SMTP 대기 요청 10개가 DB 연결을 쥔 채 정지(Spring `afterCommit`은 연결 반환 전 실행)
- 결과: 풀 10개 고갈, 나머지 가입 38건·`GET /api/products` 탐침이 `connection-timeout` 500 ms 뒤 503
- A1: 5초 뒤 해제, 탐침 6/10 성공
- A1b: 연결 반환 뒤 전송, 503 0건, 탐침 10/10, 48건 전부 커밋
- 요청 지연: 읽기 timeout만큼(p50 약 5.3초), 메일은 전부 유실
- A2: 요청 경로에 SMTP 부재, SMTP 점유 스레드는 worker 1개
- 복구 뒤 48/48 전달
- A3: 요청은 빠르지만 실행기를 정하지 않은 `@Async`가 `SimpleAsyncTaskExecutor`로 전송마다 새 스레드를 만들어 48개가 SMTP에 묶였고, 복구 뒤 전달 0(재시도 없음)

### C3 SMTP 오류 30초와 복구 (H7)

| 안 | run | 상태 | p50 ms | p95 ms | 커밋 | 장애 중 전달 | 복구 뒤 전달 | 복구→마지막 s | 지표 |
|---|---|---|---|---|---|---|---|---|---|
| A0 | 1 | 202: 20 | 50.1 | 72.9 | 20 | 0 | 0 | - | - |
| A0 | 2 | 202: 20 | 60.0 | 85.8 | 20 | 0 | 0 | - | - |
| A0 | 3 | 202: 20 | 63.4 | 94.4 | 20 | 0 | 0 | - | - |
| A1 | 1 | 202: 20 | 81.7 | 124.8 | 20 | 0 | 0 | - | - |
| A1 | 2 | 202: 20 | 65.1 | 84.9 | 20 | 0 | 0 | - | - |
| A1 | 3 | 202: 20 | 84.4 | 121.8 | 20 | 0 | 0 | - | - |
| A2 | 1 | 202: 20 | 44.6 | 57.4 | 20 | 0 | 20 | 6.0 | retry_scheduled 증가 |
| A2 | 2 | 202: 20 | 47.9 | 54.0 | 20 | 0 | 20 | 6.4 | retry_scheduled 증가 |
| A2 | 3 | 202: 20 | 48.1 | 60.6 | 20 | 0 | 20 | 7.2 | retry_scheduled 증가 |
| A3 | 1 | 202: 20 | 49.9 | 56.8 | 20 | 0 | 0 | - | - |
| A3 | 2 | 202: 20 | 51.3 | 63.5 | 20 | 0 | 0 | - | - |
| A3 | 3 | 202: 20 | 52.9 | 64.4 | 20 | 0 | 0 | - | - |

- A0/A1/A3 각 3 run: 상태 202, 장애 중 전달 0, 복구 뒤 30초 전달 0
- 집계: A0 60건 중 0, A1 60건 중 0, A3 60건 중 0
- A2: 60/60 전달, 복구 뒤 6.0~7.2초 완료
- `outcomes{outcome=retry_scheduled}`: run마다 20 증가

### C4 정상 (H8, A1b의 H13)

| 안 | run | 상태 | p50 ms | p95 ms | 전달 | 중복 | 전달 p50 ms | 전달 p95 ms | 토큰 확인 |
|---|---|---|---|---|---|---|---|---|---|
| A0 | 1 | 202: 50 | 57.4 | 147.1 | 50 | 0 | 54.9 | 141.8 | 50/50 |
| A0 | 2 | 202: 50 | 57.9 | 114.3 | 50 | 0 | 55.8 | 108.9 | 50/50 |
| A0 | 3 | 202: 50 | 50.1 | 61.5 | 50 | 0 | 48.6 | 58.9 | 50/50 |
| A0 | 중앙값 | | 57.4 | 114.3 | 150 | 0 | 54.9 | 108.9 | 150/150 |
| A1 | 1 | 202: 50 | 54.8 | 125.3 | 50 | 0 | 52.6 | 121.6 | 50/50 |
| A1 | 2 | 202: 50 | 51.3 | 59.1 | 50 | 0 | 49.3 | 57.8 | 50/50 |
| A1 | 3 | 202: 50 | 50.2 | 101.9 | 50 | 0 | 47.9 | 100.4 | 50/50 |
| A1 | 중앙값 | | 51.3 | 101.9 | 150 | 0 | 49.3 | 100.4 | 150/150 |
| A1b | 1 | 202: 50 | 51.0 | 126.5 | 50 | 0 | 49.3 | 122.7 | 50/50 |
| A1b | 2 | 202: 50 | 49.9 | 59.2 | 50 | 0 | 48.1 | 57.2 | 50/50 |
| A1b | 3 | 202: 50 | 51.4 | 55.0 | 50 | 0 | 49.6 | 53.4 | 50/50 |
| A1b | 중앙값 | | 51.0 | 59.2 | 150 | 0 | 49.3 | 57.2 | 150/150 |
| A2 | 1 | 202: 50 | 52.6 | 99.5 | 50 | 0 | 1445.0 | 2405.9 | 50/50 |
| A2 | 2 | 202: 50 | 43.1 | 53.1 | 50 | 0 | 1380.7 | 2367.1 | 50/50 |
| A2 | 3 | 202: 50 | 49.4 | 76.2 | 50 | 0 | 1480.8 | 2432.5 | 50/50 |
| A2 | 중앙값 | | 49.4 | 76.2 | 150 | 0 | 1445.0 | 2405.9 | 150/150 |
| A3 | 1 | 202: 50 | 65.1 | 138.8 | 50 | 0 | 71.8 | 165.8 | 50/50 |
| A3 | 2 | 202: 50 | 72.8 | 112.6 | 50 | 0 | 79.8 | 130.4 | 50/50 |
| A3 | 3 | 202: 50 | 56.9 | 68.2 | 50 | 0 | 62.0 | 73.4 | 50/50 |
| A3 | 중앙값 | | 65.1 | 112.6 | 150 | 0 | 71.8 | 130.4 | 150/150 |

### C5 응답 유실 뒤 종료, A2 (H9)

| 안 | run | 종료 전 기록 | 재기동 뒤 수신자 | 중복 | 중복 수신자 | 앞 토큰 확인 성공 | 최신 토큰 확인 성공 |
|---|---|---|---|---|---|---|---|
| A2 | 1 | 1 | 5 | 1 | 1 | 0 | 1 |
| A2 | 2 | 1 | 5 | 1 | 1 | 0 | 1 |
| A2 | 3 | 1 | 5 | 1 | 1 | 0 | 1 |

### C6 SMTP 지연(응답마다 1초)

| 안 | run | 상태 | p50 ms | p95 ms | window s | window 안 전달 | ok 뒤 전달 |
|---|---|---|---|---|---|---|---|
| A0 | 1 | 202: 20 | 7089.0 | 7105.3 | 35.5 | 20 | 20 |
| A0 | 2 | 202: 20 | 7097.9 | 7108.7 | 35.5 | 20 | 20 |
| A0 | 3 | 202: 20 | 7107.1 | 7132.3 | 35.5 | 20 | 20 |
| A1 | 1 | 202: 20 | 7095.2 | 7110.0 | 35.5 | 20 | 20 |
| A1 | 2 | 202: 20 | 7094.6 | 7105.4 | 35.5 | 20 | 20 |
| A1 | 3 | 202: 20 | 7095.5 | 7099.9 | 35.5 | 20 | 20 |
| A1b | 1 | 202: 20 | 7092.9 | 7131.0 | 35.5 | 20 | 20 |
| A1b | 2 | 202: 20 | 7107.8 | 7121.5 | 35.6 | 20 | 20 |
| A1b | 3 | 202: 20 | 7099.4 | 7125.8 | 35.5 | 20 | 20 |
| A2 | 1 | 202: 20 | 52.6 | 65.8 | 11.2 | 1 | 20 |
| A2 | 2 | 202: 20 | 46.8 | 54.3 | 11.2 | 1 | 20 |
| A2 | 3 | 202: 20 | 53.5 | 59.8 | 11.2 | 1 | 20 |
| A3 | 1 | 202: 20 | 54.7 | 59.9 | 10.0 | 20 | 20 |
| A3 | 2 | 202: 20 | 50.7 | 60.7 | 10.0 | 20 | 20 |
| A3 | 3 | 202: 20 | 52.1 | 58.4 | 10.0 | 20 | 20 |

- A0/A1/A1b: 가입 1건당 SMTP 왕복 7번(약 7.1초)을 요청 스레드에서 대기
- A2: 요청은 빠르지만 worker 순차 전송으로 10초 window 안 전달 1통, SMTP 정상화 뒤 전량 전달
- A3: window 안 20통 전부 전송(스레드 20개)

### 감사·분석 스트림 (리뷰 3.3, H11)

- 조사 대상: 마이그레이션 V1~V7의 `CREATE TABLE`, `CREATE TRIGGER`, `CREATE INDEX`
- 조사 대상: 운영 코드 INSERT·SELECT 위치
- 조사 대상: `docs/`(요구사항, ADR, 운영 문서), 컨트롤러
- 검색어: `UNION ALL`
- 검색어: `timeline|타임라인|통합 조회|actor별|by actor|cross.?table|감사 조회|감사 로그|주문 타임라인`
- 검색어: `감사|audit|append-only|operator_action|_history`, `INDEX.*actor`

| 테이블 | 행위자, 시각, 대상, 행동 열 | DB 가드 | 읽는 곳 |
|---|---|---|---|
| `account_suspension_action` | `actor`, `created_at`, `account_id`, `action` | 미해당 | `GET /api/internal/accounts/{accountId}/suspension/history` |
| `payment_recovery_operator_action` | `actor`, `created_at`, `recovery_job_id`(행동 열 미보유, requeue만) | 미해당 | 멱등 재생 확인만 |
| `paypal_webhook_retry_operator_audit` | `actor`, `created_at`, `event_id`, `outcome` | UPDATE, DELETE 거절(TRUNCATE 가드 없음) | 이벤트별 timeline(`PayPalWebhookRetryHistoryRepository`, 시도 이력과 UNION ALL) |
| `paypal_webhook_retry_attempt_history` | `claimed_at`, `finished_at`, `event_id`, `outcome`(행위자 없음) | 종료 1회 UPDATE만 허용, TRUNCATE 거절 | 같은 timeline |
| `seller_payout_profile_action` | `actor`, `created_at`, `seller_id`, `action` | INSERT 분리 트리거만(V5) | 멱등 확인만 |
| `settlement_payout_operator_action` | `actor`, `created_at`, `payout_id`, `action` | INSERT 분리 트리거만(V5, V6) | 멱등, 재생 확인만 |
| `paypal_balance_report_disposition` | `actor`, `created_at`, `run_id`, `row_number`, `disposition` | UPDATE, DELETE, TRUNCATE 거절 | 행별 이력 엔드포인트 |
| `inventory_capacity_adjustment` | `created_at`, `seller_id`, `sku_id`, `delta`, `reason`(행위자 미보유) | 미해당(INV-006, ADR-0014는 append-only로 기술) | 멱등 재생 확인만 |
| `inventory_transfer` | `created_at`, 출발, 도착 위치, `reason`(행위자 없음) | UPDATE, DELETE 거절 | 멱등 재생 확인만 |
| `order_inventory_event` | `occurred_at`, `workflow_id`, `event_type`(예약 상태 전이만) | 미해당 | 이벤트 worker, Kafka relay(ADR-0067) |
| 원장 3개 | `recorded_at`, `seller_id`(행위자 없음) | V7 추가 전용, 균형 | 잔액, 정산서 |

결과:

- 교차 감사 조회를 요구하는 요구사항/ADR/운영 절차/엔드포인트: 0건
- 기존 UNION ALL: 웹훅 이벤트 1건의 시도 이력·운영자 재처리 병합 timeline 1개, 같은 대상(`event_id`) 범위
- 감사 요구 ID(BR-009, INV-006, INV-008, FR-019): 전부 한 테이블 안 원자성·재시도 요구
- 최근접 질문 "운영자 X의 조치 전부": 행위자 열 보유 6개 테이블 UNION ALL로 가능(행위자 `varchar(128)`, 시각 `timestamptz`)
- V7 스키마 실행 결과: 오류 0
- 행위자 열 색인: 0개
- 행위자 열 미보유 테이블(재고 조정, 이동, 원장, 예약 이벤트): 통합 로그 도입에도 "누가" 원천 0
- 통합 로그 값: 쓰기 경로마다 행위자 신규 전달 시에만 생성
- `order_inventory_event`: 예약 workflow 상태 전이만 기록
- 결제 확정, 환불, 지급 상태: 미기록(트리거 함수는 `'RESERVATION_' || workflow_state`만 사용)
- 부수 발견: 문서상 추가 전용인 `inventory_capacity_adjustment`와 운영자 조치 테이블 4개에 UPDATE·DELETE 가드 0
- 범위 밖이라 후속 이슈 [#720](https://github.com/Neo1228/ATLAS/issues/720)으로 이관

- 판정: H11은 문서 기준 성립
- 이후 사용자 지시로 통합 로그 도입(아래 H14~H18)

### 감사 로그 (H14~H18)

- H14, H15, H18: `DomainAuditEventIntegrationTest` 통과(원장 제외 전 3건, 제외 뒤 2건)
- 실제 `AccountSuspensionRepository.apply` 조치: 로그 1행(행위자, 집계, 이벤트 종류, 원본 시각 일치)
- 롤백 조치: 0행
- 대상 8개 테이블: 전부 트리거 적용
- 로그 UPDATE, DELETE, TRUNCATE: 거절
- payload: `reason`, 멱등 키, 사유 문자열 0
- H16 트리거 비용(`settlement_journal` 복사본, pgbench c = 1, 10초, n = 3):

| run | 트리거 무 p50 / p95 ms | 트리거 유 p50 / p95 ms | p50 차이 ms | tps 무 / 유 | load1 |
|---|---|---|---|---|---|
| 1 | 0.104 / 0.200 | 0.135 / 0.213 | +0.031 | 8,024 / 6,564 | 7.26 / 6.84 |
| 2 | 0.105 / 0.183 | 0.142 / 0.413 | +0.037 | 8,115 / 5,430 | 6.18 / 5.82 |
| 3 | 0.103 / 0.157 | 0.140 / 0.253 | +0.037 | 8,761 / 6,103 | 6.22 / 5.65 |

- 트리거 유 쪽 INSERT 180,951건에 로그 행 180,951건(정확히 1:1)
- 단일 INSERT 극단 부하라 처리량 차이 19~33%는 상한으로 해석
- 실제 쓰기 경로는 분개 1건에 항목 여러 행·다른 갱신 포함이라 비율은 더 낮은 방향(`가정`)

- H17 행위자별 조치 질의 조건: 테이블당 20만 행, 행위자 1,000명
- 조건: 최근 100건, 6회 중 첫 회 제외 중앙값

| 방식 | 행 | 실행 시간 중앙값 ms(최소~최대) |
|---|---|---|
| 현재 6개 테이블 UNION ALL, 행위자 색인 0 | 테이블당 200,000 | 27.64 (20.21~61.17) |
| 같은 UNION ALL, 테이블마다 `(actor, created_at DESC)` 색인 | 테이블당 200,000 | 3.97 (3.63~4.25) |
| 통합 로그, V9 색인 | 1,200,000 | 0.37 (0.32~0.65) |

### A1b 유실 칸 (H19·H20, 14:24~14:28)

- 측정: 2026-11-27 14:24~14:28

jar는 커밋 428c8d4f의 bootJar(outbox 꺼짐, 연결 반환 뒤 전송). 잠금 `notify` 아래, run마다 load1 4.04~6.50, 다른 라벨 컨테이너는 `eps-pg` 1개(앞 측정과 같은 조건)

| 칸 | run | 커밋 | 종료 시 SMTP 연결 | 장애 중 전달 | 재기동, 복구 뒤 전달 | 유실 | 요청 p50 / p95 ms |
|---|---|---|---|---|---|---|---|
| C1 | 1 | 20 | 20 | 0 | 0 | 20 | - |
| C1 | 2 | 20 | 20 | 0 | 0 | 20 | - |
| C1 | 3 | 20 | 20 | 0 | 0 | 20 | - |
| C3 | 1 | 20 | - | 0 | 0 | 20 | 60.2 / 185.1 |
| C3 | 2 | 20 | - | 0 | 0 | 20 | 78.7 / 131.5 |
| C3 | 3 | 20 | - | 0 | 0 | 20 | 62.0 / 80.5 |

- A1b: 풀 고갈 0, C1 20건 전부 커밋(A0·A1은 10건)
- C1 커밋 60건: 전부 유실
- C3 오류 중 요청 60건: 복구 뒤 30초 전달 0
- 결론: 연결 반환 뒤 전송은 풀 고갈만 해소, 유실 잔존

### 재고 조정 트리거 비용 (H21, 14:31~14:38)

- 측정: 2026-11-27 14:31~14:38

- DB: V9까지 적용한 동일 DB
- SQL: `CapacityAdjustmentRepository.record`, pgbench(`-M prepared`, 10초)
- 트리거: run마다 무·유 전환
- 표 값: run별 중앙값(트리거 무 / 유)
- WAL: run 앞뒤 LSN 차이를 처리 건수로 나눈 값

| window | c | p50 ms | p99 ms | p50 차이 | p99 차이 | WAL B/건 | tps | load1 |
|---|---|---|---|---|---|---|---|---|
| 기본 색인 | 1 | 0.129 / 0.154 | 0.417 / 0.604 | +0.025 ms(+19.4%) | +44.8% | 808 / 1,937 | 6,806 / 5,510 | 6.03~9.40 |
| 기본 색인 | 8 | 0.302 / 0.449 | 0.926 / 2.188 | +0.147 ms(+48.7%) | +136.3% | 986 / 2,342 | 23,423 / 14,312 | 6.33~8.76 |
| `(tx_id)` 색인 제외 | 1 | 0.202 / 0.301 | 1.442 / 2.097 | +0.099 ms(+49.0%) | +45.4% | 2,276 / 4,630 | 3,379 / 2,291 | 8.10~9.76 |
| `(tx_id)` 색인 제외 | 8 | 1.279 / 1.412 | 10.837 / 13.715 | +0.133 ms(+10.4%) | +26.6% | 3,366 / 4,336 | 4,056 / 3,620 | 12.72~13.31(오염) |

- 기본 c = 1 run 1: 0.123 / 0.368 → 0.154 / 0.604
- 기본 c = 1 run 2: 0.129 / 0.481 → 0.168 / 0.872
- 기본 c = 1 run 3: 0.129 / 0.417 → 0.153 / 0.437
- 기본 c = 8 run 1: 0.267 / 0.738 → 0.346 / 1.849
- 기본 c = 8 run 2: 0.323 / 1.686 → 0.454 / 6.735
- 기본 c = 8 run 3: 0.302 / 0.926 → 0.449 / 2.188
- 트리거 유 run 로그 행 수: 처리 건수와 동일(예: 55,098건에 55,098행)

- 기본 색인 c = 1: p50 +19.4%/+0.025 ms로 임계 안, p99 +44.8%
- 기본 색인 c = 8: p50 +48.7%, p99 +136.3%, H21 반증
- 로그 행: jsonb payload·색인 4개(PK uuidv7 포함) 추가로 WAL 건당 2.3~2.4배
- 사전 등록대로 `(tx_id)` 색인 제거 후 재측정
- 이 window: 다른 작업으로 기준선 저하(트리거 무 p50 0.129 → 0.202 ms), c = 8은 load1 > 12라 오염 표시
- 깨끗한 c = 1: p50 +49.0%, p99 +45.4%, 반증 유지
- 색인 1개로 비용 감소 0
- 등록 마지막 단계 적용: 재고 2개 테이블(`inventory_capacity_adjustment`, `inventory_transfer`) 대상 제외(V9 수정, 이 PR 미병합 마이그레이션)
- `(tx_id)` 색인: 제거 효과 `설계상 제외`(ADR-0067식 cursor 사용으로 복원)
- 남은 6개: 운영자 예외 조치, 요청 경로 밖
- 한계: advisory lock 2개, HTTP, 앱 시간 제외한 DB 단독 쓰기, 실제 요청 1건에서 비율은 더 낮은 방향
- 판정 기준: 등록한 DB 단독 임계

### 변이 확인

| 변이 | 결과 |
|---|---|
| M1 요청 경로의 outbox 미기록 | outbox 시험 2건 모두 실패 |
| M2 전송 실패 미재예약 | `smtpFailureIsRetried...` 실패 |
| M3 청구의 임대 미적용 | `committedSignupIsDelivered...` 실패 |
| M4 토큰을 요청 시점에 발급 | `committedSignupIsDelivered...` 실패 |
| 연결 반환 전 전송(직전 커밋의 `afterCommit` 방식) | `signupMailIsSentAfterTheDatabaseConnectionIsReleased` 실패 |
| MA1 대상 테이블 하나의 감사 트리거 누락 | `everyAuditedTable...` 실패 |
| MA2 `reason` 제거 미실시 | `operatorActionIsLogged...` 실패 |
| MA3 추가 전용 트리거 0 | `everyAuditedTable...` 실패 |
| MA4 `occurred_at`을 원본 시각 대신 기록 시각으로 | `operatorActionIsLogged...` 실패 |
| MD1 운영 `application.yml`의 outbox 기본값을 `false`로 | `productionApplicationYmlEnablesTheNotificationOutboxByDefault` 실패 |
| MD2 `AccountServiceImpl`의 설정 없음 기본값을 `false`로 | outbox 시험 2건 실패 |
| MD3 worker의 `matchIfMissing = true` 제거 | `outboxAndItsWorkerAreOnWithoutAnyFlag` 실패 |

- 변이 없는 기준 실행: 전부 통과
- MD1~MD3: 파일 사본으로 복원(작업 트리 미커밋 변경 때문에 `git checkout` 미사용)

## 사전 등록 규칙 평가

| # | 판정 | 근거 |
|---|---|---|
| H1 | ✓ 성립 | A0 30/30, A1 30/30 유실(커밋은 run마다 10건: 풀 고갈로 나머지는 503) |
| H2 | ✓ 성립 | A3 60/60 유실 |
| H3 | ✓ 성립 | A2 0/60 유실, 재기동 뒤 마지막 전달 23.1~23.3초(임대 30초) |
| H4 | ✗ 반증 | 탐침 0/10, timeout run당 10건(< 20), DB 연결 10개 점유, 38건 503 |
| H5 | ✗ 반증 | A1 p50 764~833 ms, 탐침 6/10(< 8), 전달 0. timeout만으로 부족 |
| H6 | ✗ 반증(C2) / ✓(C6) | C2 p95 388~473 ms, A3 368~900 ms(PBKDF2). C6 54~66 ms, 기준 오류 |
| H7 | ✓ 성립 | A0, A1, A3 전달 0/60씩, A2 60/60, 복구 뒤 ≤ 7.2초, `retry_scheduled` 증가 |
| H8 | ✗ 반증(전달 p95) | 중복 0, 확인 150/150 성립 / 전달 p95 2.37~2.43초 > 2초(폴링 1초, 순차 전송) |
| H9 | ✓ 성립 | run마다 중복 1, 최신 토큰 3/3 성공, 앞 토큰 0/3 |
| H10 | ✓ 성립 | V9 `account_notification_outbox` 열에 토큰, 해시, 이메일 0 |
| H11 | ✓ 성립(문서 기준) | 교차 조회 요구 문서 0. 이후 사용자 지시로 도입(H14~H18) |
| H12 | ✓ 성립 | A1b 503 0, 탐침 10/10 |
| H13 | ✓ 성립 | C4 p95 중앙값 A1b 59.2 ms, A1 101.9 ms |
| H14 | ✓ 성립 | 시험 |
| H15 | ✓ 성립 | 시험 |
| H16 | ✓ 성립(p50 +0.031~0.037 ms) | 위 표 |
| H17 | ✓ 성립(27.64 → 0.37 ms, 약 75배, 원본에 색인만 더해도 3.97 ms) | 위 표 |
| H18 | ✓ 성립 | 시험 |
| H19 | ✓ 성립 | A1b C1 60/60 유실(커밋 run마다 20건) |
| H20 | ✓ 성립 | A1b C3 복구 뒤 전달 0/60 |
| H21 | ✗ 반증 | c=1 p99 +44.8%, c=8 p50 +48.7%, p99 +136.3%. 색인 제거 +49.0% |

## 해석

- 현행 최대 위험: 유실보다 넓은 범위
- SMTP 정지 시 메일 요청 10건이 DB connection pool 전체 점유, 무관 API까지 503
- 원인: Spring `afterCommit`의 연결 반환 전 실행
- timeout(A1): 해당 시간을 5초로 축소할 뿐
- 연결 반환 뒤 전송(A1b): 이 결합 절단
- 유실: 내구성 기록 없이는 차단 불가
- A0/A1/A1b/A3: 커밋 직후 종료·SMTP 오류에서 전부 유실(A1b C1 60/60, C3 60/60)
- A2: 0건
- A3: 요청 지연 감소, 유실 잔존, 스레드 무제한 생성
- A2 비용: 전달 지연(정상 p95 약 2.4초), 응답 유실 시 중복 1통(앞 링크 무효)
- 유실(A1b 120/120)과의 교환값, H19·H20 성립 채택 규칙으로 A2 기본값
- 감사 트리거 비용: 원본 쓰기 1건 기준 무시 불가(재고 조정 p99 +45%)
- 적용 대상: 운영자 조치처럼 드문 쓰기

## 사후 정정: 원장 분개 제외 (부모 검토, 2026-11-27)

- 설계 D1 대상 9개 중 `settlement_journal` 제외
- 근거: 원장은 V7 추가 전용, 돈의 정본, 로그 질문(운영자별/대상별 조치)에 분개 행 불필요
- 시험의 capture 매핑 시험: 삭제
- 철회: "H16 행당 비용을 나머지 8개에 그대로 적용" 추론은 H21에서 임계 초과로 철회, 재고 2개도 제외(위 H21)

## 결정 (ADR-0102, D-181)

- 기본값: 알림 outbox(A2), `ATLAS_ACCOUNT_NOTIFICATION_OUTBOX_ENABLED` 기본 `true`
- 근거: 사전 등록 채택 규칙(H19·H20 성립)
- SMTP timeout 5초: 그대로 기본
- rollback 스위치: 플래그 `false` 시 A1b(커밋 뒤, 연결 반환 뒤 요청 스레드 전송)
- 이 경로: 풀 고갈 0, 커밋 직후 종료·SMTP 오류에서 메일 유실(A1b C1 60/60, C3 60/60)
- 기각: A3(Spring 내부 이벤트)
- 감사: 사용자 지시(2026-11-27, "감사 도메인 이벤트 로그는 필요해 도입해도 괜찮아")
- 내용: 통합 감사, 도메인 이벤트 로그 V9 도입(항상 켜짐, 운영자 조치 6개 테이블, 원장/재고 제외)

## 한계

- 단일 호스트, 가짜 SMTP, 시간 값은 맥락용
- `eps-pg` 컨테이너 존재 window(위 결과 머리말)
- C1 A0·A1: 풀 고갈로 run당 커밋 10건, 표본 30건
- A1·A2 jar: 최종 커밋 이전(2ece01e5)
- 이후 변경: 현행 경로 전송 위치(A1b 별도 측정), 감사 로그(시험·별도 측정), outbox 기본값 전환(설정 기본값만, 시험 MD1~MD3)
- outbox 경로 코드: 동일
- 기본값 켠 jar로 C1~C6 재실행: 미수행
- 감사 로그 소비자(cursor, relay)·조회 API: 미구현
- 질의: 운영 문서의 SQL
- `설계상 제외`: 실제 메일 제공자, 다중 인스턴스 worker 경합, 운영 부하 로그 증가 속도

## 검증 상태

- 경로별 유실 / 지연: `측정`(가짜 SMTP, 칸/안마다 n=3)
- outbox 전달 p95 / 재기동: `측정`(C4 2.37~2.43초, A2 재기동→마지막 전달 23.3초)
- 사전 등록 채택 / 기각: `측정`(H8 기각, H21 반증)
- 지속 부하 / worker claim 크기: `가정`(`S1` 0.116 TPS, 표본 n=3)
- 실제 메일 제공자, 다중 인스턴스 경합, 운영 로그 증가: `설계상 제외`(단일 호스트, 가짜 SMTP)

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 현행: 커밋 직후 종료·SMTP 오류에서 메일 유실 | C1 A0 30/30, C3 A0 60/60 | 확인(local-only, 단일 호스트) |
| 현행 SMTP 정지: DB connection pool 고갈로 무관 API 503 | C2 A0 탐침 0/10, 503 38건 × 3 run, 회귀 시험 | 확인(local-only) |
| timeout만으로는 풀 고갈·유실 잔존 | C2 A1 탐침 6/10, 503 38건; C1, C3 A1 유실 | 확인(local-only) |
| 연결 반환 뒤 전송: 풀 고갈 해소 | C2 A1b 503 0, 탐침 10/10; 시험의 변경 전 실패, 후 통과 | 확인(local-only) |
| 연결 반환 뒤 전송: 유실 미차단(rollback 경로 비용) | C1 A1b 60/60, C3 A1b 60/60 유실 | 확인(local-only) |
| outbox 기본 활성 | 시험 4건(운영 설정 1, outbox 문맥 3), 변이 MD1~MD3 | 확인 |
| outbox: 커밋 직후 종료·SMTP 오류에서 무유실 | C1 A2 0/60, C3 A2 60/60, 시험 2건과 변이 4건 | 확인(local-only) |
| outbox: 응답 유실 시 중복 1통, 최신 토큰만 유효 | C5 3 run | 확인(local-only) |
| outbox 전달 p95 2초 이내 | C4 2.37~2.43초 | 기각(H8) |
| Spring 내부 이벤트: 종료 시 유실, 전송마다 스레드 생성 | C1 A3 60/60, C2 스레드 48 | 확인(local-only) |
| 감사 로그: 원본 쓰기와 같은 transaction에 행 1개, 수정 불가 | 시험 2건, 변이 4건 | 확인(local-only) |
| 감사 트리거: 판매자 재고 조정 쓰기에 임계(+25%) 내 비용 | H21 p99 +44.8%(c = 1), p50 +48.7%(c = 8) | 기각, 재고 2개 제외 |

## 삭제한 파일의 내용

- 구동 파일: 저장소 미게시(일회성, `experiment-artifacts` 기준)
- 재현 필수 내용: 이하 이관

### 구성

- jar 4개: A0 = `origin/main` d2c8395f bootJar, A3 = 같은 기준 + 아래 A3 패치
- A1·A2 = 이 브랜치 커밋 2ece01e5 bootJar(A2는 `--atlas.account.notification.outbox.enabled=true --atlas.account.notification.lease-duration=PT30S`)
- A1b = 커밋 fcc6c55f bootJar
- 공통 실행 인자: `--management.endpoints.web.exposure.include=health,prometheus --atlas.auth.throttle.origin-limit=1000000 --atlas.auth.throttle.subject-limit=1000 --atlas.admission.expiry-poll-interval=PT24H --atlas.orders.expiry-poll-interval=PT24H --atlas.payment.paypal.webhook-retry.worker.enabled=false`, 환경 변수 `ATLAS_PAYMENT_PROVIDER=disabled SPRING_MAIL_HOST=127.0.0.1 SPRING_MAIL_PORT=<가짜 SMTP>`, DB URL에 `statement_timeout=30000, idle_in_transaction_session_timeout=60000, lock_timeout=5000`, `-Xms768m -Xmx768m`
- PostgreSQL: `docker run -d --label atlasexp=notify -e POSTGRES_USER=atlas -e POSTGRES_PASSWORD=... -e POSTGRES_DB=atlas postgres:18.6`
- 안마다 `DROP DATABASE atlas WITH (FORCE); CREATE DATABASE atlas`로 재생성, 앱 기동 시 Flyway 스키마 생성
- 구동기(Python): 안마다 앱 1회 기동
- 순서: C4, C6, C3, C2
- 이어서 C1(→ C5), run 3회씩
- 가입 요청: `POST /api/auth/signup`(`{"email","password"}`), 이메일 `c<칸>-<안>-r<run>-<i>@example.com`
- 지연: 요청 시작~응답 벽시계, 전달 시간: 요청 시작~가짜 SMTP 본문 수신
- 유실 = 커밋 계정 수(`user_account` 접두어 집계) − 메일 수신 수신자 수
- 중복 = 수신자별 (메일 수 − 1) 합
- 토큰 확인: 수신자별 마지막 토큰으로 `POST /api/auth/verify-email`(204 성공)
- C2 SMTP 대기 스레드: 10초 시점 `jcmd <pid> Thread.print`에서 `SMTPTransport` 스택 스레드를 이름 접두어별 집계
- 기록: run마다 load1, 잠금 소유자, 다른 라벨 컨테이너
- 잠금: 안마다 `measure-lock.sh acquire notify 40` 재획득 후 실행

### 가짜 SMTP 서버(`fake_smtp.py`, 요지)

```python
# 모드는 응답 직전마다 파일에서 읽는다: ok | slow(응답마다 1초) | hang(인사말을 보내지 않음) | err(MAIL FROM에 451)
# | acklost(DATA 끝까지 받아 기록한 뒤 250을 보내지 않음). hang·acklost 연결은 모드가 바뀌면 닫는다.
async def handle(reader, writer):
    if mode() == 'hang':
        await wait_until_not('hang'); return
    await reply(writer, '220 fake ESMTP')
    while True:
        cmd = (await reader.readline()).decode().strip().upper()
        if cmd.startswith('EHLO'): await reply(writer, '250-fake\r\n250 OK')
        elif cmd.startswith('MAIL FROM'): await reply(writer, '451 4.3.0 temporary failure' if mode() == 'err' else '250 OK')
        elif cmd.startswith('RCPT TO'): rcpt = ...; await reply(writer, '250 OK')
        elif cmd == 'DATA':
            await reply(writer, '354 end with .'); body = await reader.readuntil(b'\r\n.\r\n')
            log_json(t=time.time(), rcpt=rcpt, token=re.search(rb'one-time token: ([A-Za-z0-9_-]+)', body))
            if mode() == 'acklost': await wait_until_not('acklost'); return
            await reply(writer, '250 queued')
        elif cmd.startswith('QUIT'): await reply(writer, '221 bye'); return
        else: await reply(writer, '250 OK')
```

### A3 패치(실험 전용, `origin/main` 위)

- 변경: `AccountServiceImpl.sendAfterCommit` → `events.publishEvent(new AccountEmailRequested(delivery))`(`ApplicationEventPublisher` 생성자 주입)
- 추가: 아래 리스너, 실행기 별도 정의 0(기본 동작 측정)

```java
@Configuration
@EnableAsync
public class AccountEmailEventListener {
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onEmailRequested(AccountEmailRequested event) {
        try { event.delivery().run(); }
        catch (RuntimeException exception) { LOGGER.warn("Account email delivery failed; user can request a replacement token"); }
    }
}
```

### 감사 질의 측정(`audit_bench.py`)

- 복사: 6개 운영자 조치 테이블을 `scratch` 스키마에 `CREATE TABLE scratch.<t> (LIKE public.<t> INCLUDING DEFAULTS)`(NOT NULL만 유지, CHECK/FK/트리거/색인 0)
- 데이터: 테이블마다 행 삽입(행위자 `'actor-' || (i % 1000)`, `created_at = now() - i초`, 그 밖의 열은 타입별 상수)
- 질의: 위 UNION ALL(`actor = 'actor-417'`, `ORDER BY created_at DESC LIMIT 100`)을 `EXPLAIN (ANALYZE, BUFFERS)`로 6회, 첫 회 제외 중앙값
- 이후: 테이블마다 `(actor, created_at DESC)` 색인 생성 후 동일 측정 반복

### 트리거 비용 측정(`audit_cost.sh`)

- 스키마: `sj_plain.settlement_journal`, `sj_audit.settlement_journal`(`LIKE public.settlement_journal INCLUDING DEFAULTS`), 각 스키마 `domain_audit_event`(`INCLUDING ALL`)
- 트리거: `sj_audit`에만 `record_domain_audit_event`
- pgbench 스크립트: `INSERT INTO settlement_journal(source_order_id, source_attempt_id, seller_id, gross_amount_won, recorded_at) VALUES (gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), 10000, now());` 1줄
- 실행: `PGOPTIONS='-c search_path=<스키마>,public' pgbench -n -c 1 -T 10 --log`
- 값: 로그 3열(마이크로초) 중앙값·95번째 값

### 재고 조정 트리거 비용 측정(`inv_cost.sh`)

- DB: V9까지 적용된 `atlas`
- 데이터: 판매자, 상품 분류, 상품, SKU 16개
- 데이터: 위치 1개, 재고 풀 16행
- 스크립트: `CapacityAdjustmentRepository.record` CTE(`inventory_pool` UPDATE + `inventory_capacity_adjustment` INSERT, `sku_id = 'sku-' || :client_id`, 멱등 키 `gen_random_uuid()::text`, delta 1)
- 사전 확인: `-t 1`로 실패 0
- run 절차: `ALTER TABLE ... DISABLE|ENABLE TRIGGER ...`, `CHECKPOINT`, LSN, 로그 행 수
- run 절차: `pgbench -n -M prepared -c <c> -j <c> -T 10 --log`, LSN·로그 행 수 재기록
- run 1: 트리거 무→유
- run 2: 트리거 유→무
- run 3: 트리거 무→유
- 실패 트랜잭션 run: 폐기, 폐기 run 0
- 첫 시도 2회: SKU 행 seed 누락으로 전 트랜잭션 실패, 폐기

### 변이 확인 구동(`mut.sh`, `mut2.sh`)

- 변이마다 운영 코드 `perl` 수정, `./gradlew :atlas-application:test --tests <클래스>` 실행, `git checkout` 복원
- 변이 내용: 본문 표
