package io.github.kaussearch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The answer to an mget: one entry per id asked for, in that order,
 * including the ones that were not found.
 *
 * @param docs the records
 */
public record MgetResponse(List<GetResponse> docs) {

    static MgetResponse from(Map<String, Object> m) {
        List<GetResponse> docs = new ArrayList<>();
        for (Object o : Json.asList(m.get("docs"))) {
            Map<String, Object> d = Json.asMap(o);
            if (d != null) docs.add(GetResponse.from(d));
        }
        return new MgetResponse(docs);
    }

    /** Only the records that exist. */
    public List<GetResponse> found() {
        List<GetResponse> out = new ArrayList<>();
        for (GetResponse d : docs) {
            if (d.found()) out.add(d);
        }
        return out;
    }
}
