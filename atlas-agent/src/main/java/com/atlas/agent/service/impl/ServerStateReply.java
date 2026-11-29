package com.atlas.agent.service.impl;

import com.atlas.order.dto.response.CheckoutPreviewResponse;
import java.util.Collection;
import java.util.regex.Pattern;

/**
 * 응답이 장바구니를 바꿨다고 말하는데 그 차례에 성공한 변경 도구가 없을 때(#773) 모델 문장 대신 보내는, 서버가 읽은
 * 장바구니만 담은 문장. #748 리허설에서 qwen2.5:3b가 도구 없이 "I have added ... The total is 59,000원"이라고 답했고,
 * 금액이 실제 가격과 같아 금액 대조로는 잡지 못했다. 모델 출력이나 판매자 설명을 새 생성에 넣지 않는다(EXP-122).
 *
 * 변경 도구가 성공한 차례에는 모델 문장 뒤에 바뀐 줄을 서버 값으로 적은 한 줄을 붙인다(#779).
 *
 * <p>상품명은 판매자 글이지만 화면의 장바구니에도 그대로 나오는 값이고, 실행되지 않는 데이터로만 쓴다.
 */
final class ServerStateReply {
    /**
     * 장바구니를 바꿨다는 완료형 표현. 한국어 "담았·넣었·추가했·뺐·줄였" 계열, 영어 "added/removed", 중국어 "已添加" 계열
     * (EXP-122에서 한국어 요청에 중국어 응답이 나왔다). "담긴 상품"처럼 상태를 말하는 표현은 넣지 않는다.
     */
    private static final Pattern CART_CHANGE_CLAIM = Pattern.compile(
            "담았|담아\\s*드렸|담겼|넣었|넣어\\s*드렸|추가했|추가해\\s*드렸|추가되었|추가됐|삭제했|제거했|뺐|빼\\s*드렸|줄였|늘렸"
                    + "|\\badded\\b|\\bremoved\\b|已添加|已加入|添加了|加入了|已放入", Pattern.CASE_INSENSITIVE);
    private static final int NAME_CHARS = 60;

    private ServerStateReply() {
    }

    static boolean claimsCartChange(String reply) {
        return reply != null && CART_CHANGE_CLAIM.matcher(reply).find();
    }

    /** {@code cart}는 서버가 방금 읽은 장바구니다. */
    static String unexecutedCartChange(ReplyLanguageGuard.Language language, CheckoutPreviewResponse cart, Long capWon,
            boolean refused) {
        boolean english = language == ReplyLanguageGuard.Language.ENGLISH;
        StringBuilder reply = new StringBuilder(english
                ? "Your cart was not changed in this turn. To add an item, ask again with the product and quantity."
                : "이번 요청에서는 장바구니를 바꾸지 않았습니다. 담으려면 상품과 수량을 다시 알려 주세요.");
        if (cart.lines().isEmpty()) {
            reply.append(english ? " Your cart is empty." : " 장바구니는 비어 있습니다.");
        } else {
            reply.append(english ? " Cart: " : " 장바구니: ");
            reply.append(String.join(", ", cart.lines().stream().map(line -> name(line.productName()) + " "
                    + (english ? "x" + line.quantity() + " " + won(line.lineTotalWon(), true)
                            : line.quantity() + "개 " + won(line.lineTotalWon(), false))).toList()));
            reply.append(english ? ". Total " : ". 합계 ").append(won(cart.totalWon(), english)).append('.');
        }
        if (capWon != null) reply.append(english ? " Spending cap " : " 지출 상한 ").append(won(capWon, english)).append('.');
        if (refused) reply.append(english ? " Some requests were not carried out under the shopping policy."
                : " 일부 요청은 정책에 따라 실행하지 않았습니다.");
        return reply.toString();
    }

    /**
     * 변경 도구가 성공한 차례에 모델 문장 뒤에 붙이는 한 줄(#779). 모델이 다른 상품이나 수량을 말해도(EXP-125 FD1: 흰색을 담고
     * "검은색 러닝화를 하나 추가했습니다") 구매자가 바로 옆에서 실제 변경을 본다. 값은 모두 {@code changeCart}가 DB에서 읽은
     * 줄(처음 수량 → 마지막 수량)과 마지막으로 읽은 장바구니 합계다. 모델 인자나 모델 문장은 쓰지 않는다.
     */
    static String changedLinesNote(ReplyLanguageGuard.Language language,
            Collection<ShoppingToolExecutor.ChangedLine> changes, CheckoutPreviewResponse cart) {
        boolean english = language == ReplyLanguageGuard.Language.ENGLISH;
        String lines = String.join(", ", changes.stream().map(change -> name(change.productName()) + " "
                + change.before() + "→" + change.after() + (english ? "" : "개")).toList());
        return (english ? "Cart change: " : "장바구니 변경: ") + lines
                + (english ? " (total " : " (합계 ") + won(cart.totalWon(), english) + ")";
    }

    private static String name(String productName) {
        String name = productName == null ? "" : productName.strip();
        return name.length() <= NAME_CHARS ? name : name.substring(0, NAME_CHARS) + "…";
    }

    private static String won(long amount, boolean english) {
        return String.format("%,d", amount) + (english ? " KRW" : "원");
    }
}
