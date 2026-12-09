package com.atlas.order.persistence.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.atlas.order.model.OrderState;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OrderItemTest {
    private static PurchaseOrder cartOrder() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        return new PurchaseOrder(UUID.randomUUID(), "buyer", "checkout-key", OrderState.RESERVED,
                now.plusSeconds(600), now, now);
    }

    @Test
    void lineTotalUsesWonSnapshotAndQuantity() {
        OrderItem item = new OrderItem(cartOrder(), UUID.randomUUID(), UUID.randomUUID(), "SKU-1",
                "Product", 3, 1_250);

        assertEquals(3_750, item.lineTotalWon());
    }
    @Test
    void couponDiscountSnapshotDrivesNetLineAndPartialRefundAmounts() {
        OrderItem item = new OrderItem(cartOrder(), UUID.randomUUID(), UUID.randomUUID(), "SKU-1",
                "Product", 3, 1_000, 43);

        assertEquals(2_957, item.lineTotalWon());
        assertEquals(985, item.refundAmountWon(1, 0));
        assertEquals(986, item.refundAmountWon(1, 1));
        assertEquals(986, item.refundAmountWon(1, 2));
        assertEquals(item.lineTotalWon(), item.refundAmountWon(3, 0));
    }

    /**
     * 어떤 수량 쪼갬(한 번에 1개, 2개, ... 전부, 쪼갬 크기가 섞인 경우)으로 환불해도 환불 합이 줄 합계와 정확히 같고,
     * 각 환불이 0원 이하가 아니다. 수량 1~12, 단가 몇 종, 할인은 허용 범위의 모든 값을 완전 탐색한다.
     */
    @Test
    void partialRefundsInEveryChunkingSumExactlyToTheLineTotal() {
        long checked = 0;
        for (int quantity = 1; quantity <= 12; quantity++) {
            for (long unitPrice : new long[] {1, 7, 100, 333, 1_001}) {
                long gross = unitPrice * quantity;
                for (long discount = 0; discount < gross; discount++) {
                    long maximumUnitDiscount = discount / quantity + (discount % quantity == 0 ? 0 : 1);
                    if (maximumUnitDiscount >= unitPrice) break;
                    OrderItem item = new OrderItem(cartOrder(), UUID.randomUUID(), UUID.randomUUID(), "SKU-1",
                            "Product", quantity, unitPrice, discount);
                    for (int chunk = 1; chunk <= quantity; chunk++) {
                        long sum = 0;
                        int refunded = 0;
                        while (refunded < quantity) {
                            int take = Math.min(chunk, quantity - refunded);
                            long amount = item.refundAmountWon(take, refunded);
                            assertEquals(true, amount > 0, "refund must be positive");
                            sum += amount;
                            refunded += take;
                        }
                        assertEquals(item.lineTotalWon(), sum,
                                "quantity=" + quantity + " unit=" + unitPrice + " discount=" + discount + " chunk=" + chunk);
                        checked++;
                    }
                }
            }
        }
        assertEquals(true, checked > 100_000, "checked " + checked);
    }

    @Test
    void rejectsCouponAllocationThatConsumesTheEntireOrderItem() {
        assertThrows(IllegalArgumentException.class, () -> new OrderItem(cartOrder(), UUID.randomUUID(),
                UUID.randomUUID(), "SKU-1", "Product", 1, 1_000, 1_000));
    }

    @Test
    void rejectsCouponAllocationThatCreatesAZeroValueRefundUnit() {
        assertThrows(IllegalArgumentException.class, () -> new OrderItem(cartOrder(), UUID.randomUUID(),
                UUID.randomUUID(), "SKU-1", "Product", 2, 100, 199));
    }

    @Test
    void rejectsLineTotalOverflowAtSnapshotCreation() {
        assertThrows(ArithmeticException.class, () -> new OrderItem(cartOrder(), UUID.randomUUID(),
                UUID.randomUUID(), "SKU-1", "Product", 2, Long.MAX_VALUE));
    }

    @Test
    void rejectsZeroWonPrice() {
        assertThrows(IllegalArgumentException.class, () -> new OrderItem(cartOrder(), UUID.randomUUID(),
                UUID.randomUUID(), "SKU-1", "Product", 1, 0));
    }

    @Test
    void cartOrdersHaveNoCampaignOrTicketMetadata() {
        PurchaseOrder order = cartOrder();

        assertEquals(null, order.campaignId());
        assertEquals(null, order.ticketId());
        assertEquals("checkout-key", order.checkoutKey());
    }
}
