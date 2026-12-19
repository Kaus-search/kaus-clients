package io.github.kaussearch;

/** More than this server will spend on one request. 400 rather than 429, because the same request will fail again: ask for less rather than waiting. */
public class TooCostlyException extends KausException {

    private static final long serialVersionUID = 1L;

    public TooCostlyException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
