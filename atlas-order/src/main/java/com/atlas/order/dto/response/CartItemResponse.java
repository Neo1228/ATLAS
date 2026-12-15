package com.atlas.order.dto.response;

import java.util.UUID;

public record CartItemResponse(UUID sellerId, UUID productId, String skuId, int quantity,
                               String productName, long priceWon, String attributionToken) {
    public CartItemResponse(UUID sellerId, UUID productId, String skuId, int quantity,
                            String productName, long priceWon) {
        this(sellerId, productId, skuId, quantity, productName, priceWon, null);
    }
}
