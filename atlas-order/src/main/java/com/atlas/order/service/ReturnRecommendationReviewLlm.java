package com.atlas.order.service;

/**
 * 반품 권고 LLM 검토 층({@link ReturnRecommendationReviewer})이 모델을 부르는 계약이다.
 *
 * <p>order가 소유하고 AI 모듈({@code atlas-ai})이 OpenAI 호환 클라이언트로 구현한다. AI 모듈의 쇼핑 비서가 order에
 * 의존하므로 order가 AI 모듈에 의존하면 순환이 생긴다. 계약을 order에 두면 의존은 ai → order 한 방향이다.
 * 구현 빈이 없으면(AI 모듈 없이 order만 쓰는 구성) 검토 층은 꺼진 것과 같다.
 *
 * <p>모델 출력은 신뢰하지 않는 입력이다. 어떤 출력을 반영할지는 이 계약이 아니라 검토 층의 해석이 정한다.
 */
public interface ReturnRecommendationReviewLlm {
    /** 모델 호출이 설정돼 있는지. {@code false}면 검토 층은 {@link #complete}를 부르지 않는다. */
    boolean enabled();

    /**
     * 시스템 지시와 사용자 메시지 하나로 도구 없이 한 번 완성하고 응답 본문을 돌려준다(없으면 {@code null}).
     * 시간 초과, 한도 초과, 형식 오류는 {@link RuntimeException}으로 던진다. 검토 층은 그때 규칙 결과를 쓴다.
     */
    String complete(String systemPrompt, String userPrompt, int maxCompletionTokens, long tokenBudget);
}
