package com.atlas.settlementprojection.controller;

import com.atlas.settlementprojection.dto.response.SellerBalanceResponse;
import com.atlas.settlementprojection.dto.response.SellerPeriodResponse;
import com.atlas.settlementprojection.service.SettlementProjectionService;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 판매자 정산 조회 투영(잔액, 기간 합계). 판매자 락 밖의 별도 DB 를 읽는다. */
@RestController
@RequestMapping("/internal/v1/settlement/sellers/{sellerId}")
public class SettlementProjectionController {
    private final SettlementProjectionService projection;

    public SettlementProjectionController(SettlementProjectionService projection) {
        this.projection = projection;
    }

    @GetMapping("/balance")
    public SellerBalanceResponse balance(@PathVariable UUID sellerId) {
        return projection.balance(sellerId);
    }

    @GetMapping("/period")
    public SellerPeriodResponse period(@PathVariable UUID sellerId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return projection.period(sellerId, from, to);
    }
}
