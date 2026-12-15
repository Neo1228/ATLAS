package com.atlas.ad.model;

public enum AdReservationStatus {
    RESERVED, WON, CHARGED, RELEASED, EXPIRED;

    public boolean active() {
        return this == RESERVED || this == WON;
    }
}
