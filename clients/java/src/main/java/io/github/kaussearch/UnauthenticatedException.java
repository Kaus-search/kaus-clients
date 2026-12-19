package io.github.kaussearch;

/** Missing or unusable credentials. 401. */
public class UnauthenticatedException extends KausException {

    private static final long serialVersionUID = 1L;

    public UnauthenticatedException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
