package io.github.kaussearch;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The JSON codec this client uses, and the reason it has no dependencies.
 *
 * <p>A search client is a thing you add to an application that already has
 * opinions. Jackson is the most common of those opinions and the most common
 * source of version conflicts in a Java classpath, so this client brings its
 * own few hundred lines rather than a transitive dependency you have to
 * mediate. It is public because you get decoded documents as plain
 * {@code Map}s and {@code List}s and will sometimes want to encode one back.
 *
 * <p>The mapping is the obvious one:
 *
 * <table border="1">
 * <caption>JSON to Java</caption>
 * <tr><th>JSON</th><th>Java</th></tr>
 * <tr><td>object</td><td>{@link LinkedHashMap}, in document order</td></tr>
 * <tr><td>array</td><td>{@link ArrayList}</td></tr>
 * <tr><td>string</td><td>{@link String}</td></tr>
 * <tr><td>number</td><td>{@link Long} when it is an integer that fits,
 *                        otherwise {@link Double}</td></tr>
 * <tr><td>true/false</td><td>{@link Boolean}</td></tr>
 * <tr><td>null</td><td>{@code null}</td></tr>
 * </table>
 *
 * <p>Integers decode as {@code Long} rather than {@code Double} because
 * {@code version} and {@code offset} are counters that must not acquire a
 * {@code .0}, and because a document id that arrived as a number should
 * round-trip unchanged. Use {@link #asLong} and {@link #asDouble} when you
 * do not want to care which one a field happens to be.
 */
public final class Json {

    private Json() {}

    /** Depth beyond which a document is refused, so a hostile body cannot
     *  exhaust the stack. */
    static final int MAX_DEPTH = 200;

    /**
     * Something that knows its own JSON shape. The builder types in this
     * package implement it, so you can nest a {@link Query} inside a map and
     * encode the map.
     */
    public interface Writable {
        /** This value as maps, lists, strings, numbers, booleans and null. */
        Object toJson();
    }

    // ---------------------------------------------------------------- encode

    /** Encodes a value as JSON text. */
    public static String encode(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value, 0);
        return out.toString();
    }

    private static void write(StringBuilder out, Object v, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("JSON nested deeper than " + MAX_DEPTH);
        }
        if (v == null) {
            out.append("null");
        } else if (v instanceof Writable w) {
            write(out, w.toJson(), depth + 1);
        } else if (v instanceof String s) {
            writeString(out, s);
        } else if (v instanceof Boolean b) {
            out.append(b.booleanValue() ? "true" : "false");
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException("JSON has no " + d);
            }
            // A whole double still has to keep its ".0": the server reads
            // counter values as f64 and an integer there is a different
            // JSON type, which some of its ops reject.
            out.append(Double.toString(d));
        } else if (v instanceof Number n) {
            out.append(n.toString());
        } else if (v instanceof Character c) {
            writeString(out, c.toString());
        } else if (v instanceof Map<?, ?> m) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() == null) {
                    throw new IllegalArgumentException("JSON object key is null");
                }
                if (!first) out.append(',');
                first = false;
                writeString(out, e.getKey().toString());
                out.append(':');
                write(out, e.getValue(), depth + 1);
            }
            out.append('}');
        } else if (v instanceof Collection<?> c) {
            out.append('[');
            boolean first = true;
            for (Object e : c) {
                if (!first) out.append(',');
                first = false;
                write(out, e, depth + 1);
            }
            out.append(']');
        } else if (v instanceof Object[] a) {
            out.append('[');
            for (int i = 0; i < a.length; i++) {
                if (i > 0) out.append(',');
                write(out, a[i], depth + 1);
            }
            out.append(']');
        } else if (v instanceof long[] a) {
            out.append('[');
            for (int i = 0; i < a.length; i++) {
                if (i > 0) out.append(',');
                out.append(a[i]);
            }
            out.append(']');
        } else if (v instanceof int[] a) {
            out.append('[');
            for (int i = 0; i < a.length; i++) {
                if (i > 0) out.append(',');
                out.append(a[i]);
            }
            out.append(']');
        } else if (v instanceof double[] a) {
            out.append('[');
            for (int i = 0; i < a.length; i++) {
                if (i > 0) out.append(',');
                write(out, a[i], depth + 1);
            }
            out.append(']');
        } else if (v instanceof float[] a) {
            out.append('[');
            for (int i = 0; i < a.length; i++) {
                if (i > 0) out.append(',');
                write(out, (double) a[i], depth + 1);
            }
            out.append(']');
        } else {
            throw new IllegalArgumentException(
                    "cannot encode " + v.getClass().getName() + " as JSON; "
                            + "pass a Map, a List, a String, a Number, a Boolean, "
                            + "an array, or a Json.Writable");
        }
    }

    private static void writeString(StringBuilder out, String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    // ---------------------------------------------------------------- decode

    /**
     * Parses JSON text.
     *
     * @throws DecodeException if the text is not one well-formed JSON value
     */
    public static Object decode(String text) {
        Parser p = new Parser(text);
        p.skipWhitespace();
        Object v = p.value(0);
        p.skipWhitespace();
        if (!p.atEnd()) {
            throw p.fail("trailing text after the JSON value");
        }
        return v;
    }

    /** Parses JSON text that must be an object. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> decodeObject(String text) {
        Object v = decode(text);
        if (!(v instanceof Map)) {
            throw new DecodeException("expected a JSON object, got "
                    + (v == null ? "null" : v.getClass().getSimpleName()));
        }
        return (Map<String, Object>) v;
    }

    private static final class Parser {
        private final String s;
        private int i;

        Parser(String s) { this.s = s; }

        boolean atEnd() { return i >= s.length(); }

        DecodeException fail(String what) {
            return new DecodeException(what + " at offset " + i);
        }

        void skipWhitespace() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++;
                else break;
            }
        }

        Object value(int depth) {
            if (depth > MAX_DEPTH) throw fail("nested deeper than " + MAX_DEPTH);
            if (atEnd()) throw fail("expected a value");
            char c = s.charAt(i);
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        Object literal(String word, Object v) {
            if (!s.startsWith(word, i)) throw fail("expected " + word);
            i += word.length();
            return v;
        }

        Map<String, Object> object(int depth) {
            i++; // {
            Map<String, Object> m = new LinkedHashMap<>();
            skipWhitespace();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (true) {
                skipWhitespace();
                if (atEnd() || s.charAt(i) != '"') throw fail("expected a key");
                String k = string();
                skipWhitespace();
                if (atEnd() || s.charAt(i) != ':') throw fail("expected ':'");
                i++;
                skipWhitespace();
                m.put(k, value(depth + 1));
                skipWhitespace();
                if (atEnd()) throw fail("unterminated object");
                char c = s.charAt(i);
                if (c == ',') { i++; continue; }
                if (c == '}') { i++; return m; }
                throw fail("expected ',' or '}'");
            }
        }

        List<Object> array(int depth) {
            i++; // [
            List<Object> l = new ArrayList<>();
            skipWhitespace();
            if (i < s.length() && s.charAt(i) == ']') { i++; return l; }
            while (true) {
                skipWhitespace();
                l.add(value(depth + 1));
                skipWhitespace();
                if (atEnd()) throw fail("unterminated array");
                char c = s.charAt(i);
                if (c == ',') { i++; continue; }
                if (c == ']') { i++; return l; }
                throw fail("expected ',' or ']'");
            }
        }

        String string() {
            i++; // opening quote
            StringBuilder b = new StringBuilder();
            while (true) {
                if (atEnd()) throw fail("unterminated string");
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') {
                    if (c < 0x20) throw fail("unescaped control character in string");
                    b.append(c);
                    continue;
                }
                if (atEnd()) throw fail("unterminated escape");
                char e = s.charAt(i++);
                switch (e) {
                    case '"' -> b.append('"');
                    case '\\' -> b.append('\\');
                    case '/' -> b.append('/');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) throw fail("truncated \\u escape");
                        String hex = s.substring(i, i + 4);
                        int cp;
                        try {
                            cp = Integer.parseInt(hex, 16);
                        } catch (NumberFormatException ex) {
                            throw fail("bad \\u escape");
                        }
                        i += 4;
                        // A surrogate pair is two escapes. Appending both
                        // halves is right: a Java String is UTF-16, so the
                        // pair is already the encoding we want.
                        b.append((char) cp);
                    }
                    default -> throw fail("unknown escape \\" + e);
                }
            }
        }

        Object number() {
            int start = i;
            if (i < s.length() && s.charAt(i) == '-') i++;
            boolean digits = false;
            while (i < s.length() && isDigit(s.charAt(i))) { i++; digits = true; }
            boolean integral = true;
            if (i < s.length() && s.charAt(i) == '.') {
                integral = false;
                i++;
                while (i < s.length() && isDigit(s.charAt(i))) i++;
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                integral = false;
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                while (i < s.length() && isDigit(s.charAt(i))) i++;
            }
            if (!digits) throw fail("expected a number");
            String raw = s.substring(start, i);
            if (integral) {
                try {
                    return Long.valueOf(raw);
                } catch (NumberFormatException ignored) {
                    // Wider than a long. Falling through to double loses
                    // precision, which is better than refusing to read a
                    // document the server was willing to store.
                }
            }
            try {
                return Double.valueOf(raw);
            } catch (NumberFormatException ex) {
                throw fail("bad number " + raw);
            }
        }

        private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }
    }

    // --------------------------------------------------------------- helpers

    /** The value at {@code key}, or {@code null}. */
    public static Object get(Map<String, Object> m, String key) {
        return m == null ? null : m.get(key);
    }

    /** A number field as a long, whichever JSON type it arrived as. 0 if absent. */
    public static long asLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        return 0L;
    }

    /** A number field as a double, whichever JSON type it arrived as. 0 if absent. */
    public static double asDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        return 0.0;
    }

    /** A boolean field, false if absent or not a boolean. */
    public static boolean asBool(Object v) {
        return v instanceof Boolean b && b;
    }

    /** A string field, or null. */
    public static String asString(Object v) {
        return v instanceof String s ? s : null;
    }

    /** A string field, or {@code ""}. */
    public static String asStringOrEmpty(Object v) {
        return v instanceof String s ? s : "";
    }

    /** An int field, 0 if absent. */
    public static int asInt(Object v) {
        return (int) asLong(v);
    }

    /** An object field as a map, or null. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object v) {
        return v instanceof Map ? (Map<String, Object>) v : null;
    }

    /** An array field as a list, or an empty list. */
    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object v) {
        return v instanceof List ? (List<Object>) v : List.of();
    }
}
