package io.github.wagonse;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The transport, against a stub server from the JDK.
 *
 * <p>Retries, status mapping and the {@code Retry-After} header need a
 * server that misbehaves on demand, which a real Wagon will not do.
 */
class TransportTest {

    private HttpServer server;
    private String url;
    private final List<String> seen = Collections.synchronizedList(new ArrayList<>());
    private volatile BiConsumer<HttpExchange, String> handler;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String body;
            try (InputStream in = exchange.getRequestBody()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            try {
                handler.accept(exchange, body);
            } catch (RuntimeException e) {
                reply(exchange, 500, "{\"error\":{\"type\":\"internal\",\"message\":\"stub\"}}");
            }
        });
        server.start();
        url = "http://" + InetAddress.getLoopbackAddress().getHostAddress()
                + ":" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void reply(HttpExchange x, int status, String body) {
        try {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().add("Content-Type", "application/json");
            x.sendResponseHeaders(status, b.length);
            x.getResponseBody().write(b);
            x.close();
        } catch (IOException e) {
            throw new UncheckedIO(e);
        }
    }

    private static final class UncheckedIO extends RuntimeException {
        private static final long serialVersionUID = 1L;
        UncheckedIO(IOException e) { super(e); }
    }

    private WagonClient client() {
        return WagonClient.builder(url)
                .retry(new RetryPolicy(2, 1L, 2L))
                .requestTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Test
    void theNestedErrorEnvelopeBecomesATypedException() {
        handler = (x, b) -> reply(x, 404,
                "{\"error\":{\"type\":\"index_not_found\",\"message\":\"no such index `books`\"}}");
        try (WagonClient wagon = client()) {
            IndexNotFoundException e = assertThrows(IndexNotFoundException.class,
                    () -> wagon.getIndex("books"));
            assertEquals("index_not_found", e.type());
            assertEquals(404, e.status());
            assertTrue(e.getMessage().contains("no such index `books`"), e.getMessage());
            assertEquals("GET", e.method());
            assertEquals("/v1/indices/books", e.path());
        }
    }

    @Test
    void notLeaderIsNotAVersionConflict() {
        // Both are 409s and they call for opposite recoveries. A version
        // conflict means somebody else's write landed and yours did not:
        // re-read and decide again. `not_leader` means no write landed at
        // all, anywhere, so the same write is correct to send to the
        // current leader -- and re-reading would show nothing new.
        WagonException notLeader = Errors.fromResponse(409, "POST", "/p",
                "{\"error\":{\"type\":\"not_leader\","
                        + "\"message\":\"no longer the leader. The write was NOT applied\"}}",
                0);
        assertInstanceOf(NotLeaderException.class, notLeader);
        assertFalse(notLeader instanceof VersionConflictException);

        WagonException conflict = Errors.fromResponse(409, "POST", "/p",
                "{\"error\":{\"type\":\"version_conflict\",\"message\":\"3 != 4\"}}", 0);
        assertInstanceOf(VersionConflictException.class, conflict);
        assertFalse(conflict instanceof NotLeaderException);

        assertInstanceOf(QueryNotFoundException.class, Errors.fromResponse(404, "GET", "/p",
                "{\"error\":{\"type\":\"query_not_found\",\"message\":\"no q\"}}", 0));
    }

    @Test
    void everyErrorTypeLandsOnItsOwnClass() {
        Map<String, Class<? extends WagonException>> cases = Map.of(
                "doc_not_found", DocumentNotFoundException.class,
                "version_conflict", VersionConflictException.class,
                "already_exists", AlreadyExistsException.class,
                "schema", BadRequestException.class,
                "expr", BadRequestException.class,
                "unauthenticated", UnauthenticatedException.class,
                "forbidden", ForbiddenException.class,
                "too_costly", TooCostlyException.class,
                "timeout", ServerTimeoutException.class,
                "storage", ServerErrorException.class);
        try (WagonClient wagon = client()) {
            for (Map.Entry<String, Class<? extends WagonException>> e : cases.entrySet()) {
                handler = (x, b) -> reply(x, 400,
                        "{\"error\":{\"type\":\"" + e.getKey() + "\",\"message\":\"m\"}}");
                WagonException thrown = assertThrows(WagonException.class, () -> wagon.getIndex("i"));
                assertSame(e.getValue(), thrown.getClass(), e.getKey());
                assertEquals(e.getKey(), thrown.type());
            }
        }
    }

    @Test
    void aBodyThatIsNotTheEnvelopeStillBecomesATypedException() {
        handler = (x, b) -> reply(x, 502, "<html>bad gateway</html>");
        try (WagonClient wagon = WagonClient.builder(url).retry(RetryPolicy.none()).build()) {
            ServerErrorException e = assertThrows(ServerErrorException.class,
                    () -> wagon.getIndex("i"));
            assertEquals("internal", e.type());
            assertEquals(502, e.status());
            assertTrue(e.getMessage().contains("bad gateway"), e.getMessage());
        }
    }

    @Test
    void anEmptyErrorBodyStillSaysSomething() {
        handler = (x, b) -> reply(x, 503, "");
        try (WagonClient wagon = WagonClient.builder(url).retry(RetryPolicy.none()).build()) {
            WagonException e = assertThrows(WagonException.class, () -> wagon.getIndex("i"));
            assertTrue(e.getMessage().contains("HTTP 503"), e.getMessage());
        }
    }

    @Test
    void aReadIsRetried() {
        AtomicInteger n = new AtomicInteger();
        handler = (x, b) -> {
            if (n.incrementAndGet() < 3) {
                reply(x, 503, "{\"error\":{\"type\":\"internal\",\"message\":\"later\"}}");
            } else {
                reply(x, 200, "{\"schema\":{\"name\":\"books\"},\"stats\":{\"num_docs\":1}}");
            }
        };
        try (WagonClient wagon = client()) {
            assertEquals(1L, wagon.getIndex("books").stats().numDocs());
            assertEquals(3, n.get());
        }
    }

    @Test
    void aDocumentWriteIsNotRetried() {
        AtomicInteger n = new AtomicInteger();
        handler = (x, b) -> {
            n.incrementAndGet();
            reply(x, 503, "{\"error\":{\"type\":\"internal\",\"message\":\"later\"}}");
        };
        try (WagonClient wagon = client()) {
            assertThrows(ServerErrorException.class, () -> wagon.index("books", Map.of("id", "1")));
            // Once. The server has no idempotency key, so a second attempt
            // could index the document twice.
            assertEquals(1, n.get());
        }
    }

    @Test
    void aFourHundredIsNotRetried() {
        AtomicInteger n = new AtomicInteger();
        handler = (x, b) -> {
            n.incrementAndGet();
            reply(x, 400, "{\"error\":{\"type\":\"bad_request\",\"message\":\"no\"}}");
        };
        try (WagonClient wagon = client()) {
            assertThrows(BadRequestException.class, () -> wagon.getIndex("books"));
            assertEquals(1, n.get());
        }
    }

    @Test
    void retryAfterIsCarriedAndHonoured() {
        AtomicInteger n = new AtomicInteger();
        handler = (x, b) -> {
            if (n.incrementAndGet() == 1) {
                x.getResponseHeaders().add("Retry-After", "0");
                reply(x, 429, "{\"error\":{\"type\":\"too_many_requests\",\"message\":\"slow down\"}}");
            } else {
                reply(x, 200, "{\"schema\":{},\"stats\":{}}");
            }
        };
        try (WagonClient wagon = client()) {
            wagon.getIndex("books");
            assertEquals(2, n.get());
        }

        handler = (x, b) -> {
            x.getResponseHeaders().add("Retry-After", "7");
            reply(x, 429, "{\"error\":{\"type\":\"too_many_requests\",\"message\":\"slow down\"}}");
        };
        try (WagonClient wagon = WagonClient.builder(url).retry(RetryPolicy.none()).build()) {
            TooManyRequestsException e = assertThrows(TooManyRequestsException.class,
                    () -> wagon.getIndex("books"));
            assertEquals(7000L, e.retryAfterMillis());
            assertTrue(e.retryable());
        }
    }

    @Test
    void theBackoffIsExponentialWithFullJitter() {
        RetryPolicy p = new RetryPolicy(3, 100, 2000).withJitter(() -> 1.0);
        assertEquals(100L, p.sleepMillis(1, null));
        assertEquals(200L, p.sleepMillis(2, null));
        assertEquals(400L, p.sleepMillis(3, null));
        assertEquals(2000L, p.sleepMillis(9, null));

        RetryPolicy half = new RetryPolicy(3, 100, 2000).withJitter(() -> 0.5);
        assertEquals(50L, half.sleepMillis(1, null));

        // Retry-After wins over the computed backoff.
        WagonException e = Errors.fromResponse(429, "GET", "/x",
                "{\"error\":{\"type\":\"too_many_requests\",\"message\":\"m\"}}", 1234);
        assertEquals(1234L, p.sleepMillis(1, e));
    }

    @Test
    void credentialsGoOnEveryRequest() {
        List<String> auth = Collections.synchronizedList(new ArrayList<>());
        handler = (x, b) -> {
            auth.add(x.getRequestHeaders().getFirst("Authorization"));
            reply(x, 200, "{\"schema\":{},\"stats\":{}}");
        };
        try (WagonClient wagon = WagonClient.builder(url).apiKey("id", "secret").build()) {
            wagon.getIndex("books");
        }
        try (WagonClient wagon = WagonClient.builder(url).basicAuth("u", "p").build()) {
            wagon.getIndex("books");
        }
        assertEquals("ApiKey aWQ6c2VjcmV0", auth.get(0));
        assertEquals("Basic dTpw", auth.get(1));
    }

    @Test
    void theWriteParametersGoOnTheQueryString() {
        handler = (x, b) -> reply(x, 200, "{\"index\":\"i\",\"id\":\"1\",\"result\":\"created\"}");
        try (WagonClient wagon = client()) {
            wagon.index("i", Map.of("id", "1"),
                    WriteOptions.refresh(Refresh.TRUE).withIfVersion(0));
            wagon.index("i", Map.of("id", "1"));
            wagon.index("i", Map.of("id", "1"), WriteOptions.ifVersion(4));
        }
        assertEquals("POST /v1/indices/i/_doc?refresh=true&if_version=0", seen.get(0));
        assertEquals("POST /v1/indices/i/_doc", seen.get(1));
        assertEquals("POST /v1/indices/i/_doc?if_version=4", seen.get(2));
    }

    @Test
    void theIdGoesInTheBodyForUpdateAndCounters() {
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        handler = (x, b) -> {
            bodies.add(b);
            reply(x, 200, "{\"index\":\"i\",\"id\":\"1\",\"result\":\"updated\"}");
        };
        try (WagonClient wagon = client()) {
            wagon.update("i", "p1", List.of(UpdateOp.set("t", "x")));
            wagon.counters("i", "p1", List.of(CounterOp.incr("likes", 1)));
        }
        // Not /_update/p1: that path does not exist, and POST to
        // /_counters/{id} answers 405.
        assertEquals("POST /v1/indices/i/_update", seen.get(0));
        assertEquals("POST /v1/indices/i/_counters", seen.get(1));
        assertTrue(bodies.get(0).startsWith("{\"id\":\"p1\",\"ops\":["), bodies.get(0));
        assertTrue(bodies.get(1).startsWith("{\"id\":\"p1\",\"ops\":["), bodies.get(1));
    }

    @Test
    void bulkSendsNewlineDelimitedJson() {
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        List<String> types = Collections.synchronizedList(new ArrayList<>());
        handler = (x, b) -> {
            bodies.add(b);
            types.add(x.getRequestHeaders().getFirst("Content-Type"));
            reply(x, 200, "{\"took_ms\":1,\"errors\":false,\"items\":[]}");
        };
        try (WagonClient wagon = client()) {
            wagon.bulk("i", List.of(BulkOp.index(Map.of("id", "1")), BulkOp.delete("2")));
        }
        assertEquals("application/x-ndjson", types.get(0));
        assertEquals("{\"op\":\"index\",\"doc\":{\"id\":\"1\"}}\n{\"op\":\"delete\",\"id\":\"2\"}\n",
                bodies.get(0));
    }

    @Test
    void aBulkWithFailedLinesIsNotAnException() {
        handler = (x, b) -> reply(x, 200, "{\"took_ms\":3,\"errors\":true,\"items\":["
                + "{\"item\":0,\"op\":\"index\",\"status\":201,\"id\":\"1\"},"
                + "{\"item\":1,\"op\":\"index\",\"status\":400,"
                + "\"error\":{\"type\":\"schema\",\"message\":\"bad\"}}]}");
        try (WagonClient wagon = client()) {
            BulkResponse r = wagon.bulk("i", List.of(BulkOp.delete("1")));
            assertTrue(r.errors());
            assertEquals(2, r.items().size());
            assertEquals(1, r.failures().size());
            assertEquals("schema", r.failures().get(0).error().get("type"));
            // A 201 is a success, not an absent error key.
            assertEquals(false, r.items().get(0).failed());
        }
    }

    @Test
    void aMissingDocumentIsNormalisedWhicheverWayTheServerSaysIt() {
        handler = (x, b) -> reply(x, 404,
                "{\"error\":{\"type\":\"doc_not_found\",\"message\":\"no\"}}");
        try (WagonClient wagon = client()) {
            assertEquals(false, wagon.get("i", "1").found());
        }
        handler = (x, b) -> reply(x, 200, "{\"index\":\"i\",\"id\":\"1\",\"found\":false}");
        try (WagonClient wagon = client()) {
            assertEquals(false, wagon.get("i", "1").found());
        }
    }

    @Test
    void aConnectionFailureIsItsOwnException() {
        int port = server.getAddress().getPort();
        server.stop(0);
        try (WagonClient wagon = WagonClient.builder("http://127.0.0.1:" + port)
                .retry(RetryPolicy.none())
                .connectTimeout(Duration.ofMillis(300))
                .build()) {
            ConnectionException e = assertThrows(ConnectionException.class,
                    () -> wagon.getIndex("books"));
            assertEquals(0, e.status());
            assertTrue(e.getCause() instanceof IOException);
        }
        // Restarting is the @AfterEach's job; give it something to stop.
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.start();
        } catch (IOException ignored) {
            // Nothing to do: the test has already made its point.
        }
    }

    @Test
    void anEmptyUpdateIsRefusedBeforeItIsSent() {
        try (WagonClient wagon = client()) {
            assertThrows(IllegalArgumentException.class,
                    () -> wagon.update("i", "1", List.of()));
            assertThrows(IllegalArgumentException.class,
                    () -> wagon.counters("i", "1", List.of()));
        }
        assertEquals(0, seen.size());
    }

    @Test
    void aBadUrlIsRefusedAtBuildTime() {
        assertThrows(IllegalArgumentException.class, () -> WagonClient.builder(""));
        assertThrows(IllegalArgumentException.class, () -> WagonClient.builder("127.0.0.1:9200"));
        assertEquals("http://x:1", WagonClient.builder("http://x:1///").build().url());
    }
}
