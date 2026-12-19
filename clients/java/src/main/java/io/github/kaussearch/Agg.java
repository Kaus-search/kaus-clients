package io.github.kaussearch;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One aggregation. Like a query clause, it is a tagged object: a
 * {@code "type"} key names it and its parameters sit beside it.
 *
 * <pre>{@code
 * SearchRequest.of()
 *     .agg("by_author", Agg.terms("author_id", 20)
 *             .sub("newest", Agg.topHits(3)))
 *     .agg("years", Agg.stats("year"));
 * }</pre>
 *
 * <p>The field an aggregation reads needs {@code fast: true} in the schema.
 */
public final class Agg implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private Agg(String type) {
        body.put("type", type);
    }

    private Agg put(String k, Object v) {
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

    /** The most common values of a field, with their counts. */
    public static Agg terms(String field) {
        return new Agg("terms").put("field", field);
    }

    /** The {@code size} most common values of a field. */
    public static Agg terms(String field, int size) {
        return terms(field).put("size", size);
    }

    /** Counts per explicit numeric range. */
    public static Agg range(String field, List<Map<String, Object>> ranges) {
        return new Agg("range").put("field", field).put("ranges", ranges);
    }

    /** One bucket of a {@link #range} aggregation. Either bound may be null for open-ended. */
    public static Map<String, Object> bucket(String key, Double from, Double to) {
        Map<String, Object> b = new LinkedHashMap<>();
        if (key != null) b.put("key", key);
        if (from != null) b.put("from", from);
        if (to != null) b.put("to", to);
        return b;
    }

    /** Exact distinct count. Kaus has the whole dataset locally, so it does not approximate. */
    public static Agg cardinality(String field) {
        return new Agg("cardinality").put("field", field);
    }

    /** How many documents have a value for this field. */
    public static Agg valueCount(String field) {
        return new Agg("value_count").put("field", field);
    }

    /** Count, min, max, sum and average. */
    public static Agg stats(String field) {
        return new Agg("stats").put("field", field);
    }

    /**
     * Approximate percentiles. The rank is exact; the value is rounded to the
     * bucket it fell in, within a published relative error. Everything else
     * here is exact, but an exact percentile needs every value kept until the
     * end.
     */
    public static Agg percentiles(String field, double... percents) {
        Agg a = new Agg("percentiles").put("field", field);
        if (percents.length > 0) {
            List<Object> p = new ArrayList<>();
            for (double d : percents) p.add(d);
            a.put("percents", p);
        }
        return a;
    }

    /**
     * Counts per fixed-width time bucket, keyed by the bucket's start in
     * epoch milliseconds. Fixed widths only: a calendar month is 28 to 31
     * days, so a calendar interval needs a civil calendar and a time zone,
     * and the server refuses one by name rather than rounding a month to 30
     * days.
     */
    public static Agg dateHistogram(String field, long intervalMs) {
        return new Agg("date_histogram").put("field", field).put("interval_ms", intervalMs);
    }

    /** Return only the buckets that hold something, rather than filling the gaps. */
    public Agg minDocCount(long n) {
        return put("min_doc_count", n);
    }

    /** One bucket: the documents matching a query. */
    public static Agg filter(Query query) {
        return new Agg("filter").put("query", query);
    }

    /**
     * Several named buckets over one pass of the matching documents. A
     * document may land in more than one: these are independent predicates,
     * not a partition.
     */
    public static Agg filters(Map<String, Query> buckets) {
        List<Object> list = new ArrayList<>();
        for (Map.Entry<String, Query> e : buckets.entrySet()) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("key", e.getKey());
            b.put("query", e.getValue());
            list.add(b);
        }
        return new Agg("filters").put("buckets", list);
    }

    /**
     * The best documents in a bucket, rather than a number about them — "the
     * three newest per category" in one request instead of N+1 round trips.
     *
     * <p>Ordered the way a search with no sort is ordered: score descending,
     * document id breaking ties. An explicit sort inside {@code top_hits} is
     * refused rather than ignored.
     */
    public static Agg topHits(int size) {
        return new Agg("top_hits").put("size", size);
    }

    /**
     * Aggregations run over the documents in each bucket.
     *
     * <p>A {@code terms} aggregation with no sub-aggregation counts off the
     * column without visiting documents. Declaring one turns that fast path
     * off, which is why the cost is visible in the shape of the request.
     */
    @SuppressWarnings("unchecked")
    public Agg sub(String name, Agg agg) {
        ((Map<String, Object>) body.computeIfAbsent("aggs", k -> new LinkedHashMap<String, Object>()))
                .put(name, agg);
        return this;
    }

    /** An aggregation this class does not model. The map is sent as it stands. */
    public static Agg raw(Map<String, Object> agg) {
        Agg a = new Agg("");
        a.body.clear();
        a.body.putAll(agg);
        return a;
    }

    /** Any parameter this class does not model. */
    public Agg with(String key, Object value) {
        return put(key, value);
    }
}
