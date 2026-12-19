package io.github.kaussearch;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One line of a bulk request.
 *
 * <p>Kaus bulk is <em>one tagged object per line</em>, not the
 * action-then-source pair Elasticsearch uses:
 *
 * <pre>{@code
 * {"op":"index","doc":{"id":"1","title":"The Hobbit"}}
 * {"op":"delete","id":"2"}
 * }</pre>
 *
 * <p>A bulk request answers 200 even when lines failed. Each item carries its
 * own {@code status}; see {@link BulkResponse#failures()}.
 */
public final class BulkOp implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private BulkOp(String op) {
        body.put("op", op);
    }

    private BulkOp put(String k, Object v) {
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

    /** Index a document. */
    public static BulkOp index(Map<String, Object> doc) {
        return new BulkOp("index").put("doc", doc);
    }

    /** Index a document, failing unless it is at this version. 0 means it must not exist. */
    public static BulkOp index(Map<String, Object> doc, long ifVersion) {
        return index(doc).put("if_version", ifVersion);
    }

    /** Apply field-level operations to one document. */
    public static BulkOp update(String id, List<UpdateOp> ops) {
        return new BulkOp("update").put("id", id).put("ops", ops);
    }

    /** Apply field-level operations, creating {@code upsert} if no document exists. */
    public static BulkOp update(String id, List<UpdateOp> ops, Map<String, Object> upsert) {
        return update(id, ops).put("upsert", upsert);
    }

    /** Apply in-place counter operations. */
    public static BulkOp counters(String id, List<CounterOp> ops) {
        return new BulkOp("counters").put("id", id).put("ops", ops);
    }

    /** Delete a document. */
    public static BulkOp delete(String id) {
        return new BulkOp("delete").put("id", id);
    }

    /** Delete every document matching a query. */
    public static BulkOp deleteByQuery(Query query) {
        return new BulkOp("delete_by_query").put("query", query);
    }

    /**
     * Write a document-store record without indexing it.
     *
     * <p>The payload key is {@code value}, not {@code doc}: an indexed
     * document and a document-store record are different things to the
     * server, and only the former is a {@code Document}.
     */
    public static BulkOp docPut(String id, Object value) {
        return new BulkOp("doc_put").put("id", id).put("value", value);
    }

    /** Write a document-store record, failing unless it is at this version. */
    public static BulkOp docPut(String id, Object value, long ifVersion) {
        return docPut(id, value).put("if_version", ifVersion);
    }

    /** Delete a document-store record without touching the index. */
    public static BulkOp docDelete(String id) {
        return new BulkOp("doc_delete").put("id", id);
    }

    /** An operation this class does not model. The map is sent as it stands. */
    public static BulkOp raw(Map<String, Object> op) {
        BulkOp b = new BulkOp("");
        b.body.clear();
        b.body.putAll(op);
        return b;
    }
}
