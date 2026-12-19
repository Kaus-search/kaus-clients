package io.github.kaussearch;

import java.util.Map;

/**
 * The answer to a schema-level write.
 *
 * @param acknowledged whether the server applied it
 * @param index which index
 * @param created true when the index did not exist before
 */
public record Acknowledged(boolean acknowledged, String index, boolean created) {

    static Acknowledged from(Map<String, Object> m) {
        return new Acknowledged(
                Json.asBool(m.get("acknowledged")),
                Json.asStringOrEmpty(m.get("index")),
                Json.asBool(m.get("created")));
    }
}
