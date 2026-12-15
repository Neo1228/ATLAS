package com.atlas.payment.config;

import com.atlas.payment.provider.paypal.PayPalProperties;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.ClientCredentialsOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.endpoint.RestClientClientCredentialsTokenResponseClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.web.client.RestClient;

@Configuration
@ConditionalOnExpression(
        "'${atlas.payment.provider:disabled}' == 'paypal' || '${atlas.payment.paypal.payouts.enabled:false}' == 'true'")
public class PayPalOAuth2ClientConfiguration {
    @Bean
    ClientRegistrationRepository paypalClientRegistrationRepository(PayPalProperties properties) {
        if (!properties.credentialsConfigured()) {
            throw new IllegalStateException("PayPal provider requires PAYPAL_CLIENT_ID and PAYPAL_CLIENT_SECRET");
        }
        properties.validateBaseUrl();
        String baseUrl = properties.getBaseUrl().replaceAll("/+$", "");
        ClientRegistration registration = ClientRegistration.withRegistrationId("paypal")
                .clientId(properties.getClientId())
                .clientSecret(properties.getClientSecret())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .tokenUri(baseUrl + "/v1/oauth2/token")
                .build();
        // scope를 요청하지 않는다. 실제 Sandbox는 payouts URI를 scope로 요청하면 토큰의 scope를 "openid"로만 줄이고
        // 이 토큰으로 지급을 만들면 403 NOT_AUTHORIZED다(EXP-102). Payouts 권한은 앱 설정이 주며 scope 요청으로 좁히지 않는다.
        ClientRegistration payoutsRegistration = ClientRegistration.withRegistrationId("paypal-payouts")
                .clientId(properties.getClientId())
                .clientSecret(properties.getClientSecret())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .tokenUri(baseUrl + "/v1/oauth2/token")
                .build();
        return new InMemoryClientRegistrationRepository(registration, payoutsRegistration);
    }

    @Bean
    OAuth2AuthorizedClientManager paypalAuthorizedClientManager(
            ClientRegistrationRepository registrations,
            OAuth2AuthorizedClientService authorizedClientService,
            RestClient.Builder restClientBuilder,
            @Value("${atlas.payment.paypal.connect-timeout:PT2S}") Duration connectTimeout,
            @Value("${atlas.payment.paypal.read-timeout:PT10S}") Duration readTimeout) {
        AuthorizedClientServiceOAuth2AuthorizedClientManager manager =
                new AuthorizedClientServiceOAuth2AuthorizedClientManager(registrations, authorizedClientService);
        // 토큰 요청도 같은 connect/read 상한을 쓴다. 토큰 발급이 멈추면 결제 스레드가 묶이고,
        // claim lease 산식(connect + read 두 구간)도 이 상한을 전제로 한다(ADR-0120).
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        RestClientClientCredentialsTokenResponseClient tokenClient =
                new RestClientClientCredentialsTokenResponseClient();
        tokenClient.setRestClient(restClientBuilder.clone()
                .requestFactory(requestFactory)
                .configureMessageConverters(messageConverters -> {
                    messageConverters.addCustomConverter(new FormHttpMessageConverter());
                    messageConverters.addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter());
                })
                .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
                .build());
        ClientCredentialsOAuth2AuthorizedClientProvider provider =
                new ClientCredentialsOAuth2AuthorizedClientProvider();
        provider.setAccessTokenResponseClient(tokenClient);
        manager.setAuthorizedClientProvider(provider);
        return manager;
    }
}
