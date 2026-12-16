package com.atlas.application.controller.payment;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.atlas.application.service.PayPalWebhookService;
import org.springframework.web.server.ResponseStatusException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class PayPalWebhookControllerTest {
    private static final Instant NOW = Instant.parse("2026-12-16T00:00:00Z");
    private final PayPalWebhookService webhooks = mock(PayPalWebhookService.class);
    private final PayPalWebhookController controller = new PayPalWebhookController(webhooks,
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void rejectsBadSignatureHeadersBeforeCallingProvider() {
        assertThatThrownBy(() -> controller.receive("MD5", "https://api-m.sandbox.paypal.com/cert/CERT-1",
                "transmission-1", "signature-1", NOW.toString(), "{}"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.receive("SHA256withRSA", "http://169.254.169.254/cert",
                "transmission-1", "signature-1", NOW.toString(), "{}"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.receive("SHA256withRSA",
                "https://api-m.sandbox.paypal.com/cert/CERT-1", "transmission-1", "signature-1",
                NOW.minusSeconds(16 * 60).toString(), "{}"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.receive("SHA256withRSA",
                "https://api-m.sandbox.paypal.com/cert/CERT-1", "transmission-1", "signature-1",
                NOW.toString(), "x".repeat(1_048_577)))
                .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(webhooks);
    }
}
