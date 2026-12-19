package io.github.kaussearch;

/** The server gave up on the request. 504. */
public class ServerTimeoutException extends KausException {

    private static final long serialVersionUID = 1L;

    public ServerTimeoutException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
