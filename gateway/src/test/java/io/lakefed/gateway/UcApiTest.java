package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

class UcApiTest extends GatewayTestBase {
    static final String API = "/api/2.1/unity-catalog";

    // ----------------------------------------------------- 6.1 passthrough

    @Test
    void createUcNativeSchemaIsForwarded() throws Exception {
        uc.stubFor(post(urlPathEqualTo(API + "/schemas")).willReturn(okJson(
                "{\"name\":\"s1\",\"catalog_name\":\"unity\",\"full_name\":\"unity.s1\"}")));
        var r = send("POST", API + "/schemas", "{\"name\":\"s1\",\"catalog_name\":\"unity\"}", Map.of());
        assertEquals(200, r.statusCode());
        assertEquals("unity.s1", json(r).path("full_name").asText());
        uc.verify(postRequestedFor(urlPathEqualTo(API + "/schemas"))
                .withRequestBody(equalToJson("{\"name\":\"s1\",\"catalog_name\":\"unity\"}")));
    }

    // -------------------------------------------------------- 6.2 catalogs

    @Test
    void listCatalogsMergesFederated() throws Exception {
        var r = httpGet(API + "/catalogs");
        assertEquals(200, r.statusCode());
        List<String> names = names(json(r).path("catalogs"));
        assertEquals(List.of("unity", "lakekeeper"), names);
        JsonNode fed = json(r).path("catalogs").get(1);
        assertEquals("lakekeeper", fed.path("properties").path("federation.source").asText());
        assertEquals("demo", fed.path("properties").path("federation.warehouse").asText());
    }

    @Test
    void getFederatedCatalog() throws Exception {
        var r = httpGet(API + "/catalogs/lakekeeper");
        assertEquals(200, r.statusCode());
        assertEquals("lakekeeper", json(r).path("name").asText());
        assertEquals("lakekeeper", json(r).path("properties").path("federation.source").asText());
    }

    @Test
    void ucCatalogWinsOnCollision() throws Exception {
        uc.stubFor(get(urlPathEqualTo(API + "/catalogs/lakekeeper")).willReturn(okJson(
                "{\"name\":\"lakekeeper\",\"comment\":\"native\",\"properties\":{}}")));
        uc.stubFor(get(urlPathEqualTo(API + "/catalogs")).willReturn(okJson(
                "{\"catalogs\":[{\"name\":\"lakekeeper\",\"comment\":\"native\",\"properties\":{}}],\"next_page_token\":null}")));
        var one = httpGet(API + "/catalogs/lakekeeper");
        assertEquals("native", json(one).path("comment").asText());
        var all = httpGet(API + "/catalogs");
        assertEquals(List.of("lakekeeper"), names(json(all).path("catalogs")));
        assertTrue(all.headers().firstValue(UcApiHandler.WARNING_HEADER).orElse("").contains("collision:lakekeeper"));
    }

    @Test
    void unreachableFederatedSourceIsOmitted() throws Exception {
        lk.stop();
        var r = httpGet(API + "/catalogs");
        assertEquals(200, r.statusCode());
        assertEquals(List.of("unity"), names(json(r).path("catalogs")));
        assertTrue(r.headers().firstValue(UcApiHandler.WARNING_HEADER).orElse("").contains("unreachable:lakekeeper"));
    }

    @Test
    void federatedCatalogsOnlyOnLastUcPage() throws Exception {
        uc.stubFor(get(urlPathEqualTo(API + "/catalogs")).withQueryParam("page_token", absent()).willReturn(okJson(
                "{\"catalogs\":[{\"name\":\"unity\"}],\"next_page_token\":\"p2\"}")));
        uc.stubFor(get(urlPathEqualTo(API + "/catalogs")).withQueryParam("page_token", equalTo("p2")).willReturn(okJson(
                "{\"catalogs\":[{\"name\":\"other\"}],\"next_page_token\":null}")));
        assertEquals(List.of("unity"), names(json(httpGet(API + "/catalogs")).path("catalogs")));
        assertEquals(List.of("other", "lakekeeper"), names(json(httpGet(API + "/catalogs?page_token=p2")).path("catalogs")));
    }

    // --------------------------------------------------------- 6.3 schemas

    @Test
    void listSchemasIncludesFlattenedNested() throws Exception {
        var r = httpGet(API + "/schemas?catalog_name=lakekeeper");
        assertEquals(200, r.statusCode());
        JsonNode schemas = json(r).path("schemas");
        assertEquals(List.of("sales", "sales__eu"), names(schemas));
        assertEquals("lakekeeper.sales", schemas.get(0).path("full_name").asText());
        assertEquals("lakekeeper", schemas.get(0).path("catalog_name").asText());
    }

    @Test
    void getSchema() throws Exception {
        var r = httpGet(API + "/schemas/lakekeeper.sales");
        assertEquals(200, r.statusCode());
        assertEquals("lakekeeper.sales", json(r).path("full_name").asText());
        assertEquals("spark", json(r).path("properties").path("owner").asText());
    }

    @Test
    void ucNativeSchemasPassThrough() throws Exception {
        uc.stubFor(get(urlPathEqualTo(API + "/schemas")).withQueryParam("catalog_name", equalTo("unity"))
                .willReturn(okJson("{\"schemas\":[{\"name\":\"default\"}],\"next_page_token\":null}")));
        assertEquals(List.of("default"), names(json(httpGet(API + "/schemas?catalog_name=unity")).path("schemas")));
    }

    // ---------------------------------------------------------- 6.4 tables

    @Test
    void listTables() throws Exception {
        var r = httpGet(API + "/tables?catalog_name=lakekeeper&schema_name=sales");
        assertEquals(200, r.statusCode());
        JsonNode t = json(r).path("tables").get(0);
        assertEquals("orders", t.path("name").asText());
        assertEquals("ICEBERG", t.path("data_source_format").asText());
        assertEquals("EXTERNAL", t.path("table_type").asText());
        assertTrue(t.path("storage_location").asText().startsWith("s3://"));
    }

    @Test
    void getTableWithColumns() throws Exception {
        var r = httpGet(API + "/tables/lakekeeper.sales.orders");
        assertEquals(200, r.statusCode());
        JsonNode t = json(r);
        assertEquals("lakekeeper", t.path("catalog_name").asText());
        assertEquals("sales", t.path("schema_name").asText());
        JsonNode cols = t.path("columns");
        assertEquals(List.of("order_id", "customer", "amount", "order_ts", "country"), names(cols));
        assertEquals("LONG", cols.get(0).path("type_name").asText());
        assertFalse(cols.get(0).path("nullable").asBoolean());
        assertEquals("DECIMAL", cols.get(2).path("type_name").asText());
        assertEquals(10, cols.get(2).path("type_precision").asInt());
        assertEquals(2, cols.get(2).path("type_scale").asInt());
        assertEquals("TIMESTAMP", cols.get(3).path("type_name").asText());
        assertEquals(4, cols.get(4).path("position").asInt());
        assertEquals(0, cols.get(4).path("partition_index").asInt());
        assertEquals("s3://lakehouse/demo/t/metadata/00001.metadata.json",
                t.path("properties").path("metadata_location").asText());
    }

    @Test
    void missingTable() throws Exception {
        var r = httpGet(API + "/tables/lakekeeper.sales.nope");
        assertEquals(404, r.statusCode());
        assertEquals("TABLE_NOT_FOUND", json(r).path("error_code").asText());
    }

    // ---------------------------------------------------------- 6.5 paging

    @Test
    void pagedTables() throws Exception {
        lk.stubFor(get(urlPathEqualTo(LK_ROOT + "/namespaces/sales/tables")).willReturn(okJson("""
                {"identifiers":[{"namespace":["sales"],"name":"a"},{"namespace":["sales"],"name":"b"},
                                {"namespace":["sales"],"name":"c"}]}""")));
        for (String t : List.of("a", "b", "c")) {
            lk.stubFor(get(urlPathEqualTo(LK_ROOT + "/namespaces/sales/tables/" + t)).willReturn(okJson(loadTableJson(t))));
        }
        JsonNode first = json(httpGet(API + "/tables?catalog_name=lakekeeper&schema_name=sales&max_results=2"));
        assertEquals(List.of("a", "b"), names(first.path("tables")));
        String token = first.path("next_page_token").asText();
        assertFalse(token.isEmpty());
        JsonNode second = json(httpGet(API + "/tables?catalog_name=lakekeeper&schema_name=sales&max_results=2&page_token=" + token));
        assertEquals(List.of("c"), names(second.path("tables")));
        assertTrue(second.path("next_page_token").isNull());
    }

    // ------------------------------------------------------- 6.6 read-only

    @Test
    void mutationsOnFederatedObjectsAreDenied() throws Exception {
        String[][] calls = {
                {"POST", API + "/schemas", "{\"name\":\"x\",\"catalog_name\":\"lakekeeper\"}"},
                {"POST", API + "/tables", "{\"name\":\"t\",\"catalog_name\":\"lakekeeper\",\"schema_name\":\"sales\"}"},
                {"DELETE", API + "/tables/lakekeeper.sales.orders", null},
                {"DELETE", API + "/schemas/lakekeeper.sales", null},
                {"PATCH", API + "/catalogs/lakekeeper", "{\"comment\":\"x\"}"},
                {"POST", API + "/catalogs", "{\"name\":\"lakekeeper\"}"},
        };
        for (String[] c : calls) {
            var r = send(c[0], c[1], c[2], Map.of());
            assertEquals(403, r.statusCode(), c[0] + " " + c[1]);
            assertEquals("PERMISSION_DENIED", json(r).path("error_code").asText());
        }
        uc.verify(0, postRequestedFor(anyUrl()));
        uc.verify(0, deleteRequestedFor(anyUrl()));
        uc.verify(0, patchRequestedFor(anyUrl()));
        lk.verify(0, postRequestedFor(anyUrl()));
        lk.verify(0, deleteRequestedFor(anyUrl()));
    }

    static List<String> names(JsonNode arr) {
        List<String> out = new ArrayList<>();
        arr.forEach(n -> out.add(n.path("name").asText()));
        return out;
    }
}
