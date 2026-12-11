package com.atlas.catalog.service;

import com.atlas.catalog.dto.response.ProductChangeResponse;
import java.util.List;

/**
 * 상품 변경 이벤트 묶음을 catalog DB 밖으로 내보낸다. catalog 모듈은 전송 수단(Kafka 등)을 모른다.
 * 모든 이벤트가 전달됐을 때만 정상 반환해야 하고, 일부라도 실패하면 예외를 던져 relay가 같은 묶음을 다시 보내게 한다
 * (at-least-once, 중복은 소비자가 version으로 거른다).
 */
public interface ProductChangePublisher {
    void publish(List<ProductChangeResponse> batch);
}
