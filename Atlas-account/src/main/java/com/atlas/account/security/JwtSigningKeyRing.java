package com.atlas.account.security;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.SecretKey;

/**
 * access JWT 검증에 쓰는 current·previous signing key 묶음.
 *
 * <p>새 token은 current key로만 서명한다. previous key는 rotation 뒤 만료 전 token을 검증하는 동안만 둔다.
 * kid는 token header에 남으므로 key 교체 전후 token을 같은 인스턴스가 검증할 수 있다.
 */
public final class JwtSigningKeyRing {
    private static final int MINIMUM_KEY_BYTES = 32;
    private static final int MAXIMUM_KEYS = 8;

    private final String currentKeyId;
    private final Map<String, SecretKey> keys;

    public JwtSigningKeyRing(String currentKeyId, SecretKey currentKey, Map<String, SecretKey> previousKeys) {
        requireKeyId(currentKeyId);
        requireKey(currentKey, currentKeyId);
        Map<String, SecretKey> all = new LinkedHashMap<>();
        all.put(currentKeyId, currentKey);
        if (previousKeys != null) {
            if (previousKeys.size() >= MAXIMUM_KEYS) {
                throw new IllegalArgumentException("JWT signing key ring supports at most " + MAXIMUM_KEYS + " keys");
            }
            previousKeys.forEach((keyId, key) -> {
                requireKeyId(keyId);
                requireKey(key, keyId);
                if (all.putIfAbsent(keyId, key) != null) {
                    throw new IllegalArgumentException("duplicate JWT signing key id: " + keyId);
                }
            });
        }
        this.currentKeyId = currentKeyId;
        this.keys = Collections.unmodifiableMap(all);
    }

    public String currentKeyId() {
        return currentKeyId;
    }

    public SecretKey currentKey() {
        return keys.get(currentKeyId);
    }

    public Map<String, SecretKey> keys() {
        return keys;
    }

    private static void requireKeyId(String keyId) {
        if (keyId == null || !keyId.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("JWT signing key id must match [A-Za-z0-9._-]{1,64}");
        }
    }

    private static void requireKey(SecretKey key, String keyId) {
        if (key == null || !"HmacSHA256".equals(key.getAlgorithm())
                || key.getEncoded() == null || key.getEncoded().length < MINIMUM_KEY_BYTES) {
            throw new IllegalArgumentException("JWT signing key " + keyId + " must be HmacSHA256 with at least 32 bytes");
        }
    }
}
