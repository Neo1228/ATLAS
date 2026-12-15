package com.atlas.application.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.function.Supplier;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

/**
 * 읽기 모델 JVM의 내부 API에 붙이는 서비스 토큰 검사(정산 조회 투영, 상품 검색 재색인). 경로 판정은 하지 않는다.
 * {@code ApiSecurityConfiguration}이 이 검사를 붙일 경로를 고르고, 판정은 Spring Security의 요청 매처가 컨테이너가
 * 디코딩·정규화한 경로로 한다({@code InternalApiTokenAuthorization}과 같은 이유). 기능마다 토큰이 달라 bean이 아니라 설정 클래스가
 * 기능별로 하나씩 만든다.
 */
public class ServiceTokenAuthorization implements AuthorizationManager<RequestAuthorizationContext> {
    private static final String TOKEN_HEADER = "X-Atlas-Service-Token";
    private static final int MIN_TOKEN_LENGTH = 32;
    private final byte[] expectedToken;

    /** @param propertyName 토큰을 받은 설정 이름. 짧은 토큰이면 기동을 막는 오류 메시지에만 쓴다 */
    public ServiceTokenAuthorization(String token, String propertyName) {
        if (token == null || token.length() < MIN_TOKEN_LENGTH) {
            throw new IllegalStateException(propertyName + " must contain at least " + MIN_TOKEN_LENGTH + " characters");
        }
        expectedToken = token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public AuthorizationResult authorize(Supplier<? extends Authentication> authentication,
            RequestAuthorizationContext context) {
        String suppliedToken = context.getRequest().getHeader(TOKEN_HEADER);
        byte[] supplied = suppliedToken == null ? new byte[0] : suppliedToken.getBytes(StandardCharsets.UTF_8);
        return new AuthorizationDecision(MessageDigest.isEqual(expectedToken, supplied));
    }
}
