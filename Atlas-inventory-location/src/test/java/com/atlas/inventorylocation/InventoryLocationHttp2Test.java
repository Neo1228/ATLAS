package com.atlas.inventorylocation;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.UUID;
import org.apache.coyote.http2.Http2Protocol;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InventoryLocationHttp2Test {
    private static final UUID FULFILLMENT_LOCATION_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID SELLER_ID = UUID.fromString("00000000-0000-0000-0000-000000000010");
    private static final String SERVICE_TOKEN = "integration-test-inventory-service-token-32bytes";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6")
            .withDatabaseName("atlas_inventory")
            .withUsername("atlas_inventory")
            .withPassword("atlas_inventory_test");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("inventory.fulfillment-location-id", FULFILLMENT_LOCATION_ID::toString);
        properties.add("inventory.service-token", () -> SERVICE_TOKEN);
        properties.add("inventory.expiry.worker-enabled", () -> "false");
    }

    @LocalServerPort
    int port;

    @Autowired
    ServletWebServerApplicationContext context;

    @Test
    void cleartextHttp2IsEnabledByDefault() throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_2);
    }

    @Test
    void cleartextHttp2CarriesJsonPostBodyAndServiceToken() throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();
        String body = "{\"sellerId\":\"" + SELLER_ID + "\",\"initialCapacity\":5}";
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/internal/v1/fulfillment-locations/" + FULFILLMENT_LOCATION_ID
                        + "/stock/" + SELLER_ID + "/sku-a"))
                .header("X-Atlas-Service-Token", SERVICE_TOKEN)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_2);
        assertThat(response.body()).contains("\"available\":5");
    }

    @Test
    void cleartextHttp2CarriesLargePostBodyOnColdConnection() throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();
        String body = "{\"sellerId\":\"" + SELLER_ID + "\",\"initialCapacity\":5,\"padding\":\""
                + "x".repeat(6000) + "\"}";
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/internal/v1/fulfillment-locations/" + FULFILLMENT_LOCATION_ID
                        + "/stock/" + SELLER_ID + "/sku-large"))
                .header("X-Atlas-Service-Token", SERVICE_TOKEN)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_2);
    }

    @Test
    void connectorUsesConfiguredHttp2BodyAndStreamLimits() {
        TomcatWebServer webServer = (TomcatWebServer) context.getWebServer();
        var connector = webServer.getTomcat().getConnector();
        assertThat(connector.getMaxSavePostSize()).isEqualTo(2_097_152);
        Http2Protocol protocol = Arrays.stream(connector.findUpgradeProtocols())
                .filter(Http2Protocol.class::isInstance)
                .map(Http2Protocol.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(protocol.getMaxConcurrentStreamExecution()).isEqualTo(40);
    }
}
