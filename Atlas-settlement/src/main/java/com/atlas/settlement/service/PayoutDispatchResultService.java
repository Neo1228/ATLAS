package com.atlas.settlement.service;

import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutProviderResult;
import java.time.Duration;

/** Provider batch/item 사실을 payout dispatch 상태와 settlement 반영으로 판정한다. */
public interface PayoutDispatchResultService {
    Result handle(PayoutDispatchRecord record, PayoutProviderResult result, Duration retryDelay);

    enum Result {
        COMPLETED("completed"),
        WAITING("waiting"),
        UNCLAIMED("unclaimed"),
        FAILED("failed"),
        NEEDS_REVIEW("needs_review"),
        NOOP(null);

        private final String metric;

        Result(String metric) {
            this.metric = metric;
        }

        public String metric() {
            return metric;
        }
    }
}
