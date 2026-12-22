package io.lakefed.gateway;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class GatewayConfigTest {
    static final String VALID = """
            uc:
              base-url: http://unitycatalog:8080
            federated-catalogs:
              - name: lakekeeper
                type: lakekeeper
                base-url: http://lakekeeper:8181
                warehouse: demo
            """;

    @Test
    void validConfigurationRegistersCatalog() {
        GatewayConfig cfg = GatewayConfig.fromYaml(VALID, Map.of());
        assertEquals(8090, cfg.port());
        assertEquals("http://unitycatalog:8080", cfg.ucBase());
        var fed = cfg.federated("lakekeeper").orElseThrow();
        assertEquals("demo", fed.warehouse());
        assertEquals("http://lakekeeper:8181", fed.base());
    }

    @Test
    void environmentOverridesFileValues() {
        GatewayConfig cfg = GatewayConfig.fromYaml(VALID.replace("http://unitycatalog:8080", "http://a:8080"), Map.of(
                "GATEWAY_UC_BASE_URL", "http://b:8080",
                "GATEWAY_PORT", "9999",
                "GATEWAY_FED_LAKEKEEPER_WAREHOUSE", "other"));
        assertEquals("http://b:8080", cfg.ucBase());
        assertEquals(9999, cfg.port());
        assertEquals("other", cfg.federated("lakekeeper").orElseThrow().warehouse());
    }

    @Test
    void duplicateNameFails() {
        String yaml = VALID + """
                  - name: lakekeeper
                    type: lakekeeper
                    base-url: http://other:8181
                    warehouse: demo2
                """;
        var e = assertThrows(GatewayConfig.ConfigException.class, () -> GatewayConfig.fromYaml(yaml, Map.of()));
        assertTrue(e.getMessage().contains("duplicate") && e.getMessage().contains("lakekeeper"), e.getMessage());
    }

    @Test
    void invalidIdentifierFails() {
        var e = assertThrows(GatewayConfig.ConfigException.class,
                () -> GatewayConfig.fromYaml(VALID.replace("name: lakekeeper", "name: 1lake-keeper"), Map.of()));
        assertTrue(e.getMessage().contains("1lake-keeper"), e.getMessage());
    }

    @Test
    void unsupportedTypeFails() {
        var e = assertThrows(GatewayConfig.ConfigException.class,
                () -> GatewayConfig.fromYaml(VALID.replace("type: lakekeeper", "type: glue"), Map.of()));
        assertTrue(e.getMessage().contains("glue") && e.getMessage().contains("'lakekeeper'"), e.getMessage());
    }

    @Test
    void malformedUrlFails() {
        var e = assertThrows(GatewayConfig.ConfigException.class,
                () -> GatewayConfig.fromYaml(VALID.replace("base-url: http://lakekeeper:8181", "base-url: not a url"), Map.of()));
        assertTrue(e.getMessage().contains("'lakekeeper'") && e.getMessage().contains("not a url"), e.getMessage());
    }

    @Test
    void missingUcUrlFails() {
        var e = assertThrows(GatewayConfig.ConfigException.class,
                () -> GatewayConfig.fromYaml("federated-catalogs: []", Map.of()));
        assertTrue(e.getMessage().contains("uc.base-url"), e.getMessage());
    }

    /** The example in gateway/README.md must stay valid. */
    @Test
    void readmeExampleIsValid() throws Exception {
        String readme = Files.readString(Path.of("README.md"));
        Matcher m = Pattern.compile("```yaml\\n(.*?)```", Pattern.DOTALL).matcher(readme);
        assertTrue(m.find(), "README.md has a yaml example");
        GatewayConfig cfg = GatewayConfig.fromYaml(m.group(1), Map.of());
        assertTrue(cfg.federated("lakekeeper").isPresent());
    }

    /** The configuration shipped for docker compose must stay valid. */
    @Test
    void composeConfigIsValid() throws Exception {
        GatewayConfig cfg = GatewayConfig.load(Path.of("../docker/gateway/federation.yaml"), Map.of());
        assertEquals("demo", cfg.federated("lakekeeper").orElseThrow().warehouse());
    }
}
