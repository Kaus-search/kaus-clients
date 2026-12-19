package io.github.kaussearch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JsonTest {

    @Test
    void objectsKeepTheirOrder() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("b", 1);
        m.put("a", 2);
        assertEquals("{\"b\":1,\"a\":2}", Json.encode(m));
        assertEquals(List.of("b", "a"), new ArrayList<>(Json.decodeObject("{\"b\":1,\"a\":2}").keySet()));
    }

    @Test
    void stringsEscapeWhatTheyMust() {
        assertEquals("\"a\\\"b\"", Json.encode("a\"b"));
        assertEquals("\"a\\\\b\"", Json.encode("a\\b"));
        assertEquals("\"a\\nb\"", Json.encode("a\nb"));
        assertEquals("\"\\u0000\"", Json.encode("\u0000"));
        assertEquals("\"\\u001f\"", Json.encode("\u001f"));
        // Not everything: a non-ASCII character is sent as itself, because
        // the body is UTF-8 and escaping it would only make it longer.
        assertEquals("\"né\"", Json.encode("né"));
        assertEquals("\"🙂\"", Json.encode("🙂"));
    }

    @Test
    void stringsRoundTripThroughEveryEscape() {
        String s = "quote \" backslash \\ newline \n tab \t nul \u0000 é 🙂 \u2028";
        assertEquals(s, Json.decode(Json.encode(s)));
    }

    @Test
    void aSurrogatePairDecodesAsOneCharacter() {
        assertEquals("🙂", Json.decode("\"\\ud83d\\ude42\""));
        assertEquals("a/b", Json.decode("\"a\\/b\""));
    }

    @Test
    void integersStayIntegers() {
        // A version that came back as 3 must not become 3.0: it is a counter,
        // and the next if_version would not match.
        assertInstanceOf(Long.class, Json.decode("3"));
        assertEquals(3L, Json.decode("3"));
        assertInstanceOf(Double.class, Json.decode("3.0"));
        assertInstanceOf(Double.class, Json.decode("3e2"));
        assertEquals(-17L, Json.decode("-17"));
        assertEquals(9007199254740993L, Json.decode("9007199254740993"));
    }

    @Test
    void anIntegerTooWideForALongFallsBackToADouble() {
        Object v = Json.decode("123456789012345678901234567890");
        assertInstanceOf(Double.class, v);
        assertEquals(1.2345678901234568e29, (Double) v, 1e14);
    }

    @Test
    void wholeDoublesKeepTheirPoint() {
        // The server reads a counter's value as f64, and some of its ops
        // reject an integer there.
        assertEquals("1.0", Json.encode(1.0));
        assertEquals("{\"by\":1.0}", Json.encode(Map.of("by", 1.0d)));
    }

    @Test
    void thereIsNoNaN() {
        assertThrows(IllegalArgumentException.class, () -> Json.encode(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> Json.encode(Double.POSITIVE_INFINITY));
    }

    @Test
    void arraysOfPrimitivesEncode() {
        assertEquals("[1,2,3]", Json.encode(new int[] {1, 2, 3}));
        assertEquals("[1,2,3]", Json.encode(new long[] {1, 2, 3}));
        assertEquals("[0.5,1.5]", Json.encode(new double[] {0.5, 1.5}));
        assertEquals("[0.5,1.5]", Json.encode(new float[] {0.5f, 1.5f}));
        assertEquals("[\"a\",null]", Json.encode(new Object[] {"a", null}));
    }

    @Test
    void nullsAndBooleansRoundTrip() {
        assertEquals("null", Json.encode(null));
        assertNull(Json.decode("null"));
        assertEquals(Boolean.TRUE, Json.decode("true"));
        assertEquals(Boolean.FALSE, Json.decode("false"));
        assertEquals("[null,true]", Json.encode(java.util.Arrays.asList(null, true)));
    }

    @Test
    void whitespaceIsSkipped() {
        assertEquals(Map.of("a", 1L), Json.decode("  {\n \"a\" : 1 \t}  "));
        assertEquals(List.of(1L, 2L), Json.decode(" [ 1 , 2 ] "));
        assertEquals(Map.of(), Json.decode("{}"));
        assertEquals(List.of(), Json.decode("[]"));
    }

    @Test
    void malformedTextIsRefused() {
        for (String bad : List.of("{", "[", "{\"a\"}", "{\"a\":}", "[1,]", "tru",
                "\"unterminated", "{\"a\":1}x", "", "  ", "01x", "\"\\q\"", "\"\\u12\"")) {
            assertThrows(DecodeException.class, () -> Json.decode(bad), "accepted " + bad);
        }
    }

    @Test
    void anUnescapedControlCharacterIsRefused() {
        assertThrows(DecodeException.class, () -> Json.decode("\"a\nb\""));
    }

    @Test
    void deepNestingIsRefusedRatherThanOverflowingTheStack() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 5000; i++) b.append('[');
        for (int i = 0; i < 5000; i++) b.append(']');
        assertThrows(DecodeException.class, () -> Json.decode(b.toString()));

        List<Object> deep = new ArrayList<>();
        List<Object> cur = deep;
        for (int i = 0; i < 400; i++) {
            List<Object> next = new ArrayList<>();
            cur.add(next);
            cur = next;
        }
        assertThrows(IllegalArgumentException.class, () -> Json.encode(deep));
    }

    @Test
    void anUnknownTypeIsRefusedRatherThanStringified() {
        // toString() on an arbitrary object would produce a document that
        // parsed and meant nothing.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Json.encode(new Object()));
        assertTrue(e.getMessage().contains("cannot encode"), e.getMessage());
    }

    @Test
    void writablesNestInsideMaps() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("query", Query.match("title", "hobbit"));
        assertEquals("{\"query\":{\"type\":\"match\",\"field\":\"title\",\"text\":\"hobbit\"}}",
                Json.encode(m));
    }

    @Test
    void theAccessorsCopeWithEitherNumberType() {
        assertEquals(3L, Json.asLong(3L));
        assertEquals(3L, Json.asLong(3.7));
        assertEquals(0L, Json.asLong(null));
        assertEquals(0L, Json.asLong("3"));
        assertEquals(3.5, Json.asDouble(3.5));
        assertEquals(3.0, Json.asDouble(3L));
        assertEquals("", Json.asStringOrEmpty(null));
        assertNull(Json.asString(7L));
        assertEquals(List.of(), Json.asList(null));
        assertNull(Json.asMap("not a map"));
    }
}
