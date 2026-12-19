package io.github.kaussearch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What a search returns.
 *
 * @param tookMs how long the server spent
 * @param total matching documents; an estimate unless the request set
 *        {@code track_total_hits}
 * @param timedOut true when the deadline cut the search short, in which case
 *        the hits are partial
 * @param hits the page
 * @param aggs aggregation results, keyed by the names the request gave
 * @param cursor continues a deep page; null when there is no next page
 */
public record SearchResponse(
        long tookMs,
        long total,
        boolean timedOut,
        List<Hit> hits,
        Map<String, Object> aggs,
        String cursor) {

    static SearchResponse from(Map<String, Object> m) {
        List<Hit> hits = new ArrayList<>();
        for (Object o : Json.asList(m.get("hits"))) {
            Map<String, Object> hm = Json.asMap(o);
            if (hm != null) hits.add(Hit.from(hm));
        }
        return new SearchResponse(
                Json.asLong(m.get("took_ms")),
                Json.asLong(m.get("total")),
                Json.asBool(m.get("timed_out")),
                hits,
                Json.asMap(m.get("aggs")),
                Json.asString(m.get("cursor")));
    }

    /** The first hit, or null when the search matched nothing. */
    public Hit first() {
        return hits.isEmpty() ? null : hits.get(0);
    }

    /** The stored documents, in hit order. */
    public List<Map<String, Object>> sources() {
        List<Map<String, Object>> out = new ArrayList<>(hits.size());
        for (Hit h : hits) out.add(h.source());
        return out;
    }
}
