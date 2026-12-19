package io.github.kaussearch;

import java.util.Map;

/**
 * The answer to a single-document write.
 *
 * @param index which index
 * @param id the document id
 * @param result {@code created}, {@code updated} or {@code deleted}
 * @param offset the position in the write log, which is what was made durable
 * @param version the document's new version
 */
public record WriteResponse(String index, String id, String result, long offset, long version) {

    static WriteResponse from(Map<String, Object> m) {
        return new WriteResponse(
                Json.asStringOrEmpty(m.get("index")),
                Json.asStringOrEmpty(m.get("id")),
                Json.asStringOrEmpty(m.get("result")),
                Json.asLong(m.get("offset")),
                Json.asLong(m.get("version")));
    }

    /** True when {@code result} is {@code created}. */
    public boolean created() {
        return "created".equals(result);
    }
}
