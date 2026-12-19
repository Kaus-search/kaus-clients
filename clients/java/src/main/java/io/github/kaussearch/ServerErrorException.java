package io.github.kaussearch;

/** The server broke. 500, 502 or 503. */
public class ServerErrorException extends KausException {

    private static final long serialVersionUID = 1L;

    public ServerErrorException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
