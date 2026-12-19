package io.github.kaussearch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A search body.
 *
 * <pre>{@code
 * SearchResponse r = kaus.search("books", SearchRequest.of()
 *         .query(Query.match("title", "hobbit"))
 *         .size(20)
 *         .sort(SortKey.byField("year", true)));
 * }</pre>
 *
 * <p>Only what you set is sent. That is deliberate: {@code size} defaults to
 * 10 on the server, and a client that always sent a zero would turn every
 * search that forgot to ask for a page into one that returns nothing.
 *
 * <p>A key the server does not recognise is <em>noted and dropped</em>, not
 * refused. {@link #with} is the escape hatch for a server newer than this
 * client, but a typo there costs you a silent wrong answer rather than a 400.
 */
public final class SearchRequest implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private SearchRequest() {}

    /** An empty search: {@code match_all}, the first ten hits by score. */
    public static SearchRequest of() {
        return new SearchRequest();
    }

    /** A search for one query, with everything else left at the server's defaults. */
    public static SearchRequest of(Query query) {
        return new SearchRequest().query(query);
    }

    /** A search body you built yourself. */
    public static SearchRequest raw(Map<String, Object> request) {
        SearchRequest r = new SearchRequest();
        r.body.putAll(request);
        return r;
    }

    @Override
    public Object toJson() {
        return body;
    }

    @Override
    public String toString() {
        return Json.encode(body);
    }

    /** This request as a mutable map. */
    public Map<String, Object> asMap() {
        return body;
    }

    /** What to match. Defaults to {@code match_all}. */
    public SearchRequest query(Query query) {
        body.put("query", query);
        return this;
    }

    /** How many hits to skip. */
    public SearchRequest from(int from) {
        body.put("from", from);
        return this;
    }

    /** How many hits to return. The server's default is 10. */
    public SearchRequest size(int size) {
        body.put("size", size);
        return this;
    }

    /** Sort levels, applied in order. With none, hits come back by score. */
    public SearchRequest sort(SortKey... keys) {
        slot("sort").addAll(Arrays.asList(keys));
        return this;
    }

    /** One hit per value of a field. */
    public SearchRequest collapse(Collapse collapse) {
        body.put("collapse", collapse);
        return this;
    }

    /** Adds a named aggregation. */
    @SuppressWarnings("unchecked")
    public SearchRequest agg(String name, Agg agg) {
        ((Map<String, Object>) body.computeIfAbsent("aggs", k -> new LinkedHashMap<String, Object>()))
                .put(name, agg);
        return this;
    }

    /** All the aggregations at once, as a map you built yourself. */
    public SearchRequest aggs(Map<String, ?> aggs) {
        body.put("aggs", aggs);
        return this;
    }

    /** Which stored fields to return. With none, the whole source comes back. */
    public SearchRequest source(String... fields) {
        body.put("source", Arrays.asList(fields));
        return this;
    }

    /** Fields to leave out, applied after {@link #source}. A field named in both is excluded. */
    public SearchRequest sourceExclude(String... fields) {
        body.put("source_exclude", Arrays.asList(fields));
        return this;
    }

    /** Parameters visible to ranking and filter expressions through {@code param("name")}. */
    public SearchRequest params(Map<String, ?> params) {
        body.put("params", params);
        return this;
    }

    /** One parameter visible to ranking and filter expressions. */
    @SuppressWarnings("unchecked")
    public SearchRequest param(String name, Object value) {
        ((Map<String, Object>) body.computeIfAbsent("params", k -> new LinkedHashMap<String, Object>()))
                .put(name, value);
        return this;
    }

    /**
     * A second ranking pass over the top {@code window} of the first.
     *
     * <p>The second phase cannot recover a document the first phase
     * discarded: if the document {@code expr} would have ranked first did not
     * make the window, it is not in the answer and nothing says so. A window
     * well above {@code from + size} buys back most of that risk; a window
     * equal to it buys none.
     */
    public SearchRequest rerank(String expr, int window) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("expr", expr);
        r.put("window", window);
        body.put("rerank", r);
        return this;
    }

    /** Give up after this long and return what was found. */
    public SearchRequest timeoutMs(long ms) {
        body.put("timeout_ms", ms);
        return this;
    }

    /** Count every match rather than stopping once the page is filled. */
    public SearchRequest trackTotalHits(boolean track) {
        body.put("track_total_hits", track);
        return this;
    }

    /**
     * Send this search to the one shard that can hold the matching
     * documents. It is an assertion by the caller, not a filter: on a sharded
     * index a routed search that was wrong simply misses documents.
     */
    public SearchRequest routing(String routing) {
        body.put("routing", routing);
        return this;
    }

    /** Open or continue a point-in-time cursor for deep iteration. */
    public SearchRequest cursor(String cursor) {
        body.put("cursor", cursor);
        return this;
    }

    /** Return the matching fragment of a field, not just the hit. */
    public SearchRequest highlight(Highlight highlight) {
        body.put("highlight", highlight);
        return this;
    }

    /** Any parameter this class does not model. */
    public SearchRequest with(String key, Object value) {
        body.put(key, value);
        return this;
    }

    @SuppressWarnings("unchecked")
    private List<Object> slot(String key) {
        return (List<Object>) body.computeIfAbsent(key, k -> new ArrayList<>());
    }
}
