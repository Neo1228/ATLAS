# ADR-0089: 반품 요청 기간과 검수 마감

- 상태: 채택(제안 PR, 병합은 통합 담당)
  - 7일, 5영업일: **가정**, "바꿀 조건" 발생 시 재결정
- 날짜: 2026-11-25
- 관련: [ADR-0085](ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [ADR-0083](ADR-0083-admission-operational-values-and-lock-failure.md)(설정 record 패턴), [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md)
- 관련 실험: [EXP-068](../../03-experiments/EXP-068-stage-evidence-map.md), [EXP-093](../../03-experiments/EXP-093-return-window-and-inspection-deadline.md)
- 추적: [Q-010](../../01-requirements/requirements-index.md#assumptions-and-open-questions), [D-155](../../00-governance/decision-log.md), [D-159](../../00-governance/decision-log.md), [Issue #649](https://github.com/Neo1228/ATLAS/issues/649)

## 문제

- ADR-0085의 반품 기간 7일과 검수 기한 5영업일: 결정 완료, 코드 미강제
- `origin/main`(82345acd) 기준선 시험(EXP-093)
  - 대상 시점: 배송 후 1일, 6일 23:59:59, 7일
  - 대상 시점: 7일+1초, 8일, 30일, 400일
  - 결과: **7건 모두 수락**
- 검수 기한 구현 부재 → 수령 후 검수 미루는 반품 미관측
- 결과: 환불 책임의 시간적 미폐쇄, 규칙의 시험 부재

## 사실 (라벨: 측정 / 코드 읽기 / 가정)

- **측정(로컬, 결정적)**
  - 기준선 수락 7/7
  - 변경 후 수락 3/7(1일, 6일 23:59:59, 7일 정확히)
  - 거절 4/4(7일+1초 이후), 거절 뒤 `order_return` 행 0([EXP-093](../../03-experiments/EXP-093-return-window-and-inspection-deadline.md))
- **코드 읽기: 새 컬럼과 migration 불필요**
  - 반품 줄마다 `resolveShipment`가 정확히 하나의 배송 완료 출고 선택
  - 출고 행 `delivered_at`: `status='DELIVERED'`이면 NOT NULL(`order_shipment_timestamps_check`)
  - 수령 시각 `order_return.received_at`: 이미 저장
- **코드 읽기: 주문 단위 게이트**
  - 주문 전체 `fulfillment` DELIVERED 필요(기존 규칙)
  - 분할 출고 주문: 마지막 출고 도착 후 반품 개시
- **가정**
  - 7일, 5영업일: 외부 정책과 법정 청약 철회 기간 근거 `가정`(ADR-0085와 동일)
  - 공휴일 달력: 부재
  - 기준 시간대 Asia/Seoul: 통화 원화, 환율 공급자의 한국 달력 사용에 기반한 가정

## 대안

- **A. 아무것도 안 함**
  - 비용: 0
  - 위험: 환불 책임 무한, 규칙 미시험
  - 판단: 기준선 7/7 수락 → 기각
- **B. 요청 기간 거절 + 검수 초과 표시와 gauge(선택)**
  - 비용: 설정 record 1개, 서비스 검사 1곳, 응답 필드 2개, gauge 1개
  - 위험: gauge 관측 공백 시 방치
  - 판단: 거절은 설정으로 되돌리기 가능하고 금전 미생성, 표시는 상태 불변
- **C. 검수 초과 시 자동 승인(PASSED 간주)**
  - 비용: 스케줄러, 상태 전이, 환불 호출
  - 위험: Seller 확인 전 물건의 환불, provider 호출이라 되돌리기 곤란
  - 판단: 기각
    - Steel-man: 구매자 대기와 Seller 방치의 확실한 차단
    - 반박: 이득은 Seller 검수 주도권 정책 결정, 오분류 환불은 돈이 먼저 나간 뒤 발견
    - 원칙: 사람의 결정 기록 없는 자동 환불 배제
- **D. 검수 초과 시 자동 환불**
  - 비용과 위험: C와 동일, C보다 큼(검수 결과 없이 금액 확정)
  - 판단: 기각, 같은 이유
- **E. 기준 시각을 주문 단위(마지막 출고 `fulfillment.delivered_at`)로**
  - 비용: 코드 감소
  - 위험: 먼저 도착한 출고의 7일이 마지막 출고 기준으로 연장
    - 같은 주문 두 줄의 결과 동일 요구 → 분할 출고 시험이 두 안 미구분
  - 판단: 출고 단위가 정직(반품 줄은 이미 출고에 결합), EXP-093 H4가 두 안 구분 → 기각
- **F. 기간을 DB 제약, trigger로 강제**
  - 비용: migration, 시간 의존 trigger
  - 위험: 시험 곤란, Clock 주입 우회
  - 판단: 앱 서비스가 주문 행 잠금 안에서 시계 판독 → 기각
- **G. 검수 기한을 ADR-0085대로 `inspection-deadline: P7D`(달력일 근사)**
  - 비용: 영업일 계산 0
  - 위험
    - 5영업일 = 평일 수령 시 달력 7일(계산 확인)
    - 토요일 수령 6일, 일요일 수령 5일
    - 3영업일 조정 시 달력 3일과 월, 화, 일 수령에서만 일치, 수~금 수령은 5일
    - "조정 가능한 값" 전제와 달력 근사 불일치
  - 판단: **속성 이름보다 의미 선택**
    - Steel-man: ADR-0085와 이름 일치 시 SSOT 단일, 5일에서 거의 동일
    - 반박: 규칙 20줄, 시험 표 완결
    - 결과: 속성 `inspection-business-days`(정수)로 변경, 이 ADR이 ADR-0085의 해당 속성 이름 대체
- **H. 기간을 달력일 자정(7일째 23:59:59 KST)으로**
  - 비용: 사용자 설명 용이
  - 위험: 시간대별 마감 변동, 배송 시각 무관 최대 24시간 오차
  - 판단: 기각, 168시간 정확(시간대 무관) 채택
    - Steel-man: 구매자의 "7일째까지" 이해
    - 필요 시 `window` P8D 조정

## 결정

1. **반품 요청 기간**
   - 기준: 반품 줄이 속한 출고의 `delivered_at`부터 `atlas.order.return.window`(기본 `P7D`, 정확히 168시간)
   - 경계 포함: `요청 시각 <= delivered_at + window`
   - 비교: 마이크로초 절사한 같은 `now`
   - 한 줄이라도 기간 밖이면 요청 전체 거절(부분 저장 없음)
   - 거절: HTTP **409**, 오류 코드 **`RETURN_WINDOW_EXPIRED`**(CONFLICT와 같은 상태 코드, 코드 별도)
   - 같은 idempotency key 재전송: 기간 검사보다 **먼저** 기존 반품 반환(응답 유실 뒤 재시도 보호)
   - 시계: 주문 행 잠금 획득 **후** 트랜잭션 안에서 판독
2. **검수 마감**
   - 기준: `received_at`의 `atlas.order.return.business-zone`(기본 `Asia/Seoul`) 달력 날짜
   - 마감일: `atlas.order.return.inspection-business-days`(기본 5)영업일 뒤
   - 마감 시각: 마감일 다음 날 00:00(**배타적 끝**)
   - 영업일: 월~금, **공휴일 미지원**(공휴일 포함 시 마감 조기, 알림 조기)
   - 수령일 주말: 다음 월요일이 1영업일
   - 초과 기준: 마감 시각 정각
   - 기준 시각: 수령 시각 → 환불 송금 실패 뒤 재검수에도 마감 불변
3. **초과 처리: 표시와 집계만**
   - 판매자 반품 목록 응답: `inspectionDueAt`, `inspectionOverdue`(RECEIVED이고 마감 이후일 때만 true)
   - 운영자 gauge: `order.return.inspection_overdue_count`(label 없음, 1분 주기)
   - 불변: 상태 미변경, 자동 승인과 자동 환불 미생성, 늦은 검수 미차단, 늦은 검수의 환불 금액 동일
   - 자동 승인과 자동 환불: 이 ADR 범위 밖, 별도 ADR에 사람의 결정 기록(누가 어떤 근거로) 선행
4. **설정: 범위 검증 record**(`ReturnPolicy`, `AdmissionLimits` 패턴)
   - 범위: 기간 PT1H~P365D, 영업일 1~30, 시간대 필수
   - 위반 시 기동 실패
   - 롤백 스위치: `atlas.order.return.window-enforced`(기본 true)
     - 끈 상태에서도 값 범위 검증(재활성 시 기동 실패 방지)
   - 속성 판독: 기동 시 1회 → 변경 시 재배포(재시작) 필수
   - 기본 yml과 코드 상수 일치: `ReturnPolicyDefaultsTest` 확인
5. **migration 미생성**: 필요 컬럼 기존재(위 사실)

## 알려진 한계 (결정하지 않은 것)

- **분할 출고와 주문 단위 게이트**
  - 반품 개시: 주문 전체 배송 완료 시(기존)
  - 문제: 출고 A 도착, 마지막 출고 B가 7일 초과 후 도착 → 개시 시점에 A 기간 종료, A 줄 반품 불가
  - 출고 단위 게이트 전환: 이 PR 범위 밖, 별도 이슈 후보
- **REQUESTED 상태의 반품은 기간 미적용**
  - 기간 적용 범위: 요청에만
  - 문제: 요청 뒤 구매자 미발송 또는 Seller 수령 확인 부재 시 수량 무기한 점유
  - 수령 기한: 결정 전
- **공휴일**: 미지원, 공휴일 포함 시 초과 알림 선행(보수적 방향)
- **gauge 확인 주체**: 저장소에 Prometheus 알림 규칙 부재(`observability/`에 scrape 설정만)
  - gauge 값 출력과 임계값 호출 주체 결정 전
- **배송 완료 시각 신뢰**
  - `delivered_at` 기록 주체: Seller 호출
  - Seller 처리 지연: 구매자 기간 시작 지연(구매자 불리 없음)
  - 앞당김: 불가(서버 시계)

## 검증 상태

- 기준선 / 변경 후 경계: `측정`(EXP-093, 7/7 수락, 3/7 수락, 4/4 거절)
- 규칙 변이 12개 검출: `측정`(EXP-093)
- 경계 동시 경합 / 롤백 드릴: `측정`(n=30)
- 영구 시험: `측정`(`ReturnPolicyTest`, `OrderReturnWindowIntegrationTest` — 경계 -1초, 정확히, +1초, HTTP 409, 같은 key 재전송)
- 7일, 5영업일, 공휴일: `가정`(외부 정책 근거, 공휴일 달력 부재)
- 분할 출고: `측정`(`OrderReturnWindowIntegrationTest` — 출고별 기간 판정, 혼합 요청 전체 거절)
- REQUESTED 기간 미적용: `측정`(같은 시험 — 기간 경과 뒤에도 수령·검수 지속)
- gauge 값·갱신: `측정`(같은 시험 — `inspection_overdue_count` 0에서 2, 1)
- gauge 알림 전달, 임계값, 확인 주체: `설계상 제외`(Prometheus 알림 규칙 부재, 운영 규칙 범위)

## 위험과 감지

| 실패 양상 | 감지 |
| --- | --- |
| 정상 반품 차단(시계 오차, 기준 시각 오해) | `RETURN_WINDOW_EXPIRED` 응답 비율 |
| 배포 환경 시간대 상이 | `business-zone`만 사용, JVM 기본 시간대 미의존 |
| gauge 갱신 실패 | `order.return.inspection_metrics.refresh_failures` 카운터 |
| 초과의 미관측 | gauge와 판매자 목록 필드, 알림 규칙 부재 |

- 정상 반품 차단 감지: 응답 비율 평소 0 근접, 급증 시 설정과 시계 확인, 즉시 완화 `window-enforced=false`
- 시간대: 시험이 UTC와 Seoul 차이 확인
- 알림 규칙: 부재(위 한계)

## 바꿀 조건과 되돌리기

- 법정 청약 철회 기간 또는 실제 Seller 정책 확인 시: `window`와 `inspection-business-days`만 변경(코드 변경 0건)
- 공휴일 문제화 시: 휴일 달력을 `ReturnPolicy`에 주입(별도 변경)
- **되돌리기**
  - `ATLAS_ORDER_RETURN_WINDOW_ENFORCED=false` 재배포 → 기간 검사 해제, 이전 동작(기간 없음)
  - 검수 표시와 gauge: 읽기 전용, 되돌릴 상태 부재
  - migration 부재 → DB 되돌리기 부재
  - 응답 필드 추가: 추가 전용, 기존 클라이언트 영향 0
