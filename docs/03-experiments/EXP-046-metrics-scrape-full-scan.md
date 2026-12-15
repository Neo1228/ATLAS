# EXP-046: Prometheus 스크레이프가 유발하던 전체 스캔 제거

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**추적 이슈:** [#434](https://github.com/Neo1228/ATLAS/issues/434)

**상태:** 실측 + 코드 감사, 로컬, PostgreSQL 18.6

## 검증 상태

- 스크레이프당 쿼리 수: `계산`(Gauge 4+8+3+1=16, 코드 감사, 로컬 PostgreSQL 18.6)
- 수정 후 고정 쿼리: `계산`(2 ÷ 5 = 0.4 쿼리/s, 15초 창 6 쿼리)
- 실측 스크레이프 부하 / 지연: `설계상 제외`(코드 감사 근거, 대량 행 주입 측정은 이번 변경 범위 밖)
- 5초 staleness: `설계상 제외`(알람 임계값 판정 영향 0, 즉시성 조회는 별도 경로)
- `COMPLETED` 인덱스: `설계상 제외`(5초당 1회 고정, 수백만 행 규모에서 재검토)

## 왜 이 실험을 했는가

- "인프라 부하" 탐색 중 발견: **관측 경로 스스로의 부하 생성** 구조
- 사용자 트래픽 무관, 스크레이프 빈도 = DB 부하

## 발견

- 위치: `PaymentRecoveryScheduler` 생성자의 Gauge 등록

```java
for (PaymentRecoveryJobStatus status : values()) {
    Gauge.builder("atlas.payment.recovery.jobs", recovery, r -> r.count(status)) ...
}
for (PaymentRecoveryWorkStage stage : values()) {
    for (PaymentRecoveryJobStatus status : values()) {
        Gauge.builder("...stage.jobs", recovery, s -> s.count(status, stage)) ...
    }
    Gauge.builder("...stage.oldest_due_age_seconds", recovery, s -> s.oldestDueAgeSeconds(stage)) ...
}
Gauge.builder("...oldest_due_age_seconds", recovery, PaymentRecoveryService::oldestDueAgeSeconds) ...
```

- **Micrometer Gauge의 스크레이프마다 값 조회**

| Gauge 종류 | 개수 | 각각 실행하는 쿼리 |
|---|---:|---|
| 상태별 건수 | 4 | `COUNT(*) WHERE status = ?` |
| stage×상태 건수 | 8 | `COUNT(*) WHERE status = ? AND work_stage = ?` |
| stage별 최고 나이 | 3 | `MIN(available_at)` |
| 전체 최고 나이 | 1 | `MIN(available_at)` |
| **합계** | **16** | **스크레이프당 16 쿼리** |

## 왜 심각한가

- 세 요인의 중첩

1. **`payment_recovery_job` append-only**
   - `markApplied`: `status = 'COMPLETED'` 변경, 행 삭제 0건
   - 테이블 크기: 성공 결제 수에 비례한 영구 증가
2. **`COMPLETED`와 `work_stage` 조합 인덱스 부재**
   - `V38`: `PENDING` due job과 `NEEDS_REVIEW`만 인덱싱
   - 16개 중 상당수 순차 스캔
3. **`/actuator/prometheus` `permitAll`**
   - `ApiSecurityConfiguration`의 무인증 노출
   - 누구나 스크레이프 빈도 조절 → DB 부하 유발

- 결과: **업무 성공에 비례한 관측 비용 증가, 외부에서 임의 증폭 가능**

## 수정

### 1) 단일 집계 쿼리

- `PaymentRecoveryRepository.metricsSnapshot()`: 두 쿼리로 전체 충족

```sql
SELECT status, COUNT(*) FROM payment_recovery_job GROUP BY status;

SELECT work_stage, status, COUNT(*),
       COALESCE(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP - MIN(
           CASE WHEN available_at <= CURRENT_TIMESTAMP THEN available_at END)), 0)
FROM payment_recovery_job
GROUP BY work_stage, status;
```

- **16 쿼리 → 2 쿼리**
- 상태, stage 조합 수와 무관

### 2) TTL 캐시

- `PaymentRecoveryServiceImpl.metricsSnapshot()`: 5초 TTL 스냅샷 캐시
- 효과: 다중 스크레이퍼 중첩과 외부 폭주에도 **DB는 5초에 한 번** 읽기
- Prometheus 기본 스크레이프 주기(15초)보다 짧은 TTL → 신선도 유지

### 3) Gauge 바인딩

- Gauge 참조 대상: `PaymentRecoveryService`
- 값 읽기 경로: 캐시 통과

## 결과

| 항목 | 수정 전 | 수정 후 |
|---|---:|---:|
| 스크레이프당 쿼리 | 16 | **0 (캐시 적중)** |
| 5초 window 최대 쿼리 | 16 × 스크레이프 수 | **2** |
| 외부 스크레이프 폭주 영향 | DB 부하에 비례 | **5초당 2회로 고정** |

## 근거 보강

- 주장: Gauge 16개가 스크레이프마다 16 쿼리 실행, 단일 집계 2 쿼리 + 5초 TTL 캐시로 5초당 2회 고정; - 측정 환경/표본: 로컬 PostgreSQL 18.6, 코드 감사와 쿼리 수 계산, 스크레이프 부하 실측 0건, n 0건; - 가정: Micrometer Gauge가 스크레이프마다 조회, Prometheus 기본 스크레이프 주기 15초, 5초 TTL 내 다중 스크레이프의 캐시 공유; - 공식/재계산: Gauge 합계 4 + 8 + 3 + 1 = 16; 수정 전 15초당 16 ÷ 15 ≈ 1.07 쿼리/s(스크레이퍼 1개), 수정 후 2 ÷ 5 = 0.4 쿼리/s 고정; 15초 창 최대 갱신 15 ÷ 5 = 3회 → 3 × 2 = 6 쿼리/15초; - 신뢰도/한계: 쿼리 수는 코드 기준 확정, 지연 / DB 부하는 측정 0건, `COMPLETED` / `work_stage` 인덱스 미추가로 GROUP BY 스캔 잔존, 5초 staleness; - 연결: 관측 경로의 DB 비용은 [capacity-model](../02-decisions/capacity-model.md) §7, 스크레이프 폭주 대응은 [external-capacity-review](../02-decisions/external-capacity-review.md) §4.3; ## 한계 (정직하게)

1. **실측 스크레이프 부하 표본 0건**
   - 근거: 코드 감사와 쿼리 수 계산
   - 다음 단계: `payment_recovery_job` 대량 행 주입, 스크레이프 지연 측정
2. **5초 staleness 도입**
   - 운영 대시보드: 최대 5초 낡은 값
   - 알람 임계값 판정: 영향 0
   - 즉시성 조회: 별도 경로 요구
3. **`/actuator/prometheus` 비인증 유지**
   - 근거: 관측 스크레이퍼와의 계약 → 이번 변경 제외
   - 캐시 효과: 스크레이프 폭주의 DB 증폭 차단
   - 인증, 네트워크 제한: 별도 보안 작업
4. **`COMPLETED` 인덱스 미추가**
   - 단일 GROUP BY: 여전히 스캔
   - 빈도: 5초당 1회로 고정
   - 수백만 행 규모: 부분 인덱스 또는 카운터 테이블 요구

## 후속 후보

- `payment_recovery_job` 완료 행 아카이빙 또는 `(status, work_stage)` 부분 인덱스
- `/actuator/prometheus` 인증 또는 내부 네트워크 제한
