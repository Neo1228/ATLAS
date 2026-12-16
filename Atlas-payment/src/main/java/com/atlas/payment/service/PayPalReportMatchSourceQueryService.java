package com.atlas.payment.service;

import com.atlas.payment.dto.response.PayPalReportMatchSourceResponse;
import java.util.Collection;
import java.util.List;

/** PayPal report 대사가 쓰는 payment 소유 거래 사실 조회 계약. */
public interface PayPalReportMatchSourceQueryService {
    List<PayPalReportMatchSourceResponse.Fact> findByRecordIds(Collection<String> recordIds);
}
