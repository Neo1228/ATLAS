package com.atlas.order.service.impl;

import com.atlas.order.dto.request.OrderRequest;
import com.atlas.inventory.dto.request.InventoryRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.order.dto.response.CartResponse;
import com.atlas.order.service.CartService;
import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.service.SellerSkuService;
import com.atlas.inventory.exception.InventoryException;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.exception.OrderException;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.persistence.projection.ExistingReorder;
import com.atlas.order.model.OrderSource;
import com.atlas.order.repository.OrderReorderRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.service.OrderReorderService;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OrderReorderServiceImpl implements OrderReorderService {
    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final InventoryService inventory;
    private final CartService carts;
    private final SellerSkuService sellerSkus;
    private final OrderReorderRepository reorderRequests;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public OrderReorderServiceImpl(OrderRepository orders, OrderItemRepository items,
                                   InventoryService inventory, CartService carts,
                                   OrderReorderRepository reorderRequests, SellerSkuService sellerSkus,
                                   PlatformTransactionManager transactionManager, Clock clock) {
        this.orders = Objects.requireNonNull(orders);
        this.items = Objects.requireNonNull(items);
        this.inventory = Objects.requireNonNull(inventory);
        this.carts = Objects.requireNonNull(carts);
        this.reorderRequests = Objects.requireNonNull(reorderRequests);
        this.sellerSkus = Objects.requireNonNull(sellerSkus);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public CartResponse reorder(OrderRequest.Reorder request) {
        if (request == null) throw new OrderException(OrderException.Code.INVALID_REQUEST, "Reorder request required");
        UUID orderId = request.orderId();
        String idempotencyKey = request.idempotencyKey();
        boolean confirmMerge = request.confirmMerge();
        validate(orderId, idempotencyKey);

        ReorderPlan plan = Objects.requireNonNull(transactions.execute(status -> {
            PurchaseOrder sourceOrder = lockOrder(orderId);
            if (sourceOrder.source() != OrderSource.CART || !sourceOrder.state().isTerminal())
                throw conflict("Only terminal Cart orders can be reordered");
            ExistingReorder previous = reorderRequests
                    .find(sourceOrder.sellerId(), sourceOrder.buyerRef(), idempotencyKey).orElse(null);
            if (previous != null) {
                if (!previous.sourceOrderId().equals(orderId) || previous.confirmMerge() != confirmMerge)
                    throw conflict("Idempotency-Key was used for different reorder request");
                return new ReorderPlan(sourceOrder.sellerId(), sourceOrder.buyerRef(), List.of(),
                        carts.find(sourceOrder.buyerRef()));
            }
            List<OrderItem> sourceItems = items.findByOrderOrderIdOrderBySkuIdAsc(orderId);
            if (sourceItems.isEmpty()) throw conflict("Order has no items to reorder");
            if (sourceItems.stream().anyMatch(item -> !sourceOrder.sellerId().equals(item.sellerId())))
                throw conflict("Cart orders must contain items from one Seller");
            return new ReorderPlan(sourceOrder.sellerId(), sourceOrder.buyerRef(), sourceItems, null);
        }));
        if (plan.prior() != null) return plan.prior();

        List<CatalogResponse.SellerSku> orderable = sellerSkus.findOrderableSellerSkus(plan.sellerId(),
                plan.sourceItems().stream().map(OrderItem::skuId).distinct().toList(),
                ProductSalesChannel.ONLINE_STORE);
        Set<String> orderableSkuIds = orderable.stream().map(CatalogResponse.SellerSku::skuId)
                .collect(Collectors.toSet());
        if (plan.sourceItems().stream().anyMatch(item -> !orderableSkuIds.contains(item.skuId()))) {
            throw new OrderException(OrderException.Code.CONFLICT, "An order SKU no longer exists");
        }
        assertInventoryAvailable(plan.sellerId(), plan.sourceItems());
        return Objects.requireNonNull(transactions.execute(status -> {
            boolean recorded = reorderRequests.insertIfAbsent(plan.sellerId(), plan.buyerRef(),
                    idempotencyKey, orderId, confirmMerge, clock.instant());
            if (!recorded) return replayOrConflict(plan.sellerId(), plan.buyerRef(), orderId, idempotencyKey,
                    confirmMerge);
            List<OrderRequest.ReorderCart.Item> cartItems = plan.sourceItems().stream()
                    .map(item -> new OrderRequest.ReorderCart.Item(plan.sellerId(),
                            item.productId(), item.skuId(), item.quantity()))
                    .toList();
            return carts.mergeItems(new OrderRequest.ReorderCart(plan.buyerRef(), confirmMerge, cartItems));
        }));
    }

    private record ReorderPlan(UUID sellerId, String buyerRef, List<OrderItem> sourceItems, CartResponse prior) {
    }

    private CartResponse replayOrConflict(UUID sellerId, String buyerRef, UUID orderId,
                                           String idempotencyKey, boolean confirmMerge) {
        ExistingReorder existing = reorderRequests
                .find(sellerId, buyerRef, idempotencyKey).orElseThrow(() ->
                        new IllegalStateException("Reorder idempotency row disappeared"));
        if (!existing.sourceOrderId().equals(orderId) || existing.confirmMerge() != confirmMerge)
            throw conflict("Idempotency-Key used different reorder request");
        return carts.find(buyerRef);
    }

    private void assertInventoryAvailable(UUID sellerId, List<OrderItem> items) {
        List<InventoryRequest.ReserveInventoryBatch.Item> lines = items.stream()
                .map(item -> new InventoryRequest.ReserveInventoryBatch.Item(
                        sellerId, item.skuId(), item.quantity()))
                .toList();
        if (inventory.findFulfillmentLocation(sellerId, lines).isEmpty()) {
            throw new InventoryException(InventoryException.Code.INSUFFICIENT_STOCK,
                    "no single active fulfillment location has sufficient stock for seller " + sellerId);
        }
    }

    private PurchaseOrder lockOrder(UUID orderId) {
        return orders.findWithLockByOrderId(orderId).orElseThrow(() -> new OrderException(
                OrderException.Code.NOT_FOUND, "Order not found"));
    }

    private static void validate(UUID orderId, String idempotencyKey) {
        if (orderId == null || idempotencyKey == null || idempotencyKey.isBlank()
                || idempotencyKey.length() > 256)
            throw new OrderException(OrderException.Code.INVALID_REQUEST,
                    "orderId and valid Idempotency-Key are required");
    }

    private static OrderException conflict(String message) {
        return new OrderException(OrderException.Code.CONFLICT, message);
    }
}
