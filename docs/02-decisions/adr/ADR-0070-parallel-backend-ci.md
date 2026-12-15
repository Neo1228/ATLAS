# ADR-0070: Backend CI 병렬 shard와 문서 검사 제외

- 상태: Accepted(구현, 실측 완료)
- 날짜: 2026-11-23
- 관련 결정: [EXP-030](../../03-experiments/EXP-030-ci-build-duration.md)
- 근거: [Issue #501](https://github.com/Neo1228/ATLAS/issues/501)

## 문제

- Backend CI 단일 job 직렬 실행: 최근 성공 26회 중앙값 366초, 최대 513초
- 필수 체크 `strict`: 스택 PR 병합마다 후속 PR의 동일 시간 재대기
- 문서 전용 PR: 동일 Java 검사 실행
- 문서 검사: 7~11초, 병목 아님

## 결정

- 4단계 분할
  - `changes`: 변경 감지
  - `verify`: 정적 검사, 타 모듈 테스트
  - `app-tests`: application 테스트 4 shard
  - `backend`: 판정
- 필수 체크 이름 `Java 25 and PostgreSQL integration checks`: 판정 job 제공 유지
- shard 분할: JUnit `PostDiscoveryFilter` 클래스 단위
- 배정: 실측 시간 가중치 LPT 방식
- 미등록 신규 클래스: 이름 해시 배정
- shard 지정 오류: 실패 판정
- `docs/`·Markdown 전용 PR: `changes` job 판정, Java 검사 생략
- `paths-ignore` 배제: 필수 체크 대기 상태 잔류

## 대안과 버린 이유

| 대안 | 버린 이유 |
| --- | --- |
| 클래스 이름 해시 분할 | 측정 클래스 시간 시뮬레이션 기준 4분할 최대 172초, 이상값(113초)의 1.5배 |
| `paths-ignore` 문서 PR 건너뛰기 | 필수 체크 영구 대기, 병합 불가 |
| shard 5개 이상 | runner 준비 약 33초, 추가 이득 시뮬레이션 약 40초로 유사 |
| Spring context 공유·컨테이너 재사용 | 효과 잠재적 최대, 테스트 53개 클래스 설정 변경의 별도 작업, 이번 범위 제외 |

## 결과(GitHub runner, 같은 PR 브랜치의 3회 실행)

| 실행 | 가중치 | 전체 wall(큐 대기 포함) | application shard job 시간 |
| --- | --- | --- | --- |
| 1 | 로컬(8 vCPU) 실측 | 251초 | 148, 170, 188, 236초 |
| 2 | 로컬 실측(같은 구성 재실행) | 217초 | 141, 161, 194, 204초 |
| 3 | runner 실측으로 교체 | 221초 | 145, 154, 169, 208초 |

- 기존 중앙값 366초(job 시간 기준) 대비 전체 대기 217~251초로 감소
- 중앙값 비교 약 37% 감소, 새 구조 3회 한정
  - 해석 범위: 범위 기준 한정
- 측정 기준 차이: 기존 job 시간, 신규 큐 대기 포함 wall
  - 방향: 신규 구조 불리 조건
- shard별 테스트 수 123/141/86/163, 합계 513건(기존 507 + 필터 단위 테스트 6), 실패 0건
- 로컬 4개 shard 개별 실행: 동일 결과, 중복 실행 클래스 0건
- 판정 job 2~3초, 정적 검사·타 모듈 테스트(verify) 33~51초
- 전체 시간 결정 요인: 최장 shard

## 가중치 보정의 효과

- 가중치 기준: 8 vCPU Mac 로컬 실측, shard 테스트 단계 편차 1.4배
- 시뮬레이션: runner 실측 가중치 재작성 시 편차 소멸
  - 시뮬레이션 수치: 최대 shard 240초에서 215초
- 실측: 최대 shard 204초에서 208초로 동일, 편차 145~208초 잔존
- 해석: 클래스별 시간의 shard 배정 독립성 전제 불성립
- 후보 원인: shard 내 Spring 컨텍스트·컨테이너 재사용 정도 차이, 확인 0건
- 후보 원인 정리: EXP-069(PR #521)

## 병합 후 확인(2026-11-23)

- 장애 수렴 PR(#500) 신규 CI 첫 실행: 전체 wall 182초, shard 테스트 합계 521건(107+173+128+113) 통과
- 가중치 미등록 신규 테스트 클래스(`LocationFaultConvergenceIntegrationTest`): 이름 해시 배정, 실행 확인
- 기대값 520건 대비 1건 차이: 동시기 병합 PR(#503)의 `@Test` 1건 추가
- 기준 507 대신 508 적용: 508 + 7 + 6 = 521건 일치, 누락·중복 0건
- 문서 전용 경로 검증: 문서 1개 변경 PR(#505)
  - `Detect code changes` 6초
  - `Static checks and module tests`, `Application tests` 4개: skipped
  - 필수 체크 `Java 25 and PostgreSQL integration checks`: 3초 success
  - 전체 wall 12초, 병합 상태 CLEAN
- 선행 실행: 워크플로·Java 파일 포함 PR, 항상 코드 변경 판정, 경로 검증 0건
- 경로 첫 확인: 문서 전용 PR
- 표본: 1회

## 한계

- 3회 실행 범위, runner 간 잡음 통계 분리 미실시
- 총 runner 시간 증가: shard별 Gradle 설정·컨테이너 기동 중복
- 비용: 공개 저장소 0건, 동시 runner 한도 사용
- 가중치 파일: 클래스 대변경 시 `scripts/ci/update-test-shard-weights.py` 갱신 의무
  - 갱신 목적: shard 균형 유지
- 미갱신 시: 전체 테스트 정확히 1회 실행
- 최장 shard 원인 감축(컨텍스트 공유): 후속 과제

## 재현

```sh
ATLAS_TEST_SHARD=1/4 ./gradlew :atlas-application:test
python3 scripts/ci/update-test-shard-weights.py --run <Backend CI run id>
```

## 검증 상태

- 측정: 같은 PR 3회 wall 251/217/221초, shard 148~236초, 병합 후 #500 182초
- 계산: 기존 366초 대비 약 37% 감소, 508 + 7 + 6 = 521건
- 가정: 가중치 8 vCPU 로컬 실측, shard 편차 1.4배
- 설계상 제외: runner 간 잡음 통계, 총 runner 시간 증가, Spring context 공유
- 추가 검증: EXP-069(PR #521), [#501](https://github.com/Neo1228/ATLAS/issues/501)
