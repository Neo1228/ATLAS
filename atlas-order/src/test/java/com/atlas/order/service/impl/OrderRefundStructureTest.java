package com.atlas.order.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** 환불 보조 책임이 top-level helper가 아니라 owner nested class로 남는지 고정한다. */
class OrderRefundStructureTest {
    @Test
    void refundCollaboratorsKeepOwnerNames() {
        assertThat(Arrays.stream(OrderRefundServiceImpl.class.getDeclaredClasses()).map(Class::getSimpleName))
                .containsExactlyInAnyOrder("ClaimRejectedRefund", "ProviderAdjustment", "RefundLedger", "Errors");
    }

    @Test
    void refundCollaboratorSetIsStable() {
        assertThat(OrderRefundServiceImpl.class.getDeclaredClasses()).hasSize(4);
    }

    @Test
    void refundCollaboratorsArePrivateNestedClasses() {
        Set<String> nested = Arrays.stream(OrderRefundServiceImpl.class.getDeclaredClasses())
                .map(Class::getSimpleName)
                .collect(Collectors.toSet());

        assertThat(nested).contains("ClaimRejectedRefund", "ProviderAdjustment", "RefundLedger", "Errors");
        for (Class<?> type : OrderRefundServiceImpl.class.getDeclaredClasses()) {
            assertThat(Modifier.isPrivate(type.getModifiers())).as(type.getSimpleName()).isTrue();
            assertThat(Modifier.isStatic(type.getModifiers())).as(type.getSimpleName()).isTrue();
        }
    }

}
