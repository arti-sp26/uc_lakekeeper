package io.lakefed.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TypeMapperTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "boolean        | boolean        | BOOLEAN",
            "int            | int            | INT",
            "long           | bigint         | LONG",
            "float          | float          | FLOAT",
            "double         | double         | DOUBLE",
            "date           | date           | DATE",
            "time           | bigint         | LONG",
            "timestamp      | timestamp_ntz  | TIMESTAMP_NTZ",
            "timestamp_ns   | timestamp_ntz  | TIMESTAMP_NTZ",
            "timestamptz    | timestamp      | TIMESTAMP",
            "timestamptz_ns | timestamp      | TIMESTAMP",
            "string         | string         | STRING",
            "uuid           | string         | STRING",
            "binary         | binary         | BINARY",
            "fixed[16]      | binary         | BINARY",
            "decimal(10, 2) | decimal(10,2)  | DECIMAL",
            "decimal(38,0)  | decimal(38,0)  | DECIMAL",
            "variant        | variant        | VARIANT",
            "unknown        | void           | NULL",
    })
    void primitives(String iceberg, String text, String typeName) {
        TypeMapper.Mapped m = TypeMapper.map(Json.MAPPER.getNodeFactory().textNode(iceberg));
        assertEquals(text, m.text());
        assertEquals(typeName, m.typeName());
    }

    @Test
    void decimalPrecisionAndScale() {
        TypeMapper.Mapped m = TypeMapper.mapPrimitive("decimal(12, 4)");
        assertEquals(12, m.precision());
        assertEquals(4, m.scale());
    }

    @Test
    void nestedTypes() throws Exception {
        JsonNode struct = Json.MAPPER.readTree("""
                {"type":"struct","fields":[{"id":1,"name":"a","required":true,"type":"int"},
                                           {"id":2,"name":"b","required":false,"type":"string"}]}""");
        TypeMapper.Mapped s = TypeMapper.map(struct);
        assertEquals("struct<a:int,b:string>", s.text());
        assertEquals("STRUCT", s.typeName());
        assertEquals(false, s.json().path("fields").get(0).path("nullable").asBoolean());

        JsonNode list = Json.MAPPER.readTree("{\"type\":\"list\",\"element-id\":3,\"element\":\"long\",\"element-required\":false}");
        TypeMapper.Mapped l = TypeMapper.map(list);
        assertEquals("array<bigint>", l.text());
        assertEquals("ARRAY", l.typeName());
        assertEquals("long", l.json().path("elementType").asText());
        assertEquals(true, l.json().path("containsNull").asBoolean());

        JsonNode map = Json.MAPPER.readTree("""
                {"type":"map","key-id":4,"key":"string","value-id":5,"value":"decimal(5,1)","value-required":true}""");
        TypeMapper.Mapped mp = TypeMapper.map(map);
        assertEquals("map<string,decimal(5,1)>", mp.text());
        assertEquals("MAP", mp.typeName());
        assertEquals(false, mp.json().path("valueContainsNull").asBoolean());
    }

    @Test
    void columnsCarryPositionNullabilityAndPartitionIndex() throws Exception {
        JsonNode schema = Json.MAPPER.readTree("""
                {"type":"struct","fields":[{"id":1,"name":"id","required":true,"type":"long","doc":"pk"},
                                           {"id":2,"name":"country","required":false,"type":"string"}]}""");
        JsonNode spec = Json.MAPPER.readTree("{\"spec-id\":0,\"fields\":[{\"source-id\":2,\"field-id\":1000,\"name\":\"country\",\"transform\":\"identity\"}]}");
        JsonNode cols = TypeMapper.columns(schema, spec);
        assertEquals(0, cols.get(0).path("position").asInt());
        assertEquals(false, cols.get(0).path("nullable").asBoolean());
        assertEquals("pk", cols.get(0).path("comment").asText());
        assertEquals(true, cols.get(0).path("partition_index").isNull());
        assertEquals(0, cols.get(1).path("partition_index").asInt());
        JsonNode typeJson = Json.MAPPER.readTree(cols.get(0).path("type_json").asText());
        assertEquals("long", typeJson.path("type").asText());
        assertEquals("id", typeJson.path("name").asText());
    }
}
