package io.lakefed.gateway;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Thin HTTP client for calls to Unity Catalog and Lakekeeper. */
public final class Upstream {

    /** Thrown when an upstream cannot be reached or does not answer in time. */
    public static final class UnavailableException extends RuntimeException {
        public UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record Response(int status, Map<String, List<String>> headers, byte[] body) {
        public String contentType() {
            return headers.entrySet().stream()
                    .filter(e -> e.getKey().equalsIgnoreCase("content-type"))
                    .flatMap(e -> e.getValue().stream()).findFirst().orElse(null);
        }

        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** Request headers that must not be forwarded (hop-by-hop or set by the client itself). */
    private static final Set<String> SKIP_REQUEST_HEADERS = Set.of(
            "host", "connection", "content-length", "expect", "upgrade", "transfer-encoding",
            "keep-alive", "te", "trailer", "proxy-connection", "http2-settings", "accept-encoding");

    private final HttpClient client;
    private final Duration timeout;

    public Upstream(Duration timeout) {
        this.timeout = timeout;
        this.client = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public Response send(String method, String url, Map<String, List<String>> headers, byte[] body,
                         Set<String> dropHeaders) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout);
        if (headers != null) {
            headers.forEach((name, values) -> {
                String lower = name.toLowerCase(Locale.ROOT);
                if (SKIP_REQUEST_HEADERS.contains(lower) || (dropHeaders != null && dropHeaders.contains(lower))) {
                    return;
                }
                for (String v : values) b.header(name, v);
            });
        }
        HttpRequest.BodyPublisher publisher = body == null || body.length == 0
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body);
        b.method(method, publisher);
        try {
            HttpResponse<byte[]> r = client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Response(r.statusCode(), r.headers().map(), r.body() == null ? new byte[0] : r.body());
        } catch (HttpTimeoutException e) {
            throw new UnavailableException("timed out calling " + url, e);
        } catch (IOException e) {
            throw new UnavailableException("cannot reach " + url + ": " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " " + e.getMessage()), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UnavailableException("interrupted calling " + url, e);
        }
    }

    public Response get(String url) {
        return send("GET", url, Map.of("Accept", List.of("application/json")), null, null);
    }
}
