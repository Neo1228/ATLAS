# ADR-0039: 만료 sweep의 batch·시간 상한

- 상태: Accepted(구현 완료)
- 날짜: 2026-11-17
- 추적: [Issue #295](https://github.com/Neo1228/ATLAS/issues/295)

## 맥락

- `OrderServiceImpl.expireDueOrders`, `CheckoutPaymentServiceImpl.expireDueCheckouts`의 `@Scheduled(fixedDelay = PT1S)` 매 초 실행
- 두 job 모두 상한 없는 후보 조회 시작
- `OrderRepository.findExpiredOrderIds`: `order by checkoutExpiresAt, orderId`, `LIMIT` 부재
- `OrderRepository.findExpiredCheckoutIds`: `select distinct checkoutId … order by checkoutId`, `LIMIT` 부재
- 후보별 개별 transaction의 row lock, 상태 전이, 재고 해제, 쿠폰 해제 실행
- 작업량의 backlog 비례, 만료 시각 집중 구간(플래시 세일 종료, 여러 구매자 동시 이탈)의 한 tick 공유 scheduler thread 장시간 점유
- ADR-0031의 비용 측정: 만료 주문 300건 sweep 중앙값 ≈ 5.225 s, admission ticket 300건 ≈ 20.1 ms
- 주문 만료 1건당 약 17 ms, 1,000건 backlog의 단일 thread 약 17초
- `fixedDelay`의 이전 실행 종료 후 다음 실행 예약, backlog > tick 처리량 시 만료 영구 지연
- 미만료 주문의 재고 reservation 계속 점유, 이 지연의 "재고가 있는데 품절" 고객 불편 연결

## 결정

- 두 sweep의 후보 조회 상한, 한 tick 작업량의 batch 크기, 시간 예산 제한
- `ORDER BY … LIMIT :batchSize` 후보 조회, batch 기본값 100, 허용 범위 1–1,000
- 후보 처리 loop의 경과 시간 시간 예산(기본 2초) 초과 시 즉시 중단, 남은 후보 다음 tick 이월
- 두 상한의 `ExpirySweepPolicy` 값 객체 표현, 설정 키 `atlas.orders.expiry-sweep-batch-size`, `atlas.orders.expiry-sweep-time-budget` 노출
- 기존 poll 간격, 후보별 개별 transaction, 잠금 순서, 상태 전이 규칙 유지
- 이 변경은 작업량 상한만 추가

- batch만 설정 시 후보 1건의 비정상 지연(잠금 대기)에 한 tick 장시간
- 시간 예산만 설정 시 빠른 환경의 과다 후보 처리, 다른 scheduler job 지연
- 두 상한 병행의 서로 다른 실패 모드 차단

## 대안과 절충

- **Set-based 단일 UPDATE**: 후보 전체의 단일 SQL 만료 처리, 왕복 감소
  - 후보별 재고 해제, 쿠폰 해제, admission slot 반환, settlement 등 다른 모듈 호출 수반
  - 금전, 재고 부수 효과의 한 statement 이전은 별도 설계 필요, 미채택
- **별도 scheduler pool 추가**: thread 증가 시 tick 길이 동일, 만료 지연의 다른 job 전가
  - ADR-0031 제한된 pool 원칙 충돌
- **poll 간격 단축**: 처리량 아닌 빈도 증가, backlog 시 경합 증가
- **전용 작업 큐 도입**: 결제 복구(ADR-0038)와 같은 durable queue 이전
  - 만료는 `checkout_expires_at` DB 시각 기준 단순 조건, 별도 queue 이점 미미
  - backlog 관측 결과 필요 시 재검토

- 선택 방식의 비용: backlog 대량 시 만료의 여러 tick 분산
- 한 tick 최대 지연 bounded, 다른 만료 job, API thread 기아 배제

## 결과와 한계

- 한 tick 후보 수 `batchSize` 이하, 소요 시간 시간 예산 근처 절단, backlog의 tick별 감소
- 처리량(초당 만료 건수)의 후보 1건당 transaction 비용 결정, 이 ADR의 비용 감소 배제
- backlog 지속 유입 시 batch 확대, 만료 처리 별도 경로 이전의 후속 작업
- 시간 예산의 `System.nanoTime()` 기준, 후보 loop 진입 전 검사만
- 후보 1건 처리 시간이 예산보다 길면 그 tick의 예산 초과
- 측정은 EXP-079 로컬 합성 데이터 결과, 운영 부하 근거 아님

## 검증

- `ExpirySweepPolicy` 단위 테스트: batch, 시간 예산 허용 범위, 기본값
- `CheckoutBehaviorTest`: sweep의 설정 batch 크기 후보 조회 전달 검증
- `ExpiredOrderSweepIntegrationTest`: PostgreSQL 만료 후보 60건, batch 25 조회 시 정확히 25건 반환 검증
- EXP-079: 만료 60,000행과 미만료 60,000행
- 상한 없음 8.842 ms/613 buffers, `LIMIT 25` 0.055 ms/3 buffers
