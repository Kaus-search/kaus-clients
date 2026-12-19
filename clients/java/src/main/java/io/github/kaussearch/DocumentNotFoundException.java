package io.github.kaussearch;

/** No such document in the document store. {@code doc_not_found}, 404. */
public class DocumentNotFoundException extends KausException {

    private static final long serialVersionUID = 1L;

    public DocumentNotFoundException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
