package com.atlas.order.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.order.dto.response.CartResponse;
import com.atlas.order.exception.CartException;
import com.atlas.order.persistence.entity.Cart;
import com.atlas.order.repository.CartRepository;
import com.atlas.catalog.service.SellerSkuService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import com.atlas.admission.service.AdmissionService;
import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.service.SellerCouponService;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.dto.response.CartItemResponse;
import com.atlas.order.dto.response.CheckoutPreviewResponse;
import com.atlas.order.exception.OrderException;
import com.atlas.order.repository.BuyerCheckoutRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.service.CartService;
import com.atlas.order.service.OrderService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import org.junit.jupiter.api.Nested;
import org.springframework.transaction.PlatformTransactionManager;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;

@ExtendWith(MockitoExtension.class)
class CartServiceImplTest {
    @Mock
    private CartRepository carts;

    @Mock
    private SellerSkuService skus;

    @InjectMocks
    private CartServiceImpl service;




    @Test
    void firstVisitReturnsEmptyCartWithoutCreatingDatabaseRow() {
        String buyer = "buyer-first-visit";
        when(carts.findByBuyerRef(buyer)).thenReturn(Optional.empty());

        CartResponse response = service.find(buyer);

        assertNull(response.cartId());
        assertEquals(buyer, response.buyerRef());
        assertTrue(response.items().isEmpty());
        verify(carts, never()).insertIfAbsentByBuyerRef(buyer);
    }

    @Test
    void deletesOnNeverCreatedCartAreIdempotentAndDoNotCreateIt() {
        String buyer = "buyer-delete-before-add";
        UUID sellerId = UUID.randomUUID();
        when(carts.findWithLockByBuyerRef(buyer)).thenReturn(Optional.empty());

        CartResponse response = service.removeItem(sellerId, buyer, "never-added");
        service.clearItems(buyer);

        assertNull(response.cartId());
        assertTrue(response.items().isEmpty());
        verify(carts, times(2)).findWithLockByBuyerRef(buyer);
        verify(carts, never()).insertIfAbsentByBuyerRef(buyer);
    }


    private static CatalogResponse.SellerSku sku(UUID seller, String id) {
        return new CatalogResponse.SellerSku(seller, UUID.randomUUID(), id, "item", 100L, null, null, null, 100L);
    }

    @Nested
    static class CartCheckoutCouponAllocationTest {

        private static final UUID SELLER = UUID.randomUUID();
        private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

        private final CartService carts = mock(CartService.class);
        private final SellerSkuService skus = mock(SellerSkuService.class);
        private final SellerCouponService coupons = mock(SellerCouponService.class);
        private final CartCheckoutServiceImpl service = new CartCheckoutServiceImpl(carts, skus, coupons,
                mock(InventoryService.class), mock(BuyerCheckoutRepository.class), mock(OrderRepository.class),
                mock(OrderItemRepository.class), mock(OrderService.class), mock(PlatformTransactionManager.class),
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMinutes(10), false, false, 1, 50, Duration.ofMinutes(30),
                Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(2), Optional.empty(), Optional.empty(),
                Optional.empty(), mock(AdmissionService.class));

        private record Line(String skuId, int quantity, long priceWon) {
            long grossWon() {
                return quantity * priceWon;
            }
        }

        /** 장바구니와 판매 가능 SKU를 같은 값으로 맞춘다. */
        private void cart(Line... lines) {
            List<CartItemResponse> items = new ArrayList<>();
            List<CatalogResponse.SellerSku> found = new ArrayList<>();
            for (Line line : lines) {
                UUID product = UUID.nameUUIDFromBytes(line.skuId().getBytes(StandardCharsets.UTF_8));
                items.add(new CartItemResponse(SELLER, product, line.skuId(), line.quantity(), "p-" + line.skuId(),
                        line.priceWon()));
                found.add(new CatalogResponse.SellerSku(SELLER, product, line.skuId(), "p-" + line.skuId(), line.priceWon(),
                        null, null, null, line.priceWon()));
            }
            when(carts.find("buyer")).thenReturn(new CartResponse(UUID.randomUUID(), "buyer", items));
            when(skus.findOrderableSellerSkus(eq(SELLER), anyList(), eq(ProductSalesChannel.ONLINE_STORE), any()))
                    .thenReturn(found);
        }

        private void autoCoupon(long discountWon, String onlySkuId) {
            CatalogResponse.SellerCoupon coupon = new CatalogResponse.SellerCoupon(UUID.randomUUID(), SELLER, "C", discountWon,
                    NOW.minusSeconds(60), NOW.plusSeconds(60), true, null, null, null, null, 0, onlySkuId, 0, true);
            when(coupons.findBestAutoApply(eq(SELLER), anyLong(), anyList(), any())).thenReturn(Optional.of(coupon));
        }

        private static long net(CheckoutPreviewResponse preview, String skuId) {
            return preview.lines().stream().filter(line -> line.skuId().equals(skuId)).findFirst().orElseThrow().lineTotalWon();
        }

        /** 남는 원은 나머지가 큰 줄이 가져가고, 나머지가 같으면 skuId 순이다(배분이 호출마다 같은 값). */
        @Test
        void leftoverWonGoesToTheLargestRemainderLineThenToTheLowerSkuId() {
            // A 3,000원, B 333원, 할인 100원. 정확한 몫: A 90.009, B 9.991 -> 바닥 합 99, 남는 1원은 나머지가 큰 B.
            cart(new Line("SKU-A", 3, 1_000), new Line("SKU-B", 1, 333));
            autoCoupon(100, null);

            CheckoutPreviewResponse preview = service.preview("buyer");

            assertEquals(3_000 - 90, net(preview, "SKU-A"));
            assertEquals(333 - 10, net(preview, "SKU-B"));
            assertEquals(3_333 - 100, preview.totalWon());

            // 같은 금액 두 줄에 1원 할인: 나머지가 같으므로 skuId가 앞선 줄이 1원을 가져간다.
            cart(new Line("SKU-A", 1, 500), new Line("SKU-B", 1, 500));
            autoCoupon(1, null);

            CheckoutPreviewResponse tie = service.preview("buyer");

            assertEquals(499, net(tie, "SKU-A"));
            assertEquals(500, net(tie, "SKU-B"));
        }

        /** SKU 한정 쿠폰은 그 SKU 줄에만 적용되고 다른 줄 금액은 그대로다. */
        @Test
        void skuScopedCouponDiscountsOnlyThatSkuLine() {
            cart(new Line("SKU-A", 2, 1_000), new Line("SKU-B", 1, 700));
            autoCoupon(300, "SKU-B");

            CheckoutPreviewResponse preview = service.preview("buyer");

            assertEquals(2_000, net(preview, "SKU-A"));
            assertEquals(400, net(preview, "SKU-B"));
            assertEquals(2_400, preview.totalWon());
        }

        /** 할인이 0원이거나, 한 단위를 0원 이하 환불로 만들 만큼 크면 거절한다. 한 원 덜 큰 할인은 받는다. */
        @Test
        void rejectsDiscountsThatLeaveAnyUnitNonRefundableButAcceptsTheLargestSafeOne() {
            cart(new Line("SKU-A", 3, 1_000));

            autoCoupon(0, null);
            assertThrows(OrderException.class, () -> service.preview("buyer"));
            // 2,998원 / 3개 -> 한 단위 최대 1,000원 할인이라 그 단위의 환불이 0원이 된다.
            autoCoupon(2_998, null);
            assertThrows(OrderException.class, () -> service.preview("buyer"));
            // 2,997원 / 3개 = 단위당 999원: 모든 단위가 1원 이상 환불 가능하다.
            autoCoupon(2_997, null);
            assertEquals(3, service.preview("buyer").totalWon());
        }

        /**
         * 할인 1원부터 허용 한도까지 모두: 합이 쿠폰 금액과 같고, 줄 몫이 정확한 비례에서 1원 미만으로만 벗어나며,
         * 모든 단위가 1원 이상 남는다. 거절되는 할인은 OrderException뿐이다.
         */
        @Test
        void allocationConservesTheCouponAmountStaysProportionalAndKeepsEveryUnitRefundable() {
            Line[] lines = {new Line("SKU-A", 2, 700), new Line("SKU-B", 1, 999), new Line("SKU-C", 3, 100)};
            long subtotal = 1_400 + 999 + 300;
            cart(lines);
            int accepted = 0;
            int rejected = 0;
            for (long discount = 1; discount < subtotal; discount++) {
                autoCoupon(discount, null);
                CheckoutPreviewResponse preview;
                try {
                    preview = service.preview("buyer");
                } catch (OrderException tooLarge) {
                    rejected++;
                    continue;
                }
                accepted++;
                assertThat(preview.totalWon()).as("total after discount=%d", discount).isEqualTo(subtotal - discount);
                for (Line line : lines) {
                    long allocated = line.grossWon() - net(preview, line.skuId());
                    double exact = (double) discount * line.grossWon() / subtotal;
                    assertThat(Math.abs(allocated - exact)).as("%s share at discount=%d", line.skuId(), discount)
                            .isLessThan(1.0);
                    assertThat(net(preview, line.skuId()))
                            .as("%s every unit stays refundable at discount=%d", line.skuId(), discount)
                            .isGreaterThanOrEqualTo(line.quantity());
                }
            }
            assertThat(accepted).isGreaterThan(2_000);
            assertThat(rejected).isPositive();
        }

    }
}
