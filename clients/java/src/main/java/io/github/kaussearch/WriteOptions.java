package io.github.kaussearch;

/**
 * Options for a single-document write.
 *
 * <pre>{@code
 * kaus.index("books", doc, WriteOptions.refresh(Refresh.TRUE).ifVersion(3));
 * }</pre>
 */
public final class WriteOptions {

    static final WriteOptions NONE = new WriteOptions();

    private Refresh refresh = Refresh.NONE;
    private Long ifVersion;

    private WriteOptions() {}

    /** Default options: durable, not committed, unconditional. */
    public static WriteOptions none() {
        return new WriteOptions();
    }

    /** Options that say when the write becomes visible. */
    public static WriteOptions refresh(Refresh refresh) {
        return new WriteOptions().withRefresh(refresh);
    }

    /**
     * Options that make the write conditional. It fails with
     * {@link VersionConflictException} unless the document is at this
     * version; zero means it must not exist.
     */
    public static WriteOptions ifVersion(long version) {
        return new WriteOptions().withIfVersion(version);
    }

    /** When the write becomes visible. */
    public WriteOptions withRefresh(Refresh refresh) {
        this.refresh = refresh == null ? Refresh.NONE : refresh;
        return this;
    }

    /** Make the write conditional on the document's current version. */
    public WriteOptions withIfVersion(long version) {
        this.ifVersion = version;
        return this;
    }

    Refresh refresh() {
        return refresh;
    }

    Long ifVersion() {
        return ifVersion;
    }
}
