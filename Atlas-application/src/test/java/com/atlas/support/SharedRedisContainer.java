package com.atlas.support;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 한 테스트 JVM에서 Redis 컨테이너 하나를 공유한다. 클래스마다 컨테이너를 띄우면 기동 시간이 클래스 수만큼 늘어난다.
 * 컨테이너는 처음 요청할 때만 시작하고 JVM이 끝날 때 정리한다. 테스트는 자기 키에 고유 접두사를 쓰거나 시작 전에 비운다.
 */
public final class SharedRedisContainer {
    private static GenericContainer<?> shared;

    private SharedRedisContainer() {
    }

    public static synchronized GenericContainer<?> get() {
        if (shared == null) {
            GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);
            redis.start();
            shared = redis;
        }
        return shared;
    }
}
