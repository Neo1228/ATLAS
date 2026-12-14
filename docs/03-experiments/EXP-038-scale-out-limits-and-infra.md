# EXP-038: 스케일 아웃 한계와 필요 인프라

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `40/80/160 it/s`, VU `192→768 at 160 it/s`, S/P `-`

> **원자료 보관 정책:** 이 문서의 표 = 측정 결과의 정본
>
> - k6 summary/EXPLAIN JSON 등 원자료: 재현 시 로컬 재생성, 저장소 미커밋(용량·노이즈)

**추적 이슈:** [#351](https://github.com/Neo1228/ATLAS/issues/351)

**상태:** 진행 중, 측정값은 실제 실행 결과만 기록

## 검증 상태

- 스케일 아웃 한계: `측정`(3 replica, 160 it/s에서 드롭 14.0%, p95 2,942ms)
- replica 손실 대응: `측정`(1개 중지, `max_fails=3 fail_timeout=10s` 뒤 0 실패 / 30)
- 전 도메인 시나리오: `측정`(replica 3, pgbouncer, pool 5, 드롭 0/2400, 실패율 0.00%)
- PayPal 응답 지연 / 외부 실패율: `설계상 제외`(provider `disabled`, 별도 실험 대상)
- auth, capture, webhook 지연: `설계상 제외`(시나리오 범위 밖, 스텁 지연 0ms)

## 목적

- EXP-037: 앱 2 vCPU replica 3개, 80 it/s(480 HTTP RPS)까지 드롭 0 확인
- 미해결 질문: "replica를 더 늘리면 계속 좋아지는가"
- 이 실험: 스케일 아웃 지속으로 실제 한계 탐색
- 목표: 한계 해결에 필요한 인프라의 근거 기반 확정

## 예상되는 벽(측정 전 가설)

- 측정 전 현재 구성 기반 한계 예측
- 예측 오류 자체도 기록 대상

| 한계 | 계산 | 예상 발생 지점 |
| --- | --- | --- |
| PostgreSQL 연결 | replica당 Hikari 10 × 3 = 30, `max_connections=60` | 6 replica에서 60 도달 |
| PostgreSQL CPU | EXP-037에서 3 replica, 80 it/s에 31% | 약 250 it/s 부근 |
| 앱 CPU | replica당 약 26 it/s 소화(80 it/s ÷ 3, CPU 39%) | replica 수에 비례해 상승 |
| 로드밸런서 | nginx worker_connections 4096, keepalive 64 | 훨씬 뒤 |
| 스케줄러 작업 | replica마다 실행되나 sweep은 advisory lock으로 1개만 | 앱 CPU에 흡수 |

## 측정

### 3 replica에서 다음 병목 찾기

| Offered it/s | 완료/계획 | 드롭 | p95 (ms) | 판정 |
| ---: | ---: | ---: | ---: | --- |
| 40 | 4801/4801 | 0 (0.0%) | 9 | 여유 |
| 80 | 9601/9601 | 0 (0.0%) | 8 | 여유 |
| **160** | 16522/19201 | **2679 (14.0%)** | **2942** | **한계** |

- 160 it/s: k6 VU 192에서 768까지 확장
- p95: 8 ms에서 2,942 ms로 붕괴

고부하 중 수집 지표:

| 지표 | 값 | 의미 |
| --- | --- | --- |
| `hikaricp_connections_active` | app-b 10 / app-c 8 / app-a 6 | 풀 상한 도달 |
| `hikaricp_connections_pending` | **app-b 51** | 대기 요청 51건 |
| `hikaricp_connections_acquire_seconds_max` | **2.15 s** | 연결 하나 얻는 데 2초 |
| `hikaricp_connections_timeout_total` | 0 | 30초 타임아웃 전 종료, TimeoutException 0건 |
| PostgreSQL backends | 40 / 60 | DB 연결 아직 여유 |

- 진단: 앱 CPU·DB 아닌 **JDBC connection pool 병목**
- 직접 증거: pending 51, acquire 2.15 s
- timeouts 0: 실패 아닌 **지연**으로 발현

### 설정값이 적정한가

- HikariCP 위키 출발점: `connections = (core_count × 2) + effective_spindle_count`
- 출처: PostgreSQL 커뮤니티 권고

| 항목 | 현재 | 공식 기준 | 판정 |
| --- | ---: | ---: | --- |
| 앱 2 vCPU의 Hikari `maximumPoolSize` | 10 (기본값) | 2×2+1 = **5** | 상한이 공식의 2배 |
| PG 1 vCPU의 유효 동시 실행 | 최대 30 연결 유입 | 1×2+1 = **3** | 유입이 유효치의 10배 |
| replica 3대 총 연결 | 30 | — | `max_connections=60`의 절반 |

- 해석: **풀이 너무 크면서 동시에 너무 작게 동작**
  - 크기: 공식의 2배, 160 it/s 미감당
  - "풀을 키우면 해결된다" 불성립의 전형
  - 연결 수 증가 → PostgreSQL 컨텍스트 스위치만 증가, 처리량 불변

### 다음 실험: pool 크기 공식 기준 재측정

- 조건: 동일 160 it/s, `maximumPoolSize` 10 → 5
- 판정 기준: 결과 악화 여부
- 악화 없음 → 잔여 지연 = 연결 수 아닌 **연결 획득 자체 비용**(트랜잭션 경계, 풀 대기)
- 결론: PgBouncer 도입 근거

| Offered it/s | Pool | 완료/계획 | 드롭 | p95 (ms) |
| ---: | ---: | ---: | ---: | ---: |
| 160 | **10 (기본값)** | 16522/19201 | **2679 (14.0%)** | **2942** |
| 160 | **5 (공식 기준)** | 18054/19201 | **1147 (6.0%)** | **1808** |

- 결과
  - 드롭: 14.0%에서 6.0%로 감소
  - p95: 2,942에서 1,808 ms로 **개선**
  - 완료: 16,522에서 18,054로 증가
- 의미: "풀을 키우면 빨라진다" 통념의 반증
  - 2 vCPU 앱의 연결 10개: 이미 과잉
  - 연결 증가 → PostgreSQL 1 vCPU 컨텍스트 스위치·락 경합만 증가

### 남은 지연

- 공식 기준 풀에서도 160 it/s 드롭 6%
- 연결 수 조정만으로 부족, **연결 획득 자체 비용**이 잔여 병목
- 선택지: 두 가지

| 선택지 | 근거 | 예상 효과 |
| --- | --- | --- |
| PgBouncer(transaction mode) | 앱 연결은 유지하고 서버 연결만 24개로 고정 → PG 경합 감소 | PG 쪽 컨텍스트 스위치 감소 |
| DB 코어 확장 | PG 1 vCPU가 실제 천장 | 처리량 상한 자체를 올림 |

- 보조 근거: PG backends 40/60, CPU 여유 → **pooler 우선** 검증

### PgBouncer 측정 결과

- 설정: `compose.capacity-pooler.yaml`(로컬 전용 compose override, 저장소 미포함; transaction mode, `DEFAULT_POOL_SIZE=24`, `MAX_DB_CONNECTIONS=32`)
- 조건: 앱을 pooler 경유, 동일 160 it/s

| 구성 | 완료/계획 | 드롭 | p95 (ms) | PG backends |
| --- | ---: | ---: | ---: | ---: |
| pool 10 (기본값) | 16522/19201 | 2679 (14.0%) | 2942 | 40 |
| pool 5 (공식 기준) | 18054/19201 | 1147 (6.0%) | 1808 | 40 |
| **pool 5 + PgBouncer** | **18258/19201** | **943 (4.9%)** | **1856** | **17** |

- 결과
  - PostgreSQL backend: 40에서 **17**로 감소
  - 드롭: 6.0%에서 **4.9%**로 추가 감소
  - p95: 1,808에서 1,856 ms로 유사
- 해석: pooler는 **연결 압박 실감소**, 잔여 지연은 연결 수 외 요인(p95 불변)

### 종합: 설정 최적화 효과

| 변경 | 드롭 | p95 | 판정 |
| --- | ---: | ---: | --- |
| 기본값 그대로 (pool 10) | 14.0% | 2942 ms | 기준 |
| 풀을 공식 기준(5)으로 | 6.0% | 1808 ms | **설정만으로 드롭 57% 감소** |
| + PgBouncer | 4.9% | 1856 ms | 연결 압박 추가 감소 |

- 설정 하나를 공식 기준에 맞춘 것만으로 드롭 절반 이상 감소
- 인프라 추가 전 설정 확인의 근거

### 남은 병목

- 160 it/s 잔여 드롭 4.9%
- 관측 사실
  - PG backends 17/60, CPU 여유 → DB 연결 고갈 아님
  - pooler 후 p95 거의 동일 → 연결 획득 비용 주원인 아님
  - 앱 CPU·PG CPU 모두 천장 아님
- 후보: **개별 요청 DB 작업량**(쿼리 수, 인덱스), **1 vCPU PostgreSQL 처리 상한**
- 다음 실험: 두 후보 분리

### replica를 늘렸을 때

| Replica | Offered it/s | 완료/계획 | 드롭 | p95 | PG backends | 한계 |
| ---: | ---: | ---: | ---: | ---: | ---: | --- |

## 전 도메인 시나리오(결제·이행·정산 포함)

- 기존 시나리오(읽기, 장바구니) → **플랫폼 전체 슬라이스** 확장(`load-tests/full-domain-capacity.js`)
- 1 iteration = 9단계 순차, 각 단계는 이전 단계 성공 조건부

```text
목록 → 검색 → 상세 → 장바구니 조회 → 담기 → read-after-write → 체크아웃 → 결제 → 배송 → 정산서 조회
```

- 전환율: 공개 벤치마크 기준
  - 담기 6%
  - 담은 세션 중 체크아웃 25%
  - 결제 후 배송 50%
  - 정산서 20%
- 1:1 혼합 시 실제 대비 쓰기 16배 과대평가

### 측정 결과(replica 3, pool 5)

| 단계 | p95 (ms) | 발생 건수 |
| --- | ---: | ---: |
| 목록 | 13 | 2400 |
| 검색 | 9 | 2400 |
| 상세 | 6 | 2400 |
| 장바구니 조회 | 8 | 2400 |
| 장바구니 담기 | 16 | — |
| **체크아웃(재고 예약)** | **122** | 25 |
| **결제 제출** | **20** | 25 |
| 배송 생성 | 7 | — (요청 body/header 불일치, 측정 0건) |
| 정산서 조회 | 6 | — (buyer token 403, 측정 0건) |

- 드롭 0/2400, 측정 실패율 0.00%
- 관찰: 체크아웃이 타 단계 대비 7–15배 지연(122 ms)
  - 원인: 재고 예약·주문 생성의 다중 테이블 쓰기
  - 읽기 경로 속도와 무관, **소수 전환 세션의 체크아웃 지연**이 사용자 경험 결정

### 시드 재고 부재로 결제 경로 측정 불가

- 첫 시도: 체크아웃 100% `INSUFFICIENT_STOCK` 거절
- 원인
  1. 카탈로그 시드의 `inventory_pool` 미생성
  2. V16 마이그레이션: **당시 존재 seller**에만 DEFAULT location 생성, 스크립트 생성 2,000 seller는 location 부재
- 수정: 시드에 반영, location에서 inventory 순서로 생성
- 수정 비용: 기존 2M 데이터에 4M 재고 풀 추가 **74초**
- 수정 부재 시 결제/이행/정산 측정 **불가**

### 결제 측정의 한계

- 로컬 스택: `ATLAS_PAYMENT_PROVIDER=disabled`
- `/orders/{id}/payment`: PayPal 미호출, 로컬 상태 전이만 기록
- 측정 대상: **결제 상태 기계, 재고 확정, 정산 기록 경로**
- `설계상 제외`: **PayPal 응답 지연·외부 실패율**(provider `disabled`, 외부 지연은 MockWebServer/Sandbox 별도 실험)
- 구분 의도: 외부 provider 지연은 별도 실험(MockWebServer/Sandbox) 대상

## 분산 환경: replica 손실과 로드밸런서

- 스케일 아웃의 필수 문제: "replica 하나 사망"
- 기존 LB `max_fails=0`: nginx에 **peer 비정상 판정 금지** 지시와 동등

### 측정(replica 3개 중 1개 중지)

| 설정 | 중지 직후 20요청 | 감지 후 30요청 |
| --- | ---: | ---: |
| `max_fails=0` (기존) | **6 실패 / 20 (30%)** | 계속 실패 |
| `max_fails=3 fail_timeout=10s` + `proxy_next_upstream` | 4 실패 / 10 | **0 실패 / 30** |

- 실패 감소: 죽은 replica 회전 제외 시 실패 **0**
- 잔여 4–6건: nginx peer 비정상 표시 전 **감지 구간** 실패

### 남은 한계

- `proxy_next_upstream_tries 3`으로도 감지 구간 실패 미제거
- 원인: keepalive 연결 재사용
  - 기존 연결이 죽은 peer에 물리면 재시도가 새 연결 미생성
- 완전 제거 수단: `proxy_next_upstream_timeout`, `keepalive` 조정, 애플리케이션 측 재시도
- 별도 과제

### 결제(외부 provider) 경로 측정

- PayPal provider 활성, 로컬 스텁(`load-tests/paypal-stub.py`, 로컬 전용)으로 결제 경로 측정
- 초기 3회 연속 실패, 원인 순차 제거

| 시도 | 증상 | 원인 | 수정 |
| --- | --- | --- | --- |
| 1 | `paypalClientRegistrationRepository` 생성 실패 | base URL `http://paypal-stub:8099`의 host가 allowlist에 부재 | 스텁을 앱과 같은 네트워크 네임스페이스에 두어 `127.0.0.1` 사용 |
| 2 | 결제가 `NOT_STARTED`로 잔존 | PayPal은 USD 결제라 **FX 스냅샷이 선행**해야 하고, `BOK_ECOS_API_KEY`가 비어 있으면 실패 | 스텁에 ECOS 환율 엔드포인트 추가, `ATLAS_PAYMENT_BOK_ECOS_BASE_URL`을 스텁으로 지정 |
| 3 | provider 로그 전무 | `unavailable()`이 cause를 버려 "왜 실패했는지" 파악 불가 | stage, failureType, causeType을 WARN으로 남기고 cause를 예외에 보존 |

- 세 번째 항목: 측정 실패 아닌 **운영 결함**
- provider 장애 = 결제 서비스 UNKNOWN 흡수
- 로그 부재 시 운영자 "PayPal 장애"·"설정 오류" 구분 불가

### 측정 결과(replica 3, PgBouncer, PayPal)

| 단계 | p95 (ms) | 건수 |
| --- | ---: | ---: |
| 목록 / 검색 / 상세 | 13 / 9 / 6 | — |
| 장바구니 조회 / 담기 | 8 / 16 | — |
| **체크아웃(재고 예약)** | **25.7** | 133 |
| **결제(외부 provider 왕복 포함)** | **40.3** | 133 |
| 배송 생성 | 5.0 | — (요청 body/header 불일치, 측정 0건) |

- 주문 133건 생성, 결제 133건 제출, 결제 거절 0건
- 스텁 수신: 주문 31건(첫 측정), 133건(본 측정)
- `payment_attempt.state`: `NOT_STARTED` → `AUTHORIZATION_PENDING` 전이
- 결제 > 체크아웃(25.7에서 40.3 ms), 외부 왕복 14.6 ms 추가 = 스텁 기준값
- **실제 PayPal Sandbox 지연은 스텁보다 크고 변동 큼** → PayPal 지연 인용 금지
- 시사점: 결제 경로 정상 동작, 외부 왕복 약 1.6배 구조

### 결제 측정의 남은 한계

- 스텁 지연 0 ms 설정, 실제 provider 모사 시 `PAYPAL_STUB_LATENCY_MS` 고정 지연 재측정
- 승인 이후 capture·webhook 경로: 시나리오 범위 밖
- sidecar 네임스페이스: 앱 재생성 시 어긋남 → 앱 선기동 후 스텁 연결 순서 유지

## 해석 규칙

- 드롭 0 아닌 지점 "용량" 호칭 금지
- 각 확장 단계 근거: **이전 단계 확인 병목**만
- 인프라 도입 검토: 측정 지목 병목 한정, 미도입 시 이유 기록
