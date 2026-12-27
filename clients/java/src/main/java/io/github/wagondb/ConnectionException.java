package io.github.wagondb;

/**
 * The request never produced an HTTP answer: DNS, connect, reset, or a
 * deadline. Whether the server applied it is unknown, which is why
 * non-idempotent writes are not retried on it. The cause is the underlying
 * {@code IOException} or {@code InterruptedException}.
 */
public class ConnectionException extends WagonException {

    private static final long serialVersionUID = 1L;

    public ConnectionException(String message, Throwable cause) {
        super("wagon: " + message, cause);
    }
}
