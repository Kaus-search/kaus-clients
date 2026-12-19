package io.github.kaussearch;

/**
 * The response was not the JSON this client expected, or
 * {@link Json#decode} was handed text that is not JSON.
 */
public class DecodeException extends KausException {

    private static final long serialVersionUID = 1L;

    public DecodeException(String message) {
        super(message, null);
    }

    public DecodeException(String message, Throwable cause) {
        super(message, cause);
    }
}
