package io.github.kaussearch;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One field-level update operation.
 *
 * <p>An update is a list of these, not a replacement document. The server
 * reads a {@code "kind"} tag and the payload key differs by kind — {@code set}
 * takes {@code value}, {@code incr} takes {@code by}, the list operations take
 * {@code values} — so a hand-built map is easy to get wrong in a way that is a
 * 400 rather than a compile error.
 *
 * <pre>{@code
 * kaus.update("posts", "p1", List.of(
 *         UpdateOp.set("title", "a new title"),
 *         UpdateOp.appendUnique("tags", List.of("rust"))));
 * }</pre>
 */
public final class UpdateOp implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private UpdateOp(String kind) {
        body.put("kind", kind);
    }

    private UpdateOp put(String k, Object v) {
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

    /** Sets a field, replacing whatever is there. */
    public static UpdateOp set(String field, Object value) {
        return new UpdateOp("set").put("field", field).put("value", value);
    }

    /** Sets a field only when it is currently absent or null. */
    public static UpdateOp setIfAbsent(String field, Object value) {
        return new UpdateOp("set_if_absent").put("field", field).put("value", value);
    }

    /** Removes a field. */
    public static UpdateOp unset(String field) {
        return new UpdateOp("unset").put("field", field);
    }

    /**
     * Adds to a numeric field.
     *
     * <p>This is a field, not a counter. A counter is the column mutated in
     * place that costs no read, no merge, no reindex and no commit; this
     * rewrites the document. See {@link CounterOp#incr}.
     */
    public static UpdateOp incr(String field, double by) {
        return new UpdateOp("incr").put("field", field).put("by", by);
    }

    /** Appends to a multi-valued field, skipping values already present. */
    public static UpdateOp appendUnique(String field, List<?> values) {
        return new UpdateOp("append_unique").put("field", field).put("values", values);
    }

    /** Appends to a multi-valued field, skipping values already present. */
    public static UpdateOp appendUnique(String field, Object... values) {
        return appendUnique(field, Arrays.asList(values));
    }

    /** Removes values from a multi-valued field. */
    public static UpdateOp removeValues(String field, List<?> values) {
        return new UpdateOp("remove_values").put("field", field).put("values", values);
    }

    /** Removes values from a multi-valued field. */
    public static UpdateOp removeValues(String field, Object... values) {
        return removeValues(field, Arrays.asList(values));
    }

    /** Keeps at most {@code max} values, dropping the oldest first. */
    public static UpdateOp trim(String field, int max) {
        return new UpdateOp("trim").put("field", field).put("max", max);
    }

    /** An operation this class does not model. The map is sent as it stands. */
    public static UpdateOp raw(Map<String, Object> op) {
        UpdateOp u = new UpdateOp("");
        u.body.clear();
        u.body.putAll(op);
        return u;
    }
}
