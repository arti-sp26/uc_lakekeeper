package io.lakefed.gateway;

import java.nio.file.Files;
import java.nio.file.Path;

/** Entry point: {@code java -jar uc-federation-gateway.jar [federation.yaml]}. */
public final class Main {
    static final String USAGE = """
            Unity Catalog / Lakekeeper federation gateway

            Usage: java -jar uc-federation-gateway.jar [CONFIG]

              CONFIG   path to federation.yaml (default: $GATEWAY_CONFIG or ./federation.yaml)

            Environment overrides:
              GATEWAY_PORT, GATEWAY_UC_BASE_URL, GATEWAY_UPSTREAM_TIMEOUT_SECONDS,
              GATEWAY_FED_<NAME>_BASE_URL, GATEWAY_FED_<NAME>_WAREHOUSE
            """;

    private Main() {
    }

    public static void main(String[] args) {
        if (args.length > 0 && (args[0].equals("-h") || args[0].equals("--help"))) {
            System.out.print(USAGE);
            return;
        }
        String path = args.length > 0 ? args[0]
                : System.getenv().getOrDefault("GATEWAY_CONFIG", "federation.yaml");
        if (!Files.exists(Path.of(path))) {
            System.err.println("configuration file not found: " + path);
            System.err.print(USAGE);
            System.exit(2);
        }
        GatewayConfig config;
        try {
            config = GatewayConfig.load(Path.of(path), System.getenv());
        } catch (GatewayConfig.ConfigException e) {
            System.err.println("invalid configuration: " + e.getMessage());
            System.exit(1);
            return;
        }
        GatewayServer server = new GatewayServer(config).start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
    }
}
