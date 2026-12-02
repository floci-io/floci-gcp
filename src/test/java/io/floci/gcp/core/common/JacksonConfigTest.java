package io.floci.gcp.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonFactoryBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every floci-gcp mapper keeps the Jackson 2 behaviour its call sites were written against: Jackson 2's nesting
 * limit of 1000 (Jackson 3 lowered it to 500), declaration-order properties, enums by name, lenient trailing
 * tokens and null primitives, and failing on unknown properties.
 */
class JacksonConfigTest {

    // Past Jackson 3's default of 500, within Jackson 2's 1000.
    private static final int DEPTH = 900;

    @Test
    void everyMapperReadsAndWritesJackson2NestingDepth() {
        assertRoundTrips(JacksonConfig.jsonMapper());
        assertRoundTrips(JacksonConfig.isoDateMapper());
        assertRoundTrips(JacksonConfig.largePayloadMapperBuilder().build());
        assertRoundTrips(JacksonConfig.cborMapperBuilder().build());
    }

    @Test
    void quarkusManagedMapperCustomizersKeepJackson2NestingDepthAndShape() {
        JsonFactoryBuilder factory = JsonFactory.builder();
        new JacksonConfig.FactoryCustomizer().customize(factory);
        JsonMapper.Builder builder = JsonMapper.builder(factory.build());
        new JacksonConfig.MapperCustomizer().customize(builder);
        ObjectMapper managed = builder.build();
        assertRoundTrips(managed);
        assertEquals("{\"zeta\":\"z\",\"alpha\":\"a\",\"color\":\"RED\"}", managed.writeValueAsString(new Ordered()));
        assertEquals(Color.GREEN, managed.readValue("\"GREEN\"", Color.class));
    }

    @Test
    void everyMapperKeepsJackson2Defaults() {
        for (ObjectMapper mapper : List.of(JacksonConfig.jsonMapper(), JacksonConfig.isoDateMapper(),
                JacksonConfig.largePayloadMapperBuilder().build())) {
            assertEquals("{\"zeta\":\"z\",\"alpha\":\"a\",\"color\":\"RED\"}", mapper.writeValueAsString(new Ordered()));
            assertEquals(Color.GREEN, mapper.readValue("\"GREEN\"", Color.class));
            assertEquals(Map.of("a", 1), mapper.readValue("{\"a\":1} trailing", Map.class));
            assertEquals(0, mapper.readValue("{\"n\":null}", Prim.class).n);
            assertThrows(JacksonException.class, () -> mapper.readValue("{\"n\":1,\"unknown\":2}", Prim.class));
            assertEquals(Double.class, mapper.readValue("1.50", Object.class).getClass());
        }
    }

    @Test
    void isoDateMapperWritesInstantsAsIsoStrings() {
        Instant instant = Instant.parse("2026-01-02T03:04:05.123Z");
        assertEquals("\"2026-01-02T03:04:05.123Z\"", JacksonConfig.isoDateMapper().writeValueAsString(instant));
        assertEquals("1767323045.123000000", JacksonConfig.jsonMapper().writeValueAsString(instant));
    }

    @Test
    void cborMapperReadsBackWhatItWrites() {
        ObjectMapper cbor = JacksonConfig.cborMapperBuilder().build();
        byte[] written = cbor.writeValueAsBytes(new Ordered());
        assertEquals(Map.of("zeta", "z", "alpha", "a", "color", "RED"), cbor.readValue(written, Map.class));
    }

    public enum Color {
        RED, GREEN;

        @Override
        public String toString() {
            return name().toLowerCase();
        }
    }

    public static class Ordered {
        public String zeta = "z";
        public String alpha = "a";
        public Color color = Color.RED;
    }

    public static class Prim {
        public int n;
    }

    private static void assertRoundTrips(ObjectMapper mapper) {
        JsonNode nested = nested();
        byte[] written = assertDoesNotThrow(() -> mapper.writeValueAsBytes(nested));
        JsonNode read = assertDoesNotThrow(() -> mapper.readTree(written));
        assertEquals(nested, read);
    }

    private static JsonNode nested() {
        ArrayNode root = JsonNodeFactory.instance.arrayNode();
        ArrayNode current = root;
        for (int i = 1; i < DEPTH; i++) {
            current = current.addArray();
        }
        current.add("leaf");
        return root;
    }
}
