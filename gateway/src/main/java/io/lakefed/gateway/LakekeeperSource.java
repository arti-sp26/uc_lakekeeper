package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * One federated Lakekeeper warehouse. Resolves (and caches) the warehouse's Iceberg REST
 * prefix and offers the read calls the Unity Catalog view needs.
 */
public final class LakekeeperSource {
    /** Iceberg REST namespace separator in URL paths (unit separator, %1F). */
    public static final String NS_SEP = "\u001f";
    private static final int MAX_NAMESPACE_DEPTH = 8;

    private final GatewayConfig.FederatedCatalog catalog;
    private final Upstream upstream;
    private final Duration prefixTtl;
    private volatile String prefix;
    private volatile Instant prefixExpires = Instant.EPOCH;

    public LakekeeperSource(GatewayConfig.FederatedCatalog catalog, Upstream upstream, Duration prefixTtl) {
        this.catalog = catalog;
        this.upstream = upstream;
        this.prefixTtl = prefixTtl;
    }

    public GatewayConfig.FederatedCatalog catalog() {
        return catalog;
    }

    public String name() {
        return catalog.name();
    }

    /** Base of Lakekeeper's Iceberg REST API, e.g. {@code http://lakekeeper:8181/catalog}. */
    public String catalogBase() {
        return catalog.base() + "/catalog";
    }

    /** Raw {@code GET /v1/config?warehouse=...} against Lakekeeper. */
    public Upstream.Response fetchConfig() {
        return upstream.get(catalogBase() + "/v1/config?warehouse=" + enc(catalog.warehouse()));
    }

    /** The warehouse prefix Lakekeeper expects, cached for {@code prefixTtl}. */
    public String prefix() {
        String p = prefix;
        if (p != null && Instant.now().isBefore(prefixExpires)) return p;
        return refreshPrefix();
    }

    public synchronized String refreshPrefix() {
        Upstream.Response r = fetchConfig();
        JsonNode cfg = r.ok() ? Json.parse(r.body()) : null;
        if (cfg == null) {
            throw new SourceException(r.status() == 404 || r.status() == 400 ? 404 : 502,
                    "Lakekeeper warehouse '" + catalog.warehouse() + "' is not available (HTTP " + r.status() + ")");
        }
        String p = cfg.path("overrides").path("prefix").asText(null);
        if (p == null) p = cfg.path("defaults").path("prefix").asText(null);
        prefix = p == null ? "" : p;
        prefixExpires = Instant.now().plus(prefixTtl);
        return prefix;
    }

    public void invalidatePrefix() {
        prefixExpires = Instant.EPOCH;
    }

    /** {@code {base}/v1/{prefix}} — the root for prefixed Iceberg REST paths. */
    public String prefixedRoot() {
        String p = prefix();
        return catalogBase() + "/v1" + (p.isEmpty() ? "" : "/" + p);
    }

    public boolean reachable() {
        try {
            return upstream.get(catalog.base() + "/health").ok();
        } catch (Upstream.UnavailableException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- reads

    /** All namespaces (recursively), each as its list of levels. */
    public List<List<String>> listAllNamespaces() {
        List<List<String>> out = new ArrayList<>();
        collectNamespaces(null, 0, out);
        return out;
    }

    private void collectNamespaces(List<String> parent, int depth, List<List<String>> out) {
        String pageToken = null;
        do {
            StringBuilder url = new StringBuilder(prefixedRoot()).append("/namespaces?pageSize=1000");
            if (parent != null) url.append("&parent=").append(enc(String.join(NS_SEP, parent)));
            if (pageToken != null) url.append("&pageToken=").append(enc(pageToken));
            JsonNode body = getJson(url.toString());
            List<List<String>> level = new ArrayList<>();
            for (JsonNode ns : body.path("namespaces")) {
                List<String> parts = new ArrayList<>();
                ns.forEach(p -> parts.add(p.asText()));
                level.add(parts);
            }
            for (List<String> ns : level) {
                out.add(ns);
                if (depth + 1 < MAX_NAMESPACE_DEPTH) collectNamespaces(ns, depth + 1, out);
            }
            pageToken = body.path("next-page-token").asText(null);
            if (pageToken != null && pageToken.isBlank()) pageToken = null;
        } while (pageToken != null);
    }

    public Optional<JsonNode> loadNamespace(List<String> namespace) {
        return getJsonIfExists(prefixedRoot() + "/namespaces/" + encNs(namespace));
    }

    public List<String> listTables(List<String> namespace) {
        List<String> names = new ArrayList<>();
        String pageToken = null;
        do {
            String url = prefixedRoot() + "/namespaces/" + encNs(namespace) + "/tables?pageSize=1000"
                    + (pageToken == null ? "" : "&pageToken=" + enc(pageToken));
            JsonNode body = getJson(url);
            body.path("identifiers").forEach(id -> names.add(id.path("name").asText()));
            pageToken = body.path("next-page-token").asText(null);
            if (pageToken != null && pageToken.isBlank()) pageToken = null;
        } while (pageToken != null);
        return names;
    }

    public Optional<JsonNode> loadTable(List<String> namespace, String table) {
        return getJsonIfExists(prefixedRoot() + "/namespaces/" + encNs(namespace) + "/tables/" + enc(table));
    }

    private JsonNode getJson(String url) {
        return getJsonIfExists(url).orElseThrow(
                () -> new SourceException(404, "not found in federated catalog '" + name() + "'"));
    }

    private Optional<JsonNode> getJsonIfExists(String url) {
        Upstream.Response r = upstream.get(url);
        if (r.status() == 404) return Optional.empty();
        JsonNode body = Json.parse(r.body());
        if (!r.ok() || body == null) {
            throw new SourceException(502, "Lakekeeper returned HTTP " + r.status() + " for federated catalog '" + name() + "'");
        }
        return Optional.of(body);
    }

    static String encNs(List<String> namespace) {
        return enc(String.join(NS_SEP, namespace));
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A non-transport failure talking to the source, carrying the HTTP status to report. */
    public static final class SourceException extends RuntimeException {
        private final int status;

        public SourceException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
