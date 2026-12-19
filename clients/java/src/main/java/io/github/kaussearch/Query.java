package io.github.kaussearch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A query clause.
 *
 * <p>The DSL is a <em>tagged union</em>: every clause is an object with a
 * {@code "type"} key naming it, and its parameters beside it.
 *
 * <pre>{@code {"type": "match", "field": "title", "text": "hobbit"}}</pre>
 *
 * <p>This is not the Elasticsearch shape. {@code {"match": {"title": "hobbit"}}}
 * is rejected by the server with {@code missing field `type`}, and it is the
 * first thing anyone coming from Elasticsearch gets wrong, so the clauses have
 * static factories here rather than being left to a hand-built map.
 *
 * <p>Optional parameters chain:
 *
 * <pre>{@code
 * Query q = Query.bool()
 *         .must(Query.match("title", "hobbit").operator("and"))
 *         .filter(Query.range("year").gte(1930).lt(1940))
 *         .mustNot(Query.term("status", "draft"));
 * }</pre>
 *
 * <p>The chaining methods mutate and return the same object, so do not share
 * a half-built clause between two queries.
 *
 * <p>{@link #raw} takes a map for anything this class does not cover.
 */
public class Query implements Json.Writable {

    final Map<String, Object> body;

    Query(String type) {
        this.body = new LinkedHashMap<>();
        this.body.put("type", type);
    }

    Query(Map<String, Object> body) {
        this.body = body;
    }

    @Override
    public Object toJson() {
        return body;
    }

    @Override
    public String toString() {
        return Json.encode(body);
    }

    /** This clause as a mutable map, for anything the typed API does not reach. */
    public Map<String, Object> asMap() {
        return body;
    }

    /** Sets any parameter by name. The escape hatch for a server newer than this client. */
    public Query with(String key, Object value) {
        body.put(key, value);
        return this;
    }

    // ------------------------------------------------------------ the leaves

    /** Every document. */
    public static Query matchAll() {
        return new Query("match_all");
    }

    /** No document. Useful as the identity in a query built from a filter list. */
    public static Query matchNone() {
        return new Query("match_none");
    }

    /** Exact value on a keyword, numeric, bool or date field. Not analysed. */
    public static Query term(String field, Object value) {
        return new Query("term").with("field", field).with("value", value);
    }

    /** Any of the values. An empty list matches nothing. */
    public static Query terms(String field, List<?> values) {
        return new Query("terms").with("field", field).with("values", values);
    }

    /** Any of the values. */
    public static Query terms(String field, Object... values) {
        return terms(field, Arrays.asList(values));
    }

    /**
     * Nearest neighbours of {@code vector} on a {@code dense_vector} field.
     *
     * <p>It is a clause rather than a block beside the query, so it composes:
     * a {@link #bool} can narrow what it ranks and a {@link #scriptScore} can
     * read its similarity through {@code score()}, which is how a vector score
     * meets a live counter in one expression.
     *
     * @param k how many neighbours to keep; the clause matches at most this
     *          many documents, so a bool that filters after it returns fewer
     */
    public static Query knn(String field, float[] vector, int k) {
        return new Query("knn").with("field", field).with("vector", vector).with("k", k);
    }

    /** A field exists and is not null. */
    public static Query exists(String field) {
        return new Query("exists").with("field", field);
    }

    /** A range on a numeric, date or keyword field. Add bounds with {@link Range#gte} and friends. */
    public static Range range(String field) {
        return new Range(field);
    }

    /** Analysed full-text on one field. */
    public static Query match(String field, String text) {
        return new Query("match").with("field", field).with("text", text);
    }

    /** Analysed full-text across several fields, each with the same boost. */
    public static Query multiMatch(String text, String... fields) {
        List<Object> fs = new ArrayList<>();
        for (String f : fields) {
            fs.add(Map.of("field", f, "boost", 1.0));
        }
        return new Query("multi_match").with("fields", fs).with("text", text);
    }

    /** Analysed full-text across several fields, each with its own boost. */
    public static Query multiMatch(String text, Map<String, Double> fieldsWithBoosts) {
        List<Object> fs = new ArrayList<>();
        for (Map.Entry<String, Double> e : fieldsWithBoosts.entrySet()) {
            Map<String, Object> fb = new LinkedHashMap<>();
            fb.put("field", e.getKey());
            fb.put("boost", e.getValue());
            fs.add(fb);
        }
        return new Query("multi_match").with("fields", fs).with("text", text);
    }

    /** The tokens, adjacent and in order. */
    public static Query phrase(String field, String text) {
        return new Query("phrase").with("field", field).with("text", text);
    }

    /** The tokens adjacent and in order, with the last one matching as a prefix. */
    public static Query phrasePrefix(String field, String text) {
        return new Query("phrase_prefix").with("field", field).with("text", text);
    }

    /**
     * Every token must match and the last one matches as a prefix, in any
     * order. This is what a search-as-you-type box wants while someone is
     * still typing, unlike {@link #phrasePrefix}, which requires adjacency.
     */
    public static Query matchBoolPrefix(String field, String text) {
        return new Query("match_bool_prefix").with("field", field).with("text", text);
    }

    /** A term prefix. Not analysed. */
    public static Query prefix(String field, String value) {
        return new Query("prefix").with("field", field).with("value", value);
    }

    /** A term within an edit distance. */
    public static Query fuzzy(String field, String value) {
        return new Query("fuzzy").with("field", field).with("value", value);
    }

    /** A regular expression over terms. */
    public static Query regexp(String field, String pattern) {
        return new Query("regexp").with("field", field).with("pattern", pattern);
    }

    /** A wildcard pattern over terms: {@code *} and {@code ?}. */
    public static Query wildcard(String field, String pattern) {
        return new Query("wildcard").with("field", field).with("pattern", pattern);
    }

    // ---------------------------------------------------------- the compounds

    /** must / should / filter / must_not. */
    public static Bool bool() {
        return new Bool();
    }

    /**
     * Score by the best-matching clause rather than the sum of all of them.
     *
     * <p>A document that matches one clause very well should not be beaten by
     * one that matches several clauses poorly, which is what a bool's
     * {@code should} does, because it adds.
     */
    public static Query disMax(Query... queries) {
        return new Query("dis_max").with("queries", Arrays.asList(queries));
    }

    /** Wrap a query so it contributes a constant score. */
    public static Query constScore(Query query) {
        return new Query("const_score").with("query", query);
    }

    /** Multiply a query's score. */
    public static Query boost(Query query, double boost) {
        return new Query("boost").with("query", query).with("boost", boost);
    }

    /**
     * Replace or combine the inner query's score with a compiled expression
     * over fast fields, live counters, per-request params and {@code now()}.
     *
     * <pre>{@code
     * Query.scriptScore(Query.match("body", "rust"),
     *         "score() * saturation(counter(\"likes\"), 50.0)")
     *      .mode("multiply");
     * }</pre>
     */
    public static Query scriptScore(Query query, String expr) {
        return new Query("script_score").with("query", query).with("expr", expr);
    }

    /**
     * Keep only documents for which the expression is truthy. Evaluated over
     * fast fields and counters, so it needs no stored-field fetch.
     */
    public static Query scriptFilter(Query query, String expr) {
        return new Query("script_filter").with("query", query).with("expr", expr);
    }

    /** A clause this class does not model. The map is sent as it stands. */
    public static Query raw(Map<String, Object> clause) {
        return new Query(new LinkedHashMap<>(clause));
    }

    // ---------------------------------------------------- optional parameters

    /** {@code "or"} (the default) or {@code "and"}: match, multi_match, match_bool_prefix. */
    public Query operator(String operator) {
        return with("operator", operator);
    }

    /** A fixed edit distance, capped at 2 by the server's automaton. */
    public Query fuzziness(int editDistance) {
        return with("fuzziness", editDistance);
    }

    /**
     * Edit distance tiered by term length: 0 edits below {@code low}, 1 below
     * {@code high}, 2 at or above. The server's default is {@code (5, 10)}.
     */
    public Query fuzzinessAuto(int low, int high) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("low", low);
        m.put("high", high);
        return with("fuzziness", m);
    }

    /** Multiply this clause's contribution. */
    public Query boost(double boost) {
        return with("boost", boost);
    }

    /** How far apart the phrase's tokens may be. */
    public Query slop(int slop) {
        return with("slop", slop);
    }

    /** Fold case before matching: prefix, regexp, wildcard. */
    public Query caseInsensitive(boolean caseInsensitive) {
        return with("case_insensitive", caseInsensitive);
    }

    /** Add back this fraction of the non-best clauses: multi_match, dis_max. */
    public Query tieBreaker(double tieBreaker) {
        return with("tie_breaker", tieBreaker);
    }

    /** How many should-clauses must match: bool, match_bool_prefix. */
    public Query minimumShouldMatch(int n) {
        return with("minimum_should_match", n);
    }

    /** Allow a transposition to count as one edit: fuzzy. */
    public Query transpositions(boolean transpositions) {
        return with("transpositions", transpositions);
    }

    /** {@code replace} (the default), {@code multiply}, {@code sum}, {@code min} or {@code max}: script_score. */
    public Query mode(String mode) {
        return with("mode", mode);
    }

    /** Drop hits scoring below this: script_score. */
    public Query minScore(double minScore) {
        return with("min_score", minScore);
    }

    // ------------------------------------------------------------------ range

    /** A range clause, built one bound at a time. */
    public static final class Range extends Query {
        Range(String field) {
            super("range");
            with("field", field);
        }

        /** Greater than or equal. */
        public Range gte(Object v) { body.put("gte", v); return this; }

        /** Strictly greater. */
        public Range gt(Object v) { body.put("gt", v); return this; }

        /** Less than or equal. */
        public Range lte(Object v) { body.put("lte", v); return this; }

        /** Strictly less. */
        public Range lt(Object v) { body.put("lt", v); return this; }
    }

    // ------------------------------------------------------------------- bool

    /**
     * must / should / filter / must_not.
     *
     * <p>{@code filter} contributes no score. Prefer it to {@code must} for
     * anything that is narrowing rather than ranking: the server skips the
     * scoring work.
     */
    public static final class Bool extends Query {
        Bool() {
            super("bool");
        }

        @SuppressWarnings("unchecked")
        private List<Object> slot(String name) {
            return (List<Object>) body.computeIfAbsent(name, k -> new ArrayList<>());
        }

        /** Must match, and contributes to the score. */
        public Bool must(Query... qs) { slot("must").addAll(Arrays.asList(qs)); return this; }

        /** May match; each one that does adds to the score. */
        public Bool should(Query... qs) { slot("should").addAll(Arrays.asList(qs)); return this; }

        /** Must match, and contributes nothing to the score. */
        public Bool filter(Query... qs) { slot("filter").addAll(Arrays.asList(qs)); return this; }

        /** Must not match. */
        public Bool mustNot(Query... qs) { slot("must_not").addAll(Arrays.asList(qs)); return this; }

        /** How many of the should-clauses must match. */
        public Bool minimumShouldMatch(int n) { body.put("minimum_should_match", n); return this; }
    }
}
