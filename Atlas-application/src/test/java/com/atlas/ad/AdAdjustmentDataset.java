package com.atlas.ad;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.AtlasApplication;
import com.atlas.ad.config.AdCloseProperties;
import com.atlas.ad.config.AdProperties;
import com.atlas.ad.service.AdDailyCloseService;
import com.atlas.ad.service.AdServingService;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.repository.OrderRefundRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** EXP-224 전용 데이터. 운영 데이터나 공유 컨테이너를 받는 경로를 두지 않는다. */
final class AdAdjustmentDataset implements AutoCloseable {
    static final String IMAGE = "postgres:18.6";
    static final Instant PAID_AT = LocalDate.now(ZoneOffset.UTC).minusDays(31)
            .atTime(0, 5).toInstant(ZoneOffset.UTC);
    private final ConfigurableApplicationContext context;
    final JdbcTemplate jdbc;
    final TransactionTemplate transactions;
    final AdServingService serving;
    final AdDailyCloseService dailyClose;
    final Clock clock;
    final OrderRefundRepository refunds;
    final MeterRegistry meters;

    static PostgreSQLContainer postgres() {
        PostgreSQLContainer postgres = new PostgreSQLContainer(IMAGE)
                .withDatabaseName("atlas").withUsername("atlas").withPassword("atlas")
                .withCommand("postgres", "-c", "track_commit_timestamp=on", "-c", "fsync=on",
                        "-c", "shared_preload_libraries=pg_stat_statements")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                        .withNanoCPUs(2_000_000_000L).withMemory(4L << 30));
        String tag = System.getenv("ATLAS_1339_MEASURE_TAG");
        if (tag != null && !tag.isBlank()) {
            postgres.withLabel("atlasexp", tag);
        }
        return postgres;
    }

    static AdAdjustmentDataset recovering(PostgreSQLContainer postgres, int page, boolean migrate) {
        return new AdAdjustmentDataset(postgres, page, migrate, true);
    }

    AdAdjustmentDataset(PostgreSQLContainer postgres, int page, boolean migrate, BeanPostProcessor... listeners) {
        this(postgres, page, migrate, false, listeners);
    }

    private AdAdjustmentDataset(PostgreSQLContainer postgres, int page, boolean migrate, boolean guardedClose,
            BeanPostProcessor... listeners) {
        LocalDate paidDay = PAID_AT.atZone(ZoneOffset.UTC).toLocalDate();
        context = new SpringApplicationBuilder(AtlasApplication.class)
                .initializers(app -> {
                    for (BeanPostProcessor listener : listeners) app.getBeanFactory().addBeanPostProcessor(listener);
                })
                .web(WebApplicationType.SERVLET)
                .run("--spring.datasource.url=" + postgres.getJdbcUrl(),
                        "--spring.datasource.username=" + postgres.getUsername(),
                        "--spring.datasource.password=" + postgres.getPassword(),
                        "--spring.datasource.hikari.maximum-pool-size=32",
                        "--spring.datasource.hikari.connection-init-sql=SET lock_timeout = '500ms'",
                        "--spring.flyway.enabled=" + migrate,
                        "--spring.flyway.postgresql.transactional-lock=false",
                        "--atlas.scheduling.enabled=false", "--atlas.payment.provider=disabled",
                        "--atlas.ad.attribution-mode=legacy",
                        "--atlas.ad.close-mode=" + (guardedClose ? "guarded" : "paused"),
                        "--atlas.ad.close-start-day=" + (guardedClose ? paidDay.toString() : ""),
                        "--atlas.ad.conversion-batch-size=" + page, "--spring.main.banner-mode=off",
                        "--server.address=127.0.0.1", "--server.port=0");
        jdbc = context.getBean(JdbcTemplate.class);
        transactions = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        serving = context.getBean(AdServingService.class);
        dailyClose = context.getBean(AdDailyCloseService.class);
        clock = context.getBean(Clock.class);
        refunds = context.getBean(OrderRefundRepository.class);
        meters = context.getBean(MeterRegistry.class);
        AdProperties ad = context.getBean(AdProperties.class);
        assertThat(ad.conversionBatchSize()).isEqualTo(page);
        assertThat(ad.attributionMode()).isEqualTo("legacy");
        AdCloseProperties close = context.getBean(AdCloseProperties.class);
        assertThat(close.closeMode()).isEqualTo(guardedClose ? "guarded" : "paused");
        if (guardedClose) assertThat(close.closeStartDay()).isEqualTo(paidDay);
        assertThat(jdbc.queryForObject("SHOW track_commit_timestamp", String.class)).isEqualTo("on");
        assertThat(jdbc.queryForObject("SHOW fsync", String.class)).isEqualTo("on");
    }

    /** 같은 전환을 한 건은 서비스로, 나머지는 SQL로 만든다. 웜업의 DDL·거래 행은 전부 롤백한다. */
    void warmUp() {
        transactions.executeWithoutResult(status -> {
            seed(10, 6, 1, true);
            assertThat(serving.reconcileConversions()).isOne();
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM ad_event e JOIN exp_1339_input x USING (bid_id)
                    JOIN ad_conversion_item i ON i.conversion_event_id = e.event_id
                    JOIN order_item oi ON oi.order_item_id = i.order_item_id
                    WHERE e.event_type = 'CONVERSION' AND e.order_id = x.order_id
                      AND e.event_id = 'order-paid:' || x.bid_id AND e.occurred_at = x.paid_at
                      AND oi.order_id = x.order_id AND oi.attribution_token = x.token
                      AND e.value_micros = 20000000000 AND i.value_micros = e.value_micros
                    """, Integer.class)).isEqualTo(16);
            for (Input input : inputs()) complete(input);
            assertThat(serving.reconcileConversionAdjustments()).isEqualTo(6);
            assertThat(serving.reconcileConversionAdjustments()).isZero();
            assertThat(difference().clean()).isTrue();
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_event", Long.class)).isZero();
    }

    void seed(int history, int targets, int width, boolean deferLast) {
        UUID seller = context.getBean(SellerService.class).createSeller().sellerId();
        ProductService products = context.getBean(ProductService.class);
        UUID product = products.createProduct(seller, new ProductRequest.CreateProduct("EXP-224", null)).productId();
        for (String sku : List.of("exp-a-", "exp-b-")) {
            products.registerSku(seller, product, new ProductRequest.RegisterSellerSku(sku + product, 10000, 10));
        }
        transactions.executeWithoutResult(status -> {
            jdbc.execute("""
                    CREATE TEMP TABLE exp_1339_parameters(history int, targets int, items int, defer_last boolean,
                        seller_id uuid, product_id uuid, campaign_id uuid, creative_id uuid, paid_at timestamptz)
                    ON COMMIT DROP
                    """);
            jdbc.update("INSERT INTO exp_1339_parameters VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    history, targets, width, deferLast, seller, product, UUID.randomUUID(), UUID.randomUUID(),
                    Timestamp.from(PAID_AT));
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                ScriptUtils.executeSqlScript(connection, new ClassPathResource("ad-adjustment/seed.sql"));
                return null;
            });
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_bid_reservation WHERE status='CHARGED'",
                Integer.class)).isEqualTo(history + targets);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ad_conversion_item", Integer.class))
                .isEqualTo(history + width * (targets - (deferLast ? 1 : 0)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM exp_1339_input WHERE prior=1", Integer.class))
                .isEqualTo(history / 5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM exp_1339_input WHERE prior=2", Integer.class))
                .isEqualTo(history / 10);
        assertThat(inputs()).hasSize(targets / width);
    }

    record Input(int n, UUID refundId, UUID bidId, int width) {
    }

    List<Input> inputs() {
        return jdbc.query("""
                SELECT n,refund_id,bid_id,width FROM exp_1339_input WHERE offered ORDER BY seq
                """, (rs, row) -> new Input(rs.getInt(1), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getInt(4)));
    }

    void complete(Input input) {
        if (!refunds.updatePaymentStatus(input.refundId(), OrderRefundPaymentStatus.COMPLETED)) {
            throw new IllegalStateException("이미 확정된 합성 환불: " + input.n());
        }
    }

    String originalHash() {
        return jdbc.queryForObject("""
                SELECT md5(string_agg(md5(row_to_json(e)::text), '' ORDER BY bid_id))
                FROM ad_event e WHERE event_type='CONVERSION'
                """, String.class);
    }

    record Difference(long missing, long extra, long wrongNet, long duplicate, long newRows, long newMicros) {
        boolean clean() {
            return missing == 0 && extra == 0 && wrongNet == 0 && duplicate == 0;
        }
    }

    Difference difference() {
        return jdbc.queryForObject("""
                WITH actual AS (
                    SELECT conversion_event_id AS event_id, bid_id, source_type, source_id, delta_value_micros AS delta
                    FROM ad_conversion_adjustment
                ), expected AS (SELECT * FROM exp_1339_expected),
                totals AS (
                    SELECT x.bid_id, x.width * 20000000000 + coalesce(e.delta,0) AS expected_net,
                           conv.value_micros + coalesce(a.delta,0) AS actual_net
                    FROM exp_1339_input x
                    LEFT JOIN ad_event conv ON conv.bid_id=x.bid_id AND conv.event_type='CONVERSION'
                    LEFT JOIN (SELECT bid_id,sum(delta) AS delta FROM expected GROUP BY bid_id) e ON e.bid_id=x.bid_id
                    LEFT JOIN (SELECT bid_id,sum(delta) AS delta FROM actual GROUP BY bid_id) a ON a.bid_id=x.bid_id
                )
                SELECT (SELECT count(*) FROM (TABLE expected EXCEPT ALL TABLE actual) m),
                       (SELECT count(*) FROM (TABLE actual EXCEPT ALL TABLE expected) e),
                       (SELECT count(*) FROM totals WHERE actual_net IS DISTINCT FROM expected_net OR actual_net < 0),
                       (SELECT count(*) FROM (SELECT 1 FROM actual GROUP BY event_id,source_type,source_id
                            HAVING count(*) > 1) d),
                       count(*), coalesce(sum(delta),0)
                FROM actual JOIN exp_1339_input USING(bid_id) WHERE offered
                """, (rs, row) -> new Difference(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                rs.getLong(4), rs.getLong(5), rs.getLong(6)));
    }

    @Override
    public void close() {
        context.close();
    }
}
