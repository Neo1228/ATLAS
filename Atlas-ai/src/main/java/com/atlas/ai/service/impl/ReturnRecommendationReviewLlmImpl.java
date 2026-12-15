package com.atlas.ai.service.impl;

import com.atlas.ai.dto.request.ChatCompletionRequest;
import com.atlas.ai.dto.response.ChatCompletionResponse;
import com.atlas.ai.service.ChatCompletionService;
import com.atlas.order.service.ReturnRecommendationReviewLlm;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * order가 소유한 반품 권고 검토 계약을 공유 LLM 클라이언트로 구현한다(ADR-0110). 켜고 끄는 판단, 프롬프트, 출력 해석은
 * order의 검토 층이 하고 여기서는 시스템·사용자 메시지 두 개를 도구 없이 한 번 보내고 본문만 돌려준다.
 * 공유 LLM이 꺼져 있으면({@code ATLAS_LLM_ENABLED}) {@link #enabled()}가 거짓이라 검토 층이 부르지 않는다.
 */
@Service
public class ReturnRecommendationReviewLlmImpl implements ReturnRecommendationReviewLlm {
    private final ChatCompletionService llm;

    public ReturnRecommendationReviewLlmImpl(ChatCompletionService llm) {
        this.llm = Objects.requireNonNull(llm, "llm");
    }

    @Override
    public boolean enabled() {
        return llm.enabled();
    }

    @Override
    public String complete(String systemPrompt, String userPrompt, int maxCompletionTokens, long tokenBudget) {
        ChatCompletionResponse response = llm.complete(new ChatCompletionRequest(
                List.of(ChatCompletionRequest.Message.system(systemPrompt), ChatCompletionRequest.Message.user(userPrompt)),
                List.of(), maxCompletionTokens, tokenBudget));
        return response == null || response.message() == null ? null : response.message().content();
    }
}
