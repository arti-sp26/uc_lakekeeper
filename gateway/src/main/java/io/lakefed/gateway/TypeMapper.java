package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps an Iceberg schema (REST JSON form) to Unity Catalog {@code ColumnInfo} objects.
 * {@code type_text} uses Spark SQL syntax and {@code type_json} the Spark {@code StructField}
 * JSON form, matching what UC stores for its own tables.
 */
public final class TypeMapper {
    private static final Pattern DECIMAL = Pattern.compile("decimal\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
    private static final Pattern FIXED = Pattern.compile("fixed\\[\\s*(\\d+)\\s*]");

    /** Spark-style type: text form, JSON form, UC type_name, precision, scale. */
    record Mapped(String text, JsonNode json, String typeName, int precision, int scale) {
    }

    private TypeMapper() {
    }

    /**
     * @param schema       an Iceberg schema object ({@code {"type":"struct","fields":[...]}})
     * @param partitionSpec the table's default partition spec, or null
     */
    public static ArrayNode columns(JsonNode schema, JsonNode partitionSpec) {
        Map<Integer, Integer> partitionIndex = new HashMap<>();
        if (partitionSpec != null) {
            int i = 0;
            for (JsonNode f : partitionSpec.path("fields")) {
                if ("identity".equals(f.path("transform").asText())) {
                    partitionIndex.put(f.path("source-id").asInt(), i);
                }
                i++;
            }
        }
        ArrayNode out = Json.MAPPER.createArrayNode();
        int pos = 0;
        for (JsonNode field : schema.path("fields")) {
            Mapped m = map(field.get("type"));
            boolean nullable = !field.path("required").asBoolean(false);
            ObjectNode col = out.addObject();
            col.put("name", field.path("name").asText());
            col.put("type_text", m.text());
            ObjectNode typeJson = Json.object();
            typeJson.put("name", field.path("name").asText());
            typeJson.set("type", m.json());
            typeJson.put("nullable", nullable);
            typeJson.putObject("metadata");
            col.put("type_json", typeJson.toString());
            col.put("type_name", m.typeName());
            col.put("type_precision", m.precision());
            col.put("type_scale", m.scale());
            col.putNull("type_interval_type");
            col.put("position", pos++);
            if (field.hasNonNull("doc")) col.put("comment", field.get("doc").asText());
            else col.putNull("comment");
            col.put("nullable", nullable);
            Integer pi = partitionIndex.get(field.path("id").asInt());
            if (pi != null) col.put("partition_index", pi);
            else col.putNull("partition_index");
        }
        return out;
    }

    static Mapped map(JsonNode type) {
        if (type == null || type.isNull()) return primitive("void", "NULL");
        if (type.isTextual()) return mapPrimitive(type.asText().trim());
        String kind = type.path("type").asText();
        switch (kind) {
            case "struct" -> {
                StringBuilder text = new StringBuilder("struct<");
                ObjectNode json = Json.object();
                json.put("type", "struct");
                ArrayNode fields = json.putArray("fields");
                boolean first = true;
                for (JsonNode f : type.path("fields")) {
                    Mapped m = map(f.get("type"));
                    if (!first) text.append(',');
                    first = false;
                    text.append(f.path("name").asText()).append(':').append(m.text());
                    ObjectNode sf = fields.addObject();
                    sf.put("name", f.path("name").asText());
                    sf.set("type", m.json());
                    sf.put("nullable", !f.path("required").asBoolean(false));
                    sf.putObject("metadata");
                }
                return new Mapped(text.append('>').toString(), json, "STRUCT", 0, 0);
            }
            case "list" -> {
                Mapped e = map(type.get("element"));
                ObjectNode json = Json.object();
                json.put("type", "array");
                json.set("elementType", e.json());
                json.put("containsNull", !type.path("element-required").asBoolean(false));
                return new Mapped("array<" + e.text() + ">", json, "ARRAY", 0, 0);
            }
            case "map" -> {
                Mapped k = map(type.get("key"));
                Mapped v = map(type.get("value"));
                ObjectNode json = Json.object();
                json.put("type", "map");
                json.set("keyType", k.json());
                json.set("valueType", v.json());
                json.put("valueContainsNull", !type.path("value-required").asBoolean(false));
                return new Mapped("map<" + k.text() + "," + v.text() + ">", json, "MAP", 0, 0);
            }
            default -> {
                return new Mapped(type.toString(), Json.MAPPER.getNodeFactory().textNode("string"),
                        "USER_DEFINED_TYPE", 0, 0);
            }
        }
    }

    static Mapped mapPrimitive(String t) {
        Matcher d = DECIMAL.matcher(t);
        if (d.matches()) {
            int p = Integer.parseInt(d.group(1));
            int s = Integer.parseInt(d.group(2));
            String text = "decimal(" + p + "," + s + ")";
            return new Mapped(text, Json.MAPPER.getNodeFactory().textNode(text), "DECIMAL", p, s);
        }
        if (FIXED.matcher(t).matches()) return primitive("binary", "BINARY");
        return switch (t) {
            case "boolean" -> primitive("boolean", "BOOLEAN");
            case "int" -> new Mapped("int", text("integer"), "INT", 0, 0);
            case "long" -> new Mapped("bigint", text("long"), "LONG", 0, 0);
            case "float" -> primitive("float", "FLOAT");
            case "double" -> primitive("double", "DOUBLE");
            case "date" -> primitive("date", "DATE");
            case "time" -> new Mapped("bigint", text("long"), "LONG", 0, 0);
            case "timestamp", "timestamp_ns" -> primitive("timestamp_ntz", "TIMESTAMP_NTZ");
            case "timestamptz", "timestamptz_ns" -> primitive("timestamp", "TIMESTAMP");
            case "string", "uuid" -> primitive("string", "STRING");
            case "binary" -> primitive("binary", "BINARY");
            case "variant" -> primitive("variant", "VARIANT");
            case "unknown" -> primitive("void", "NULL");
            default -> new Mapped(t, text("string"), "USER_DEFINED_TYPE", 0, 0);
        };
    }

    private static Mapped primitive(String sparkName, String typeName) {
        return new Mapped(sparkName, text(sparkName), typeName, 0, 0);
    }

    private static JsonNode text(String s) {
        return Json.MAPPER.getNodeFactory().textNode(s);
    }
}
