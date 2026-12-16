package com.atlas.ad.config;

import java.time.LocalDate;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 기존 입찰 설정과 독립적으로 마감 쓰기만 중지할 수 있다. */
@ConfigurationProperties("atlas.ad")
public record AdCloseProperties(@DefaultValue("paused") String closeMode, LocalDate closeStartDay,
        @DefaultValue("100") int closeDiscoveryLimit, @DefaultValue("20") int closeBatchSize,
        @DefaultValue("10") int closeAuditLimit) {
    public boolean guarded() {
        return "guarded".equals(closeMode) && configured();
    }

    public boolean shadow() {
        return "shadow".equals(closeMode) && configured();
    }

    private boolean configured() {
        return closeStartDay != null && closeDiscoveryLimit > 0 && closeBatchSize > 0 && closeAuditLimit > 0;
    }
}
