package io.github.wagonse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Against a real server. Skipped when none is reachable.
 *
 * <pre>
 * wagond --data-dir /tmp/wagon-java --addr 127.0.0.1:9200 --engine tantivy --no-cost-limits
 * WAGON_URL=http://127.0.0.1:9200 mvn test
 * </pre>
 *
 * <p>Every assertion here exists because the client got it wrong first. The
 * unit tests check that this client sends what it meant to send; only these
 * check that what it meant was right.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    private WagonClient wagon;
    private final List<String> indices = new ArrayList<>();

    static String url() {
        String u = System.getenv("WAGON_URL");
        return u == null || u.isBlank() ? "http://127.0.0.1:9200" : u.trim();
    }

    static boolean reachable() {
        try {
            HttpClient probe = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(800)).build();
            HttpResponse<String> r = probe.send(
                    HttpRequest.newBuilder(URI.create(url() + "/healthz"))
                            .timeout(Duration.ofSeconds(2)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    @BeforeAll
    void connect() {
        assumeTrue(reachable(), "no Wagon server at " + url());
        wagon = WagonClient.builder(url()).build();
    }

    @AfterAll
    void disconnect() {
        if (wagon == null) return;
        for (String i : indices) {
            try {
                wagon.deleteIndex(i);
            } catch (WagonException ignored) {
                // A test that failed before creating it leaves nothing to drop.
            }
        }
        wagon.close();
    }

    /** A fresh index, dropped when the class finishes. */
    private String index(IndexSchema schema) {
        String name = "javatest_" + System.nanoTime() + "_" + SEQ.incrementAndGet();
        wagon.createIndex(name, schema);
        indices.add(name);
        return name;
    }

    private static IndexSchema books() {
        return IndexSchema.of()
                .idField("id")
                .field(FieldDef.keyword("id"))
                .field(FieldDef.text("title"))
                .field(FieldDef.i64("year").fast(true))
                // A field that holds an array must say so. Without it the
                // server answers 400: "field `tags` is not multi-valued but
                // got an array".
                .field(FieldDef.keyword("tags").multi(true).fast(true))
                // Counters are declared, like fields. An incr on a name the
                // schema does not list is a 400, not an implicit create.
                .counter(CounterDef.i64("likes").defaultValue(0));
    }

    private static Map<String, Object> book(String id, String title, long year, List<String> tags) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", id);
        d.put("title", title);
        d.put("year", year);
        d.put("tags", tags);
        return d;
    }

    @Test
    void aDocumentRoundTrips() {
        String ix = index(books());
        WriteResponse w = wagon.index(ix, book("1", "The Hobbit", 1937, List.of("fantasy")),
                WriteOptions.refresh(Refresh.TRUE));
        assertEquals("created", w.result());
        assertEquals(1L, w.version());

        GetResponse g = wagon.get(ix, "1");
        assertTrue(g.found());
        // The stored document arrives as "source", not "doc".
        assertNotNull(g.sourceAsMap());
        assertEquals("The Hobbit", g.sourceAsMap().get("title"));
    }

    @Test
    void aQueryIsATaggedUnion() {
        String ix = index(books());
        wagon.index(ix, book("1", "The Hobbit", 1937, List.of("fantasy")),
                WriteOptions.refresh(Refresh.TRUE));

        SearchResponse r = wagon.search(ix, Query.match("title", "hobbit"));
        assertEquals(1L, r.total());
        assertEquals("1", r.first().id());
        // And in a hit, too: "source", not "doc" and not "_source".
        assertEquals("The Hobbit", r.first().source().get("title"));
    }

    @Test
    void theElasticsearchQueryShapeIsRefused() {
        String ix = index(books());
        // {"match": {"title": "hobbit"}} is not a Wagon query. The server
        // names the missing key rather than returning nothing, which is the
        // only reason this was ever found.
        BadRequestException e = assertThrows(BadRequestException.class, () ->
                wagon.search(ix, SearchRequest.of()
                        .query(Query.raw(Map.of("match", Map.of("title", "hobbit"))))));
        assertTrue(e.getMessage().toLowerCase().contains("type"), e.getMessage());
    }

    @Test
    void aSortUsesDescNotOrder() {
        String ix = index(books());
        wagon.bulk(ix, List.of(
                BulkOp.index(book("1", "a", 1937, List.of())),
                BulkOp.index(book("2", "b", 1954, List.of())),
                BulkOp.index(book("3", "c", 1949, List.of()))),
                WriteOptions.refresh(Refresh.TRUE));

        SearchResponse desc = wagon.search(ix, SearchRequest.of()
                .sort(SortKey.byField("year", true)));
        assertEquals(List.of("2", "3", "1"), ids(desc));

        SearchResponse asc = wagon.search(ix, SearchRequest.of()
                .sort(SortKey.byField("year", false)));
        assertEquals(List.of("1", "3", "2"), ids(asc));

        // The trap: the server notes keys it did not read and drops them, so
        // the Elasticsearch spelling is a 200 with ascending results and no
        // warning anywhere. This asserts that the client does not send it.
        assertTrue(Json.encode(SortKey.byField("year", true)).contains("\"desc\":true"));
        assertFalse(Json.encode(SortKey.byField("year", true)).contains("order"));
    }

    @Test
    void anUpdateTakesOpsAndTheIdGoesInTheBody() {
        String ix = index(books());
        wagon.index(ix, book("1", "The Hobbit", 1937, List.of("fantasy")),
                WriteOptions.refresh(Refresh.TRUE));

        // Not a replacement document: a list of operations. And the id is in
        // the body, not the path.
        wagon.update(ix, "1", List.of(
                UpdateOp.set("title", "There and Back Again"),
                UpdateOp.appendUnique("tags", List.of("classic"))),
                null, WriteOptions.refresh(Refresh.TRUE));

        GetResponse g = wagon.get(ix, "1");
        assertEquals("There and Back Again", g.sourceAsMap().get("title"));
        assertEquals(List.of("fantasy", "classic"), g.sourceAsMap().get("tags"));
        assertEquals(2L, g.version());
    }

    @Test
    void anUpsertCreatesTheDocument() {
        String ix = index(books());
        wagon.update(ix, "9", List.of(UpdateOp.set("title", "ignored when it creates")),
                book("9", "A New Book", 2001, List.of()),
                WriteOptions.refresh(Refresh.TRUE));
        assertTrue(wagon.get(ix, "9").found());
    }

    @Test
    void countersAreTheHotPath() {
        String ix = index(books());
        wagon.index(ix, book("1", "The Hobbit", 1937, List.of()),
                WriteOptions.refresh(Refresh.TRUE));

        WriteResponse first = wagon.counters(ix, "1", List.of(CounterOp.incr("likes", 1)));
        // "created" here is about the counter record, not the document: the
        // document already existed, and this is the first counter on it.
        assertEquals("created", first.result());

        WriteResponse second = wagon.counters(ix, "1", List.of(CounterOp.incr("likes", 1)));
        assertEquals("updated", second.result());
    }

    @Test
    void anUndeclaredCounterIsRefused() {
        String ix = index(books());
        wagon.index(ix, book("1", "The Hobbit", 1937, List.of()),
                WriteOptions.refresh(Refresh.TRUE));
        assertThrows(WagonException.class, () ->
                wagon.counters(ix, "1", List.of(CounterOp.incr("not_in_the_schema", 1))));
    }

    @Test
    void anArrayNeedsAMultiValuedField() {
        String ix = index(IndexSchema.of()
                .idField("id")
                .field(FieldDef.keyword("id"))
                // deliberately not multi
                .field(FieldDef.keyword("tags")));
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("id", "1");
        doc.put("tags", List.of("a", "b"));
        BadRequestException e = assertThrows(BadRequestException.class,
                () -> wagon.index(ix, doc));
        assertTrue(e.getMessage().contains("multi"), e.getMessage());
    }

    @Test
    void bulkIsOneTaggedObjectPerLine() {
        String ix = index(books());
        BulkResponse r = wagon.bulk(ix, List.of(
                BulkOp.index(book("1", "The Hobbit", 1937, List.of())),
                BulkOp.index(book("2", "The Lord of the Rings", 1954, List.of())),
                BulkOp.counters("1", List.of(CounterOp.incr("likes", 5))),
                BulkOp.update("2", List.of(UpdateOp.set("title", "LOTR"))),
                BulkOp.delete("1")),
                WriteOptions.refresh(Refresh.TRUE));

        assertFalse(r.errors(), r.failures().toString());
        assertEquals(5, r.items().size());
        // Success is a status, not the absence of an error key.
        assertEquals(201, r.items().get(0).status());
        assertFalse(wagon.get(ix, "1").found());
        assertEquals("LOTR", wagon.get(ix, "2").sourceAsMap().get("title"));
    }

    @Test
    void bulkAnswers200WithFailedLines() {
        String ix = index(books());
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("id", "2");
        bad.put("year", "not a number");

        BulkResponse r = wagon.bulk(ix, List.of(
                BulkOp.index(book("1", "fine", 1937, List.of())),
                BulkOp.index(bad)),
                WriteOptions.refresh(Refresh.TRUE));

        // Not an exception: the request succeeded, one of its lines did not.
        assertTrue(r.errors());
        assertEquals(1, r.failures().size());
        assertEquals(1, r.failures().get(0).item());
        // And the line that was fine still applied.
        assertTrue(wagon.get(ix, "1").found());
    }

    @Test
    void mgetKeepsTheOrderAndReportsTheMisses() {
        String ix = index(books());
        wagon.bulk(ix, List.of(
                BulkOp.index(book("1", "a", 1937, List.of())),
                BulkOp.index(book("3", "c", 1949, List.of()))),
                WriteOptions.refresh(Refresh.TRUE));

        MgetResponse r = wagon.mget(ix, List.of("1", "2", "3"));
        assertEquals(3, r.docs().size());
        assertTrue(r.docs().get(0).found());
        assertFalse(r.docs().get(1).found());
        assertTrue(r.docs().get(2).found());
        assertEquals(2, r.found().size());
    }

    @Test
    void aMissingDocumentIsFoundFalseNotAnException() {
        String ix = index(books());
        wagon.index(ix, book("1", "a", 1937, List.of()), WriteOptions.refresh(Refresh.TRUE));
        wagon.delete(ix, "1", WriteOptions.refresh(Refresh.TRUE));

        // The server answers this as a 404 on some engines and as a 200 with
        // found:false on others. The client normalises both.
        GetResponse g = wagon.get(ix, "1");
        assertFalse(g.found());
    }

    @Test
    void theErrorEnvelopeIsNested() {
        IndexNotFoundException e = assertThrows(IndexNotFoundException.class,
                () -> wagon.search("no_such_index_" + System.nanoTime(), Query.matchAll()));
        // {"error": {"type": ..., "message": ...}}. Reading a top-level
        // "type" and "reason" — the Elasticsearch shape — gives two empty
        // strings and hides everything behind a bare "HTTP 404".
        assertEquals("index_not_found", e.type());
        assertEquals(404, e.status());
        assertFalse(e.getMessage().isBlank());
        assertTrue(e.retryable() == false);
    }

    @Test
    void ifVersionIsCompareAndSet() {
        String ix = index(books());
        wagon.index(ix, book("1", "a", 1937, List.of()), WriteOptions.refresh(Refresh.TRUE));

        assertThrows(VersionConflictException.class, () ->
                wagon.index(ix, book("1", "b", 1937, List.of()),
                        WriteOptions.ifVersion(99)));

        wagon.index(ix, book("1", "b", 1937, List.of()),
                WriteOptions.ifVersion(1).withRefresh(Refresh.TRUE));
        assertEquals("b", wagon.get(ix, "1").sourceAsMap().get("title"));
    }

    @Test
    void expressionRankingReadsLiveCounters() {
        String ix = index(books());
        wagon.bulk(ix, List.of(
                BulkOp.index(book("1", "rust in action", 2021, List.of())),
                BulkOp.index(book("2", "rust for rustaceans", 2021, List.of()))),
                WriteOptions.refresh(Refresh.TRUE));
        wagon.counters(ix, "2", List.of(CounterOp.incr("likes", 100)));

        SearchResponse r = wagon.search(ix, SearchRequest.of(
                Query.scriptScore(Query.match("title", "rust"),
                        "score() * (1.0 + counter(\"likes\"))").mode("replace")));
        // The counter was never committed and never reindexed, and it still
        // decided the order.
        assertEquals("2", r.first().id());
    }

    @Test
    void aggregationsComeBackKeyedByName() {
        String ix = index(books());
        wagon.bulk(ix, List.of(
                BulkOp.index(book("1", "a", 1937, List.of("fantasy"))),
                BulkOp.index(book("2", "b", 1954, List.of("fantasy"))),
                BulkOp.index(book("3", "c", 1949, List.of("dystopia")))),
                WriteOptions.refresh(Refresh.TRUE));

        SearchResponse r = wagon.search(ix, SearchRequest.of()
                .size(0)
                .agg("tags", Agg.terms("tags", 10))
                .agg("years", Agg.stats("year")));
        assertNotNull(r.aggs());
        assertTrue(r.aggs().containsKey("tags"), r.aggs().toString());
        assertTrue(r.aggs().containsKey("years"), r.aggs().toString());
    }

    @Test
    void countAnalyzeAndExplainAnswer() {
        String ix = index(books());
        wagon.index(ix, book("1", "The Hobbit", 1937, List.of()),
                WriteOptions.refresh(Refresh.TRUE));

        assertEquals(1L, wagon.count(ix, Query.match("title", "hobbit")).count());

        AnalyzeResponse a = wagon.analyze(ix, "The Hobbit", "title", null);
        assertTrue(a.terms().contains("hobbit"), a.terms().toString());

        ExplainResponse x = wagon.explain(ix, "1", Query.match("title", "hobbit"));
        assertTrue(x.matched());
        assertTrue(x.score() > 0);
    }

    @Test
    void theIndexReportsItsStats() {
        String ix = index(books());
        wagon.index(ix, book("1", "a", 1937, List.of()), WriteOptions.refresh(Refresh.TRUE));
        IndexInfo info = wagon.getIndex(ix);
        assertEquals(1L, info.stats().numDocs());
        // Names only: the list route answers {"indices": ["books", ...]},
        // not a list of objects. Two of this repository's other clients
        // declare it as a list of objects and cannot decode it.
        assertTrue(wagon.listIndices().contains(ix), wagon.listIndices().toString());
    }

    @Test
    void healthAndMetricsAnswer() {
        assertTrue(wagon.healthz());
        assertNotNull(wagon.readyz().get("ready"));
        assertTrue(wagon.metrics().contains("#"));
    }

    @Test
    void anIdWithASlashStillAddressesOneDocument() {
        String ix = index(books());
        wagon.index(ix, book("a/b", "slashed", 1937, List.of()),
                WriteOptions.refresh(Refresh.TRUE));
        assertTrue(wagon.get(ix, "a/b").found());
        wagon.delete(ix, "a/b", WriteOptions.refresh(Refresh.TRUE));
        assertFalse(wagon.get(ix, "a/b").found());
    }

    @Test
    void rawReachesWhatIsNotWrapped() {
        Object v = wagon.raw("GET", "/healthz", null, true);
        assertEquals("ok", Json.asMap(v).get("status"));
    }

    @Test
    void synonymsExpandAtIndexTime() {
        // Analyzers were missing from every client, so none could declare
        // a synonym group -- and no query option substitutes for one,
        // because the expansion happens when the document is indexed.
        String ix = index(IndexSchema.of()
                .idField("id")
                .analyzer(AnalyzerDef.of("withsyn")
                        .base("english")
                        .synonyms("laptop", "notebook", "computer"))
                .field(FieldDef.keyword("id"))
                .field(FieldDef.text("body", "withsyn"))
                // The control: same words, the stock analyzer.
                .field(FieldDef.text("plain")));

        wagon.bulk(ix, List.of(
                        BulkOp.index(Map.of("id", "1",
                                "body", "a fast laptop", "plain", "a fast laptop")),
                        BulkOp.index(Map.of("id", "2",
                                "body", "a slow desktop", "plain", "a slow desktop"))),
                WriteOptions.refresh(Refresh.TRUE));

        for (String needle : List.of("laptop", "notebook", "computer")) {
            SearchResponse r = wagon.search(ix,
                    SearchRequest.of().query(Query.match("body", needle)));
            assertEquals(List.of("1"), ids(r), needle + " should reach the laptop");
        }

        // Without the analyzer the same word finds nothing, which is what
        // makes the three above mean something.
        SearchResponse control = wagon.search(ix,
                SearchRequest.of().query(Query.match("plain", "notebook")));
        assertEquals(List.of(), ids(control), "the stock analyzer must not expand");
    }

    private static List<String> ids(SearchResponse r) {
        List<String> out = new ArrayList<>();
        for (Hit h : r.hits()) out.add(h.id());
        return out;
    }
}
