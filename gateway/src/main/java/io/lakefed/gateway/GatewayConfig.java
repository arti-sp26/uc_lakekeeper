package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Gateway configuration, read from {@code federation.yaml} with environment overrides.
 *
 * <pre>
 * server:
 *   port: 8090
 * uc:
 *   base-url: http://unitycatalog:8080
 * federated-catalogs:
 *   - name: lakekeeper
 *     type: lakekeeper
 *     base-url: http://lakekeeper:8181
 *     warehouse: demo
 * </pre>
 *
 * Environment overrides: {@code GATEWAY_PORT}, {@code GATEWAY_UC_BASE_URL},
 * {@code GATEWAY_UPSTREAM_TIMEOUT_SECONDS}, and per federated catalog
 * {@code GATEWAY_FED_<NAME>_BASE_URL} / {@code GATEWAY_FED_<NAME>_WAREHOUSE}
 * (NAME upper-cased).
 */
public record GatewayConfig(int port, String ucBaseUrl, Duration upstreamTimeout,
                            List<FederatedCatalog> federatedCatalogs) {

    public static final Set<String> SUPPORTED_TYPES = Set.of("lakekeeper");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    public record FederatedCatalog(String name, String type, String baseUrl, String warehouse) {
        /** Base URL without a trailing slash. */
        public String base() {
            return stripSlash(baseUrl);
        }
    }

    public static final class ConfigException extends RuntimeException {
        public ConfigException(String message) {
            super(message);
        }
    }

    public String ucBase() {
        return stripSlash(ucBaseUrl);
    }

    public Optional<FederatedCatalog> federated(String name) {
        return federatedCatalogs.stream().filter(c -> c.name().equals(name)).findFirst();
    }

    public static GatewayConfig load(Path file, Map<String, String> env) {
        JsonNode root;
        try {
            root = new ObjectMapper(new YAMLFactory()).readTree(Files.readAllBytes(file));
        } catch (IOException e) {
            throw new ConfigException("cannot read configuration file " + file + ": " + e.getMessage());
        }
        return fromTree(root, env);
    }

    public static GatewayConfig fromYaml(String yaml, Map<String, String> env) {
        try {
            return fromTree(new ObjectMapper(new YAMLFactory()).readTree(yaml), env);
        } catch (IOException e) {
            throw new ConfigException("invalid YAML: " + e.getMessage());
        }
    }

    static GatewayConfig fromTree(JsonNode root, Map<String, String> env) {
        if (root == null || root.isMissingNode() || root.isNull()) {
            root = new ObjectMapper().createObjectNode();
        }
        int port = parsePort(env.getOrDefault("GATEWAY_PORT", root.path("server").path("port").asText("8090")));
        String ucUrl = env.getOrDefault("GATEWAY_UC_BASE_URL", root.path("uc").path("base-url").asText(null));
        long timeout = Long.parseLong(env.getOrDefault("GATEWAY_UPSTREAM_TIMEOUT_SECONDS",
                root.path("server").path("upstream-timeout-seconds").asText("10")));

        List<FederatedCatalog> catalogs = new ArrayList<>();
        for (JsonNode n : root.path("federated-catalogs")) {
            String name = n.path("name").asText(null);
            String key = name == null ? "" : name.toUpperCase(Locale.ROOT);
            catalogs.add(new FederatedCatalog(
                    name,
                    n.path("type").asText("lakekeeper"),
                    env.getOrDefault("GATEWAY_FED_" + key + "_BASE_URL", n.path("base-url").asText(null)),
                    env.getOrDefault("GATEWAY_FED_" + key + "_WAREHOUSE", n.path("warehouse").asText(null))));
        }
        GatewayConfig cfg = new GatewayConfig(port, ucUrl, Duration.ofSeconds(timeout), List.copyOf(catalogs));
        cfg.validate();
        return cfg;
    }

    /** Fails fast on any invalid entry; the message names the offending entry. */
    public void validate() {
        requireUrl("uc.base-url", ucBaseUrl);
        Set<String> seen = new HashSet<>();
        for (FederatedCatalog c : federatedCatalogs) {
            String label = "federated catalog '" + c.name() + "'";
            if (c.name() == null || !IDENTIFIER.matcher(c.name()).matches()) {
                throw new ConfigException(label + ": name must be letters, digits and underscores, not starting with a digit");
            }
            if (!seen.add(c.name())) {
                throw new ConfigException("duplicate federated catalog name '" + c.name() + "'");
            }
            if (!SUPPORTED_TYPES.contains(c.type())) {
                throw new ConfigException(label + ": unsupported type '" + c.type() + "' (supported: " + SUPPORTED_TYPES + ")");
            }
            requireUrl(label + " base-url", c.baseUrl());
            if (c.warehouse() == null || c.warehouse().isBlank()) {
                throw new ConfigException(label + ": warehouse is required");
            }
        }
    }

    private static void requireUrl(String label, String url) {
        if (url == null || url.isBlank()) {
            throw new ConfigException(label + " is required");
        }
        try {
            URI u = new URI(url);
            if (!("http".equals(u.getScheme()) || "https".equals(u.getScheme())) || u.getHost() == null) {
                throw new ConfigException(label + ": malformed URL '" + url + "' (expected http(s)://host[:port])");
            }
        } catch (java.net.URISyntaxException e) {
            throw new ConfigException(label + ": malformed URL '" + url + "'");
        }
    }

    private static int parsePort(String s) {
        try {
            int p = Integer.parseInt(s.trim());
            if (p < 1 || p > 65535) throw new NumberFormatException();
            return p;
        } catch (NumberFormatException e) {
            throw new ConfigException("server.port: invalid port '" + s + "'");
        }
    }

    static String stripSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
