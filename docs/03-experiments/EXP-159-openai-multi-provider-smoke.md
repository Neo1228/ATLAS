# EXP-159: 실제 OpenAI 다중 공급자 smoke

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `S0/P0`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: ✓ 완료, 2건 통과
- 날짜: 2026-12-07
- 관련:
  - [#1092](https://github.com/Neo1228/ATLAS/issues/1092)
  - [ADR-0138](../02-decisions/adr/ADR-0138-multi-provider-llm-failover.md), [EXP-158](EXP-158-authn-authorization-observation-ab.md)

**결론: OpenAI `gpt-4o-mini` 실제 호출과 unreachable 첫 공급자에서 OpenAI fallback이 모두 통과했다. 두 호출 모두 usage가 있었고, API key는 환경 변수에서만 읽었다.**

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | 2 calls |
| dataset | OpenAI; unreachable provider |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | provider smoke; no load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적

MockWebServer 테스트는 HTTP 계약만 검증한다. 실제 OpenAI endpoint에서 `atlas.llm.providers` 조립, API key header, chat completions 응답 해석을 확인한다. 두 번째 사례는 첫 공급자 연결 실패 뒤 다음 공급자로 넘어가는 경로를 실제 OpenAI 호출로 확인한다.

## 조건

- 테스트: `OpenAiMultiProviderSmokeTest`, 기본 `check`에서 skip
- `ATLAS_LLM_LIVE_SMOKE=true`
- `ATLAS_LLM_OPENAI_MODEL=gpt-4o-mini`
- `ATLAS_LLM_OPENAI_BASE_URL=https://api.openai.com/v1`
- `OPENAI_API_KEY`: 실행 shell 환경 변수로만 주입, 저장·출력 0건
- 요청: `Reply with exactly: OK`, `max_tokens=16`, `temperature=0`
- `atlas.llm.multi-provider=true`, `max-attempts=1`

## 결과

| 사례 | 공급자 | 시간 | 결과 |
|---|---|---:|---|
| 단일 OpenAI | `openai` | 0.623s | 응답 본문 non-blank, usage 존재 |
| fallback | `unreachable` → `openai` | 2.565s | 첫 공급자 연결 실패 뒤 OpenAI 응답, usage 존재 |

- 테스트 집계: 2 tests, failure 0, error 0, skipped 0
- unreachable 공급자는 `http://127.0.0.1:9/v1`; 연결 실패는 `UNAVAILABLE`로 분류되고 다음 공급자로 이동
- OpenAI 응답 본문·usage: 테스트 내부 검증, 원문 저장 0

## 실행

```bash
ATLAS_LLM_LIVE_SMOKE=true \
ATLAS_LLM_OPENAI_MODEL=gpt-4o-mini \
OPENAI_API_KEY=<shell environment only> \
  ./gradlew :atlas-application:test --tests 'com.atlas.ai.config.OpenAiMultiProviderSmokeTest'
```

## 판정

- `.env`, 문서, 로그에 API key 0건
- OpenAI 단일 provider 경로와 failover 경로 모두 실제 endpoint에서 통과
- `401`/`403`: failover 제외, key 오류 즉시 실패
- 응답 시간 초과: 과금 중복 방지, failover 제외

## 한계

- 모델: `gpt-4o-mini` 1개, 사례당 1회. 모델별 비용·품질 비교 아님
- 실제 로컬 공급자 fallback은 local LLM을 중지한 상태라 미검증. unreachable 공급자 → OpenAI 방향만 검증
- OpenAI rate limit·장애 주입: 미실시
- 출력 원문·usage 값: 저장 0

## 시각화

- N/A: 외부 API smoke, 앱 UI, 대시보드 화면 0; 증거는 Gradle test XML, 위 실행 명령

## 검증 상태

- OpenAI 실제 호출: `측정`
- unreachable → OpenAI failover: `측정`
- API key 비노출: `측정`(환경 변수만 사용)
- 로컬 공급자 fallback: `추가 검증`
