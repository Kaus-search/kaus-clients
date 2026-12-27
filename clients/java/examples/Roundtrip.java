// Extracted from README.md. Do not edit here: edit the README's first
// java block, and `mvn -B verify` in CI re-extracts and runs this.
import io.github.wagondb.*;
import java.util.List;
import java.util.Map;

public class Roundtrip {
    public static void main(String[] args) {
        try (WagonClient wagon = WagonClient.create("http://127.0.0.1:9200")) {

            wagon.createIndex("books", IndexSchema.of()
                    .idField("id")
                    .field(FieldDef.keyword("id"))
                    .field(FieldDef.text("title"))
                    .field(FieldDef.i64("year").fast(true))
                    .field(FieldDef.keyword("tags").multi(true).fast(true))
                    .counter(CounterDef.i64("likes").defaultValue(0)));

            wagon.bulk("books", List.of(
                    BulkOp.index(Map.of("id", "1", "title", "The Hobbit",
                            "year", 1937, "tags", List.of("fantasy"))),
                    BulkOp.index(Map.of("id", "2", "title", "The Lord of the Rings",
                            "year", 1954, "tags", List.of("fantasy")))),
                    WriteOptions.refresh(Refresh.TRUE));

            // A like costs no read, no merge, no reindex and no commit.
            wagon.counters("books", "2", List.of(CounterOp.incr("likes", 120)));

            // And it is read live while ranking, by the expression below.
            // 1.0 + saturation(...) rather than a bare multiply, because a
            // bare multiply scores every document with no likes at zero.
            SearchResponse r = wagon.search("books", SearchRequest.of(
                    Query.scriptScore(
                            Query.bool()
                                    .must(Query.match("title", "the"))
                                    .filter(Query.range("year").gte(1930)),
                            "score() * (1.0 + saturation(counter(\"likes\"), 50.0))")
                    .mode("replace")));

            for (Hit hit : r.hits()) {
                System.out.printf("%.3f  %s%n", hit.score(), hit.source().get("title"));
            }

            GetResponse doc = wagon.get("books", "1");
            System.out.println(doc.version() + " " + doc.sourceAsMap());

            wagon.deleteIndex("books");
        }
    }
}
