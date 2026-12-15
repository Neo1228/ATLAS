package com.atlas.application.config;

import com.atlas.payment.provider.paypal.PayPalPayoutsProperties;
import java.util.Locale;
import org.springframework.stereotype.Component;

/** PayPal Payouts 지원 국가 정책. application service가 provider concrete class 대신 이 계약을 쓴다. */
@Component
public class PayoutRecipientCountryPolicy {
    private final PayPalPayoutsProperties properties;

    public PayoutRecipientCountryPolicy(PayPalPayoutsProperties properties) {
        this.properties = properties;
    }

    public boolean supports(String countryCode) {
        if (countryCode == null) {
            return false;
        }
        String normalized = countryCode.toUpperCase(Locale.ROOT);
        return properties.getSupportedCountries().stream()
                .map(country -> country.toUpperCase(Locale.ROOT))
                .anyMatch(normalized::equals);
    }
}
