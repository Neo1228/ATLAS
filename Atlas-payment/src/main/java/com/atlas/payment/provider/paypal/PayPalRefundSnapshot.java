package com.atlas.payment.provider.paypal;

import java.math.BigDecimal;

/** provider 리소스 ID를 로컬에서 이미 아는 환불의 읽기 전용 상태 사실. */
public record PayPalRefundSnapshot(String refundId, String status, BigDecimal amount, String currency) { }
