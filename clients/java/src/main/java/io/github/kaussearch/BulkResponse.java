package io.github.kaussearch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The answer to a bulk request.
 *
 * <p>A bulk request answers 200 even when lines failed, so this is not an
 * exception. {@code errors} being true does not mean nothing applied: the
 * operations that succeeded did. Walk {@link #failures()}.
 *
 * @param tookMs how long the server spent
 * @param errors whether any line failed
 * @param items one entry per line, in request order
 */
public record BulkResponse(long tookMs, boolean errors, List<BulkItem> items) {

    static BulkResponse from(Map<String, Object> m) {
        List<BulkItem> items = new ArrayList<>();
        for (Object o : Json.asList(m.get("items"))) {
            Map<String, Object> im = Json.asMap(o);
            if (im != null) items.add(BulkItem.from(im));
        }
        return new BulkResponse(
                Json.asLong(m.get("took_ms")),
                Json.asBool(m.get("errors")),
                items);
    }

    /** The lines that failed, in request order. Empty when everything applied. */
    public List<BulkItem> failures() {
        List<BulkItem> out = new ArrayList<>();
        for (BulkItem i : items) {
            if (i.failed()) out.add(i);
        }
        return out;
    }
}
