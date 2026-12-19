package io.github.kaussearch;

/** When a write should become visible to search. */
public enum Refresh {
    /** Return as soon as the write is durable. The default, and the fast path. */
    NONE(null),
    /** Commit before returning. Correct, and the slowest thing you can ask for. */
    TRUE("true"),
    /** The explicit form of {@link #NONE}. */
    FALSE("false"),
    /** Wait for the next scheduled commit rather than forcing one. */
    WAIT_FOR("wait_for");

    private final String wire;

    Refresh(String wire) {
        this.wire = wire;
    }

    /** The value sent as the {@code refresh} query parameter, or null to send nothing. */
    public String wire() {
        return wire;
    }
}
