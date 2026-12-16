# ADR-0195 업스트림 Retry-After 재시도 연동

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [ADR-0138](ADR-0138-multi-provider-llm-failover.md), [ADR-0194](ADR-0194-http-request-total-deadline.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327)
- 관련 실험: [EXP-216](../../03-experiments/EXP-216-upstream-retry-after.md)

## 문제 정의

- LLM `OpenAiChatClient`가 HTTP 429를 502/503/504와 같이 `UNAVAILABLE`로 분류하고 `Retry-After` 헤더를 버림
- `ChatCompletionServiceImpl`이 `retryBackoff × attempt`만 사용해 서버 요청 1초에도 300ms 뒤 재시도, 3600초에도 짧은 backoff 뒤 재호출
- 동기 쇼핑 비서 요청 스레드에서 긴 `Retry-After` 대기는 응답 지연과 Tomcat 스레드 장기 점유로 이어짐
- 다른 제공자 존재 시 대기보다 다음 제공자 failover 우선

## 결정

1. RFC 9110 `Retry-After`의 `delay-seconds`와 IMF-fixdate HTTP-date 해석, 과거 날짜는 `Duration.ZERO`, 해석 불가는 헤더 부재로 간주
2. 해석값을 `LlmException.retryAfter`에 실어 `ChatCompletionServiceImpl`의 라운드 종료 대기에 사용, `retryBackoff × attempt`와 비교해 큰 값 선택
3. 한 라운드의 모든 제공자 실패 시 `Retry-After` 5초 초과는 추가 라운드 없이 `UNAVAILABLE` 종료, 동기 요청 스레드 보호용 상수 상한
4. 같은 라운드의 다음 제공자 성공 시 `Retry-After` 대기 생략, [ADR-0138](ADR-0138-multi-provider-llm-failover.md) failover 우선 계약 유지
5. `Retry-After`는 429 응답에만 적용, 502/503/504 동작 유지, PayPal과 location 및 webhook 후속 후보는 [#1327](https://github.com/Neo1228/ATLAS/issues/1327)

## 5W1H

| 항목 | 내용 |
|---|---|
| Who | LLM 호출자 `OpenAiChatClient`, 재시도 조정자 `ChatCompletionServiceImpl` |
| What | 업스트림 429 `Retry-After` 해석, 라운드 대기 연동, 5초 초과 재시도 중단 |
| When | 제공자 HTTP 429에 `Retry-After` 헤더 존재, 재시도 라운드 잔여 |
| Where | `Atlas-ai` LLM provider 예외와 chat completion service |
| Why | 기존 300ms 재시도와 3600초 헤더 무시, 동기 요청 스레드 장기 대기 방지 |
| How | provider 헤더 파싱, `LlmException` 전달, max(backoff, Retry-After) 대기, 5초 초과 반복 중단 |

## 대안과 trade-off

- `Retry-After` 무시와 고정 backoff 유지: 구현 단순, 서버 요청과 어긋난 429 연쇄 위험
- `Retry-After` 무제한 대기: 정확한 준수, 동기 요청 스레드 장기 점유와 타임아웃 위험
- 5초 초과 즉시 전체 실패: 현재 구현은 같은 라운드의 다음 제공자 시도 후 다음 라운드 중단
- 429 `Retry-After`의 circuit breaker 실패 집계 유지: 기존 `UNAVAILABLE` 집계와 cooldown probe 동작 보존

## 측정과 검증

| 항목 | 개선 전 | 개선 후 |
|---|---:|---:|
| `Retry-After: 1` 뒤 성공까지 | 300ms 내외(설정 backoff) | 1122ms |
| `Retry-After: 3600` 대기 | 300ms 뒤 재시도 | 7ms `UNAVAILABLE`, 추가 요청 0건 |
| 헤더 파싱 | 0 | delay-seconds와 HTTP-date |
| 5초 초과 정책 | 0건 | 반복 중단 |

- 검증: [EXP-216](../../03-experiments/EXP-216-upstream-retry-after.md), `ChatCompletionServiceImplTest`, `OpenAiChatClientTest`
- 외부 근거: RFC 9110 10.2.3 `Retry-After`, OpenAI Rate limits의 `Retry-After` 준수 안내, MDN Retry-After
- 한계: 5초 상한은 공급자별 설정이 아닌 상수, 429 외 상태 코드 미적용, PayPal과 location 및 webhook 연동 범위 밖
