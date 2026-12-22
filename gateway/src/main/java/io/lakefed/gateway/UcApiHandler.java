package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.http.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Unity Catalog REST API view, mounted at {@code /api/2.1/unity-catalog}.
 * Everything is forwarded to Unity Catalog, except catalogs, schemas and tables of federated
 * catalogs, which are answered from Lakekeeper (read-only).
 */
public final class UcApiHandler {
    private static final Logger LOG = LoggerFactory.getLogger(UcApiHandler.class);
    public static final String MOUNT = "/api/2.1/unity-catalog";
    /** Separator used to flatten nested Iceberg namespaces into one UC schema name. */
    public static final String NESTED_SEP = "__";
    public static final String WARNING_HEADER = "X-Federation-Warning";
    private static final int DEFAULT_PAGE = 100;

    private final GatewayConfig config;
    private final Map<String, LakekeeperSource> sources;
    private final Upstream upstream;

    public UcApiHandler(GatewayConfig config, Map<String, LakekeeperSource> sources, Upstream upstream) {
        this.config = config;
        this.sources = sources;
        this.upstream = upstream;
    }

    public void handle(Context ctx) {
        String rel = ctx.req().getRequestURI().substring(MOUNT.length());   // e.g. /catalogs/lakekeeper
        String method = ctx.method().name();
        List<String> seg = Arrays.stream(rel.split("/")).filter(s -> !s.isEmpty())
                .map(IcebergRestHandler::decode).toList();
        try {
            if (!seg.isEmpty() && route(ctx, method, seg)) return;
            passthrough(ctx, method, rel);
        } catch (Upstream.UnavailableException e) {
            LOG.warn("upstream unavailable: {}", e.getMessage());
            IcebergRestHandler.json(ctx, 503, Json.ucError("TEMPORARILY_UNAVAILABLE", e.getMessage()));
        } catch (LakekeeperSource.SourceException e) {
            int status = e.status() == 404 ? 404 : 503;
            IcebergRestHandler.json(ctx, status, Json.ucError(status == 404 ? "NOT_FOUND" : "TEMPORARILY_UNAVAILABLE", e.getMessage()));
        }
    }

    /** Returns true when the request was answered here (federated or merged). */
    private boolean route(Context ctx, String method, List<String> seg) {
        String resource = seg.get(0);
        boolean read = method.equals("GET") || method.equals("HEAD");
        switch (resource) {
            case "catalogs" -> {
                if (seg.size() == 1 && read) {
                    listCatalogs(ctx);
                    return true;
                }
                if (seg.size() == 1 && method.equals("POST")) {
                    String name = bodyField(ctx, "name");
                    return name != null && sources.containsKey(name) && denied(ctx, "catalog", name);
                }
                if (seg.size() == 2) {
                    String name = seg.get(1);
                    if (!sources.containsKey(name) || ucHasCatalog(name)) return false;
                    if (!read) return denied(ctx, "catalog", name);
                    IcebergRestHandler.json(ctx, 200, catalogInfo(sources.get(name)));
                    return true;
                }
                return false;
            }
            case "schemas" -> {
                if (seg.size() == 1) {
                    if (read) {
                        String cat = ctx.queryParam("catalog_name");
                        if (!isFederated(cat)) return false;
                        listSchemas(ctx, sources.get(cat));
                        return true;
                    }
                    String cat = bodyField(ctx, "catalog_name");
                    return isFederated(cat) && denied(ctx, "schema in catalog", cat);
                }
                String[] parts = seg.get(1).split("\\.", 2);
                if (!isFederated(parts[0])) return false;
                if (!read) return denied(ctx, "schema", seg.get(1));
                if (parts.length < 2) return notFound(ctx, "SCHEMA_NOT_FOUND", "Schema not found: " + seg.get(1));
                getSchema(ctx, sources.get(parts[0]), parts[1]);
                return true;
            }
            case "tables" -> {
                if (seg.size() == 1) {
                    if (read) {
                        String cat = ctx.queryParam("catalog_name");
                        if (!isFederated(cat)) return false;
                        listTables(ctx, sources.get(cat), ctx.queryParam("schema_name"));
                        return true;
                    }
                    String cat = bodyField(ctx, "catalog_name");
                    return isFederated(cat) && denied(ctx, "table in catalog", cat);
                }
                String[] parts = seg.get(1).split("\\.", 3);
                if (!isFederated(parts[0])) return false;
                if (!read) return denied(ctx, "table", seg.get(1));
                if (parts.length < 3) return notFound(ctx, "TABLE_NOT_FOUND", "Table not found: " + seg.get(1));
                getTable(ctx, sources.get(parts[0]), parts[1], parts[2]);
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    // ------------------------------------------------------------ catalogs

    private void listCatalogs(Context ctx) {
        Upstream.Response r = upstream.send("GET", ucUrl("/catalogs") + IcebergRestHandler.query(ctx),
                IcebergRestHandler.headers(ctx), null, null);
        JsonNode body = r.ok() ? Json.parse(r.body()) : null;
        if (!(body instanceof ObjectNode obj)) {
            IcebergRestHandler.copy(ctx, r);
            return;
        }
        boolean lastPage = !obj.hasNonNull("next_page_token") || obj.get("next_page_token").asText().isEmpty();
        if (lastPage) {
            ArrayNode catalogs = obj.has("catalogs") && obj.get("catalogs").isArray()
                    ? (ArrayNode) obj.get("catalogs") : obj.putArray("catalogs");
            List<String> warnings = new ArrayList<>();
            for (LakekeeperSource s : sources.values()) {
                if (ucHasCatalog(s.name())) {
                    LOG.warn("federated catalog '{}' collides with a Unity Catalog catalog of the same name; "
                            + "the UC catalog wins in the UC API view", s.name());
                    warnings.add("collision:" + s.name());
                    continue;
                }
                if (!s.reachable()) {
                    LOG.warn("federated catalog '{}' omitted: Lakekeeper is unreachable", s.name());
                    warnings.add("unreachable:" + s.name());
                    continue;
                }
                catalogs.add(catalogInfo(s));
            }
            if (!warnings.isEmpty()) ctx.header(WARNING_HEADER, String.join(",", warnings));
        }
        IcebergRestHandler.json(ctx, 200, obj);
    }

    private boolean ucHasCatalog(String name) {
        return upstream.get(ucUrl("/catalogs/" + LakekeeperSource.enc(name))).ok();
    }

    ObjectNode catalogInfo(LakekeeperSource s) {
        ObjectNode c = Json.object();
        c.putNull("browse_only");
        c.put("name", s.name());
        c.put("comment", "Federated from Lakekeeper warehouse '" + s.catalog().warehouse() + "' (read-only)");
        ObjectNode props = c.putObject("properties");
        props.put("federation.source", "lakekeeper");
        props.put("federation.warehouse", s.catalog().warehouse());
        props.put("federation.read_only", "true");
        c.putNull("owner");
        c.putNull("created_at");
        c.putNull("created_by");
        c.putNull("updated_at");
        c.putNull("updated_by");
        c.put("id", stableId("catalog:" + s.name()));
        c.putNull("storage_root");
        c.putNull("storage_location");
        return c;
    }

    // ------------------------------------------------------------- schemas

    private void listSchemas(Context ctx, LakekeeperSource s) {
        List<List<String>> namespaces = new ArrayList<>(s.listAllNamespaces());
        namespaces.sort(Comparator.comparing(ns -> String.join(NESTED_SEP, ns)));
        paged(ctx, "schemas", namespaces, ns -> schemaInfo(s, ns, null));
    }

    private void getSchema(Context ctx, LakekeeperSource s, String schema) {
        List<String> ns = toNamespace(schema);
        Optional<JsonNode> loaded = s.loadNamespace(ns);
        if (loaded.isEmpty()) {
            notFound(ctx, "SCHEMA_NOT_FOUND", "Schema not found: " + s.name() + "." + schema);
            return;
        }
        IcebergRestHandler.json(ctx, 200, schemaInfo(s, ns, loaded.get().path("properties")));
    }

    ObjectNode schemaInfo(LakekeeperSource s, List<String> ns, JsonNode properties) {
        String name = String.join(NESTED_SEP, ns);
        ObjectNode o = Json.object();
        o.put("name", name);
        o.put("catalog_name", s.name());
        o.put("comment", properties == null ? null : properties.path("comment").asText(null));
        ObjectNode props = o.putObject("properties");
        if (properties != null && properties.isObject()) {
            properties.fields().forEachRemaining(e -> props.put(e.getKey(), e.getValue().asText()));
        }
        props.put("federation.namespace", String.join(".", ns));
        o.put("full_name", s.name() + "." + name);
        o.putNull("owner");
        o.putNull("created_at");
        o.putNull("created_by");
        o.putNull("updated_at");
        o.putNull("updated_by");
        o.put("schema_id", stableId("schema:" + s.name() + "." + name));
        return o;
    }

    // -------------------------------------------------------------- tables

    private void listTables(Context ctx, LakekeeperSource s, String schema) {
        if (schema == null || schema.isBlank()) {
            IcebergRestHandler.json(ctx, 400, Json.ucError("INVALID_ARGUMENT", "schema_name is required"));
            return;
        }
        List<String> ns = toNamespace(schema);
        if (s.loadNamespace(ns).isEmpty()) {
            notFound(ctx, "SCHEMA_NOT_FOUND", "Schema not found: " + s.name() + "." + schema);
            return;
        }
        List<String> names = new ArrayList<>(s.listTables(ns));
        names.sort(Comparator.naturalOrder());
        paged(ctx, "tables", names, t -> s.loadTable(ns, t).map(lt -> tableInfo(s, ns, t, lt)).orElse(null));
    }

    private void getTable(Context ctx, LakekeeperSource s, String schema, String table) {
        List<String> ns = toNamespace(schema);
        Optional<JsonNode> loaded = s.loadTable(ns, table);
        if (loaded.isEmpty()) {
            notFound(ctx, "TABLE_NOT_FOUND", "Table not found: " + s.name() + "." + schema + "." + table);
            return;
        }
        IcebergRestHandler.json(ctx, 200, tableInfo(s, ns, table, loaded.get()));
    }

    ObjectNode tableInfo(LakekeeperSource s, List<String> ns, String table, JsonNode loadResult) {
        JsonNode md = loadResult.path("metadata");
        int schemaId = md.path("current-schema-id").asInt(0);
        JsonNode schema = null;
        for (JsonNode sc : md.path("schemas")) {
            if (sc.path("schema-id").asInt() == schemaId) schema = sc;
        }
        if (schema == null) schema = md.path("schema");
        JsonNode spec = null;
        int specId = md.path("default-spec-id").asInt(0);
        for (JsonNode sp : md.path("partition-specs")) {
            if (sp.path("spec-id").asInt() == specId) spec = sp;
        }
        String schemaName = String.join(NESTED_SEP, ns);

        ObjectNode t = Json.object();
        t.putNull("browse_only");
        t.put("name", table);
        t.put("catalog_name", s.name());
        t.put("schema_name", schemaName);
        t.put("table_type", "EXTERNAL");
        t.put("data_source_format", "ICEBERG");
        t.set("columns", TypeMapper.columns(schema, spec));
        t.put("storage_location", md.path("location").asText(null));
        t.put("comment", md.path("properties").path("comment").asText(null));
        ObjectNode props = t.putObject("properties");
        md.path("properties").fields().forEachRemaining(e -> props.put(e.getKey(), e.getValue().asText()));
        props.put("metadata_location", loadResult.path("metadata-location").asText(""));
        props.put("federation.source", "lakekeeper");
        props.put("federation.read_only", "true");
        props.put("format-version", md.path("format-version").asText(""));
        t.putNull("owner");
        t.putNull("created_at");
        t.putNull("created_by");
        if (md.has("last-updated-ms")) t.put("updated_at", md.get("last-updated-ms").asLong());
        else t.putNull("updated_at");
        t.putNull("updated_by");
        t.put("table_id", md.path("table-uuid").asText(stableId("table:" + s.name() + "." + schemaName + "." + table)));
        t.putNull("view_definition");
        t.putNull("view_dependencies");
        return t;
    }

    // ------------------------------------------------------------- helpers

    private <T> void paged(Context ctx, String key, List<T> items, Function<T, JsonNode> render) {
        int max = DEFAULT_PAGE;
        String maxParam = ctx.queryParam("max_results");
        if (maxParam != null) {
            try {
                max = Integer.parseInt(maxParam);
            } catch (NumberFormatException e) {
                max = -1;
            }
            if (max < 0) {
                IcebergRestHandler.json(ctx, 400, Json.ucError("INVALID_ARGUMENT", "max_results must be a non-negative integer"));
                return;
            }
            if (max == 0) max = DEFAULT_PAGE;
        }
        int offset = Json.pageOffset(ctx.queryParam("page_token"));
        if (offset < 0) {
            IcebergRestHandler.json(ctx, 400, Json.ucError("INVALID_ARGUMENT", "invalid page_token"));
            return;
        }
        int end = Math.min(items.size(), offset + max);
        ObjectNode out = Json.object();
        ArrayNode arr = out.putArray(key);
        for (int i = Math.min(offset, items.size()); i < end; i++) {
            JsonNode n = render.apply(items.get(i));
            if (n != null) arr.add(n);
        }
        if (end < items.size()) out.put("next_page_token", Json.pageToken(end));
        else out.putNull("next_page_token");
        IcebergRestHandler.json(ctx, 200, out);
    }

    static List<String> toNamespace(String schema) {
        return List.of(schema.split(NESTED_SEP, -1));
    }

    private boolean isFederated(String catalog) {
        return catalog != null && sources.containsKey(catalog) && !ucHasCatalog(catalog);
    }

    private static boolean denied(Context ctx, String what, String name) {
        IcebergRestHandler.json(ctx, 403, Json.ucError("PERMISSION_DENIED",
                "Federated " + what + " '" + name + "' is read-only through the gateway"));
        return true;
    }

    private static boolean notFound(Context ctx, String code, String message) {
        IcebergRestHandler.json(ctx, 404, Json.ucError(code, message));
        return true;
    }

    private static String bodyField(Context ctx, String field) {
        JsonNode b = Json.parse(ctx.bodyAsBytes());
        return b == null ? null : b.path(field).asText(null);
    }

    private void passthrough(Context ctx, String method, String rel) {
        Upstream.Response r = upstream.send(method, ucUrl(rel) + IcebergRestHandler.query(ctx),
                IcebergRestHandler.headers(ctx), ctx.bodyAsBytes(), null);
        IcebergRestHandler.copy(ctx, r);
    }

    private String ucUrl(String rel) {
        return config.ucBase() + MOUNT + rel;
    }

    static String stableId(String key) {
        return UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }
}
