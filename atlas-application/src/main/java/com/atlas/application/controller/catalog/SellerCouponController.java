package com.atlas.application.controller.catalog;

import com.atlas.application.dto.request.CatalogHttpRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.SellerCouponService;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RequiredArgsConstructor
@RestController
@RequestMapping("/api/sellers/{sellerId}/coupons")
public class SellerCouponController {
    private final SellerCouponService coupons;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CatalogResponse.SellerCoupon create(@PathVariable UUID sellerId,
                                       @Valid @RequestBody CatalogHttpRequest.CreateSellerCoupon request) {
        return coupons.create(sellerId, request.code(), request.discountAmountWon(),
                request.startsAt(), request.endsAt(), request.maxRedemptions(),
                request.minOrderAmountWon() == null ? 0 : request.minOrderAmountWon(),
                request.skuId(), request.priority() == null ? 0 : request.priority(),
                Boolean.TRUE.equals(request.autoApply()));
    }

    @GetMapping("/{code}")
    public CatalogResponse.SellerCoupon find(@PathVariable UUID sellerId, @PathVariable String code) {
        return coupons.find(sellerId, code);
    }

    @DeleteMapping("/{code}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deactivate(@PathVariable UUID sellerId, @PathVariable String code) {
        coupons.deactivate(sellerId, code);
    }
}
