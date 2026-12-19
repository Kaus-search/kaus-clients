package io.github.kaussearch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An index's declared shape.
 *
 * <pre>{@code
 * IndexSchema schema = IndexSchema.of()
 *         .idField("id")
 *         .field(FieldDef.keyword("id"))
 *         .field(FieldDef.text("title"))
 *         .field(FieldDef.i64("year").fast(true))
 *         .counter(CounterDef.i64("likes").defaultValue(0));
 * }</pre>
 */
public final class IndexSchema implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private IndexSchema() {}

    /** An empty schema, to be filled in. */
    public static IndexSchema of() {
        return new IndexSchema();
    }

    /** A schema from a map you built yourself. */
    public static IndexSchema raw(Map<String, Object> schema) {
        IndexSchema s = new IndexSchema();
        s.body.putAll(schema);
        return s;
    }

    @Override
    public Object toJson() {
        return body;
    }

    @Override
    public String toString() {
        return Json.encode(body);
    }

    /** This schema as a mutable map. */
    public Map<String, Object> asMap() {
        return body;
    }

    /** The index's own name. The client sets it from the method argument when it is absent. */
    public IndexSchema name(String name) {
        body.put("name", name);
        return this;
    }

    /** Which field carries the document id. */
    public IndexSchema idField(String field) {
        body.put("id_field", field);
        return this;
    }

    @SuppressWarnings("unchecked")
    private List<Object> slot(String key) {
        return (List<Object>) body.computeIfAbsent(key, k -> new ArrayList<>());
    }

    /** Adds a field. */
    public IndexSchema field(FieldDef... fields) {
        slot("fields").addAll(Arrays.asList(fields));
        return this;
    }

    /** Adds a counter. */
    public IndexSchema counter(CounterDef... counters) {
        slot("counters").addAll(Arrays.asList(counters));
        return this;
    }

    /** Adds a named analyzer, which a text field can then call for by name. */
    public IndexSchema analyzer(AnalyzerDef... analyzers) {
        slot("analyzers").addAll(Arrays.asList(analyzers));
        return this;
    }

    /**
     * Names the field a streaming index is sliced by.
     *
     * A performance choice with a sharp edge: the server's own docs say the
     * curves do not cross, so do not reach for it without reading
     * {@code docs/streaming.md} first.
     */
    public IndexSchema streaming(String field) {
        body.put("streaming", field);
        return this;
    }

    /** How often the index commits, in milliseconds. */
    public IndexSchema commitIntervalMs(int ms) {
        body.put("commit_interval_ms", ms);
        return this;
    }

    /** How many shards. */
    public IndexSchema shards(int shards) {
        body.put("shards", shards);
        return this;
    }

    /** Which field decides a document's shard. */
    public IndexSchema routingField(String field) {
        body.put("routing_field", field);
        return this;
    }

    /** Where each shard lives. */
    public IndexSchema shardNodes(List<?> nodes) {
        body.put("shard_nodes", nodes);
        return this;
    }

    /** Any setting this class does not model. */
    public IndexSchema with(String key, Object value) {
        body.put(key, value);
        return this;
    }
}
