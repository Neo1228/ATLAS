# EXP-040: 인증 시도 제한의 비용

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**추적 이슈:** [#413](https://github.com/Neo1228/ATLAS/issues/413)

**상태:** 실측 완료 ,  PostgreSQL 18.6 컨테이너, 로컬 단일 호스트

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | - |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | SQL microbenchmark; no HTTP load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 왜 이 실험을 했는가

PR #414 의 인증 경로 DB 기반 시도 제한 도입 시 ADR-0048 에 "PBKDF2 수십 ms 대비 무시 가능 수준" 기재
해당 문장은 **측정 없는 추정**. 같은 ADR 의 "측정 없이 성능을 주장하지 않는다" 근거로
외부 인프라 배제 결정을 담은 자기 모순

답할 질문 2건

1. 카운터 SQL은 서버에서 얼마나 비싼가?
2. 앱이 실제로 쓰는 **2 transaction + round-trip** 비용은 얼마이며, PBKDF2 검증 비용과 비교해 무시할 수준인가?

## 방법

- 실제 `V49` 스키마와 같은 두 테이블(`auth_subject_bucket`, `auth_origin_bucket`)을 별도 DB에 생성
- 프로덕션 SQL을 그대로 사용: `isOverSubjectLimit` 조회 + `consumeOrigin` upsert + `recordSubjectFailure` upsert
- **측정 A (서버 내부 비용)**: `DO` 블록으로 2000회 반복, 3라운드. 네트워크, commit 제외
- **측정 B (앱 경로 근사)**: `BEGIN … COMMIT` 쌍 2개(= `REQUIRES_NEW` 2회)를 200회 실행, 3라운드. 같은 호스트에서 클라이언트 실행
- 매 라운드 테이블 `TRUNCATE` 후 시작
- 내구성 설정 명시: `synchronous_commit=on`, `fsync=on`
- 비교 기준: 같은 구성의 `DelegatingPasswordEncoder("pbkdf2")`로 `matches` 1회를 10회씩 5라운드

## 결과

### PBKDF2 검증 비용 (비교 기준)

| 라운드 | ms/verify |
| ---: | ---: |
| 1 | 58.3 |
| 2 | 50.3 |
| 3 | 52.7 |
| 4 | 47.7 |
| 5 | 47.9 |

**범위 47.7–58.3 ms, 중위 50.3 ms.** `login` 은 존재 여부 은닉을 위해 이를 두 번 실행

### A. 카운터 SQL 서버 내부 비용

| 라운드 | ms/시도 (3 statement) |
| ---: | ---: |
| 1 | 0.0452 |
| 2 | 0.0451 |
| 3 | 0.0453 |

### B. 앱 경로 근사 (2 transaction + round-trip)

| 라운드 | ms/시도 |
| ---: | ---: |
| 1 | 0.738 |
| 2 | 0.711 |
| 3 | 0.712 |

**범위 0.711–0.738 ms, 중위 0.712 ms.**

### 비교

| 항목 | 값 |
| --- | ---: |
| PBKDF2 검증 1회 (중위) | 50.3 ms |
| 카운터 앱 경로 1회 (중위) | 0.712 ms |
| 비율 | **약 1.4 %** |

즉 한도 확인을 비밀번호 검증 **앞**에 두면, 검증 1회 값 지불 전 0.7 ms 로 거절

## 해석과 한계

- 서버 내부 0.045 ms, 앱 경로 0.712 ms 차이의 주원인은 **transaction 경계와 round-trip**
- SQL 튜닝으로 줄일 여지가 거의 없는 값
- 절대값은 로컬 단일 호스트 결과이며 운영 값에는 네트워크 RTT와 풀 경쟁이 가산
- 풀 포화 시 이 0.7 ms 도 증가하므로, 해당 상태는 `atlas.datasource.pool-budget-per-replica` 와 인증 경로 대기의 함께 관측 대상이며 카운터 단독 문제로 판단 금지
- 이 실험은 **비용**만 측정하며 공격 트래픽 차단 효과(거절률, CPU 절감)는 별도 측정 대상

## 결정에 미친 영향

- ADR-0048의 "무시할 수준" 추정을 위 측정값으로 대체
- 카운터 커넥션 예산의 별도 풀 분리 **보류**
  - 현재 비용 검증 비용의 1.4 %, 풀 포화는 카운터 고유 문제 아님
  - 분리 전 풀 예산 지표로 실제 포화 우선 관측
