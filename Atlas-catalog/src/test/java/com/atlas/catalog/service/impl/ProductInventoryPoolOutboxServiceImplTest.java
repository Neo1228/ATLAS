package com.atlas.catalog.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.catalog.persistence.projection.ProductInventoryPoolOutboxRow;
import com.atlas.catalog.repository.ProductInventoryPoolOutboxRepository;
import com.atlas.inventory.dto.request.InventoryRequest;
import com.atlas.inventory.service.InventoryService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class ProductInventoryPoolOutboxServiceImplTest {
    private final ProductInventoryPoolOutboxRepository outbox = mock(ProductInventoryPoolOutboxRepository.class);
    private final InventoryService inventory = mock(InventoryService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-17T00:00:00Z"), ZoneOffset.UTC);
    private final ProductInventoryPoolOutboxServiceImpl service = new ProductInventoryPoolOutboxServiceImpl(
            outbox, inventory, transactions, clock, Duration.ofSeconds(1), Duration.ofSeconds(30));

    @Test
    void processesClaimedInventoryPoolAndMarksDone() {
        UUID seller = UUID.randomUUID();
        ProductInventoryPoolOutboxRow row = new ProductInventoryPoolOutboxRow(seller, "sku-1", 5, 1,
                UUID.randomUUID(), null);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(outbox.claimDue(any(), any(), any(), eq(10))).thenReturn(List.of(row));
        when(outbox.markDone(eq(seller), eq("sku-1"), any(), any())).thenReturn(true);

        assertThat(service.processDue(10, Duration.ofSeconds(30))).isEqualTo(1);
        verify(inventory).createInventoryPool(new InventoryRequest.CreateInventoryPool(seller, "sku-1", 5));
    }

    @Test
    void defersWhenInventoryPoolCreationFails() {
        UUID seller = UUID.randomUUID();
        ProductInventoryPoolOutboxRow row = new ProductInventoryPoolOutboxRow(seller, "sku-1", 5, 2,
                UUID.randomUUID(), null);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(outbox.claimDue(any(), any(), any(), eq(10))).thenReturn(List.of(row));
        doThrow(new IllegalStateException("down"))
                .when(inventory).createInventoryPool(any());

        assertThat(service.processDue(10, Duration.ofSeconds(30))).isZero();
        verify(outbox).defer(eq(seller), eq("sku-1"), any(), eq("ILLEGALSTATEEXCEPTION"), any(), any());
        verify(outbox, never()).markDone(any(), any(), any(), any());
    }

    @Test
    void processNowCreatesPoolForJustEnqueuedRowAndMarksDone() {
        UUID seller = UUID.randomUUID();
        ProductInventoryPoolOutboxRow row = new ProductInventoryPoolOutboxRow(seller, "sku-1", 5, 1,
                UUID.randomUUID(), null);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(outbox.claimOne(eq(seller), eq("sku-1"), any(), any(), any())).thenReturn(Optional.of(row));
        when(outbox.markDone(eq(seller), eq("sku-1"), any(), any())).thenReturn(true);

        assertThat(service.processNow(seller, "sku-1")).isTrue();
        verify(inventory).createInventoryPool(new InventoryRequest.CreateInventoryPool(seller, "sku-1", 5));
    }

    @Test
    void processNowLeavesRowForWorkerWhenAnotherWorkerHoldsLease() {
        UUID seller = UUID.randomUUID();
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(outbox.claimOne(eq(seller), eq("sku-1"), any(), any(), any())).thenReturn(Optional.empty());

        assertThat(service.processNow(seller, "sku-1")).isFalse();
        verify(inventory, never()).createInventoryPool(any());
    }

    @Test
    void processNowDefersAndDoesNotThrowWhenInventoryPoolCreationFails() {
        UUID seller = UUID.randomUUID();
        ProductInventoryPoolOutboxRow row = new ProductInventoryPoolOutboxRow(seller, "sku-1", 5, 1,
                UUID.randomUUID(), null);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(outbox.claimOne(eq(seller), eq("sku-1"), any(), any(), any())).thenReturn(Optional.of(row));
        doThrow(new IllegalStateException("down")).when(inventory).createInventoryPool(any());

        assertThat(service.processNow(seller, "sku-1")).isFalse();
        verify(outbox).defer(eq(seller), eq("sku-1"), any(), eq("ILLEGALSTATEEXCEPTION"), any(), any());
        verify(outbox, never()).markDone(any(), any(), any(), any());
    }
}
