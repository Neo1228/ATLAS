# EXP-069: CI shard 시간 편차의 원인

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문: [ADR-0070](../02-decisions/adr/ADR-0070-parallel-backend-ci.md)의 기록 — 가중치를 runner 실측값으로 바꿔도 shard 편차가 사라지지 않았고 원인은 미확정. 원인 후보와 각 근거
- 상태: 조사와 로컬 측정, 코드 변경 0, **확정 / 로컬 확인 / 가정 항목의 구분 기록**, 로컬 측정(사실 5) 하네스의 저장소 밖 위치
- 날짜: 2026-11-24
- 관련: [ADR-0070](../02-decisions/adr/ADR-0070-parallel-backend-ci.md), [EXP-030](EXP-030-ci-build-duration.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 120 classes; 73 containers |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | CI timing analysis; no load run |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 측정한 사실

### 1. 클래스마다 컨테이너와 Spring 컨텍스트를 새로 띄우는 구조

테스트 소스 직접 계수(2026-11-24, main `fd4cc8a`)

| 항목 | 값 |
| --- | --- |
| application 모듈 테스트 클래스 | 120개 |
| `@SpringBootTest` 클래스 | 52개. 모두 자기 PostgreSQL 컨테이너와 자기 `@DynamicPropertySource` 보유 |
| Spring 없이 PostgreSQL 컨테이너를 띄우는 클래스 | 21개 |
| 컨테이너를 자기가 띄우는 클래스 합계 | 73개(52 + 21) |
| `@DynamicPropertySource`가 설정하는 키 집합이 서로 다른 종류 | 14개 |

컨테이너 주소가 클래스마다 달라 Spring 테스트 컨텍스트 캐시의 클래스 간 재사용이 어려운 구조. 주소 문자열 차이에 따른 캐시 키 차이라는 구조 추론이며 컨텍스트 생성 횟수의 로그 계수는 하지 않음. 키 집합 14종은 컨텍스트 종류 수의 하한, 기동 로그 60회(사실 5)가 대체 근거

### 2. PostgreSQL 컨테이너 하나의 기동 비용

- 측정 환경: Colima Docker VM(Apple 실리콘), `postgres:18.6`, Testcontainers와 같은 기준
- 기준 상세: 로그의 "ready to accept connections"가 2회, 측정 3회
- 결과: **1.49초, 1.51초, 1.65초**. 컨테이너만으로 73 × 1.5초 ≈ 110초
- 비교: `test-shard-weights.properties`의 클래스별 시간 합 859초(CI runner 실측으로 만든 가중치 112개 클래스)의 약 13%
- 한계: 859초는 CI runner, 1.5초는 로컬 — 둘을 섞은 비율은 거친 추정. Spring 컨텍스트 기동과 Flyway 마이그레이션(75개 테이블) 비용은 설계상 제외(컨테이너 기동만 측정)

### 3. 같은 클래스 시간의 실행별 변동

- 두 CI 실행(2026-11-24, PR 브랜치 #518과 #516, 둘 다 같은 구성)의 클래스별 시간 비교
- 두 실행 모두 5초 이상인 클래스 36개의 (큰 값 / 작은 값) 중앙값 1.33, 최댓값 10.65
- 가장 크게 흔들린 클래스: 아래 표

| 클래스 | 실행 A | 실행 B |
| --- | --- | --- |
| `OrderShipmentIntegrationTest` | 4초 | 35초 |
| `ConcurrentPaymentPreparationIntegrationTest` | 33초 | 3초 |
| `JdbcExpirySweepLockRepositoryTest` | 3초 | 29초 |

- 세 클래스 모두 흔들림 폭 25~32초로 유사
- 세 클래스 모두 `@SpringBootTest`이고 자기 PostgreSQL 컨테이너 보유(소스 확인)
- 세 번째 클래스는 이름 변경 아님. 파일 `ExpirySweepLockRepositoryTest.java`, 내부 클래스명 `JdbcExpirySweepLockRepositoryTest`
- 로컬 측정(사실 5)에서 세 클래스의 같은 방식 흔들림 재관찰

### 4. 클래스 시간의 합이 step 시간보다 큰 구조

- shard 한 개의 테스트 step 시간 117~255초, 해당 shard 클래스 시간 합 134~256초
- 두 실행 8개 shard **모두**에서 합이 step 시간 초과
- 원인: `ATLAS_TEST_FORKS=2`로 클래스가 두 JVM에서 겹쳐 실행
- 따라서 "클래스 시간의 합"은 shard 실제 소요 시간이 아니며, 가중치를 합으로 균형 잡는 방식은 두 fork 겹침 미반영

### 5. 로컬 재현과 위치 축소

- 측정 조건: Apple 실리콘 Mac(Colima Docker VM 8 vCPU, 12.6GiB), main `e4982cda` 기준 별도 worktree
- 대상: `:atlas-application:test` 전체(타임라인에 잡힌 클래스 110개), 실행마다 `cleanTest`와 `--no-build-cache` 옵션
- Gradle 테스트 리스너로 클래스별 시작·종료 시각 기록(init script, 저장소 밖)
- fork 번호는 로그에 없어 겹치지 않는 구간을 두 트랙에 나누는 방식으로 추론, 위반 0건
- 실행 중 외부 Gradle 프로세스 수와 load를 15초마다 기록해 오염 여부 판별

| 실행 | fork | 클래스 시간 합 | 클래스 구간 폭(wall) | 오염 |
| --- | --- | --- | --- | --- |
| f1 | 1 | 412초 | 412초 | 외부 Gradle 0, load 최대 7.4 |
| f2b | 2 | 417초 | 226초 | 외부 Gradle 0, load 최대 5.5 |
| f2a | 2 | 551초 | 279초 | 외부 Gradle이 일부 겹침, load 중앙값 7.3, 최대 10.1 |

- 제외 실행: 처음 돌린 f2b와 f1은 빌드 캐시 복원으로 5초 만에 종료, 테스트 실행 0건
- 재실행 f2b: 다른 세션 Gradle이 샘플 48개 중 31개에서 겹침(load 최대 21), DB 연결 오류로 테스트 3개 실패
- f2a: 같은 문제의 완전 배제 실패 — 참고용

- **같은 클래스 시간 2~4초↔22~35초 변동.** 110개 중앙값 1.9초(p90 4.9초)
- 15초 이상 클래스는 실행마다 7~11개, 중앙값 24~28초, 클래스 시간 합의 47~54%
- 15초 이상이었던 클래스 15개 중 세 실행 모두 15초 이상은 3개, 9개는 한 실행 15초 이상·다른 실행 6초 이하
- 예(f1 / f2a / f2b), 각 클래스의 초 단위 값
  - `OrderShipmentIntegrationTest` 34.9 / 5.0 / 3.6초
  - `JdbcExpirySweepLockRepositoryTest` 32.4 / 2.6 / 2.1초
  - `PaidOrderCancelContractIntegrationTest` 2.4 / 4.6 / 32.1초
  - `SellerOrderDiscoveryIntegrationTest` 23.1 / 31.5 / 2.4초
- CI 흔들림(사실 3)과 같은 클래스·같은 크기로 나타남
- **비싼 시간은 테스트 메서드 안이 아님.** f2b 15초 이상 8개 중 5개는 테스트 메서드 합 0.3~12초
- 해당 클래스의 클래스 시간 23~38초(메서드 밖 22.6~31.6초)
- 저렴한 클래스(102개)의 메서드 밖 시간 중앙값 0.9초
- **Spring 컨텍스트 기동 자체도 아님.** Spring Boot 보고 기동 시간은 58개 클래스에서 60회, 합 68초
- 클래스 시간 합의 약 16%, 비싼 클래스 기동 시간 0.9~5.4초(대부분 1초 안팎)
- **사실 1의 추론 적중.** 58개 클래스가 기동 로그를 남기고 총 60회 기동(한 클래스만 3회)
- 다만 클래스마다 컨텍스트를 새로 띄우는 비용은 합의 16% — H3의 "큰 부분"을 이것으로 설명 불가
- **클래스 자체 비용 아님.** `PaidOrderCancelContractIntegrationTest`와 `SellerOrderDiscoveryIntegrationTest`만 골라 JVM 하나에서 2회씩 실행 시 6.2~6.5초와 2.0초
- 전체 실행에서는 각각 2.4~32.1초, 2.4~31.5초
- 같은 JVM의 앞선 실행이 비용 좌우
- **비싼 구간 로그에 앞선 클래스 컨텍스트 잔존.** 로그 시각 공백 확인 4개 클래스 중 3개에서 최대 공백(17~28초)이 `Found @SpringBootConfiguration` 직후
- 그중 2개(`PaidOrderCancelContractIntegrationTest`, `InventoryCapacityAdjustmentIntegrationTest`)는 공백 직후 첫 로그가 이전 컨텍스트 백그라운드 작업(`HikariPool-1 - Pool is empty, failed to create/setup connection`, `Scheduled expiry sweep failed`)
- 나머지 1개(`ScheduledExpiryMultiInstanceIntegrationTest`)는 자기 클래스 시작 로그, 1개(`SettlementFeeReservePayoutIntegrationTest`)는 최대 공백 1.2초
- 이 관찰은 원인 아닌 정황

## 가설과 로컬 검증 결과

- **H1. 한 JVM 첫 실행 클래스의 공통 초기화 비용 부담.** **부분 지지.**
- JVM 첫 Spring 클래스(`BuyerFlowIntegrationTest`)의 실행별 값: 13.4초(f1), 17.6초(f2b), 23.9초(f2a)
- 저렴한 클래스 중앙값 1.9초 대비 큼
- 그러나 이 클래스는 세 실행 모두 첫 번째 — 클래스 성질과 위치 구분 불가
- 더 큰 비용(22~35초)은 첫 클래스가 아니라 실행마다 다른 클래스가 부담(사실 5)
- 비용은 처음 실행되는 클래스가 아니라 앞서 쌓인 상태가 어느 클래스에 실리느냐에 좌우, 그 상태의 정체는 미확정
- **H2. 두 fork의 CPU 경쟁에 따른 같은 클래스 지연.** **이 호스트의 깨끗한 실행에서는 미관찰.**
- fork 2개(f2b) 클래스 시간 합 417초 = fork 1개(f1) 412초(+1%)
- 클래스 구간 폭 412초→226초로 1.82배 감소
- 외부 부하 겹친 f2a는 합 551초(+34%)로 증가 — 외부 부하 민감
- 8 vCPU 로컬 VM 결과이며 [ADR-0070](../02-decisions/adr/ADR-0070-parallel-backend-ci.md)의 4 vCPU runner에서 fork 2개 경쟁 여부는 가정(8 vCPU 결과의 외삽)
- **H3. 클래스마다 새로 만드는 컨테이너·컨텍스트 고정 비용이 shard 시간의 큰 부분.** **컨텍스트 기동 기각, 나머지 미해결.**
- Spring 기동 합은 클래스 시간 합의 약 16%
- 비싼 시간의 대부분은 테스트 메서드 밖 — 정체(컨테이너 기동, 종료, 컨텍스트 종료, 앞선 컨텍스트 백그라운드 작업)는 미확정
- **H4(신규 세워 기각). Spring 테스트 컨텍스트 캐시 포화에 따른 오래된 컨텍스트 종료 비용.** 캐시 기본 한도 32, 저장소 테스트 리소스와 `build.gradle`에서 한도 설정 미발견
- 비싼 클래스의 JVM 내 Spring 컨텍스트 순번 — f2a 1 / 1 / 2 / 5 / 10 / 14 / 18 / 19 / 20 / 22 / 28
- f2b 1 / 2 / 10 / 11 / 14 / 23 / 25 / 32. 대부분 32 이하
- fork 1개(f1)에서 순번 32 초과 저렴한 클래스 51개 중 21개 — 예측 불일치

## 아직 하지 않은 개선 제안(효과는 측정하지 않음)

1. **컨테이너 공유**: 클래스마다 컨테이너를 띄우는 대신 JVM당 한 번만 띄우고 클래스마다 스키마 분리. 이미 `ReservationEventTestSupport.migratedDataSource`가 같은 방식(스키마 분리)을 쓰는 선례. 컨테이너 비용 상한은 사실 2의 약 110초(로컬 기준), 실제 절감은 CI runner 재측정
2. **Spring 컨텍스트 재사용**: 같은 설정 키 집합 클래스끼리 컨텍스트 공유. 위험이 크고 클래스 간 데이터·스케줄러 상태 비간섭 보장이 우선이며 52개 클래스 격리 가정 훼손 가능성
3. **가중치의 fork 단위 계산**: 사실 4가 맞다면 shard 균형 기준 변경 필요, 효과 시뮬레이션 미실시. 로컬 측정에서 fork 2개 시간 합 = fork 1개(H2) — 제안 전제 약화
4. **클래스 시간 균형 방식 자체 의심**: 같은 클래스가 2초~32초(사실 5) — 1회 실측 클래스별 가중치의 예측력 낮은 수준. 비용 정체 미확정 상태의 가중치 조정으로 편차가 줄지 않은 이유일 가능성. 비싼 시간 정체 규명 우선

네 제안 모두 이번 구현 대상 아님. 구현 전 사실 5의 비싼 시간 정체 규명 우선
후보는 비싼 구간 중 테스트 워커 스레드 덤프, 컨테이너 기동, 종료 시각 로그, 앞선 컨텍스트의 `close` 시각

[ADR-0070](../02-decisions/adr/ADR-0070-parallel-backend-ci.md)의 runner 실측 가중치 변경에도 편차 미감소 — 효과를 측정하지 않은 개선은 같은 불확실성 보유

## 검증 상태

- 측정: 사실 2(로컬 3회), 사실 3(CI 2회), 사실 5(로컬 유효 3회와 단일 클래스 2회)
- 계산: 73 × 1.5초 ≈ 110초, 클래스 시간 합 859초의 약 13%, fork 1개 대비 fork 2개 클래스 시간 합 +1%
- 가정: 859초(CI)와 1.5초(로컬)를 섞은 비율의 거친 추정, 4 vCPU runner fork 경쟁은 8 vCPU 결과의 외삽
- 설계상 제외: Spring 컨텍스트 기동 / Flyway 마이그레이션 비용(컨테이너 기동만 측정), 컨텍스트 생성 횟수 로그 계수(기동 로그 60회가 대체)
- 추가 검증: 비싼 시간 정체는 [EXP-074](EXP-074-slow-test-forensics.md)가 스레드 덤프로 확정

## 한계

- 사실 3은 CI 실행 2회, 사실 2는 로컬 3회 값
- 사실 5는 로컬 유효 실행 3회(f1, f2b, 참고용 f2a)와 단일 클래스 실행 2회
- 호스트는 8 vCPU Mac, CI runner(ubuntu-latest) 값 아님
- 표본 협소
- 클래스 이름은 CI 로그의 잘린 형태(`Jdbc...Repositor`)와 소스 이름의 대응 사례 일부
- 비싼 시간의 사용처(테스트 메서드 밖, Spring 기동 밖)는 좁혔지만 정체는 미확정. 이 문서는 원인 미확정

## 후속

- 비싼 시간의 정체(끝난 클래스 컨텍스트의 `@Scheduled` 작업이 죽은 DB에서 Hikari 대기)는 [EXP-074](EXP-074-slow-test-forensics.md)에서 스레드 덤프로 확정
