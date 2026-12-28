# 부하 실험 점검표

- 날짜: 2026-11-23
- 적용: [EXP-062](EXP-062-admission-gate-paired-comparison.md)와 [EXP-063](EXP-063-redis-gate-failopen-and-paired-rerun.md)에서 적용
  - 미준수 항목: 각 문서의 한계에 기록
- 근거: 각 항목의 출처는 [ADR-0068](../02-decisions/adr/ADR-0068-external-research-direction-review.md)의 외부 조사
- 미준수 시: 해당 문서의 "한계"에 기록, 그 수치의 절대값·퍼센트 주장 미사용

## 0. 주장 등급 우선 결정

- **A급(방어 가능)**
  - 결정론적 카운트: 요청당 DB tx 수, 행 수, 호출 수
  - 불변식: 오버셀 0
  - 병목 위치의 정성적 식별
- **B급(자릿수 비교)**
  - 조건: 같은 세션 안 3회 이상 반복, 범위 비중첩
  - 용도: 하한/상한으로만 사용
- **C급(미사용)**
  - 단일 호스트, 1~2회의 절대 처리량, p99
  - "N% 개선", 서로 다른 세션 비교

## 0.1 용량 주장 프로필

- [ ] RPS/TPS/server spec 주장 전에 [capacity-claim-register](../02-decisions/capacity-claim-register.md) 행 확인
- [ ] 시나리오 `S1`–`S4`, 프로필 `P0`–`P5` 중 하나 명시
- [ ] 측정값은 clean 조건과 반복 수, 추정은 입력 가정, 목표는 SLO/Tier 예산이며 달성 증거 아님

## 1. 환경 기록 (EXP 문서 "환경" 절에 반드시)

- [ ] **VM 사양**
  - VM vCPU/메모리(Colima 설정), 호스트 모델
  - 컨테이너 CPU limit 합계 ≤ VM vCPU − 2
  - 주의: limit은 quota일 뿐 예약 아님
- [ ] **k6 위치**
  - 우선: 다른 머신/다른 VM
  - 불가 시: `cpuset` 코어 분리, 그 사실을 한계에 기록
- [ ] **실행 환경 전량 기록**
  - 이미지/JDK/PG 버전, 커밋 SHA
  - 스크립트 환경변수 전체, 실행 순서(arm, rate)
- [ ] **샘플러 비용 비교**
  - 샘플러(`docker stats --no-stream` 1초 주기, actuator curl)의 같은 VM 실행 비용
  - 비교 대상: 샘플러를 켜지 않은 1회

## 2. 부하 생성기가 병목이 아님을 증명

- [ ] **k6 컨테이너 CPU**
  - 평균, 최대 ≤ 80%(k6 공식 권고: 20% idle)
  - 초과 실행: "생성기 포화" 표시, 서버 용량 해석 금지
- [ ] **`dropped_iterations` = 실패**
  - 통과 조건: `thresholds: { dropped_iterations: ['count<N'] }` 또는 비율 0.1% 미만
  - 초과 비율: "포화 이후" 분류
- [ ] **Little 법칙 VU 점검**
  - 필요 VU ≈ rate × 응답시간(s)
  - `maxVUs / rate < p99 응답시간` 시 드롭 불가피
- [ ] **k6 Trend 기준 시각**
  - 기준: 요청 시작 시각
  - 드롭 반복: 지연 표본 0
  - 드롭 실행의 p99: "완료분 p99" 명기, 하한으로만 사용

## 3. 실행 길이와 워밍업

- [ ] **워밍업**
  - 목표 속도의 50% 이상, 30~60초 이상
  - 수락 경로와 거절 경로 모두 통과
  - 현재 100/s×10s: JIT, 풀, Lua 스크립트 캐시에 부족 추정
- [ ] **측정 구간**
  - 최소 60~120초(권장 5분)
  - 5초 버킷별 처리량으로 정상상태 확인(앞, 뒤 절반 차이 < 5%)
- [ ] **구간 내 주기 작업 기록**
  - 대상: gate stock-ttl 주기, Hikari 풀 변동, checkpoint/autovacuum
  - 부재 시: "포함하지 않음" 기록
- [ ] **실행 직후 settle 확인 유지**: 비종결 workflow 0

## 4. 반복과 통계

- [ ] **반복 단위 = "전체 실행"**
  - 조건: fresh compose, JVM 재기동, DB 새로 생성
  - 현재 방식(fresh project): 적합
- [ ] **표본 수**
  - 일반 주장 n ≥ 5
  - 효과 30% 미만: n ≥ 10~30
  - 근거: CV 15%에서 10% 차이, 80% 검정력 → 독립 비교 약 35회, 짝지음 시 감소
- [ ] **보고 형식**
  - 중앙값 + [최소, 최대] + n
  - 금지: 평균의 평균, p99의 평균(Tene: 백분위 평균 불가)
  - p99: 실행마다 별도 기록, 합산 시 HdrHistogram 병합
- [ ] **신뢰구간**
  - 짝지은 비율의 bootstrap 95% CI
  - 부호 검정류: n=5에서 양측 p=0.0625, 0.05 미달(n≥6)
- [ ] **A/A 대조**
  - 방법: 같은 arm 삽입, 잡음 하한 측정
  - [EXP-060](EXP-060-hot-sku-admission-gate.md) 기준선 1,000/s 3회: 383.0~525.0(최대/최소 1.37배)
  - [EXP-062](EXP-062-admission-gate-paired-comparison.md) precheck 1,000/s 6회: 937~996/s(6%)
  - [EXP-062](EXP-062-admission-gate-paired-comparison.md) A/A 2,000/s 2회: 1,894 대 1,977/s(4.2%)

## 5. A/B 설계

- [ ] **arm 혼합**
  - 대상: off / redis / precheck
  - 조건: 같은 세션, 같은 스크립트, 같은 rate 목록
  - 순서: 블록 단위 무작위 또는 ABBA, rate 오름차순 고정 금지
- [ ] **블록 집계**
  - 블록 안 비율(gate/off)
  - 보고: 중앙값, 범위, CI
- [ ] **비교 지표 = SLO 내 지속 가능 최대 rate**
  - 조건: 드롭<0.1%, 거절 경로 p99<기준, 5xx 0
  - gate arm이 offered load에 붙은 경우: knee 지점 판별 전이므로 rate 상향 재탐색
- [ ] **세 번째 arm(Redis 없는 사전 점검)**
  - 분리 대상: "Redis 효과"와 "일찍 거절하는 효과"

## 6. 설계상 거절 비율 보고

- [ ] **비율 표**
  - 표 첫 열: 전체 요청 중 수락/설계상 거절/오류/드롭 비율
  - 예: 100 재고, 20,000 요청 → 99.5% 거절
- [ ] **결과별 분리**
  - 지연, 처리량: 결과별(수락/거절) 분리
  - 혼합 p99: 거절 경로 지연
- [ ] **이득 상한**
  - 식: 1 / (1 − ρ(1−ε))(ρ=거절 비율, ε=gate 경로 상대 비용)
  - 운영 ρ 추정 불가 시: 일반화 금지

## 7. 워크로드 대표성

- [ ] **워크로드 명시**
  - SKU 수, 수요 분포(Zipf s), SKU당 재고, 주문당 라인 수
  - 단일 SKU 실험: "메커니즘 확인" 용도
- [ ] **꼬리 SKU gate 오버헤드**
  - 대상: 캐시 미스 시 location 조회+SET
  - 측정: 별도

## 8. 주장 문장 규칙

- 사용 예 1: "이 환경에서 A는 B보다 최소 약 N배(범위 [x, y], n=k)"
- 사용 예 2: "요청당 DB tx가 5.75~5.94 → 0.02로 줄었다(EXP-060, 1,000/s, 결정론적 카운트)"
- 금지: "처리량이 X로 늘었다", "N% 개선", "원인은 Y이다"(대조 arm 없이)

## 8. 외부 기준 확인

- [ ] 재시도: full jitter, retry budget 10%, idempotent 요청 한정
- [ ] 과부하: route concurrency 한계, 우선순위, 503 + `Retry-After`
- [ ] 장애 용량: 앱 N+2, PG failover reserve, autoscaling 의존 0
- [ ] SLO: p50/p95/p99, error budget burn rate를 같은 window로 기록
- [ ] tail: hedged request는 idempotent read에 한정, write hedging 0
- [ ] 상세: [external-capacity-review](../02-decisions/external-capacity-review.md)

## 9. 근거 보강

- [ ] 수치마다 측정/추정/가정/목표 라벨
- [ ] 환경: VM/컨테이너, 버전, 데이터 규모, 표본 n, 반복
- [ ] 가설: 입력 가정, 민감도, 반증 조건
- [ ] 공식: 재계산 가능한 식과 대입값
- [ ] 한계: 측정 범위 밖 경로, 일반화 금지 범위
- [ ] 상세: [evidence-audit](../00-governance/evidence-audit.md)

## 10. 문제 정의와 개선 전후

- [ ] 변경 전 상태를 명령·테스트·수치·캡처 중 하나로 기록
- [ ] 변경 뒤 같은 방식으로 다시 확인
- [ ] 실행하지 못한 검증은 미실행으로 적고 CI·후속 회차 명시
- [ ] 문서·코드·설정 변경도 검색 건수, 실패→통과 테스트처럼 결정론적 증거 기록
- [ ] 형식과 등급: [변경 증거 기록 기준](../00-governance/change-evidence-standard.md)

## 검증 상태

- `측정`: 각 수치는 clean 조건 / 반복 수와 함께 기록
- `계산`: 공식과 대입값으로 재계산 가능한 값만 계산으로 표기
- `가정`: 입력 가정과 민감도 명시
- `설계상 제외`: 운영 분포 / 다중 호스트 일반화는 점검표 범위 밖
- `운영 게이트`: 운영 승인 / 자격이 필요한 항목은 게이트로 표시
