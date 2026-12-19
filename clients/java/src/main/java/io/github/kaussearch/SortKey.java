package io.github.kaussearch;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One level of an explicit sort.
 *
 * <p>Direction is {@code desc: true|false}, <em>not</em> {@code order:
 * "asc"|"desc"}. This matters more than it looks: the server notes unread
 * keys and drops them, so a sort written the Elasticsearch way returns 200
 * with ascending results and no warning at all. Build these with
 * {@link #byField}, {@link #byScore} and {@link #byExpr} so the shape cannot
 * be wrong.
 *
 * <p>{@code field} is always sent, because the server requires it. An
 * expression sort is the field {@code "_expr"} with {@code expr} set, not an
 * absent field.
 */
public final class SortKey implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private SortKey(String field, boolean desc) {
        body.put("field", field);
        body.put("desc", desc);
    }

    @Override
    public Object toJson() {
        return body;
    }

    @Override
    public String toString() {
        return Json.encode(body);
    }

    /** Sorts by a field. The field needs {@code fast: true} in the schema. */
    public static SortKey byField(String field, boolean desc) {
        return new SortKey(field, desc);
    }

    /** Sorts by relevance, which is also what a search with no sort does. */
    public static SortKey byScore(boolean desc) {
        return new SortKey("_score", desc);
    }

    /**
     * Sorts by a compiled expression over fast fields, live counters,
     * per-request parameters and {@code now()}.
     *
     * <pre>{@code SortKey.byExpr("counter(\"likes\")", true)}</pre>
     */
    public static SortKey byExpr(String expr, boolean desc) {
        SortKey k = new SortKey("_expr", desc);
        k.body.put("expr", expr);
        return k;
    }

    /** Put documents that have no value for this field at the end. */
    public SortKey missingLast(boolean missingLast) {
        body.put("missing_last", missingLast);
        return this;
    }
}
