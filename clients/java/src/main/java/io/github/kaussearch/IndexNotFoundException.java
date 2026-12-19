package io.github.kaussearch;

/** No such index. {@code index_not_found}, 404. */
public class IndexNotFoundException extends KausException {

    private static final long serialVersionUID = 1L;

    public IndexNotFoundException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
