package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HealthTest extends GatewayTestBase {

    @Test
    void allUpstreamsUp() throws Exception {
        var r = httpGet("/health");
        assertEquals(200, r.statusCode());
        JsonNode b = json(r);
        assertEquals("UP", b.path("status").asText());
        assertEquals("UP", b.path("upstreams").path("unitycatalog").asText());
        assertEquals("UP", b.path("upstreams").path("lakekeeper").asText());
    }

    @Test
    void federatedSourceDown() throws Exception {
        lk.stop();
        var r = httpGet("/health");
        JsonNode b = json(r);
        assertEquals(200, r.statusCode());
        assertEquals("DEGRADED", b.path("status").asText());
        assertEquals("UP", b.path("upstreams").path("unitycatalog").asText());
        assertEquals("DOWN", b.path("upstreams").path("lakekeeper").asText());
    }
}
