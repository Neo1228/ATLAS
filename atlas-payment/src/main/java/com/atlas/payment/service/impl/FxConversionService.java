package com.atlas.payment.service.impl;

import com.atlas.payment.dto.response.FxResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.provider.exchange.ExchangeRateProvider;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import org.springframework.stereotype.Component;

@Component
public class FxConversionService {
    private final ExchangeRateProvider exchangeRates;

    public FxConversionService(ExchangeRateProvider exchangeRates) {
        this.exchangeRates = Objects.requireNonNull(exchangeRates);
    }

    public FxResponse.FxConversion convertKrwToUsdCents(long amountKrw) {
        if (amountKrw <= 0) throw new IllegalArgumentException("A positive KRW amount is required");
        FxResponse.ExchangeRateQuote quote = exchangeRates.latestUsdKrwRate();
        // 환율 조회 실패는 결제 대행사 일시 장애와 같은 계약(503 + 재시도 안내)으로 드러낸다.
        // provider 가 계약을 어기고 null 을 돌려줘도 NPE(500)로 새지 않게 이 경계에서 막는다.
        if (quote == null) {
            throw new PaymentException(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE,
                    "Exchange-rate quote is unavailable");
        }
        return new FxResponse.FxConversion(quote, krwToUsdCents(amountKrw, quote.wonPerUsd()));
    }

    public static long krwToUsdCents(long amountKrw, BigDecimal wonPerUsd) {
        if (amountKrw <= 0 || wonPerUsd == null || wonPerUsd.signum() <= 0) {
            throw new IllegalArgumentException("Positive amount and FX rate are required");
        }
        long cents = BigDecimal.valueOf(amountKrw).divide(wonPerUsd, 2, RoundingMode.HALF_UP)
                .movePointRight(2).longValueExact();
        if (cents <= 0) throw new IllegalArgumentException("Converted amount is below USD 0.01");
        return cents;
    }

    /**
     * 이번 환불로 PayPal 에 보낼 센트. 0 이하이면 PayPal 최소 단위(0.01 USD) 미만이라 호출자가 거절한다.
     *
     * <p>환불마다 따로 반올림하면 부분 환불의 센트 합이 캡처 센트와 어긋난다(1,000원 × 10회가 751센트 캡처에 750센트).
     * 누적 KRW 를 한 번 반올림한 값에서 이미 보낸 센트를 빼면 합이 누적 반올림과 같다. 캡처 센트도 같은 함수로
     * totalWon 을 반올림한 값(PaymentServiceImpl)이므로 전액에 닿는 환불에서 합이 캡처 금액과 정확히 같아진다(ADR-0030).
     *
     * <p>누적 반올림이 마지막 센트를 먼저 가져가면 남은 원화(최대 약 0.5센트 분량)를 환불할 센트가 0이 된다. 10,007원
     * capture 는 751센트인데 누적 10,000원도 751센트로 반올림된다. 원화 전액에 닿는 환불만 마지막 센트를 받는다.
     *
     * @param cumulativeRefundedWon 이번 환불까지 포함한 누적 환불 원화
     * @param refundedCents 이미 환불된 센트(우리 환불, provider 발 환불·차감 포함)
     */
    static long refundCents(long cumulativeRefundedWon, long captureWon, long captureCents, long refundedCents,
            BigDecimal wonPerUsd) {
        long cumulativeTarget = krwToUsdCents(cumulativeRefundedWon, wonPerUsd);
        if (cumulativeRefundedWon < captureWon) {
            cumulativeTarget = Math.min(cumulativeTarget, captureCents - 1);
        }
        return Math.min(cumulativeTarget - refundedCents, captureCents - refundedCents);
    }
}
