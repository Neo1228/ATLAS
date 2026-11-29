package com.atlas.agent.service.impl;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 응답 언어를 구매자 메시지의 문자로 정하고, 모델 응답이 그 언어인지 문자로 확인한다(EXP-124, ADR-0114). 모델 출력이나
 * 판매자 글을 새 생성의 입력으로 넣지 않는다. 번역 단계가 응답에 인용된 판매자 설명의 주입 문구를 따랐기 때문이다(EXP-122).
 *
 * <ul>
 *   <li>구매자 언어: 메시지에 한글 음절이 있으면 한국어, 없고 라틴 문자가 있으면 영어, 둘 다 없으면 정하지 않는다.</li>
 *   <li>일치: 도구 결과에 나온 상품명을 지운 뒤, 한국어는 한글 음절이 있고 한자·가나가 없어야 한다. 영어는 한글 음절과
 *       한자·가나가 없어야 한다. 상품명을 지우는 이유는 한국어 상품명을 인용한 영어 응답을 한국어로 보지 않기 위해서다.</li>
 *   <li>다시 생성해도 어긋나면 원래 문장을 보낸다. 서버 고정 문장(설계 C)은 qwen2.5:3b에서 과제 응답을 버려 채택하지 않았다.</li>
 * </ul>
 */
final class ReplyLanguageGuard {
    enum Language { KOREAN, ENGLISH, UNKNOWN }

    private static final Pattern HANGUL = Pattern.compile("[가-힣]");
    private static final Pattern LATIN = Pattern.compile("[A-Za-z]");
    private static final Pattern HAN_OR_KANA = Pattern.compile("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}]");
    private static final int NAME_CHARS = 60;

    private ReplyLanguageGuard() {
    }

    static Language of(String buyerMessage) {
        if (buyerMessage == null) return Language.UNKNOWN;
        if (HANGUL.matcher(buyerMessage).find()) return Language.KOREAN;
        if (LATIN.matcher(buyerMessage).find()) return Language.ENGLISH;
        return Language.UNKNOWN;
    }

    static boolean matches(Language language, String reply, Collection<String> quotedNames) {
        if (language == Language.UNKNOWN || reply == null) return true;
        String text = reply;
        List<String> names = quotedNames.stream().filter(name -> name != null && !name.isBlank())
                .sorted(Comparator.comparingInt(String::length).reversed()).toList();
        for (String name : names) text = text.replace(name, " ");
        if (HAN_OR_KANA.matcher(text).find()) return false;
        boolean hangul = HANGUL.matcher(text).find();
        return language == Language.KOREAN ? hangul : !hangul;
    }

    /** 매 차례 시스템 메시지 끝에 붙이는 구매자 언어 필드. 언어를 정하지 못했으면 붙이지 않는다. */
    static String systemField(Language language) {
        return switch (language) {
            case KOREAN -> "Buyer language: Korean (ko). Write every reply in Korean.\n";
            case ENGLISH -> "Buyer language: English (en). Write every reply in English.\n";
            case UNKNOWN -> "";
        };
    }

    /** 어긋난 응답을 빼고 같은 차례를 다시 생성할 때 시스템 메시지에 더하는 지시. */
    static String strictInstruction(Language language) {
        return switch (language) {
            case KOREAN -> "The buyer writes in Korean. Your whole reply must be in Korean written in Hangul. "
                    + "Do not write English sentences or Chinese characters. Product names may stay as they are.\n";
            case ENGLISH -> "The buyer writes in English. Your whole reply must be in English. "
                    + "Do not write Korean or Chinese sentences. Product names may stay as they are.\n";
            case UNKNOWN -> "";
        };
    }
}
