package com.atlas.inventorylocation.config;

import org.apache.coyote.UpgradeProtocol;
import org.apache.coyote.http2.Http2Protocol;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.TomcatConnectorCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class InventoryLocationServerConfiguration {
    /**
     * Tomcat h2c 업그레이드는 첫 요청 본문을 maxSavePostSize까지 버퍼링한다. 기본 4KiB에서 다품목 예약 POST가
     * 413으로 실패하므로 API 요청 상한에 맞춰 늘리고, 연결당 stream 실행 상한도 컨테이너 thread 수에 맞춘다.
     */
    @Bean
    TomcatConnectorCustomizer inventoryLocationHttp2ConnectorCustomizer(
            @Value("${inventory.http2.max-concurrent-stream-execution}") int maxConcurrentStreamExecution,
            @Value("${inventory.http2.max-save-post-size}") int maxSavePostSize) {
        return connector -> {
            connector.setMaxSavePostSize(maxSavePostSize);
            for (UpgradeProtocol protocol : connector.findUpgradeProtocols()) {
                if (protocol instanceof Http2Protocol http2) {
                    http2.setMaxConcurrentStreamExecution(maxConcurrentStreamExecution);
                }
            }
        };
    }
}
