package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** JSON helpers and the two error shapes the gateway speaks. */
public final class Json {
    public static final ObjectMapper MAPPER = new ObjectMapper();

    private Json() {
    }

    public static JsonNode parse(byte[] body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            return null;
        }
    }

    public static byte[] bytes(JsonNode node) {
        try {
            return MAPPER.writeValueAsBytes(node);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static ObjectNode object() {
        return MAPPER.createObjectNode();
    }

    /** Iceberg REST {@code ErrorModel}. */
    public static ObjectNode icebergError(int code, String type, String message) {
        ObjectNode root = object();
        ObjectNode err = root.putObject("error");
        err.put("message", message);
        err.put("type", type);
        err.put("code", code);
        return root;
    }

    /** Unity Catalog REST error body. */
    public static ObjectNode ucError(String errorCode, String message) {
        ObjectNode root = object();
        root.put("error_code", errorCode);
        root.putArray("details").addObject()
                .put("reason", errorCode)
                .put("@type", "type.googleapis.com/google.rpc.ErrorInfo");
        root.put("message", message);
        return root;
    }

    /** Opaque page token encoding an offset into a gateway-side listing. */
    public static String pageToken(int offset) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("o:" + offset).getBytes(StandardCharsets.UTF_8));
    }

    /** Decodes a token from {@link #pageToken(int)}; returns 0 for null/blank and -1 when invalid. */
    public static int pageOffset(String token) {
        if (token == null || token.isBlank()) return 0;
        try {
            String s = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            if (!s.startsWith("o:")) return -1;
            int v = Integer.parseInt(s.substring(2));
            return v < 0 ? -1 : v;
        } catch (IllegalArgumentException e) {
            return -1;
        }
    }
}
