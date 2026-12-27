package io.github.wagondb;

/** Rate limited. 429. See {@link WagonException#retryAfterMillis()}. */
public class TooManyRequestsException extends WagonException {

    private static final long serialVersionUID = 1L;

    public TooManyRequestsException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
