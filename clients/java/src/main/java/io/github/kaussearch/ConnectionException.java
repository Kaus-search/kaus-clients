package io.github.kaussearch;

/**
 * The request never produced an HTTP answer: DNS, connect, reset, or a
 * deadline. Whether the server applied it is unknown, which is why
 * non-idempotent writes are not retried on it. The cause is the underlying
 * {@code IOException} or {@code InterruptedException}.
 */
public class ConnectionException extends KausException {

    private static final long serialVersionUID = 1L;

    public ConnectionException(String message, Throwable cause) {
        super("kaus: " + message, cause);
    }
}
