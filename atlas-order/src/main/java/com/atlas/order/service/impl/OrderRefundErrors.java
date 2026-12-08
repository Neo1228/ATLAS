package com.atlas.order.service.impl;

import com.atlas.order.exception.OrderException;

/** refund helper가 공유하는 오류 변환입니다. */
final class OrderRefundErrors {
    private OrderRefundErrors() { }

    static OrderException conflict(String message) {
        return new OrderException(OrderException.Code.CONFLICT, message);
    }

    static OrderException invalidRequest(String message) {
        return new OrderException(OrderException.Code.INVALID_REQUEST, message);
    }
}
