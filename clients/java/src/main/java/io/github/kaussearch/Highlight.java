package io.github.kaussearch;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Return the matching fragment of a field, not just the hit. A field with no
 * fragment is absent from the hit's highlight map rather than present and
 * empty, so fall back to the source.
 */
public final class Highlight implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();
    private final Map<String, Object> fields = new LinkedHashMap<>();

    private Highlight() {
        body.put("fields", fields);
    }

    /** Highlight these fields with the default settings. */
    public static Highlight fields(String... names) {
        Highlight h = new Highlight();
        for (String n : names) {
            h.fields.put(n, new LinkedHashMap<String, Object>());
        }
        return h;
    }

    /** Highlight a field, with the longest fragment in characters. */
    public Highlight field(String name, int fragmentSize) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("fragment_size", fragmentSize);
        fields.put(name, f);
        return this;
    }

    /** The opening tag wrapped around a matched term. The server's default is {@code <em>}. */
    public Highlight preTag(String tag) {
        body.put("pre_tag", tag);
        return this;
    }

    /** The closing tag. The server's default is {@code </em>}. */
    public Highlight postTag(String tag) {
        body.put("post_tag", tag);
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
