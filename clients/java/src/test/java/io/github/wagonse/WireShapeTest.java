package io.github.wagonse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * What the builders put on the wire.
 *
 * <p>These are worth little on their own — a client can agree with itself
 * and still be wrong, which is exactly what happened to the Go and Rust
 * clients in this repository. They are here to pin the shapes that
 * {@code IntegrationTest} proved against a live server, so a refactor cannot
 * quietly change one.
 */
class WireShapeTest {

    @Test
    void aQueryIsTaggedWithItsType() {
        assertEquals("{\"type\":\"match_all\"}", Json.encode(Query.matchAll()));
        assertEquals("{\"type\":\"match\",\"field\":\"title\",\"text\":\"hobbit\"}",
                Json.encode(Query.match("title", "hobbit")));
        assertEquals("{\"type\":\"term\",\"field\":\"status\",\"value\":\"live\"}",
                Json.encode(Query.term("status", "live")));
        // Not {"match": {"title": "hobbit"}}, which is the Elasticsearch
        // shape and a 400 here.
        assertFalse(Json.encode(Query.match("title", "x")).startsWith("{\"match\""));
    }

    @Test
    void aRangeCarriesOnlyTheBoundsItWasGiven() {
        assertEquals("{\"type\":\"range\",\"field\":\"year\",\"gte\":1930,\"lt\":1940}",
                Json.encode(Query.range("year").gte(1930).lt(1940)));
    }

    @Test
    void aBoolHasFourSlots() {
        Query q = Query.bool()
                .must(Query.match("title", "a"))
                .should(Query.match("body", "b"))
                .filter(Query.term("status", "live"))
                .mustNot(Query.term("status", "draft"))
                .minimumShouldMatch(1);
        Map<String, Object> m = Json.decodeObject(Json.encode(q));
        assertEquals("bool", m.get("type"));
        assertEquals(1, Json.asList(m.get("must")).size());
        assertEquals(1, Json.asList(m.get("should")).size());
        assertEquals(1, Json.asList(m.get("filter")).size());
        assertEquals(1, Json.asList(m.get("must_not")).size());
        assertEquals(1L, m.get("minimum_should_match"));
    }

    @Test
    void aSortSaysDescNotOrder() {
        assertEquals("{\"field\":\"year\",\"desc\":true}",
                Json.encode(SortKey.byField("year", true)));
        assertEquals("{\"field\":\"_score\",\"desc\":true}",
                Json.encode(SortKey.byScore(true)));
        assertEquals("{\"field\":\"_expr\",\"desc\":true,\"expr\":\"counter(\\\"likes\\\")\"}",
                Json.encode(SortKey.byExpr("counter(\"likes\")", true)));
        // The server drops keys it does not read, so "order" would be a 200
        // with the wrong order and nothing to see in a log.
        assertFalse(Json.encode(SortKey.byField("year", true)).contains("order"));
    }

    @Test
    void anUpdateOpIsTaggedWithItsKind() {
        assertEquals("{\"kind\":\"set\",\"field\":\"title\",\"value\":\"x\"}",
                Json.encode(UpdateOp.set("title", "x")));
        assertEquals("{\"kind\":\"incr\",\"field\":\"n\",\"by\":2.0}",
                Json.encode(UpdateOp.incr("n", 2)));
        assertEquals("{\"kind\":\"trim\",\"field\":\"tags\",\"max\":5}",
                Json.encode(UpdateOp.trim("tags", 5)));
    }

    @Test
    void aCounterOpUsesValueOrByOrValues() {
        // Singular "value" for set, "by" for incr, plural "values" for the
        // set operations. The server reads one or the other by the kind tag,
        // and the wrong one is a 400.
        assertEquals("{\"kind\":\"set\",\"name\":\"likes\",\"value\":3.0}",
                Json.encode(CounterOp.set("likes", 3)));
        assertEquals("{\"kind\":\"incr\",\"name\":\"likes\",\"by\":1.0}",
                Json.encode(CounterOp.incr("likes", 1)));
        assertEquals("{\"kind\":\"add_to_set\",\"name\":\"viewers\",\"values\":[7]}",
                Json.encode(CounterOp.addToSet("viewers", List.of(7L))));
    }

    @Test
    void aBulkLineIsOneTaggedObject() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("id", "1");
        assertEquals("{\"op\":\"index\",\"doc\":{\"id\":\"1\"}}", Json.encode(BulkOp.index(doc)));
        assertEquals("{\"op\":\"delete\",\"id\":\"1\"}", Json.encode(BulkOp.delete("1")));
        // doc_put carries "value", not "doc".
        assertTrue(Json.encode(BulkOp.docPut("1", doc)).contains("\"value\""));
    }

    @Test
    void aFieldSaysMultiWhenItHoldsAnArray() {
        assertEquals("{\"name\":\"tags\",\"type\":\"keyword\",\"fast\":true,\"multi\":true}",
                Json.encode(FieldDef.keyword("tags").fast(true).multi(true)));
        // A dense vector is implicitly multi-valued and must not say so.
        assertFalse(Json.encode(FieldDef.denseVector("v", 384)).contains("multi"));
    }

    @Test
    void aCounterIsDeclaredInTheSchema() {
        String s = Json.encode(IndexSchema.of()
                .idField("id")
                .field(FieldDef.keyword("id"))
                .counter(CounterDef.i64("likes").defaultValue(0)));
        assertTrue(s.contains("\"counters\":[{\"name\":\"likes\",\"type\":\"i64\",\"default\":0.0}]"), s);
    }

    @Test
    void aSearchSendsOnlyWhatItWasGiven() {
        // Not {"from":0,"size":10,...}: size defaults to 10 on the server,
        // and a client that always sent a zero would turn every search that
        // forgot to page into one that returns nothing.
        assertEquals("{}", Json.encode(SearchRequest.of()));
        assertEquals("{\"size\":0}", Json.encode(SearchRequest.of().size(0)));
    }

    @Test
    void anAggregationIsTaggedToo() {
        assertEquals("{\"type\":\"terms\",\"field\":\"tags\",\"size\":5}",
                Json.encode(Agg.terms("tags", 5)));
        assertEquals("{\"type\":\"top_hits\",\"size\":3}", Json.encode(Agg.topHits(3)));
        String nested = Json.encode(Agg.terms("author").sub("newest", Agg.topHits(2)));
        assertTrue(nested.contains("\"aggs\":{\"newest\":{\"type\":\"top_hits\""), nested);
    }

    @Test
    void pathSegmentsArePercentEncoded() {
        assertEquals("a%2Fb", WagonClient.seg("a/b"));
        assertEquals("a%20b", WagonClient.seg("a b"));
        assertEquals("a-b_c.d~e", WagonClient.seg("a-b_c.d~e"));
        assertEquals("n%C3%A9", WagonClient.seg("né"));
        // Not "+": URLEncoder is for form bodies, and a plus in a path means
        // a literal plus.
        assertFalse(WagonClient.seg("a b").contains("+"));
    }
}
