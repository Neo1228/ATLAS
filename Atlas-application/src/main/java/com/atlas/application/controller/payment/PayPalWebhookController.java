package com.atlas.application.controller.payment;

import com.atlas.application.service.PayPalWebhookService;
import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/webhooks/paypal")
public class PayPalWebhookController {
    private static final int MAX_BODY_CHARS = 1_048_576;
    private static final Duration MAX_TRANSMISSION_AGE = Duration.ofMinutes(15);
    private final PayPalWebhookService webhooks;
    private final Clock clock;

    public PayPalWebhookController(PayPalWebhookService webhooks, Clock clock) {
        this.webhooks = Objects.requireNonNull(webhooks);
        this.clock = Objects.requireNonNull(clock);
    }

    @PostMapping
    public ResponseEntity<Void> receive(
            @RequestHeader("paypal-auth-algo") String authAlgorithm,
            @RequestHeader("paypal-cert-url") String certificateUrl,
            @RequestHeader("paypal-transmission-id") String transmissionId,
            @RequestHeader("paypal-transmission-sig") String transmissionSignature,
            @RequestHeader("paypal-transmission-time") String transmissionTime,
            @RequestBody String rawBody) {
        PaymentWebhookSignatureRequest signature = new PaymentWebhookSignatureRequest(authAlgorithm, certificateUrl,
                transmissionId, transmissionSignature, transmissionTime);
        validateBeforeOutbound(signature, rawBody);
        webhooks.handle(signature, rawBody);
        return ResponseEntity.noContent().build();
    }

    private void validateBeforeOutbound(PaymentWebhookSignatureRequest signature, String rawBody) {
        if (rawBody == null || rawBody.isBlank() || rawBody.length() > MAX_BODY_CHARS) {
            throw invalid("PayPal webhook body is missing or too large");
        }
        if (!"SHA256withRSA".equalsIgnoreCase(signature.authAlgorithm())
                || signature.transmissionId() == null || signature.transmissionId().isBlank()
                || signature.transmissionSignature() == null || signature.transmissionSignature().isBlank()) {
            throw invalid("PayPal webhook signature headers are invalid");
        }
        URI certificate = parseCertificateUrl(signature.certificateUrl());
        String host = certificate.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equalsIgnoreCase(certificate.getScheme()) || certificate.getRawUserInfo() != null
                || !(host.equals("paypal.com") || host.endsWith(".paypal.com"))) {
            throw invalid("PayPal webhook certificate URL is not an approved HTTPS PayPal host");
        }
        Instant transmitted;
        try {
            transmitted = Instant.parse(signature.transmissionTime());
        } catch (RuntimeException exception) {
            throw invalid("PayPal webhook transmission time is invalid");
        }
        if (Duration.between(transmitted, clock.instant()).abs().compareTo(MAX_TRANSMISSION_AGE) > 0) {
            throw invalid("PayPal webhook transmission time is outside the accepted window");
        }
    }

    private static URI parseCertificateUrl(String raw) {
        if (raw == null || raw.isBlank()) throw invalid("PayPal webhook certificate URL is required");
        try {
            URI uri = URI.create(raw);
            if (uri.getHost() == null) throw invalid("PayPal webhook certificate URL has no host");
            return uri;
        } catch (IllegalArgumentException exception) {
            throw invalid("PayPal webhook certificate URL is invalid");
        }
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
