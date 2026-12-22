package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

class IcebergRestTest extends GatewayTestBase {

    // ---------------------------------------------------------- 5.1 config

    @Test
    void configForFederatedCatalog() throws Exception {
        var r = httpGet("/iceberg/v1/config?warehouse=lakekeeper");
        assertEquals(200, r.statusCode());
        JsonNode b = json(r);
        assertEquals("fed/lakekeeper", b.path("overrides").path("prefix").asText());
        assertFalse(b.path("defaults").has("prefix"));
        assertFalse(b.path("overrides").has("uri"), "Lakekeeper's uri override must not leak");
        String endpoints = b.path("endpoints").toString();
        assertTrue(endpoints.contains("GET /v1/{prefix}/namespaces"));
        // Mutations stay advertised so clients reach the gateway and get the read-only 405.
        assertTrue(endpoints.contains("POST /v1/{prefix}/namespaces\""));
        assertFalse(r.body().contains(lk.baseUrl()));
    }

    @Test
    void configForUcCatalog() throws Exception {
        var r = httpGet("/iceberg/v1/config?warehouse=unity");
        assertEquals(200, r.statusCode());
        assertEquals("uc/catalogs/unity", json(r).path("overrides").path("prefix").asText());
    }

    @Test
    void configForUnknownWarehouse() throws Exception {
        var r = httpGet("/iceberg/v1/config?warehouse=nope");
        assertEquals(404, r.statusCode());
        assertEquals("NoSuchNamespaceException", json(r).path("error").path("type").asText());
    }

    // ----------------------------------------------------- 5.2 passthrough

    @Test
    void loadFederatedTable() throws Exception {
        httpGet("/iceberg/v1/config?warehouse=lakekeeper");
        var r = httpGet("/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders");
        assertEquals(200, r.statusCode());
        JsonNode b = json(r);
        assertEquals("s3://lakehouse/demo/t/metadata/00001.metadata.json", b.path("metadata-location").asText());
        assertEquals("s3://lakehouse/demo/orders", b.path("metadata").path("location").asText());
    }

    @Test
    void listFederatedNamespacesWithoutPriorConfigCall() throws Exception {
        var r = httpGet("/iceberg/v1/fed/lakekeeper/namespaces");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("sales"));
    }

    @Test
    void missingFederatedTablePassesThrough404() throws Exception {
        var r = httpGet("/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/nope");
        assertEquals(404, r.statusCode());
        assertEquals("NoSuchTableException", json(r).path("error").path("type").asText());
    }

    @Test
    void unknownFederatedCatalog() throws Exception {
        var r = httpGet("/iceberg/v1/fed/other/namespaces");
        assertEquals(404, r.statusCode());
    }

    @Test
    void ucNativePassthrough() throws Exception {
        var r = httpGet("/iceberg/v1/uc/catalogs/unity/namespaces");
        assertEquals(200, r.statusCode());
        assertEquals("[[\"default\"]]", json(r).path("namespaces").toString());
        uc.verify(getRequestedFor(urlPathEqualTo("/api/2.1/unity-catalog/iceberg/v1/catalogs/unity/namespaces")));
    }

    @Test
    void accessDelegationHeaderIsNotForwarded() throws Exception {
        send("GET", "/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders", null,
                Map.of("X-Iceberg-Access-Delegation", "vended-credentials"));
        lk.verify(getRequestedFor(urlPathEqualTo(LK_ROOT + "/namespaces/sales/tables/orders"))
                .withoutHeader("X-Iceberg-Access-Delegation"));
    }

    // ------------------------------------------------------- 5.3 read-only

    @Test
    void mutationsAreRejectedWithoutUpstreamCalls() throws Exception {
        String[][] calls = {
                {"POST", "/iceberg/v1/fed/lakekeeper/namespaces", "{\"namespace\":[\"x\"]}"},
                {"POST", "/iceberg/v1/fed/lakekeeper/namespaces/sales/tables", "{\"name\":\"t\"}"},
                {"POST", "/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders", "{\"updates\":[]}"},
                {"DELETE", "/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders", null},
                {"DELETE", "/iceberg/v1/fed/lakekeeper/namespaces/sales", null},
                {"POST", "/iceberg/v1/fed/lakekeeper/tables/rename", "{}"},
                {"POST", "/iceberg/v1/fed/lakekeeper/transactions/commit", "{}"},
                {"POST", "/iceberg/v1/fed/lakekeeper/namespaces/sales/register", "{}"},
                {"POST", "/iceberg/v1/fed/lakekeeper/namespaces/sales/properties", "{}"},
        };
        for (String[] c : calls) {
            var r = send(c[0], c[1], c[2], Map.of());
            assertEquals(405, r.statusCode(), c[0] + " " + c[1]);
            assertEquals("NotAllowedException", json(r).path("error").path("type").asText());
            assertTrue(json(r).path("error").path("message").asText().contains("lakekeeper"));
        }
        lk.verify(0, postRequestedFor(anyUrl()));
        lk.verify(0, deleteRequestedFor(anyUrl()));
    }

    @Test
    void metricsReportIsAccepted() throws Exception {
        var r = send("POST", "/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders/metrics",
                "{\"report-type\":\"scan-report\"}", Map.of());
        assertTrue(r.statusCode() >= 200 && r.statusCode() < 300, "status " + r.statusCode());
        lk.verify(postRequestedFor(urlPathEqualTo(LK_ROOT + "/namespaces/sales/tables/orders/metrics")));
    }

    // -------------------------------------------------------- 5.4 sanitise

    @Test
    void loadTableResponseIsClean() throws Exception {
        var r = send("GET", "/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders", null,
                Map.of("X-Iceberg-Access-Delegation", "vended-credentials"));
        String body = r.body();
        assertFalse(body.contains(lk.baseUrl()), "no Lakekeeper URL");
        assertFalse(body.contains("s3.access-key-id"));
        assertFalse(body.contains("s3.secret-access-key"));
        assertFalse(body.contains("s3.session-token"));
        assertFalse(body.contains("remote-signing-enabled"));
        assertFalse(body.contains("storage-credentials"));
        JsonNode cfg = json(r).path("config");
        assertEquals("http://minio:9000", cfg.path("s3.endpoint").asText(), "harmless settings are kept");
    }

    @Test
    void credentialsEndpointVendsNothing() throws Exception {
        var r = httpGet("/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders/credentials");
        assertEquals(200, r.statusCode());
        assertEquals(0, json(r).path("storage-credentials").size());
        lk.verify(0, getRequestedFor(urlPathMatching(".*/credentials")));
    }

    // ---------------------------------------------------------- 5.5 errors

    @Test
    void lakekeeperDownGives503NamingCatalog() throws Exception {
        lk.stop();
        var r = httpGet("/iceberg/v1/fed/lakekeeper/namespaces/sales/tables/orders");
        assertEquals(503, r.statusCode());
        assertEquals("ServiceUnavailableException", json(r).path("error").path("type").asText());
        assertTrue(json(r).path("error").path("message").asText().contains("lakekeeper"));

        var cfg = httpGet("/iceberg/v1/config?warehouse=lakekeeper");
        assertEquals(503, cfg.statusCode());
    }

    @Test
    void ucNativeUnaffectedWhenLakekeeperDown() throws Exception {
        lk.stop();
        var r = httpGet("/iceberg/v1/uc/catalogs/unity/namespaces");
        assertEquals(200, r.statusCode());
        assertEquals("[[\"default\"]]", json(r).path("namespaces").toString());
    }
}
