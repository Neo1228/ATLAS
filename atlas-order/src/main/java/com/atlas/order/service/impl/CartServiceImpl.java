package com.atlas.order.service.impl;

import com.atlas.order.dto.request.OrderRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.order.dto.response.CartItemResponse;
import com.atlas.order.dto.response.CartResponse;
import com.atlas.order.exception.CartException;
import com.atlas.order.persistence.entity.Cart;
import com.atlas.order.persistence.entity.CartItem;
import com.atlas.order.repository.CartRepository;
import com.atlas.order.service.CartService;
import com.atlas.catalog.service.SellerSkuService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CartServiceImpl implements CartService {
    private final CartRepository carts;
    private final SellerSkuService sellerSkus;

    public CartServiceImpl(CartRepository carts, SellerSkuService sellerSkus) {
        this.carts = Objects.requireNonNull(carts);
        this.sellerSkus = Objects.requireNonNull(sellerSkus);
    }

    @Override
    @Transactional(readOnly = true)
    public CartResponse find(String buyerRef) {
        validateBuyer(buyerRef);
        return carts.findByBuyerRef(buyerRef).map(this::toResponse)
                .orElseGet(() -> CartResponse.empty(buyerRef));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public CartResponse mergeItems(OrderRequest.ReorderCart request) {
        if (request == null) {
            throw invalid("request required");
        }
        validateBuyer(request.buyerRef());
        if (request.items() == null || request.items().isEmpty()) {
            throw invalid("at least one item required");
        }

        Map<Key, Integer> quantities = new LinkedHashMap<>();
        Map<Key, UUID> products = new LinkedHashMap<>();
        for (OrderRequest.ReorderCart.Item item : request.items()) {
            if (item == null || item.sellerId() == null || item.productId() == null || item.quantity() <= 0) {
                throw invalid("valid sellerId, productId and positive quantity required");
            }
            validateSku(item.skuId());
            Key key = new Key(item.sellerId(), item.skuId());
            UUID previousProduct = products.putIfAbsent(key, item.productId());
            if (previousProduct != null && !previousProduct.equals(item.productId())) {
                throw invalid("skuId cannot refer to multiple products");
            }
            try {
                quantities.merge(key, item.quantity(), Math::addExact);
            } catch (ArithmeticException overflow) {
                throw invalid("quantity too large");
            }
        }

        Map<UUID, List<String>> requestedSkuIdsBySeller = new TreeMap<>();
        for (Key key : quantities.keySet()) {
            requestedSkuIdsBySeller.computeIfAbsent(key.sellerId(), ignored -> new ArrayList<>()).add(key.skuId());
        }
        Map<UUID, Map<String, CatalogResponse.SellerSku>> requestedSkusBySeller =
                findSellerSkus(requestedSkuIdsBySeller);
        for (Key key : quantities.keySet()) {
            Map<String, CatalogResponse.SellerSku> skusById = requestedSkusBySeller.get(key.sellerId());
            CatalogResponse.SellerSku sku = skusById == null ? null : skusById.get(key.skuId());
            if (sku == null || !key.sellerId().equals(sku.sellerId())) {
                throw new CartException(CartException.Code.SKU_NOT_FOUND, "seller SKU not found");
            }
            if (!products.get(key).equals(sku.productId())) {
                throw new CartException(CartException.Code.SKU_NOT_FOUND,
                        "seller SKU no longer belongs to source product");
            }
        }

        Cart cart = lockOrCreateCart(request.buyerRef());
        if (!cart.items().isEmpty() && !request.confirmExistingCartMerge()) {
            throw new CartException(CartException.Code.CONFLICT, "cart merge confirmation required");
        }
        for (Map.Entry<Key, Integer> entry : quantities.entrySet()) {
            Key key = entry.getKey();
            CartItem existing = cart.items().stream()
                    .filter(item -> item.sellerId().equals(key.sellerId()) && item.skuId().equals(key.skuId()))
                    .findFirst().orElse(null);
            int quantity;
            try {
                quantity = Math.addExact(existing == null ? 0 : existing.quantity(), entry.getValue());
            } catch (ArithmeticException overflow) {
                throw invalid("merged quantity is too large");
            }
            cart.setItemQuantity(key.sellerId(), key.skuId(), quantity);
        }
        return toResponse(cart);
    }

    @Override
    @Transactional
    public CartResponse setItemQuantity(UUID sellerId, String buyerRef, String skuId, int quantity) {
        return setItemQuantity(sellerId, buyerRef, skuId, quantity, null);
    }

    @Override
    @Transactional
    public CartResponse setItemQuantity(UUID sellerId, String buyerRef, String skuId, int quantity,
            String attributionToken) {
        validateLine(sellerId, buyerRef, skuId);
        if (quantity <= 0) {
            throw invalid("quantity must be positive");
        }
        requireSellerSku(sellerId, skuId);
        String normalizedToken = attributionTokenInput(attributionToken);
        Cart cart = lockOrCreateCart(buyerRef);
        cart.setItemQuantity(sellerId, skuId, quantity, normalizedToken);
        return toResponse(cart);
    }

    @Override
    @Transactional
    public CartResponse removeItem(UUID sellerId, String buyerRef, String skuId) {
        validateLine(sellerId, buyerRef, skuId);
        Cart cart = carts.findWithLockByBuyerRef(buyerRef).orElse(null);
        if (cart == null) return CartResponse.empty(buyerRef);
        cart.removeItem(sellerId, skuId);
        return toResponse(cart);
    }

    @Override
    @Transactional
    public void clearItems(String buyerRef) {
        validateBuyer(buyerRef);
        carts.findWithLockByBuyerRef(buyerRef).ifPresent(Cart::clearItems);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public CartResponse lockForCheckout(String buyerRef) {
        validateBuyer(buyerRef);
        return toResponse(requireLockedCart(buyerRef));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void clearForCheckout(String buyerRef) {
        validateBuyer(buyerRef);
        requireLockedCart(buyerRef).clearItems();
    }

    private Cart lockOrCreateCart(String buyerRef) {
        carts.insertIfAbsentByBuyerRef(buyerRef);
        return carts.findWithLockByBuyerRef(buyerRef)
                .orElseThrow(() -> new CartException(CartException.Code.NOT_FOUND, "cart not found"));
    }

    private Cart requireLockedCart(String buyerRef) {
        return carts.findWithLockByBuyerRef(buyerRef)
                .orElseThrow(() -> new CartException(CartException.Code.NOT_FOUND, "cart not found"));
    }

    private CatalogResponse.SellerSku requireSellerSku(UUID sellerId, String skuId) {
        CatalogResponse.SellerSku sku = sellerSkus.find(sellerId, skuId);
        if (sku == null || !sellerId.equals(sku.sellerId())) {
            throw new CartException(CartException.Code.SKU_NOT_FOUND, "seller SKU not found");
        }
        return sku;
    }

    private Map<UUID, Map<String, CatalogResponse.SellerSku>> findSellerSkus(
            Map<UUID, List<String>> skuIdsBySeller) {
        Map<UUID, Map<String, CatalogResponse.SellerSku>> skusBySeller = new HashMap<>();
        for (Map.Entry<UUID, List<String>> sellerItems : skuIdsBySeller.entrySet()) {
            Map<String, CatalogResponse.SellerSku> bySku = new HashMap<>();
            for (CatalogResponse.SellerSku sku : sellerSkus.findAll(sellerItems.getKey(), sellerItems.getValue())) {
                bySku.put(sku.skuId(), sku);
            }
            skusBySeller.put(sellerItems.getKey(), bySku);
        }
        return skusBySeller;
    }

    private CartResponse toResponse(Cart cart) {
        List<CartItem> cartItems = cart.items();
        Map<UUID, List<String>> skuIdsBySeller = new TreeMap<>();
        for (CartItem item : cartItems) {
            skuIdsBySeller.computeIfAbsent(item.sellerId(), ignored -> new ArrayList<>()).add(item.skuId());
        }
        Map<UUID, Map<String, CatalogResponse.SellerSku>> skusBySeller = findSellerSkus(skuIdsBySeller);
        List<CartItemResponse> items = cartItems.stream().map(item -> {
            Map<String, CatalogResponse.SellerSku> sellerSkusById = skusBySeller.get(item.sellerId());
            CatalogResponse.SellerSku sku = sellerSkusById == null ? null : sellerSkusById.get(item.skuId());
            if (sku == null || !item.sellerId().equals(sku.sellerId())) {
                throw new CartException(CartException.Code.SKU_NOT_FOUND, "seller SKU not found");
            }
            return new CartItemResponse(item.sellerId(), sku.productId(), sku.skuId(), item.quantity(),
                    sku.productName(), sku.effectivePriceWon(), item.attributionToken());
        }).toList();
        return new CartResponse(cart.cartId(), cart.buyerRef(), items);
    }

    private static void validateLine(UUID sellerId, String buyerRef, String skuId) {
        if (sellerId == null) {
            throw invalid("sellerId is required");
        }
        validateBuyer(buyerRef);
        validateSku(skuId);
    }

    private static void validateBuyer(String buyerRef) {
        if (buyerRef == null || buyerRef.isBlank() || buyerRef.length() > 256) {
            throw invalid("buyerRef is required");
        }
    }

    /** null은 기존 token 유지, 빈 문자열은 명시적 해제, 그 외는 정규화 저장이다. */
    private static String attributionTokenInput(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return "";
        if (trimmed.length() > 128) {
            throw invalid("attributionToken must be 128 characters or fewer");
        }
        return trimmed;
    }

    private static void validateSku(String skuId) {
        if (skuId == null || skuId.isBlank() || skuId.length() > 128) {
            throw invalid("skuId is required");
        }
    }

    private static CartException invalid(String message) {
        return new CartException(CartException.Code.INVALID_REQUEST, message);
    }

    private record Key(UUID sellerId, String skuId) {
    }
}
