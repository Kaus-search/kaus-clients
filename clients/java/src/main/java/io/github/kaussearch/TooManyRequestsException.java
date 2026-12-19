package io.github.kaussearch;

/** Rate limited. 429. See {@link KausException#retryAfterMillis()}. */
public class TooManyRequestsException extends KausException {

    private static final long serialVersionUID = 1L;

    public TooManyRequestsException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
