package io.github.kaussearch;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One search result.
 *
 * <p>The stored document arrives under {@code source}, not {@code doc} and
 * not {@code _source}. It is null when the index stores nothing for the
 * document or the request narrowed the source to nothing.
 *
 * @param id the document id
 * @param score relevance, or the expression's value when one ranked it
 * @param source the stored document
 * @param sortValues the values this hit sorted on, one per sort level
 * @param innerHits further hits in this hit's collapse group
 * @param highlight per field, the fragments that matched, with the matched
 *        terms wrapped; a field with no fragment is absent
 */
public record Hit(
        String id,
        double score,
        Map<String, Object> source,
        List<Object> sortValues,
        List<Hit> innerHits,
        Map<String, List<String>> highlight) {

    static Hit from(Map<String, Object> m) {
        List<Hit> inner = new ArrayList<>();
        for (Object o : Json.asList(m.get("inner_hits"))) {
            Map<String, Object> im = Json.asMap(o);
            if (im != null) inner.add(from(im));
        }
        Map<String, List<String>> hl = new LinkedHashMap<>();
        Map<String, Object> hlRaw = Json.asMap(m.get("highlight"));
        if (hlRaw != null) {
            for (Map.Entry<String, Object> e : hlRaw.entrySet()) {
                List<String> frags = new ArrayList<>();
                for (Object f : Json.asList(e.getValue())) {
                    if (f instanceof String s) frags.add(s);
                }
                hl.put(e.getKey(), frags);
            }
        }
        return new Hit(
                Json.asStringOrEmpty(m.get("id")),
                Json.asDouble(m.get("score")),
                Json.asMap(m.get("source")),
                Json.asList(m.get("sort_values")),
                inner,
                hl);
    }
}
