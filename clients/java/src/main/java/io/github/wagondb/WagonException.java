package io.github.wagondb;

import java.util.Map;

/**
 * Anything that went wrong talking to Wagon.
 *
 * <p>The server answers every failure with
 * {@code {"error": {"type": "...", "message": "..."}}} and a status from its
 * own error-to-status table. {@link #type()} is that {@code type}, carried
 * through unchanged, and it is what you should branch on: {@code bad_request},
 * {@code schema}, {@code expr} and {@code query} are all 400, so the status
 * does not separate them.
 *
 * <p>For the common kinds there is a subclass, so you can catch instead of
 * branching:
 *
 * <pre>{@code
 * try {
 *     wagon.get("posts", "p1");
 * } catch (DocumentNotFoundException e) {
 *     // there is no such document
 * } catch (WagonException e) {
 *     // e.type(), e.status(), e.getMessage()
 * }
 * }</pre>
 *
 * <p>These are unchecked. Every call in this client can fail, the official
 * Elasticsearch and OpenSearch Java clients also throw their API errors
 * unchecked, and a checked exception on every method would make the client
 * unusable inside a stream or a lambda. {@link ConnectionException} and
 * {@link DecodeException} are unchecked for the same reason, and both carry
 * the underlying {@code IOException} as their cause.
 */
public class WagonException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String type;
    private final int status;
    private final String method;
    private final String path;
    private final transient Object body;
    private final long retryAfterMillis;

    /** The general case: build one of these only when no subclass fits. */
    public WagonException(String type, String message, int status, String method,
                         String path, Object body, long retryAfterMillis) {
        super(render(type, message, status, method, path));
        this.type = type;
        this.status = status;
        this.method = method;
        this.path = path;
        this.body = body;
        this.retryAfterMillis = retryAfterMillis;
    }

    WagonException(String message, Throwable cause) {
        super(message, cause);
        this.type = "";
        this.status = 0;
        this.method = "";
        this.path = "";
        this.body = null;
        this.retryAfterMillis = 0L;
    }

    private static String render(String type, String message, int status,
                                 String method, String path) {
        StringBuilder b = new StringBuilder("wagon: ");
        if (status > 0) b.append(status).append(' ');
        if (type != null && !type.isEmpty()) b.append(type).append(": ");
        b.append(message);
        if (method != null && !method.isEmpty()) {
            b.append(" (").append(method).append(' ').append(path).append(')');
        }
        return b.toString();
    }

    /** The server's {@code error.type}. Branch on this, not on the status. */
    public String type() { return type; }

    /** The HTTP status, or 0 when no response was produced. */
    public int status() { return status; }

    /** The HTTP method of the request that failed. */
    public String method() { return method; }

    /** The path of the request that failed. */
    public String path() { return path; }

    /** The parsed response body, when it was JSON. Otherwise null. */
    public Object body() { return body; }

    /** The response body as a map, when it was a JSON object. Otherwise null. */
    public Map<String, Object> bodyAsMap() { return Json.asMap(body); }

    /** {@code Retry-After} in milliseconds, 0 when the header was absent. */
    public long retryAfterMillis() { return retryAfterMillis; }

    /**
     * Whether repeating this request could succeed. True for 429 and for
     * 500, 502, 503 and 504; true for a connection failure. It says nothing
     * about whether repeating is <em>safe</em> — see the retry rule in the
     * README.
     */
    public boolean retryable() {
        return status == 429 || status == 500 || status == 502
                || status == 503 || status == 504;
    }
}
