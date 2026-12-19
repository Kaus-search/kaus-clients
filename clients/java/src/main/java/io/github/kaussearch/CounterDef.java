package io.github.kaussearch;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One counter: a column outside the inverted index, mutated in place. A like
 * or a view costs no read, no merge, no reindex and no commit, and it is read
 * live during scoring.
 *
 * <p>Counters are declared, like fields. {@link CounterOp#incr} on a name the
 * schema does not list is a 400, not an implicit create.
 */
public final class CounterDef implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private CounterDef(String name, String type) {
        body.put("name", name);
        body.put("type", type);
    }

    @Override
    public Object toJson() {
        return body;
    }

    @Override
    public String toString() {
        return Json.encode(body);
    }

    /** A 64-bit integer counter. */
    public static CounterDef i64(String name) {
        return new CounterDef(name, "i64");
    }

    /** A 64-bit float counter. */
    public static CounterDef f64(String name) {
        return new CounterDef(name, "f64");
    }

    /**
     * A bounded set of 64-bit integers, supporting append-if-absent and
     * remove. Meant for small sets — viewer ids, recent timestamps — not for
     * unbounded growth.
     */
    public static CounterDef i64Set(String name) {
        return new CounterDef(name, "i64_set");
    }

    /** The value a document starts at. */
    public CounterDef defaultValue(double value) {
        body.put("default", value);
        return this;
    }
}
