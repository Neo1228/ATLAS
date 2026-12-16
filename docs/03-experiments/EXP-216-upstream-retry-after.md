# EXP-216 업스트림 429 Retry-After 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — 합성 MockWebServer 단위 검증, 새 부하 run 0건
- 상태: 검증 완료(단위, MockWebServer)
- 날짜: 2026-12-16
- 관련: [ADR-0195](../02-decisions/adr/ADR-0195-upstream-retry-after.md), [프로토콜·통신 경계](../02-decisions/protocol-communication-boundaries.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327)

## 문제 정의

- 업스트림 429 `Retry-After` 무시와 fixed backoff 사용 시 서버 요청 대기 시간보다 빠른 재시도
- 동기 요청 스레드의 긴 Retry-After 대기로 요청 지연과 Tomcat 스레드 점유 증가
- 다중 제공자 환경에서 대기보다 다음 제공자 failover 우선 전제

## 조건

- MockWebServer 429 응답 `Retry-After` 값: `1`, `3600`
- `max-attempts=2`, `retryBackoff=0`, `readTimeout=2s`
- 검증 도구: `ChatCompletionServiceImplTest`, `OpenAiChatClientTest`
- 환경: JDK 25, Spring Boot 4.1.2, 로컬, measure-lock 미사용(부하 run 0건)

## 결과

### 1. Retry-After 준수

| 시나리오 | 요청 수 | 결과 | 경과 |
|---|---:|---|---:|
| `Retry-After: 1` 후 성공 | 2 | 성공 `ok` | 1122ms |
| `Retry-After: 3600` | 1 | `UNAVAILABLE` | 7ms |
| 3600 헤더와 다음 제공자 존재 | 1 | 다음 제공자 성공 | 1000ms 미만 |

- `Retry-After: 1`은 `retryBackoff=0`에서도 1122ms 대기 후 두 번째 요청 전송
- 3600초는 5초 상한 초과로 추가 라운드 없이 `UNAVAILABLE` 종료, 두 번째 요청 0건
- 다음 제공자 존재 시 같은 라운드 즉시 failover, 대기 미시작

### 2. 헤더 해석

- `Retry-After: 3` → 3초
- `Wed, 16 Dec 2026 00:00:05 GMT` at `00:00:00Z` → 5초
- 과거 HTTP-date → 0초
- 잘못된 문자열·null → 헤더 부재 간주

## 개선 전후

| 항목 | 개선 전 | 개선 후 | 근거 |
|---|---:|---:|---|
| 429 `Retry-After` 파싱 | 0 | delay-seconds와 HTTP-date | `OpenAiChatClientTest` |
| `Retry-After: 1` 재시도 간격 | backoff 0~300ms | 1122ms | `RetryAfterEvidenceTest` terminal 캡처 |
| `Retry-After: 3600` 처리 | 300ms 뒤 재시도 | 7ms 중단, 요청 1건 | `RetryAfterEvidenceTest` terminal 캡처 |
| 공급자 failover 지연 | 즉시 | 즉시 유지 | `ChatCompletionServiceImplTest` |
| 5초 상한 초과 재시도 | 미적용 | 중단 | `ChatCompletionServiceImplTest` |

## 검증

| 검증 | 명령 | 결과 |
|---|---|---|
| LLM 서비스·클라이언트 | `./gradlew :Atlas-application:test --tests '*ChatCompletionServiceImplTest' --tests '*OpenAiChatClientTest'` | 통과 |
| checkstyle | `:Atlas-ai:checkstyleMain`, `:Atlas-application:checkstyleTest` | 통과 |
| 문서 lint | markdownlint, doc-style | 통과 |

## GUI

![retry-after-evidence](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-133x/retry-evidence.png)

- 실제 Gradle 테스트 출력 terminal 캡처, 1600x150, sha256 `6b68e64015c72c76868e1329a7322c2cb13a08ccb23ab2d12c8de28ae35bb4f9`, 2026-12-16 UTC
- 생성 명령: `vhs` terminal 녹화, `ffmpeg -sseof -0.5` 최종 frame PNG 추출, `crop=1600:150:0:0`
- 두 번째 시나리오의 `requests=3`은 같은 MockWebServer 누적 요청 수, 추가 요청 0건
- Grafana 캡처 0건: 부하 실험 0건의 단위 검증, Grafana 패널 지표 0건

## 한계

- 새 부하 실험 0건, 실제 OpenAI 429 응답 분포 미측정
- 5초 상한은 상수이며 제공자별 조정 미지원
- PayPal과 location 및 webhook Retry-After 연동은 후속
- HTTP-date 해석은 IMF-fixdate 형식만 지원, obsolete-date 형식 미지원
