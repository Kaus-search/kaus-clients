package io.github.kaussearch;

/** No such stored query. {@code query_not_found}, 404. */
public class QueryNotFoundException extends KausException {

    private static final long serialVersionUID = 1L;

    public QueryNotFoundException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
