package com.atlas.payment.model;

/** PayPal 쪽에서 시작돼 우리 요청과 짝이 없는 사건의 종류(ADR-0111). */
public enum ProviderAdjustmentKind {
    /** 대시보드 등에서 판매자 계정이 직접 낸 환불. PAYMENT.CAPTURE.REFUNDED / PAYMENT.REFUND.COMPLETED. */
    REFUND,
    /** PayPal 이 capture 를 되돌림. PAYMENT.CAPTURE.REVERSED. */
    REVERSAL,
    /** capture 거절. PAYMENT.CAPTURE.DENIED. 돈을 움직이지 않고 검토로 보낸다. */
    DENIAL,
    /** 구매자 분쟁. CUSTOMER.DISPUTE.*. 진행 중에는 송금을 보류하고, 판매자 패소로 끝나면 돌려준 금액을 차감한다(ADR-0115). */
    DISPUTE,
    /**
     * 역전했던 돈을 PayPal 이 돌려줌(차지백 판매자 승소). REST 웹훅에 해당 사건이 없어 운영자가 PayPal 에서 확인한 거래 id 로
     * 기록하고, 되돌리는 역전 분개를 반대 방향으로 옮겨 판매자에게 다시 넣는다(ADR-0116).
     */
    CREDIT_BACK;

    public boolean movesMoney() {
        return this == REFUND || this == REVERSAL;
    }
}
