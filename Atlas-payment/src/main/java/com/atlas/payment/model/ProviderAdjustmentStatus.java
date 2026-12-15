package com.atlas.payment.model;

public enum ProviderAdjustmentStatus {
    /** 금액이 정해졌고 판매자 원장 반영(차감, 재입금이면 입금)을 기다린다. */
    POSTING,
    /**
     * 원장에 반영했다. 환불·역전·패소 분쟁은 환불 분개({@code settlement_journal.source_refund_id = adjustment id}),
     * 재입금은 재입금 분개({@code source_credit_back_id = adjustment id}, ADR-0116)다.
     */
    POSTED,
    /** 자동으로 돈을 움직이지 않고 운영자 검토를 기다린다. */
    REVIEW,
    /** 진행 중인 분쟁. PayPal 이 분쟁 금액을 묶어 두므로 판매자 송금도 그 금액만큼 보류한다(ADR-0115). */
    HOLD,
    /** 판매자 차감 없이 끝난 분쟁(판매자 승소, PayPal 보호, 구매자 취소, 이미 역전으로 차감됨). */
    CLOSED
}
