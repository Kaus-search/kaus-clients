package io.github.kaussearch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A named analyzer, which a text field calls for by name.
 *
 * <pre>{@code
 * IndexSchema schema = IndexSchema.of()
 *         .idField("id")
 *         .analyzer(AnalyzerDef.of("withsyn")
 *                 .base("english")
 *                 .synonyms("laptop", "notebook", "computer"))
 *         .field(FieldDef.keyword("id"))
 *         .field(FieldDef.text("body").analyzer("withsyn"));
 * }</pre>
 *
 * <p>With that in place a search for {@code notebook} finds a document that
 * says {@code laptop}, which is the whole point and is not something any
 * query option can give you: the expansion happens at index time.
 */
public final class AnalyzerDef implements Json.Writable {

    private final Map<String, Object> body = new LinkedHashMap<>();

    private AnalyzerDef(String name) {
        body.put("name", name);
    }

    /** An analyzer under this name. Defaults to the standard base. */
    public static AnalyzerDef of(String name) {
        return new AnalyzerDef(name);
    }

    /** The analyzer it is built from: {@code standard}, {@code english}, and so on. */
    public AnalyzerDef base(String base) {
        body.put("base", base);
        return this;
    }

    /**
     * A group of interchangeable terms: every term in the group matches
     * every other, and groups sharing a term are merged, so the order they
     * are written in cannot change what a query expands to.
     *
     * <p>Single words only. A term with a space in it is refused when the
     * index is created.
     */
    @SuppressWarnings("unchecked")
    public AnalyzerDef synonyms(String... group) {
        ((List<Object>) body.computeIfAbsent("synonyms", k -> new ArrayList<>()))
                .add(new ArrayList<>(Arrays.asList(group)));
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
