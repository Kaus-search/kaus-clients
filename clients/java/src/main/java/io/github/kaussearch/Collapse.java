package io.github.kaussearch;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One hit per value of a field: a feed of one post per author, in one
 * request. {@link #innerHits} additionally returns the next best few within
 * each group.
 */
public final class Collapse implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private Collapse(String field) {
        body.put("field", field);
    }

    /** Collapse on this field. It needs {@code fast: true} in the schema. */
    public static Collapse on(String field) {
        return new Collapse(field);
    }

    /** Also return this many further hits inside each group. */
    public Collapse innerHits(int n) {
        body.put("inner_hits", n);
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
}
