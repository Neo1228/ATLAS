package com.atlas.payment;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

/** 기존 계약 대역의 승인·매입 효과는 그대로 두고 응답 지연 시점만 제어한다. */
final class DrainScenarioDispatcher extends Dispatcher {
    private final Dispatcher delegate;
    private final AtomicInteger delay = new AtomicInteger(50);
    private volatile CountDownLatch authorized = new CountDownLatch(1);
    private volatile CountDownLatch captured = new CountDownLatch(1);

    DrainScenarioDispatcher(Dispatcher delegate) {
        this.delegate = delegate;
    }

    void arm(int millis) {
        authorized = new CountDownLatch(1);
        captured = new CountDownLatch(1);
        delay.set(millis);
    }

    void awaitEffect(boolean capture) throws InterruptedException {
        if (!(capture ? captured : authorized).await(15, TimeUnit.SECONDS)) {
            throw new AssertionError("provider effect barrier was not reached");
        }
    }

    @Override
    public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
        var response = delegate.dispatch(request);
        String path = request.getPath();
        if (path != null && path.endsWith("/authorize") && "POST".equals(request.getMethod())) {
            authorized.countDown();
            response.setBodyDelay(delay.getAndSet(50), TimeUnit.MILLISECONDS);
        } else if (path != null && path.endsWith("/capture") && "POST".equals(request.getMethod())) {
            captured.countDown();
            response.setBodyDelay(80, TimeUnit.MILLISECONDS);
        }
        return response;
    }
}
