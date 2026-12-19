package io.github.kaussearch;

/**
 * This node is not the leader of that shard, so the write was not
 * applied -- here or anywhere. {@code not_leader}, 409.
 *
 * <p>A 409 like {@link VersionConflictException}, and the opposite
 * situation. A version conflict means somebody else's write landed and
 * yours did not, so you re-read and decide again. This means <em>no</em>
 * write landed: the record was discarded by every node. Sending the same
 * write to the current leader is correct and cannot apply it twice.
 */
public class NotLeaderException extends KausException {

    private static final long serialVersionUID = 1L;

    public NotLeaderException(String type, String message, int status, String method,
            String path, Object body, long retryAfterMillis) {
        super(type, message, status, method, path, body, retryAfterMillis);
    }
}
