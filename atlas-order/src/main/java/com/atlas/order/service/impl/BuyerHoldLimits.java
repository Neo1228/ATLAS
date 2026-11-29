package com.atlas.order.service.impl;

import com.atlas.order.dto.response.CartItemResponse;
import com.atlas.order.exception.OrderException;
import com.atlas.order.repository.BuyerCheckoutRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.ToLongBiFunction;

/**
 * 결제하지 않은 checkout으로 재고를 오래 잡지 못하게 하는 상한(ADR-0113, ADR-0115 3절, ADR-0117).
 * {@link CartCheckoutServiceImpl}이 cart 행 잠금을 쥔 transaction 안에서, 재고·쿠폰을 바꾸기 전에 부른다.
 * 값의 기본은 {@link CartCheckoutServiceImpl} 생성자의 {@code @Value} 한 곳이다.
 *
 * <p>확인과 생성 사이에 같은 Buyer의 다른 checkout이 끼어들지 않는다는 전제는 호출자의 Buyer cart 행 잠금
 * ({@code SELECT ... FOR UPDATE})에 기댄다. SKU 예산은 여러 Buyer의 hold를 합하므로 그 잠금으로 직렬화되지 않는다.
 * 동시에 들어온 다른 Buyer의 hold 하나만큼 늦게 막을 수 있지만, 예산은 결제하지 않고 끝난 hold만 세므로
 * 진행 중인 checkout끼리의 경합으로 넘치지 않는다.
 */
final class BuyerHoldLimits {
    private final BuyerCheckoutRepository checkouts;
    private final Duration checkoutWindow;
    private final int maxOpenCheckouts;
    private final int maxReservedUnits;
    private final Duration expiredHoldCooldown;
    private final Duration cancelledHoldBudget;
    private final Duration skuHoldBudget;
    private final Duration skuHoldBudgetWindow;

    BuyerHoldLimits(BuyerCheckoutRepository checkouts, Duration checkoutWindow, int maxOpenCheckouts,
                    int maxReservedUnits, Duration expiredHoldCooldown, Duration cancelledHoldBudget,
                    Duration skuHoldBudget, Duration skuHoldBudgetWindow) {
        this.checkouts = Objects.requireNonNull(checkouts);
        this.checkoutWindow = Objects.requireNonNull(checkoutWindow);
        if (maxOpenCheckouts <= 0 || maxReservedUnits <= 0 || expiredHoldCooldown.isNegative()
                || cancelledHoldBudget.isNegative() || skuHoldBudget.isNegative() || skuHoldBudgetWindow.isNegative()) {
            throw new IllegalArgumentException("Buyer checkout limits must be positive");
        }
        this.maxOpenCheckouts = maxOpenCheckouts;
        this.maxReservedUnits = maxReservedUnits;
        this.expiredHoldCooldown = expiredHoldCooldown;
        this.cancelledHoldBudget = cancelledHoldBudget;
        this.skuHoldBudget = skuHoldBudget;
        this.skuHoldBudgetWindow = skuHoldBudgetWindow;
    }

    /**
     * 같은 Buyer가 미결 checkout을 겹쳐 열거나 재고를 한도 이상 잡지 못하게 한다(ADR-0113).
     * 원격 예약 모드에서는 RESERVED가 될 때까지 cart를 비우지 않으므로 이 검사가 없으면
     * 새 Idempotency-Key로 같은 cart를 두 번 예약할 수 있다.
     *
     * @param availableUnits Seller·SKU의 지금 판매 가능 수량(로컬 재고 또는 원격 location 합). SKU 예산의 재고 크기에 쓴다
     */
    void enforce(String buyerRef, List<CartItemResponse> items, Instant now,
                 ToLongBiFunction<UUID, String> availableUnits) {
        BuyerCheckoutRepository.OpenHold hold = checkouts.findOpenHold(buyerRef, now);
        if (hold.getOpenCheckouts() >= maxOpenCheckouts) {
            throw new OrderException(OrderException.Code.CONFLICT,
                    "Buyer already has an open checkout; pay or cancel it before starting another");
        }
        long requestedUnits = 0;
        for (CartItemResponse item : items) requestedUnits += item.quantity();
        if (hold.getReservedUnits() + requestedUnits > maxReservedUnits) {
            throw new OrderException(OrderException.Code.INVALID_REQUEST,
                    "Checkout would hold more than " + maxReservedUnits + " units for this Buyer");
        }
        if (expiredHoldCooldown.isZero()) return;
        List<String> skuIds = items.stream().map(CartItemResponse::skuId).toList();
        Instant since = now.minus(expiredHoldCooldown);
        checkouts.findRecentlyExpiredHeldSku(buyerRef, skuIds, since, now)
                .ifPresent(skuId -> {
                    throw new OrderException(OrderException.Code.CONFLICT, "Buyer let an unpaid hold of SKU "
                            + skuId + " expire; retry after " + expiredHoldCooldown);
                });
        // 취소는 재고를 바로 돌려주지만, window 끝 직전 취소를 되풀이하면 만료 쿨다운을 피해 SKU를 계속 잡는다.
        // 그래서 지난 쿨다운 구간에 취소한 hold의 보유 시간 합으로 막는다. 40분 동안 한 Buyer가 잡을 수 있는 시간은
        // 합 상한(5분) 바로 아래까지 짧게 잡고 취소한 뒤 window(10분)를 한 번 더 채우는 약 15분이다.
        checkouts.findSkuOverCancelledHoldBudget(buyerRef, skuIds, since, cancelledHoldBudget.toSeconds())
                .ifPresent(skuId -> {
                    throw new OrderException(OrderException.Code.CONFLICT, "Buyer cancelled unpaid holds of SKU "
                            + skuId + " for " + cancelledHoldBudget + " or more; retry after "
                            + expiredHoldCooldown);
                });
        enforceSkuHoldBudget(buyerRef, items, skuIds, now, availableUnits);
    }

    /**
     * Buyer별 쿨다운은 식별자마다 따로 걸려, 계정 4개가 window(10분)씩 돌아가며 잡으면 쿨다운(30분)이 끝난 첫 계정이
     * 다시 잡는다(#750 관측, EXP-127). 그래서 SKU마다 결제하지 않고 끝난 hold의 보유량(수량 × 초)을 모든 Buyer에 걸쳐
     * 더하고, 그 합이 재고 전체를 {@code skuHoldBudget} 동안 잡은 것과 같아지면 그 SKU에서 지난
     * {@code skuHoldBudgetWindow} 안에 hold를 결제하지 않고 놓은 Buyer(쿨다운과 같은 계기: 만료, 취소 보유 합)의
     * 새 hold를 막는다. 처음 잡는 Buyer와 짧게 취소한 Buyer는 막지 않는다. 재고가 많은 SKU는 같은 보유량이
     * 재고 대비 작아 예산에 닿지 않는다.
     */
    private void enforceSkuHoldBudget(String buyerRef, List<CartItemResponse> items, List<String> skuIds, Instant now,
                                      ToLongBiFunction<UUID, String> availableUnits) {
        if (skuHoldBudgetWindow.compareTo(expiredHoldCooldown) <= 0) return;
        Instant since = now.minus(skuHoldBudgetWindow);
        List<BuyerCheckoutRepository.HeldSku> leftUnpaid = checkouts.findSkusLeftUnpaidSince(
                buyerRef, skuIds, since, now, cancelledHoldBudget.toSeconds());
        if (leftUnpaid.isEmpty()) return;
        // order_id는 생성 시각을 앞 48비트에 담은 UUIDv7이다(PurchaseOrder @UuidGenerator VERSION_7). 구간 안에 끝난
        // hold는 구간 시작에서 window를 뺀 시각 뒤에 만들어졌으므로 그보다 작은 id를 인덱스 범위에서 뺀다.
        UUID oldestOrderId = oldestUuidV7At(since.minus(checkoutWindow));
        for (BuyerCheckoutRepository.HeldSku held : leftUnpaid) {
            boolean inCart = items.stream().anyMatch(item ->
                    item.sellerId().equals(held.getSellerId()) && item.skuId().equals(held.getSkuId()));
            if (!inCart) continue;
            BuyerCheckoutRepository.SkuHoldUsage usage = checkouts.findSkuHoldUsage(
                    held.getSellerId(), held.getSkuId(), since, now, oldestOrderId);
            long stock = Math.max(1, availableUnits.applyAsLong(held.getSellerId(), held.getSkuId())
                    + usage.getOpenUnits());
            if (usage.getUnpaidUnitSeconds() >= (double) skuHoldBudget.toSeconds() * stock) {
                throw new OrderException(OrderException.Code.CONFLICT, "Unpaid holds of SKU " + held.getSkuId()
                        + " used its hold budget; Buyers who left an unpaid hold of it within "
                        + skuHoldBudgetWindow + " cannot hold it again until the budget recovers");
            }
        }
    }

    /** {@code at} 밀리초에 만들어진 UUIDv7 중 가장 작은 값(RFC 9562: 앞 48비트 Unix ms, version 7, variant 10). */
    static UUID oldestUuidV7At(Instant at) {
        return new UUID((at.toEpochMilli() << 16) | 0x7000L, Long.MIN_VALUE);
    }
}
