package io.github.kaussearch;

import java.util.Map;

/**
 * An index's schema and its stats.
 *
 * @param name the index's name
 * @param schema the declared schema, as the server holds it
 * @param stats what is in it
 */
public record IndexInfo(String name, Map<String, Object> schema, IndexStats stats) {

    static IndexInfo from(Map<String, Object> m) {
        Map<String, Object> schema = Json.asMap(m.get("schema"));
        String name = Json.asString(m.get("name"));
        if (name == null && schema != null) name = Json.asString(schema.get("name"));
        return new IndexInfo(name == null ? "" : name, schema,
                IndexStats.from(Json.asMap(m.get("stats"))));
    }
}
