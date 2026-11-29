package com.atlas.settlement.service;

import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.dto.request.SellerSettlementStatementRequest;
import com.atlas.settlement.dto.response.SellerSettlementStatementResponse;


public interface SettlementService {
    void recordCapture(SettlementPostingRequest.Capture request);
    void recordCheckoutCapture(SettlementPostingRequest.CheckoutSettlement request);
    void recordRefund(SettlementPostingRequest.Refund request);
    void reserveRefund(SettlementPostingRequest.Refund request);
    void releaseRefundReservation(SettlementPostingRequest.Refund request);
    /** 환불 분개 한 건을 반대 방향으로 옮겨 판매자에게 다시 넣는다. 같은 재입금 id 는 한 번만 기록한다(ADR-0116). */
    void recordCreditBack(SettlementPostingRequest.CreditBack request);
    SellerSettlementStatementResponse getSellerStatement(SellerSettlementStatementRequest request);
}