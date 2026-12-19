package io.github.kaussearch;

import java.util.Map;

/**
 * What {@code _explain} returns: why one document scored what it scored for
 * one query.
 *
 * @param id the document id
 * @param matched whether the query matched it at all
 * @param score what it scored
 * @param explanation the breakdown, as the server structured it
 */
public record ExplainResponse(String id, boolean matched, double score, Object explanation) {

    static ExplainResponse from(Map<String, Object> m) {
        return new ExplainResponse(
                Json.asStringOrEmpty(m.get("id")),
                Json.asBool(m.get("matched")),
                Json.asDouble(m.get("score")),
                m.get("explanation"));
    }
}
