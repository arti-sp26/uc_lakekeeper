package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.http.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Federated Iceberg REST catalog endpoint, mounted at {@code /iceberg}.
 *
 * <ul>
 *   <li>{@code GET /iceberg/v1/config?warehouse=X} picks the route and returns a prefix:
 *       {@code fed/X} for a federated catalog, {@code uc/<uc-prefix>} otherwise.</li>
 *   <li>{@code /iceberg/v1/fed/X/**} goes to Lakekeeper (read-only).</li>
 *   <li>{@code /iceberg/v1/uc/**} and anything else goes to Unity Catalog's Iceberg endpoint.</li>
 * </ul>
 */
public final class IcebergRestHandler {
    private static final Logger LOG = LoggerFactory.getLogger(IcebergRestHandler.class);
    public static final String MOUNT = "/iceberg";
    static final String UC_ICEBERG_PATH = "/api/2.1/unity-catalog/iceberg";

    /** Header that asks a catalog for vended credentials or remote signing. Never forwarded to sources. */
    static final String ACCESS_DELEGATION = "x-iceberg-access-delegation";

    /** POST endpoints that do not change catalog state and are allowed on federated catalogs. */
    private static final Pattern READ_ONLY_POST = Pattern.compile(
            "^namespaces/[^/]+/tables/[^/]+/(metrics|plan(/[^/]+)?)$|^tasks$");
    private static final Pattern CREDENTIALS = Pattern.compile("^namespaces/[^/]+/tables/[^/]+/credentials$");

    /** Config keys that carry delegated credentials, signing settings or upstream addresses. */
    private static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?i)^(uri|.*access-key-id|.*secret-access-key|.*session-token|.*remote-signing-enabled"
                    + "|.*signer.*|.*credential.*|.*token.*|adls\\.sas-token.*|gcs\\.oauth2\\..*)$");

    private final GatewayConfig config;
    private final Map<String, LakekeeperSource> sources;
    private final Upstream upstream;

    public IcebergRestHandler(GatewayConfig config, Map<String, LakekeeperSource> sources, Upstream upstream) {
        this.config = config;
        this.sources = sources;
        this.upstream = upstream;
    }

    public void handle(Context ctx) {
        String rawPath = ctx.req().getRequestURI();
        String rel = rawPath.substring(MOUNT.length());        // e.g. /v1/fed/lakekeeper/namespaces
        String method = ctx.method().name();

        if (rel.equals("/v1/config") && method.equals("GET")) {
            config(ctx);
        } else if (rel.startsWith("/v1/fed/")) {
            federated(ctx, method, rel.substring("/v1/fed/".length()));
        } else if (rel.startsWith("/v1/uc/")) {
            forwardToUc(ctx, method, "/v1/" + rel.substring("/v1/uc/".length()));
        } else if (rel.equals("/v1/uc")) {
            forwardToUc(ctx, method, "/v1");
        } else {
            forwardToUc(ctx, method, rel);
        }
    }

    // ------------------------------------------------------------- config

    private void config(Context ctx) {
        String warehouse = ctx.queryParam("warehouse");
        LakekeeperSource source = warehouse == null ? null : sources.get(warehouse);
        if (source != null) {
            federatedConfig(ctx, source);
            return;
        }
        Upstream.Response r;
        try {
            r = upstream.send("GET", config.ucBase() + UC_ICEBERG_PATH + "/v1/config" + query(ctx),
                    headers(ctx), null, null);
        } catch (Upstream.UnavailableException e) {
            unavailable(ctx, "Unity Catalog", e);
            return;
        }
        JsonNode body = r.ok() ? Json.parse(r.body()) : null;
        if (body instanceof ObjectNode cfg) {
            ObjectNode overrides = cfg.has("overrides") && cfg.get("overrides").isObject()
                    ? (ObjectNode) cfg.get("overrides") : cfg.putObject("overrides");
            ObjectNode defaults = cfg.has("defaults") && cfg.get("defaults").isObject()
                    ? (ObjectNode) cfg.get("defaults") : cfg.putObject("defaults");
            String ucPrefix = overrides.path("prefix").asText(defaults.path("prefix").asText(""));
            defaults.remove("prefix");
            overrides.remove("uri");
            overrides.put("prefix", ucPrefix.isEmpty() ? "uc" : "uc/" + ucPrefix);
            json(ctx, 200, cfg);
        } else {
            copy(ctx, r);
        }
    }

    private void federatedConfig(Context ctx, LakekeeperSource source) {
        Upstream.Response r;
        try {
            r = source.fetchConfig();
        } catch (Upstream.UnavailableException e) {
            unavailable(ctx, "federated catalog '" + source.name() + "'", e);
            return;
        }
        JsonNode body = r.ok() ? Json.parse(r.body()) : null;
        if (!(body instanceof ObjectNode cfg)) {
            json(ctx, 503, Json.icebergError(503, "ServiceUnavailableException",
                    "Federated catalog '" + source.name() + "' is unavailable: Lakekeeper returned HTTP " + r.status()));
            return;
        }
        source.refreshPrefix();
        ObjectNode defaults = cfg.has("defaults") && cfg.get("defaults").isObject()
                ? (ObjectNode) cfg.get("defaults") : cfg.putObject("defaults");
        ObjectNode overrides = cfg.has("overrides") && cfg.get("overrides").isObject()
                ? (ObjectNode) cfg.get("overrides") : cfg.putObject("overrides");
        defaults.remove("prefix");
        overrides.remove("prefix");
        sanitizeProperties(defaults, source);
        sanitizeProperties(overrides, source);
        overrides.put("prefix", "fed/" + source.name());
        // Endpoints are advertised as Lakekeeper reports them, so that write attempts reach the
        // gateway and fail with a clear "read-only" 405 instead of a generic client-side
        // "endpoint not supported" error.
        json(ctx, 200, cfg);
    }

    // ---------------------------------------------------------- federated

    private void federated(Context ctx, String method, String afterFed) {
        int slash = afterFed.indexOf('/');
        String name = decode(slash < 0 ? afterFed : afterFed.substring(0, slash));
        String rest = slash < 0 ? "" : afterFed.substring(slash + 1);   // still URL-encoded
        LakekeeperSource source = sources.get(name);
        if (source == null) {
            json(ctx, 404, Json.icebergError(404, "NoSuchCatalogException", "Federated catalog not found: " + name));
            return;
        }
        if (!isAllowed(method, rest)) {
            LOG.info("rejected {} {} on read-only federated catalog '{}'", method, rest, name);
            json(ctx, 405, Json.icebergError(405, "NotAllowedException",
                    "Federated catalog '" + name + "' is read-only through the gateway: " + method + " " + rest + " is not allowed"));
            return;
        }
        if (CREDENTIALS.matcher(rest).matches()) {
            // No credential vending through the gateway: engines use their own storage configuration.
            ObjectNode empty = Json.object();
            empty.putArray("storage-credentials");
            json(ctx, 200, empty);
            return;
        }
        try {
            Upstream.Response r = forwardToSource(ctx, method, source, rest);
            if (r.status() == 404 && isWarehouseError(r)) {
                source.invalidatePrefix();                       // warehouse re-created: refresh and retry once
                r = forwardToSource(ctx, method, source, rest);
            }
            writeSanitized(ctx, r, source);
        } catch (Upstream.UnavailableException e) {
            unavailable(ctx, "federated catalog '" + name + "'", e);
        } catch (LakekeeperSource.SourceException e) {
            int status = e.status() == 404 ? 404 : 503;
            json(ctx, status, Json.icebergError(status, status == 404 ? "NoSuchWarehouseException" : "ServiceUnavailableException",
                    "Federated catalog '" + name + "': " + e.getMessage()));
        }
    }

    static boolean isAllowed(String method, String rest) {
        return switch (method.toUpperCase(Locale.ROOT)) {
            case "GET", "HEAD" -> true;
            case "POST" -> READ_ONLY_POST.matcher(rest).matches();
            default -> false;
        };
    }

    private Upstream.Response forwardToSource(Context ctx, String method, LakekeeperSource source, String rest) {
        String url = source.prefixedRoot() + (rest.isEmpty() ? "" : "/" + rest) + query(ctx);
        return upstream.send(method, url, headers(ctx), ctx.bodyAsBytes(), Set.of(ACCESS_DELEGATION, "authorization"));
    }

    private static boolean isWarehouseError(Upstream.Response r) {
        String body = new String(r.body(), StandardCharsets.UTF_8);
        return body.contains("Warehouse");
    }

    private void writeSanitized(Context ctx, Upstream.Response r, LakekeeperSource source) {
        JsonNode body = r.body().length == 0 ? null : Json.parse(r.body());
        if (body instanceof ObjectNode obj) {
            obj.remove("storage-credentials");
            if (obj.get("config") instanceof ObjectNode c) sanitizeProperties(c, source);
            json(ctx, r.status(), obj);
        } else {
            copy(ctx, r);
        }
    }

    /** Removes delegated credentials, signing settings and any value that points back at the source. */
    static void sanitizeProperties(ObjectNode props, LakekeeperSource source) {
        String base = source.catalog().base();
        Iterator<Map.Entry<String, JsonNode>> it = props.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            String v = e.getValue().asText("");
            if (SENSITIVE_KEY.matcher(e.getKey()).matches() || (!base.isEmpty() && v.startsWith(base))) {
                it.remove();
            }
        }
    }

    // ----------------------------------------------------------- UC native

    private void forwardToUc(Context ctx, String method, String relPath) {
        try {
            Upstream.Response r = upstream.send(method, config.ucBase() + UC_ICEBERG_PATH + relPath + query(ctx),
                    headers(ctx), ctx.bodyAsBytes(), null);
            copy(ctx, r);
        } catch (Upstream.UnavailableException e) {
            unavailable(ctx, "Unity Catalog", e);
        }
    }

    // ------------------------------------------------------------- helpers

    private static void unavailable(Context ctx, String what, Upstream.UnavailableException e) {
        LOG.warn("{} unavailable: {}", what, e.getMessage());
        json(ctx, 503, Json.icebergError(503, "ServiceUnavailableException",
                Character.toUpperCase(what.charAt(0)) + what.substring(1) + " is unavailable: " + e.getMessage()));
    }

    static Map<String, List<String>> headers(Context ctx) {
        Map<String, List<String>> out = new java.util.LinkedHashMap<>();
        var names = ctx.req().getHeaderNames();
        while (names.hasMoreElements()) {
            String n = names.nextElement();
            out.put(n, java.util.Collections.list(ctx.req().getHeaders(n)));
        }
        return out;
    }

    static String query(Context ctx) {
        String q = ctx.queryString();
        return q == null || q.isEmpty() ? "" : "?" + q;
    }

    static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    static void json(Context ctx, int status, JsonNode body) {
        ctx.status(status).contentType("application/json").result(Json.bytes(body));
    }

    static void copy(Context ctx, Upstream.Response r) {
        ctx.status(r.status());
        String ct = r.contentType();
        if (ct != null) ctx.contentType(ct);
        r.headers().forEach((k, v) -> {
            if (k.equalsIgnoreCase("etag") && !v.isEmpty()) ctx.header("ETag", v.get(0));
        });
        ctx.result(r.body());
    }
}
