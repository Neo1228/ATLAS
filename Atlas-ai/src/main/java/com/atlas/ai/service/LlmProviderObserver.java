package com.atlas.ai.service;

import java.time.Duration;

/**
 * 공급자 호출 결과를 관측 계층에 전달한다. 구현이 없으면 no-op이다.
 *
 * <p>tag에는 공급자 이름과 결과만 쓰고 모델·프롬프트·key는 넣지 않는다. 공급자 이름은 설정에서 오며
 * 사용자 입력이 아니다.
 */
public interface LlmProviderObserver {
    LlmProviderObserver NOOP = new LlmProviderObserver() {
        @Override
        public void attempt(String provider, String outcome, Duration latency) {
        }

        @Override
        public void failover(String fromProvider, String toProvider) {
        }
    };

    /** 호출 한 번의 결과. outcome은 success, unavailable, timeout, invalid_response 등이다. */
    void attempt(String provider, String outcome, Duration latency);

    /** 한 공급자의 재시도 불가능한 실패 뒤 다음 공급자로 넘어간 사건. */
    void failover(String fromProvider, String toProvider);
}
