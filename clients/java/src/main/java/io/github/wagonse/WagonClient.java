package io.github.wagonse;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A client for one Wagon server.
 *
 * <pre>{@code
 * try (WagonClient wagon = WagonClient.builder("http://127.0.0.1:9200").build()) {
 *     wagon.createIndex("books", IndexSchema.of()
 *             .idField("id")
 *             .field(FieldDef.keyword("id"))
 *             .field(FieldDef.text("title"))
 *             .field(FieldDef.i64("year").fast(true))
 *             .counter(CounterDef.i64("likes")));
 *
 *     wagon.index("books", Map.of("id", "1", "title", "The Hobbit", "year", 1937),
 *             WriteOptions.refresh(Refresh.TRUE));
 *
 *     SearchResponse r = wagon.search("books", SearchRequest.of(Query.match("title", "hobbit")));
 *     System.out.println(r.total() + " " + r.first().source());
 * }
 * }</pre>
 *
 * <p>Thread-safe and meant to be shared: one per server for the life of the
 * process. It holds a connection pool, and a client that opens a TCP
 * connection per search spends longer in the handshake than Wagon spends
 * searching.
 *
 * <p><b>What is retried.</b> Reads and schema writes are retried with
 * exponential backoff and full jitter; document writes are not, because the
 * server has no idempotency key and a reset cannot tell you whether the
 * request arrived. Each method's documentation says which it is.
 */
public final class WagonClient implements AutoCloseable {

    private final HttpClient http;
    private final String baseUrl;
    private final String authorization;
    private final Duration requestTimeout;
    private final RetryPolicy retry;
    private final ExecutorService executor;

    private WagonClient(Builder b) {
        this.baseUrl = b.url;
        this.authorization = b.authorization;
        this.requestTimeout = b.requestTimeout;
        this.retry = b.retry;
        if (b.http != null) {
            this.http = b.http;
            this.executor = null;
        } else {
            // Daemon threads, so a program that forgot to close the client
            // still exits. The JDK's default pool is not daemon, and a
            // command-line tool that indexed one document and returned would
            // otherwise hang for its keep-alive.
            this.executor = Executors.newCachedThreadPool(daemonFactory());
            this.http = HttpClient.newBuilder()
                    .version(b.version)
                    .connectTimeout(b.connectTimeout)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .executor(this.executor)
                    .build();
        }
    }

    private static ThreadFactory daemonFactory() {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, "wagon-client-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /**
     * A builder for a client pointed at {@code url}, for example
     * {@code http://127.0.0.1:9200}.
     */
    public static Builder builder(String url) {
        return new Builder(url);
    }

    /** A client with every default, pointed at {@code url}. */
    public static WagonClient create(String url) {
        return builder(url).build();
    }

    /** The server this client talks to, without a trailing slash. */
    public String url() {
        return baseUrl;
    }

    /**
     * Shuts down the thread pool this client created. A client built with
     * {@link Builder#httpClient} leaves that one alone, since something else
     * owns it.
     *
     * <p>Calling it is good manners rather than a requirement: the pool's
     * threads are daemons, so a program that forgets still exits. Do not
     * call it while another thread is mid-request.
     */
    @Override
    public void close() {
        if (executor != null) {
            executor.shutdown();
        }
    }

    // ================================================================ builder

    /** Builds a {@link WagonClient}. */
    public static final class Builder {
        private final String url;
        private String authorization;
        private Duration requestTimeout = Duration.ofSeconds(30);
        private Duration connectTimeout = Duration.ofSeconds(5);
        private RetryPolicy retry = RetryPolicy.defaults();
        private HttpClient http;
        // HTTP/1.1 rather than the JDK's HTTP/2 default. Wagon serves
        // HTTP/1.1, and asking for 2 on a cleartext connection costs an
        // Upgrade header on every request for an upgrade that never happens.
        private HttpClient.Version version = HttpClient.Version.HTTP_1_1;

        private Builder(String url) {
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("url is required");
            }
            String u = url.trim();
            while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
            try {
                URI parsed = new URI(u);
                if (parsed.getScheme() == null || parsed.getHost() == null) {
                    throw new IllegalArgumentException("url needs a scheme and a host: " + url);
                }
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException("url is not a URI: " + url, e);
            }
            this.url = u;
        }

        /** Send {@code Authorization: ApiKey <base64 of id:secret>}. */
        public Builder apiKey(String id, String secret) {
            this.authorization = "ApiKey " + b64(id + ":" + secret);
            return this;
        }

        /** Send {@code Authorization: Basic <base64 of username:password>}. */
        public Builder basicAuth(String username, String password) {
            this.authorization = "Basic " + b64(username + ":" + password);
            return this;
        }

        /** Send an {@code Authorization} header value you built yourself. */
        public Builder authorization(String header) {
            this.authorization = header;
            return this;
        }

        /** How long one attempt may take. Default 30 s. */
        public Builder requestTimeout(Duration timeout) {
            this.requestTimeout = timeout;
            return this;
        }

        /** How long a connect may take. Default 5 s. Ignored with {@link #httpClient}. */
        public Builder connectTimeout(Duration timeout) {
            this.connectTimeout = timeout;
            return this;
        }

        /** How safe-to-repeat requests are retried. */
        public Builder retry(RetryPolicy retry) {
            this.retry = retry == null ? RetryPolicy.none() : retry;
            return this;
        }

        /**
         * Use an {@link HttpClient} you built yourself, for a proxy, a
         * custom {@code SSLContext}, an executor, or a shared pool. The
         * client will not close it.
         */
        public Builder httpClient(HttpClient http) {
            this.http = http;
            return this;
        }

        /** The HTTP version to ask for. Default {@code HTTP_1_1}. */
        public Builder httpVersion(HttpClient.Version version) {
            this.version = version;
            return this;
        }

        /** Builds the client. */
        public WagonClient build() {
            return new WagonClient(this);
        }

        private static String b64(String s) {
            return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    // ================================================================ indices

    /**
     * The names of every index on this server. Retried.
     *
     * <p>Names only: the route answers {@code {"indices": ["books", ...]}}.
     * Call {@link #getIndex} for a schema and its stats.
     */
    public List<String> listIndices() {
        Map<String, Object> body = obj(req("GET", "/v1/indices", null, true));
        List<String> out = new ArrayList<>();
        for (Object o : Json.asList(body.get("indices"))) {
            if (o instanceof String s) out.add(s);
        }
        return out;
    }

    /**
     * Creates an index from a schema. Retried: creating an index twice with
     * the same schema is the same index.
     */
    public Acknowledged createIndex(String index, IndexSchema schema) {
        Map<String, Object> body = new LinkedHashMap<>(schema.asMap());
        body.putIfAbsent("name", index);
        return Acknowledged.from(obj(req("PUT", "/v1/indices/" + seg(index), encode(body), true)));
    }

    /** An index's schema and stats. Retried. */
    public IndexInfo getIndex(String index) {
        return IndexInfo.from(obj(req("GET", "/v1/indices/" + seg(index), null, true)));
    }

    /** Deletes an index and everything in it. Retried. */
    public Acknowledged deleteIndex(String index) {
        return Acknowledged.from(obj(req("DELETE", "/v1/indices/" + seg(index), null, true)));
    }

    /** Adopts a new schema, which is how a shard placement changes. Retried. */
    public Acknowledged putSchema(String index, IndexSchema schema) {
        Map<String, Object> body = new LinkedHashMap<>(schema.asMap());
        body.putIfAbsent("name", index);
        return Acknowledged.from(
                obj(req("PUT", "/v1/indices/" + seg(index) + "/_schema", encode(body), true)));
    }

    /**
     * Commits now, making every write so far visible to search. Retried.
     *
     * <p>Committing per write is the slowest thing you can ask of the engine.
     * Use it in a test, after a bulk load, or when a user must see their own
     * write; otherwise let the index's commit interval do it.
     */
    public void refresh(String index) {
        req("POST", "/v1/indices/" + seg(index) + "/_refresh", encode(Map.of()), true);
    }

    // ============================================================== documents

    /**
     * Indexes a document, replacing any existing one with the same id.
     *
     * <p><b>Not retried</b> on a connection failure: the server has no
     * idempotency key, so a reset cannot tell you whether the document was
     * indexed, and repeating could index it twice.
     */
    public WriteResponse index(String index, Map<String, Object> doc) {
        return index(index, doc, WriteOptions.NONE);
    }

    /** Indexes a document. Not retried. */
    public WriteResponse index(String index, Map<String, Object> doc, WriteOptions options) {
        return WriteResponse.from(obj(req("POST",
                "/v1/indices/" + seg(index) + "/_doc" + writeParams(options),
                encode(doc), false)));
    }

    /**
     * Applies field-level operations to one document.
     *
     * <p>The id goes in the body, not the path: this is
     * {@code POST /v1/indices/{index}/_update} with {@code {"id": ..., "ops": [...]}}.
     *
     * <p>Not retried: an {@code incr} applied twice is wrong and nothing
     * afterwards corrects it.
     */
    public WriteResponse update(String index, String id, List<UpdateOp> ops) {
        return update(index, id, ops, null, WriteOptions.NONE);
    }

    /** Applies field-level operations, creating {@code upsert} if no document exists. Not retried. */
    public WriteResponse update(String index, String id, List<UpdateOp> ops,
                                Map<String, Object> upsert) {
        return update(index, id, ops, upsert, WriteOptions.NONE);
    }

    /** Applies field-level operations. Not retried. */
    public WriteResponse update(String index, String id, List<UpdateOp> ops,
                                Map<String, Object> upsert, WriteOptions options) {
        if (ops == null || ops.isEmpty()) {
            throw new IllegalArgumentException("update needs at least one operation");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("ops", ops);
        if (upsert != null) body.put("upsert", upsert);
        return WriteResponse.from(obj(req("POST",
                "/v1/indices/" + seg(index) + "/_update" + writeParams(options),
                encode(body), false)));
    }

    /**
     * Applies in-place counter operations. The engine's reason to exist: a
     * like or a view costs no read, no merge, no reindex and no commit, and
     * it is read live during scoring.
     *
     * <p>The id goes in the body, as it does for {@link #update}.
     * {@code POST /v1/indices/{index}/_counters/{id}} answers 405.
     *
     * <p>Not retried. Repeating an {@code incr} gives a number that is wrong
     * and that nothing afterwards will correct.
     */
    public WriteResponse counters(String index, String id, List<CounterOp> ops) {
        return counters(index, id, ops, WriteOptions.NONE);
    }

    /** Applies in-place counter operations. Not retried. */
    public WriteResponse counters(String index, String id, List<CounterOp> ops,
                                  WriteOptions options) {
        if (ops == null || ops.isEmpty()) {
            throw new IllegalArgumentException("counters needs at least one operation");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("ops", ops);
        return WriteResponse.from(obj(req("POST",
                "/v1/indices/" + seg(index) + "/_counters" + writeParams(options),
                encode(body), false)));
    }

    /** Deletes a document. Not retried. */
    public WriteResponse delete(String index, String id) {
        return delete(index, id, WriteOptions.NONE);
    }

    /** Deletes a document. Not retried. */
    public WriteResponse delete(String index, String id, WriteOptions options) {
        return WriteResponse.from(obj(req("DELETE",
                "/v1/indices/" + seg(index) + "/_doc/" + seg(id) + writeParams(options),
                null, false)));
    }

    /**
     * Applies many operations in one request.
     *
     * <p>The body is newline-delimited: one tagged object per line, not the
     * action-then-source pair Elasticsearch uses. See {@link BulkOp}.
     *
     * <p>A bulk request answers 200 even when lines failed, so this does not
     * throw for them. Walk {@link BulkResponse#failures()}.
     *
     * <p>Not retried.
     */
    public BulkResponse bulk(String index, List<BulkOp> ops) {
        return bulk(index, ops, WriteOptions.NONE);
    }

    /** Applies many operations in one request. Not retried. */
    public BulkResponse bulk(String index, List<BulkOp> ops, WriteOptions options) {
        StringBuilder ndjson = new StringBuilder();
        for (BulkOp op : ops) {
            ndjson.append(Json.encode(op)).append('\n');
        }
        Body body = new Body(ndjson.toString(), "application/x-ndjson");
        return BulkResponse.from(obj(req("POST",
                "/v1/indices/" + seg(index) + "/_bulk" + writeParams(options),
                body, false)));
    }

    /**
     * Reads one document from the document store, which is a map rather than
     * the index, so it is immediately consistent and does not wait for a
     * commit.
     *
     * <p>A missing document is a response with {@code found} false, never an
     * exception: the server answers that as a 404 on some engines and as a
     * 200 with {@code found: false} on others, and the difference is not
     * something a caller should have to handle.
     *
     * <p>Retried.
     */
    public GetResponse get(String index, String id) {
        try {
            return GetResponse.from(obj(req("GET",
                    "/v1/indices/" + seg(index) + "/_doc/" + seg(id), null, true)));
        } catch (DocumentNotFoundException e) {
            return GetResponse.notFound(index, id);
        }
    }

    /** Reads many documents in one request. Retried. */
    public MgetResponse mget(String index, List<String> ids) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ids", ids);
        return MgetResponse.from(obj(req("POST",
                "/v1/indices/" + seg(index) + "/_mget", encode(body), true)));
    }

    // ================================================================= search

    /** Searches an index. Retried. */
    public SearchResponse search(String index, SearchRequest request) {
        Map<String, Object> body = new LinkedHashMap<>(request.asMap());
        body.put("index", index);
        return SearchResponse.from(obj(req("POST",
                "/v1/indices/" + seg(index) + "/_search", encode(body), true)));
    }

    /** Searches an index for one query, with the server's defaults for the rest. Retried. */
    public SearchResponse search(String index, Query query) {
        return search(index, SearchRequest.of(query));
    }

    /** How many documents match, without returning any. Retried. */
    public CountResponse count(String index, Query query) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("index", index);
        body.put("query", query);
        return CountResponse.from(obj(req("POST",
                "/v1/indices/" + seg(index) + "/_count", encode(body), true)));
    }

    /**
     * The tokens an analyzer produces for some text. The way to find out why
     * a query did not match: run the field's analyzer over the document's
     * text and over the query's, and compare.
     *
     * <p>Give either {@code field} or {@code analyzer}; the other may be null.
     * Retried.
     */
    public AnalyzeResponse analyze(String index, String text, String field, String analyzer) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("text", text);
        if (field != null) body.put("field", field);
        if (analyzer != null) body.put("analyzer", analyzer);
        return AnalyzeResponse.from(obj(req("POST",
                "/v1/indices/" + seg(index) + "/_analyze", encode(body), true)));
    }

    /** Why one document scored what it scored for one query. Retried. */
    public ExplainResponse explain(String index, String id, Query query) {
        return explain(index, id, query, null);
    }

    /** Why one document scored what it scored, with expression parameters. Retried. */
    public ExplainResponse explain(String index, String id, Query query,
                                   Map<String, Object> params) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("query", query);
        if (params != null) body.put("params", params);
        return ExplainResponse.from(obj(req("POST",
                "/v1/indices/" + seg(index) + "/_explain", encode(body), true)));
    }

    // ========================================================= named queries

    /**
     * The query templates registered on this server.
     *
     * <p>A template holds the query, the ranking expression, the collapse and
     * the sort, so a ranking change ships by re-registering the template
     * rather than by releasing every client. Retried.
     */
    public List<Map<String, Object>> listNamedQueries() {
        Object body = json(req("GET", "/v1/q", null, true));
        List<Object> arr = body instanceof List ? Json.asList(body)
                : Json.asList(Json.get(Json.asMap(body), "queries"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : arr) {
            Map<String, Object> m = Json.asMap(o);
            if (m != null) out.add(m);
        }
        return out;
    }

    /** Registers a query template. Retried: registering the same template twice is the same template. */
    public void putNamedQuery(String name, Map<String, Object> template) {
        req("PUT", "/v1/q/" + seg(name), encode(template), true);
    }

    /** Runs a registered template with parameters. Retried. */
    public SearchResponse runNamedQuery(String name, Map<String, String> params) {
        StringBuilder qs = new StringBuilder();
        if (params != null) {
            for (Map.Entry<String, String> e : params.entrySet()) {
                qs.append(qs.length() == 0 ? '?' : '&')
                  .append(urlEncode(e.getKey())).append('=').append(urlEncode(e.getValue()));
            }
        }
        return SearchResponse.from(obj(req("GET", "/v1/q/" + seg(name) + qs, null, true)));
    }

    /** Removes a query template. Retried. */
    public void deleteNamedQuery(String name) {
        req("DELETE", "/v1/q/" + seg(name), null, true);
    }

    // ================================================================ cluster

    /** Whether this node accepts writes. Retried. */
    public Map<String, Object> getRole() {
        return obj(req("GET", "/v1/_cluster/role", null, true));
    }

    /** Promotes or demotes this node without a restart. Retried. */
    public void setRole(String role) {
        req("PUT", "/v1/_cluster/role", encode(Map.of("role", role)), true);
    }

    /** Takes over a shard whose leader is gone. Not retried: it changes who owns the shard. */
    public Map<String, Object> promote(String index, int shard, boolean force) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("index", index);
        body.put("shard", shard);
        body.put("force", force);
        return obj(req("POST", "/v1/_cluster/promote", encode(body), false));
    }

    /** The current log filter. Retried. */
    public Map<String, Object> getLogging() {
        return obj(req("GET", "/v1/_logging", null, true));
    }

    /** Changes the log filter at runtime. Retried. */
    public void setLogging(String level) {
        req("PUT", "/v1/_logging", encode(Map.of("level", level)), true);
    }

    /** Liveness. Never touches the engine, so it stays fast under load. Retried. */
    public boolean healthz() {
        req("GET", "/healthz", null, true);
        return true;
    }

    /** Readiness: whether this node can serve. Retried. */
    public Map<String, Object> readyz() {
        return obj(req("GET", "/readyz", null, true));
    }

    /** The cluster's view of itself, one probe per node. Retried. */
    public Map<String, Object> clusterHealth(String index) {
        String path = "/_cluster/health";
        if (index != null && !index.isEmpty()) path += "?index=" + urlEncode(index);
        return obj(req("GET", path, null, true));
    }

    /** The Prometheus exposition text, unparsed. Retried. */
    public String metrics() {
        return req("GET", "/metrics", null, true).body;
    }

    // ============================================================== snapshots

    /** Takes a local snapshot. Not retried. */
    public Map<String, Object> snapshot() {
        return obj(req("POST", "/v1/_snapshot", encode(Map.of()), false));
    }

    /** The registered snapshot repositories. Retried. */
    public Map<String, Object> listRepositories() {
        return obj(req("GET", "/v1/_snapshot", null, true));
    }

    /** Registers a repository. Retried. */
    public void putRepository(String repo, Map<String, Object> settings) {
        req("PUT", "/v1/_snapshot/" + seg(repo), encode(settings), true);
    }

    /** One repository's settings. Retried. */
    public Map<String, Object> getRepository(String repo) {
        return obj(req("GET", "/v1/_snapshot/" + seg(repo), null, true));
    }

    /** Removes a repository. The backups in it are not deleted. Retried. */
    public void deleteRepository(String repo) {
        req("DELETE", "/v1/_snapshot/" + seg(repo), null, true);
    }

    /** Backs up into a repository. Not retried. */
    public Map<String, Object> backup(String repo, String name) {
        return obj(req("PUT", "/v1/_snapshot/" + seg(repo) + "/" + seg(name),
                encode(Map.of()), false));
    }

    /** What is in a repository. Retried. */
    public Map<String, Object> listBackups(String repo) {
        return obj(req("GET", "/v1/_snapshot/" + seg(repo) + "/_all", null, true));
    }

    /** Deletes one backup. Retried. */
    public void deleteBackup(String repo, String name) {
        req("DELETE", "/v1/_snapshot/" + seg(repo) + "/" + seg(name), null, true);
    }

    /** Restores from a backup. Not retried: it replaces data. */
    public Map<String, Object> restore(String repo, String name, List<String> indices) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (indices != null && !indices.isEmpty()) body.put("indices", indices);
        return obj(req("POST", "/v1/_snapshot/" + seg(repo) + "/" + seg(name) + "/_restore",
                encode(body), false));
    }

    // ==================================================== the escape hatch

    /**
     * Any request at all, for the Elasticsearch-compatible surface and for a
     * server newer than this client.
     *
     * @param method the HTTP method
     * @param path the path, starting with {@code /}, query string included
     * @param body a value to encode as JSON, or null for no body
     * @param idempotent whether repeating the request is safe; false unless
     *        you are sure, because this client cannot tell
     * @return the decoded JSON response, or the raw text when it was not JSON
     */
    public Object raw(String method, String path, Object body, boolean idempotent) {
        Response r = req(method, path, body == null ? null : encode(body), idempotent);
        if (r.body == null || r.body.isBlank()) return null;
        try {
            return Json.decode(r.body);
        } catch (DecodeException e) {
            return r.body;
        }
    }

    // ============================================================= transport

    private record Body(String text, String contentType) {}

    private record Response(int status, String body) {}

    private static Body encode(Object v) {
        return new Body(Json.encode(v), "application/json");
    }

    private Response req(String method, String path, Body body, boolean idempotent) {
        int attempts = 1 + (idempotent ? retry.retries() : 0);
        WagonException last = null;

        for (int attempt = 0; attempt < attempts; attempt++) {
            if (attempt > 0) {
                long wait = retry.sleepMillis(attempt, last);
                if (wait > 0) {
                    try {
                        Thread.sleep(wait);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new ConnectionException("interrupted while backing off", e);
                    }
                }
            }

            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(requestTimeout)
                    .header("Accept", "application/json");
            if (authorization != null) rb.header("Authorization", authorization);
            if (body == null) {
                rb.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                rb.header("Content-Type", body.contentType());
                rb.method(method, HttpRequest.BodyPublishers.ofString(body.text(), StandardCharsets.UTF_8));
            }

            HttpResponse<String> res;
            try {
                res = http.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (IOException e) {
                last = new ConnectionException(method + " " + path + ": " + e, e);
                if (attempt + 1 < attempts) continue;
                throw last;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ConnectionException(method + " " + path + ": interrupted", e);
            }

            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                return new Response(res.statusCode(), res.body());
            }

            long retryAfter = Errors.retryAfterMillis(
                    res.headers().firstValue("retry-after").orElse(null));
            WagonException err = Errors.fromResponse(
                    res.statusCode(), method, path, res.body(), retryAfter);
            last = err;
            if (!err.retryable() || attempt + 1 >= attempts) throw err;
        }
        throw last;
    }

    private Object json(Response r) {
        if (r.body == null || r.body.isBlank()) return null;
        return Json.decode(r.body);
    }

    private Map<String, Object> obj(Response r) {
        Object v = json(r);
        Map<String, Object> m = Json.asMap(v);
        if (m == null) {
            throw new DecodeException("expected a JSON object, got "
                    + (v == null ? "an empty body" : v.getClass().getSimpleName()));
        }
        return m;
    }

    private static String writeParams(WriteOptions o) {
        if (o == null) return "";
        StringBuilder qs = new StringBuilder();
        String refresh = o.refresh() == null ? null : o.refresh().wire();
        if (refresh != null) {
            qs.append("?refresh=").append(refresh);
        }
        if (o.ifVersion() != null) {
            qs.append(qs.length() == 0 ? '?' : '&').append("if_version=").append(o.ifVersion());
        }
        return qs.toString();
    }

    /**
     * Percent-encodes one path segment.
     *
     * <p>{@code URLEncoder} is for form bodies, not paths: it turns a space
     * into {@code +}, which in a path means a literal plus. Index names,
     * document ids, repository and snapshot names all come from callers, and
     * an id with a slash in it would otherwise change which route the server
     * sees.
     */
    static String seg(String s) {
        StringBuilder out = new StringBuilder(s.length());
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        for (byte b : bytes) {
            int c = b & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                   .append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return out.toString();
    }

    /** Percent-encodes a query-string value. Same rules as {@link #seg}. */
    static String urlEncode(String s) {
        return seg(s);
    }
}
