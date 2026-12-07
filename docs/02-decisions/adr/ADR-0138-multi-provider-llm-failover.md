# ADR-0138: OpenAI 호환 다중 공급자 failover

- 상태: 채택
- 날짜: 2026-12-07
- 관련:
  - [ADR-0109](ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0127](ADR-0127-config-keys-must-reach-settings-and-internal-values-are-constants.md)
  - [#1088](https://github.com/Neo1228/ATLAS/issues/1088)

## 맥락

`atlas-ai`는 OpenAI 호환 `POST /chat/completions` 한 공급자만 지원한다. 공급자 장애나 429/5xx에서 다른 공급자로 넘어갈 수 없고, OpenAI와 로컬 모델을 함께 쓰려면 base URL과 model을 바꾸며 재시작해야 한다. API key는 환경 변수에만 두는 기존 계약을 유지해야 한다.

## 결정

- `atlas.llm.providers`: OpenAI 호환 공급자 순서 목록
- `atlas.llm.multi-provider=true`: 목록 사용; 기본값 `false`: 기존 단일 공급자 동작 유지
- 공급자 필드: `name`, `base-url`, `api-key`, `model`, 선택 `connect-timeout`, `read-timeout`
- `model` 또는 `base-url`이 빈 공급자: 조립 단계에서 제외
- failover 대상: 연결 실패, 429, 502, 503, 504
- 응답 시간 초과: 과금 가능성으로 failover와 재시도 제외
- 재시도: `atlas.llm.max-attempts` 라운드; 한 라운드의 모든 공급자 `UNAVAILABLE`이면 다음 라운드
- API key: 환경 변수 전용, 설정 파일, 로그, 예외 메시지 기록 0

## 결과

- OpenAI 첫 공급자, 로컬 OpenAI 호환 endpoint fallback 구성
- 공급자 장애 시 같은 요청의 다른 공급자 전송 가능; 모델·토큰 단가 차이는 호출자 예산으로 제한
- 응답 시간 초과: failover 제외, 기존과 같은 `TIMEOUT`
- Anthropic Messages, Google Gemini generateContent 같은 비호환 API: 목록 제외; 필요 시 별도 adapter·계약
- 기존 `ATLAS_LLM_BASE_URL`, `ATLAS_LLM_MODEL`, `ATLAS_LLM_API_KEY` 단일 설정 유지
- 호출 시도, 지연, failover는 Micrometer `atlas.llm.provider.*`로 기록, provider 이름 중복은 기동 실패

## 대안

- base URL만 바꾸는 운영 재시작: 장애 시 자동 failover 불가
- 모든 공급자에 동시에 보내고 첫 응답 사용: 비용과 부작용이 두 배가 되어 제외
- timeout도 failover: 과금 중복 위험으로 제외
