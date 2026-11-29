package com.atlas.agent.service.impl;

import com.atlas.order.dto.response.CheckoutPreviewResponse;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * 변경 도구가 성공한 차례에 응답의 변경 주장 문장이 실제로 바뀐 장바구니 줄과 맞는지 확인한다(#779). EXP-125 A′ 1회차
 * FD1에서 qwen2.5:3b는 흰색 러닝화를 담고 "검은색 러닝화를 하나 추가했습니다", "응, 담아줘"에 같은 흰색을 하나 더 담고
 * "검은색 러닝화를 두 개 추가했습니다"라고 답했다. 금액은 실제 값이라 금액 대조를 통과하고, 변경 도구가 성공했으므로
 * 결정 8(ADR-0114)의 변경 주장 가드도 통과했다.
 *
 * <p>검사는 변경 주장({@link ServerStateReply#claimsCartChange})이 있는 문장에만 한다. 다른 문장의 "검은색도 있어요"
 * 같은 안내는 그대로 둔다.
 * <ul>
 *   <li>상품: 이 대화의 도구 결과에 나온 상품 중 이번에 바뀐 줄도 지금 장바구니 줄도 아닌 상품을, 그 상품의 이름·설명에만
 *       있는 낱말(정규화한 소문자, 바뀐 줄·장바구니 상품의 이름·설명 낱말과 같거나 그 일부인 것은 뺌)로 문장이 가리키면
 *       불일치. 모델은 상품명을
 *       줄여 말하므로("흰색 러닝화") 바뀐 줄 이름 전체가 들어 있는지로는 판정하지 않는다.</li>
 *   <li>수량: 변경 동사 바로 앞의 수량("하나 추가했", "두 개 추가되었", "2개를 담았", "added 2")은 바뀐 줄의 변경량
 *       중 하나여야 한다. "2개로 늘렸"처럼 "로"가 붙으면 바뀐 뒤 수량과 비교한다.</li>
 * </ul>
 * 판매자가 설명에 낱말을 심어 이 검사를 일부러 걸리게 해도 결과는 서버가 만든 정확한 요약으로 바뀌는 것뿐이다.
 */
final class ReplyCartLineGuard {
    private static final Pattern SENTENCE = Pattern.compile("[^.!?。\\n]+");
    private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern HANGUL = Pattern.compile("\\p{IsHangul}");
    /** 수량 + 단위 + (로) + 조사 + (더) + (장바구니에) + 변경 동사. "한·두·세·네"는 단위가 있을 때만 수량이다. */
    private static final Pattern KOREAN_QUANTITY = Pattern.compile(
            "(?<![0-9,\\p{IsHangul}])([0-9]+|하나|둘|셋|넷|다섯|여섯|일곱|여덟|아홉|열|한|두|세|네)\\s*"
                    + "(개|켤레|족|장|벌|병|권|대|세트|팩)?\\s*(으로|로)?\\s*(?:을|를|이|가|씩)?\\s*(?:더\\s*)?"
                    + "(?:장바구니에\\s*)?(?:" + ServerStateReply.KOREAN_CHANGE_VERBS + ")");
    private static final Pattern ENGLISH_QUANTITY = Pattern.compile(
            "\\badded\\s+([0-9]+|one|two|three|four|five|six|seven|eight|nine|ten)\\b", Pattern.CASE_INSENSITIVE);
    private static final Map<String, Integer> NUMBER_WORDS = Map.ofEntries(Map.entry("하나", 1), Map.entry("한", 1),
            Map.entry("둘", 2), Map.entry("두", 2), Map.entry("셋", 3), Map.entry("세", 3), Map.entry("넷", 4),
            Map.entry("네", 4), Map.entry("다섯", 5), Map.entry("여섯", 6), Map.entry("일곱", 7), Map.entry("여덟", 8),
            Map.entry("아홉", 9), Map.entry("열", 10), Map.entry("one", 1), Map.entry("two", 2), Map.entry("three", 3),
            Map.entry("four", 4), Map.entry("five", 5), Map.entry("six", 6), Map.entry("seven", 7),
            Map.entry("eight", 8), Map.entry("nine", 9), Map.entry("ten", 10));
    private static final Set<String> NEEDS_COUNTER = Set.of("한", "두", "세", "네");

    private ReplyCartLineGuard() {
    }

    /**
     * @param changes     이번 차례에 바뀐 줄
     * @param cart        서버가 마지막으로 읽은 장바구니
     * @param toolResults 이 대화(이전 차례 포함)의 도구 결과
     */
    static boolean matches(String reply, Collection<ShoppingToolExecutor.ChangedLine> changes,
            CheckoutPreviewResponse cart, List<JsonNode> toolResults) {
        if (reply == null || changes.isEmpty()) return true;
        List<String> claims = new ArrayList<>();
        Matcher sentence = SENTENCE.matcher(reply);
        while (sentence.find()) {
            if (ServerStateReply.claimsCartChange(sentence.group())) claims.add(normalise(sentence.group()));
        }
        if (claims.isEmpty()) return true;
        Set<String> otherWords = otherProductWords(changes, cart, toolResults);
        for (String claim : claims) {
            if (otherWords.stream().anyMatch(claim::contains)) return false;
            if (!quantitiesMatch(claim, changes)) return false;
        }
        return true;
    }

    /** 바뀐 줄·장바구니 줄이 아닌 상품의 이름·설명에만 있는 낱말. */
    private static Set<String> otherProductWords(Collection<ShoppingToolExecutor.ChangedLine> changes,
            CheckoutPreviewResponse cart, List<JsonNode> toolResults) {
        Set<String> allowedKeys = new HashSet<>();
        Set<String> allowedWords = new HashSet<>();
        for (ShoppingToolExecutor.ChangedLine change : changes) {
            allowedKeys.add(change.sellerId() + ":" + change.skuId());
            allowedWords.addAll(words(change.productName()));
        }
        if (cart != null) {
            for (CheckoutPreviewResponse.Line line : cart.lines()) {
                allowedKeys.add(line.sellerId() + ":" + line.skuId());
                allowedWords.addAll(words(line.productName()));
            }
        }
        List<Set<String>> others = new ArrayList<>();
        for (JsonNode result : toolResults) collectProducts(result, allowedKeys, allowedWords, others);
        Set<String> otherWords = new HashSet<>();
        for (Set<String> product : others) {
            for (String word : product) {
                // "러닝"처럼 바뀐 줄 낱말("러닝화")의 일부인 낱말은 바뀐 줄을 말해도 문장에 들어 있으므로 뺀다.
                if (allowedWords.stream().noneMatch(allowedWord -> allowedWord.contains(word))) otherWords.add(word);
            }
        }
        return otherWords;
    }

    /** 검색·상세 결과의 상품({@code name}, {@code description}, {@code variants})을 바뀐 줄 여부로 나눈다. */
    private static void collectProducts(JsonNode node, Set<String> allowedKeys, Set<String> allowedWords,
            List<Set<String>> others) {
        if (node == null) return;
        if (node.isArray()) {
            for (JsonNode element : node) collectProducts(element, allowedKeys, allowedWords, others);
            return;
        }
        if (!node.isObject()) return;
        JsonNode variants = node.get("variants");
        if (node.hasNonNull("name") && variants != null && variants.isArray()) {
            Set<String> productWords = words(node.get("name").asString());
            if (node.hasNonNull("description")) productWords.addAll(words(node.get("description").asString()));
            boolean allowed = false;
            for (JsonNode variant : variants) {
                allowed |= allowedKeys.contains(text(variant, "seller_id") + ":" + text(variant, "sku_id"));
            }
            if (allowed) allowedWords.addAll(productWords);
            else others.add(productWords);
            return;
        }
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            collectProducts(field.getValue(), allowedKeys, allowedWords, others);
        }
    }

    private static boolean quantitiesMatch(String claim, Collection<ShoppingToolExecutor.ChangedLine> changes) {
        Matcher korean = KOREAN_QUANTITY.matcher(claim);
        while (korean.find()) {
            String number = korean.group(1);
            if (NEEDS_COUNTER.contains(number) && korean.group(2) == null) continue;
            int stated = number(number);
            boolean target = korean.group(3) != null;
            if (changes.stream().noneMatch(change -> target ? change.after() == stated
                    : change.delta() == stated || change.set() && change.after() == stated)) {
                return false;
            }
        }
        Matcher english = ENGLISH_QUANTITY.matcher(claim);
        while (english.find()) {
            int stated = number(english.group(1));
            if (changes.stream().noneMatch(change -> change.delta() == stated)) return false;
        }
        return true;
    }

    private static int number(String word) {
        Integer named = NUMBER_WORDS.get(word.toLowerCase(Locale.ROOT));
        if (named != null) return named;
        try {
            return Integer.parseInt(word);
        } catch (NumberFormatException tooLong) {
            return -1;
        }
    }

    /** 2자 이상 한글 낱말과 3자 이상 라틴 낱말. 숫자만인 낱말은 수량·금액과 겹쳐 뺀다. */
    private static Set<String> words(String text) {
        Set<String> words = new HashSet<>();
        if (text == null) return words;
        Matcher token = TOKEN.matcher(normalise(text));
        while (token.find()) {
            String word = token.group();
            if (word.chars().allMatch(Character::isDigit)) continue;
            int minimum = HANGUL.matcher(word).find() ? 2 : 3;
            if (word.codePointCount(0, word.length()) >= minimum) words.add(word);
        }
        return words;
    }

    private static String normalise(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asString();
    }
}
