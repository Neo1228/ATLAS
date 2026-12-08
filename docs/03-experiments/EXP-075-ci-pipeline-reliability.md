# EXP-075: CI 의존성 429의 출처와 job별 반복 비용

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문
  - main push CI의 Maven Central HTTP 429 실패 2회, 두 번 다 `Application tests (3/4)` 한 shard
  - 해당 shard 집중 이유와 같은 일의 구조적 반복 여부
  - job 합계 약 11분 중 job마다 반복하는 의존성 해석·컴파일의 실제 크기
- 상태: GitHub 실행 로그 분석과 draft PR(#598, #603)의 실제 CI 측정
  - 구분: 확정한 것, 표본이 작은 것, 확인하지 못한 것
- 날짜: 2026-11-24
- 관련: [ADR-0073](../02-decisions/adr/ADR-0073-ci-dependency-cache-warming.md), [ADR-0070](../02-decisions/adr/ADR-0070-parallel-backend-ci.md)
- 관련: [EXP-030](EXP-030-ci-build-duration.md), [EXP-069](EXP-069-ci-shard-imbalance.md), [Issue #600](https://github.com/Neo1228/ATLAS/issues/600)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 300 CI runs |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | CI log analysis, no load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 측정한 사실

### 1. 429 3건과 shard 집중 근거 부재

- 표본: `gh run list --workflow backend-ci.yml --limit 300` 실행 300건(2026-11-19 11:39Z~11-24 11:37Z)
- 분류: 실패 13건 로그를 `gh run view --log-failed`로 판독
- 집계 기준: job 하나가 120초를 넘고 취소되지 않은 "전체 검사" 실행만 계수
  - 결과: 실패 12건
  - 나머지 1건: 120초 미만 단일 job 실행(429 미해당)

| 구조 | 전체 검사 실행 | 429로 실패 | 테스트 실패 등 |
| --- | --- | --- | --- |
| 단일 job(ADR-0070 이전) | 124 | **0** | 7 |
| 샤딩(ADR-0070 이후) | 118 | **3**(2.5%) | 2 |

> **정정(2026-11-25, [EXP-097](EXP-097-ci-observation.md) Q3):** 이 절 "429 3건"과 위 표 3/118은 재실행이 가린 실행 3건 누락 값
> 같은 window(11-24T11:37Z까지)에서 EXP-097이 모든 시도를 세어 전체 검사 시도 116건 중 429 실패 6건으로 정정
> 본문 숫자는 당시 측정 그대로 두고 이 안내로 교정
> 3건의 jar·시간 분석은 유효
> "3번 shard" 판단(표본 3건, 우연 구별 불가): EXP-097에서 더 약화
> EXP-097의 429 발생 shard: app1, app3, app4

- 샤딩 이후 429 3건 공통
  - 문구: `Received status code 429 from server: Too Many Requests`
  - jar 5개: `lz4-java-1.11.2`, `zstd-jni-1.5.6-10`, `prometheus-metrics-exposition-formats-1.7.0`
  - jar 5개: `prometheus-metrics-exposition-textformats-1.7.0`, `snappy-java-1.1.10.7`
  - Gradle 종료: `BUILD FAILED`, 17~32초

| 실행 | 이벤트 | 시각(UTC) | 실패한 job |
| --- | --- | --- | --- |
| 45231283583 | pull_request | 11-23 17:46 | `Application tests (1/4)` |
| 45330809510 | push main | 11-24 05:05 | `Application tests (3/4)` |
| 45344744453 | push main | 11-24 07:01 | `Application tests (3/4)` |

- **과제 설명 "3번 shard만 두 번"의 누락: 세 번째 사례(PR, 1번 shard)**
  - shard 번호 의미의 증거: 이 표본에 부재
  - 첫 두 건 같은 shard 확률: 25%
  - 세 건 중 적어도 두 건 같은 shard 확률: 62.5%

### 2. 가설과 검증: 3번 shard 집중 여부

| 가설 | 검증 | 결과 |
| --- | --- | --- |
| H1. shard별 캐시 키, 복원 캐시 차이 | 실패 3번·성공 4번 shard 로그의 `Cache hit for restore-key` 비교 | **기각.** 같은 `verify[...]-241f9802...` 항목 복원 |
| H2. 시작 시각 차이 | 같은 실행의 job `started_at` | **기각.** 3번 shard는 다른 shard와 같은 초 시작(05:05:23~24, 07:01:22) |
| H3. shard별 수신 jar 차이 | draft PR #598의 shard 4개 테스트 전 신규 jar 계수 | **기각.** 12 shard-job 모두 같은 5개(위 목록) 수신 |
| H4. Maven Central의 egress IP 단위 일시 차단 | Sonatype 공식 FAQ | **정황 일치, 직접 확인 불가(설계상 제외: 러너 IP 로그 부재, FAQ·시간 집중 정황만).** 아래 참조 |
| H5. 우연 | 위 확률 | **배제 불가.** 표본 3건 |

- H1 상세: shard 정확 키(`app-tests[...]-<sha>`)는 어느 job도 미저장, shard는 읽기 전용, 항상 다른 job(`verify`) 항목으로 대체

- H4 근거
  - [Sonatype 429 안내](https://central.sonatype.org/faq/429-error/): 한도를 "조직, 네트워크, CI 인프라의 합산 트래픽"으로 산정, 초기 차단은 의도적으로 짧은 편
  - [공유 egress 안내](https://central.sonatype.org/faq/429-shared-egress/): 호스티드 CI의 여러 조직 IP 공유 시 개별 사용량 합리적이어도 한도 초과 가능성
  - 해석: GitHub 호스티드 러너 4개 VM의 같은 초 시작에도 VM별 출구 IP·상태 상이 전제가 가장 단순
  - 러너 IP 로그: `설계상 제외`(VM별 출구 IP 기록 없음, FAQ·시간 집중 정황만)
  - 정황: 3건의 약 13시간 반 집중(11-23 17:46~11-24 07:01), 시간 단위 차단과 일치하나 표본 3건으로 증거 부족

### 3. 구조적 원인: 로그로 확인된 결함

- 429 발생 이유: 미설명
- 429 노출 이유: 확인
- 진단 수단(draft PR #598, 저장소 미병합)
  - 테스트 전 `:atlas-application:testRuntimeClasspath` 해석
  - `~/.gradle/caches/modules-2/files-2.1`의 jar 수 전후 계수
- shard 복원 캐시(`verify` 저장분): jar 242개(150 MB)
  - 해석 뒤: 247개(162 MB)
  - 신규 5개: 429 5개와 일치
  - 구성: application 테스트 런타임 전용 전이 의존성(`kafka-clients`의 snappy, lz4, zstd)
  - 구성: `micrometer-registry-prometheus`의 exposition formats
  - `verify`의 미해석 이유: `check -x :atlas-application:test`라 `testRuntimeClasspath` 미해석
- shard 4개의 캐시 읽기 전용 → 모든 실행, 모든 shard의 5개 재수신
  - 실행당 jar 요청: 20건(4 × 5)
  - 12 shard-job(3회 × 4): 전부 5개
  - 해석·다운로드 시간: 중앙값 6.0초(범위 2.8~9.0초, n=12)
- 단일 job 구조: 같은 job의 jar 수신 후 main 캐시 저장, PR 미수신
  - 정합: 124건 429 0건
  - 원인: 샤딩의 의존성 캐시 소유자 부재
- [setup-gradle 문서](https://github.com/gradle/actions/blob/ed408507eac070d1f99cc633dbcf757c94c7933a/docs/setup-gradle.md#select-which-jobs-should-write-to-the-cache)
  - `cache-read-only` shard의 대가: "추가 의존성을 다시 받는다"
  - 해법: "캐시를 쓰는 job에 모든 의존성을 받는 단계를 추가"

### 4. Gradle 재시도: 존재와 짧은 대기

- 문서 확인: Gradle 사용자 안내서 5개 페이지(build_environment, dependency_resolution 등)에 재시도 속성 부재
- 바이트코드 판독: 9.8.2 배포본의 `ErrorHandlingModuleComponentRepository`, `NetworkingIssueVerifier`(`javap`)
  - 408, 429: 일시적 오류, 재시도
  - 재시도 횟수: 시스템 속성 `org.gradle.internal.repository.max.tentatives`(기본 3)
  - 첫 대기: `org.gradle.internal.repository.initial.backoff`(기본 1000ms), 두 배 증가
  - 기본 총 대기: 3초 안팎
  - 소진 시: 저장소의 빌드 내 비활성화(`Repository %s is disabled due to earlier error`), 기본 로그 수준에서 확인 불가(`설계상 제외`: 로그 미출력, 근거는 바이트코드 판독)
  - 한계: **공식 문서 부재**, 바이트코드 판독 값, 다음 Gradle 버전 변동 여지

### 5. job별 반복 작업: 실측 소규모

- 표본: draft PR #598의 `--profile` 보고서(shard 4개 × 2회 = 8개, `verify` 2개)
- 단위: 초

| 항목 | shard 8개 | verify 2개 |
| --- | --- | --- |
| Gradle 총 시간 | 100.6~156.2(평균 약 134) | 10.6, 16.9 |
| JVM 시작 + 설정 | 3.5~5.9 | 6.3~8.8 |
| `test` 외 task 합(컴파일, jar 포함) | 2.4~4.0(평균 3.4) | 4.7, 5.8 |
| `:atlas-application:test` | 95.2~147.5(평균 약 125) | (다른 모듈 test 8개, 합 0.5~0.6) |
| 의존성 해석(configuration별 보고서 합) | 0.5~0.9 | 1.1~1.3 |

- shard 컴파일 task: 전부 `FROM-CACHE`(Gradle 요약: task 19개 중 실행 10, 캐시 9)
- verify의 다른 모듈 `test`: `FROM-CACHE`/`UP-TO-DATE`, 0.1초 안팎
- shard Gradle 시간 중 `test` 비율: 약 94%(평균 126초 / 134초)
- job 시간: 중앙값 162초(2026-11-19~24 성공 실행 113건, Gradle step 중앙값 148.5초)
  - Gradle 밖 체크아웃, setup, 캐시 복원: 약 13초
- **"job마다 같은 의존성 해석·컴파일 반복" 추정: 소규모**
  - shard당 test 밖 Gradle 작업: 평균 약 8.6초(JVM 시작과 설정 5.2 + 컴파일, jar 등 3.4)
  - jar 다운로드: 약 6초(진단 step 중앙값, 별도 JVM 측정, 상한 근사)
  - 4 shard 합: 약 58초, job 합계 약 11.7분의 8% 이하
  - 공유 빌드 방식(d): 절감 가능량 이 크기, 업로드, 다운로드 비용, 복잡도 정당화 불가

### 6. `docs-lint.yml` 실패 16건과 결함 4건

- 같은 기간 300건 중 실패 16건: 전부 `PR checklist` job(`Markdown lint` 0건)

| 원인 | 건수 | 분류 |
| --- | --- | --- |
| PR 본문의 "요구사항, 결정, 규칙 ID" 칸 | 10 | 작성 실수(검사가 의도대로 차단) |
| PR 본문의 Issues 형식 | 1 | 작성 실수 |
| `fixup!` 커밋 제목 | 1 | 작성 실수 |
| **이미 병합된 PR의 `edited` 이벤트**의 `fatal: Invalid revision range` | 4 | **워크플로 결함** |

- 결함 4건(#568, #569, #571, #573)
  - 공통: 이미 병합된 PR의 06:26Z 갱신(`edited`, 병합 8~81분 뒤) 실행
  - 결과: `git log BASE..HEAD`의 `Invalid revision range` 실패
  - 확인: head 커밋의 체크아웃 부재(로그)
  - 정황: 병합 시 head 브랜치 삭제(#573은 병합 2분 뒤 `head_ref_deleted` 확인, 나머지 3건은 `설계상 제외`: 삭제 로그 미보존)
  - 영향: 병합된 PR의 빨간 표시 소음, 병합 차단 부재
- 작성 실수 12건 중 본문 검사 11건
  - 원인: `console.error`만 사용
  - 결과: check annotation "exit code 1"뿐, 메시지는 전체 로그 전용

## 대안 비교

| 대안 | 판단 | 이유 |
| --- | --- | --- |
| (a) verify가 testRuntimeClasspath를 받아 캐시 저장 | **채택** | 원인(캐시 소유자 부재) 직접 교정. 문서 권장 방식. 새 외부 의존 부재 |
| (b) 저장소 미러 | 기각 | 외부 서비스의 둘째 신뢰 근원화. 미러 변경 jar 검증 수단 부재(설계상 제외: `verification-metadata.xml` 없음). 규모상 과대 |
| (c) Gradle 재시도 상향 | 기각 | Sonatype의 재시도 자제 안내, 속성 미문서화, 효과 검증 불가 |
| (d) 한 job 빌드 후 공유 | 기각 | 위 5절: 절감 대상 job당 한 자릿수 % |
| (e) shard도 캐시 사용 | 기각 | 항목 분산 시 10 GB 한도(현재 3.3 GB) 잠식, 문서 경고 |
| (f) 실패 shard 자동 재실행 | 보류 | 새 구조의 잔여 위험은 의존성 변경 PR뿐. 그 경우 수동 재실행 충분 여부 선확인 |

- (b) 상세
  - 검증: `gradle/verification-metadata.xml` 부재로 미러가 바꾼 jar 검증 수단 없음(설계상 제외: 대안 (b) 기각 근거, 미러 미도입)
  - 공식 문서로 신뢰 가능한 미러: `설계상 제외`(대안 (b) 기각, 미러 미도입)
  - 규모: Sonatype 권장 저장소 관리자(캐싱 프록시)는 이 저장소에 과대

## 적용과 측정

- 변경 1: `verify` Gradle 호출에 전 프로젝트 `testRuntimeClasspath` 해석 CI 전용 init script task 추가(`.github/gradle/resolve-test-runtime-classpaths.init.gradle`)
- 변경 2: 앱 테스트 shard의 신규 jar 수 요약 기록
- 초안 실패: root project task 하나의 전 프로젝트 configuration 해석 → 로컬 `Resolution of the configuration ':atlas-account:testRuntimeClasspath' was attempted without an exclusive lock` 실패
  - 수정: 프로젝트별 자기 configuration 해석 task 생성
  - 호출: `./gradlew ... resolveTestRuntimeClasspath` 이름으로 전 프로젝트 실행

### 측정 조건

- 러너: GitHub 호스티드 `ubuntu-latest`, 2026-11-24 11:46~12:45Z
- 반복: 같은 PR(draft #598)의 `gh run rerun`, 같은 커밋, 진단 step 동일
- 변경 측정: PR 실행의 verify 캐시 쓰기 임시 설정(`cache-read-only: false`)
  - 동작: PR ref 범위 저장 캐시가 다음 반복의 읽기 대상
  - 운영 설정 미반영, main push는 원래 쓰기
  - 첫 실행(워밍) 제외: shard와 verify 동시 시작, 캐시 부재

### 결과: shard의 Maven Central jar 수신

| 구분 | 반복 | shard-job | 새로 받은 jar | 해석+다운로드(진단 step, 초) |
| --- | --- | --- | --- | --- |
| 변경 전 | 3 | 12 | **5개씩(12/12)** | 중앙값 6.0, 범위 2.8~9.0 |
| 변경 후(워밍 뒤) | 3 | 12 | **0개(12/12)** | 중앙값 3.6, 범위 1.6~7.2 |

- 변경 후 해석 1.6~7.2초: 다운로드 아님, 메타데이터 해석과 Gradle 시작 이후 구간
- 이 크기: 이번 조사에서 미분해

### 결과: 운영 변경 그대로(draft PR #603)

- 구성: 운영 워크플로 그대로, `verify`의 PR 캐시 쓰기만 임시
- 첫 실행: 캐시 부재
- 이어진 재실행 3회: PR ref 저장 캐시 읽기
- 계수: 운영 워크플로 `DOWNLOADED_JARS` 요약(파일 시각 기준), 진단 PR 전후 파일 수 비교와 같은 값(5, 0)

| 구분 | 실행 | shard가 새로 받은 jar | job 합계(분) | 벽시계(분) |
| --- | --- | --- | --- | --- |
| 변경 없는 main의 11월 24일 성공 실행 | 62 | (진단 PR 기준 5개씩) | 중앙값 11.74, 표준편차 0.95, 범위 9.88~13.75 | 중앙값 3.25 |
| 변경 후 첫 실행(캐시 없음) | 1 | 4개 shard 모두 5개 | 10.93 | 3.18 |
| 변경 후 재실행(캐시 있음) | 3 | **12개 shard-job 모두 0개** | 11.37, 11.25, 9.77(중앙값 11.25, 표준편차 0.73) | 3.30, 3.17, 3.10 |

- **job 합계 차이 미주장**
  - 변경 후 3회: 변경 없는 62건 분포 내, 표본 3개
  - 개선 추정치(shard당 수 초, 진단 step 중앙값 차이 2.4초 × 4 shard ≈ 10초) < 표준편차(0.95분 = 57초)
  - 진단 PR 변경 전 3회(11.98, 11.78, 11.30분)와 구분 불가
- `verify` job: 변경 후 재실행 33~40초, 11월 19~24일 성공 실행 113건 중앙값 59초
  - 비교 부적합: 이 PR은 워크플로만 변경, Gradle 빌드 캐시 전부 적중
  - 이 변경의 `verify` 추가 시간(jar 5개 수신 2~3초): 미분리
- 4 shard 시간 편차(재실행 3회 118~182초): [EXP-069](EXP-069-ci-shard-imbalance.md) 주제, 이 변경 무관

### docs-lint 수정 확인

- 닫은 PR #603 제목 수정(`edited`) → 수정 워크플로 `PR checklist` `skipped`(`Markdown lint` `success`)
- 같은 PR 재개방, 본문 고의 오류 → `PR checklist` 실패
  - check annotation `PR 본문 검토 체크리스트: PR 본문에 template 기준 9개 검토 항목을 포함해야 합니다.`(수정 전 `Process completed with exit code 1`뿐)
- 병합된 PR의 `Invalid revision range`: **같은 방식 재현 실패**(병합된 PR 생성 불가한 실험 PR)
  - 수정: 실패 조건(병합, 종료된 PR의 `edited`) job 건너뛰기
  - 건너뛰기 동작: 위에서 확인

## 해석과 한계

- **429 원인 미설명**
  - 확인: 실패 직접 원인(Maven Central 429), 노출 구조(shard 4개 매 실행 jar 5개 수신)
  - 해당 VM 차단 이유: `가정`(IP 로그 부재, Sonatype FAQ·13시간 반 집중), "3번 shard"는 표본 3건으로 우연 구별 불가
- 변경 효과: 429 제거 아님, 429 노출 요청의 실행당 20건 → 0건 축소(캐시 워밍 정상 경로)
  - 의존성 변경 PR(캐시 미적중): verify·shard 각자 수신, 같은 위험 잔존
- 병합 직후 첫 main push 실행의 캐시 쓰기 전: PR shard도 5개 수신
  - 이 변경 PR 실행 요약 5 표시: 정상
- 시간 단축 미주장
  - 변경 후 job 합계 표본 3회, 실행 편차(11월 24일 성공 62건 중앙값 11.7분, 표준편차 0.95분) > 개선 추정치(shard당 수 초)
- 429 아닌 테스트 실패: 이 문서 범위 밖
  - 샤딩 이후 실패 2건: `LocationFaultConvergenceIntegrationTest` 1건 실패(타이밍 의존 테스트)

## 재현

```sh
# 실패 분류(실행 로그)
gh run view <run id> --log-failed | grep -E 'Received status code|Could not download'
# 진단: 캐시 복원 직후와 shard 테스트 직전의 jar 수
find ~/.gradle/caches/modules-2/files-2.1 -type f -name '*.jar' | wc -l
# init script 로컬 확인
./gradlew -I .github/gradle/resolve-test-runtime-classpaths.init.gradle resolveTestRuntimeClasspath
```

## 검증 상태

- 429 원인: `가정` — Sonatype FAQ와 13시간 반 집중 정황, 러너 IP 로그 부재로 직접 확인 불가(설계상 제외)
- 429 노출 구조: `측정` — shard 4개 × jar 5개, 12/12 shard-job, 반복 3회
- 변경 효과: `측정` — jar 수신 5→0(12/12 shard-job), job 합계 차이는 `계산` 범위로 표본 3회 / 표준편차 이하
- docs-lint 결함: `측정` — 300건 중 4건, 병합 PR `edited` 이벤트, 같은 방식 재현은 `설계상 제외`(병합된 PR 생성 불가)
- 병합 PR 브랜치 삭제: `설계상 제외` — #573 확인, 나머지 3건 삭제 로그 미보존
- 429 아닌 테스트 실패: `설계상 제외` — 이 문서 범위 밖, EXP-069 주제
