package io.github.kaussearch;

import java.util.Map;

/**
 * A document-store read.
 *
 * <p>Served from a map rather than from the index, so it is immediately
 * consistent and does not wait for a commit. The document arrives under
 * {@code source}.
 *
 * <p>A missing document is {@code found: false} with a 200 from
 * {@code _mget}, and from {@code _doc/{id}} it may be either that or a 404,
 * depending on the engine. {@link KausClient#get} normalises both to a
 * response with {@code found} false.
 *
 * @param index which index
 * @param id the document id
 * @param found whether there is a record
 * @param version the record's version
 * @param source the stored document
 */
public record GetResponse(String index, String id, boolean found, long version, Object source) {

    static GetResponse from(Map<String, Object> m) {
        return new GetResponse(
                Json.asStringOrEmpty(m.get("index")),
                Json.asStringOrEmpty(m.get("id")),
                Json.asBool(m.get("found")),
                Json.asLong(m.get("version")),
                m.get("source"));
    }

    static GetResponse notFound(String index, String id) {
        return new GetResponse(index, id, false, 0L, null);
    }

    /** The stored document as a map, or null. */
    public Map<String, Object> sourceAsMap() {
        return Json.asMap(source);
    }
}
