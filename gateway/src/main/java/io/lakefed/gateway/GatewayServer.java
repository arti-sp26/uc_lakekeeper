package io.lakefed.gateway;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import org.eclipse.jetty.http.UriCompliance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Wires the handlers into a Javalin server. */
public final class GatewayServer {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayServer.class);
    private static final HandlerType[] METHODS = {
            HandlerType.GET, HandlerType.HEAD, HandlerType.POST, HandlerType.PUT, HandlerType.PATCH, HandlerType.DELETE};

    private final GatewayConfig config;
    private final Upstream upstream;
    private final Map<String, LakekeeperSource> sources = new LinkedHashMap<>();
    private Javalin app;

    public GatewayServer(GatewayConfig config) {
        this.config = config;
        this.upstream = new Upstream(config.upstreamTimeout());
        for (GatewayConfig.FederatedCatalog c : config.federatedCatalogs()) {
            sources.put(c.name(), new LakekeeperSource(c, upstream, Duration.ofMinutes(5)));
        }
    }

    public GatewayServer start() {
        return start(config.port());
    }

    public GatewayServer start(int port) {
        IcebergRestHandler iceberg = new IcebergRestHandler(config, sources, upstream);
        UcApiHandler uc = new UcApiHandler(config, sources, upstream);
        app = Javalin.create(cfg -> {
            cfg.showJavalinBanner = false;
            // Iceberg REST encodes multi-level namespaces with %1F; keep raw paths intact.
            cfg.jetty.modifyHttpConfiguration(http -> http.setUriCompliance(UriCompliance.LEGACY));
        });
        for (HandlerType m : METHODS) {
            app.addHttpHandler(m, IcebergRestHandler.MOUNT + "/*", iceberg::handle);
            app.addHttpHandler(m, UcApiHandler.MOUNT + "/*", uc::handle);
        }
        app.get("/health", this::health);
        app.exception(Exception.class, (e, ctx) -> {
            LOG.error("unhandled error for {} {}", ctx.method(), ctx.path(), e);
            IcebergRestHandler.json(ctx, 500, Json.icebergError(500, "InternalServerError", String.valueOf(e.getMessage())));
        });
        app.start(port);
        LOG.info("gateway listening on :{} (UC {} , federated {})", port(), config.ucBase(), sources.keySet());
        return this;
    }

    public int port() {
        return app.port();
    }

    public void stop() {
        if (app != null) app.stop();
    }

    private void health(Context ctx) {
        ObjectNode body = Json.object();
        ObjectNode ups = body.putObject("upstreams");
        boolean ucUp;
        try {
            ucUp = upstream.get(config.ucBase() + UcApiHandler.MOUNT + "/catalogs?max_results=1").ok();
        } catch (Upstream.UnavailableException e) {
            ucUp = false;
        }
        ups.put("unitycatalog", ucUp ? "UP" : "DOWN");
        boolean allUp = ucUp;
        for (LakekeeperSource s : sources.values()) {
            boolean up = s.reachable();
            ups.put(s.name(), up ? "UP" : "DOWN");
            allUp &= up;
        }
        body.put("status", allUp ? "UP" : (ucUp ? "DEGRADED" : "DOWN"));
        IcebergRestHandler.json(ctx, ucUp ? 200 : 503, body);
    }
}
