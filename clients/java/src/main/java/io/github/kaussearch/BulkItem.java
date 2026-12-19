package io.github.kaussearch;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One operation's outcome inside a bulk response.
 *
 * <p>Success is reported as a {@code status}, not as the absence of an
 * {@code error} key: an indexed document comes back as {@code status: 201}.
 * {@link #failed()} is the test.
 *
 * @param item the operation's position in the request, counting from zero
 * @param op the operation's tag: {@code index}, {@code update} and so on
 * @param status the HTTP-shaped status for this one line
 * @param id the document id, when the operation had one
 * @param offset the position in the write log
 * @param version the document's new version
 * @param error the server's error envelope for this line, when it failed
 */
public record BulkItem(
        int item,
        String op,
        int status,
        String id,
        long offset,
        long version,
        Map<String, String> error) {

    static BulkItem from(Map<String, Object> m) {
        Map<String, String> err = null;
        Map<String, Object> raw = Json.asMap(m.get("error"));
        if (raw != null) {
            err = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : raw.entrySet()) {
                err.put(e.getKey(), String.valueOf(e.getValue()));
            }
        }
        return new BulkItem(
                Json.asInt(m.get("item")),
                Json.asStringOrEmpty(m.get("op")),
                Json.asInt(m.get("status")),
                Json.asString(m.get("id")),
                Json.asLong(m.get("offset")),
                Json.asLong(m.get("version")),
                err);
    }

    /** Whether this line failed. A status outside 2xx, or an error envelope. */
    public boolean failed() {
        return error != null || status < 200 || status >= 300;
    }
}
