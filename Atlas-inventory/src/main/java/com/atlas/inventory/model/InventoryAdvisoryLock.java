package com.atlas.inventory.model;

import java.util.Objects;

public final class InventoryAdvisoryLock {
    private InventoryAdvisoryLock() { }

    public static String encode(String... parts) {
        StringBuilder key = new StringBuilder();
        for (String part : parts) {
            String value = Objects.requireNonNull(part);
            key.append(value.length()).append(':').append(value);
        }
        return key.toString();
    }

    public static String legacyDelimited(String... parts) {
        return String.join(":", parts);
    }
}
