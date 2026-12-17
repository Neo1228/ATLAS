package com.atlas.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.dto.request.InventoryRequest;
import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.inventory.exception.InventoryException;
import com.atlas.inventory.model.ReservationStatus;
import com.atlas.inventory.service.InventoryCapacityAdjustmentService;
import com.atlas.inventory.service.InventoryService;
import com.atlas.support.SharedPostgresContainer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@AutoConfigureMockMvc(addFilters = false)
@SpringBootTest
class InventoryStockIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private InventoryService inventory;
    @Autowired private InventoryCapacityAdjustmentService adjustments;

    @Test
    void managementRoutesAndDefaultAdjustmentCompatibility() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        String sku = createSku(sellerId, 5);
        String sellerRoot = "/api/sellers/" + sellerId;
        String inventoryRoot = sellerRoot + "/inventory";
        String code = "NORTH-" + UUID.randomUUID();

        mockMvc.perform(post(sellerRoot + "/fulfillment-locations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\",\"name\":\"North room\",\"priority\":2}"))
                .andExpect(status().isOk());
        UUID locationId = jdbc.queryForObject(
                "SELECT location_id FROM inventory_location WHERE seller_id=? AND location_code=?",
                UUID.class, sellerId, code);
        mockMvc.perform(post(sellerRoot + "/fulfillment-locations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\",\"name\":\"Duplicate\",\"priority\":3}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
        mockMvc.perform(put(sellerRoot + "/fulfillment-locations/{locationId}", UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Missing\",\"priority\":0,\"active\":true}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INVENTORY_LOCATION_NOT_FOUND"));
        mockMvc.perform(get(sellerRoot + "/fulfillment-locations"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("DEFAULT", code, "North room"));
        mockMvc.perform(put(sellerRoot + "/fulfillment-locations/{locationId}", locationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"North room 2\",\"priority\":0,\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("North room 2", "\"active\":false"));
        mockMvc.perform(get(inventoryRoot + "/locations/{locationId}", locationId))
                .andExpect(status().isOk());

        mockMvc.perform(post(inventoryRoot + "/{sku}/capacity-adjustments", sku)
                        .header("Idempotency-Key", "default-adjust-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"delta\":2,\"reason\":\"legacy route\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post(inventoryRoot + "/locations/{locationId}/skus/{sku}/capacity-adjustments",
                        locationId, sku)
                        .header("Idempotency-Key", "named-adjust-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"delta\":1,\"reason\":\"named location route\"}"))
                .andExpect(status().isOk());

        UUID defaultId = defaultLocation(sellerId);
        assertThat(jdbc.queryForObject(
                "SELECT initial_capacity FROM inventory_pool WHERE seller_id=? AND sku_id=? AND location_id=?",
                Integer.class, sellerId, sku, defaultId)).isEqualTo(7);
        assertThat(inventory.findLocationInventory(sellerId, locationId)).singleElement()
                .satisfies(stock -> assertThat(stock.initialCapacity()).isEqualTo(1));
    }

    @Test
    void transferReplayConservesCapacityAndRejectsInactiveDestinations() {
        UUID sellerId = sellers.createSeller().sellerId();
        String sku = createSku(sellerId, 8);
        InventoryResponse.Location north = inventory.createLocation(
                new InventoryRequest.CreateFulfillmentLocation(sellerId, "NORTH-" + UUID.randomUUID(), "North", 1));
        String transferKey = "transfer-" + UUID.randomUUID();
        UUID defaultId = defaultLocation(sellerId);
        InventoryRequest.TransferInventory request = new InventoryRequest.TransferInventory(sellerId, sku,
                defaultId, north.locationId(), 3, transferKey, "rebalance");

        InventoryResponse.Transfer first = inventory.transfer(request);
        assertThat(inventory.transfer(request)).isEqualTo(first);
        assertThatThrownBy(() -> inventory.transfer(new InventoryRequest.TransferInventory(sellerId, sku,
                request.sourceLocationId(), request.destinationLocationId(), 2, transferKey, "changed")))
                .isInstanceOf(RuntimeException.class);

        assertThat(inventory.findLocationInventory(sellerId, north.locationId())).singleElement()
                .satisfies(stock -> {
                    assertThat(stock.initialCapacity()).isEqualTo(3);
                    assertThat(stock.available()).isEqualTo(3);
                    assertThat(stock.reserved() + stock.claimed() + stock.available())
                            .isEqualTo(stock.initialCapacity());
                });
        assertThat(inventory.find(sellerId, sku).initialCapacity()).isEqualTo(8);
        assertThat(inventory.findLocationInventory(sellerId, defaultId)).singleElement()
                .satisfies(stock -> {
                    assertThat(stock.available()).isEqualTo(5);
                    assertThat(stock.initialCapacity()).isEqualTo(5);
                    assertThat(stock.available() + stock.reserved() + stock.claimed())
                            .isEqualTo(stock.initialCapacity());
                });
        assertThat(jdbc.queryForObject(
                "SELECT SUM(initial_capacity) FROM inventory_pool WHERE seller_id=? AND sku_id=?",
                Integer.class, sellerId, sku)).isEqualTo(8);
        assertThat(jdbc.queryForObject(
                "SELECT SUM(available+reserved+claimed) FROM inventory_pool WHERE seller_id=? AND sku_id=?",
                Integer.class, sellerId, sku)).isEqualTo(8);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_transfer WHERE seller_id=? AND sku_id=?",
                Integer.class, sellerId, sku)).isEqualTo(1);
        inventory.updateLocation(new InventoryRequest.UpdateFulfillmentLocation(sellerId, north.locationId(),
                north.name(), north.priority(), false));
        assertThatThrownBy(() -> inventory.transfer(new InventoryRequest.TransferInventory(sellerId, sku,
                defaultId, north.locationId(), 1, "inactive-transfer-" + UUID.randomUUID(), "inactive destination")))
                .isInstanceOf(InventoryException.class)
                .satisfies(error -> assertThat(((InventoryException) error).code())
                        .isEqualTo(InventoryException.Code.CONFLICT));
        assertThat(inventory.findLocationInventory(sellerId, defaultId)).singleElement()
                .satisfies(stock -> assertThat(stock.available()).isEqualTo(5));
        assertThat(inventory.findLocationInventory(sellerId, north.locationId())).singleElement()
                .satisfies(stock -> assertThat(stock.available()).isEqualTo(3));
    }

    @Test
    void concurrentTransferReplayMovesStockOnlyOnce() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        String sku = createSku(sellerId, 8);
        InventoryResponse.Location north = inventory.createLocation(
                new InventoryRequest.CreateFulfillmentLocation(sellerId, "CONCURRENT-" + UUID.randomUUID(), "North", 1));
        String transferKey = "concurrent-transfer-" + UUID.randomUUID();
        InventoryRequest.TransferInventory request = new InventoryRequest.TransferInventory(sellerId, sku,
                defaultLocation(sellerId), north.locationId(), 3, transferKey, "concurrent replay");
        CyclicBarrier start = new CyclicBarrier(2);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return inventory.transfer(request);
            });
            var second = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return inventory.transfer(request);
            });

            assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(second.get(20, TimeUnit.SECONDS));
        }

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM inventory_transfer WHERE seller_id=? AND sku_id=? AND idempotency_key=?",
                Integer.class, sellerId, sku, transferKey)).isEqualTo(1);
        assertThat(inventory.findLocationInventory(sellerId, defaultLocation(sellerId))).singleElement()
                .satisfies(stock -> assertThat(stock.available()).isEqualTo(5));
        assertThat(inventory.findLocationInventory(sellerId, north.locationId())).singleElement()
                .satisfies(stock -> assertThat(stock.available()).isEqualTo(3));
    }

    @Test
    void inactiveLocationIsExcludedFromFulfillmentRouting() {
        UUID sellerId = sellers.createSeller().sellerId();
        String sku = createSku(sellerId, 5);
        InventoryResponse.Location location = inventory.createLocation(new InventoryRequest.CreateFulfillmentLocation(
                sellerId, "INACTIVE-" + UUID.randomUUID(), "Inactive", 0));
        adjustments.adjust(sellerId, sku, location.locationId(), "stock-location-" + UUID.randomUUID(), 5,
                "stock location");
        inventory.updateLocation(new InventoryRequest.UpdateFulfillmentLocation(sellerId, location.locationId(),
                location.name(), location.priority(), false));

        assertThat(inventory.findFulfillmentLocation(sellerId, List.of(
                new InventoryRequest.ReserveInventoryBatch.Item(sellerId, sku, 1))))
                .contains(defaultLocation(sellerId));
    }

    private String createSku(UUID sellerId, int capacity) {
        CatalogResponse.Product product = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("location-test-" + UUID.randomUUID(), null));
        String sku = "location-sku-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(sku, 100, capacity));
        return sku;
    }

    private UUID defaultLocation(UUID sellerId) {
        return jdbc.queryForObject("SELECT location_id FROM inventory_location WHERE seller_id=? AND location_code='DEFAULT'",
                UUID.class, sellerId);
    }

    @Test
    void adjustmentReplaysAndRejectsChangedFactsWhilePreservingConservation() {
        UUID sellerId = sellers.createSeller().sellerId();
        String sku = UUID.randomUUID().toString();
        UUID productId = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("adjustment-" + UUID.randomUUID(), "description")).productId();
        products.registerSku(sellerId, productId, new ProductRequest.RegisterSellerSku(sku, 100, 4));

        inventory.reserve(new InventoryRequest.ReserveInventory(UUID.randomUUID(), null, sellerId, sku, 2));
        InventoryRequest.AdjustInventoryCapacity add = new InventoryRequest.AdjustInventoryCapacity(
                sellerId, sku, "adjust-key", 5, "restock");
        InventoryResponse.Adjustment applied = adjustments.adjust(add);
        assertThat(applied.pool().initialCapacity()).isEqualTo(9);
        assertThat(applied.pool().available()).isEqualTo(7);
        assertThat(applied.pool().reserved()).isEqualTo(2);
        assertThat(adjustments.adjust(add)).isEqualTo(applied);
        assertThatThrownBy(() -> adjustments.adjust(new InventoryRequest.AdjustInventoryCapacity(
                sellerId, sku, "adjust-key", 6, "restock")))
                .isInstanceOfSatisfying(InventoryException.class,
                        error -> assertThat(error.code()).isEqualTo(InventoryException.Code.CONFLICT));

        InventoryResponse.Adjustment reduce = adjustments.adjust(new InventoryRequest.AdjustInventoryCapacity(
                sellerId, sku, "reduce-key", -3, "correction"));
        assertThat(reduce.pool().available()).isEqualTo(4);
        assertThat(reduce.pool().reserved()).isEqualTo(2);
        assertThat(reduce.pool().claimed()).isZero();
        assertThat(reduce.pool().available() + reduce.pool().reserved() + reduce.pool().claimed())
                .isEqualTo(reduce.pool().initialCapacity());
        assertThatThrownBy(() -> adjustments.adjust(new InventoryRequest.AdjustInventoryCapacity(
                sellerId, sku, "too-large", -5, "correction")))
                .isInstanceOf(InventoryException.class);
        assertThatThrownBy(() -> adjustments.adjust(new InventoryRequest.AdjustInventoryCapacity(
                sellerId, sku, "overflow", Integer.MAX_VALUE, "overflow")))
                .isInstanceOf(RuntimeException.class);
        InventoryResponse.Pool afterFailure = inventory.find(sellerId, sku);
        assertThat(afterFailure.initialCapacity()).isEqualTo(6);
        assertThat(afterFailure.available()).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_capacity_adjustment WHERE seller_id = ? AND sku_id = ? AND idempotency_key = ?", Integer.class, sellerId, sku, "overflow")).isZero();
    }

    @Test
    void concurrentSameKeyChangesCapacityOnlyOnce() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        String sku = UUID.randomUUID().toString();
        UUID productId = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("concurrent-" + UUID.randomUUID(), "description")).productId();
        products.registerSku(sellerId, productId, new ProductRequest.RegisterSellerSku(sku, 100, 3));
        UUID defaultLocationId = jdbc.queryForObject(
                "SELECT location_id FROM inventory_location WHERE seller_id = ? AND location_code = 'DEFAULT'",
                UUID.class, sellerId);
        InventoryRequest.AdjustInventoryCapacity request = new InventoryRequest.AdjustInventoryCapacity(
                sellerId, sku, "concurrent-key", 2, "restock");
        try (var executor = Executors.newFixedThreadPool(4)) {
        List<Callable<InventoryResponse.Adjustment>> calls = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                if (i % 2 == 0) {
                    calls.add(() -> adjustments.adjust(request));
                } else {
                    calls.add(() -> adjustments.adjust(
                            sellerId, sku, defaultLocationId, "concurrent-key", 2, "restock"));
                }
            }
            for (var future : executor.invokeAll(calls)) assertThat(future.get().delta()).isEqualTo(2);
        }
        InventoryResponse.Pool pool = inventory.find(sellerId, sku);
        assertThat(pool.initialCapacity()).isEqualTo(5);
        assertThat(pool.available() + pool.reserved() + pool.claimed()).isEqualTo(pool.initialCapacity());
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM inventory_capacity_adjustment WHERE seller_id = ? AND sku_id = ? AND idempotency_key = ?",
                Integer.class, sellerId, sku, "concurrent-key")).isEqualTo(1);
    }

    @Test
    void differentKeysCannotOverdrawAvailableCapacity() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        String sku = UUID.randomUUID().toString();
        UUID productId = products.createProduct(sellerId,
                new ProductRequest.CreateProduct("different-keys-" + UUID.randomUUID(), "description")).productId();
        products.registerSku(sellerId, productId, new ProductRequest.RegisterSellerSku(sku, 100, 3));
        try (var executor = Executors.newFixedThreadPool(2)) {
            var outcomes = executor.invokeAll(List.of(
                    (Callable<Boolean>) () -> succeeds(sellerId, sku, "first-key"),
                    () -> succeeds(sellerId, sku, "second-key")));
            assertThat(outcomes.get(0).get() ^ outcomes.get(1).get()).isTrue();
        }
        InventoryResponse.Pool pool = inventory.find(sellerId, sku);
        assertThat(pool.available()).isEqualTo(1);
        assertThat(pool.initialCapacity()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_capacity_adjustment WHERE seller_id = ? AND sku_id = ?",
                Integer.class, sellerId, sku)).isEqualTo(1);
    }

    private boolean succeeds(UUID sellerId, String sku, String key) {
        try {
            adjustments.adjust(new InventoryRequest.AdjustInventoryCapacity(sellerId, sku, key, -2, "correction"));
            return true;
        } catch (InventoryException insufficient) {
            if (insufficient.code() != InventoryException.Code.INSUFFICIENT_STOCK) throw insufficient;
            return false;
        }
    }

    @Test
    void concurrentReservationsNeverOversellAndPreserveConservation() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        UUID campaignIdA = UUID.randomUUID();
        UUID campaignIdB = UUID.randomUUID();
        String sku = "sku-" + UUID.randomUUID();
        int capacity = 6;
        registerSku(sellerId, sku, capacity);

        try (var executor = Executors.newFixedThreadPool(8)) {
            List<Callable<Boolean>> attempts = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                UUID campaignId = i % 2 == 0 ? campaignIdA : campaignIdB;
                UUID orderId = UUID.randomUUID();
                attempts.add(() -> {
                    try {
                        inventory.reserve(new InventoryRequest.ReserveInventory(orderId, campaignId, sellerId, sku, 1));
                        return true;
                    } catch (InventoryException soldOut) {
                        assertThat(soldOut.code()).isEqualTo(InventoryException.Code.UNAVAILABLE);
                        return false;
                    }
                });
            }
            List<Future<Boolean>> results = executor.invokeAll(attempts);
            long accepted = 0;
            for (Future<Boolean> result : results) {
                if (result.get()) accepted++;
            }
            assertThat(accepted).isEqualTo(capacity);
        }

        InventoryResponse.Pool view = inventory.find(sellerId, sku);
        assertThat(view.available()).isZero();
        assertThat(view.reserved()).isEqualTo(capacity);
        assertThat(view.claimed()).isZero();
        assertConserved(view);
    }

    @Test
    void concurrentReverseOrderBatchesReserveAtomicallyAndConserveBothPools() throws Exception {
        UUID sellerA = sellers.createSeller().sellerId();
        UUID sellerB = sellers.createSeller().sellerId();
        String skuA = "sku-" + UUID.randomUUID();
        String skuB = "sku-" + UUID.randomUUID();
        registerSku(sellerA, skuA, 1);
        registerSku(sellerB, skuB, 1);
        UUID campaignId = UUID.randomUUID();
        UUID orderA = UUID.randomUUID();
        UUID orderB = UUID.randomUUID();
        var items = List.of(
                new InventoryRequest.ReserveInventoryBatch.Item(sellerA, skuA, 1),
                new InventoryRequest.ReserveInventoryBatch.Item(sellerB, skuB, 1));
        var reversedItems = List.of(items.get(1), items.get(0));
        CyclicBarrier start = new CyclicBarrier(2);

        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<List<InventoryResponse.Reservation>> first = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return inventory.reserveAll(new InventoryRequest.ReserveInventoryBatch(orderA, campaignId, items));
            });
            Future<List<InventoryResponse.Reservation>> second = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return inventory.reserveAll(new InventoryRequest.ReserveInventoryBatch(orderB, campaignId, reversedItems));
            });

            int successfulBatches = 0;
            int insufficientBatches = 0;
            for (Future<List<InventoryResponse.Reservation>> result : List.of(first, second)) {
                try {
                    assertThat(result.get(20, TimeUnit.SECONDS)).hasSize(2);
                    successfulBatches++;
                } catch (ExecutionException failure) {
                    assertThat(failure.getCause()).isInstanceOf(InventoryException.class);
                    assertThat(((InventoryException) failure.getCause()).code())
                            .isEqualTo(InventoryException.Code.INSUFFICIENT_STOCK);
                    insufficientBatches++;
                }
            }
            assertThat(successfulBatches).isEqualTo(1);
            assertThat(insufficientBatches).isEqualTo(1);
        }

        List<InventoryResponse.Reservation> reservationsA = inventory.findReservations(orderA);
        List<InventoryResponse.Reservation> reservationsB = inventory.findReservations(orderB);
        assertThat(List.of(reservationsA.size(), reservationsB.size())).containsExactlyInAnyOrder(0, 2);
        List<InventoryResponse.Reservation> winner = reservationsA.isEmpty() ? reservationsB : reservationsA;
        assertThat(winner).allSatisfy(reservation ->
                assertThat(reservation.status()).isEqualTo(ReservationStatus.RESERVED));

        for (InventoryResponse.Pool pool : List.of(inventory.find(sellerA, skuA), inventory.find(sellerB, skuB))) {
            assertThat(pool.available()).isZero();
            assertThat(pool.reserved()).isEqualTo(1);
            assertThat(pool.claimed()).isZero();
            assertConserved(pool);
        }
    }

    @Test
    void concurrentClaimAndReleaseMaintainConservationAndAreIdempotent() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        UUID campaignIdA = UUID.randomUUID();
        UUID campaignIdB = UUID.randomUUID();
        String sku = "sku-" + UUID.randomUUID();
        registerSku(sellerId, sku, 2);
        UUID claimOrder = UUID.randomUUID();
        UUID releaseOrder = UUID.randomUUID();
        assertThat(inventory.reserve(new InventoryRequest.ReserveInventory(claimOrder, campaignIdA, sellerId, sku, 1)).status())
                .isEqualTo(ReservationStatus.RESERVED);
        inventory.reserve(new InventoryRequest.ReserveInventory(claimOrder, campaignIdA, sellerId, sku, 1));
        inventory.reserve(new InventoryRequest.ReserveInventory(releaseOrder, campaignIdB, sellerId, sku, 1));

        try (var executor = Executors.newFixedThreadPool(8)) {
            List<Callable<InventoryResponse.Reservation>> transitions = List.of(
                    () -> inventory.claim(claimOrder),
                    () -> inventory.claim(claimOrder),
                    () -> inventory.release(releaseOrder),
                    () -> inventory.release(releaseOrder));
            for (Future<InventoryResponse.Reservation> result : executor.invokeAll(transitions)) {
                result.get();
            }
        }

        assertThat(inventory.claim(claimOrder).status()).isEqualTo(ReservationStatus.CLAIMED);
        assertThat(inventory.release(releaseOrder).status()).isEqualTo(ReservationStatus.RELEASED);
        InventoryResponse.Pool view = inventory.find(sellerId, sku);
        assertThat(view.available()).isEqualTo(1);
        assertThat(view.reserved()).isZero();
        assertThat(view.claimed()).isEqualTo(1);
        assertConserved(view);
        assertThatThrownBy(() -> inventory.claim(releaseOrder))
                .isInstanceOfSatisfying(InventoryException.class, exception ->
                        assertThat(exception.code()).isEqualTo(InventoryException.Code.CONFLICT));
        assertThatThrownBy(() -> inventory.release(claimOrder))
                .isInstanceOfSatisfying(InventoryException.class, exception ->
                        assertThat(exception.code()).isEqualTo(InventoryException.Code.CONFLICT));
    }

    private void registerSku(UUID sellerId, String skuId, int initialStock) {
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("product-" + skuId, null));
        products.registerSku(sellerId, product.productId(),
                new ProductRequest.RegisterSellerSku(skuId, 1, initialStock));
    }

    private static void assertConserved(InventoryResponse.Pool view) {
        assertThat(view.available() + view.reserved() + view.claimed()).isEqualTo(view.initialCapacity());
    }
}
