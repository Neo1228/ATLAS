package com.atlas.application.config;

import com.atlas.account.security.JwtSigningKeyRing;
import com.atlas.account.service.AccountService;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import java.security.SecureRandom;
import java.text.ParseException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

@Configuration(proxyBeanMethods = false)
public class AccountJwtConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(AccountJwtConfiguration.class);

    @Bean
    SecretKey accountJwtSigningKey(@Value("${atlas.security.jwt.signing-secret:}") String configuredSecret,
            @Value("${atlas.security.jwt.allow-ephemeral-key:false}") boolean allowEphemeralKey) {
        byte[] keyBytes;
        if (configuredSecret == null || configuredSecret.isBlank()) {
            if (!allowEphemeralKey) {
                throw new IllegalStateException("ATLAS_JWT_SIGNING_SECRET is required. "
                        + "Set ATLAS_JWT_ALLOW_EPHEMERAL_KEY=true only for a single-instance local run.");
            }
            keyBytes = new byte[32];
            new SecureRandom().nextBytes(keyBytes);
            LOGGER.warn("JWT signing key가 임시 값입니다. 재시작하면 기존 access token이 무효화됩니다.");
        } else {
            try {
                keyBytes = Base64.getDecoder().decode(configuredSecret);
            } catch (IllegalArgumentException exception) {
                throw new IllegalStateException("ATLAS_JWT_SIGNING_SECRET must be Base64 encoded", exception);
            }
            if (keyBytes.length < 32) {
                throw new IllegalStateException("ATLAS_JWT_SIGNING_SECRET must decode to at least 32 bytes");
            }
        }
        return new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    @Bean
    JwtSigningKeyRing accountJwtSigningKeyRing(SecretKey accountJwtSigningKey,
            @Value("${atlas.security.jwt.signing-key-id:atlas-local-hs256}") String signingKeyId,
            @Value("${atlas.security.jwt.previous-signing-keys:}") String previousSigningKeys) {
        return new JwtSigningKeyRing(signingKeyId, accountJwtSigningKey, parsePreviousKeys(previousSigningKeys));
    }

    JwtEncoder accountJwtEncoder(SecretKey accountJwtSigningKey) {
        return accountJwtEncoder(accountJwtSigningKey, "atlas-local-hs256");
    }

    @Bean
    JwtEncoder accountJwtEncoder(SecretKey accountJwtSigningKey,
            @Value("${atlas.security.jwt.signing-key-id:atlas-local-hs256}") String signingKeyId) {
        OctetSequenceKey jwk = new OctetSequenceKey.Builder(accountJwtSigningKey)
                .algorithm(JWSAlgorithm.HS256)
                .keyID(signingKeyId)
                .build();
        return new NimbusJwtEncoder(new ImmutableJWKSet<SecurityContext>(new JWKSet(jwk)));
    }

    JwtDecoder accountJwtDecoder(SecretKey accountJwtSigningKey,
            String issuer, String audience, AccountService accounts) {
        return accountJwtDecoder(new JwtSigningKeyRing("atlas-local-hs256", accountJwtSigningKey, Map.of()),
                issuer, audience, accounts);
    }

    @Bean
    JwtDecoder accountJwtDecoder(JwtSigningKeyRing signingKeys,
            @Value("${atlas.security.jwt.issuer:http://127.0.0.1:8080}") String issuer,
            @Value("${atlas.security.jwt.audience:atlas-api}") String audience,
            AccountService accounts) {
        DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.HS256,
                new ImmutableJWKSet<>(new JWKSet(signingKeys.keys().entrySet().stream()
                        .map(entry -> (JWK) new OctetSequenceKey.Builder(entry.getValue())
                                .algorithm(JWSAlgorithm.HS256)
                                .keyID(entry.getKey())
                                .build())
                        .toList()))));
        // timestamp·issuer·audience 검증은 아래 Spring validator가 60초 skew로 담당한다.
        processor.setJWTClaimsSetVerifier((claims, context) -> { });
        NimbusJwtDecoder decoder = new NimbusJwtDecoder(processor);
        OAuth2TokenValidator<Jwt> issuerValidator = JwtValidators.createDefaultWithIssuer(issuer);
        OAuth2TokenValidator<Jwt> audienceValidator = new JwtClaimValidator<List<String>>(
                "aud", values -> values != null && values.contains(audience));
        // JWT decoder가 누락된 timestamp claim을 정규화할 수 있어 서명된 원본 claim 직접 확인.
        OAuth2TokenValidator<Jwt> requiredClaimsValidator = jwt -> {
            try {
                JWTClaimsSet claims = SignedJWT.parse(jwt.getTokenValue()).getJWTClaimsSet();
                String subject = claims.getSubject();
                String familyId = claims.getStringClaim("sid");
                if (subject != null && !subject.isBlank()
                        && claims.getIssueTime() != null && claims.getExpirationTime() != null
                        && familyId != null && !familyId.isBlank()) {
                    UUID.fromString(subject);
                    UUID.fromString(familyId);
                    return OAuth2TokenValidatorResult.success();
                }
            } catch (ParseException | IllegalArgumentException exception) {
                return OAuth2TokenValidatorResult.failure(new OAuth2Error(
                        "invalid_token", "JWT claims could not be parsed", null));
            }
            return OAuth2TokenValidatorResult.failure(new OAuth2Error(
                    "invalid_token", "JWT sub, sid, iat, and exp claims are required", null));
        };
        OAuth2TokenValidator<Jwt> activeFamilyValidator = jwt -> {
            UUID accountId;
            UUID familyId;
            try {
                accountId = UUID.fromString(jwt.getSubject());
                familyId = UUID.fromString(jwt.getClaimAsString("sid"));
            } catch (IllegalArgumentException | NullPointerException exception) {
                return OAuth2TokenValidatorResult.failure(new OAuth2Error(
                        "invalid_token", "JWT refresh family claim is invalid", null));
            }
            if (accounts.isAccessTokenFamilyActive(accountId, familyId)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(new OAuth2Error(
                    "invalid_token", "JWT refresh family is revoked, expired, or inactive", null));
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                issuerValidator, audienceValidator, requiredClaimsValidator, activeFamilyValidator));
        return decoder;
    }

    private static Map<String, SecretKey> parsePreviousKeys(String configured) {
        Map<String, SecretKey> keys = new LinkedHashMap<>();
        if (configured == null || configured.isBlank()) return keys;
        for (String item : configured.split(",")) {
            String entry = item.trim();
            if (entry.isEmpty()) continue;
            int separator = entry.indexOf(':');
            if (separator <= 0 || separator == entry.length() - 1) {
                throw new IllegalStateException(
                        "ATLAS_JWT_PREVIOUS_SIGNING_KEYS entries must use key-id:Base64-secret");
            }
            String keyId = entry.substring(0, separator).trim();
            String secret = entry.substring(separator + 1).trim();
            if (keys.putIfAbsent(keyId, decodeSigningKey(secret,
                    "ATLAS_JWT_PREVIOUS_SIGNING_KEYS key " + keyId)) != null) {
                throw new IllegalStateException("duplicate JWT signing key id in ATLAS_JWT_PREVIOUS_SIGNING_KEYS: "
                        + keyId);
            }
        }
        return keys;
    }

    private static SecretKey decodeSigningKey(String encoded, String variable) {
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(variable + " must be Base64 encoded", exception);
        }
        if (keyBytes.length < 32) {
            throw new IllegalStateException(variable + " must decode to at least 32 bytes");
        }
        return new SecretKeySpec(keyBytes, "HmacSHA256");
    }
}
