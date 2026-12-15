package com.atlas.ad.model;

public enum AdCampaignStatus {
    DRAFT, ACTIVE, PAUSED, ENDED;

    public boolean biddable() {
        return this == ACTIVE;
    }
}
