package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/** Starts WireMock stand-ins for Unity Catalog and Lakekeeper plus the gateway on a random port. */
abstract class GatewayTestBase {
    static final String LK_PREFIX = "wh-1";
    static final String LK_ROOT = "/catalog/v1/" + LK_PREFIX;

    WireMockServer uc;
    WireMockServer lk;
    GatewayServer gateway;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void startAll() {
        uc = new WireMockServer(options().dynamicPort());
        lk = new WireMockServer(options().dynamicPort());
        uc.start();
        lk.start();
        stubDefaults();
        GatewayConfig cfg = new GatewayConfig(0, uc.baseUrl(), Duration.ofSeconds(2), List.of(
                new GatewayConfig.FederatedCatalog("lakekeeper", "lakekeeper", lk.baseUrl(), "demo")));
        gateway = new GatewayServer(cfg).start(0);
    }

    @AfterEach
    void stopAll() {
        if (gateway != null) gateway.stop();
        if (uc != null) uc.stop();
        if (lk != null) lk.stop();
    }

    void stubDefaults() {
        // Unity Catalog
        uc.stubFor(get(urlPathEqualTo("/api/2.1/unity-catalog/catalogs")).willReturn(okJson("""
                {"catalogs":[{"name":"unity","comment":"Main catalog","properties":{}}],"next_page_token":null}""")));
        uc.stubFor(get(urlPathEqualTo("/api/2.1/unity-catalog/catalogs/unity")).willReturn(okJson("""
                {"name":"unity","comment":"Main catalog","properties":{}}""")));
        uc.stubFor(get(urlPathMatching("/api/2.1/unity-catalog/catalogs/lakekeeper")).willReturn(
                aResponse().withStatus(404).withHeader("Content-Type", "application/json")
                        .withBody("{\"error_code\":\"CATALOG_NOT_FOUND\",\"message\":\"Catalog not found: lakekeeper\"}")));
        uc.stubFor(get(urlPathEqualTo("/api/2.1/unity-catalog/iceberg/v1/config"))
                .withQueryParam("warehouse", equalTo("unity"))
                .willReturn(okJson("{\"defaults\":{},\"overrides\":{\"prefix\":\"catalogs/unity\"},\"endpoints\":[]}")));
        uc.stubFor(get(urlPathEqualTo("/api/2.1/unity-catalog/iceberg/v1/config"))
                .withQueryParam("warehouse", equalTo("nope"))
                .willReturn(aResponse().withStatus(404).withHeader("Content-Type", "application/json").withBody(
                        "{\"error\":{\"message\":\"Catalog not found: nope\",\"type\":\"NoSuchNamespaceException\",\"code\":404}}")));
        uc.stubFor(get(urlPathEqualTo("/api/2.1/unity-catalog/iceberg/v1/catalogs/unity/namespaces"))
                .willReturn(okJson("{\"namespaces\":[[\"default\"]],\"next-page-token\":null}")));

        // Lakekeeper
        lk.stubFor(get(urlPathEqualTo("/health")).willReturn(okJson("{\"status\":\"ok\"}")));
        lk.stubFor(get(urlPathEqualTo("/catalog/v1/config")).withQueryParam("warehouse", equalTo("demo"))
                .willReturn(okJson("""
                        {"overrides":{"uri":"%s/catalog"},
                         "defaults":{"prefix":"%s","rest-page-size":"100"},
                         "endpoints":["GET /v1/config","GET /v1/{prefix}/namespaces","POST /v1/{prefix}/namespaces",
                                      "GET /v1/{prefix}/namespaces/{namespace}/tables/{table}",
                                      "GET /v1/{prefix}/namespaces/{namespace}/tables/{table}/credentials",
                                      "POST /v1/{prefix}/namespaces/{namespace}/tables/{table}/metrics",
                                      "POST /v1/{prefix}/transactions/commit"]}"""
                        .formatted(lk.baseUrl(), LK_PREFIX))));
        lk.stubFor(get(urlPathEqualTo(LK_ROOT + "/namespaces")).withQueryParam("parent", absent())
                .willReturn(okJson("{\"namespaces\":[[\"sales\"]]}")));
        lk.stubFor(get(urlPathEqualTo(LK_ROOT + "/namespaces")).withQueryParam("parent", equalTo("sales"))
                .willReturn(okJson("{\"namespaces\":[[\"sales\",\"eu\"]]}")));
        lk.stubFor(get(urlPathEqualTo(LK_ROOT + "/namespaces")).withQueryParam("parent", equalTo("sales\u001feu"))
                .willReturn(okJson("{\"namespaces\":[]}")));
        lk.stubFor(get(urlPathEqualTo(LK_ROOT + "/namespaces/sales"))
                .willReturn(okJson("{\"namespace\":[\"sales\"],\"properties\":{\"owner\":\"spark\"}}")));
        lk.stubFor(get(urlPathEqualTo(LK_ROOT + "/namespaces/sales/tables"))
                .willReturn(okJson("{\"identifiers\":[{\"namespace\":[\"sales\"],\"name\":\"orders\"}]}")));
        lk.stubFor(get(urlPathEqualTo(LK_ROOT + "/namespaces/sales/tables/orders"))
                .willReturn(okJson(loadTableJson("orders"))));
        lk.stubFor(get(urlPathEqualTo(LK_ROOT + "/namespaces/sales/tables/nope")).willReturn(
                aResponse().withStatus(404).withHeader("Content-Type", "application/json").withBody(
                        "{\"error\":{\"message\":\"Table does not exist\",\"type\":\"NoSuchTableException\",\"code\":404}}")));
        lk.stubFor(post(urlPathEqualTo(LK_ROOT + "/namespaces/sales/tables/orders/metrics"))
                .willReturn(aResponse().withStatus(204)));
    }

    String loadTableJson(String name) {
        return """
                {"metadata-location":"s3://lakehouse/demo/t/metadata/00001.metadata.json",
                 "metadata":{"format-version":2,"table-uuid":"11111111-2222-3333-4444-555555555555",
                   "location":"s3://lakehouse/demo/%s","last-updated-ms":1700000000000,
                   "current-schema-id":0,
                   "schemas":[{"schema-id":0,"type":"struct","fields":[
                     {"id":1,"name":"order_id","required":true,"type":"long"},
                     {"id":2,"name":"customer","required":false,"type":"string"},
                     {"id":3,"name":"amount","required":false,"type":"decimal(10, 2)"},
                     {"id":4,"name":"order_ts","required":false,"type":"timestamptz"},
                     {"id":5,"name":"country","required":false,"type":"string"}]}],
                   "default-spec-id":0,
                   "partition-specs":[{"spec-id":0,"fields":[{"source-id":5,"field-id":1000,"name":"country","transform":"identity"}]}],
                   "properties":{"owner":"spark"}},
                 "config":{"s3.endpoint":"http://minio:9000","s3.path-style-access":"true",
                   "s3.access-key-id":"AKIA","s3.secret-access-key":"SECRET","s3.session-token":"TOKEN",
                   "s3.remote-signing-enabled":"true","s3.signer.uri":"%s/catalog","uri":"%s/catalog"},
                 "storage-credentials":[{"prefix":"s3://","config":{"s3.access-key-id":"AKIA"}}]}"""
                .formatted(name, lk.baseUrl(), lk.baseUrl());
    }

    String gw(String path) {
        return "http://localhost:" + gateway.port() + path;
    }

    HttpResponse<String> send(String method, String path, String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(gw(path)))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) b.header("Content-Type", "application/json");
        headers.forEach(b::header);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> httpGet(String path) throws Exception {
        return send("GET", path, null, Map.of());
    }

    static JsonNode json(HttpResponse<String> r) {
        return Json.parse(r.body().getBytes());
    }
}
