package io.github.kaussearch;

/** The index already exists with a different schema. 409. */
public class AlreadyExistsException extends KausException {

    private static final long serialVersionUID = 1L;

    public AlreadyExistsException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
