package com.atlas.application.controller.settlement;

import com.atlas.settlement.dto.response.SettlementProjectionResponse;
import com.atlas.settlement.service.SettlementProjectionService;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 판매자 정산 조회 투영(잔액, 기간 합계, ADR-0167). 판매자 락 밖의 별도 DB를 읽는다. 투영이 켜진 JVM에서만 열리고 서비스
 * 토큰으로만 접근한다.
 */
@RestController
@RequestMapping("/api/internal/settlement-projection/sellers/{sellerId}")
@ConditionalOnProperty(name = "atlas.settlement.projection.enabled", havingValue = "true")
public class SettlementProjectionController {
    private final SettlementProjectionService projection;

    public SettlementProjectionController(SettlementProjectionService projection) {
        this.projection = projection;
    }

    @GetMapping("/balance")
    public SettlementProjectionResponse.Balance balance(@PathVariable UUID sellerId) {
        return projection.balance(sellerId);
    }

    @GetMapping("/period")
    public SettlementProjectionResponse.Period period(@PathVariable UUID sellerId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return projection.period(sellerId, from, to);
    }
}
