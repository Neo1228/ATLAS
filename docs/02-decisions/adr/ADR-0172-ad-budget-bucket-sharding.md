# ADR-0172: 광고 예산 버킷 hot row 경합과 샤딩

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1285](https://github.com/Neo1228/ATLAS/issues/1285), [ADR-0171](ADR-0171-ad-openrtb-bidding-and-budget-ledger.md), [EXP-195](../../03-experiments/EXP-195-ad-budget-hot-row-sharding.md)
- 관련 결정: [D-265](../00-governance/decision-log.md)

## 문제

- ADR-0171 예산 버킷은 `(campaign_id, budget_date)` 단일 row
- 같은 캠페인 입찰 집중 시 모든 입찰 트랜잭션이 같은 row의 조건부 UPDATE에서 직렬화
- 로컬 1000/s 60초 부하에서 입찰 지연 꼬리 확대, 기존 normal priority load shedding 상한(동시 12)의 503 shed 발생
- 기존 단일 버킷 실측: 59,953건 중 503 867건(1.44%), p95 4.45ms, 최대 187.1ms. shed rate는 시간 경과와 함께 상승
- 광고 예산 제어의 hot account 문제와 동일 유형. 정확성을 위한 단일 row 잠금이 입찰 처리량의 병목

## 결정

1. **캠페인, 날짜별 N개 예산 샤드**
   - `atlas.ad.budget-shards` 기본 8. `ad_budget_bucket` PK를 `(campaign_id, budget_date, shard_no)`로 확장(V45)
   - 한도 분배: `shardLimitWon = limitWon / shards + (shard == shards - 1 ? limitWon % shards : 0)`. 원 단위 정수, 모든 샤드 합계는 원래 일일 한도
   - 한도 0인 샤드도 행 유지. 하루 경계와 샤드 집합 고정
   - 예약 시작 샤드: `requestId + impId` 해시, 실패 시 다른 샤드 순회, 소액 예산은 마지막 샤드에 몰리므로 fallback으로 탐색
2. **예약 행이 샤드 소유**
   - `ad_bid_reservation.shard_no`에 성공 샤드 기록. 노출 과금, 패배 해제, 만료 회수는 원래 샤드 row만 갱신
   - 합계 불변식 유지: 모든 샤드 `spent_micros + reserved_micros <= limit_won * 1000000`, 합계 `spent`, `reserved`는 원장, 활성 예약 합계와 일치
   - 일일 예산 변경은 모든 샤드 한도를 CTE UPDATE로 변경. 한 샤드라도 지출, 예약 합계보다 작으면 호출자 트랜잭션 전체 rollback
3. **입찰마다 샤드 행 INSERT 금지**
   - 샤드 첫 측정에서 매 입찰 `ensureBuckets`의 `INSERT ... ON CONFLICT DO NOTHING`이 잔여 쓰기 경합으로 관찰. 정상 경로는 `reserve`만 호출
   - 샤드 행 부재 시에만 지연 생성. 날짜 변경 첫 입찰과 활성화 직후 담당
4. **설정, 운영**
   - `ATLAS_AD_BUDGET_SHARDS`로 조정하며 샤드 수 변경은 새 날짜부터 적용, 같은 날짜의 샤드 수 변경 금지(운영 전제)
   - 대사는 샤드 합계 사용. 기존 `reconcile` API 계약 유지

## 대안 비교

| 대안 | 장점 | 채택하지 않은 이유 |
|---|---|---|
| 단일 row 유지, DB pool, Tomcat thread 증설 | 코드 변경 0 | 입찰 증가 시 같은 row 잠금이 다시 한계. CPU, 연결만 증가 |
| 애플리케이션 분산 락 또는 단일 노드 리더 | 구현 단순 | 다중 인스턴스 처리량이 리더 1대로 제한, 장애 시 예산 잠금 위험 |
| Redis 예산 선차감 | 입찰 지연 감소 | DB 원장과 Redis 이중 상태, 장애 시 초과, 유실 복구 복잡. PostgreSQL 정본 유지 |
| 시간 슬롯(시간/분) 예산 분할 | 자연스러운 pacing | 현재 질문은 hot row 경합. 시간 경계의 노출, 예약 귀속 복잡, pacing은 후속 과제 |
| 샤드 + 미사용 샤드 탐색 | 정합성 유지, 구현 단순 | 샤드 편중 예약 시 해당 샤드 우선 소진 가능. 실측에서 총 한도 초과 0 |

## 결과

- 같은 코드, 샤드 수만 다른 1000/s 60초 대조: 1샤드 59,842건 중 503 1,947건(3.25%, p95 7.32ms) vs 8샤드 59,944건 중 503 151건(0.25%, p95 1.75ms)
- 기존 단일 버킷 구현: 59,953건 중 503 867건(1.44%, p95 4.45ms), shed rate 시간에 따라 상승
- 잔여 0.25% shed는 1000/s에서 후보 조회, 소재 조회, 예약 INSERT 등 공유 자원의 잔여 꼬리로 추정(분리 0건). 예산 샤드만으로 0건 단정 금지

## 외부 사례 참고

- [高并发场景下的账户余额扣减](https://juejin.cn/post/7623337233772806187): 단일 잔액 row 동시 차감의 직렬화와 정합성 트레이드오프
- [广告投放业务中的预算消耗控制策略](https://csyangchen.com/ad-budget-control.html): 일일 예산 상한, 균등 소진(pacing), 소진 완료를 분리한 예산 제어 문제
- [Meituan 광고 플랫폼 플레이북(2022)](https://tech.meituan.com/2022/03/03/Exploration-and-Practice-of-Advertising-Engine.html): 실제 광고 엔진의 예산 필터와 후보 평가 단계 분리
