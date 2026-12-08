package com.atlas.inventory.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

class InventoryAdvisoryLockTest {
    @Test
    void lengthPrefixesKeepDelimitedFieldsUnambiguous() {
        String seller = "00000000-0000-0000-0000-000000000001";

        String first = InventoryAdvisoryLock.encode(seller, "a:b", "c");
        String second = InventoryAdvisoryLock.encode(seller, "a", "b:c");

        String legacy = InventoryAdvisoryLock.legacyDelimited(seller, "a:b", "c");
        assertEquals(seller + ":a:b:c", legacy);
        assertNotEquals(first, legacy);
        assertNotEquals(first, second);
        assertEquals(first, InventoryAdvisoryLock.encode(seller, "a:b", "c"));
    }
}
