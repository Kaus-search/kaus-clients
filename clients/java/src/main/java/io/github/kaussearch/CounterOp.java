package io.github.kaussearch;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One in-place counter mutation: the hot path, applied with no read, no
 * merge, no reindex and no commit, and read live during scoring. This is the
 * engine's reason to exist.
 *
 * <pre>{@code
 * kaus.counters("posts", "p1", List.of(CounterOp.incr("likes", 1)));
 * }</pre>
 *
 * <p>Counters are declared in the schema. Incrementing a name the schema does
 * not list is a 400, not an implicit create — see
 * {@link IndexSchema#counter}.
 *
 * <p>Note the singular {@code value} of {@link #set} against the plural
 * {@code values} of the set operations: the server reads one or the other by
 * the {@code kind} tag.
 */
public final class CounterOp implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private CounterOp(String kind) {
        body.put("kind", kind);
    }

    private CounterOp put(String k, Object v) {
        body.put(k, v);
        return this;
    }

    @Override
    public Object toJson() {
        return body;
    }

    @Override
    public String toString() {
        return Json.encode(body);
    }

    /** Adds to a counter. The common case: a like, a view. */
    public static CounterOp incr(String name, double by) {
        return new CounterOp("incr").put("name", name).put("by", by);
    }

    /** Sets a counter to a value. */
    public static CounterOp set(String name, double value) {
        return new CounterOp("set").put("name", name).put("value", value);
    }

    /** Adds to an {@code i64_set} counter. */
    public static CounterOp addToSet(String name, List<Long> values) {
        return new CounterOp("add_to_set").put("name", name).put("values", values);
    }

    /** Removes from an {@code i64_set} counter. */
    public static CounterOp removeFromSet(String name, List<Long> values) {
        return new CounterOp("remove_from_set").put("name", name).put("values", values);
    }

    /** Bounds an {@code i64_set} counter's size, dropping the oldest entries. */
    public static CounterOp trimSet(String name, int max) {
        return new CounterOp("trim_set").put("name", name).put("max", max);
    }

    /** An operation this class does not model. The map is sent as it stands. */
    public static CounterOp raw(Map<String, Object> op) {
        CounterOp c = new CounterOp("");
        c.body.clear();
        c.body.putAll(op);
        return c;
    }
}
