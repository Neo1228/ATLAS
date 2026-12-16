package com.atlas.inventorylocation.config;

import java.sql.Connection;
import javax.sql.DataSource;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** 두 격리 archive용. location에 prometheus registry 의존성을 추가하지 않고 실제 풀을 검교정한다. */
@Component
public final class LocationBudgetProbe implements ApplicationRunner {
    private final DataSource source;

    public LocationBudgetProbe(DataSource source) {
        this.source = source;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        var pool = new BeanWrapperImpl(source);
        try (Connection connection = source.getConnection();
                var statement = connection.createStatement();
                var row = statement.executeQuery("SELECT current_setting('track_commit_timestamp')")) {
            if (!Integer.valueOf(10).equals(pool.getPropertyValue("maximumPoolSize"))
                    || !row.next() || !"on".equals(row.getString(1))) {
                throw new IllegalStateException("location pool or commit timestamp mismatch");
            }
        }
        System.out.println("budget_location maximum=10");
    }
}
