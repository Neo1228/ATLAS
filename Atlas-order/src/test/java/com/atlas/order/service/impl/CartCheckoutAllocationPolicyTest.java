package com.atlas.order.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.order.service.impl.CartCheckoutServiceImpl.AllocationPolicy.Candidate;
import com.atlas.order.service.impl.CartCheckoutServiceImpl.AllocationPolicy.Plan;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CartCheckoutAllocationPolicyTest {
    private static final UUID W1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID W2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID W3 = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final Map<String, Integer> ORDER = Map.of("A", 1, "B", 1);

    @Test
    void prefersTheFirstSingleLocationThatCoversEveryLine() {
        List<Plan> plan = CartCheckoutServiceImpl.AllocationPolicy.plan(ORDER, List.of(
                new Candidate(W1, 0, Map.of("A", 5L, "B", 0L)),
                new Candidate(W3, 2, Map.of("A", 5L, "B", 5L)),
                new Candidate(W2, 1, Map.of("A", 5L, "B", 5L))), true);

        assertThat(plan).containsExactly(new Plan(W2, Map.of("A", 1, "B", 1)));
    }

    @Test
    void splitsOnlyWhenAllowedAndNoSingleLocationCoversTheOrder() {
        List<Candidate> candidates = List.of(
                new Candidate(W1, 0, Map.of("A", 1L, "B", 0L)),
                new Candidate(W2, 1, Map.of("A", 0L, "B", 1L)));

        assertThat(CartCheckoutServiceImpl.AllocationPolicy.plan(ORDER, candidates, false)).isEmpty();
        assertThat(CartCheckoutServiceImpl.AllocationPolicy.plan(ORDER, candidates, true)).containsExactly(
                new Plan(W1, Map.of("A", 1)), new Plan(W2, Map.of("B", 1)));
        assertThat(CartCheckoutServiceImpl.AllocationPolicy.plan(Map.of("A", 2), candidates, true)).isEmpty();
    }

    /** 재고가 요구 수량과 정확히 같으면 그 location 한 곳이 담당한다(재고 ≥ 수량 경계). 한 개 모자라면 분할로 넘어간다. */
    @Test
    void stockEqualToTheRequiredQuantityCoversTheLineButOneShortDoesNot() {
        assertThat(CartCheckoutServiceImpl.AllocationPolicy.plan(ORDER,
                List.of(new Candidate(W1, 0, Map.of("A", 1L, "B", 1L))), false))
                .containsExactly(new Plan(W1, Map.of("A", 1, "B", 1)));
        assertThat(CartCheckoutServiceImpl.AllocationPolicy.plan(Map.of("A", 3),
                List.of(new Candidate(W1, 0, Map.of("A", 2L)), new Candidate(W2, 1, Map.of("A", 1L))), true))
                .containsExactly(new Plan(W1, Map.of("A", 2)), new Plan(W2, Map.of("A", 1)));
    }

    /** 요구 수량이 없으면 어떤 location도 예약하지 않는다. */
    @Test
    void noRequiredQuantityPlansNoReservation() {
        List<Candidate> candidates = List.of(new Candidate(W1, 0, Map.of("A", 5L)));

        assertThat(CartCheckoutServiceImpl.AllocationPolicy.plan(null, candidates, true)).isEmpty();
        assertThat(CartCheckoutServiceImpl.AllocationPolicy.plan(Map.of(), candidates, true)).isEmpty();
    }
}
