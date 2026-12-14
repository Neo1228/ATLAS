# ADR-0055: 극한 부하 경계 설정과 인프라 도입 gate

- 상태: Accepted — 실측 + 외부 사례 근거
- 날짜: 2026-11-20
- 관련 결정: [ADR-0053](ADR-0053-shared-infra-adoption-gates.md), [ADR-0054](ADR-0054-flash-sale-contention-removal.md)
- 관련 실험: [EXP-044](../../03-experiments/EXP-044-flash-sale-inventory-contention.md), [EXP-045](../../03-experiments/EXP-045-settlement-balance-index.md), [EXP-046](../../03-experiments/EXP-046-metrics-scrape-full-scan.md)
- 추적: [#434](https://github.com/Neo1228/ATLAS/issues/434)

## 배경

ADR-0053: 캐시, 브로커, 외부 락을 "측정된 병목 부재" 이유로 보류. 다만 그 측정들은 **저부하** 조건. "대충 맞다"는 가정 위 인프라 불필요 결론은 방법론적 결함

이 ADR은 극한 부하 가정의 재질문: **무엇이 먼저 무너지는가?** 외부 사례(인도, 중국 하이퍼스케일) 근거의 경계 설정

## 확인된 결함과 근거

| 결함 | 확인 방법 | 근거 |
|---|---|---|
| 예약마다 중복 `FOR UPDATE` | 실측 (EXP-044) | 128 동시에서 tps 460 정체, p50 264ms |
| `sellerBalance` 전체 스캔 | EXPLAIN (EXP-045) | 2,936 버퍼 → 인덱스 4 버퍼 |
| 스크레이프당 16개 `COUNT(*)` | 코드 감사 (EXP-046) | 비인증 경로가 DB 부하를 조절 |
| PayPal 토큰 요청 타임아웃 부재 | 코드 감사 | OAuth 경로 무한 대기 여지 |
| JPA 경로에 DB 타임아웃 부재 | 코드 감사 | `query-timeout` 은 JdbcTemplate 만 |
| Tomcat 200 : Hikari 10 | 설정 부재 | 20:1 대기 |

## 핵심 통찰: "실패 배출 속도"

핵심 계산: **대기 상한 = 실패 배출 속도**

```text
배출 가능 rps = Tomcat 스레드 수 / connection-timeout(초)
200 스레드 / 5초 = 40 rps
```

5초 상한에서 40 rps 초과 굶는 요청 유입 시 Tomcat accept queue(기본 100) 충전, **503이 아닌 TCP reset** 송출. 클라이언트 재시도 → 증폭

500 ms 하향 시 같은 200 스레드로 400 rps까지 정상 503 반환. 스레드 40 축소 시 40/0.5 = **80 rps** 정상 거절 능력 유지, 스레드 낭비 제거

## 결정

### 1) 스레드와 커넥션 정합 (인프라 아님, 설정)

Tomcat `max-threads: 40`(Hikari 10 × 4)

근거: [HikariCP pool sizing](https://github.com/brettwooldridge/HikariCP/wiki/About-Pool-Sizing) — "작은 풀 포화와 스레드 대기", 4코어+1디스크 9~10. [PostgreSQL wiki](https://wiki.postgresql.org/wiki/Number_Of_Database_Connections) — TPS ~50 커넥션 정점 후 하락

**ATLAS Hikari 10은 이미 올바른 값.** 잘못된 것은 반대편(스레드 200)

### 2) 커넥션 대기 상한을 500ms 로 (인프라 아님, 설정)

위 "배출 속도" 계산 근거. 정상 DB 작업 수 ms이므로 500 ms 대기는 이미 과부하 신호

### 3) 서버 측 타임아웃 (인프라 아님, 설정)

`statement_timeout=30s`, `idle_in_transaction_session_timeout=60s`를 JDBC URL options로 적용. `query-timeout`의 JPA 경로 미적용 때문

### 4) 중복 직렬화 제거 (ADR-0054)

### 5) 전체 스캔 제거 (EXP-045, EXP-046)

## 인프라는 왜 아직 도입하지 않는가

세 후보 모두 **측정 임계값 미도달**

| 후보 | 임계값 | 현재 상태 | 판정 |
|---|---|---|---|
| 공유 캐시 (Redis) | ECOS quota 80% 또는 429 | FX 초당 0.033회 | 미도달 |
| 메시지 브로커 | due job 나이 60초 초과 15분 | 복구 큐 정상 | 미도달 |
| 외부 락 | 2대 이상 same-owner 대기가 latency 예산 초과 | DB 방어선 작동 (동시 8건 → attempt 1개) | 미도달 |

**경계 설정으로 40~175% 개선 선확보.** 인프라 선도입 시 개선 원인 오귀속

## 인프라가 필요해질 조건 (구체적으로)

### 재고 버킷 (분할)

Alibaba 分桶 사례: SKU 1개를 N개 버킷으로 분할, 쓰기 경합 분산

**ATLAS 현재 상한:** 단일 행 조건부 UPDATE 로컬 약 600~900 tps(EXP-044). Alibaba 단일 행 MySQL UPDATE **~500 tps**

**도입 조건:** 특정 SKU 피크 쓰기 **지속 500 tps 초과**, 매출 손실 연결 시. 버킷의 신규 문제:

- **과판매**: 예약 버퍼 설정, 버퍼 미만 즉시 품절
- **단편화**: 버킷 잔량 < 최소 주문 단위 시 해당 재고 판매 불가. 버킷 크기 ≥ 최대 주문 수량 필수, 단편 버킷은 DB 환원 소진
- **불변식**: `SUM(bucket.available) + SUM(reserved) == initial_capacity - claimed` 대조 작업 검증(JD 사례)

### Redis 사전 차감

JD 사례: Redis 예약 쓰기 수신, DB 회계만. 불변식 `DB.available == Redis.available + Redis.reserved` 대조 작업 확인

**도입 조건:** 버킷으로도 부족 시. **대조 작업과 보상 체인** 필수, JD도 "단기 일관성 희생" 명시

### 서킷 브레이커

**주의:** Zalando 사례 — 단순 half-open 서킷 브레이커는 **닫힘 순간 모든 대기 트래픽 동시 도착**으로 재개방(3초 주기 진동). 1분 평균 CPU로 미검출

**도입 조건:** PayPal 장애 빈발 + **점진 복구**(33%/67%/100%)와 사전 스케일 동시 설계 시

### 재시도 정책

현재 PayPal 호출 자동 재시도 부재(`PayPalRestClient` 주석). **AWS 원칙 일치**: 재시도는 한 계층, 멱등 연산만

**도입 조건:** 재시도 추가 시 full jitter(base 50~100 ms, cap 2 s), 재시도 예산 10%, 총 예산 10초. 다계층 재시도 시 3^5 = 243배 증폭

## 측정하지 못한 것 (정직하게)

- **HTTP 계층 포함 극한 부하 측정 0건.** EXP-044는 서비스 계층만 측정. Tomcat 설정 변경 효과 측정 전
- **다중 replica 경합**: 단일 노드만 측정
- **`payment_recovery_job` 대량 데이터 스크레이프 지연**: 쿼리 수만 집계
- **PostgreSQL 커넥션 정점**: 인용 ~50은 출처 값, ATLAS 직접 측정 0건

## 참고 사례 요약

| 사례 | 관찰 | ATLAS 적용 |
|---|---|---|
| Taobao 大秒 | 단일 SKU 쓰기 1,500 tps, 앞단 600k QPS. 계층적 검증 funnel | 읽기는 낡아도 되고, **쓰기만 강한 일관성** |
| Alibaba 단일 행 UPDATE | ~500 tps 상한 | ATLAS 600~900 tps 는 이미 그 범위 |
| JD 재고 예약 | Redis 쓰기 + DB 회계 + 대조 작업 | 버킷/사전차감 시 필수 |
| Meituan 결제 | 트랜잭션 안 외부 호출 = "위험도 5성" | ATLAS 는 이미 provider 를 밖에서 호출 |
| Mayur (인도) | 2.4초 결제 호출을 트랜잭션에 넣어 풀 고갈, DB CPU 4% | 같은 위험 형태. `idle_in_transaction` 상한이 자동 방어 |
| Flipkart Big Billion Days | 락 경합이 CPU 보다 먼저 스레드 고갈 | 상한을 둔 gate와 즉시 거절(fast-fail) |
| Zalando | 서킷 브레이커 진동 | 점진 복구 없이 브레이커 도입 금지 |

## 결제 정합성: exactly-once 부재

외부 사례 조사 최일관 결론. Razorpay, PhonePe, Paytm, Alipay(Antom) **모두** 같은 구조

> **at-least-once 전달 + 멱등 키 + 권위 있는 상태 조회 + T+n 명세 대조**

exactly-once 제공처 부재. "provider 성공, 클라이언트 실패 관측" window은 **프로토콜이 아니라 대조 작업으로** 종결

### ATLAS 의 현재 상태

| 요소 | 상태 |
|---|---|
| provider 호출을 DB transaction 밖에서 | **적용** (`performPhase`) |
| 고정 request-id 펜싱 | **적용** (`phaseRequestId` 비교) |
| 권위 있는 상태 조회 | **적용** (reconcile, `AUTHORIZATION_PENDING`/`UNKNOWN`) |
| T+n 명세 대조 | **부분 적용** (`PayPalBalanceReport*` 수집, 로컬 원장 diff와 보정 경로 부재) |

ATLAS는 4개 중 3개 기확보. 빠진 것은 **명세 대조 diff와 보정**

### 다음에 만들 것 (우선순위)

1. **로컬 원장 vs provider 명세 diff**
   - 분류 셋: local-only(우리 charge 기록/provider capture 실행 없음), provider-only(provider charge/우리 누락), 금액/수수료 불일치
   - Antom 3단 보고서(거래 상세/정산 상세/정산 요약) 참조 스키마
2. **diff 보고 + 보정 필수**
   - JD 모델의 경보, 캐시 무효화, **수량 정정** 단계 적용
   - 정정 자체는 멱등·감사 가능 연산

### PhonePe 의 규칙 (가장 강한 형태)

> 상태 조회 API가 진실의 원천, 콜백은 편의이며 미도착 가능. **최종 결과 수신 전 주문 실패 표시 금지, 같은 주문 새 결제 요청 금지.**

폴링 스케줄: 요청 성공 후 ~5초, 3~5초 간격, 만료 시점 최종 확인, 이후 **15분 간격 백그라운드 대조**(영원 폴링 없음)

### GitHub 사례의 교훈

조사 최대 단일 숫자는 처리량이 아니라 **GitHub 웹훅 20만 건 유실**. 큐 TTL < 장애 시간으로 손실

> ATLAS가 post-commit 작업 큐 추가 시 TTL 기준은 정상 지연이 아니라 **감당 가능한 최악 장애 시간**

## 검증 상태

- 측정: EXP-044 128 동시 tps 460 정체, EXP-045 버퍼 2,936 → 4, EXP-046 스크레이프당 `COUNT(*)` 16
- 계산: 배출 rps = 200 스레드 / 5초 = 40 rps, 500 ms에서 400 rps, 스레드 40에서 80 rps
- 가정: PostgreSQL 커넥션 정점 ~50은 외부 출처 값
- 설계상 제외: HTTP 계층 포함 극한 부하, 다중 replica 경합, `payment_recovery_job` 대량 스크레이프 지연
- 추가 검증: [#434](https://github.com/Neo1228/ATLAS/issues/434), EXP-044/045/046
