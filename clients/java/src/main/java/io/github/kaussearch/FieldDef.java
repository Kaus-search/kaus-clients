package io.github.kaussearch;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One field in a schema. Kaus has no dynamic mapping: a field whose type
 * depends on whichever document happened to arrive first is an operational
 * hazard, so every field is declared.
 *
 * <pre>{@code
 * FieldDef.text("title").fast(false),
 * FieldDef.keyword("tags").multi(true).fast(true),
 * FieldDef.i64("year").fast(true),
 * FieldDef.denseVector("embedding", 384)
 * }</pre>
 *
 * <p>Two defaults catch people out. {@code fast} is <em>false</em>, and
 * sorting, aggregating and reading a field inside a ranking expression all
 * need it. {@code multi} is false, and a field given an array without it is a
 * 400: <em>field `tags` is not multi-valued but got an array</em>. A
 * {@code dense_vector} is implicitly multi-valued and must not set it.
 */
public final class FieldDef implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private FieldDef(String name, String type) {
        body.put("name", name);
        body.put("type", type);
    }

    private FieldDef put(String k, Object v) {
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

    /** Analysed full text, with the {@code standard} analyzer. */
    public static FieldDef text(String name) {
        return new FieldDef(name, "text");
    }

    /** Analysed full text with a named analyzer from the server's registry. */
    public static FieldDef text(String name, String analyzer) {
        return new FieldDef(name, "text").put("analyzer", analyzer);
    }

    /** Verbatim string: no analysis, exact terms. */
    public static FieldDef keyword(String name) {
        return new FieldDef(name, "keyword");
    }

    /** Signed 64-bit integer. */
    public static FieldDef i64(String name) {
        return new FieldDef(name, "i64");
    }

    /** Unsigned 64-bit integer. */
    public static FieldDef u64(String name) {
        return new FieldDef(name, "u64");
    }

    /** 64-bit float. */
    public static FieldDef f64(String name) {
        return new FieldDef(name, "f64");
    }

    /** Boolean. */
    public static FieldDef bool(String name) {
        return new FieldDef(name, "bool");
    }

    /** Epoch milliseconds. */
    public static FieldDef date(String name) {
        return new FieldDef(name, "date");
    }

    /** Stored, not indexed: arbitrary JSON carried along with the document. */
    public static FieldDef json(String name) {
        return new FieldDef(name, "json");
    }

    /**
     * A fixed-length vector of 32-bit floats, for similarity search with
     * {@link Query#knn}. Every document's vector must have exactly
     * {@code dims} values, and so must a query's.
     *
     * @param similarity {@code cosine} (the default), {@code dot_product} or {@code l2}
     */
    public static FieldDef denseVector(String name, int dims, String similarity) {
        return new FieldDef(name, "dense_vector").put("dims", dims).put("similarity", similarity);
    }

    /** A dense vector scored by cosine similarity, the usual choice for text embeddings. */
    public static FieldDef denseVector(String name, int dims) {
        return new FieldDef(name, "dense_vector").put("dims", dims);
    }

    /** Index shingles and edge n-grams, enabling search-as-you-type. Text fields only. */
    public FieldDef searchAsYouType(boolean on) {
        return put("search_as_you_type", on);
    }

    /** Record term positions. Phrase and phrase-prefix queries need them. Defaults to true. */
    public FieldDef positions(boolean on) {
        return put("positions", on);
    }

    /** Also index a folded form, for case-insensitive term, prefix and regexp queries. Keyword fields only. */
    public FieldDef lowercase(boolean on) {
        return put("lowercase", on);
    }

    /** Return the field in {@code source}. Defaults to true. */
    public FieldDef stored(boolean on) {
        return put("stored", on);
    }

    /** Make the field searchable. Defaults to true. */
    public FieldDef indexed(boolean on) {
        return put("indexed", on);
    }

    /**
     * Keep a columnar copy. Sorting, aggregating and expression ranking all
     * need it, and it defaults to <em>false</em>.
     */
    public FieldDef fast(boolean on) {
        return put("fast", on);
    }

    /** Allow several values per document. Defaults to false; an array without it is a 400. */
    public FieldDef multi(boolean on) {
        return put("multi", on);
    }

    /** Any setting this class does not model. */
    public FieldDef with(String key, Object value) {
        return put(key, value);
    }
}
