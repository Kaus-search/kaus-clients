package io.github.kaussearch;

/** Authenticated, and not permitted. 403. */
public class ForbiddenException extends KausException {

    private static final long serialVersionUID = 1L;

    public ForbiddenException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
