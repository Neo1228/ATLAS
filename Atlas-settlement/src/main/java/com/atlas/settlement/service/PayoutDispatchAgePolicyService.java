package com.atlas.settlement.service;

import com.atlas.settlement.model.PayoutDispatchRecord;
import java.time.Instant;

/** 지급 dispatch 행의 나이 한도 판단을 소유한다. */
public interface PayoutDispatchAgePolicyService {
    boolean exceeded(PayoutDispatchRecord record, boolean beforeHandoff, Instant now);
}
