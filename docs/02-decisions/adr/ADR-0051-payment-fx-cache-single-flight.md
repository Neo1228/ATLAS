# ADR-0051: 결제 환율 TTL 캐시와 단일 비행

- 상태: Accepted — 구현 추적: [#420](https://github.com/Neo1228/ATLAS/issues/420)
- 날짜: 2026-11-20
- 관련 결정: [ADR-0026](ADR-0026-paypal-sandbox-payments.md), [ADR-0030](ADR-0030-paypal-currency-boundary.md), [EXP-041](../../03-experiments/EXP-041-payment-external-fx-dependency.md)

## 문제

- 결제 PayPal authorization 시작 시 외부 환율 API(BOK ECOS) **동기** 호출, 캐시 부재
- 결제 1건당 외부 호출 1회, 지연이 결제 응답시간에 그대로 합산
- EXP-041: 80 ms 주입 시 p50 91.90 ms, 450 ms 주입 시 461.43 ms
- 외부 장애 → 결제 전면 중단

"핫 로우 경쟁" 가설은 측정으로 기각, `inventory_pool` 단일 행 UPDATE 32 client 194,219 tps. 병목은 DB가 아니라 요청 경로의 외부 의존

## 결정

1. 환율 조회 결과 **60초 TTL** 캐시(`atlas.payment.fx.cache-ttl`)
2. 캐시 미스 동시 다발 시 **외부 호출 1회**, 나머지는 결과 대기(단일 비행). 캐시만으로는 만료 직후 thundering herd 차단 불가
3. 외부 조회 실패 시 **마지막 정상값 최대 10분** 사용(`atlas.payment.fx.max-stale`), 초과 시 예외 → 결제 차단
4. 캐시는 프로세스 로컬로 시작, 공유 캐시는 replica 수와 호출량 측정 후 판단

## 왜 금전 정합성이 깨지지 않는가

- BOK ECOS 731Y001 **일 단위 고시**, 60초 TTL은 고시 주기보다 짧은 수준
- 결제 금액은 `PaymentAttempt.setFxSnapshot` **불변** 스냅샷 고정. 이후 모든 비교(`refundAmountWon`, 캡처 금액 검증)는 저장 값만 사용
- **캐시와 스냅샷은 다른 장치**
  - 캐시: "어떤 고시값을 지금 읽을지" 결정하는 일시 저장, TTL 경과 시 소멸
  - 스냅샷: 그 값을 결제 시도에 영구 고정, attempt 수명 동안 불변
- 코드 확인 구분
  - 결제 시작(`PaymentServiceImpl.performPhase` → `ensureFxSnapshot`): **캐시 경유** 외부 고시 조회 후 attempt 스냅샷
  - 환불(`PaymentServiceImpl` 라인 503, `krwToUsdCents(amountWon, attempt.getFxRateWonPerUsd())`): **캐시 미호출**, 저장 스냅샷만 사용. 외부 호출 부재
- 캐시 제거 시에도 기결제 건 환불 금액 불변, 캐시 TTL 증가 시에도 확정 결제 금액 불변
- 금전 정합성 근거는 캐시가 아니라 스냅샷 불변성

## 실패 경로

| 상황 | 동작 | 근거 |
| --- | --- | --- |
| 캐시 적중 | 외부 호출 0회 | EXP-041: p50 0.00 ms |
| 동시 콜드 스타트 | 외부 1회 | 단일 비행 테스트(8 스레드 → 1 호출) |
| 외부 실패, max-stale 이내 | 마지막 값 사용 + WARN | 결제 지속 |
| 외부 실패, max-stale 초과 | 예외 → 결제 차단 | 낡은 환율로 조용한 결제 배제 |
| max-stale < ttl 설정 | 기동 실패 | 설정 오류 조기 노출 |

## 대안과 trade-off

| 대안 | 채택하지 않은 이유 |
| --- | --- |
| 캐시 없이 외부 호출 유지 | 측정 지연 1:1 결제 합산 |
| 캐시만, 단일 비행 미적용 | 만료 직후 N개 동시 요청의 N회 외부 호출(측정으로 필요 확인) |
| 환율 DB 테이블 고정 배치 적재 | 새 테이블, 스케줄러, 장애 경로 증가. 60초 TTL로 동일 효과를 더 낮은 복잡도로 확보 |
| Redis 공유 캐시 즉시 도입 | 측정 없는 필요에 인프라 추가. replica 간 불일치는 스냅샷 불변성으로 금전 영향 부재 |
| 외부 실패 시 결제 차단(캐시 없음과 동일) | 외부 장애 = 매출 중단. 10분 staleness는 명시적 교환 |

## 실측: replica 배수 (EXP-041)

프로세스 로컬 캐시 비용 실측. 호스트에서 JVM, stub, k6 동시 실행, 같은 네임스페이스 측정

| 조건 | 결제 | FX 외부 호출 |
|---|---:|---:|
| 단일 인스턴스, TTL 내 | 3 | **0** |
| 단일 인스턴스, TTL 만료 후 | 1 | **1** |
| replica 2대, 각 1건 (같은 TTL window) | 2 | **2** (인스턴스별 1) |

단일 인스턴스 TTL 당 1회 접힘, replica 수만큼 배수. 계산 모델 관측 확인

## 공유 캐시 결정: 보류 (근거 명시)

| 선택지 | 상태 |
|---|---|
| 지금 Redis 도입 | **보류.** 측정 호출률은 `replica 수 / TTL` 수준, 운영 결제율과 quota 대비 위협 여부 판단 미완 |
| PostgreSQL 단일 행 캐시 | **후보.** 새 인프라 없이 공유 가능. 도입 시점 재비교 |
| 프로세스 로컬 유지 | **현재 선택.** 측정 절대값 소규모, replica 간 값 차이는 금전 영향 부재(스냅샷 불변) |

보류 근거: "측정 부재"가 아니라 "배수 확인, 운영 quota 대비 위협 판단 미완". `atlas.payment.fx.external` 지표로 replica 별 호출률 관측 가능 → quota 근접 시 도입

## 용량 가정

- 프로필: `P2` / `S2` — 결정 기준 프로필; 캐시는 프로세스 로컬, single-flight로 만료 직후 동시 호출 1회 수렴
- 실측: EXP-041 캐시 적중 p50 0.00 ms, 단일 인스턴스 TTL 내 결제 3건 외부 호출 0, replica 2대 각 1건이면 2회; 8스레드 동시 요청 → 1회
- 산정: 외부 호출률 `replica 수 ÷ TTL = 1 ÷ 60 ≈ 0.017/s`; `S2` 50 TPS 캐시 전 50/s 대비 약 3,000배 감소; 실패 시 max-stale 600초까지 마지막 값 사용
- 신뢰도: 측정(단일 / replica 2, stub 지연); 누락 가정: 외부 quota / 429, replica 3대 이상, 운영 결제율
- 상세: [capacity-claim-register](../capacity-claim-register.md#5-문서별-등록)

## 한계

- TTL, max-stale: 측정이 아닌 판단(고시 주기 + 결제 실패 허용 시간). 운영 분포로 조정 대상
- 프로세스 로컬 캐시의 replica 간 값 차이 최대 60초. 금전 영향 부재, 다만 미관측 시 "왜 다른 금액인가" 문의 대응 곤란
- replica 배수 측정 조건: 호스트 단일 머신, 낮은 결제율(vus=1). 높은 결제율에서 배수 유지 여부는 별도 측정 대상
- 외부 API quota, 429 동작: 미측정
