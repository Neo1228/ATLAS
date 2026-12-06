# ADR-0125: 공개 검색 1초 공유 캐시 채택

- 상태: Accepted(2 인스턴스 arm 클린 window 2회 로컬 측정; 1 인스턴스, 수정 전 arm은 `추가 검증`(#820))
- 날짜: 2026-11-30
- 관련:
  - [#820](https://github.com/Neo1228/ATLAS/issues/820)
  - [EXP-139](../../03-experiments/EXP-139-flash-sale-catalog-read-path.md)
  - [ADR-0109](ADR-0109-shopping-assistant-and-ctype-independent-search.md)
  - [ADR-0053](ADR-0053-shared-infra-adoption-gates.md)
  - [EXP-035](../../03-experiments/EXP-035-single-node-limit-and-horizontal-scaling.md)
  - [EXP-038](../../03-experiments/EXP-038-scale-out-limits-and-infra.md), D-215

## 결정

**검색도 1초 공유 캐시 대상. replica, 앱 증설은 후속.**

- 캐시 없음: 완료 24,117/60,000(2회째 18,887/60,000), p95 7.7~9.7초
- 캐시 적용: 완료 60,003과 60,001/60,000, p95 2.0/5.2/7.1–2.4/6.1/11.5 ms

1. **공개 검색을 공유 캐시 대상에 포함.**
   - `isPublicRead`에 검색 전용 분기 → `q`, `minPriceWon`, `maxPriceWon`, `limit`만 허용
   - 응답 정책은 목록, 상세와 같은 `public, max-age=0, s-maxage=1`
   - 인증 헤더, 쿠키가 있는 요청, 미지원 파라미터, 4xx/5xx는 지금처럼 `no-store`
   - 검색 결과는 사용자별 데이터가 아니며, 시간 경계 판매가는 기존 1초 상한 정책 그대로 적용
2. **ETag/304 미도입**
   - 조건부 GET: 본문 전송만 절감, 원본의 인가, 직렬화, DB 작업 불변
   - 이 폭주에서 필요한 것은 원본 요청 자체의 제거, 1초 공유 TTL과 `proxy_cache_lock`이 그 역할을 이미 수행 중
3. **읽기 replica, 앱 증설 미선행.**
   - EXP-035의 3대와 EXP-139의 A3(2대, 캐시 없음): 앱을 늘려도 PostgreSQL이 상한이면 완료율 상승 0건
   - A3 수치: 완료 31.5–40.2%(클린 window 2회), PostgreSQL 평균 169–206%, 최대 203–235%, 앱 CPU 각 2코어의 약 44~46%
   - 같은 2대에 캐시를 더한 A4가 목표를 만족(p95 2.0/5.2/7.1–2.4/6.1/11.5 ms, PostgreSQL 평균 20.6–20.8%)
   - replica, 증설은 ADR-0053 gate와 별도 측정이 필요한 후속 후보로 유보
4. **설정과 마이그레이션 미추가**: 새 환경 변수 / config key / Flyway migration 0건, 엣지 캐시는 기존 `edge-cache` profile 유지

## 근거

### 문제

- 공개 카탈로그 읽기에는 이미 두 가지 수단이 적용된 상태
  - 응답 헤더: 공개 GET 200에 `Cache-Control: public, max-age=0, s-maxage=1`(#399, #404)
  - 목록: `product_listing_projection`에서 채널, 카테고리를 읽는 구조(V45)
- 그러나 `PublicReadCacheHeaderWriter`의 공개 경로 판정은 목록 / 상세 / 리뷰 / 캠페인만 나열 → 검색 엔드포인트(`GET /api/products/search?q=`, #748)는 그 뒤에 추가돼 상세 정규식 `^/api/products/[^/]+$`에 걸리는 상태
- 검색은 `q` 파라미터를 갖기 때문에 `no-store`가 되고, 엣지 캐시(`catalog-edge-cache`, 옵트인)를 켜도 검색만은 매 요청이 원본과 PostgreSQL로 전송
- 이 ADR: 플래시 세일 읽기 폭주에서 빈칸 크기를 재고, 세 수단(HTTP 캐시/ETag / 투영 읽기 / replica / 앱 증설)을 같은 조건에서 비교
- 가장 싼 수단만 적용

### 확인한 근거와 수치

| 근거 | 확인된 사실 | 이 결정에서 주장하지 않는 것 |
|---|---|---|
| 코드, 이력 | 캐시 판정기 #560(디렉터리 개명) 이후 불변, #748에 검색 추가 | 검색 의도적 제외 근거는 `가정`(이력상 누락으로 해석) |
| EXP-139 (2대 클린 window 2회, 2026-12-01·12-02) | 1,000 rps 60초: 완료 24,117/60,000 → 60,003/60,000, 2회째 18,887 → 60,001 | 1 인스턴스와 수정 전 엣지 arm은 `추가 검증`(#820), 반복 2회. 운영 검색어 분포의 HIT 비율은 주장 범위 밖 |
| EXP-035 (기존) | 60 rps p95 72 ms, 120 rps 1,820 ms, 드롭 52% | EXP-035의 검색 SQL은 이후 개선(EXP-126/135). 그 절대값의 현재 코드 상한 적용은 배제 |
| EXP-038 (기존) | 목록/검색/상세 p95 13/9/6 ms(각 2,400요청) | 그 부하가 플래시 세일 폭주와 동일 분포 가정 배제 |
| 캐시 정책 | 인증, 쿠키, 4xx/5xx `no-store`, 엣지 bypass, TTL 1초 | 캐시가 로그인 사용자의 읽기를 덮는다는 주장 배제. 그 경로는 계속 원본 |

- EXP-139 상세: 캐시 없이 PostgreSQL 평균 169~206%, 클라이언트 p95 7.7~9.7초, 오류 4.6~8.2%
- EXP-139 캐시: 검색 HIT 17,115와 17,117 / MISS 20 / p95 2.0/5.2/7.1~2.4/6.1/11.5 ms / 오류 0~0.042% / PostgreSQL 평균 20.6~20.8%
- EXP-139 load1: arm 시작 7.67/6.65와 7.20/7.42, window 종료 5.59/5.79로 오염 표시 0건
- EXP-035 상세: 앱 2 vCPU, PostgreSQL 2 vCPU에서 읽기 혼합. PostgreSQL이 200%(2코어 상한)에 포화, 앱 replica 3대는 같은 DB에서 오히려 처리량 감소
- EXP-038 상세: 고부하 실패 원인은 특정 쿼리가 아니라 Hikari 대기
- 캐시 정책 상세: `proxy_cache_lock`으로 동시 MISS 병합, TTL 1초의 근거는 시간 경계 판매가

## 대안

| 대안 | 판단 |
|---|---|
| 공개 검색에 1초 공유 캐시(채택) | ✓ 가장 싼 수단. 코드 한 분기와 테스트, 새 인프라 0건 |
| ETag, `If-None-Match` 304 | ✗ 기각. 원본 DB 작업이 그대로라 포화 지연 효과 0. 대역폭 절감은 이 병목의 목표와 무관 |
| 투영 테이블에 검색 결과나 SKU까지 확장 | ✗ 이번 범위에서 기각. 검색 비용은 trigram 후보와 점수화 |
| 앱 2대 + nginx | ✗ 기각. A3 PostgreSQL 169–206%, 완료 31.5–40.2%, A4가 목표 충족 |
| 읽기 replica 추가 | ✗ 보류. 새 인프라, ADR-0053 gate 통과 실패 |
| 캐시 TTL 연장(예: 30초) | ✗ 기각. 판매가 경계를 넘는 stale 가격 생성 가능성이 있어 기존 1초 정책 유지 |

- 캐시 TTL 연장: 판매가 경계를 넘는 stale 가격 생성 가능성 → 기존 1초 정책 유지

## 재검토 조건

- 엣지 캐시 HIT 비율이 검색에서 50% 아래로 떨어지거나, 원본 검색 rps가 검색어 종류 수의 4배를 넘으면 캐시 키, TTL, 분포를 재검토
- 판매가 경계(세일 시작, 종료) 직후 가격 민원이나 잘못된 가격 표시가 관측되면 1초 TTL 정책과 `stale` 금지를 재검토
- 로그인 사용자 읽기 비중이 익명보다 커져 원본이 다시 포화되면 ADR-0053 gate로 재판정
- 판정 항목: 인증 읽기 캐시 가능 여부(개인화 여부), replica, 커넥션 예산

## 참고 자료

- [ADR-0109](ADR-0109-shopping-assistant-and-ctype-independent-search.md): 공개 검색의 관련도, 비용
- [ADR-0053](ADR-0053-shared-infra-adoption-gates.md): 공유 인프라 도입 gate
- [EXP-035](../../03-experiments/EXP-035-single-node-limit-and-horizontal-scaling.md), [EXP-038](../../03-experiments/EXP-038-scale-out-limits-and-infra.md), [EXP-139](../../03-experiments/EXP-139-flash-sale-catalog-read-path.md)

## 검증 상태

- 2 인스턴스 캐시 처리량: `측정`(EXP-139, 1,000 rps 60초, 클린 window 2회)
- 1 인스턴스 / 수정 전 엣지 arm: `추가 검증`(#820)
- 운영 검색어 분포 HIT 비율: `가정`(실측 분포 부재, 주장 범위 밖)
- 인증 읽기 / 개인화 경로: `설계상 제외`(계속 원본, 캐시 대상 아님)
- 공유 캐시 도입: `운영 게이트`(ADR-0053 gate, 실트래픽 포화 관측)
