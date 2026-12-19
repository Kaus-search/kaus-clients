package io.github.kaussearch;

import java.util.Map;

/**
 * What a count returns.
 *
 * @param index which index
 * @param count how many documents matched
 */
public record CountResponse(String index, long count) {

    static CountResponse from(Map<String, Object> m) {
        return new CountResponse(
                Json.asStringOrEmpty(m.get("index")),
                Json.asLong(m.get("count")));
    }
}
