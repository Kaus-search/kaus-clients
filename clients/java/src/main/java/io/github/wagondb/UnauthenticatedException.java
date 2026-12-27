package io.github.wagondb;

/** Missing or unusable credentials. 401. */
public class UnauthenticatedException extends WagonException {

    private static final long serialVersionUID = 1L;

    public UnauthenticatedException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
