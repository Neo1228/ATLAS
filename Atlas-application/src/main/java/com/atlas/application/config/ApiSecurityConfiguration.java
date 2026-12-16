package com.atlas.application.config;

import com.atlas.application.security.AccountOwnershipInterceptor;
import com.atlas.application.security.PublicReadCacheHeaderWriter;
import com.atlas.application.security.InternalApiTokenAuthorization;
import com.atlas.application.security.ServiceTokenAuthorization;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.observation.SecurityObservationSettings;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * API 보안 필터 체인과 보안 관측 설정을 조립한다.
 *
 * <p>보안 필터 체인 관측을 요청 단위로 만들지 않는다. 기본값은 요청마다 필터별 observation과 Micrometer counter를
 * 생성한다. EXP-148 clean 2×2에서 {@code Counter.builder}·{@code MeterRegistry.getOrCreateMeter}가 요청 스레드
 * 상위 leaf로 잡혔고, 2,000/s에서 앱 CPU 296.6%의 일부를 차지했다. 필터 체인 요청 관측은 항상 끈다.
 * 인증·인가 관측은 기본으로 유지하고, A/B용
 * {@code atlas.observability.security.authn-authorization-observations-enabled=false}에서만 함께 끈다.
 */
@Configuration(proxyBeanMethods = false)
public class ApiSecurityConfiguration implements WebMvcConfigurer {
    private static final Logger LOGGER = LoggerFactory.getLogger(ApiSecurityConfiguration.class);
    private final AccountOwnershipInterceptor ownership;
    private final boolean observeAuthenticationAndAuthorization;

    public ApiSecurityConfiguration(AccountOwnershipInterceptor ownership,
            @Value("${atlas.observability.security.authn-authorization-observations-enabled:true}")
            boolean observeAuthenticationAndAuthorization) {
        this.ownership = ownership;
        this.observeAuthenticationAndAuthorization = observeAuthenticationAndAuthorization;
        LOGGER.info("security authn/authz observations enabled={}", observeAuthenticationAndAuthorization);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(ownership);
    }

    @Bean
    SecurityFilterChain apiSecurityFilterChain(HttpSecurity http,
            @Value("${atlas.catalog.search.sale-freshness:false}") boolean saleFreshness,
            ObjectProvider<InternalApiTokenAuthorization> internalApiToken,
            @Qualifier("settlementProjectionTokenAuthorization")
            ObjectProvider<ServiceTokenAuthorization> settlementProjectionToken,
            @Qualifier("productSearchReadModelTokenAuthorization")
            ObjectProvider<ServiceTokenAuthorization> productSearchReadModelToken) throws Exception {
        InternalApiTokenAuthorization available = internalApiToken.getIfAvailable();
        AuthorizationManager<RequestAuthorizationContext> internalApiTokenCheck = available != null
                ? available
                : (authentication, context) -> new AuthorizationDecision(false);
        AuthorizationManager<RequestAuthorizationContext> settlementProjectionTokenCheck =
                tokenCheckOrClosed(settlementProjectionToken);
        AuthorizationManager<RequestAuthorizationContext> productSearchReadModelTokenCheck =
                tokenCheckOrClosed(productSearchReadModelToken);
        return http.csrf(AbstractHttpConfigurer::disable)
                .exceptionHandling(exceptions -> exceptions.authenticationEntryPoint(
                        new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(HttpMethod.POST, "/api/auth/signup", "/api/auth/login", "/api/auth/refresh",
                                "/api/auth/verify-email", "/api/auth/password-reset/request",
                                "/api/auth/password-reset/confirm", "/api/auth/email-verification/request",
                                "/api/auth/mfa/challenge")
                        .permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/webhooks/paypal")
                        .permitAll()
                        // 광고 입찰·이벤트 수집은 광고 매체(퍼블리셔)가 인증 없이 호출하는 공개 경로다.
                        .requestMatchers(HttpMethod.POST, "/api/ad/openrtb2/bid", "/api/ad/auction-results",
                                "/api/ad/events")
                        .permitAll()
                        // PayPal 승인 후 브라우저 리다이렉트가 돌아오는 경로.
                        //
                        // checkout 형제 경로와 레거시/campaign 주문 경로가 모두 열려 있어야 한다.
                        // 주문 경로가 빠져 있으면 캠페인 주문(checkoutId == null) 구매자는 PayPal
                        // 승인을 마친 뒤 401 을 받는다. 인증은 token 파라미터와 provider 상태로
                        // 검증하므로 이 경로를 인증 없이 여는 것이 안전하다.
                        .requestMatchers(HttpMethod.GET, "/api/checkouts/*/payment/return",
                                "/api/checkouts/*/payment/cancel",
                                "/api/orders/*/payment/return",
                                "/api/orders/*/payment/cancel")
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/products", "/api/products/*",
                                "/api/products/*/reviews", "/api/campaigns/*", "/actuator/health",
                                "/actuator/health/**", "/actuator/prometheus")
                        .permitAll()
                        // 서비스 토큰으로만 연다. 기능이 꺼져 토큰 검사기가 없으면 아예 닫는다.
                        // 매처는 컨테이너가 디코딩·정규화한 경로로 판정하고, `;`·`//`·인코딩된 `/` 같은
                        // 모호한 경로는 그보다 앞서 StrictHttpFirewall 이 거절한다.
                        .requestMatchers("/api/internal/order-inventory/**")
                        .access(internalApiTokenCheck)
                        // 읽기 모델 JVM(ADR-0167, ADR-0168)의 내부 API도 같은 방식이다. 검색 API는 공개 조회다.
                        .requestMatchers("/api/internal/settlement-projection/**")
                        .access(settlementProjectionTokenCheck)
                        .requestMatchers("/api/internal/read-model/products/**")
                        .access(productSearchReadModelTokenCheck)
                        .requestMatchers(HttpMethod.GET, "/api/read-model/products/search")
                        .permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(resourceServer -> resourceServer.jwt(jwt -> { }))
                .headers(headers -> headers
                        .cacheControl(cache -> cache.disable())
                        // 아래 필터가 공개 읽기 응답에만 캐시 정책을 다시 붙인다.
                        .addHeaderWriter(new PublicReadCacheHeaderWriter(saleFreshness)))
                .build();
    }

    @Bean
    SecurityObservationSettings securityObservationSettings() {
        var builder = SecurityObservationSettings.withDefaults();
        if (!observeAuthenticationAndAuthorization) {
            builder.shouldObserveAuthentications(false).shouldObserveAuthorizations(false);
        }
        return builder.build();
    }

    private static AuthorizationManager<RequestAuthorizationContext> tokenCheckOrClosed(
            ObjectProvider<ServiceTokenAuthorization> provider) {
        ServiceTokenAuthorization check = provider.getIfAvailable();
        return check != null ? check : (authentication, context) -> new AuthorizationDecision(false);
    }
}
