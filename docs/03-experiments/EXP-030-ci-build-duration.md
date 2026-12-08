# EXP-030: Backend CI build duration

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** 로컬 실측 ,  GitHub Actions step 측정 ,  운영 SLA 아님

## 목적과 범위

`Backend CI`의 wall-clock 측정으로 병목 특정, 최적화 변경의 before/after 동일 조건 비교. 대상은 저장소 자체의 build/test 실행 시간, 애플리케이션 런타임 성능은 범위 밖

## 측정 방법

- **CI 실측:** `gh api repos/.../actions/runs/<id>/jobs`의 step별 `started_at`/`completed_at` 차이
- **CI run 분포:** 최근 `backend-ci.yml` run 25개의 `createdAt`–`updatedAt` 차이(초)
- **로컬 baseline/after:** 같은 머신에서 `--rerun-tasks --no-build-cache --no-daemon`으로 `check` 전체를 재실행하고 `/usr/bin/time -p`의 `real` 값을 사용
- 로컬 측정은 Docker 기반 PostgreSQL Testcontainers 포함

## 결과

### CI step 분해 (run 44040216748, main)

| Step | Duration |
| --- | ---: |
| Set up job | 3s |
| Checkout | 5s |
| setup-java (with Gradle cache) | 7s |
| `docker info` | 5s |
| **`./gradlew --no-daemon check`** | **218s** |
| post steps | 1s |

최근 25개 run의 전체 wall-clock 중앙값 **약 255초**, Gradle 스텝이 대부분

### Gradle profile (3개 모듈 재실행)

| 구간 | 시간 |
| --- | ---: |
| Startup | 2.231s |
| Loading/Configuring projects | 1.346s |
| **Task execution** | **3m18.57s** |
| `:atlas-application:test` | **2m58.11s** |
| `:atlas-application:compileTestJava` | 2.431s |
| `:atlas-application:compileJava` | 1.460s |

즉 설정·컴파일 최적화 여지는 작음, `:atlas-application:test`가 사실상 전부. 이 모듈은 테스트 302개 중 39개 Testcontainers 사용, 23개가 각기 다른 `@DynamicPropertySource` 조합으로 Spring context 기동

### Fork 병렬화 A/B (동일 머신, 전체 `check` 재실행)

| Test forks | wall-clock | baseline 대비 |
| --- | ---: | ---: |
| 1 (기존) | 202.49s | — |
| **2** | **133.43s** | **−34%** |
| 4 | 118.87s* | −41% |

\* forks=4는 `:atlas-application:test`만 측정한 값(180s→118.87s), forks=2 대비 추가 이득은 약 4초. 수익 체감이 뚜렷해 CI 기본값은 2로 결정

`:atlas-application:test` 단독: forks=1 **180s**, forks=2 **123s**, forks=4 **118.9s**

## 근거 보강

- 주장/결정: 로컬 11 vCPU에서 forks=2가 전체 `check` wall-clock을 `202.49s → 133.43s`로 줄여 −34%, CI 기본값 2 forks 유지
- 측정 환경/표본: 로컬 11 vCPU / Testcontainers PostgreSQL / `--rerun-tasks --no-build-cache --no-daemon`; CI run 1건 step 분해 + 최근 25 run 분포; fork A/B 각 1회, forks=4는 test 태스크만
- 가정/가설: fork 병렬화 이득이 GitHub Actions runner(4 CPU/15.61GiB)에서도 유지된다는 가설, runner paired run 부재로 `가정`
- 공식/재계산: `(202.49 − 133.43) / 202.49 = 34.1%`; test 단독 `(180 − 123) / 180 = 31.7%`; forks 2→4 추가 이득 `123 − 118.9 = 4.1s`; CI `44101485246` 203s vs baseline 218s = `15 / 218 = 6.9%`
- 신뢰도/한계: 로컬 머신과 runner CPU/IO 특성 상이, `13s` run은 cache restore, 단일 full execution sample로 forks 효과 단정 불가
- 참조: [capacity-model](../02-decisions/capacity-model.md) 산정 대상 외, [capacity-claim-register](../02-decisions/capacity-claim-register.md) 미등록

## 해석과 한계

- 병목은 테스트 실행, 두 fork만으로 측정된 이득의 대부분 확보
- 설정/컴파일/캐시 계층은 1~2초 수준, 손댈 근거 부족
- 남은 시간은 Spring context 기동(23개 조합)과 Testcontainers 시작 비용
  - 더 줄이려면 context/DynamicPropertySource 공유, 컨테이너 재사용 같은 테스트 구조 변경 대상
  - 테스트 격리를 깨뜨릴 위험이 있어 별도 근거 요구
- 로컬 측정은 11 vCPU 머신, GitHub Actions runner의 CPU/IO 특성 상이
- 따라서 위 배수의 CI 그대로 재현 주장 0건, PR의 CI run에서 별도 확인
- CI run wall-clock에는 queue 대기 시간 포함

## 적용

- `build.gradle`: 모든 `Test` 태스크에 `maxParallelForks = ATLAS_TEST_FORKS`(로컬 기본 1), `forkEvery = 0`
- `backend-ci.yml`: PR에서 이전 run 자동 취소, Gradle cache action
- `ATLAS_TEST_FORKS=2`, 실패 시 test report artifact 업로드, `timeout-minutes: 25`

## PR #312 실제 runner 결과

GitHub Actions runner는 `docker info`에서 **4 CPU / 15.61 GiB**로 확인. 단일 run은 환경 차이, 원인 attribution으로 미사용

| Run | 대상 | Gradle step | 관측 |
| --- | --- | ---: | --- |
| `44040216748` | 기존 main baseline | 218s | 61-task full check |
| `44099437861` | forks=2, cache warm-up 전 | 252s | 전체 job 272s; 개선 0건 |
| `44101485246` | forks=2, 코드 변경 PR | 203s | 61 tasks all executed; 전체 job 238s |
| `44101459322` | 변경 없는 source 재실행 | 13s | 61개 중 50개 FROM-CACHE, `atlas-application:test`도 캐시 복원 |

**결론:** Local 11-vCPU forks=2의 −34%는 runner 결과로 일반화 0건. Full execution 한 샘플은 baseline보다 15s 짧음, 한 번의 paired run 부재로 forks 효과 단정 0건
13s run은 test output cache-hit, fresh test 실행으로 계산 0건. CI는 사용자 선택 2 forks 유지, 로컬 기본 fork는 개발 머신의 발열/메모리 부담 감축을 위해 1로 설정

`gradle/actions/setup-gradle`의 build cache는 입력이 동일한 태스크 출력(테스트 결과 포함) 복원 가능. 따라서 CI 결과에는 **실제 실행**과 **cache restore** 구분 보고

## 검증 상태

- `측정`: CI run 44040216748 step 분해, `check` 218s, 최근 25 run 중앙값 약 255s
- `측정`: 로컬 11 vCPU fork A/B, 202.49s→133.43s(−34%)
- `계산`: (202.49−133.43)÷202.49=34.1%, test 단독 31.7%
- `가정`: runner 4 CPU/15.61GiB에서 같은 이득 유지, paired run 부재
- `설계상 제외`: CI queue 대기와 cache restore 구분, 단일 full execution sample
