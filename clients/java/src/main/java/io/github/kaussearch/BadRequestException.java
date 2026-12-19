package io.github.kaussearch;

/** The request itself is wrong. 400, and also the {@code schema}, {@code expr} and {@code query} types, which are 400 too. */
public class BadRequestException extends KausException {

    private static final long serialVersionUID = 1L;

    public BadRequestException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
