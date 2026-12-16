package com.atlas.ad;

import com.atlas.ad.service.AdCampaignService;
import com.atlas.ad.service.AdDailyCloseService;
import com.atlas.ad.service.AdServingService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@SpringBootTest(properties = {
        "atlas.scheduling.enabled=false", "atlas.ad.close-mode=guarded", "atlas.ad.close-start-day=2026-12-01",
        "atlas.ad.close-discovery-limit=100", "atlas.ad.close-batch-size=20", "atlas.ad.close-audit-limit=10",
        "spring.datasource.hikari.maximum-pool-size=32"
})
@Import(AdCloseFixture.ClockConfiguration.class)
abstract class AdCloseFixture {
    static final LocalDate START = LocalDate.of(2026, 12, 1);

    @Autowired JdbcTemplate jdbc;
    @Autowired AdServingService serving;
    @Autowired AdDailyCloseService dailyClose;
    @Autowired AdCampaignService campaigns;
    @Autowired AdjustableClock clock;
    @Autowired PlatformTransactionManager transactions;

    @TestConfiguration
    static class ClockConfiguration {
        @Bean
        @Primary
        AdjustableClock closeClock() {
            return new AdjustableClock();
        }
    }

    static final class AdjustableClock extends Clock {
        private volatile Instant fixed;

        void set(Instant instant) {
            fixed = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            Instant value = fixed;
            return value == null ? Instant.now() : value;
        }
    }

    static void bind(DynamicPropertyRegistry registry, PostgreSQLContainer db) {
        registry.add("spring.datasource.url", db::getJdbcUrl);
        registry.add("spring.datasource.username", db::getUsername);
        registry.add("spring.datasource.password", db::getPassword);
    }

    @BeforeEach
    void fixedTime() {
        clock.set(midnight(START.plusDays(365)));
    }

    static Instant midnight(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    record Campaign(UUID seller, UUID product, UUID campaign, UUID creative) {
    }

    record Sale(Campaign owner, UUID bid, UUID order, UUID item, Instant at, long unitWon, int quantity) {
        String event() {
            return "conversion-" + bid;
        }

        long gross() {
            return unitWon * quantity * 1_000_000L;
        }
    }

    Campaign campaign(LocalDate day, int days) {
        Campaign owner = new Campaign(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        UUID category = UUID.randomUUID();
        jdbc.update("INSERT INTO seller(seller_id) VALUES (?)", owner.seller());
        jdbc.update("INSERT INTO product_category(category_id, seller_id, code, name) VALUES (?, ?, 'ad', 'ad')",
                category, owner.seller());
        jdbc.update("INSERT INTO product(product_id, seller_id, name, primary_category_id) VALUES (?, ?, 'Ad', ?)",
                owner.product(), owner.seller(), category);
        jdbc.update("""
                INSERT INTO seller_sku(seller_id, sku_id, created_at, product_id, price_won)
                VALUES (?, 'sku', now(), ?, 10000)
                """, owner.seller(), owner.product());
        jdbc.update("""
                INSERT INTO ad_campaign(campaign_id, seller_id, name, status, daily_budget_won,
                    bid_cpm_micros, starts_at, ends_at, created_at)
                VALUES (?, ?, 'Close', 'ENDED', 10000, 100, ?, ?, now())
                """, owner.campaign(), owner.seller(), Timestamp.from(midnight(day)),
                Timestamp.from(midnight(day.plusDays(days))));
        jdbc.update("""
                INSERT INTO ad_creative(creative_id, campaign_id, headline, image_url, landing_sku_id,
                    width, height, status, product_id)
                VALUES (?, ?, 'Campaign', 'https://example.invalid', 'sku', 300, 250, 'ACTIVE', ?)
                """, owner.creative(), owner.campaign(), owner.product());
        return owner;
    }

    Sale sale(Campaign owner, Instant at, long unitWon, int quantity, boolean converted) {
        Sale sale = new Sale(owner, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), at, unitWon, quantity);
        UUID checkout = UUID.randomUUID();
        String token = "token-" + sale.bid();
        jdbc.update("""
                INSERT INTO ad_bid_reservation(bid_id, request_id, imp_id, campaign_id, creative_id, budget_date,
                    amount_micros, status, expires_at, created_at, attribution_token)
                VALUES (?, ?, 'imp', ?, ?, ?, 100, 'CHARGED', now(), now(), ?)
                """, sale.bid(), "req-" + sale.bid(), owner.campaign(), owner.creative(),
                LocalDate.ofInstant(at, ZoneOffset.UTC), token);
        jdbc.update("""
                INSERT INTO ad_event(event_id, event_type, bid_id, occurred_at, received_at, payload_hash)
                VALUES (?, 'CLICK', ?, ?, now(), repeat('0', 64))
                """, "click-" + sale.bid(), sale.bid(), Timestamp.from(at.minusSeconds(1)));
        jdbc.update("""
                INSERT INTO buyer_checkout(checkout_id, buyer_ref, idempotency_key, state, total_won,
                    created_at, updated_at) VALUES (?, 'buyer', ?, 'PAID', ?, now(), now())
                """, checkout, "key-" + checkout, unitWon * quantity);
        jdbc.update("""
                INSERT INTO purchase_order(order_id, seller_id, buyer_ref, state, checkout_expires_at,
                    created_at, updated_at, order_source, checkout_id)
                VALUES (?, ?, 'buyer', 'PAID', ?, ?, ?, 'CART', ?)
                """, sale.order(), owner.seller(), Timestamp.from(at.plusSeconds(60)),
                Timestamp.from(at.minusSeconds(1)), Timestamp.from(at), checkout);
        jdbc.update("""
                INSERT INTO order_item(order_item_id, order_id, product_id, seller_id, sku_id, product_name,
                    quantity, unit_price_won, attribution_token) VALUES (?, ?, ?, ?, 'sku', 'Ad', ?, ?, ?)
                """, sale.item(), sale.order(), owner.product(), owner.seller(), quantity, unitWon, token);
        if (converted) convert(sale);
        return sale;
    }

    void convert(Sale sale) {
        jdbc.update("""
                INSERT INTO ad_event(event_id, event_type, bid_id, occurred_at, received_at, payload_hash,
                    order_id, value_micros) VALUES (?, 'CONVERSION', ?, ?, now(), repeat('1', 64), ?, ?)
                """, sale.event(), sale.bid(), Timestamp.from(sale.at()), sale.order(), sale.gross());
        jdbc.update("INSERT INTO ad_conversion_item(conversion_event_id, order_item_id, value_micros) VALUES (?, ?, ?)",
                sale.event(), sale.item(), sale.gross());
    }

    UUID refund(Sale sale, String status) {
        UUID refund = UUID.randomUUID();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO order_refund_request(refund_id, order_id, seller_id, idempotency_key, amount_won,
                        refund_status, created_at, payment_refund_status)
                    VALUES (?, ?, ?, ?, ?, 'PARTIALLY_RECORDED', ?, ?)
                    """, refund, sale.order(), sale.owner().seller(), "refund-" + refund, sale.unitWon(),
                    Timestamp.from(sale.at().minusSeconds(60)), status);
            jdbc.update("INSERT INTO order_refund_request_item(refund_id, order_item_id, quantity) VALUES (?, ?, 1)",
                    refund, sale.item());
        });
        return refund;
    }

    String state(Campaign owner, LocalDate date) {
        return jdbc.queryForObject("SELECT state FROM ad_close_day WHERE campaign_id = ? AND snapshot_date = ?",
                String.class, owner.campaign(), date);
    }

    long net(Campaign owner, LocalDate date) {
        return jdbc.queryForObject("""
                SELECT net_value_micros FROM ad_conversion_daily_snapshot WHERE campaign_id = ? AND snapshot_date = ?
                """, Long.class, owner.campaign(), date);
    }

    int count(String table, Campaign owner, LocalDate date) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE campaign_id = ? AND snapshot_date = ?",
                Integer.class, owner.campaign(), date);
    }
}
