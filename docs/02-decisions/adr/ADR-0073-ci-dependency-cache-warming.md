# ADR-0073: shard 의존성 verify 캐시 반입

- 상태: 채택(제안 PR, 병합은 통합 담당)
- 날짜: 2026-11-24
- 근거: [EXP-075](../../03-experiments/EXP-075-ci-pipeline-reliability.md), [Issue #600](https://github.com/Neo1228/ATLAS/issues/600)
- 이어받는 결정: [ADR-0070](ADR-0070-parallel-backend-ci.md)(shard 병렬화), [EXP-030](../../03-experiments/EXP-030-ci-build-duration.md)

## 문제

- 앱 테스트 shard 4개: 매 실행마다 같은 jar 5개를 Maven Central에서 재수신
  - 실행당 jar 요청 20건
- 샤딩 이후 전체 검사 118건 중 HTTP 429 실패 3건
  - 샤딩 이전 단일 job 124건: 429 실패 0건
- 위 3건: 재실행이 가린 3건 누락 값
  - [EXP-097](../../03-experiments/EXP-097-ci-observation.md) 같은 window 정정: 전체 검사 시도 116건 중 6건
- 결정 근거: 약화 0건, 문제 크기 확대

## 결정

1. **`verify`의 Gradle 호출에 `resolveTestRuntimeClasspath` 추가**
   - `.github/gradle/resolve-test-runtime-classpaths.init.gradle`(CI 전용 init script): 프로젝트마다 `testRuntimeClasspath` 해석, jar 수신
   - main push의 `verify`가 저장하는 Gradle 캐시에 shard용 jar 포함
   - shard: 캐시 읽기 전용 구조 유지
2. **shard의 Maven Central 신규 jar 수를 요약에 기록**(`DOWNLOADED_JARS n`)
   - 값 노출 범위: shard 실행 PR 요약만(#613 뒤 main push는 `app-tests` 생략, push 값 0건)
   - 경보 조건: 캐시 예열 뒤 PR의 `build.gradle*`, `settings.gradle*`, `gradle/**` 무변경 상태에서 0 아닌 값
     - 조사 대상: 캐시 키, 복원 로그, 직전 main push `verify`의 캐시 저장
   - 정당한 0 아닌 값: 의존성 변경 PR, 해당 변경 포함 main push의 캐시 저장 완료 전 PR
   - 목적: 하루 넘게 드러나지 않은 구조 결함 방지
   - 자동 판독 장치: 미구현
3. **`docs-lint.yml`의 `PR checklist`를 열린 PR에서만 실행, 본문 검사 실패를 check annotation(`::error`)으로 출력**
   - 병합된 PR `edited` 이벤트의 `Invalid revision range` 실패 4건 제거
   - 작성 실수 11건의 "exit code 1" 단일 노출 개선
   - 필수 체크 이름(`Markdown lint`, `PR checklist`, `Java 25 and PostgreSQL integration checks`) 유지
   - 닫힌 PR의 `PR checklist`: 생략 상태(병합 대상 아님)

## 대안과 버린 이유

- 근거: [EXP-075의 대안 비교](../../03-experiments/EXP-075-ci-pipeline-reliability.md#대안-비교)
- 요약
  - 저장소 미러: 외부 서비스가 둘째 신뢰 근원, 이 저장소에 의존성 검증 메타데이터 0건
  - Gradle 재시도 상향: Sonatype의 재시도 확대 비권장, 속성의 Gradle 문서 미기재, 효과 검증 불가
  - 한 job 빌드 공유: shard 컴파일은 이미 캐시 적중, test 밖 반복 작업이 job 합계의 8% 이하
  - shard 캐시 사용: 의존성 항목 증가로 캐시 한도 잠식(setup-gradle 문서 경고)

## 결과

- 측정 조건과 표본: EXP-075
- 아래 수치: 결정에 사용한 값만
- shard 신규 수신 jar: 변경 전 shard-job 12개 모두 5개 → 변경 후(캐시 예열) 12개 모두 0개
- 429 노출 jar 요청: 실행당 20건 → 0건(정상 경로), 429 자체 제거는 미해당
- 시간 단축: 미주장
  - 개선 추정치(shard당 수 초)가 실행 편차(성공 실행 62건 표준편차 0.95분)보다 훨씬 작은 수준
- 운영 변경 그대로 측정: draft PR #603, 재실행 3회
  - shard-job 12개: 신규 jar 0개
  - job 합계: 11.37, 11.25, 9.77분
  - 같은 날 무변경 성공 실행 62건 중앙값 11.74분(표준편차 0.95분)과 구분 불가

## main push 실행의 역할과 병합 흐름별 설계

- 현 push 실행의 역할 2가지, 혼재 시 필요 역할 판단 곤란

| 역할 | 하는 job | 이유 |
| --- | --- | --- |
| R1. main의 Gradle 캐시 갱신 | `verify` | PR은 캐시 읽기 전용(`cache-read-only: ${{ github.event_name == 'pull_request' }}`) → **main push가 캐시 쓰기 유일 지점** |
| R2. 병합 결과의 통합 검증 | `app-tests`(shard 4개) | 병합 결과와 PR 테스트 트리의 차이 포착 |

- **보호 규칙 `strict: true` 유지 + squash 전용 병합**
  - 병합 결과 트리: PR 테스트 트리와 동일
  - R2: 중복
  - 샤딩 이후 main push 실패 4건(전체 검사 51건 중)
    - Maven Central HTTP 429 2건, `LocationFaultConvergenceIntegrationTest` 타이밍 의존 실패 2건(원인 미확정)
  - 병합 결과의 결정적 결함 확인 건: 표본 내 0건(표본 소규모, 일반화 배제)
  - push 실행의 `app-tests`에 `if: github.event_name == 'pull_request'` 추가 시
    - push는 `verify` 하나(약 1분)로 R1 담당
    - push 1회당 job 합계: 약 12분 → 약 1분
  - 공개 저장소 표준 러너 사용: 무료([GitHub 문서](https://docs.github.com/en/billing/managing-billing-for-your-products/about-billing-for-github-actions))
    - 이득: 비용이 아니라 거짓 경보(위 4건)와 429 노출 감소
- **`strict` 해제 경우**
  - 두 PR 각각 통과해도 최초 병합 지점은 main push
  - R2 필수
  - 현 workflow 유지
- **적용(2026-11-24): `strict` 유지, push 실행에서 `app-tests` 생략**
  - 병합 흐름: 무변경
  - 근거 1: 최근 300개 Backend CI 실행 중 main push 103회, 실패 8회(성공 91, 취소 4)
    - 확인 원인: Maven Central HTTP 429 2건, 간헐 테스트 `LocationFaultConvergenceIntegrationTest` 실패 다수
    - `strict` + squash의 push 트리 = PR 트리 → 코드 아닌 동일 트리 재실행 잡음
  - 근거 2: 생략 시 push job 합계 약 11분 → 약 1분(`verify`), 무의미 실패 노출 소멸
    - 감소량: 계산값, 생략 후 실측 0건
  - 근거 3: 판정 job의 push 한정 `app-tests` `skipped` 허용
    - PR의 `skipped`: 실패(48개 입력 조합 직접 실행, 기대 일치 확인)
- **정책 전제와 위험**
  - 전제: 보호 규칙 `strict: true` + squash 병합 전용
  - 전제 변경 시: 병합 결과 최초 결합 지점이 main push → push의 `app-tests` 복원 대상
    - `app-tests`의 `if`에서 `&& github.event_name == 'pull_request'` 삭제
  - 위험: 보호 규칙 변경자의 이 문서 미열람 시 검증 소멸, 자동 차단 장치 0건
- **되돌리는 법**: 위 한 줄 삭제
  - 판정 job의 `skipped` 허용 유지(PR은 계속 `success` 필수)

## 실패 경로와 롤백

- **캐시 오염·손상**: Gradle의 jar 재수신
  - 변경 이전과 동일 상태, PR 실행 shard 요약의 `DOWNLOADED_JARS` 5로 복귀
  - 캐시 항목: 브랜치 범위, PR의 main 캐시 오염 불가
- **init script 손상**(Gradle 업그레이드 등): `verify` 실패, `Java 25 and PostgreSQL integration checks` 실패 표시
  - 조용한 통과 0건
- **의존성 변경 PR**: 캐시 미적중, `verify`와 shard의 개별 jar 수신
  - 429 위험 잔존, 재실행으로 대응
- **병합 직후 첫 main push**: 캐시 사용 전까지 효과 0건
- **롤백**: 이 PR revert(워크플로 2개, init script 1개)
  - 서버 측 상태 0건, 캐시 항목은 시간 경과로 밀려남

## 한계

- 429 원인(어느 VM의 차단 사유): 미규명
  - 이 변경: 원인 제거가 아니라 노출 감소
- main push의 `DOWNLOADED_JARS`: 0건, 복원 0건
  - [EXP-097 후속 점검](../../03-experiments/EXP-097-ci-observation.md#후속-점검653-downloaded_jars-신호를-어디서-읽는가): PR 신호가 차가운 캐시를 5로 판독(shard job 24개 중 8개)
  - 따뜻한 PR shard 44개: 모두 0
  - push 시점 대용 지표 2개: 대조 미통과 → push 신호의 추가 정보 확인 0건
  - `verify`의 shard 의존성 직접 해석: push 시점 값의 shard 누락 판독 보장 0건(추정)
  - 누락 노출 지점: 캐시 저장이 깨진 push 다음 PR shard, 피해(shard 429 노출) 지점도 동일 shard
- 변경 후 측정: 반복 3회, shard-job 12개
  - 실패율: 429가 샤딩 이후 2.5%(3/118, EXP-097 정정 뒤 6건)로 희소 → 표본 기준 감소 단정 불가
  - 감소 확인 항목: jar 요청 수(20 → 0), 직접 집계
- 캐시 예열 임시 설정(`cache-read-only: false`)으로 PR 실행 측정
  - 운영 경로(main push 쓰기, PR 읽기) 전체 사슬: 병합 뒤 첫 push와 그다음 PR에서 확인 대상

## 검증 상태

- `측정`: 변경 후 반복 3회, shard-job 12개, jar 요청 수 20 → 0
- `계산`: 429 실패율 2.5%(3/118, EXP-097 정정 뒤 6건)
- `설계상 제외`: 표본 기준 감소 단정(실패율 희소, 판정 불가)
- `운영 게이트`: 운영 경로 전체 사슬(병합 뒤 첫 push와 그다음 PR에서 확인)
