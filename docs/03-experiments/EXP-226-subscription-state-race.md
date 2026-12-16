# EXP-226 구독 해지와 청구 결과의 경합 검증

- 상태: △ Proposed, 구현 후 검증 중
- 날짜: 2026-12-16
- 관련: [#1341](https://github.com/Neo1228/ATLAS/issues/1341), [ADR-0205](../02-decisions/adr/ADR-0205-subscription-state-race.md), [입력과 순차 기준 모델](../plans/issue-1341-subscription-state-race.md)
- 트래픽 분류: [시나리오 인벤토리](traffic-scenario-inventory.md)의 HTTP 용량 주장 대상 밖, 구독 서비스 경계의 합성 부하

## 문제 정의와 개선 전

두 회차에서 각각 두 번, 한 번 실패하면 어느 청구서도 끝나지 않았는데 구독은 연체로 바뀐다. 또 해지 직후 이전 회차의 세 번째 실패가 도착하면 구독이 연체로 바뀐다. 실패 코드가 같아도 이미 등록한 시도의 재전송과 실제 다음 시도의 실패는 다르다.

- 원본: `5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 순차 반례만 추가한 지점: `f1bc2de5`, [SubscriptionLegacyIntegrationTest](../../Atlas-application/src/test/java/com/atlas/order/subscription/SubscriptionLegacyIntegrationTest.java)
- 가정: 처리 순서를 고정해도 구독 누계만 쓰면 해지 의사와 회차별 실패 횟수 유실
- 반증: 해지 후 세 번째 실패가 해지를 보존하고 두 회차의 2회, 1회 실패가 연체로 이어지지 않으면 누계 반례 기각

## 변경과 판정 기준

| 입력 | 보존할 결과 | 검증 위치 |
|---|---|---|
| T0 기한 전후 1µs와 동시 발행 | 당일 정각부터 78,000원 한 건, 회차 한 번 전진 | `SubscriptionRaceIntegrationTest` |
| T1, T2 해지와 여러 회차 | 해지 유지, A 두 번과 B 한 번은 표시 2, A 세 번째 실패 뒤 B 성공도 연체 유지 | `SubscriptionDunningTest`, `SubscriptionRaceIntegrationTest` |
| T3~T5 양방향 선행 순서 | 정지 선행 시 정지 보존, 반대는 409, 발행과 건너뛰기 중 한쪽만 전진, 종결 한 건만 채택 | `SubscriptionRaceHarness`의 연결별 PID, 차단 관계, 대기 질의 확인 |
| T6 응답 유실과 역순 재전달 | 종결 뒤에도 첫 결과 재생, 다른 동작이나 코드는 409 | 서비스 시험, `IdempotencyConformanceIntegrationTest`의 운영자 경로 두 개 |
| T7 잠금 초과와 부분 실패 | 55P03과 503, Retry-After, 키와 상태 롤백 후 같은 키로 한 번 반영 | 서비스 시험과 `SubscriptionInvoiceHttpContractIntegrationTest` |
| T8 재기동 | 첫 컨텍스트 종료 후 같은 DB에서 재생, 다음 키만 횟수 증가 | `SubscriptionRestartIntegrationTest` 전체 클래스 |
| T9 권한과 입력 | 운영자 미인증 401, 다른 구매자 403, 경로 소유자와 구독 불일치 404, 입력 오류 400 | 실제 보안 필터와 MockMvc |
| T10 정체와 규모 | 선두 잠금 중 다른 구독 정지 성공, 뒤 회차 오류 시 앞 회차 발행도 롤백 | 서비스 시험, [측정 코드](../../Atlas-application/src/test/java/com/atlas/order/subscription/SubscriptionRaceMeasurement.java) |

신규 계약은 승인 전까지 기본 비활성이다. 검증 경로는 청구서 변경을 반영한 뒤 회차별 실패 횟수의 최댓값을 한 번 조회하고, 같은 트랜잭션에서 결과 기록과 구독 상태를 확정한다. 새 테이블은 `V75` 한 개뿐이며 기존 `V36`과 스케줄러는 바꾸지 않았다. 소유권은 기존 `app order subscription_*`에 포함된다.

## 환경과 재현

- 조건: JDK 25와 Testcontainers PostgreSQL 18.6 / 클래스별 독립 DB와 Gradle fork 1개
- 서비스 경합: 구매자와 운영자의 실제 서비스 호출, 독립 트랜잭션 2개와 관찰용 연결 별도
- 시간 설정: 업무용 Clock은 UTC 고정, 경과 시간은 `System.nanoTime()`
- 대기 제한: 풀 10개, 획득 500ms, 잠금 5초, 문장 30초
  - T7은 잠금만 200ms로 단축, HTTP는 격리 컨텍스트에서 적용
- 대조군 A: 동일 빌드에서 제안 기능을 끈 기존 처리 경로
- 제안안 B: 동일 빌드에서 제안 기능을 켠 경로
- 고정값: 시드 1341, 구독 발행 스케줄러 중지, 외부 결제 비활성

```sh
unset ATLAS_TEST_SHARD
export ATLAS_TEST_FORKS=1
ATLAS_RACE_1341_BASELINE=true ./gradlew --max-workers=2 \
  :Atlas-order:test --tests 'com.atlas.order.persistence.entity.SubscriptionDunningTest' \
  :Atlas-application:test --rerun --tests 'com.atlas.order.subscription.*' \
  --tests 'com.atlas.application.IdempotencyConformanceIntegrationTest' \
  --tests 'com.atlas.payment.PaymentRecoveryIntegrationTest.subscriptionInvoiceOperatorRouteRequiresDedicatedAuthentication' \
  --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.ModuleBoundaryTest' \
  --tests 'com.atlas.schema.BaselineSchemaIntegrationTest' --tests 'com.atlas.schema.EnumCheckConstraintContractTest' \
  :Atlas-application:bootJar
python3 -B load-tests/subscription-state-race.py --profile smoke
python3 -B load-tests/subscription-state-race.py --profile full
```

## 부하와 관찰

- 입력 가정: 단일 구독 이력 1 / 100 / 1,000건, 동시 도래 100개에 배치 1 / 50 / 100건
- 경합 조건: 작업자 2개와 8개, 구독 1개 집중과 100개 분산, 일시정지와 재개 요청
- 짧은 확인: A/B 한 쌍, 순서별 준비 1회와 측정 2회, 조건별 준비 1초와 측정 2초
- 본 측정: A/B와 B/A 교대 5쌍, 순서별 준비 20회와 측정 100회, 조건별 준비 10초와 측정 60초
- 원자료: [실행기](../../load-tests/subscription-state-race.py)의 `.local/out/issue-1341/<시각>/` 아래에 실행별 보존
  - `runs.jsonl`: 명령과 종료 코드
  - `manifest.json`: SHA와 변경 파일 해시, JDK와 PostgreSQL 버전, 제한 시간과 반복 수
  - `samples.csv`: 커밋 또는 거절까지의 경과 시간과 부모 조회 시간
  - `events.jsonl`: 선행 순서별 판정, 대기 구간, 처리한 회차와 키 보존 비용
  - `plans.txt`: 같은 입력의 요약 질의 실행 계획과 버퍼 사용량
  - `summary.json`: 조건별 p50, p95, p99와 표본 수, 쌍별 차이의 중앙값과 최악값

### 기각 조건

- 상태 불변식 위반 한 건이라도 발생 시 중단
- 오류, 교착, 잠금 초과는 409 거절과 별도 집계
- 추정 예산: 단일 요청 p95 증가 10ms 이하, 8개 작업자의 부모 조회 p95 100ms 이하, 커밋 비율 하락 1%p 이하
- 판정 보류: 반복별 방향 불일치, 예산 초과, 외부 부하 또는 표본 누락

## 개선 후 검증 기록

| 검증 | 종료 코드 | 결과 |
|---|---:|---|
| JDK 25 구문 분석, 저장소 FQCN 규칙 대조 | 0 | 변경 Java 파일 26개, 구문 오류와 패턴 위반 0건 |
| `python3 -B load-tests/subscription-state-race.py --dry-run`과 `--profile full --dry-run` | 0 | AB와 AB/BA/AB/BA/AB 순서 확인, 실제 부하 미포함 |
| `markdownlint-cli2`, 상대 링크 검사와 한국어 문체 검사 | 0 | 변경 문서 5개 Markdown 위반 0건, 신규 ADR와 EXP 문체 및 구조 경고 0건 |
| Ruby YAML 파싱과 측정 집계 함수 점검 | 0 | 애플리케이션과 Compose의 설정 연결, 결측값과 예산 경계 확인 |
| 빌드, 통합 시험과 부하 | 미정 | 단독 실행 환경 배정 전, 검증 대기 |

## 한계와 복구

A는 원본 바이너리가 아니다. 발행 정렬의 구독 ID 보조 키와 V75는 A와 B에 공통이다. 기존 호출 형태를 유지해 상태 판정과 키 보장 여부를 비교하며 원본 대비 성능 개선으로 해석하지 않는다.

5ms 간격으로 수집한 `pg_locks.waitstart` 표본은 실제 대기 시간의 하한이다. 관찰 사이에 끝난 대기와 A의 부모 잠금 시간은 0ms로 채우지 않는다.

같은 호스트의 짧은 확인으로 처리량을 주장하지 않는다. 서비스 호출에는 HTTP 비용이 없고, 인증과 503 응답은 별도 시험이다. 현재 상태만 보고 과거의 해지 의사를 추정하지 않는다. 변경 전후 대조와 복귀 절차는 [운영 가이드](../operations-guide.md)의 구독 청구 항목을 따른다.
