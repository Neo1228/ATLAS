package com.atlas.account.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.account.model.AccountActionTokenPurpose;
import com.atlas.account.repository.AccountRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ActionTokenIssuerTest {
    private static final Instant NOW = Instant.parse("2026-12-16T00:00:00Z");
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final ActionTokenIssuer issuer = new ActionTokenIssuer(accounts, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void staleRequestDoesNotReplaceNewerActionToken() {
        UUID accountId = UUID.randomUUID();
        Instant older = NOW.minusSeconds(60);
        when(accounts.replaceActionTokenForRequest(eq(accountId), eq(AccountActionTokenPurpose.EMAIL_VERIFICATION),
                any(), eq(older), eq(NOW), eq(NOW.plus(Duration.ofHours(24))))).thenReturn(false);

        assertThat(issuer.issueForRequest(accountId, AccountActionTokenPurpose.EMAIL_VERIFICATION, older)).isNull();
        verify(accounts).replaceActionTokenForRequest(eq(accountId), eq(AccountActionTokenPurpose.EMAIL_VERIFICATION),
                any(), eq(older), eq(NOW), eq(NOW.plus(Duration.ofHours(24))));
    }

    @Test
    void delayedRequestUsesIssuanceTimeForExpiryAndRequestTimeForOrdering() {
        UUID accountId = UUID.randomUUID();
        Instant requestedAt = NOW.minus(Duration.ofMinutes(31));
        when(accounts.replaceActionTokenForRequest(eq(accountId), eq(AccountActionTokenPurpose.PASSWORD_RESET),
                any(), eq(requestedAt), eq(NOW), eq(NOW.plus(Duration.ofMinutes(30))))).thenReturn(true);

        assertThat(issuer.issueForRequest(accountId, AccountActionTokenPurpose.PASSWORD_RESET, requestedAt))
                .isNotBlank();
        verify(accounts).replaceActionTokenForRequest(eq(accountId), eq(AccountActionTokenPurpose.PASSWORD_RESET),
                any(), eq(requestedAt), eq(NOW), eq(NOW.plus(Duration.ofMinutes(30))));
    }
}
