package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class PaymentDrainFenceTest {
    @Test
    void acknowledgmentWaitsForOnlyStartedClaimsAndClosesTheNextEntry() throws Exception {
        var old = new PaymentDrainNode.Fence();
        var next = new PaymentDrainNode.Fence();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var claim = pool.submit(() -> {
                if (!old.enter()) throw new AssertionError("claim rejected");
                try {
                    entered.countDown();
                    return release.await(5, TimeUnit.SECONDS);
                } finally {
                    old.leave();
                }
            });
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                var stop = pool.submit(old::stop);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (old.enter()) {
                    old.leave();
                    if (System.nanoTime() > deadline) throw new AssertionError("entry not closed");
                    Thread.yield();
                }
                assertThat(stop.isDone()).isFalse();
                assertThat(next.enter()).isTrue();
                next.leave();
                release.countDown();
                stop.get(2, TimeUnit.SECONDS);
                assertThat(claim.get(2, TimeUnit.SECONDS)).isTrue();
                assertThat(old.enter()).isFalse();
                old.stop();
                assertThat(old.enter()).isFalse();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void unmatchedLeaveDoesNotPretendTheNodeDrained() {
        var gate = new PaymentDrainNode.Fence();
        assertThatThrownBy(gate::leave).isInstanceOf(IllegalStateException.class);
        assertThat(gate.enter()).isTrue();
        gate.leave();
        gate.stop();
        assertThat(gate.enter()).isFalse();
    }
}
