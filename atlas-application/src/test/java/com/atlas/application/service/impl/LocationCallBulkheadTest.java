package com.atlas.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.order.exception.LocationClientException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LocationCallBulkheadTest {

    @Test
    void workerThreadsShareTheSamePermitLimit() throws Exception {
        AtomicInteger rejected = new AtomicInteger();
        LocationCallBulkhead bulkhead = new LocationCallBulkhead(1, rejected::incrementAndGet);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread worker = new Thread(() -> bulkhead.call(() -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        worker.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> bulkhead.call(() -> null))
                .isInstanceOf(LocationClientException.class)
                .hasMessageContaining("Inventory in-flight call limit reached");
        assertThat(rejected).hasValue(1);

        release.countDown();
        worker.join(5_000);
        assertThat(worker.isAlive()).isFalse();
    }
}
