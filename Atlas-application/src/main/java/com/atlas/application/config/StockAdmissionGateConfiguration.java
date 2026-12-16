package com.atlas.application.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 입장 게이트의 Redis 연결을 빈으로 만들어 컨테이너가 생성과 종료를 소유하게 합니다. */
@Configuration
@ConditionalOnProperty(name = "atlas.order-inventory-reservation.admission-gate.enabled", havingValue = "true")
public class StockAdmissionGateConfiguration {

    @Bean
    public RedisURI admissionGateRedisUri(
            @Value("${atlas.order-inventory-reservation.admission-gate.redis-uri}") String redisUri,
            @Value("${atlas.order-inventory-reservation.admission-gate.sentinel.enabled:false}") boolean sentinelEnabled,
            @Value("${atlas.order-inventory-reservation.admission-gate.sentinel.master-id:}") String sentinelMasterId,
            @Value("${atlas.order-inventory-reservation.admission-gate.sentinel.nodes:}") String sentinelNodes,
            @Value("${atlas.order-inventory-reservation.admission-gate.command-timeout:PT0.2S}") Duration commandTimeout) {
        return buildAdmissionGateRedisUri(redisUri, sentinelEnabled, sentinelMasterId, sentinelNodes, commandTimeout);
    }

    @Bean(destroyMethod = "shutdown")
    public RedisClient admissionGateRedisClient(RedisURI admissionGateRedisUri) {
        return createClient(admissionGateRedisUri);
    }

    /** 테스트 helper. Spring bean은 RedisURI를 받는 메서드를 쓴다. */
    public RedisClient admissionGateRedisClient(String redisUri, Duration commandTimeout) {
        return createClient(admissionGateRedisUri(redisUri, commandTimeout));
    }

    private static RedisClient createClient(RedisURI uri) {
        RedisClient client = RedisClient.create(uri);
        client.setOptions(ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(uri.getTimeout()).build())
                .build());
        return client;
    }

    /** 테스트와 단일 노드 구성에서 쓰는 helper. sentinel.enabled=false면 redis-uri만 사용한다. */
    public RedisURI admissionGateRedisUri(String redisUri, Duration commandTimeout) {
        return buildAdmissionGateRedisUri(redisUri, false, "", "", commandTimeout);
    }

    RedisURI buildAdmissionGateRedisUri(String redisUri, boolean sentinelEnabled, String masterId,
            String nodes, Duration commandTimeout) {
        if (!sentinelEnabled) {
            RedisURI uri = RedisURI.create(redisUri);
            uri.setTimeout(commandTimeout);
            return uri;
        }
        if (masterId == null || masterId.isBlank() || nodes == null || nodes.isBlank()) {
            throw new IllegalArgumentException("Sentinel master-id and nodes are required when sentinel is enabled");
        }
        List<String> endpoints = new ArrayList<>();
        for (String node : nodes.split(",")) {
            if (!node.isBlank()) {
                endpoints.add(node.trim());
            }
        }
        if (endpoints.isEmpty()) {
            throw new IllegalArgumentException("Sentinel nodes must not be empty");
        }
        String first = endpoints.getFirst();
        int separator = first.lastIndexOf(':');
        if (separator <= 0) {
            throw new IllegalArgumentException("Sentinel node must be host:port: " + first);
        }
        RedisURI.Builder builder = RedisURI.Builder
                .sentinel(first.substring(0, separator), Integer.parseInt(first.substring(separator + 1)), masterId)
                .withTimeout(commandTimeout);
        for (String node : endpoints.subList(1, endpoints.size())) {
            int index = node.lastIndexOf(':');
            if (index <= 0) {
                throw new IllegalArgumentException("Sentinel node must be host:port: " + node);
            }
            builder.withSentinel(node.substring(0, index), Integer.parseInt(node.substring(index + 1)));
        }
        return builder.build();
    }
}
