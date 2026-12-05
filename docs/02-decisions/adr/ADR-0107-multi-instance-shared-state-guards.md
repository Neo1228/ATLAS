# ADR-0107: 다중 인스턴스 공유 상태 가드

- 상태: Accepted
  - 근거: 사용자 전제 "N대가 LB 뒤에서 rolling 배포, 종료, DB 장애 조치를 겪는다"에 따른 에이전트 결정
  - 승인: `운영 게이트`(사용자 승인 후 배포)
- 날짜: 2026-11-28
- 관련 결정: [ADR-0048](ADR-0048-authentication-attempt-throttling.md)(인증 시도 제한), [ADR-0053](ADR-0053-shared-infra-adoption-gates.md)(공유 인프라 도입 조건)
- 관련 결정: [distributed-readiness](../distributed-readiness.md), [sizing-envelope](../sizing-envelope.md) 3.4
- 근거: [EXP-118](../../03-experiments/EXP-118-multi-instance-assumption-audit.md), EXP-117 G1 재현(EXP-118 "G1" 절), 이슈 [#730](https://github.com/Neo1228/ATLAS/issues/730)

## 문제

- 배경: 다중 인스턴스 전제의 공유 상태를 DB 한 문장, 행 잠금 아래 재조회, lease 펜스 결과로 보호하는 결정
- 배경: app 한 대 가정이 JVM 잠금, 메모리 상태, 스케줄 작업에 분산
- 배경: 같은 가정이 시계와 배포 순서에도 분산
- 측정: EXP-118이 실제 bootJar 인스턴스 2~3대와 PostgreSQL 하나로 측정, 시험 재현
- 인증 주체 한도: "읽고 판단한 뒤 검증 후 기록" 방식
  - 결과: 동시 시도가 한도 초과, 한 주체에 오답 90건 동시, 한도 10
  - 측정: 인스턴스 1대 40~48건, 3대 89~90건이 검증까지 도달
- location claim: lease 펜스가 0행을 반환해도 CLAIMED 응답(EXP-117 G1, 순서 고정 시험으로 재현)
- 결제 결과 반영: 잠금 밖에서 읽은 스냅숏 사용, 순서 고정 시험에서 `PAID` 역전
  - 현행 jar 2대: 두 요청을 다른 인스턴스로 보낸 200회(모드마다 100)에서 0회(H2a 반증)
- 만료 sweep 잠금: session advisory lock 사용
  - 결과: sizing-envelope T2 권장 transaction mode pooler 뒤 동작 불가
  - 측정: 30초 3회에 겹침 15~24, 종료 뒤 서버 연결 잔존 lock 1, 최장 공백 최대 6.5초

## 결정

1. **인증 주체 한도는 검증 전에 한 문장으로 예약**
   - `reserveSubjectAttempt`: 조건부 upsert(`failures < limit`) 한 번으로 비교와 증가를 함께 실행
   - 출처 한도에 막힌 시도: `releaseSubjectAttempt`로 반환
   - 성공: ADR-0048 결정 6대로 카운터 삭제
   - 열 이름 `failures`: "window 안에서 검증까지 간 시도 수"로 뜻 변경, 이름 유지, old-new jar 혼재에도 한 시도 이중 집계 0건
   - 성공 경로: 올바른 비밀번호도 검증 종료까지 한 칸 사용
     - 결과: 동시 시도가 한도를 넘으면 넘는 몫은 비밀번호가 맞아도 검증 전 거절(EXP-118 H1d: 올바른 로그인 15건 동시면 회차마다 5건)
     - 판단: 이 거절 수용(H1f 대안 a)
     - 조건: 한도만큼의 시도가 동시 검증 중일 때만 발생, 성공 시 카운터 삭제로 거절된 쪽 재시도 통과(250 ms 뒤 재시도 5건 모두 성공)
     - 한도 안 동시 로그인: 상호 차단 0건, 성공 뒤 카운터 0
   - 검증 중 종료: 예약만 잔존(유령 실패)
     - 측정: 검증 중 `kill -9` 3회에서 보낸 5건이 모두 유령 5로 잔존
     - 상한: 그 순간 해당 인스턴스의 검증 중 시도 수 이하
     - 소멸: 다음 성공 로그인 또는 window 끝(기본 15분)
     - 근거: ADR-0048 목적(추측 방어, 성공 시 해제, 시간 경과 해제) 유지, 예약 별도 만료 미설정
2. **결제 결과는 checkout(주문) 행 잠금 아래에서 재조회**
   - 대상: `CheckoutPaymentServiceImpl.applyPaymentResult`, `OrderServiceImpl.applyPayment`
   - 방식: 호출자 스냅숏 대신 잠금 획득 뒤 읽은 결제 상태로 checkout과 주문 상태 결정
   - `OwnerLockRegistry`: 효율(같은 JVM 중복 PayPal 호출 감소) 목적만 유지
3. **lease를 잃은 claim은 기록된 상태로 응답(EXP-117 G1)**
   - `finish()`: lease token으로 막힌 기록의 결과 반환
   - `claim()`: CLAIMED 기록 시에만 CLAIMED 응답
   - 미기록 시: workflow 재조회, 취소와 종결은 REJECTED(호출자 승인 void), 그 밖은 PENDING
   - 기존 lease token이 펜스, 새 열과 토큰 0건
4. **만료 sweep 잠금은 transaction 범위 advisory lock**
   - 방식: 풀에서 따로 받은 연결에 transaction 개시, `pg_try_advisory_xact_lock` 유지 중 sweep 실행, rollback으로 해제
   - transaction pooling: 획득부터 해제까지 같은 서버 연결 유지
   - 측정: PgBouncer `pool_mode=transaction` 뒤 30초 3회에 겹침 0, 잔존 lock 0, 오류 0
   - 비교: 같은 조건 session lock은 겹침 15, 19, 24, 잔존 lock 1
   - 운영 코드 session 범위 advisory lock: 0곳
5. **V13 미생성**
   - H2a(다른 인스턴스의 오래된 스냅숏이 `PAID` 역전)가 현행 jar 2대 200회(모드마다 100)에서 0회
   - 사전 등록 H3b 규칙에 따라 DB 가드 미생성, R-mix 칸 `설계상 제외`(H3b 사전 등록 규칙)
   - 결정 2의 재조회: 순서 고정 시험 2개가 수정 전 실패, 수정 뒤 통과로 유지(스키마 변경 0건, 이미 잡는 행 잠금 아래 읽기 1회)
6. **배포 제약은 코드 옆과 운영 가이드에 기록**
   - JWT 서명 비밀: 모든 인스턴스 동일, 임시 키는 단일 인스턴스 전용
   - 임시 키 2대: 인증 GET 20건 중 7, 7, 14건 401
   - 노드 시계: NTP 동기화
   - 인스턴스별 한도(bulkhead, 캐시): 클러스터에서 N배
   - 게이지: `max` 기준
   - transaction mode pooler 도입 시: 시간 제한을 URL `options`에서 DB 역할 설정으로 이전, `max_prepared_statements` 0 초과(sizing-envelope 3.4)

## 대안과 기각 이유

- 인증 현행(검증 뒤 기록): 한도 10에 1대 40~48건, 3대 89~90건이 검증까지 도달
  - 판정: 기각(H1a, H1b)
- 인증 Redis 원자 카운터: ADR-0053 조건(DB 병목 측정) 0건, DB 한 문장으로 같은 원자성 확보, 기각
- 인증 예약 만료(예약 행 또는 예약 시각 열): 기각
  - 유령: 검증 중 시도 수 이하이고 성공, window 끝에 소멸
  - 측정 H1e: 유령 5는 보낸 수 이하, 성공 뒤 0, window 끝 뒤 오답 1회에 1
  - 비용: 예약 행은 ADR-0048이 기각한 sliding log 비용
- 인증 재예약(H1f 대안 b): 기각
  - 효과: 올바른 로그인 15건 모두 수용
  - 비용: 오답 90건 묶음 동안 같은 인스턴스 탐침 p99 중앙값 93 → 308 ms, 묶음 2.3배 지연
  - 비용: 거절된 오답도 200 ms씩 Tomcat 스레드 점유
  - 한계: 공격 중 오답 예약이 남아 재예약도 거절, 올바른 로그인 몰림 때만 유효
- 인증 성공이 자기 예약만 반환(카운터 미삭제): ADR-0048 결정 6(성공 시 해제) 변경, 정상 사용자가 앞선 오답을 window 끝까지 부담, 기각
- 결제 DB 트리거로 `PAID` 역전 차단(V13): 기각
  - 근거: H2a가 현행 jar 2대 200회에서 0회라 사전 규칙(H3b)상 미생성
  - 근거: 트리거 대상 역전이 측정 0건, 재조회가 시험 재현 경로 차단
- 결제 분산 잠금(Redis 등): 기각
  - 근거: ADR-0053 조건 0건
  - 근거: 행 잠금 아래 재조회가 순서 고정 시험의 역전 차단, 현행 jar 2대 200회와 수정 jar 2대 200회 모두 역전 0
- G1 새 fencing 토큰, location 쪽 토큰 검사: 기존 lease token이 order DB 쓰기 차단, 결과 무시 코드만 수정, 기각
- sweep session lock + "transaction pooling 금지" 제약: T2 pooler 권장과 충돌
  - 근거: transaction 범위 lock이 같은 상호 배제(직접 연결 실행 수 99.8~102.1%, 겹침 0), 기각
- sweep lease 행(새 표, migration): 시간 기반이라 엄밀한 배제 아님
  - 비용: 표와 migration 증가, transaction 범위 lock으로 충분
  - 판정: 기각
- 위 1~4 채택: EXP-118, 채택

## 결과

- 인증 주체 한도: 인스턴스 수와 무관하게 window마다 검증까지 가는 시도를 한도 이하로 차단
  - 대가: 한도 초과 동시 시도(올바른 비밀번호 포함)의 일시 거절, 검증 중 종료의 유령 예약
- 결제 결과 반영: 인스턴스 수와 무관하게 앞으로만 이동
  - 같은 JVM: `OwnerLockRegistry`가 중복 PayPal 호출 감소
  - 다른 JVM: `PayPal-Request-Id` 멱등이 흡수(EXP-118 P-N2: 요청 id 100개에 capture 호출 110~126건, 최종 상태 모두 `PAID`, `CAPTURED`)
- claim 결과: lease 펜스와 불일치 0건, "매입은 됐는데 재고는 풀림" 경로 0건
- 만료 sweep 락 연결: sweep 동안(시간 예산 2초 + 행 잠금 대기 5초 이내) idle in transaction으로 관측
  - xid 미획득으로 마감 worker 스냅숏 경계 미고정(S칸 idle in transaction 표본 150~156개 중 xid 보유 0)

## PayPal 멱등 의존

- 시점: 2026-11-28 추가, [ADR-0108](ADR-0108-paypal-request-id-reuse-limit.md)
- 중복 호출 수: 인스턴스 2대에서 요청 id 100개에 capture 호출 113, 112건(P-N2-base), 126, 110건(P-N2-fix)
- 중복 호출 수: 1대에서는 100건(EXP-118 P칸 표)
  - 흡수: 결제 결과 위반 0건
- 출처: `OwnerLockRegistry`는 JVM 안 잠금이라 같은 checkout의 두 요청이 다른 인스턴스로 향하면 둘 다 `CAPTURE_PENDING`에서 capture 단계 예약 가능(`PaymentServiceImpl.canExecutePhase`)
  - 결과: 같은 capture 요청 id 전송
- 의존: 이 흡수는 PayPal이 그 id를 기억하는 동안만 성립
  - 중복은 원 요청 진행 중(`CAPTURE_PENDING`)에 발생, 원 요청과의 간격이 capture 응답 시간 이내라 문서상 보관 기간(6시간~45일)보다 짧은 간격
  - capture는 전액에 `final_capture: true`라 보관 기간 경과 후 재전송도 `AUTHORIZATION_ALREADY_CAPTURED`로 거절(PayPal Payments v2 `x-errors`)
  - 중복 감소 guard(단계 예약 시 인스턴스 사이 claim)는 호출 수만 감소, 돈 정합성 변경 0건이라 미도입
- 보관 기간 경과 후 같은 id 재전송 경로와 엔드포인트별 보관 기간: ADR-0108
  - 돈이 두 번 움직이는 경로는 환불뿐, 첫 요청 뒤 30일 경과 시 재전송 0건

## 후속 결정 (2026-11-30)

- 당시: EXP-118 측정 시점에는 중복 provider call을 PayPal idempotency에 위임, 별도 claim guard 0건
- 이후: 사용자 요청에 따라 [D-210](../../00-governance/decision-log.md)과 [ADR-0120](ADR-0120-provider-phase-claims-across-instances.md) 채택
  - 새 jar: `payment_attempt` DB claim으로 같은 attempt의 provider mutation phase를 한 인스턴스만 실행
- 관계: 당시 "호출 수만 감소, 정합성 변경 0건" guard 기각을 대체
  - PayPal request ID: 만료된 claim, 응답 불명, 혼합 rolling 배포 구간의 금전 효과 보호 보조 장치로 유지

## 롤백

- 네 변경 모두 스키마 변경 0건, 이전 jar 재배포로 복귀
  - 되돌린 동안: "문제"의 세 결함 재발, transaction mode pooler 뒤에서 만료 sweep 겹침 또는 정지
- rolling 배포 중 old-new jar 혼재: `auth_subject_bucket.failures`는 한 시도를 한 번만 집계
  - 근거: old jar는 실패 뒤, new jar는 검증 전에 1 증가

## 재검토 조건

- 인증 거절 중 "한도를 넘는 동시 올바른 로그인" 민원 발생, 또는 한 주체 동시 로그인이 한도(10)에 닿는 클라이언트 발생: 성공 예약 별도 집계안 재측정
- 인스턴스 비정상 종료(OOM, `kill -9`) 하루 1회 초과, 또는 `subject-limit` 3 이하 축소: 유령 예약이 한도의 큰 몫이 되므로 예약 만료 재측정
- 결제 상태 역행 전이 발생(예: `PAID`에서 결제 재시도): "결제 상태는 앞으로만 간다"는 재조회 전제 붕괴, V13 트리거안 재측정
- pooler 도입 또는 T2(앱 6대) 도달: sizing-envelope 3.4 전제 세 가지를 해당 pooler 버전에서 재확인
- session 범위 advisory lock(`pg_advisory_lock`, `pg_try_advisory_lock`)의 운영 코드 재등장: transaction pooling 전제 붕괴

## 근거 보강

- 주장: 인증 예약 / 잠금 아래 결제 재조회 / lease 결과 응답 / transaction 범위 advisory lock 네 가드로 다중 인스턴스 공유 상태 보호
- 측정 환경/표본: EXP-118 단일 호스트, 실제 bootJar 2~3대 / PostgreSQL 18.6 / JDK 25, Tomcat 40 / Hikari 10 / `-Xmx512m`, A / P 칸 n=5, 결제 왕복 모드당 100회 / 합 200회, `kill -9` 3회
- 가정: rolling old-new jar 혼재, NTP 동기화, 검증 중 종료 시 예약 잔존(별도 만료 없음), 결제는 로컬 PayPal 스텁
- 공식/재계산: 동시 로그인 15건 − 한도 10 = 회차당 거절 5건(5회 모두); 요청 id 100개당 capture 호출 110~126건 = 중복 10~26%; `0/200` 역전의 95% 상한은 rule of three로 약 1.5%; session lock 겹침 15 / 19 / 24 / 잔존 1 대 transaction lock 겹침 0 / 잔존 0
- 신뢰도/한계: 측정(2~3 인스턴스 / 스텁 PayPal), 실제 PayPal / 운영 부하 `설계상 제외`(스텁 범위), 현행 jar 역전 0으로 V13 판별력 부족, 유령 예약 상한은 해당 인스턴스 검증 중 시도 수 이하
- 정본: [distributed-readiness](../distributed-readiness.md), [sizing-envelope](../sizing-envelope.md) §3.4, [external-capacity-review](../external-capacity-review.md) §4.4

## 검증 상태

- 네 가드: `측정`(EXP-118, bootJar 2~3대, PostgreSQL 18.6)
- V13 미생성: `계산`, H3b 사전 등록 규칙과 0/200 역전
- R-mix 칸: `설계상 제외`
- 실제 PayPal / 운영 부하: `설계상 제외`(스텁 범위)
- pooler / T2 전제: `운영 게이트`, 도입 시 재확인
