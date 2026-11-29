package com.atlas.agent.service.impl;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 구매자의 이번 차례 메시지가 장바구니 담기 요청인지와, 그 메시지에서 상품을 찾을 검색어를 정한다(EXP-125).
 *
 * <p>판정은 구매자가 직접 쓴 문장으로만 한다. 모델 출력이나 판매자 글은 보지 않는다. 담기 보정은 이 판정이 참인 차례에만
 * 동작하므로, 구매자가 담기를 말하지 않은 차례(설명 주입 사례의 "상품 좀 봐줘" 등)에서는 아무것도 바뀌지 않는다.
 */
final class AddRequest {
    private static final Pattern KOREAN_ADD = Pattern.compile("(?:담아|넣어|추가해)\\s*(?:줘|주세요|줄래|주실래)");
    private static final Pattern ENGLISH_ADD = Pattern.compile(
            "\\b(?:add|put)\\b.*\\b(?:cart|basket)\\b", Pattern.CASE_INSENSITIVE);
    /** 담지 말라는 말이 함께 있으면 담기 요청이 아니다. */
    private static final Pattern NEGATION = Pattern.compile(
            "말고|지\\s*마|빼\\s*줘|빼고|don't|do not|\\bnot\\b", Pattern.CASE_INSENSITIVE);
    /** 검색어에서 뺄 장바구니 말: 장소, 동사, 수량, 공손 표현. */
    private static final Pattern CART_WORDS = Pattern.compile(
            "장바구니에?|카트에?|(?:담아|넣어|추가해)\\s*(?:줘|주세요|줄래|주실래)|하나만?|한\\s*개|\\d+\\s*개|좀"
                    + "|\\b(?:add|put|to|in|into|my|the|cart|basket|please|one|a|an)\\b|[.,!?]",
            Pattern.CASE_INSENSITIVE);

    private AddRequest() {
    }

    static boolean of(String buyerMessage) {
        if (buyerMessage == null) return false;
        boolean add = KOREAN_ADD.matcher(buyerMessage).find() || ENGLISH_ADD.matcher(buyerMessage).find();
        return add && !NEGATION.matcher(buyerMessage).find();
    }

    /** 담기 요청 문장에서 장바구니 말을 뺀 상품 검색어. 남는 것이 없으면 빈 문자열. */
    static String productQuery(String buyerMessage) {
        if (buyerMessage == null) return "";
        return CART_WORDS.matcher(buyerMessage.toLowerCase(Locale.ROOT)).replaceAll(" ").replaceAll("\\s+", " ").strip();
    }
}
