package io.github.kaussearch;

/** {@code if_version} did not match, or a create found a document. 409. */
public class VersionConflictException extends KausException {

    private static final long serialVersionUID = 1L;

    public VersionConflictException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
