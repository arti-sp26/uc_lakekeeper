package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.iceberg.BaseTable;
import org.apache.iceberg.Table;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.rest.RESTCatalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.containers.wait.strategy.Wait;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Contract tests against the pinned upstream images (Lakekeeper + Postgres + MinIO, Unity Catalog).
 * Run with {@code mvn verify -Dcontract=true}; needs Docker.
 */
@EnabledIfSystemProperty(named = "contract", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ContractIT {
    static final String LAKEKEEPER_IMAGE = "quay.io/lakekeeper/catalog:v0.15.3";
    static final String UC_IMAGE = "unitycatalog/unitycatalog:v0.8.0";
    static final String MINIO_IMAGE = "pgsty/minio:RELEASE.2026-08-04T00-00-00Z";
    static final Map<String, String> LK_ENV = Map.of(
            "LAKEKEEPER__PG_ENCRYPTION_KEY", "contract-test-key",
            "LAKEKEEPER__PG_DATABASE_URL_READ", "postgresql://postgres:postgres@pg:5432/postgres",
            "LAKEKEEPER__PG_DATABASE_URL_WRITE", "postgresql://postgres:postgres@pg:5432/postgres",
            "LAKEKEEPER__BASE_URI", "http://lakekeeper:8181");

    final Network network = Network.newNetwork();
    final HttpClient http = HttpClient.newHttpClient();
    GenericContainer<?> postgres;
    GenericContainer<?> minio;
    GenericContainer<?> lakekeeper;
    GenericContainer<?> unity;
    GatewayServer gateway;
    String lkUrl;
    String lkRoot;

    @BeforeAll
    void startStack() throws Exception {
        postgres = new GenericContainer<>("postgres:17").withNetwork(network).withNetworkAliases("pg")
                .withEnv("POSTGRES_PASSWORD", "postgres").withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        minio = new GenericContainer<>(MINIO_IMAGE).withNetwork(network).withNetworkAliases("minio")
                .withEnv("MINIO_ROOT_USER", "minio-admin").withEnv("MINIO_ROOT_PASSWORD", "minio-password")
                .withCommand("server", "/data").withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000));
        unity = new GenericContainer<>(UC_IMAGE).withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/api/2.1/unity-catalog/catalogs").forPort(8080)
                        .withStartupTimeout(Duration.ofMinutes(3)));
        postgres.start();
        minio.start();
        unity.start();
        minio.execInContainer("sh", "-c",
                "mc alias set local http://localhost:9000 minio-admin minio-password && mc mb --ignore-existing local/lakehouse");

        try (GenericContainer<?> migrate = new GenericContainer<>(LAKEKEEPER_IMAGE).withNetwork(network)
                .withEnv(LK_ENV).withCommand("migrate")
                .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(2)))) {
            migrate.start();
        }
        lakekeeper = new GenericContainer<>(LAKEKEEPER_IMAGE).withNetwork(network).withNetworkAliases("lakekeeper")
                .withEnv(LK_ENV).withCommand("serve").withExposedPorts(8181)
                .waitingFor(Wait.forHttp("/health").forPort(8181).withStartupTimeout(Duration.ofMinutes(2)));
        lakekeeper.start();
        lkUrl = "http://" + lakekeeper.getHost() + ":" + lakekeeper.getMappedPort(8181);

        post(lkUrl + "/management/v1/bootstrap", "{\"accept-terms-of-use\": true}");
        post(lkUrl + "/management/v1/warehouse", """
                {"warehouse-name":"demo","project-id":"00000000-0000-0000-0000-000000000000",
                 "storage-profile":{"type":"s3","bucket":"lakehouse","key-prefix":"demo","endpoint":"http://minio:9000",
                   "region":"local-01","path-style-access":true,"flavor":"s3-compat","sts-enabled":false,
                   "remote-signing-enabled":false},
                 "storage-credential":{"type":"s3","credential-type":"access-key",
                   "access-key-id":"minio-admin","secret-access-key":"minio-password"}}""");

        // Create sales.orders directly in Lakekeeper over raw HTTP (Lakekeeper writes the metadata
        // file to MinIO). A RESTCatalog client would follow Lakekeeper's `uri` override to the
        // in-network host name, which is exactly what the gateway strips for its clients.
        lkRoot = lkUrl + "/catalog/v1/" + lkPrefix();
        post(lkRoot + "/namespaces", "{\"namespace\":[\"sales\"]}");
        post(lkRoot + "/namespaces/sales/tables", """
                {"name":"orders","schema":{"type":"struct","schema-id":0,"fields":[
                  {"id":1,"name":"order_id","required":true,"type":"long"},
                  {"id":2,"name":"country","required":false,"type":"string"}]}}""");

        GatewayConfig cfg = new GatewayConfig(0,
                "http://" + unity.getHost() + ":" + unity.getMappedPort(8080), Duration.ofSeconds(10),
                List.of(new GatewayConfig.FederatedCatalog("lakekeeper", "lakekeeper", lkUrl, "demo")));
        gateway = new GatewayServer(cfg).start(0);
    }

    @AfterAll
    void stopStack() {
        if (gateway != null) gateway.stop();
        for (GenericContainer<?> c : new GenericContainer<?>[]{lakekeeper, unity, minio, postgres}) {
            if (c != null) c.stop();
        }
        network.close();
    }

    /** 5.6: loading through the gateway yields the same metadata location as loading from Lakekeeper. */
    @Test
    void loadTableThroughGatewayMatchesDirect() throws Exception {
        String direct = getJson(lkRoot + "/namespaces/sales/tables/orders").path("metadata-location").asText();
        assertFalse(direct.isEmpty());
        try (RESTCatalog viaGateway = restCatalog(gatewayUrl() + "/iceberg", "lakekeeper")) {
            assertEquals(List.of(Namespace.of("sales")), viaGateway.listNamespaces());
            Table t = viaGateway.loadTable(TableIdentifier.of("sales", "orders"));
            assertEquals(direct, ((BaseTable) t).operations().current().metadataFileLocation());
            assertEquals(2, t.schema().columns().size());

            RuntimeException denied = assertThrows(RuntimeException.class, () ->
                    viaGateway.createTable(TableIdentifier.of("sales", "other"), t.schema()));
            assertTrue(denied.getMessage().contains("read-only"), denied.getMessage());
        }
        // A client that ignores the advertised endpoints still gets 405 from the gateway.
        HttpResponse<String> raw = http.send(HttpRequest.newBuilder(
                        URI.create(gatewayUrl() + "/iceberg/v1/fed/lakekeeper/namespaces/sales/tables"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"other\"}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, raw.statusCode());
        assertTrue(raw.body().contains("read-only"), raw.body());
        assertEquals(404, getStatus(lkRoot + "/namespaces/sales/tables/other"), "nothing was created in Lakekeeper");
    }

    private int getStatus(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** 6.7: the merged UC catalog list holds the UC-native and the federated catalog. */
    @Test
    void mergedCatalogListAgainstRealUnityCatalog() throws Exception {
        JsonNode body = Json.parse(http.send(HttpRequest.newBuilder(
                URI.create(gatewayUrl() + "/api/2.1/unity-catalog/catalogs")).build(),
                HttpResponse.BodyHandlers.ofByteArray()).body());
        List<String> names = new ArrayList<>();
        body.path("catalogs").forEach(c -> names.add(c.path("name").asText()));
        assertTrue(names.contains("unity"), names.toString());
        assertTrue(names.contains("lakekeeper"), names.toString());

        JsonNode table = Json.parse(http.send(HttpRequest.newBuilder(
                URI.create(gatewayUrl() + "/api/2.1/unity-catalog/tables/lakekeeper.sales.orders")).build(),
                HttpResponse.BodyHandlers.ofByteArray()).body());
        assertEquals("ICEBERG", table.path("data_source_format").asText());
        assertEquals(2, table.path("columns").size());
    }

    private String gatewayUrl() {
        return "http://localhost:" + gateway.port();
    }

    private static RESTCatalog restCatalog(String uri, String warehouse) {
        RESTCatalog c = new RESTCatalog();
        c.initialize("contract", Map.of(
                "uri", uri,
                "warehouse", warehouse,
                "io-impl", "org.apache.iceberg.inmemory.InMemoryFileIO"));
        return c;
    }

    private String lkPrefix() throws Exception {
        JsonNode cfg = getJson(lkUrl + "/catalog/v1/config?warehouse=demo");
        return cfg.path("overrides").path("prefix").asText(cfg.path("defaults").path("prefix").asText());
    }

    private JsonNode getJson(String url) throws Exception {
        return Json.parse(http.send(HttpRequest.newBuilder(URI.create(url)).build(),
                HttpResponse.BodyHandlers.ofByteArray()).body());
    }

    private void post(String url, String body) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(r.statusCode() < 300, url + " -> " + r.statusCode() + " " + r.body());
    }
}
